// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.display.ForegroundWindow
import dev.rotateyes.core.display.LauncherGuardPolicy
import dev.rotateyes.core.display.ManifestOrientationClass
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.CameraBusyPolicy
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ProbeReport
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.core.motion.ForegroundScene
import dev.rotateyes.core.motion.MotionEvent
import dev.rotateyes.core.motion.MotionTriggerPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Event-driven state machine coordinating 3D motion-settlement detection, bounded post-settle
 * confirmation/retry rechecks, foldable fold/unfold posture transitions, per-app custom rotation
 * rules / whitelist, Launcher/Recents anti-glitch protection, Gravity-Aligned Native Auto-Rotate
 * Pass-Through + early tilt pre-lock, dark/low-confidence yield-to-system non-interference,
 * locked-launcher pending-reapply recovery, screen/camera guards, one-shot visual probes, and cooldowns.
 *
 * Specialized responsibilities are delegated to pure-Kotlin internal modules in [dev.rotateyes.core.fsm]:
 * [ProbeDecisionPolicy], [PassThroughGuard], [LivePostureCache], [UprightRescueTracker],
 * [PendingReapplyWatchdog], [FollowUpScheduler], [ExternalCameraGuard], [LegacyGravityDebouncer],
 * and [FixedOrientationGuard].
 */
class RotationStateMachine(
    private val scope: CoroutineScope,
    private val probeExecutor: ProbeExecutor,
    private val rotationApplier: RotationApplier,
    private val preconditions: PreconditionChecker,
    // Timers must not jump when the wall clock is corrected. Reports still use wall time.
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val displayOrientationProvider: (() -> ScreenOrientation)? = null
) {
    private val _state = MutableStateFlow(ServiceState.STOPPED)
    val state: StateFlow<ServiceState> = _state.asStateFlow()

    private val _currentOrientation = MutableStateFlow(ScreenOrientation.PORTRAIT)
    val currentOrientation: StateFlow<ScreenOrientation> = _currentOrientation.asStateFlow()

    private val _isYieldedToSystem = MutableStateFlow(false)
    val isYieldedToSystem: StateFlow<Boolean> = _isYieldedToSystem.asStateFlow()

    private val _isLauncherGuarded = MutableStateFlow(false)
    val isLauncherGuarded: StateFlow<Boolean> = _isLauncherGuarded.asStateFlow()

    private val posture = LivePostureCache()
    private val passThrough = PassThroughGuard()
    val isGravityPassThroughActive: StateFlow<Boolean> = passThrough.isActiveFlow

    private val _activeForegroundOverride = MutableStateFlow<EffectiveForegroundOverride>(EffectiveForegroundOverride.None)
    val activeForegroundOverride: StateFlow<EffectiveForegroundOverride> = _activeForegroundOverride.asStateFlow()

    private val _lastReport = MutableStateFlow<ProbeReport?>(null)
    val lastReport: StateFlow<ProbeReport?> = _lastReport.asStateFlow()

    private val _isDebugCaptureRunning = MutableStateFlow(false)
    val isDebugCaptureRunning: StateFlow<Boolean> = _isDebugCaptureRunning.asStateFlow()
    private var previewGeneration = 0L

    /**
     * Optional hook wired by the active sensor monitor so the 3D motion tracker locks its
     * reference anchor onto the exact posture that was probed.
     */
    @Volatile
    var onAnchorAcknowledged: (() -> Unit)? = null

    /** Read only at calibration time. Missing or stale evidence keeps ordinary retries. */
    internal var isFaceUpDesk: (() -> Boolean)? = null

    /** Original LOCK_CURRENT sample for this app and panel, shared with standalone mode. */
    internal var foregroundRuleProvider: ((String) -> EffectiveForegroundOverride?)? = null

    @Volatile
    private var settings: AppSettings = AppSettings()
    private var restrictToFaceRules = false
    // Explicit face rules own one foreground visit. Two different apps can both
    // resolve to None, but the second must never consume the first one's capture.
    @Volatile
    private var faceRuleOwner: String? = null

    /** True while an explicit per-app `FOLLOW_ROTATEYES` rule is actively governing the foreground app. */
    val isExplicitFaceRuleActive: Boolean
        get() = faceRuleOwner != null &&
            faceRuleOwner == currentForegroundPackage &&
            _activeForegroundOverride.value == EffectiveForegroundOverride.None

    private val debouncer = LegacyGravityDebouncer(scope)
    private val followUpScheduler = FollowUpScheduler(scope, clockMs)
    private val reapplyWatchdog = PendingReapplyWatchdog(scope)
    private val fixedGuard = FixedOrientationGuard(scope, clockMs)
    private val cameraGuard = ExternalCameraGuard(clockMs)
    private val uprightRescue = UprightRescueTracker(clockMs)

    private var probeJob: Job? = null
    // Main-dispatcher only. Cancel the inner stage so the owner stays alive
    // to drain the latest gesture/settlement after camera cleanup.
    private var probeWork: Job? = null
    private var rescueWork: Job? = null
    private var unlockCameraBusyCheckJob: Job? = null
    private class ReplacedByGesture : CancellationException("New calibration requested")

    private data class PreviousControl(
        val orientation: ScreenOrientation,
        val yielded: Boolean,
        val faceVerified: Boolean
    )
    private var beforeFixed: PreviousControl? = null
    private val holdingFixedInRecents: Boolean
        get() = beforeFixed != null &&
            _activeForegroundOverride.value == EffectiveForegroundOverride.LauncherWithdrawOverlayOnly

    private var cooldownUntilMs: Long = 0L
    private var deferredSettledEvent: MotionEvent.Settled? = null
    private var pendingNudge: MotionEvent.PitchNudge? = null
    private var foregroundVisit = 0L
    private var motionGeneration: Long = 0L
    private var isDeviceMoving: Boolean = false
    private var hasAppliedControl: Boolean = false
    private var hasFaceVerifiedControl: Boolean = false
    private var probeStartedAtMs: Long? = null
    @Volatile private var currentFoldProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB
    @Volatile private var currentIsNaturalLandscape: Boolean = false
    @Volatile private var currentIsLargeScreen: Boolean = false
    @Volatile private var currentForegroundPackage: String = ""
    @Volatile private var currentWindowCategory: WindowCategory = WindowCategory.NORMAL_APP
    @Volatile private var currentManifestOrientation: ManifestOrientationClass = ManifestOrientationClass.FLEXIBLE
    private var pendingFoldRecheck: Boolean = false
    private var pendingFoldGravity: ScreenOrientation? = null
    private var darkBackoffUntilMs: Long = 0L
    private var recentDarkRoomAtMs: Long = Long.MIN_VALUE
    private var lastPitchNudgeAtMs: Long = Long.MIN_VALUE

    // Camera callbacks can outlive the cancelled request. Replace the counters on
    // restart instead of resetting a shared instance that late callbacks still hold.
    private class CameraCounts : (Boolean) -> Unit {
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val bursts = java.util.concurrent.atomic.AtomicInteger()
        override fun invoke(isBurst: Boolean) {
            opens.incrementAndGet()
            if (isBurst) bursts.incrementAndGet()
        }
    }

    @Volatile
    private var cameraCounts = CameraCounts()
    val sessionCameraOpens: Int get() = cameraCounts.opens.get()
    val sessionDarkBursts: Int get() = cameraCounts.bursts.get()

    private fun invalidateRescue() {
        val job = rescueWork ?: return
        if (!_isDebugCaptureRunning.value && job.isActive) job.cancel(RescueInvalidated())
    }

    private fun setActiveForegroundOverride(override: EffectiveForegroundOverride) {
        _activeForegroundOverride.value = override
        _isLauncherGuarded.value = override.isLauncherGuard()
    }

    private fun isInDarkBackoff(): Boolean {
        val backoff = settings.sensitivityProfile.darkBackoffMs
        return backoff > 0L && clockMs() < darkBackoffUntilMs
    }

    private fun clearDarkBackoff() {
        darkBackoffUntilMs = 0L
    }

    private fun isRotation180Allowed(): Boolean =
        settings.allowReversePortrait || currentIsNaturalLandscape

    private fun isOrientationAllowed(orientation: ScreenOrientation): Boolean =
        settings.allowReversePortrait ||
            orientation != dev.rotateyes.core.display.DisplayGeometry.upsideDownPortrait(currentIsNaturalLandscape)

    /** True while Rotateyes actively owns screen rotation (not yielded and at least one managed lock applied). */
    fun hasActiveManagedControl(): Boolean = hasAppliedControl && !_isYieldedToSystem.value

    private fun isServiceRunningActive(st: ServiceState = _state.value): Boolean =
        st != ServiceState.STOPPED && st != ServiceState.DEGRADED && st != ServiceState.PAUSED_SCREEN_OFF

    /**
     * Zero-allocation gate queried by GravityMonitor before dropping to L1 accelerometer-only sleep.
     * Guarantees L2 6-DoF sensors stay awake during Tier 5 EXTREME, active motion/probes, pending
     * unlock/fold/camera-recovery checks, pass-through pre-lock, and low-confidence upright rescue.
     */
    fun shouldKeepHighRateSensorsAwake(): Boolean {
        if (!settings.sensitivityProfile.allowL1SensorSleep) return true
        val st = _state.value
        if (st == ServiceState.DEBOUNCING ||
            st == ServiceState.CAPTURING ||
            st == ServiceState.INFERRING ||
            st == ServiceState.RECHECKING
        ) {
            return true
        }
        return isDeviceMoving ||
            followUpScheduler.pendingUnlockRecheck ||
            pendingFoldRecheck ||
            posture.awaitingFreshGravityHeading ||
            cameraGuard.hasPendingRecovery ||
            uprightRescue.needsHighRateSampling(
                posture = posture,
                currentIsNaturalLandscape = currentIsNaturalLandscape,
                curOrient = _currentOrientation.value,
                hasAppliedControl = hasAppliedControl,
                isYieldedToSystem = _isYieldedToSystem.value,
                settings = settings
            ) ||
            deferredSettledEvent != null ||
            pendingNudge != null ||
            followUpScheduler.isFollowUpActive
    }

    fun currentLivePostureTelemetry(): LivePostureTelemetry {
        val now = clockMs()
        val backoffRem = if (isInDarkBackoff()) (darkBackoffUntilMs - now).coerceAtLeast(0L) else 0L
        val activeSettings = settings
        return LivePostureTelemetry(
            proposedGravity = posture.lastKnownGravity,
            gravityCcwDeg = posture.lastKnownGravityCcwDeg,
            tiltFromCurrentDeg = posture.lastKnownTiltFromCurrentDeg,
            unitZ = posture.lastKnownUnitZ,
            isFlat = posture.lastKnownIsFlat,
            isMoving = isDeviceMoving,
            hasAppliedControl = hasAppliedControl,
            inDarkBackoff = backoffRem > 0L,
            darkBackoffRemainingMs = backoffRem,
            lowConfidenceRescueArmed = uprightRescue.armed,
            uprightRescueTarget = if (uprightRescue.armed) uprightRescue.target else null,
            uprightRescueElapsedMs = uprightRescue.elapsedMs(now),
            fallbackPolicy = activeSettings.fallbackPolicy,
            sensitivityProfile = activeSettings.sensitivityProfile,
            darkEnhancementMode = activeSettings.darkEnhancementMode
        )
    }

    fun currentForegroundScene(
        liveOrient: ScreenOrientation = displayOrientationProvider?.invoke() ?: _currentOrientation.value
    ): ForegroundScene {
        val activeSettings = settings
        val profile = currentFoldProfile
        val rule = activeSettings.perAppRules[currentForegroundPackage]?.ruleFor(profile)
            ?: AppRotationRule.DEFAULT
        return MotionTriggerPolicy.resolveScene(
            override = _activeForegroundOverride.value,
            isExplicitFaceRuleActive = isExplicitFaceRuleActive,
            foregroundRule = rule,
            windowCategory = currentWindowCategory,
            manifestOrientation = currentManifestOrientation,
            outerRotationEngine = activeSettings.outerRotationEngine,
            foldProfile = profile,
            isLargeScreen = currentIsLargeScreen,
            isNaturalLandscape = currentIsNaturalLandscape,
            liveDisplayOrientation = liveOrient
        )
    }

    /**
     * True while all 4 safety guards hold for a manifest landscape-only foreground app on an
     * outer/slab phone (`SYSTEM_COHERENT`, `DEFAULT` rule, non-large portrait-natural display,
     * live display currently in `90°`/`270°` landscape).
     *
     * Short-circuits on [currentManifestOrientation] first (1 volatile read on normal apps).
     */
    val isLandscapeCoarseMotionActive: Boolean
        get() = useCoarseMotion()

    fun useCoarseMotion(displaySnapshot: ScreenOrientation? = null): Boolean {
        if (currentManifestOrientation != ManifestOrientationClass.LANDSCAPE_ONLY) return false
        val orientation = displaySnapshot ?: displayOrientationProvider?.invoke() ?: _currentOrientation.value
        return currentForegroundScene(orientation) == ForegroundScene.LANDSCAPE_ONLY_GAME
    }

    fun currentSceneDiagnosticTag(english: Boolean = false): String? {
        if (!isServiceRunningActive()) return null
        return MotionTriggerPolicy.sceneDiagnosticTag(
            scene = currentForegroundScene(),
            profile = settings.sensitivityProfile,
            inDarkBackoff = isInDarkBackoff(),
            english = english
        )
    }

    fun updateSettings(
        newSettings: AppSettings,
        forceReapplyForeground: Boolean = false,
        restrictToFaceRules: Boolean = false
    ) {
        val prevPassThroughPref = settings.gravityAlignedPassThroughEnabled
        val engineChanged = settings.outerRotationEngine != newSettings.outerRotationEngine
        val previousOverride = _activeForegroundOverride.value
        settings = newSettings
        if (!newSettings.darkRescueEnabled) rescueWork?.cancel(RescueInvalidated())
        if (!newSettings.recheckOnUnlock && followUpScheduler.pendingUnlockRecheck) {
            cameraGuard.clearRecovery()
            followUpScheduler.cancelUnlockDeferral()
        }
        cancelObsoleteFollowUp()
        if (!newSettings.pitchNudgeEnabled) pendingNudge = null
        // Clamp or clear any in-flight dark backoff window when switching to a shorter-backoff tier.
        val newDarkBackoffMs = newSettings.sensitivityProfile.darkBackoffMs
        if (newDarkBackoffMs <= 0L) {
            clearDarkBackoff()
        } else if (darkBackoffUntilMs > 0L) {
            darkBackoffUntilMs = minOf(darkBackoffUntilMs, clockMs() + newDarkBackoffMs)
        }
        this.restrictToFaceRules = restrictToFaceRules
        syncForegroundOverrideState(forceReapplyCurrentOverride = forceReapplyForeground || engineChanged)
        if (!isServiceRunningActive() || _isYieldedToSystem.value || cameraGuard.externalCameraBusy || holdingFixedInRecents) {
            return
        }

        val currentOverride = _activeForegroundOverride.value
        if (currentOverride != EffectiveForegroundOverride.None &&
            currentOverride != EffectiveForegroundOverride.LauncherWithdrawOverlayOnly
        ) return

        // Changing the engine releases the old controller. Replay the verified state on
        // the new one unless a simultaneous override change already restored it above.
        val replay = engineChanged && hasAppliedControl && previousOverride == currentOverride
        if (hasAppliedControl && !isOrientationAllowed(_currentOrientation.value)) {
            passThrough.clear()
            hasFaceVerifiedControl = false
            _currentOrientation.value = dev.rotateyes.core.display.DisplayGeometry.naturalUprightPortrait(currentIsNaturalLandscape)
            applyVerifiedLock()
            return
        }
        val passNowPermitted = passThrough.isPolicyPermitted(
            targetOrientation = _currentOrientation.value,
            activeSettings = newSettings,
            isExplicitFaceRuleActive = isExplicitFaceRuleActive,
            activeOverride = _activeForegroundOverride.value,
            currentIsNaturalLandscape = currentIsNaturalLandscape,
            canEnableSystemAutoRotate = preconditions.canEnableSystemAutoRotate(),
            currentIsLargeScreen = currentIsLargeScreen,
            isHomeDesktop = currentWindowCategory == WindowCategory.HOME_DESKTOP
        )
        if ((prevPassThroughPref && !newSettings.gravityAlignedPassThroughEnabled) || !passNowPermitted) {
            val wasPassing = passThrough.isActive || passThrough.isPreLocked
            passThrough.clear()
            if (wasPassing || replay) applyVerifiedLock()
            return
        }
        if (!prevPassThroughPref && newSettings.gravityAlignedPassThroughEnabled &&
            hasAppliedControl && hasFaceVerifiedControl && !isDeviceMoving
        ) {
            val cur = _currentOrientation.value
            val liveMatches = displayOrientationProvider?.invoke()?.let { it == cur } != false
            if (posture.lastKnownIsFlat) {
                passThrough.setMode(PassThroughMode.WITHHELD_FLAT)
            } else if (liveMatches && canUseGravityAlignedPassThrough(
                    targetOrientation = cur,
                    proposedGravity = posture.lastKnownGravity,
                    isFlatPosture = false,
                    activeSettings = newSettings
                )
            ) {
                passThrough.setMode(PassThroughMode.ACTIVE)
                reapplyWatchdog.clear()
                rotationApplier.enableGravityAlignedPassThrough(cur)
                return
            } else {
                passThrough.clear()
            }
        }
        if (replay) {
            val cur = _currentOrientation.value
            val liveMatches = displayOrientationProvider?.invoke()?.let { it == cur } != false
            if (passThrough.isActive && hasFaceVerifiedControl && liveMatches && passNowPermitted) {
                rotationApplier.enableGravityAlignedPassThrough(cur)
            } else {
                passThrough.clear()
                applyVerifiedLock()
            }
        }
    }

    /**
     * Immediately zeroes out any in-memory debug preview frame (RAM-only, never persisted to disk)
     * and removes the reference from [lastReport] while keeping text diagnostics intact.
     */
    fun clearDebugPreview() {
        // A prior capture may still be in flight when the user leaves the page.
        previewGeneration++
        val current = _lastReport.value ?: return
        val bytes = current.debugRgbaBytes ?: return
        bytes.fill(0)
        _lastReport.value = current.copy(
            debugRgbaBytes = null,
            debugWidth = 0,
            debugHeight = 0
        )
    }

    /** Leaving diagnostics never cancels a normal posture or app-rule probe. */
    fun cancelDebugCapture(resumePendingMotion: Boolean = false) {
        clearDebugPreview()
        if (!_isDebugCaptureRunning.value) return
        val capture = probeJob
        val pending = deferredSettledEvent
        if (resumePendingMotion && pending != null && probeWork?.isActive == true) {
            cameraGuard.markOwnCameraHandoffWindow()
        }
        probeJob = null
        probeWork = null
        rescueWork = null
        probeStartedAtMs = null
        deferredSettledEvent = null
        _isDebugCaptureRunning.value = false
        capture?.cancel()
        // A queued debug job may have superseded an old cooldown before dispatch.
        if (isServiceRunningActive()) {
            _state.value = ServiceState.IDLE_MONITORING
            // Only an in-app tab change may replay a real motion that arrived during
            // diagnostics. Re-evaluate the event against current rules and permissions.
            if (resumePendingMotion && pending != null && !isDeviceMoving &&
                preconditions.isScreenInteractive() && !preconditions.isKeyguardLocked()
            ) {
                onMotionEvent(pending)
            }
        }
    }

    /** The restarted sensor listener establishes a new anchor on its first sample. */
    fun onMotionStreamRestarted() {
        // Samples separated by a stopped listener cannot prove continuous stillness.
        uprightRescue.resetProgress()
        clearSuspendedMotion()
        pendingFoldGravity = null
        deferredSettledEvent = null
        pendingNudge = null
        if (debouncer.clearIfInactive() && _state.value == ServiceState.DEBOUNCING) {
            _state.value = ServiceState.IDLE_MONITORING
        }
        // A fresh tracker cannot emit the old motion episode's settlement. Re-arm a
        // fold/unlock timer cancelled by movement, but never duplicate an active calibration.
        if (followUpScheduler.scheduledFollowUp == null &&
            _state.value == ServiceState.IDLE_MONITORING &&
            !cameraGuard.externalCameraBusy &&
            !_activeForegroundOverride.value.suspendsFaceProbes()
        ) {
            when {
                cameraGuard.hasPendingRecovery -> resumeCameraRecovery(null)
                pendingFoldRecheck -> scheduleFoldRecheckFollowUp(null)
                followUpScheduler.pendingUnlockRecheck && !followUpScheduler.hasActiveUnlockDeferTimer -> {
                    if (settings.recheckOnUnlock) {
                        scheduleCalibration(
                            reason = TriggerReason.UNLOCK_RECHECK,
                            gravity = posture.lastKnownGravity,
                            delayMs = 0L
                        )
                    } else {
                        followUpScheduler.pendingUnlockRecheck = false
                    }
                }
            }
        }
    }

    private fun resetCommonSessionState() {
        leaveFixedRule()
        cancelPendingWork()
        faceRuleOwner = null
        _isYieldedToSystem.value = false
        passThrough.clear()
        setActiveForegroundOverride(EffectiveForegroundOverride.None)
        hasAppliedControl = false
        hasFaceVerifiedControl = false
        cameraGuard.resetAll()
        clearDarkBackoff()
        uprightRescue.disarm()
        recentDarkRoomAtMs = Long.MIN_VALUE
        lastPitchNudgeAtMs = Long.MIN_VALUE
        pendingFoldRecheck = false
        pendingFoldGravity = null
        posture.resetAll()
        isDeviceMoving = false
    }

    fun start(
        initialOrientation: ScreenOrientation,
        initialFoldProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB,
        initialIsNaturalLandscape: Boolean = false,
        initialIsLargeScreen: Boolean = initialFoldProfile == DisplayFoldProfile.INNER_UNFOLDED
    ) {
        resetCommonSessionState()
        _currentOrientation.value = initialOrientation
        currentFoldProfile = initialFoldProfile
        currentIsNaturalLandscape = initialIsNaturalLandscape
        currentIsLargeScreen = initialIsLargeScreen
        motionGeneration = 0L
        cameraCounts = CameraCounts()
        _state.value = if (preconditions.isScreenInteractive() && !preconditions.isKeyguardLocked()) {
            ServiceState.IDLE_MONITORING
        } else {
            ServiceState.PAUSED_SCREEN_OFF
        }
        syncForegroundOverrideState()
    }

    fun stop() = deactivate(ServiceState.STOPPED)

    fun markDegraded() = deactivate(ServiceState.DEGRADED)

    private fun deactivate(target: ServiceState) {
        resetCommonSessionState()
        clearDebugPreview()
        _state.value = target
    }

    fun onScreenOff() {
        cancelDebugCapture()
        if (_state.value == ServiceState.STOPPED || _state.value == ServiceState.DEGRADED) return
        val releaseRule = _activeForegroundOverride.value.suspendsFaceProbes() || holdingFixedInRecents
        leaveFixedRule()
        cancelPendingWork()
        clearSuspendedMotion()
        if (releaseRule) {
            rotationApplier.yieldToSystem()
            passThrough.clear()
            hasAppliedControl = false
            hasFaceVerifiedControl = false
        } else if (passThrough.isActive) {
            // Never leave AUTO=1 pass-through live across sleep while sensors are unregistered:
            // pre-lock AUTO=0 at the verified orientation so waking sideways in bed or folding
            // while asleep can never flash Landscape or persist AUTO=1 to the posture setting.
            passThrough.setMode(PassThroughMode.PRE_LOCKED)
            applyVerifiedLock()
        }
        // Always idempotently withdraw any forced overlay so standalone handoff (transfer=true),
        // FOLLOW_ROTATEYES, or OVERLAY_APP_ONLY never leaves a 1x1 overlay over the Lockscreen.
        rotationApplier.withdrawForcedOverlay()
        posture.resetOnScreenOff()
        cameraGuard.resetOnScreenOff()
        clearDarkBackoff()
        uprightRescue.disarm()
        recentDarkRoomAtMs = Long.MIN_VALUE
        lastPitchNudgeAtMs = Long.MIN_VALUE
        setActiveForegroundOverride(EffectiveForegroundOverride.None)
        _state.value = ServiceState.PAUSED_SCREEN_OFF
    }

    fun onScreenUnlocked(
        proposedGravity: ScreenOrientation? = null,
        deferIfMovingDelayMs: Long = 0L
    ) {
        if (_state.value == ServiceState.STOPPED || _state.value == ServiceState.DEGRADED) return
        if (!preconditions.isScreenInteractive() || preconditions.isKeyguardLocked()) return
        clearDarkBackoff()
        followUpScheduler.cancelUnlockDeferral()
        unlockCameraBusyCheckJob?.cancel()
        unlockCameraBusyCheckJob = null
        cameraGuard.clearRecovery()
        isDeviceMoving = false
        posture.lastKnownGravity = proposedGravity
        // If Android rotated the display while asleep/unlocked (e.g. before first lock, while
        // yielded, or during sleep pre-lock), sync _currentOrientation to reality and clear stale pass-through.
        if (!hasAppliedControl || _isYieldedToSystem.value || passThrough.isActive || passThrough.isPreLocked) {
            val liveDisplay = displayOrientationProvider?.invoke()
            if (liveDisplay != null && liveDisplay != _currentOrientation.value) {
                val wasPassing = passThrough.isActive || passThrough.isPreLocked
                _currentOrientation.value = liveDisplay
                if (wasPassing) {
                    passThrough.clear()
                    hasAppliedControl = false
                    hasFaceVerifiedControl = false
                    rotationApplier.yieldToSystem()
                }
            }
        }
        _state.value = ServiceState.IDLE_MONITORING
        val prevFaceOwner = faceRuleOwner
        syncForegroundOverrideState(
            forceReapplyCurrentOverride = _activeForegroundOverride.value is EffectiveForegroundOverride.ForceFixed,
            calibrateFaceEntry = !settings.recheckOnUnlock && !pendingFoldRecheck
        )
        if (_activeForegroundOverride.value.suspendsFaceProbes()) {
            pendingFoldRecheck = false
            return
        }
        if (faceRuleOwner != null) {
            // Re-attach the FOLLOW_ROTATEYES forced overlay synchronously BEFORE any deferred
            // UNLOCK_RECHECK so locked apps never snap back to portrait during the 600-900ms
            // unlock window or stay unlocked if UNLOCK_RECHECK resolves to KeepOnly.
            if (prevFaceOwner == faceRuleOwner && hasAppliedControl && !_isYieldedToSystem.value) {
                rotationApplier.applyForceFaceOrientation(_currentOrientation.value)
            }
            if (!settings.recheckOnUnlock && !pendingFoldRecheck) {
                return
            }
        } else if (settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY &&
            _activeForegroundOverride.value == EffectiveForegroundOverride.None &&
            hasAppliedControl && !_isYieldedToSystem.value && !passThrough.isActive &&
            rotationApplier.needsReassert(_currentOrientation.value)
        ) {
            // Screen-off removes global overlays too. A disabled or inconclusive unlock
            // probe must not leave a previously verified app without direction control.
            applyVerifiedLock()
        }
        cameraGuard.externalCameraBusy = preconditions.hasCameraPermission() && !preconditions.isFrontCameraAvailable()
        if (cameraGuard.externalCameraBusy &&
            hasAppliedControl &&
            !_isYieldedToSystem.value &&
            settings.cameraBusyPolicy == CameraBusyPolicy.YIELD_TO_SYSTEM
        ) {
            // Distinguish brief lockscreen Face-Unlock HAL teardown (<400ms) from unlocking directly
            // into a Camera app or incoming video call: if the front camera is still busy after the
            // grace window, honor CameraBusyPolicy.YIELD_TO_SYSTEM cleanly without clobbering lastReport.
            unlockCameraBusyCheckJob = scope.launch {
                delay(UNLOCK_CAMERA_BUSY_YIELD_GRACE_MS)
                unlockCameraBusyCheckJob = null
                if (!isServiceRunningActive() ||
                    _activeForegroundOverride.value.suspendsFaceProbes() ||
                    !preconditions.isScreenInteractive() ||
                    preconditions.isKeyguardLocked()
                ) {
                    return@launch
                }
                if (preconditions.hasCameraPermission() && !preconditions.isFrontCameraAvailable()) {
                    cameraGuard.externalCameraBusy = true
                    cameraGuard.movedDuringExternalCameraBusy = true
                    if (hasAppliedControl && !_isYieldedToSystem.value &&
                        settings.cameraBusyPolicy == CameraBusyPolicy.YIELD_TO_SYSTEM
                    ) {
                        reapplyWatchdog.clear()
                        passThrough.clear()
                        rotationApplier.yieldToSystem()
                        _isYieldedToSystem.value = true
                        hasAppliedControl = false
                        hasFaceVerifiedControl = false
                        displayOrientationProvider?.invoke()?.let { _currentOrientation.value = it }
                    }
                }
            }
        }
        if (pendingFoldRecheck) {
            // Defer screen-off fold recalibration by FOLD_TRANSITION_RECHECK_DELAY_MS so the inner/outer
            // display, front camera HAL, and GravityMonitor finish switching before the probe fires.
            if (!cameraGuard.externalCameraBusy) {
                scheduleFoldRecheckFollowUp(posture.lastKnownGravity ?: proposedGravity ?: pendingFoldGravity)
            }
            return
        }
        if (settings.recheckOnUnlock) {
            if (deferIfMovingDelayMs > 0L && settings.sensitivityProfile.deferUnlockWhileMoving) {
                followUpScheduler.scheduleUnlockDeferral(
                    proposedGravity = proposedGravity,
                    deferIfMovingDelayMs = deferIfMovingDelayMs,
                    isDeviceMoving = { isDeviceMoving },
                    isExternalCameraBusy = { cameraGuard.externalCameraBusy },
                    resolveLastKnownGravity = { posture.lastKnownGravity },
                    onReadyToProbe = { targetGravity ->
                        val st = _state.value
                        if (!isServiceRunningActive(st) ||
                            st == ServiceState.CAPTURING ||
                            st == ServiceState.INFERRING ||
                            _activeForegroundOverride.value.suspendsFaceProbes()
                        ) {
                            return@scheduleUnlockDeferral
                        }
                        followUpScheduler.cancelFollowUp()
                        debouncer.cancel()
                        deferredSettledEvent = null
                        onAnchorAcknowledged?.invoke()
                        launchProbe(
                            reason = TriggerReason.UNLOCK_RECHECK,
                            proposedGravity = targetGravity,
                            includeDebugImage = false,
                            settleContext = SettleContext(
                                proposedGravity = targetGravity,
                                delta3DDeg = 0f,
                                pitchDeltaDeg = 0f,
                                isBedPosture = false,
                                allowConfirmation = false
                            )
                        )
                    }
                )
                return
            }
            onAnchorAcknowledged?.invoke()
            launchProbe(
                reason = TriggerReason.UNLOCK_RECHECK,
                proposedGravity = proposedGravity,
                includeDebugImage = false,
                settleContext = SettleContext(
                    proposedGravity = proposedGravity,
                    delta3DDeg = 0f,
                    pitchDeltaDeg = 0f,
                    isBedPosture = false,
                    allowConfirmation = false
                )
            )
        }
    }

    /**
     * Triggered when a foldable device transitions between folded cover screen and unfolded inner
     * screen (via DisplayListener, Configuration change, or hardware TYPE_HINGE_ANGLE sensor).
     *
     * Arms a sticky [pendingFoldRecheck] flag so even if the user's hands are still moving while
     * closing/opening the hinge (and later stop with 0° wrist rotation!), or an old probe was
     * in flight, or the camera HAL briefly swaps panels, Rotateyes ALWAYS runs a clean visual
     * recalibration probe on the new display & front camera.
     */
    internal fun onFoldProfileChanged(
        newProfile: DisplayFoldProfile,
        liveOrientation: ScreenOrientation,
        proposedGravity: ScreenOrientation? = null,
        isNaturalLandscape: Boolean = false,
        isLargeScreen: Boolean = newProfile == DisplayFoldProfile.INNER_UNFOLDED,
        incoming: ForegroundWindow? = null
    ) {
        // A window event can be the first evidence of a panel swap. Resolve the two
        // together, even when locked, so neither old combination controls the new display.
        if (incoming != null) {
            currentForegroundPackage = incoming.pkg
            currentWindowCategory = incoming.category
            currentManifestOrientation = incoming.manifestOrientation
        }
        clearDarkBackoff()
        uprightRescue.disarm()
        followUpScheduler.cancelUnlockDeferral()
        if (newProfile != currentFoldProfile) recentDarkRoomAtMs = Long.MIN_VALUE
        lastPitchNudgeAtMs = Long.MIN_VALUE
        currentFoldProfile = newProfile
        currentIsNaturalLandscape = isNaturalLandscape
        currentIsLargeScreen = isLargeScreen
        val st = _state.value
        if (st == ServiceState.STOPPED || st == ServiceState.DEGRADED) {
            _currentOrientation.value = liveOrientation
            return
        }
        // Check screen-off / keyguard lock BEFORE syncForegroundOverrideState() so folding shut
        // onto a locked cover screen never writes Settings.System or mounts a 1x1 overlay over Keyguard.
        if (st == ServiceState.PAUSED_SCREEN_OFF ||
            !preconditions.isScreenInteractive() ||
            preconditions.isKeyguardLocked()
        ) {
            if (st != ServiceState.PAUSED_SCREEN_OFF) {
                leaveFixedRule()
                cancelPendingWork()
                clearDebugPreview()
                clearSuspendedMotion()
                rotationApplier.withdrawForcedOverlay()
                setActiveForegroundOverride(EffectiveForegroundOverride.None)
                _state.value = ServiceState.PAUSED_SCREEN_OFF
            }
            // Folding shut can briefly turn screen off during cover handoff; arm sticky recheck
            // so waking onto cover screen immediately recalibrates even if recheckOnUnlock=false.
            // If the new panel is ruled, calibration waits. Its lock-screen orientation
            // must not inherit the previous panel's verified AI status on rule exit.
            hasAppliedControl = false
            hasFaceVerifiedControl = false
            _isYieldedToSystem.value = false
            passThrough.clear()
            cameraGuard.externalCameraBusy = false
            posture.resetOnFold(proposedGravity = null, clearGravityAndFlat = false)
            _currentOrientation.value = liveOrientation
            pendingFoldRecheck = true
            pendingFoldGravity = proposedGravity
            return
        }
        // The old display's capture, inference and cooldown cannot control the new panel.
        leaveFixedRule()
        cancelPendingWork()
        _state.value = ServiceState.IDLE_MONITORING
        posture.resetOnFold(proposedGravity = proposedGravity, clearGravityAndFlat = true)
        hasAppliedControl = false
        hasFaceVerifiedControl = false
        // A busy old panel must not suppress the new one. Only inspect the camera
        // inventory after the new panel's rules have allowed face probes.
        cameraGuard.externalCameraBusy = false
        _isYieldedToSystem.value = false
        passThrough.clear()
        // Reset departed panel's foreground override BEFORE re-evaluating on the new panel so
        // unfolding from Outer Home to Inner Home never masquerades as leaving a launcher guard.
        setActiveForegroundOverride(EffectiveForegroundOverride.None)
        _currentOrientation.value = liveOrientation
        syncForegroundOverrideState(forceReapplyCurrentOverride = true, calibrateFaceEntry = false)

        if (_activeForegroundOverride.value.suspendsFaceProbes()) {
            pendingFoldRecheck = false
            pendingFoldGravity = null
            return
        }

        // Always arm sticky fold recalibration regardless of momentary motion, cooldown, or in-flight probe!
        pendingFoldRecheck = true
        pendingFoldGravity = proposedGravity
        cameraGuard.externalCameraBusy = preconditions.hasCameraPermission() && !preconditions.isFrontCameraAvailable()
        if (cameraGuard.externalCameraBusy) return

        scheduleFoldRecheckFollowUp(proposedGravity)
    }

    /**
     * Lightweight fold-recalibration trigger for early hardware hinge hints before DisplayManager
     * has actually swapped panels: pre-locks active AUTO=1 pass-through so the departing posture
     * does not persist AUTO=1 during the hinge transition, then schedules a clean recalibration.
     */
    internal fun requestFoldRecalibration(proposedGravity: ScreenOrientation? = null) {
        val st = _state.value
        if (st == ServiceState.STOPPED || st == ServiceState.DEGRADED) return
        if (_activeForegroundOverride.value.suspendsFaceProbes()) return
        if (passThrough.isActive && hasAppliedControl && !_isYieldedToSystem.value) {
            passThrough.setMode(PassThroughMode.PRE_LOCKED)
            applyVerifiedLock()
        }
        pendingFoldRecheck = true
        pendingFoldGravity = proposedGravity ?: posture.lastKnownGravity
        if (st == ServiceState.PAUSED_SCREEN_OFF ||
            !preconditions.isScreenInteractive() ||
            preconditions.isKeyguardLocked() ||
            cameraGuard.externalCameraBusy ||
            st == ServiceState.CAPTURING ||
            st == ServiceState.INFERRING
        ) {
            return
        }
        scheduleFoldRecheckFollowUp(pendingFoldGravity)
    }

    /** Keeps FSM orientation & pass-through state synchronized after DebugScreen manual direction test buttons. */
    fun onDiagnosticOrientationApplied(target: ScreenOrientation) {
        val st = _state.value
        if (st == ServiceState.STOPPED || st == ServiceState.DEGRADED) return
        followUpScheduler.cancelFollowUp()
        if (st == ServiceState.RECHECKING) _state.value = ServiceState.IDLE_MONITORING
        uprightRescue.disarm()
        _currentOrientation.value = target
        // Manual debug buttons do not represent verified face evidence.
        hasAppliedControl = false
        hasFaceVerifiedControl = false
        _isYieldedToSystem.value = false
        passThrough.clear()
        reapplyWatchdog.clear()
    }

    /** Cancels any pending reapply watchdog and marks control yielded after DebugScreen manual yield. */
    fun onDiagnosticYieldedToSystem() {
        val st = _state.value
        if (st == ServiceState.STOPPED || st == ServiceState.DEGRADED) return
        followUpScheduler.cancelFollowUp()
        if (st == ServiceState.RECHECKING) _state.value = ServiceState.IDLE_MONITORING
        uprightRescue.disarm()
        hasAppliedControl = false
        hasFaceVerifiedControl = false
        _isYieldedToSystem.value = true
        passThrough.clear()
        reapplyWatchdog.clear()
    }

    private fun scheduleFoldRecheckFollowUp(proposedGravity: ScreenOrientation?) {
        scheduleCalibration(TriggerReason.FOLD_STATE_CHANGED, proposedGravity, FOLD_TRANSITION_RECHECK_DELAY_MS)
    }

    private fun scheduleCalibration(reason: TriggerReason, gravity: ScreenOrientation?, delayMs: Long) {
        followUpScheduler.scheduleCalibration(
            reason = reason,
            gravity = gravity,
            delayMs = delayMs,
            isObsolete = ::isFollowUpPlanObsolete,
            onObsolete = { _state.value = ServiceState.IDLE_MONITORING },
            onEnterRechecking = { _state.value = ServiceState.RECHECKING },
            isStillRechecking = { _state.value == ServiceState.RECHECKING },
            onFire = ::executeFollowUpPlan
        )
    }

    /**
     * Instant foreground app / Desktop / Recents notification from the optional lightweight
     * [dev.rotateyes.service.LauncherGuardAccessibilityService] (package/class name only).
     */
    fun onForegroundAppChanged(
        packageName: String,
        windowCategory: WindowCategory,
        manifestOrientation: ManifestOrientationClass = ManifestOrientationClass.FLEXIBLE
    ) {
        if (windowCategory == WindowCategory.IGNORE) return
        if (currentForegroundPackage == packageName && currentWindowCategory == windowCategory) {
            currentManifestOrientation = manifestOrientation
            if (currentRule() == AppRotationRule.FOLLOW_ROTATEYES) syncForegroundOverrideState()
            if (_activeForegroundOverride.value is EffectiveForegroundOverride.ForceFixed) {
                fixedGuard.onNewWindow()
            } else {
                onDisplayChangeHint()
            }
            return
        }
        val pkgChanged = currentForegroundPackage != packageName
        currentForegroundPackage = packageName
        currentWindowCategory = windowCategory
        currentManifestOrientation = manifestOrientation
        if (pkgChanged) {
            // A -> B -> A is a new visit, even if the previous A frame is still in flight.
            foregroundVisit++
            cancelObsoleteFollowUp()
            pendingNudge = null
            clearDarkBackoff()
        }
        syncForegroundOverrideState(forceReapplyCurrentOverride = pkgChanged)
        if (pkgChanged) invalidateRescue()
        // Reuse a still-valid face decision immediately on the next rotatable window.
        if (reapplyWatchdog.pendingDesiredOrientation != null) onDisplayChangeHint()
    }

    /** Convenience overload preserving source compatibility for boolean landscape-only callers. */
    fun onForegroundAppChanged(
        packageName: String,
        windowCategory: WindowCategory,
        manifestLandscapeOnly: Boolean
    ) {
        onForegroundAppChanged(
            packageName = packageName,
            windowCategory = windowCategory,
            manifestOrientation = if (manifestLandscapeOnly) {
                ManifestOrientationClass.LANDSCAPE_ONLY
            } else {
                ManifestOrientationClass.FLEXIBLE
            }
        )
    }

    fun onForegroundActivityOrientationChanged(
        packageName: String,
        manifestOrientation: ManifestOrientationClass
    ) {
        if (currentForegroundPackage == packageName && currentWindowCategory == WindowCategory.NORMAL_APP) {
            currentManifestOrientation = manifestOrientation
        }
    }

    /** Convenience overload preserving source compatibility for boolean landscape-only callers. */
    fun onForegroundActivityOrientationChanged(
        packageName: String,
        manifestLandscapeOnly: Boolean
    ) {
        onForegroundActivityOrientationChanged(
            packageName = packageName,
            manifestOrientation = if (manifestLandscapeOnly) {
                ManifestOrientationClass.LANDSCAPE_ONLY
            } else {
                ManifestOrientationClass.FLEXIBLE
            }
        )
    }

    /** Convenience overload kept for backward compatibility with unit tests. */
    fun onForegroundAppChanged(packageName: String, isHomeOrRecents: Boolean) {
        onForegroundAppChanged(
            packageName = packageName,
            windowCategory = if (isHomeOrRecents) WindowCategory.HOME_DESKTOP else WindowCategory.NORMAL_APP
        )
    }

    private fun currentRule(): AppRotationRule =
        settings.perAppRules[currentForegroundPackage]?.ruleFor(currentFoldProfile) ?: AppRotationRule.DEFAULT

    private fun syncForegroundOverrideState(
        forceReapplyCurrentOverride: Boolean = false,
        calibrateFaceEntry: Boolean = true
    ) {
        if (!isServiceRunningActive()) {
            setActiveForegroundOverride(EffectiveForegroundOverride.None)
            return
        }

        val rule = currentRule()
        val ordinaryApp = currentWindowCategory == WindowCategory.NORMAL_APP && currentForegroundPackage.isNotBlank()
        val explicitFace = ordinaryApp && rule == AppRotationRule.FOLLOW_ROTATEYES
        val canUseFaceRule = explicitFace && preconditions.canUseFaceRule()
        // Only LOCK_CURRENT needs the original display sample shared with standalone mode.
        // Other rules always resolve from the current panel's settings and natural orientation.
        val sampled = if (rule == AppRotationRule.LOCK_CURRENT) {
            foregroundRuleProvider?.invoke(currentForegroundPackage)
        } else null
        val resolvedPolicyOverride = sampled ?: LauncherGuardPolicy.resolveForegroundOverride(
            rule = rule,
            windowCategory = currentWindowCategory,
            outerPolicy = settings.outerLauncherPolicy,
            innerPolicy = settings.innerLauncherPolicy,
            foldProfile = currentFoldProfile,
            isNaturalLandscape = currentIsNaturalLandscape
        )
        val keepFixedRecents = restrictToFaceRules &&
            currentWindowCategory == WindowCategory.RECENTS_OVERVIEW &&
            beforeFixed != null &&
            resolvedPolicyOverride == EffectiveForegroundOverride.LauncherWithdrawOverlayOnly
        val desiredOverride = when {
            restrictToFaceRules && (!ordinaryApp || rule == AppRotationRule.DEFAULT) && !keepFixedRecents ->
                EffectiveForegroundOverride.SystemNative
            explicitFace && !canUseFaceRule ->
                if (restrictToFaceRules) EffectiveForegroundOverride.SystemNative else EffectiveForegroundOverride.None
            else -> resolvedPolicyOverride
        }
        val prevOverride = _activeForegroundOverride.value
        val newOwner = currentForegroundPackage.takeIf { canUseFaceRule }
        if (newOwner != faceRuleOwner) {
            if (handleFaceRuleOwnerTransition(newOwner, prevOverride, desiredOverride, calibrateFaceEntry)) {
                return
            }
        }
        // Home and Recents can belong to the same launcher and resolve to the same
        // override. Finish a retained game lock when the overview actually closes.
        val retained = holdingFixedInRecents
        val coherentRecents = currentWindowCategory == WindowCategory.RECENTS_OVERVIEW &&
            desiredOverride == EffectiveForegroundOverride.LauncherWithdrawOverlayOnly
        if (desiredOverride == prevOverride && !forceReapplyCurrentOverride && !(retained && !coherentRecents)) {
            return
        }

        if (prevOverride.suspendsFaceProbes() || desiredOverride.suspendsFaceProbes()) {
            clearSuspendedMotion()
        }
        if (coherentRecents && (prevOverride is EffectiveForegroundOverride.ForceFixed || retained) &&
            !cameraGuard.externalCameraBusy
        ) {
            // Drop the game window and all retries, but leave USER_ROTATION untouched
            // for the swipe animation. A fresh face decision can supersede the old one.
            fixedGuard.clear()
            setActiveForegroundOverride(desiredOverride)
            rotationApplier.suspendForLauncher(lockNatural = false)
            return
        }
        if ((prevOverride is EffectiveForegroundOverride.ForceFixed || retained) &&
            desiredOverride !is EffectiveForegroundOverride.ForceFixed
        ) leaveFixedRule()
        setActiveForegroundOverride(desiredOverride)

        // An explicit per-app rule owns the controller even when the last face decision
        // yielded. Withdraw it on exit, including while a video call still holds the camera.
        val leavingRule = (prevOverride.suspendsFaceProbes() || retained) && !desiredOverride.suspendsFaceProbes()
        if (leavingRule && (_isYieldedToSystem.value || cameraGuard.externalCameraBusy)) {
            if (hasAppliedControl && !_isYieldedToSystem.value &&
                settings.cameraBusyPolicy == CameraBusyPolicy.KEEP_LAST_ORIENTATION
            ) {
                applyVerifiedLock()
            } else {
                rotationApplier.yieldToSystem()
            }
            return
        }

        if (desiredOverride.suspendsFaceProbes()) {
            cancelPendingWork()
            uprightRescue.disarm()
            _state.value = ServiceState.IDLE_MONITORING
            passThrough.clear()
            pendingFoldRecheck = false
            pendingFoldGravity = null
        }

        applyForegroundOverrideTransition(prevOverride, desiredOverride, retained, leavingRule)
    }

    private fun handleFaceRuleOwnerTransition(
        newOwner: String?,
        prevOverride: EffectiveForegroundOverride,
        desiredOverride: EffectiveForegroundOverride,
        calibrateFaceEntry: Boolean
    ): Boolean {
        faceRuleOwner = newOwner
        if (!restrictToFaceRules) {
            // In GLOBAL mode, leaving FOLLOW_ROTATEYES for a normal DEFAULT app withdraws the
            // per-app forced overlay while keeping the verified face orientation seamlessly.
            if (newOwner == null) {
                if (desiredOverride == EffectiveForegroundOverride.None && prevOverride == EffectiveForegroundOverride.None) {
                    if (hasAppliedControl && !_isYieldedToSystem.value && !cameraGuard.externalCameraBusy) {
                        val desired = _currentOrientation.value
                        val liveMatches = displayOrientationProvider?.invoke()?.let { it == desired } != false
                        if (hasFaceVerifiedControl &&
                            liveMatches &&
                            !isDeviceMoving &&
                            canUseGravityAlignedPassThrough(
                                targetOrientation = desired,
                                proposedGravity = posture.lastKnownGravity,
                                isFlatPosture = posture.lastKnownIsFlat,
                                activeSettings = settings
                            )
                        ) {
                            passThrough.setMode(PassThroughMode.ACTIVE)
                            reapplyWatchdog.clear()
                            rotationApplier.enableGravityAlignedPassThrough(desired)
                        } else {
                            rotationApplier.withdrawForcedOverlay()
                            rotationApplier.applyOrientation(desired)
                        }
                    } else {
                        rotationApplier.withdrawForcedOverlay()
                    }
                    return true
                }
                return false
            }
            val releaseSuspended = prevOverride.suspendsFaceProbes() || prevOverride.isLauncherGuard()
            val cancelledOwnCapture = probeWork?.isActive == true
            leaveFixedRule()
            cancelPendingWork()
            if (cancelledOwnCapture) cameraGuard.markOwnCameraHandoffWindow()
            clearSuspendedMotion()
            passThrough.clear()
            _state.value = ServiceState.IDLE_MONITORING
            setActiveForegroundOverride(desiredOverride)
            if (releaseSuspended) {
                _isYieldedToSystem.value = false
                // Always restore control or yield so a prior ForceFixed / ForceSystemControl /
                // ForceSystemAutoRotate rule is never leaked into the new app.
                if (hasAppliedControl && !cameraGuard.externalCameraBusy) {
                    applyVerifiedLock()
                } else {
                    rotationApplier.yieldToSystem()
                }
            } else if (hasAppliedControl && !_isYieldedToSystem.value && !cameraGuard.externalCameraBusy) {
                // Escalate immediately to the forced overlay on FOLLOW_ROTATEYES entry so
                // locked apps (WeChat/Genshin/Bilibili) cannot flash back before the probe finishes.
                applyActiveFaceOrientation(_currentOrientation.value)
            }
            if (calibrateFaceEntry) {
                pendingFoldRecheck = false
                pendingFoldGravity = null
                triggerManualProbe(TriggerReason.APP_RULE)
            }
            return true
        }

        val releasePrevious = hasAppliedControl ||
            prevOverride == EffectiveForegroundOverride.ForceSystemControl ||
            prevOverride == EffectiveForegroundOverride.ForceSystemAutoRotate ||
            prevOverride == EffectiveForegroundOverride.LockCurrent ||
            prevOverride is EffectiveForegroundOverride.ForceFixed ||
            prevOverride.isLauncherGuard()
        // Cancel old inference and cooldown even if both packages use face control.
        val cancelledOwnCapture = probeWork?.isActive == true
        leaveFixedRule()
        cancelPendingWork()
        if (cancelledOwnCapture) cameraGuard.markOwnCameraHandoffWindow()
        clearSuspendedMotion()
        _state.value = ServiceState.IDLE_MONITORING
        passThrough.clear()
        _isYieldedToSystem.value = false
        hasAppliedControl = false
        hasFaceVerifiedControl = false
        if (desiredOverride == EffectiveForegroundOverride.None) {
            if (releasePrevious) rotationApplier.yieldToSystem()
            displayOrientationProvider?.invoke()?.let { _currentOrientation.value = it }
            setActiveForegroundOverride(desiredOverride)
            if (newOwner != null && calibrateFaceEntry) {
                pendingFoldRecheck = false
                pendingFoldGravity = null
                triggerManualProbe(TriggerReason.APP_RULE)
            }
            return true
        }
        return false
    }

    private fun applyForegroundOverrideTransition(
        prevOverride: EffectiveForegroundOverride,
        desiredOverride: EffectiveForegroundOverride,
        retained: Boolean,
        leavingRule: Boolean
    ) {
        when (desiredOverride) {
            EffectiveForegroundOverride.None -> {
                if (prevOverride != EffectiveForegroundOverride.None &&
                    !_isYieldedToSystem.value && !cameraGuard.externalCameraBusy
                ) {
                    if (hasAppliedControl ||
                        (prevOverride == EffectiveForegroundOverride.LauncherNaturalLock && !retained)
                    ) {
                        // ZERO-FLASH GUARANTEE: Never yield back to ACCELEROMETER_ROTATION=1 when
                        // leaving LauncherNaturalLock or active verified control into an App, UNLESS
                        // Face == Gravity pass-through is affirmatively face-verified.
                        // Never hijack Settings.System when exiting LauncherWithdrawOverlayOnly before
                        // any face probe has ever taken control (!hasAppliedControl).
                        val desired = _currentOrientation.value
                        val liveMatches = displayOrientationProvider?.invoke()?.let { it == desired } != false
                        if (hasAppliedControl &&
                            hasFaceVerifiedControl &&
                            liveMatches &&
                            !isDeviceMoving &&
                            canUseGravityAlignedPassThrough(
                                targetOrientation = desired,
                                proposedGravity = posture.lastKnownGravity,
                                isFlatPosture = posture.lastKnownIsFlat,
                                activeSettings = settings
                            )
                        ) {
                            passThrough.setMode(PassThroughMode.ACTIVE)
                            reapplyWatchdog.clear()
                            rotationApplier.enableGravityAlignedPassThrough(desired)
                        } else {
                            passThrough.clear()
                            applyActiveFaceOrientation(desired)
                            if (hasAppliedControl && displayOrientationProvider != null) {
                                startPendingReapplyWatchdog(desired)
                            }
                        }
                    } else if (leavingRule || prevOverride != EffectiveForegroundOverride.LauncherWithdrawOverlayOnly) {
                        // Exiting a non-launcher per-app rule (including ForceFixed held coherently
                        // through Recents) before AI has ever taken control -> cleanly restore OS control.
                        passThrough.clear()
                        rotationApplier.yieldToSystem()
                        displayOrientationProvider?.invoke()?.let { _currentOrientation.value = it }
                    }
                }
            }

            EffectiveForegroundOverride.LauncherWithdrawOverlayOnly -> {
                reapplyWatchdog.clear()
                if (currentWindowCategory == WindowCategory.HOME_DESKTOP && passThrough.isActive) {
                    passThrough.setMode(PassThroughMode.PRE_LOCKED)
                    applyVerifiedLock()
                }
                if (cameraGuard.externalCameraBusy) {
                    // HARD INVARIANT: Never leave a 1x1 overlay on Home/Recents during PiP video calls.
                    rotationApplier.withdrawForcedOverlay()
                } else if (!_isYieldedToSystem.value) {
                    // Withdraw any Layer-1 overlay IMMEDIATELY while preserving coherent USER_ROTATION
                    // so Landscape App -> Recents stays natively Landscape and Landscape App -> outer
                    // Home plays Android's native reverse animation!
                    if (leavingRule && !hasAppliedControl) {
                        rotationApplier.yieldToSystem()
                    } else {
                        rotationApplier.suspendForLauncher(
                            lockNatural = false,
                            coherentOrientation = if (leavingRule) _currentOrientation.value else null
                        )
                    }
                }
            }

            EffectiveForegroundOverride.LauncherNaturalLock -> {
                reapplyWatchdog.clear()
                passThrough.clear()
                if (cameraGuard.externalCameraBusy) {
                    rotationApplier.withdrawForcedOverlay()
                } else if (!_isYieldedToSystem.value) {
                    rotationApplier.suspendForLauncher(lockNatural = true, coherentOrientation = ScreenOrientation.PORTRAIT)
                }
            }

            EffectiveForegroundOverride.SystemNative -> {
                if (restrictToFaceRules) {
                    hasAppliedControl = false
                    hasFaceVerifiedControl = false
                    _isYieldedToSystem.value = false
                }
                rotationApplier.yieldToSystem()
            }

            EffectiveForegroundOverride.ForceSystemControl -> {
                rotationApplier.forceSystemControl()
            }

            EffectiveForegroundOverride.ForceSystemAutoRotate -> {
                rotationApplier.forceSystemAutoRotate()
            }

            EffectiveForegroundOverride.LockCurrent -> {
                val liveNow = displayOrientationProvider?.invoke() ?: _currentOrientation.value
                rotationApplier.applyForceFixedOrientation(liveNow)
            }

            is EffectiveForegroundOverride.ForceFixed -> {
                val owner = currentForegroundPackage
                val target = desiredOverride.orientation
                // Show the requested rule in the UI/tile, retaining the AI result only for exit.
                if (beforeFixed == null) {
                    beforeFixed = PreviousControl(
                        orientation = _currentOrientation.value,
                        yielded = _isYieldedToSystem.value,
                        faceVerified = hasFaceVerifiedControl
                    )
                }
                _currentOrientation.value = target
                _isYieldedToSystem.value = false
                fixedGuard.clear()
                rotationApplier.applyForceFixedOrientation(target)
                fixedGuard.start(
                    packageName = owner,
                    target = target,
                    isEligible = {
                        currentForegroundPackage == owner && _activeForegroundOverride.value == desiredOverride &&
                            preconditions.isScreenInteractive() && !preconditions.isKeyguardLocked()
                    },
                    needsReassert = {
                        // Always ask the actual fixed backend, even when the screen is wrong:
                        // it may be different from the controller used by face recognition.
                        rotationApplier.needsForceFixedReassert(target) ?: (
                            rotationApplier.needsReassert(target) ||
                                (displayOrientationProvider != null && displayOrientationProvider.invoke() != target)
                            )
                    },
                    reassert = { rotationApplier.reassertForceFixedOrientation(target) }
                )
            }
        }
    }

    private fun leaveFixedRule() {
        fixedGuard.clear()
        val previous = beforeFixed ?: return
        beforeFixed = null
        _currentOrientation.value = previous.orientation
        _isYieldedToSystem.value = previous.yielded
        hasFaceVerifiedControl = previous.faceVerified
    }

    // Sensors can be parked for the entire rule. Neither old samples nor queued callbacks
    // may enable native auto-rotate on exit.
    private fun clearSuspendedMotion() {
        lastPitchNudgeAtMs = Long.MIN_VALUE
        isDeviceMoving = false
        posture.clearSuspendedMotion()
        uprightRescue.resetProgress()
    }

    private fun applyActiveFaceOrientation(orientation: ScreenOrientation) {
        if (isExplicitFaceRuleActive) {
            rotationApplier.applyForceFaceOrientation(orientation)
        } else {
            rotationApplier.applyOrientation(orientation)
        }
    }

    private fun needsActiveFaceReassert(desiredOrientation: ScreenOrientation): Boolean =
        if (isExplicitFaceRuleActive) {
            rotationApplier.needsForceFaceReassert(desiredOrientation)
        } else {
            rotationApplier.needsReassert(desiredOrientation)
        }

    private fun reapplyActiveFaceOrientation(actual: ScreenOrientation, desired: ScreenOrientation) {
        if (isExplicitFaceRuleActive) {
            rotationApplier.reapplyForceFaceOrientation(actual, desired)
        } else {
            rotationApplier.reapplyOrientation(actual, desired)
        }
    }

    private fun applyVerifiedLock() {
        when (_activeForegroundOverride.value) {
            EffectiveForegroundOverride.None -> applyActiveFaceOrientation(_currentOrientation.value)
            EffectiveForegroundOverride.LauncherWithdrawOverlayOnly ->
                rotationApplier.suspendForLauncher(lockNatural = false, coherentOrientation = _currentOrientation.value)
            EffectiveForegroundOverride.LauncherNaturalLock ->
                rotationApplier.suspendForLauncher(lockNatural = true, coherentOrientation = ScreenOrientation.PORTRAIT)
            else -> Unit // Explicit rules own the controller.
        }
    }

    private fun canUseGravityAlignedPassThrough(
        targetOrientation: ScreenOrientation,
        proposedGravity: ScreenOrientation?,
        isFlatPosture: Boolean,
        activeSettings: AppSettings,
        isBedOrHighPitch: Boolean = false
    ): Boolean = passThrough.canUse(
        targetOrientation = targetOrientation,
        currentOrientation = _currentOrientation.value,
        proposedGravity = proposedGravity,
        isFlatPosture = isFlatPosture,
        activeSettings = activeSettings,
        posture = posture,
        isExplicitFaceRuleActive = isExplicitFaceRuleActive,
        activeOverride = _activeForegroundOverride.value,
        currentIsNaturalLandscape = currentIsNaturalLandscape,
        canEnableSystemAutoRotate = preconditions.canEnableSystemAutoRotate(),
        isBedOrHighPitch = isBedOrHighPitch,
        currentIsLargeScreen = currentIsLargeScreen,
        isHomeDesktop = currentWindowCategory == WindowCategory.HOME_DESKTOP
    )

    /**
     * Ultra-lightweight 20 Hz continuous gravity tilt stream from [dev.rotateyes.sensor.GravityMonitor].
     *
     * Whenever Gravity-Aligned Pass-Through (`ACCELEROMETER_ROTATION = 1`) is active, pre-locks
     * `ACCELEROMETER_ROTATION = 0` at the current verified orientation the instant tilt crosses
     * 26°, fast-motion tilt crosses 16°, high-pitch/bed pitch is entered, or the phone tilts flat —
     * hundreds of milliseconds BEFORE Android's ~55°/300ms WindowOrientationListener can flash.
     */
    fun onLiveGravitySample(
        tiltFromCurrentDeg: Float,
        isFlat: Boolean,
        proposedGravity: ScreenOrientation?,
        continuousCcwDeg: Float = Float.NaN,
        unitZ: Float = 0f
    ) {
        if (_activeForegroundOverride.value.suspendsFaceProbes()) return
        posture.updateLiveSample(
            tiltFromCurrentDeg = tiltFromCurrentDeg,
            isFlat = isFlat,
            proposedGravity = proposedGravity,
            continuousCcwDeg = continuousCcwDeg,
            unitZ = unitZ
        )

        if (!passThrough.isActive) {
            val st = _state.value
            val activeIdle = st == ServiceState.IDLE_MONITORING ||
                st == ServiceState.COOLDOWN ||
                st == ServiceState.RECHECKING
            // Self-heal safety net: if a Rotateyes lock is stuck 180° opposite of clear upright
            // portrait gravity (e.g. accidentally flipped upside-down in a dark room), auto-arm
            // zero-camera upright rescue so sustained upright holding always recovers automatically.
            if (activeIdle &&
                !isFlat &&
                !uprightRescue.armed &&
                hasAppliedControl &&
                !_isYieldedToSystem.value &&
                proposedGravity != null &&
                proposedGravity == dev.rotateyes.core.display.DisplayGeometry.naturalUprightPortrait(currentIsNaturalLandscape) &&
                _currentOrientation.value == proposedGravity.opposite()
            ) {
                uprightRescue.arm()
            }
            val trigger = uprightRescue.evaluateSample(
                isActiveIdle = activeIdle,
                isDeviceMoving = isDeviceMoving,
                externalCameraBusy = cameraGuard.externalCameraBusy,
                suspendsFaceProbes = _activeForegroundOverride.value.suspendsFaceProbes(),
                hasActiveFollowUp = followUpScheduler.isFollowUpActive,
                isFlat = isFlat,
                proposedGravity = proposedGravity,
                continuousCcwDeg = continuousCcwDeg,
                unitZ = posture.lastKnownUnitZ,
                isRotation180Allowed = isRotation180Allowed(),
                currentIsNaturalLandscape = currentIsNaturalLandscape,
                curOrient = _currentOrientation.value,
                hasAppliedControl = hasAppliedControl,
                isYieldedToSystem = _isYieldedToSystem.value,
                settings = settings,
                isScreenUnlocked = { preconditions.isScreenInteractive() && !preconditions.isKeyguardLocked() },
                liveDisplayProvider = displayOrientationProvider
            )
            if (trigger != null) {
                applyUprightRescue(trigger)
            }
            return
        }

        if (!isServiceRunningActive() || _isYieldedToSystem.value || cameraGuard.externalCameraBusy) {
            return
        }

        if (passThrough.shouldPreLock(isFlat, posture.lastKnownUnitZ, tiltFromCurrentDeg, isDeviceMoving)) {
            passThrough.setMode(PassThroughMode.PRE_LOCKED)
            applyVerifiedLock()
        }
    }

    private fun applyUprightRescue(trigger: UprightRescueTrigger) {
        // Sustained steady upright posture confirmed over multiple samples — rescue a stuck
        // Rotateyes-owned non-portrait lock back to upright portrait with ZERO camera opens.
        // Never enable native AUTO=1 pass-through here without a verified face, so System Rotation
        // Lock preferences and subsequent side-lying tilts are never flashed sideways.
        val proposedGravity = trigger.target
        clearDarkBackoff()
        followUpScheduler.cancelFollowUp()
        val prevOrient = _currentOrientation.value
        val activeOv = _activeForegroundOverride.value
        _currentOrientation.value = proposedGravity
        passThrough.clear()
        val yieldAfterRescue = settings.fallbackPolicy == FallbackPolicy.YIELD_TO_SYSTEM &&
            activeOv == EffectiveForegroundOverride.None
        if (yieldAfterRescue) {
            hasAppliedControl = false
            hasFaceVerifiedControl = false
            _isYieldedToSystem.value = true
            reapplyWatchdog.clear()
            // Write upright orientation before yielding so Settings.System USER_ROTATION never stays
            // stranded at 180° upside-down if Android has System Rotation Lock or a bed deadzone.
            applyActiveFaceOrientation(proposedGravity)
            rotationApplier.yieldToSystem()
        } else {
            hasAppliedControl = true
            hasFaceVerifiedControl = false
            _isYieldedToSystem.value = false
            when (activeOv) {
                EffectiveForegroundOverride.LauncherNaturalLock -> {
                    reapplyWatchdog.clear()
                    rotationApplier.suspendForLauncher(lockNatural = true, coherentOrientation = ScreenOrientation.PORTRAIT)
                }
                EffectiveForegroundOverride.LauncherWithdrawOverlayOnly -> {
                    reapplyWatchdog.clear()
                    rotationApplier.suspendForLauncher(lockNatural = false, coherentOrientation = proposedGravity)
                }
                else -> {
                    val liveDisplay = trigger.liveDisplay
                    if (liveDisplay != null && liveDisplay != proposedGravity && prevOrient == proposedGravity) {
                        reapplyActiveFaceOrientation(liveDisplay, proposedGravity)
                    } else {
                        applyActiveFaceOrientation(proposedGravity)
                    }
                    if (displayOrientationProvider != null) {
                        startPendingReapplyWatchdog(proposedGravity)
                    } else {
                        reapplyWatchdog.clear()
                    }
                }
            }
        }
        if (_state.value == ServiceState.RECHECKING) {
            _state.value = ServiceState.IDLE_MONITORING
        }
        onAnchorAcknowledged?.invoke()
        val summary = "暗光低置信度防烂尾兜底：重力连续确认直立（倾角 ${"%.1f".format(trigger.tiltFromTargetDeg)}°），零前摄自动回正至 ${proposedGravity.shortLabelForDisplay(currentIsNaturalLandscape)}"
        publishSkipReport(
            triggerReason = TriggerReason.GRAVITY_CHANGE,
            proposedGravity = proposedGravity,
            previousOrientation = prevOrient,
            appliedOrientation = proposedGravity,
            summary = summary,
            yieldedToSystem = yieldAfterRescue,
            meanLuma = _lastReport.value?.meanLuma ?: 0f
        )
    }

    /**
     * Lightweight hint triggered by [android.hardware.display.DisplayManager.DisplayListener]
     * (e.g. display mode/refresh/fold change when switching from portrait-locked launcher to a rotatable app).
     * Zero camera opens: if a prior verified orientation was blocked, immediately re-checks and nudges it.
     */
    fun onDisplayChangeHint() {
        when (_activeForegroundOverride.value) {
            is EffectiveForegroundOverride.ForceFixed -> {
                fixedGuard.checkNow()
                return
            }
            EffectiveForegroundOverride.ForceSystemControl -> {
                if (rotationApplier.needsForceSystemControlReassert()) {
                    rotationApplier.forceSystemControl()
                }
                return
            }
            else -> Unit
        }
        // Keep _currentOrientation synchronized with Android whenever Android is in charge
        // (yielded to system, uncontrolled, or native pass-through) so GravityMonitor hysteresis
        // and UI status never lag behind reality. If Android rotated the display while pass-through
        // was active, clear pass-through and revoke face-verified status so the OS-chosen direction
        // can NEVER masquerade as a face-verified lock!
        if (_isYieldedToSystem.value || !hasAppliedControl || passThrough.isActive) {
            displayOrientationProvider?.invoke()?.let { live ->
                if (live != _currentOrientation.value) {
                    _currentOrientation.value = live
                    if (passThrough.isActive) {
                        passThrough.clear()
                        hasFaceVerifiedControl = false
                    }
                }
            }
        }
        reapplyWatchdog.checkOnDisplayHint(
            displayOrientationProvider = displayOrientationProvider,
            isEligible = ::isWatchdogEligible,
            explicitFaceActiveAndControlled = isExplicitFaceRuleActive && hasAppliedControl,
            currentOrientation = _currentOrientation.value,
            hasWindowObserver = preconditions::hasWindowObserver,
            reapply = ::reapplyActiveFaceOrientation
        )
    }

    /**
     * Real-time external front-camera occupation hook (selfie camera, face payment / KYC liveness,
     * video calls). Strictly avoids competing for camera hardware, applies [CameraBusyPolicy], and
     * automatically schedules a single clean recovery recheck once the external app releases the camera.
     */
    fun onExternalCameraBusyChanged(busy: Boolean, proposedGravity: ScreenOrientation? = null) {
        val currentState = _state.value
        if (!isServiceRunningActive(currentState)) {
            cameraGuard.externalCameraBusy = busy
            return
        }

        cameraGuard.externalCameraBusy = busy
        // Camera ownership must not undo a fixed/whitelisted rule or schedule a capture in it.
        if (_activeForegroundOverride.value.suspendsFaceProbes()) return
        val activeSettings = settings

        if (busy) {
            unlockCameraBusyCheckJob?.cancel()
            unlockCameraBusyCheckJob = null
            cameraGuard.snapshotOnBusy(posture)
            cancelPendingWork(preserveUnlock = true)
            _state.value = ServiceState.IDLE_MONITORING

            // Lockscreen Face Unlock briefly grabs the front camera right before entering Home.
            // Do NOT yieldToSystem() while keyguard is locked, otherwise ACCELEROMETER_ROTATION flips
            // back to 1 right before the user taps an App -> instant landscape flash!
            if (preconditions.isKeyguardLocked()) {
                return
            }

            val curOrient = _currentOrientation.value
            val wasPassThrough = passThrough.isActive
            passThrough.clear()
            val summary = if (activeSettings.cameraBusyPolicy == CameraBusyPolicy.YIELD_TO_SYSTEM) {
                beforeFixed = if (holdingFixedInRecents) beforeFixed?.copy(yielded = true) else null
                rotationApplier.yieldToSystem()
                _isYieldedToSystem.value = true
                hasAppliedControl = false
                hasFaceVerifiedControl = false
                displayOrientationProvider?.invoke()?.let { _currentOrientation.value = it }
                "前摄正被其他应用占用（自拍/刷脸/通话），已避让并交还系统原生控制"
            } else {
                if (wasPassThrough || (!hasAppliedControl && !_isYieldedToSystem.value)) {
                    applyVerifiedLock()
                    hasAppliedControl = true
                }
                "前摄正被其他应用占用（自拍/刷脸/通话），已避让并保持 ${curOrient.shortLabelForDisplay(currentIsNaturalLandscape)}"
            }

            publishSkipReport(
                triggerReason = TriggerReason.POSTURE_SETTLED,
                proposedGravity = proposedGravity,
                previousOrientation = curOrient,
                appliedOrientation = _currentOrientation.value,
                summary = summary,
                yieldedToSystem = _isYieldedToSystem.value
            )
        } else {
            unlockCameraBusyCheckJob?.cancel()
            unlockCameraBusyCheckJob = null
            val effectiveGravityNow = proposedGravity ?: posture.lastKnownGravity
            val drift = cameraGuard.consumeReleaseDrift(effectiveGravityNow, posture)
            // External app released front camera -> schedule a single clean recovery probe after 450ms
            // when state may have drifted (yielded, fold pending, uncalibrated, moved/flat/gravity/display changed, or EXTREME).
            if (!preconditions.isScreenInteractive() || preconditions.isKeyguardLocked()) return
            if (currentState == ServiceState.CAPTURING || currentState == ServiceState.INFERRING) return
            // A live unlock timer already owns this release. After it fires, an
            // interrupted capture must still be resumed even on a stationary phone.
            if (followUpScheduler.hasActiveUnlockDeferTimer) return

            val curOrient = _currentOrientation.value
            val canSkipStationaryRecovery = !isDeviceMoving &&
                activeSettings.sensitivityProfile != SensitivityProfile.EXTREME &&
                !pendingFoldRecheck &&
                !followUpScheduler.pendingUnlockRecheck &&
                !_isYieldedToSystem.value &&
                hasAppliedControl &&
                !drift.movedWhileBusy &&
                !drift.postureChanged &&
                (displayOrientationProvider == null || displayOrientationProvider.invoke() == curOrient) &&
                !needsActiveFaceReassert(curOrient)
            if (canSkipStationaryRecovery) {
                if (!passThrough.isActive &&
                    hasFaceVerifiedControl &&
                    canUseGravityAlignedPassThrough(
                        targetOrientation = curOrient,
                        proposedGravity = effectiveGravityNow,
                        isFlatPosture = posture.lastKnownIsFlat,
                        activeSettings = activeSettings
                    )
                ) {
                    passThrough.setMode(PassThroughMode.ACTIVE)
                    reapplyWatchdog.clear()
                    rotationApplier.enableGravityAlignedPassThrough(curOrient)
                }
                return
            }

            // Keep the original release deadline through motion. A turn can supply its own
            // calibration, but a small return-to-start gesture cannot erase the recovery.
            cameraGuard.armRecoveryDeadline()
            if (!isDeviceMoving) resumeCameraRecovery(effectiveGravityNow)
        }
    }

    private fun resumeCameraRecovery(gravity: ScreenOrientation?) {
        val reason = when {
            pendingFoldRecheck -> TriggerReason.FOLD_STATE_CHANGED
            followUpScheduler.pendingUnlockRecheck -> TriggerReason.UNLOCK_RECHECK
            else -> TriggerReason.CAMERA_RELEASED_RECHECK
        }
        scheduleCalibration(reason, gravity ?: pendingFoldGravity, cameraGuard.remainingRecoveryMs())
    }

    /**
     * Public idempotent self-heal check callable from both [onMotionEvent] and interactive service
     * watchdogs/resume hooks. Recovers automatically from:
     * 1. Stuck [ServiceState.PAUSED_SCREEN_OFF] while screen is already awake & unlocked;
     * 2. Stalled [ServiceState.CAPTURING]/[ServiceState.INFERRING] or expired [ServiceState.COOLDOWN];
     * 3. Stale cached [ExternalCameraGuard.externalCameraBusy] when live Camera2 reports front camera available.
     */
    fun checkHealthSelfHeal(): Boolean {
        var currentState = _state.value
        if (currentState == ServiceState.STOPPED || currentState == ServiceState.DEGRADED) {
            return false
        }
        var healed = false
        if (currentState == ServiceState.PAUSED_SCREEN_OFF) {
            return if (preconditions.isScreenInteractive() && !preconditions.isKeyguardLocked()) {
                onScreenUnlocked(
                    proposedGravity = posture.lastKnownGravity,
                    deferIfMovingDelayMs = settings.sensitivityProfile.unlockSettleCheckMs
                )
                true
            } else {
                false
            }
        }
        if (currentWindowCategory == WindowCategory.NORMAL_APP && currentForegroundPackage.isNotBlank() &&
            currentRule() == AppRotationRule.FOLLOW_ROTATEYES &&
            (faceRuleOwner != null) != preconditions.canUseFaceRule()
        ) {
            syncForegroundOverrideState()
            return true
        }
        if ((currentState == ServiceState.CAPTURING || currentState == ServiceState.INFERRING) &&
            (probeJob?.isActive != true || probeStartedAtMs?.let { clockMs() - it > PROBE_STUCK_RECOVERY_MS } == true)
        ) {
            cancelPendingWork()
            _state.value = ServiceState.IDLE_MONITORING
            currentState = ServiceState.IDLE_MONITORING
            healed = true
        } else if (currentState == ServiceState.COOLDOWN &&
            clockMs() >= cooldownUntilMs &&
            probeJob?.isActive != true &&
            !followUpScheduler.isFollowUpActive
        ) {
            _state.value = ServiceState.IDLE_MONITORING
            healed = true
        }
        return onCameraAvailableHint() || healed
    }

    /** A release hint and the fallback health check share a single, idempotent recovery. */
    internal fun onCameraAvailableHint(): Boolean {
        if (!cameraGuard.externalCameraBusy || _activeForegroundOverride.value.suspendsFaceProbes() ||
            !isServiceRunningActive() || !preconditions.isFrontCameraAvailable()
        ) return false
        onExternalCameraBusyChanged(busy = false, proposedGravity = posture.lastKnownGravity)
        return true
    }

    /**
     * Primary V0.3+ sensor entrypoint driven by [dev.rotateyes.core.motion.MotionSettlementTracker].
     * Holds off while the phone is moving, probes once truly still, defers settlements that arrive
     * during cooldown instead of dropping them, and stays 100% quiet once settled.
     */
    fun onMotionEvent(event: MotionEvent) {
        if (_state.value == ServiceState.STOPPED || _state.value == ServiceState.DEGRADED) return
        // Moving events can arrive at 20 Hz. Check Camera2 on settlement, pitch-nudge, and the
        // service heartbeat, never continuously while another app is using the front camera.
        if (event is MotionEvent.Settled || event is MotionEvent.PitchNudge || _state.value == ServiceState.PAUSED_SCREEN_OFF) {
            checkHealthSelfHeal()
        }
        val currentState = _state.value
        if (currentState == ServiceState.PAUSED_SCREEN_OFF) return

        // While another app (selfie/payment/video call) owns the front camera OR a per-app
        // whitelist/fixed-direction rule is active, stay strictly hands-off (0 wasted camera wakes).
        if (_activeForegroundOverride.value.suspendsFaceProbes()) {
            if (event !is MotionEvent.Moving) fixedGuard.checkNow()
            return
        }
        if (cameraGuard.externalCameraBusy) {
            val isMovingEvent = cameraGuard.recordMotionDuringBusy(event)
            if (isMovingEvent) {
                motionGeneration++
                isDeviceMoving = true
            } else {
                isDeviceMoving = false
            }
            return
        }

        when (event) {
            is MotionEvent.PitchNudge -> handlePitchNudge(event, currentState)
            is MotionEvent.Moving -> handleMoving(event, currentState)
            is MotionEvent.Settled -> handleSettled(event, currentState)
        }
    }

    private fun handlePitchNudge(event: MotionEvent.PitchNudge, currentState: ServiceState) {
        if (!settings.pitchNudgeEnabled) return
        val nudgeIsFlat = event.isFaceUpFlat || event.isFaceDownFlat
        // When already face-verified and aligned with unambiguous non-flat, non-overhead gravity,
        // ignore weak perpendicular-axis ripples (e.g. two-thumb typing rocking a wide unfolded
        // tablet around ±Y while holding upright Portrait 0°). Crisp nudges and any misaligned /
        // side-lying / flat / overhead gestures still fire with zero latency.
        if (hasAppliedControl &&
            hasFaceVerifiedControl &&
            !_isYieldedToSystem.value &&
            !nudgeIsFlat &&
            kotlin.math.abs(posture.lastKnownUnitZ) < 0.72f &&
            event.proposedGravity != null &&
            _currentOrientation.value == event.proposedGravity
        ) {
            val expectedAxis = when (_currentOrientation.value) {
                ScreenOrientation.PORTRAIT -> dev.rotateyes.core.motion.PitchNudgeAxis.X_POS
                ScreenOrientation.REVERSE_PORTRAIT -> dev.rotateyes.core.motion.PitchNudgeAxis.X_NEG
                ScreenOrientation.LANDSCAPE -> dev.rotateyes.core.motion.PitchNudgeAxis.Y_NEG
                ScreenOrientation.REVERSE_LANDSCAPE -> dev.rotateyes.core.motion.PitchNudgeAxis.Y_POS
            }
            if (event.detection.axis != expectedAxis &&
                (event.detection.pitchAngleDeg < 14f || event.detection.peakSpeedDegPerSec < 85f)
            ) {
                return
            }
        }
        clearDarkBackoff()
        uprightRescue.disarm()
        followUpScheduler.cancelUnlockDeferral()
        isDeviceMoving = false
        posture.updateSettledOrNudge(nudgeIsFlat, event.proposedGravity)
        if (currentState == ServiceState.CAPTURING || currentState == ServiceState.INFERRING) {
            // A frame taken before the gesture cannot satisfy a deliberate recalibration.
            // Keep only the latest request, never open a second camera in parallel.
            if (!_isDebugCaptureRunning.value && settings.pitchNudgeEnabled) {
                pendingNudge = event
                deferredSettledEvent = null
                // Unlike ordinary movement this supersedes even a clear normal frame.
                probeWork?.takeIf { it.isActive }?.cancel(ReplacedByGesture())
            }
            return
        }
        followUpScheduler.cancelFollowUp()
        debouncer.cancel()
        deferredSettledEvent = null
        pendingFoldRecheck = false
        pendingFoldGravity = null
        lastPitchNudgeAtMs = clockMs()
        onAnchorAcknowledged?.invoke()
        launchProbe(
            reason = TriggerReason.PITCH_NUDGE,
            proposedGravity = event.proposedGravity,
            includeDebugImage = false,
            settleContext = SettleContext(
                proposedGravity = event.proposedGravity,
                delta3DDeg = event.detection.pitchAngleDeg,
                pitchDeltaDeg = event.detection.pitchAngleDeg,
                isBedPosture = event.isBedPosture,
                allowConfirmation = false,
                isFaceUpFlat = event.isFaceUpFlat
            )
        )
    }

    private fun handleMoving(event: MotionEvent.Moving, currentState: ServiceState) {
        // Keep PitchNudgeDetector's snappy 38°/s settle trigger untouched while ignoring
        // brief wrist-recoil tail Moving (<22° & <65°/s) within 260ms so dark rescue is not killed.
        val isPitchNudgeTailBounce = lastPitchNudgeAtMs != Long.MIN_VALUE &&
            (clockMs() - lastPitchNudgeAtMs) in 0L..PITCH_NUDGE_TAIL_GUARD_MS &&
            event.peakExcursionDeg < PITCH_NUDGE_TAIL_MAX_EXCURSION_DEG &&
            event.speedDegPerSec < PITCH_NUDGE_TAIL_MAX_SPEED_DEG_PER_SEC
        if (isPitchNudgeTailBounce) return
        lastPitchNudgeAtMs = Long.MIN_VALUE
        motionGeneration++
        isDeviceMoving = true
        uprightRescue.resetProgress()
        followUpScheduler.cancelFollowUp()
        debouncer.cancel()
        deferredSettledEvent = null
        invalidateRescue()
        if (currentState == ServiceState.IDLE_MONITORING || currentState == ServiceState.RECHECKING) {
            _state.value = ServiceState.DEBOUNCING
        }
    }

    private fun handleSettled(event: MotionEvent.Settled, currentState: ServiceState) {
        lastPitchNudgeAtMs = Long.MIN_VALUE
        isDeviceMoving = false
        val settledIsFlat = event.isFaceUpFlat || event.isFaceDownFlat
        posture.updateSettledOrNudge(settledIsFlat, event.proposedGravity)

        // If a foldable fold/unfold transition occurred while hands were moving, ALWAYS
        // run a clean FOLD_STATE_CHANGED probe once hands settle — even if the user kept
        // the exact same posture (0° rotation delta) and gravity bucket didn't change!
        if (pendingFoldRecheck) {
            if (currentState == ServiceState.CAPTURING || currentState == ServiceState.INFERRING) {
                pendingFoldGravity = event.proposedGravity ?: pendingFoldGravity
                return
            }
            val grav = event.proposedGravity ?: pendingFoldGravity
            pendingFoldRecheck = false
            pendingFoldGravity = null
            followUpScheduler.cancelUnlockDeferral()
            followUpScheduler.cancelFollowUp()
            debouncer.cancel()
            deferredSettledEvent = null
            onAnchorAcknowledged?.invoke()
            launchProbe(
                reason = TriggerReason.FOLD_STATE_CHANGED,
                proposedGravity = grav,
                includeDebugImage = false,
                settleContext = SettleContext(
                    proposedGravity = grav,
                    delta3DDeg = event.delta3DDeg,
                    pitchDeltaDeg = event.pitchDeltaDeg,
                    isBedPosture = event.isBedPosture,
                    allowConfirmation = false,
                    isFaceUpFlat = event.isFaceUpFlat,
                    isHighPitch = event.isHighPitch,
                    isOverheadBed = event.isOverheadBed
                )
            )
            return
        }

        // Pocket-pull unlock deferral: hands settled after biometric unlock -> run the
        // single clean UNLOCK_RECHECK probe now instead of wasting a blind mid-air frame.
        if (followUpScheduler.pendingUnlockRecheck &&
            currentState != ServiceState.CAPTURING && currentState != ServiceState.INFERRING
        ) {
            val targetGravity = event.proposedGravity
                ?: followUpScheduler.unlockDeferProposedGravity
                ?: posture.lastKnownGravity
            followUpScheduler.cancelUnlockDeferral()
            followUpScheduler.cancelFollowUp()
            debouncer.cancel()
            deferredSettledEvent = null
            onAnchorAcknowledged?.invoke()
            launchProbe(
                reason = TriggerReason.UNLOCK_RECHECK,
                proposedGravity = targetGravity,
                includeDebugImage = false,
                settleContext = SettleContext(
                    proposedGravity = targetGravity,
                    delta3DDeg = event.delta3DDeg,
                    pitchDeltaDeg = event.pitchDeltaDeg,
                    isBedPosture = event.isBedPosture,
                    allowConfirmation = false,
                    isFaceUpFlat = event.isFaceUpFlat,
                    isHighPitch = event.isHighPitch,
                    isOverheadBed = event.isOverheadBed
                )
            )
            return
        }

        val activeSettings = settings
        val curOrient = _currentOrientation.value
        val liveDisplayOrient = displayOrientationProvider?.invoke() ?: curOrient
        val scene = currentForegroundScene(liveDisplayOrient)
        val decision = MotionTriggerPolicy.evaluateSettled(
            event = event,
            scene = scene,
            settings = activeSettings,
            currentOrientation = curOrient,
            liveDisplayOrientation = liveDisplayOrient,
            hasAppliedControl = hasAppliedControl,
            isYieldedToSystem = _isYieldedToSystem.value,
            inDarkBackoff = isInDarkBackoff(),
            hasFaceVerifiedControl = hasFaceVerifiedControl,
            isNaturalLandscape = currentIsNaturalLandscape
        )

        if (!decision.shouldTrigger) {
            if (cameraGuard.hasPendingRecovery) {
                resumeCameraRecovery(event.proposedGravity)
                return
            }
            if (decision.shouldAcknowledgeAnchor) {
                onAnchorAcknowledged?.invoke()
            }
            // Two zero-camera pass-through resume paths when the phone settles upright/tilted
            // with gravity strictly matching the already face-verified orientation:
            // 1) Brief tilt pre-locked AUTO=0 and returned to the same Face==Gravity posture;
            // 2) Phone was previously verified flat on a desk (WITHHELD_FLAT)
            //    and user gently lifted/propped it up so Bilibili/video auto-rotate works again!
            if (passThrough.canResumeOnSettle &&
                hasAppliedControl &&
                hasFaceVerifiedControl &&
                !isInDarkBackoff() &&
                !_isYieldedToSystem.value &&
                !isDeviceMoving &&
                liveDisplayOrient == curOrient &&
                canUseGravityAlignedPassThrough(
                    targetOrientation = curOrient,
                    proposedGravity = event.proposedGravity ?: posture.lastKnownGravity,
                    isFlatPosture = settledIsFlat,
                    activeSettings = activeSettings,
                    isBedOrHighPitch = event.isOverheadBed || event.isHighPitch
                )
            ) {
                passThrough.setMode(PassThroughMode.ACTIVE)
                reapplyWatchdog.clear()
                rotationApplier.enableGravityAlignedPassThrough(curOrient)
            }
            if (currentState == ServiceState.DEBOUNCING) {
                _state.value = ServiceState.IDLE_MONITORING
            }
            return
        }

        if (currentState == ServiceState.CAPTURING ||
            currentState == ServiceState.INFERRING ||
            currentState == ServiceState.COOLDOWN ||
            clockMs() < cooldownUntilMs
        ) {
            deferredSettledEvent = event
            if (currentState == ServiceState.CAPTURING || currentState == ServiceState.INFERRING) {
                invalidateRescue()
            } else if (probeJob?.isActive != true) {
                val remainingMs = (cooldownUntilMs - clockMs()).coerceAtLeast(0L)
                followUpScheduler.scheduleCooldownDeferredDrain(
                    remainingMs = remainingMs,
                    onEnterCooldown = { _state.value = ServiceState.COOLDOWN },
                    onExpired = {
                        val pending = deferredSettledEvent
                        deferredSettledEvent = null
                        if (_state.value == ServiceState.COOLDOWN) {
                            if (pending != null) dispatchSettledProbe(pending)
                            else _state.value = ServiceState.IDLE_MONITORING
                        }
                    }
                )
            }
            return
        }

        dispatchSettledProbe(event, allowConfirmationOverride = decision.allowConfirmation)
    }

    private fun dispatchSettledProbe(
        event: MotionEvent.Settled,
        allowConfirmationOverride: Boolean? = null
    ) {
        followUpScheduler.cancelFollowUp()
        debouncer.cancel()
        onAnchorAcknowledged?.invoke()
        val allowConfirm = allowConfirmationOverride
            ?: (!isLandscapeCoarseMotionActive && settings.sensitivityProfile.allowConfirmRecheck)
        launchProbe(
            reason = TriggerReason.POSTURE_SETTLED,
            proposedGravity = event.proposedGravity,
            includeDebugImage = false,
            settleContext = SettleContext(
                proposedGravity = event.proposedGravity,
                delta3DDeg = event.delta3DDeg,
                pitchDeltaDeg = event.pitchDeltaDeg,
                isBedPosture = event.isBedPosture,
                allowConfirmation = allowConfirm,
                isFaceUpFlat = event.isFaceUpFlat,
                isHighPitch = event.isHighPitch,
                isOverheadBed = event.isOverheadBed,
                gravityBucketChanged = event.gravityBucketChanged
            )
        )
    }

    /**
     * Legacy gravity-bucket-only entrypoint preserved for unit tests and direct fallback callers.
     */
    fun onGravityCandidate(candidate: ScreenOrientation) {
        if (_activeForegroundOverride.value is EffectiveForegroundOverride.ForceFixed) {
            fixedGuard.checkNow()
            return
        }
        val currentState = _state.value
        if (currentState != ServiceState.IDLE_MONITORING && currentState != ServiceState.DEBOUNCING) {
            return
        }
        if (cameraGuard.externalCameraBusy || _activeForegroundOverride.value.suspendsFaceProbes()) {
            return
        }
        if (candidate == _currentOrientation.value) {
            if (currentState == ServiceState.DEBOUNCING) {
                debouncer.cancel()
                _state.value = ServiceState.IDLE_MONITORING
            }
            return
        }
        if (clockMs() < cooldownUntilMs) return
        debouncer.schedule(
            candidate = candidate,
            debounceDurationMs = settings.debounceMs,
            onEnterDebouncing = { _state.value = ServiceState.DEBOUNCING },
            onFire = { firedCandidate ->
                launchProbe(
                    reason = TriggerReason.GRAVITY_CHANGE,
                    proposedGravity = firedCandidate,
                    includeDebugImage = false,
                    settleContext = null
                )
            }
        )
    }

    fun triggerManualProbe(
        reason: TriggerReason,
        proposedGravity: ScreenOrientation? = null,
        includeDebugImage: Boolean = false,
        bypassCooldown: Boolean = true
    ) {
        // An explicit application has already calibrated on entry. The service's
        // delayed startup alarm must not take a second shot or wake the standby mode.
        if (reason == TriggerReason.SERVICE_STARTED && (restrictToFaceRules || faceRuleOwner != null)) return
        if (_activeForegroundOverride.value is EffectiveForegroundOverride.ForceFixed) {
            fixedGuard.checkNow()
            return
        }
        val currentState = _state.value
        if (currentState == ServiceState.CAPTURING || currentState == ServiceState.INFERRING ||
            _isDebugCaptureRunning.value
        ) {
            return
        }
        if (reason != TriggerReason.MANUAL_DEBUG &&
            (!isServiceRunningActive(currentState) || _activeForegroundOverride.value.suspendsFaceProbes())
        ) {
            return
        }
        if (!bypassCooldown && clockMs() < cooldownUntilMs) return
        if (reason != TriggerReason.MANUAL_DEBUG) {
            clearDarkBackoff()
            followUpScheduler.cancelUnlockDeferral()
        }
        debouncer.cancel()
        followUpScheduler.cancelFollowUp()
        deferredSettledEvent = null
        if (reason != TriggerReason.MANUAL_DEBUG) {
            onAnchorAcknowledged?.invoke()
        }
        launchProbe(reason, proposedGravity, includeDebugImage, settleContext = null)
    }

    private fun launchProbe(
        reason: TriggerReason,
        proposedGravity: ScreenOrientation?,
        includeDebugImage: Boolean,
        settleContext: SettleContext?
    ) {
        val prevState = _state.value
        val isDebug = reason == TriggerReason.MANUAL_DEBUG
        val curOrientationVerified = !isDebug &&
            hasAppliedControl &&
            hasFaceVerifiedControl &&
            !_isYieldedToSystem.value &&
            !passThrough.isActive
        val curOrientation = if (!curOrientationVerified) {
            displayOrientationProvider?.invoke() ?: _currentOrientation.value
        } else {
            _currentOrientation.value
        }
        val requestSettings = settings
        val recoveringCamera = cameraGuard.hasPendingRecovery
        cameraGuard.clearRecovery()
        val standaloneDiagnostic = isDebug && !isServiceRunningActive(prevState)

        if (!isDebug && (_activeForegroundOverride.value.suspendsFaceProbes() ||
                (restrictToFaceRules && faceRuleOwner == null))
        ) return
        if (!checkProbePreconditions(
                reason = reason,
                isDebug = isDebug,
                standaloneDiagnostic = standaloneDiagnostic,
                proposedGravity = proposedGravity,
                curOrientation = curOrientation,
                requestSettings = requestSettings,
                recoveringCamera = recoveringCamera,
                settleContext = settleContext
            )
        ) {
            return
        }

        if (reason == TriggerReason.FOLD_STATE_CHANGED) {
            // Clear BEFORE executing so a second fold/unfold mid-capture re-arms pendingFoldRecheck!
            pendingFoldRecheck = false
            pendingFoldGravity = null
        }

        probeJob?.cancel()
        // A timed calibration may run before any settlement. Freeze the signed gravity
        // evidence at capture time so a later movement cannot reclassify this frame.
        val contextAtStart = if (settleContext != null && !settleContext.isFaceUpFlat &&
            !isDeviceMoving && (reason == TriggerReason.UNLOCK_RECHECK ||
                reason == TriggerReason.CAMERA_RELEASED_RECHECK || reason == TriggerReason.FOLD_STATE_CHANGED) &&
            isFaceUpDesk?.invoke() == true
        ) settleContext.copy(isFaceUpFlat = true, proposedGravity = null) else settleContext
        // Only follow-ups of this particular settlement inherit its rescue attempt.
        // A new motion, camera release or fold has its own context.
        // Confirmation checks skip Stage 4B camera reopens on Tiers 1-4 (zero-reopen Stage 4A still applies).
        val allowDarkRescueBurst = contextAtStart?.rescueConsumed != true &&
            reason != TriggerReason.POST_SETTLE_RETRY &&
            (reason != TriggerReason.POST_SETTLE_CONFIRM || requestSettings.sensitivityProfile.allowDarkBurstOnConfirm)
        val wasVerifiedBeforeProbe = hasAppliedControl && hasFaceVerifiedControl && !_isYieldedToSystem.value
        val startVisit = foregroundVisit
        if (reason == TriggerReason.UNLOCK_RECHECK) followUpScheduler.pendingUnlockRecheck = true
        val startMotionGen = motionGeneration
        val startPreviewGeneration = previewGeneration
        val startedAtMs = clockMs()
        probeStartedAtMs = startedAtMs

        // Publish ownership before running the executor, including on Dispatchers.Main.immediate.
        // A standalone diagnostic must never masquerade as a running foreground service.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            // Track any RGBA debug preview allocated by the pipeline outside withTimeout so even a
            // timeout/cancellation between transfer() and return scrubs the pixel array deterministically.
            val createdDebugPreview = java.util.concurrent.atomic.AtomicReference<ByteArray?>(null)
            try {
                if (!standaloneDiagnostic) _state.value = ServiceState.CAPTURING
                val execResult = runProbeExecutor(
                    reason = reason,
                    isDebug = isDebug,
                    standaloneDiagnostic = standaloneDiagnostic,
                    proposedGravity = proposedGravity,
                    curOrientation = curOrientation,
                    curOrientationVerified = curOrientationVerified,
                    requestSettings = requestSettings,
                    includeDebugImage = includeDebugImage,
                    contextAtStart = contextAtStart,
                    allowDarkRescueBurst = allowDarkRescueBurst,
                    startVisit = startVisit,
                    startMotionGen = startMotionGen,
                    onDebugPreviewCreated = { bytes ->
                        createdDebugPreview.getAndSet(bytes)?.let { prev ->
                            if (prev !== bytes) prev.fill(0)
                        }
                    }
                )

                if (!isActive || probeJob !== coroutineContext[Job]) {
                    execResult?.debugRgbaBytes?.fill(0)
                    return@launch
                }
                // A cancelled enhancement falls back to the original miss and reports
                // usedDarkRescue=false. Never let that stale evidence authorize a yield,
                // cooldown or dark backoff for a new motion. A clear ordinary face can
                // still transfer across ordinary windows and motion as before.
                fun staleEvidence(result: ProbeExecutionResult): Boolean =
                    (result.usedDarkRescue || result.outcome !is ProbeOutcome.FaceMatched) &&
                        (startVisit != foregroundVisit || startMotionGen != motionGeneration ||
                            deferredSettledEvent != null)

                val visitChanged = startVisit != foregroundVisit
                val willDiscard = execResult == null || (!isDebug && (pendingNudge != null || staleEvidence(execResult)))
                val touchedCamera = execResult == null || execResult.darkBurstAttempted || execResult.captureMs > 0L
                val hasImmediateFollowOn = pendingNudge != null || deferredSettledEvent != null || visitChanged
                if (!isDebug && willDiscard && touchedCamera) {
                    cameraGuard.markOwnCameraHandoffWindow()
                    if (hasImmediateFollowOn) {
                        // Availability can lag cancellation. Wait only for our own busy
                        // edge when another capture or app-rule handoff may immediately follow.
                        execResult?.debugRgbaBytes?.fill(0)
                        preconditions.awaitOwnCameraHandoff()
                        if (!isActive || probeJob !== coroutineContext[Job]) return@launch
                    }
                }
                if (!isDebug && faceRuleOwner != null && !preconditions.canUseFaceRule()) {
                    execResult?.debugRgbaBytes?.fill(0)
                    syncForegroundOverrideState()
                    return@launch
                }
                val nudge = pendingNudge
                pendingNudge = null
                // Recheck after the suspending camera handoff. The latest motion wins.
                if (execResult == null || (!isDebug && (nudge != null || staleEvidence(execResult)))) {
                    execResult?.debugRgbaBytes?.fill(0)
                    val pending = nudge ?: deferredSettledEvent
                    deferredSettledEvent = null
                    val activeScreen = preconditions.isScreenInteractive() && !preconditions.isKeyguardLocked()
                    if (reason == TriggerReason.UNLOCK_RECHECK && pending == null && !isDeviceMoving) {
                        // Never strand IDLE_MONITORING with pendingUnlockRecheck=true and no owner.
                        followUpScheduler.pendingUnlockRecheck = false
                    }
                    // If a fold calibration was discarded as stale, either wait for the active motion
                    // or camera release to execute it, or schedule a coalesced fold follow-up now.
                    var rescheduleFoldNow = false
                    if (reason == TriggerReason.FOLD_STATE_CHANGED && pending == null) {
                        if (_activeForegroundOverride.value.suspendsFaceProbes()) {
                            pendingFoldRecheck = false
                            pendingFoldGravity = null
                        } else {
                            pendingFoldRecheck = true
                            pendingFoldGravity = posture.lastKnownGravity ?: proposedGravity
                            if (!isDeviceMoving && !cameraGuard.externalCameraBusy && activeScreen) {
                                rescheduleFoldNow = true
                            }
                        }
                    }
                    _state.value = if (pending == null && isDeviceMoving) {
                        ServiceState.DEBOUNCING
                    } else {
                        ServiceState.IDLE_MONITORING
                    }
                    if (probeJob === coroutineContext[Job]) probeJob = null
                    when {
                        pending != null -> onMotionEvent(pending)
                        rescheduleFoldNow -> scheduleFoldRecheckFollowUp(pendingFoldGravity)
                    }
                    return@launch
                }

                if (!isDebug && execResult.meanLuma.isFinite()) {
                    when {
                        execResult.meanLuma in DARK_ROOM_MEMORY_MIN_LUMA..DARK_ROOM_MEMORY_MAX_LUMA ->
                            recentDarkRoomAtMs = clockMs()
                        execResult.meanLuma >= DARK_ROOM_MEMORY_CLEAR_LUMA ->
                            recentDarkRoomAtMs = Long.MIN_VALUE
                    }
                }
                if (!standaloneDiagnostic) _state.value = ServiceState.INFERRING
                if (reason == TriggerReason.UNLOCK_RECHECK) followUpScheduler.pendingUnlockRecheck = false

                // A settings change during inference (e.g. disabling pass-through) takes effect now.
                val activeSettings = settings
                val evalIsFlat = contextAtStart?.isFaceUpFlat == true || posture.lastKnownIsFlat
                val evalProposedGravity = if (evalIsFlat) null else (proposedGravity ?: posture.lastKnownGravity)
                val eval = ProbeDecisionPolicy.evaluate(
                    reason = reason,
                    isDebug = isDebug,
                    execResult = execResult,
                    curOrientation = curOrientation,
                    proposedGravity = evalProposedGravity,
                    activeSettings = activeSettings,
                    contextAtStart = contextAtStart,
                    hasAppliedControl = hasAppliedControl,
                    isYieldedToSystem = _isYieldedToSystem.value,
                    currentIsNaturalLandscape = execResult.isNaturalLandscape,
                    isRotation180Allowed = isRotation180Allowed(),
                    hasFaceVerifiedControl = hasFaceVerifiedControl
                )
                val decision = eval.action
                val (yieldedNow, finalSummary) = applyProbeDecision(
                    decision = decision,
                    reason = reason,
                    isDebug = isDebug,
                    execResult = execResult,
                    curOrientation = curOrientation,
                    proposedGravity = evalProposedGravity,
                    activeSettings = activeSettings,
                    contextAtStart = contextAtStart,
                    eval = eval
                )
                updatePostProbeTrackers(
                    isDebug = isDebug,
                    execResult = execResult,
                    activeSettings = activeSettings,
                    contextAtStart = contextAtStart,
                    eval = eval
                )
                val publishedPreview = publishProbeReport(
                    preserveRescuedReport = eval.preserveRescuedReport,
                    isDebug = isDebug,
                    includeDebugImage = includeDebugImage,
                    startPreviewGeneration = startPreviewGeneration,
                    reason = reason,
                    proposedGravity = proposedGravity,
                    curOrientation = curOrientation,
                    appliedOrientation = decision.targetOrientation,
                    startedAtMs = startedAtMs,
                    execResult = execResult,
                    finalSummary = finalSummary,
                    yieldedNow = yieldedNow
                )
                if (publishedPreview != null) {
                    createdDebugPreview.compareAndSet(publishedPreview, null)
                }

                if (standaloneDiagnostic) return@launch
                if (_state.value == ServiceState.PAUSED_SCREEN_OFF || _state.value == ServiceState.STOPPED) {
                    return@launch
                }

                // If a fold/unfold transition arrived while this probe was in flight, immediately
                // schedule the fresh FOLD_STATE_CHANGED probe on the new screen/camera without cooldown lag!
                if (pendingFoldRecheck) {
                    if (!cameraGuard.externalCameraBusy &&
                        !_activeForegroundOverride.value.suspendsFaceProbes() &&
                        preconditions.isScreenInteractive() &&
                        !preconditions.isKeyguardLocked()
                    ) {
                        scheduleFoldRecheckFollowUp(pendingFoldGravity)
                    } else {
                        _state.value = ServiceState.IDLE_MONITORING
                    }
                    return@launch
                }

                val followUpPlan = if (activeSettings.postSettleRecheckEnabled &&
                    contextAtStart != null &&
                    deferredSettledEvent == null &&
                    motionGeneration == startMotionGen &&
                    !isDeviceMoving
                ) {
                    val baseContext = contextAtStart.copy(
                        rescueConsumed = contextAtStart.rescueConsumed || execResult.usedDarkRescue,
                        alreadyVerifiedSameOrientation = wasVerifiedBeforeProbe && decision.targetOrientation == curOrientation
                    )
                    ProbeDecisionPolicy.computeFollowUpPlan(
                        outcome = execResult.outcome,
                        appliedOrientation = decision.targetOrientation,
                        meanLuma = execResult.meanLuma,
                        context = baseContext,
                        settings = activeSettings,
                        foregroundVisit = foregroundVisit,
                        fusedMultipleFrames = execResult.darkBurstAttempted && execResult.darkRescueFrames >= 2
                    )
                } else {
                    null
                }

                // Settings and window changes can retract the plan during cooldown as well
                // as during the subsequent delay, without cancelling the cooldown itself.
                followUpScheduler.scheduledFollowUp = followUpPlan
                val cooldownMs = activeSettings.cooldownMs
                cooldownUntilMs = clockMs() + cooldownMs
                _state.value = ServiceState.COOLDOWN
                delay(cooldownMs)

                if (_state.value != ServiceState.COOLDOWN) return@launch

                val pendingDeferred = deferredSettledEvent
                if (pendingDeferred != null) {
                    deferredSettledEvent = null
                    dispatchSettledProbe(pendingDeferred)
                    return@launch
                }

                if (isDeviceMoving) {
                    _state.value = ServiceState.DEBOUNCING
                    return@launch
                }

                if (followUpPlan != null &&
                    followUpScheduler.scheduledFollowUp === followUpPlan &&
                    motionGeneration == startMotionGen
                ) {
                    val remainingMs = (followUpPlan.totalDelayMs - cooldownMs).coerceAtLeast(100L)
                    scheduleFollowUp(followUpPlan, delayMs = remainingMs)
                    return@launch
                }

                _state.value = ServiceState.IDLE_MONITORING
            } finally {
                createdDebugPreview.getAndSet(null)?.fill(0)
            }
        }
        probeWork = null
        rescueWork = null
        probeJob = job
        _isDebugCaptureRunning.value = isDebug
        job.start()
    }

    /** Returns `true` if probe may proceed, or `false` if skipped/handled. */
    private fun checkProbePreconditions(
        reason: TriggerReason,
        isDebug: Boolean,
        standaloneDiagnostic: Boolean,
        proposedGravity: ScreenOrientation?,
        curOrientation: ScreenOrientation,
        requestSettings: AppSettings,
        recoveringCamera: Boolean,
        settleContext: SettleContext?
    ): Boolean {
        val permitted = preconditions.hasCameraPermission()
        if (!isDebug && !permitted && faceRuleOwner != null) {
            syncForegroundOverrideState()
            return false
        }
        if (isDebug && permitted) return true

        // Read the expensive Camera2 inventory once and only while unlocked.
        val interactive = preconditions.isScreenInteractive()
        val unlocked = interactive && !preconditions.isKeyguardLocked()
        val cameraBusyOnly = permitted && unlocked && !preconditions.isFrontCameraAvailable()
        val skipReason = when {
            !permitted -> "等待相机权限，跳过探测"
            !interactive -> "屏幕已熄灭，跳过探测"
            !unlocked -> "锁屏状态，避免与人脸解锁冲突"
            cameraBusyOnly -> "前摄正被其他应用占用，已避让"
            else -> null
        }
        if (skipReason == null) {
            cameraGuard.externalCameraBusy = false
            cameraGuard.clearOwnCameraHandoffWindow()
            return true
        }

        if (reason == TriggerReason.UNLOCK_RECHECK) {
            followUpScheduler.pendingUnlockRecheck = cameraBusyOnly && requestSettings.recheckOnUnlock
            if (followUpScheduler.pendingUnlockRecheck) cameraGuard.externalCameraBusy = true
        }
        val inOwnCameraHandoff = cameraBusyOnly && cameraGuard.isInOwnCameraHandoff()
        // Switching apps can cancel our own capture before Camera2 has released the
        // lens. Its release callback may be suppressed as self-capture. Let the
        // existing interactive health check recover this entry even when stationary.
        val busyRule = faceRuleOwner != null && reason == TriggerReason.APP_RULE
        if (cameraBusyOnly && (busyRule || recoveringCamera || inOwnCameraHandoff ||
                reason == TriggerReason.PITCH_NUDGE || reason == TriggerReason.FOLD_STATE_CHANGED)
        ) {
            cameraGuard.externalCameraBusy = true
            cameraGuard.movedDuringExternalCameraBusy = true
        }
        // During brief unlock Face-Auth HAL teardown, foldable inner/outer camera swap,
        // or our own recently cancelled capture handoff, keep existing rotation lock intact
        // instead of flipping ACCELEROMETER_ROTATION=1!
        val isTransientSystemHandoff = reason == TriggerReason.UNLOCK_RECHECK ||
            reason == TriggerReason.FOLD_STATE_CHANGED ||
            inOwnCameraHandoff
        if (reason == TriggerReason.FOLD_STATE_CHANGED && permitted) {
            pendingFoldRecheck = true
            pendingFoldGravity = proposedGravity ?: pendingFoldGravity
        }
        val effectiveReason = when {
            !permitted -> {
                if (hasAppliedControl || passThrough.isActive) {
                    reapplyWatchdog.clear()
                    passThrough.clear()
                    rotationApplier.yieldToSystem()
                    hasAppliedControl = false
                    hasFaceVerifiedControl = false
                    _isYieldedToSystem.value = true
                }
                skipReason
            }
            cameraBusyOnly &&
                !isTransientSystemHandoff &&
                requestSettings.cameraBusyPolicy == CameraBusyPolicy.YIELD_TO_SYSTEM -> {
                reapplyWatchdog.clear()
                passThrough.clear()
                beforeFixed = if (holdingFixedInRecents) beforeFixed?.copy(yielded = true) else null
                rotationApplier.yieldToSystem()
                _isYieldedToSystem.value = true
                hasAppliedControl = false
                hasFaceVerifiedControl = false
                displayOrientationProvider?.invoke()?.let { _currentOrientation.value = it }
                "前摄正被其他应用占用（自拍/刷脸/通话），已避让并交还系统原生控制"
            }
            cameraBusyOnly &&
                !isTransientSystemHandoff &&
                requestSettings.cameraBusyPolicy == CameraBusyPolicy.KEEP_LAST_ORIENTATION -> {
                if (passThrough.isActive) {
                    passThrough.clear()
                    applyVerifiedLock()
                    hasAppliedControl = true
                }
                skipReason
            }
            else -> skipReason
        }
        val skippedOutcome = ProbeOutcome.Skipped(effectiveReason)
        publishSkipReport(
            triggerReason = reason,
            proposedGravity = proposedGravity,
            previousOrientation = curOrientation,
            appliedOrientation = _currentOrientation.value,
            summary = effectiveReason,
            yieldedToSystem = _isYieldedToSystem.value
        )
        // If an earlier probeJob is still sleeping in COOLDOWN and we are leaving
        // COOLDOWN for IDLE_MONITORING or RECHECKING, cancel & clear it so subsequent
        // settled events arriving before cooldownUntilMs are never stranded.
        if (!standaloneDiagnostic && probeJob != null) {
            val staleProbe = probeJob
            probeJob = null
            staleProbe?.cancel()
        }
        // For brief unlock face-auth handoff, foldable camera swap, or our own slow-HAL
        // handoff, allow a gentle hardware recovery retry even when posture confirmation is OFF.
        if (cameraBusyOnly &&
            isTransientSystemHandoff &&
            settleContext != null
        ) {
            val plan = ProbeDecisionPolicy.computeFollowUpPlan(
                outcome = skippedOutcome,
                appliedOrientation = curOrientation,
                meanLuma = 0f,
                context = settleContext,
                settings = requestSettings,
                foregroundVisit = foregroundVisit
            )
            if (plan != null) {
                // Preserve handoff semantics on retries. A blocked fold retry must neither
                // yield nor trigger a second fold probe when the camera finally opens.
                scheduleFollowUp(plan.copy(reason = reason), delayMs = plan.totalDelayMs)
                return false
            }
        }
        if (!standaloneDiagnostic) {
            _state.value = ServiceState.IDLE_MONITORING
        }
        return false
    }

    private suspend fun runProbeExecutor(
        reason: TriggerReason,
        isDebug: Boolean,
        standaloneDiagnostic: Boolean,
        proposedGravity: ScreenOrientation?,
        curOrientation: ScreenOrientation,
        curOrientationVerified: Boolean,
        requestSettings: AppSettings,
        includeDebugImage: Boolean,
        contextAtStart: SettleContext?,
        allowDarkRescueBurst: Boolean,
        startVisit: Long,
        startMotionGen: Long,
        onDebugPreviewCreated: ((ByteArray) -> Unit)? = null
    ): ProbeExecutionResult? = try {
        withTimeout(PROBE_HARD_TIMEOUT_MS) {
            val work = coroutineContext[Job]!!
            probeWork = work
            val preferLowLight = recentDarkRoomAtMs != Long.MIN_VALUE &&
                (clockMs() - recentDarkRoomAtMs) in 0L..DARK_ROOM_MEMORY_WINDOW_MS &&
                (requestSettings.lowLightBoostEnabled || requestSettings.darkRescueEnabled)
            probeExecutor.execute(
                ProbeRequest(
                    reason = reason,
                    proposedGravityOrientation = proposedGravity,
                    currentOrientation = curOrientation,
                    settings = requestSettings,
                    includeDebugImage = isDebug && includeDebugImage,
                    isFaceUpFlat = contextAtStart?.isFaceUpFlat == true,
                    allowDarkRescueBurst = allowDarkRescueBurst,
                    rescueConsumed = contextAtStart?.rescueConsumed == true,
                    isRescueCurrent = {
                        settings.darkRescueEnabled && (isDebug || (
                            startVisit == foregroundVisit && startMotionGen == motionGeneration &&
                                pendingNudge == null && deferredSettledEvent == null &&
                                !pendingFoldRecheck && !cameraGuard.externalCameraBusy &&
                                !_activeForegroundOverride.value.suspendsFaceProbes()
                            ))
                    },
                    onRescueJob = { stage ->
                        if (probeWork === work) rescueWork = stage
                    },
                    preferLowLightExposure = preferLowLight,
                    currentOrientationVerified = curOrientationVerified,
                    onCameraOpened = if (isDebug) null else cameraCounts,
                    onDebugPreviewCreated = if (isDebug && includeDebugImage) onDebugPreviewCreated else null
                )
            )
        }
    } catch (_: ReplacedByGesture) {
        null
    } catch (_: TimeoutCancellationException) {
        ProbeExecutionResult(
            sensorOrientationDeg = -1,
            captureMs = PROBE_HARD_TIMEOUT_MS,
            inferMs = 0L,
            totalPasses = 0,
            meanLuma = 0f,
            usedLowLightBoost = false,
            outcome = ProbeOutcome.Failed("前摄抓拍或识别超时，已自动恢复")
        )
    } catch (ce: CancellationException) {
        // The camera may reject a changed app or display just before capture.
        // An old job cancelled by its successor must not reset that successor.
        if (probeJob === kotlin.coroutines.coroutineContext[Job] && !standaloneDiagnostic) {
            cameraGuard.markOwnCameraHandoffWindow()
            if (reason == TriggerReason.UNLOCK_RECHECK && !isDeviceMoving) {
                followUpScheduler.pendingUnlockRecheck = false
            }
            probeJob = null
            pendingNudge = null
            deferredSettledEvent = null
            _state.value = ServiceState.IDLE_MONITORING
        }
        throw ce
    } catch (t: Throwable) {
        ProbeExecutionResult(
            sensorOrientationDeg = -1,
            captureMs = 0L,
            inferMs = 0L,
            totalPasses = 0,
            meanLuma = 0f,
            usedLowLightBoost = false,
            outcome = ProbeOutcome.Failed(t.message ?: t::class.java.simpleName)
        )
    } finally {
        if (probeJob === kotlin.coroutines.coroutineContext[Job]) {
            probeWork = null
            rescueWork = null
            probeStartedAtMs = null
            _isDebugCaptureRunning.value = false
        }
    }

    private fun applyProbeDecision(
        decision: DecisionAction,
        reason: TriggerReason,
        isDebug: Boolean,
        execResult: ProbeExecutionResult,
        curOrientation: ScreenOrientation,
        proposedGravity: ScreenOrientation?,
        activeSettings: AppSettings,
        contextAtStart: SettleContext?,
        eval: DecisionEvaluation
    ): Pair<Boolean, String> {
        var yieldedNow = _isYieldedToSystem.value
        var finalSummary = if (isDebug && decision is DecisionAction.Apply && decision.targetOrientation != curOrientation) {
            "${decision.summary}（仅诊断预览，不改变当前屏幕方向）"
        } else {
            decision.summary
        }
        if (isDebug) return yieldedNow to finalSummary

        if (_activeForegroundOverride.value.suspendsFaceProbes()) {
            finalSummary = "${decision.summary}（当前应用已配置自定义规则：${_activeForegroundOverride.value.shortLabelZh(currentIsNaturalLandscape)}）"
            return yieldedNow to finalSummary
        }

        when (decision) {
            is DecisionAction.Apply -> {
                beforeFixed = null
                val activeOv = _activeForegroundOverride.value
                val effectiveIsFlat = posture.lastKnownIsFlat || (contextAtStart?.isFaceUpFlat == true)
                val effectiveGravity = if (effectiveIsFlat) null else (proposedGravity ?: posture.lastKnownGravity)
                val isFaceMatch = execResult.outcome is ProbeOutcome.FaceMatched
                val isBedOrHighPitch = contextAtStart?.isOverheadBed == true || contextAtStart?.isHighPitch == true
                val passPolicyPermitted = passThrough.isPolicyPermitted(
                    targetOrientation = decision.targetOrientation,
                    activeSettings = activeSettings,
                    isExplicitFaceRuleActive = isExplicitFaceRuleActive,
                    activeOverride = activeOv,
                    currentIsNaturalLandscape = currentIsNaturalLandscape,
                    canEnableSystemAutoRotate = preconditions.canEnableSystemAutoRotate(),
                    currentIsLargeScreen = currentIsLargeScreen,
                    isHomeDesktop = currentWindowCategory == WindowCategory.HOME_DESKTOP
                )
                val usePassThrough = isFaceMatch &&
                    !isDeviceMoving &&
                    canUseGravityAlignedPassThrough(
                        targetOrientation = decision.targetOrientation,
                        proposedGravity = effectiveGravity,
                        isFlatPosture = effectiveIsFlat,
                        activeSettings = activeSettings,
                        isBedOrHighPitch = isBedOrHighPitch
                    )
                val flatWithheldMode = if (isFaceMatch && effectiveIsFlat && passPolicyPermitted) {
                    PassThroughMode.WITHHELD_FLAT
                } else {
                    PassThroughMode.INACTIVE
                }

                when {
                    activeOv == EffectiveForegroundOverride.LauncherNaturalLock -> {
                        // Hard-locked Desktop/Recents (0°): record verified target so leaving Home
                        // applies it in <10ms, while holding Home/Recents strictly upright 0°.
                        _currentOrientation.value = decision.targetOrientation
                        hasAppliedControl = true
                        hasFaceVerifiedControl = isFaceMatch
                        _isYieldedToSystem.value = false
                        passThrough.setMode(
                            if (isFaceMatch && effectiveIsFlat && passPolicyPermitted) {
                                PassThroughMode.WITHHELD_FLAT
                            } else {
                                PassThroughMode.INACTIVE
                            }
                        )
                        yieldedNow = false
                        reapplyWatchdog.clear()
                        rotationApplier.suspendForLauncher(
                            lockNatural = true,
                            coherentOrientation = ScreenOrientation.PORTRAIT
                        )
                        finalSummary = "${decision.summary}（桌面防乱序锁0°中，切回应用自动生效）"
                    }
                    usePassThrough -> {
                        // Face == Gravity & non-flat & toggle ON: enable Gravity-Aligned Native
                        // Auto-Rotate Pass-Through (USER_ROTATION=target, ACCELEROMETER_ROTATION=1,
                        // 0 overlay) so video players using OrientationEventListener auto-enter and
                        // auto-exit fullscreen naturally!
                        _currentOrientation.value = decision.targetOrientation
                        hasAppliedControl = true
                        hasFaceVerifiedControl = true
                        _isYieldedToSystem.value = false
                        passThrough.setMode(PassThroughMode.ACTIVE)
                        yieldedNow = false
                        reapplyWatchdog.clear()
                        rotationApplier.enableGravityAlignedPassThrough(decision.targetOrientation)
                        finalSummary = "${decision.summary}（人脸与重力同向，已放行原生自动旋转）"
                    }
                    activeOv == EffectiveForegroundOverride.LauncherWithdrawOverlayOnly -> {
                        // Coherent Desktop/Recents mode: NEVER attach an overlay on Home/Recents,
                        // update coherent USER_ROTATION so native outer Home stays Portrait 0°
                        // while newly launched rotatable apps open straight in verified orientation!
                        _currentOrientation.value = decision.targetOrientation
                        hasAppliedControl = true
                        hasFaceVerifiedControl = isFaceMatch
                        _isYieldedToSystem.value = false
                        passThrough.setMode(flatWithheldMode)
                        yieldedNow = false
                        reapplyWatchdog.clear()
                        rotationApplier.suspendForLauncher(
                            lockNatural = false,
                            coherentOrientation = decision.targetOrientation
                        )
                        finalSummary = "${decision.summary}（桌面/多任务连贯保护中）"
                    }
                    else -> {
                        val wasPassThrough = passThrough.isActive
                        val nextPassMode = when {
                            isFaceMatch && effectiveIsFlat && passPolicyPermitted ->
                                PassThroughMode.WITHHELD_FLAT
                            isFaceMatch && !effectiveIsFlat &&
                                effectiveGravity == decision.targetOrientation &&
                                activeOv == EffectiveForegroundOverride.None &&
                                passPolicyPermitted ->
                                PassThroughMode.PRE_LOCKED
                            else -> PassThroughMode.INACTIVE
                        }
                        passThrough.setMode(nextPassMode)

                        val orientationChanged = decision.targetOrientation != curOrientation ||
                            decision.targetOrientation != _currentOrientation.value
                        val liveDisplayNow = displayOrientationProvider?.invoke()
                        val actualMismatch = liveDisplayNow != null && liveDisplayNow != decision.targetOrientation
                        val controllerNeedsReassert = needsActiveFaceReassert(decision.targetOrientation)
                        var appliedNow = false

                        if (orientationChanged ||
                            actualMismatch ||
                            _isYieldedToSystem.value ||
                            wasPassThrough ||
                            (controllerNeedsReassert && isFaceMatch)
                        ) {
                            _currentOrientation.value = decision.targetOrientation
                            if (!orientationChanged && isFaceMatch &&
                                liveDisplayNow != null && liveDisplayNow != decision.targetOrientation
                            ) {
                                // USER_ROTATION may already equal target while Display.rotation is stuck
                                // on an older blocked direction; reapply pulses cleanly instead of no-oping.
                                reapplyActiveFaceOrientation(liveDisplayNow, decision.targetOrientation)
                            } else {
                                applyActiveFaceOrientation(decision.targetOrientation)
                            }
                            hasAppliedControl = true
                            hasFaceVerifiedControl = isFaceMatch
                            appliedNow = true
                        } else if (!hasAppliedControl && isFaceMatch) {
                            val gravityDisagrees = effectiveGravity != null && effectiveGravity != decision.targetOrientation
                            val tiltedAwayFromUpright = posture.lastKnownTiltFromCurrentDeg.isFinite() &&
                                posture.lastKnownTiltFromCurrentDeg >= PassThroughGuard.PASS_THROUGH_RESUME_MAX_TILT_DEG
                            val forceAssertReason = reason == TriggerReason.SERVICE_STARTED ||
                                reason == TriggerReason.APP_RULE ||
                                (faceRuleOwner != null && (reason == TriggerReason.UNLOCK_RECHECK ||
                                    reason == TriggerReason.CAMERA_RELEASED_RECHECK)) ||
                                reason == TriggerReason.FOLD_STATE_CHANGED ||
                                reason == TriggerReason.PITCH_NUDGE
                            if (forceAssertReason ||
                                effectiveIsFlat ||
                                tiltedAwayFromUpright ||
                                (gravityDisagrees && reason != TriggerReason.GRAVITY_CHANGE)
                            ) {
                                applyActiveFaceOrientation(decision.targetOrientation)
                                hasAppliedControl = true
                                hasFaceVerifiedControl = true
                                appliedNow = true
                            }
                        } else if (hasAppliedControl) {
                            hasFaceVerifiedControl = isFaceMatch
                        }
                        _isYieldedToSystem.value = false
                        yieldedNow = false
                        if (appliedNow && displayOrientationProvider != null) {
                            startPendingReapplyWatchdog(decision.targetOrientation)
                        } else {
                            reapplyWatchdog.clear()
                        }
                    }
                }
            }

            is DecisionAction.YieldToSystem -> {
                beforeFixed = null
                reapplyWatchdog.clear()
                passThrough.clear()
                rotationApplier.yieldToSystem()
                _isYieldedToSystem.value = true
                hasAppliedControl = false
                hasFaceVerifiedControl = false
                displayOrientationProvider?.invoke()?.let { _currentOrientation.value = it }
                yieldedNow = true
            }

            is DecisionAction.KeepOnly -> {
                val out = execResult.outcome
                val isFlatNow = posture.lastKnownIsFlat || (contextAtStart?.isFaceUpFlat == true)
                if (out is ProbeOutcome.Skipped) {
                    // Handled by checkProbePreconditions.
                } else if (eval.isInconclusiveConfirm && hasFaceVerifiedControl && !isFlatNow) {
                    // An inconclusive POST_SETTLE_CONFIRM keeps the already-verified orientation
                    // (including active pass-through if still upright aligned); do not disturb it.
                } else {
                    // Seal all non-match KeepOnly paths (KEEP_CURRENT miss, DisallowedOrientation,
                    // Ambiguous180, Failed, flat NoFaceFound, InRollDeadzone, bright retry, side-lying
                    // miss): NEVER leak AUTO=1 pass-through or stale PRE_LOCKED/WITHHELD_FLAT resume.
                    val wasPassThrough = passThrough.isActive
                    passThrough.clear()

                    val scene = currentForegroundScene()
                    val deadzoneTakeover = out is ProbeOutcome.InRollDeadzone &&
                        out.candidateOrientation == curOrientation &&
                        (!hasAppliedControl || _isYieldedToSystem.value) &&
                        !_activeForegroundOverride.value.isLauncherGuard() &&
                        scene != ForegroundScene.PORTRAIT_DECLARED_APP &&
                        scene != ForegroundScene.LANDSCAPE_ONLY_GAME
                    val keepCurrentUncontrolled = activeSettings.fallbackPolicy == FallbackPolicy.KEEP_CURRENT &&
                        (!hasAppliedControl || _isYieldedToSystem.value) &&
                        (out is ProbeOutcome.NoFaceFound ||
                            out is ProbeOutcome.Ambiguous180 ||
                            out is ProbeOutcome.Failed)

                    if (wasPassThrough || deadzoneTakeover || keepCurrentUncontrolled) {
                        beforeFixed = null
                        _currentOrientation.value = curOrientation
                        when (_activeForegroundOverride.value) {
                            EffectiveForegroundOverride.LauncherNaturalLock -> {
                                reapplyWatchdog.clear()
                                rotationApplier.suspendForLauncher(
                                    lockNatural = true,
                                    coherentOrientation = ScreenOrientation.PORTRAIT
                                )
                            }
                            EffectiveForegroundOverride.LauncherWithdrawOverlayOnly -> {
                                reapplyWatchdog.clear()
                                rotationApplier.suspendForLauncher(
                                    lockNatural = false,
                                    coherentOrientation = curOrientation
                                )
                            }
                            EffectiveForegroundOverride.None -> {
                                applyActiveFaceOrientation(curOrientation)
                                if (displayOrientationProvider != null) {
                                    startPendingReapplyWatchdog(curOrientation)
                                } else {
                                    reapplyWatchdog.clear()
                                }
                            }
                            else -> Unit
                        }
                        if (!hasAppliedControl) {
                            hasFaceVerifiedControl = false
                        }
                        hasAppliedControl = true
                        _isYieldedToSystem.value = false
                        yieldedNow = false
                    }
                }
            }
        }
        return yieldedNow to finalSummary
    }

    private fun updatePostProbeTrackers(
        isDebug: Boolean,
        execResult: ProbeExecutionResult,
        activeSettings: AppSettings,
        contextAtStart: SettleContext?,
        eval: DecisionEvaluation
    ) {
        if (isDebug) return
        if (!eval.isInconclusiveConfirm) {
            when (val out = execResult.outcome) {
                is ProbeOutcome.NoFaceFound -> {
                    if (out.isDark) {
                        val backoffMs = activeSettings.sensitivityProfile.darkBackoffMs
                        darkBackoffUntilMs = if (backoffMs > 0L) clockMs() + backoffMs else 0L
                    } else {
                        clearDarkBackoff()
                    }
                }
                is ProbeOutcome.FaceMatched,
                is ProbeOutcome.InRollDeadzone,
                is ProbeOutcome.DisallowedOrientation -> clearDarkBackoff()
                else -> Unit
            }
        }
        when (val out = execResult.outcome) {
            is ProbeOutcome.FaceMatched,
            is ProbeOutcome.InRollDeadzone -> uprightRescue.disarm()
            is ProbeOutcome.NoFaceFound,
            is ProbeOutcome.Ambiguous180 -> {
                val isBrightNoFace = out is ProbeOutcome.NoFaceFound && !out.isDark
                if (eval.isVerifiedAxisAmbiguous180 ||
                    eval.isStationarySideLyingMiss ||
                    eval.isInconclusiveConfirm ||
                    eval.willRetryBrightNoFace ||
                    isBrightNoFace ||
                    _isYieldedToSystem.value ||
                    !hasAppliedControl
                ) {
                    uprightRescue.disarm()
                } else if (contextAtStart?.isFaceUpFlat != true) {
                    uprightRescue.arm()
                }
            }
            else -> Unit
        }
    }

    private fun publishSkipReport(
        triggerReason: TriggerReason,
        proposedGravity: ScreenOrientation?,
        previousOrientation: ScreenOrientation,
        appliedOrientation: ScreenOrientation,
        summary: String,
        yieldedToSystem: Boolean,
        meanLuma: Float = 0f
    ) {
        _lastReport.value?.debugRgbaBytes?.fill(0)
        _lastReport.value = ProbeReport(
            timestampMs = System.currentTimeMillis(),
            triggerReason = triggerReason,
            sensorOrientationDeg = -1,
            proposedGravityOrientation = proposedGravity,
            previousOrientation = previousOrientation,
            appliedOrientation = appliedOrientation,
            probeElapsedMs = 0L,
            captureMs = 0L,
            inferMs = 0L,
            totalPasses = 0,
            meanLuma = meanLuma,
            usedLowLightBoost = false,
            outcome = ProbeOutcome.Skipped(summary),
            decisionSummary = summary,
            displayProfile = currentFoldProfile,
            isNaturalLandscape = currentIsNaturalLandscape,
            yieldedToSystem = yieldedToSystem
        )
    }

    private fun publishProbeReport(
        preserveRescuedReport: Boolean,
        isDebug: Boolean,
        includeDebugImage: Boolean,
        startPreviewGeneration: Long,
        reason: TriggerReason,
        proposedGravity: ScreenOrientation?,
        curOrientation: ScreenOrientation,
        appliedOrientation: ScreenOrientation,
        startedAtMs: Long,
        execResult: ProbeExecutionResult,
        finalSummary: String,
        yieldedNow: Boolean
    ): ByteArray? {
        if (preserveRescuedReport) {
            // Preserve the prior dark-rescue telemetry report (frames / exposure / ISO)
            // when an unenhanced confirmation check fails to see a clear face.
            execResult.debugRgbaBytes?.fill(0)
            return null
        }
        // Actively zero out any previous in-memory preview frame before replacing report
        _lastReport.value?.debugRgbaBytes?.fill(0)
        val keepPreview = isDebug && includeDebugImage && startPreviewGeneration == previewGeneration
        val publishedPreview = if (keepPreview) execResult.debugRgbaBytes else null
        if (!keepPreview) execResult.debugRgbaBytes?.fill(0)
        _lastReport.value = ProbeReport(
            timestampMs = System.currentTimeMillis(),
            triggerReason = reason,
            sensorOrientationDeg = execResult.sensorOrientationDeg,
            proposedGravityOrientation = proposedGravity,
            previousOrientation = curOrientation,
            appliedOrientation = appliedOrientation,
            probeElapsedMs = (clockMs() - startedAtMs).coerceAtLeast(0L),
            captureMs = execResult.captureMs,
            inferMs = execResult.inferMs,
            totalPasses = execResult.totalPasses,
            meanLuma = execResult.meanLuma,
            usedLowLightBoost = execResult.usedLowLightBoost,
            usedPartialFaceExpansion = execResult.usedPartialFaceExpansion,
            usedDarkRescue = execResult.usedDarkRescue,
            darkRescueFrames = execResult.darkRescueFrames,
            darkBurstAttempted = execResult.darkBurstAttempted,
            darkRescueExposureMs = execResult.darkRescueExposureMs,
            darkRescueIso = execResult.darkRescueIso,
            outcome = execResult.outcome,
            decisionSummary = finalSummary,
            cameraId = execResult.cameraId,
            displayProfile = execResult.displayProfile,
            isNaturalLandscape = execResult.isNaturalLandscape,
            yieldedToSystem = yieldedNow,
            orientationScores = execResult.orientationScores,
            debugRgbaBytes = publishedPreview,
            debugWidth = if (keepPreview) execResult.debugWidth else 0,
            debugHeight = if (keepPreview) execResult.debugHeight else 0,
            rawSensorOrientationDeg = execResult.rawSensorOrientationDeg,
            activePhysicalCameraId = execResult.activePhysicalCameraId,
            halRotateAndCropMode = execResult.halRotateAndCropMode,
            captureWidth = execResult.captureWidth,
            captureHeight = execResult.captureHeight,
            debugOrientation = if (keepPreview) execResult.debugOrientation else null,
            debugCwRotateDeg = if (keepPreview) execResult.debugCwRotateDeg else null
        )
        return publishedPreview
    }

    private fun isFollowUpPlanObsolete(plan: FollowUpPlan): Boolean =
        ProbeDecisionPolicy.isFollowUpObsolete(
            plan = plan,
            settings = settings,
            foregroundVisit = foregroundVisit,
            pendingUnlockRecheck = followUpScheduler.pendingUnlockRecheck,
            currentOrientation = _currentOrientation.value
        )

    /** Cancel the timer as soon as its window or user preference no longer permits a retry. */
    private fun cancelObsoleteFollowUp() {
        val currentPlan = followUpScheduler.scheduledFollowUp ?: return
        if (!isFollowUpPlanObsolete(currentPlan)) return
        followUpScheduler.cancelFollowUp()
        if (_state.value == ServiceState.RECHECKING) _state.value = ServiceState.IDLE_MONITORING
    }

    private fun executeFollowUpPlan(plan: FollowUpPlan) {
        onAnchorAcknowledged?.invoke()
        val effectiveGravity = if (plan.reason == TriggerReason.FOLD_STATE_CHANGED) {
            posture.lastKnownGravity ?: plan.nextContext.proposedGravity
        } else {
            plan.nextContext.proposedGravity
        }
        launchProbe(
            reason = plan.reason,
            proposedGravity = effectiveGravity,
            includeDebugImage = false,
            settleContext = plan.nextContext.copy(proposedGravity = effectiveGravity)
        )
    }

    private fun scheduleFollowUp(plan: FollowUpPlan, delayMs: Long) {
        followUpScheduler.scheduleFollowUp(
            plan = plan,
            delayMs = delayMs,
            isObsolete = ::isFollowUpPlanObsolete,
            onObsolete = { _state.value = ServiceState.IDLE_MONITORING },
            onEnterRechecking = { _state.value = ServiceState.RECHECKING },
            isStillRechecking = { _state.value == ServiceState.RECHECKING },
            onFire = ::executeFollowUpPlan
        )
    }

    private fun startPendingReapplyWatchdog(desired: ScreenOrientation) {
        reapplyWatchdog.start(
            desired = desired,
            displayOrientationProvider = displayOrientationProvider,
            isEligible = ::isWatchdogEligible,
            hasWindowObserver = preconditions::hasWindowObserver,
            reapply = ::reapplyActiveFaceOrientation
        )
    }

    private fun isWatchdogEligible(): Boolean =
        isServiceRunningActive() &&
            !_isYieldedToSystem.value &&
            !passThrough.isActive &&
            _activeForegroundOverride.value == EffectiveForegroundOverride.None &&
            !cameraGuard.externalCameraBusy &&
            preconditions.isScreenInteractive() && !preconditions.isKeyguardLocked()

    private fun cancelPendingWork(preserveUnlock: Boolean = false) {
        if (!preserveUnlock) followUpScheduler.cancelUnlockDeferral()
        unlockCameraBusyCheckJob?.cancel()
        unlockCameraBusyCheckJob = null
        cameraGuard.clearRecovery()
        pendingNudge = null
        debouncer.cancel()
        // Detach first so a synchronous cancellation cannot consume the pending unlock.
        val previous = probeJob
        probeJob = null
        probeWork = null
        rescueWork = null
        previous?.cancel()
        followUpScheduler.cancelFollowUp()
        reapplyWatchdog.clear()
        _isDebugCaptureRunning.value = false
        probeStartedAtMs = null
        cooldownUntilMs = 0L
        deferredSettledEvent = null
    }

    companion object {
        private const val FOLD_TRANSITION_RECHECK_DELAY_MS = 550L
        private const val UNLOCK_CAMERA_BUSY_YIELD_GRACE_MS = 500L
        private const val DARK_ROOM_MEMORY_WINDOW_MS = 60_000L
        private const val DARK_ROOM_MEMORY_MIN_LUMA = 1.2f
        private const val DARK_ROOM_MEMORY_MAX_LUMA = 22f
        private const val DARK_ROOM_MEMORY_CLEAR_LUMA = 35f
        private const val PITCH_NUDGE_TAIL_GUARD_MS = 260L
        private const val PITCH_NUDGE_TAIL_MAX_EXCURSION_DEG = 22f
        private const val PITCH_NUDGE_TAIL_MAX_SPEED_DEG_PER_SEC = 65f
        private const val PROBE_HARD_TIMEOUT_MS = 6_500L
        private const val PROBE_STUCK_RECOVERY_MS = 10_000L
    }
}
