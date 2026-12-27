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
import kotlin.math.abs

data class ProbeRequest(
    val reason: TriggerReason,
    val proposedGravityOrientation: ScreenOrientation?,
    val currentOrientation: ScreenOrientation,
    val settings: AppSettings,
    val includeDebugImage: Boolean = false,
    val isFaceUpFlat: Boolean = false,
    val allowDarkRescueBurst: Boolean = true,
    val rescueConsumed: Boolean = false,
    // Checked on the state-machine dispatcher, never from native inference or Camera2.
    val isRescueCurrent: (() -> Boolean)? = null,
    // The optional stage already has a deadline Job. Register only for its lifetime.
    val onRescueJob: ((Job?) -> Unit)? = null,
    // Hint from recent dark-room readings in this awake session to relax initial AE FPS floor
    // (e.g. 10..30 fps) so dark scenes can succeed on the first capture without reopening 4B.
    val preferLowLightExposure: Boolean = false,
    // True only when currentOrientation was actually face-verified under Rotateyes control;
    // false when yielded, in pass-through, or before first lock so 90° conflict guard never
    // protects an accidental OS AUTO=1 flash.
    val currentOrientationVerified: Boolean = true,
    // Camera2 owns the callback. A late open belongs to the originating session.
    val onCameraOpened: ((isBurst: Boolean) -> Unit)? = null
)

internal class RescueInvalidated : CancellationException("Optional enhancement superseded")

data class ProbeExecutionResult(
    val sensorOrientationDeg: Int,
    val captureMs: Long,
    val inferMs: Long,
    val totalPasses: Int,
    val meanLuma: Float,
    val usedLowLightBoost: Boolean,
    val outcome: ProbeOutcome,
    val cameraId: String = "",
    val displayProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB,
    val orientationScores: List<dev.rotateyes.core.model.OrientationScoreCard> = emptyList(),
    val debugRgbaBytes: ByteArray? = null,
    val debugWidth: Int = 0,
    val debugHeight: Int = 0,
    val usedPartialFaceExpansion: Boolean = false,
    val usedDarkRescue: Boolean = false,
    val darkRescueFrames: Int = 0,
    val darkBurstAttempted: Boolean = false,
    val darkRescueExposureMs: Float? = null,
    val darkRescueIso: Int? = null,
    val usedTwoModelFastPath: Boolean = totalPasses == 2,
    val rawSensorOrientationDeg: Int = sensorOrientationDeg,
    val activePhysicalCameraId: String? = null,
    val halRotateAndCropMode: Int? = null,
    val captureWidth: Int = 0,
    val captureHeight: Int = 0,
    val debugOrientation: ScreenOrientation? = null,
    val debugCwRotateDeg: Int? = null
)

fun interface ProbeExecutor {
    suspend fun execute(request: ProbeRequest): ProbeExecutionResult
}

interface RotationApplier {
    fun applyOrientation(orientation: ScreenOrientation)
    fun needsReassert(desiredOrientation: ScreenOrientation): Boolean = false
    fun reapplyOrientation(actualCurrent: ScreenOrientation, desired: ScreenOrientation) =
        applyOrientation(desired)
    fun suspendForLauncher(
        lockNatural: Boolean,
        coherentOrientation: ScreenOrientation? = null
    ) {}
    fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) =
        applyOrientation(alignedOrientation)
    fun applyForceFixedOrientation(orientation: ScreenOrientation) =
        applyOrientation(orientation)
    /** Strong-enforcement variant of [applyOrientation] for explicit per-app `FOLLOW_ROTATEYES` rules. */
    fun applyForceFaceOrientation(orientation: ScreenOrientation) =
        applyOrientation(orientation)
    fun needsForceFaceReassert(desiredOrientation: ScreenOrientation): Boolean =
        needsReassert(desiredOrientation)
    fun reapplyForceFaceOrientation(actualCurrent: ScreenOrientation, desired: ScreenOrientation) =
        applyForceFaceOrientation(desired)
    /** Check both the real display and the fixed backend. Null delegates verification to the FSM. */
    fun needsForceFixedReassert(orientation: ScreenOrientation): Boolean? = null
    fun reassertForceFixedOrientation(orientation: ScreenOrientation) =
        applyForceFixedOrientation(orientation)
    fun forceSystemAutoRotate() {}
    /** Enforce Android Control Center's live auto-rotate/lock state via overlay without modifying Settings.System. */
    fun forceSystemControl() = yieldToSystem()
    fun needsForceSystemControlReassert(): Boolean = false
    /** Withdraw any temporary per-app forced overlay without resetting SystemSettings. */
    fun withdrawForcedOverlay() {}
    fun yieldToSystem() {}
}

interface PreconditionChecker {
    fun isScreenInteractive(): Boolean
    fun isKeyguardLocked(): Boolean
    fun hasWindowObserver(): Boolean = false
    fun canUseFaceRule(): Boolean = hasCameraPermission()
    fun hasCameraPermission(): Boolean = true
    fun isFrontCameraAvailable(): Boolean
    suspend fun awaitOwnCameraHandoff() {}
    fun canEnableSystemAutoRotate(): Boolean = true
}

data class LivePostureTelemetry(
    val proposedGravity: ScreenOrientation?,
    val gravityCcwDeg: Float,
    val tiltFromCurrentDeg: Float,
    val unitZ: Float,
    val isFlat: Boolean,
    val isMoving: Boolean,
    val hasAppliedControl: Boolean,
    val inDarkBackoff: Boolean,
    val darkBackoffRemainingMs: Long,
    val lowConfidenceRescueArmed: Boolean,
    val uprightRescueTarget: ScreenOrientation?,
    val uprightRescueElapsedMs: Long,
    val fallbackPolicy: FallbackPolicy,
    val sensitivityProfile: SensitivityProfile,
    val darkEnhancementMode: dev.rotateyes.core.model.DarkEnhancementMode
)

/**
 * Event-driven state machine coordinating 3D motion-settlement detection, bounded post-settle
 * confirmation/retry rechecks, foldable fold/unfold posture transitions, per-app custom rotation
 * rules / whitelist, Launcher/Recents anti-glitch protection, Gravity-Aligned Native Auto-Rotate
 * Pass-Through + early tilt pre-lock, dark/low-confidence yield-to-system non-interference,
 * locked-launcher pending-reapply recovery, screen/camera guards, one-shot visual probes, and cooldowns.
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
    private data class SettleContext(
        val proposedGravity: ScreenOrientation?,
        val delta3DDeg: Float,
        val pitchDeltaDeg: Float,
        val isBedPosture: Boolean,
        val allowConfirmation: Boolean,
        val attempt: Int = 0,
        val isConfirmation: Boolean = false,
        val isFaceUpFlat: Boolean = false,
        val rescueConsumed: Boolean = false,
        val confirmingRescuedFace: Boolean = false,
        val isHighPitch: Boolean = false,
        val gravityBucketChanged: Boolean = false,
        val alreadyVerifiedSameOrientation: Boolean = false
    )

    private data class FollowUpPlan(
        val totalDelayMs: Long,
        val reason: TriggerReason,
        val nextContext: SettleContext,
        val retryVisit: Long? = null,
        val sourceOutcome: ProbeOutcome? = null,
        val meanLuma: Float = 0f
    )

    private sealed class DecisionAction {
        abstract val targetOrientation: ScreenOrientation
        abstract val summary: String

        data class Apply(
            override val targetOrientation: ScreenOrientation,
            override val summary: String
        ) : DecisionAction()

        data class KeepOnly(
            override val targetOrientation: ScreenOrientation,
            override val summary: String
        ) : DecisionAction()

        data class YieldToSystem(
            override val targetOrientation: ScreenOrientation,
            override val summary: String
        ) : DecisionAction()
    }

    private val _state = MutableStateFlow(ServiceState.STOPPED)
    val state: StateFlow<ServiceState> = _state.asStateFlow()

    private val _currentOrientation = MutableStateFlow(ScreenOrientation.PORTRAIT)
    val currentOrientation: StateFlow<ScreenOrientation> = _currentOrientation.asStateFlow()

    private val _isYieldedToSystem = MutableStateFlow(false)
    val isYieldedToSystem: StateFlow<Boolean> = _isYieldedToSystem.asStateFlow()

    private val _isLauncherGuarded = MutableStateFlow(false)
    val isLauncherGuarded: StateFlow<Boolean> = _isLauncherGuarded.asStateFlow()

    private val _isGravityPassThroughActive = MutableStateFlow(false)
    val isGravityPassThroughActive: StateFlow<Boolean> = _isGravityPassThroughActive.asStateFlow()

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

    private var debounceJob: Job? = null
    private var probeJob: Job? = null
    // Main-dispatcher only. Cancel the inner stage so the owner stays alive
    // to drain the latest gesture/settlement after camera cleanup.
    private var probeWork: Job? = null
    private var rescueWork: Job? = null
    private class ReplacedByGesture : CancellationException("New calibration requested")

    private fun invalidateRescue() {
        val job = rescueWork ?: return
        if (!_isDebugCaptureRunning.value && job.isActive) job.cancel(RescueInvalidated())
    }

    private var followUpJob: Job? = null
    private var scheduledFollowUp: FollowUpPlan? = null
    private var pendingReapplyJob: Job? = null
    private val fixedGuard = FixedOrientationGuard(scope, clockMs)
    private data class PreviousControl(val orientation: ScreenOrientation, val yielded: Boolean)
    private var beforeFixed: PreviousControl? = null
    private val holdingFixedInRecents: Boolean
        get() = beforeFixed != null &&
            _activeForegroundOverride.value == EffectiveForegroundOverride.LauncherWithdrawOverlayOnly
    private var cooldownUntilMs: Long = 0L
    private var pendingGravityCandidate: ScreenOrientation? = null
    private var deferredSettledEvent: MotionEvent.Settled? = null
    private var pendingNudge: MotionEvent.PitchNudge? = null
    private var foregroundVisit = 0L
    private var pendingDesiredOrientation: ScreenOrientation? = null
    private var motionGeneration: Long = 0L
    private var isDeviceMoving: Boolean = false
    private var hasAppliedControl: Boolean = false
    private var externalCameraBusy: Boolean = false
    private var probeStartedAtMs: Long? = null
    @Volatile private var currentFoldProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB
    @Volatile private var currentIsNaturalLandscape: Boolean = false
    @Volatile private var currentIsLargeScreen: Boolean = false
    @Volatile private var currentForegroundPackage: String = ""
    @Volatile private var currentWindowCategory: WindowCategory = WindowCategory.NORMAL_APP
    @Volatile private var currentManifestOrientation: ManifestOrientationClass = ManifestOrientationClass.FLEXIBLE
    private var pendingFoldRecheck: Boolean = false
    private var pendingFoldGravity: ScreenOrientation? = null
    // Keep the request until the camera has actually completed it. An external
    // camera can interrupt either the settling window or the capture itself.
    private var pendingUnlockRecheck: Boolean = false
    private var unlockDeferJob: Job? = null
    private var unlockDeferDeadlineMs: Long = 0L
    private var unlockDeferProposedGravity: ScreenOrientation? = null
    private var darkBackoffUntilMs: Long = 0L
    private var movedDuringExternalCameraBusy: Boolean = false
    private var cameraRecoveryAtMs = 0L
    private var gravityBeforeExternalCameraBusy: ScreenOrientation? = null
    private var flatBeforeExternalCameraBusy: Boolean = false
    private var lastKnownGravity: ScreenOrientation? = null
    private var lastKnownIsFlat: Boolean = false
    private var lastKnownTiltFromCurrentDeg: Float = Float.NaN
    private var lastKnownGravityCcwDeg: Float = Float.NaN
    private var lastKnownUnitZ: Float = 0f
    private var awaitingFreshGravityHeading: Boolean = false
    private var preLockedFromPassThrough: Boolean = false
    private var withheldPassThroughBecauseFlat: Boolean = false
    private var ownHandoffRetryUntilMs: Long = Long.MIN_VALUE
    private var recentDarkRoomAtMs: Long = Long.MIN_VALUE
    private var lastPitchNudgeAtMs: Long = Long.MIN_VALUE
    private var lowConfidenceRescueArmed: Boolean = false
    private var uprightRescueTarget: ScreenOrientation? = null
    private var uprightRescueSinceMs: Long = 0L
    private var uprightRescueSampleCount: Int = 0
    private var lastUprightSampleMs = 0L

    private fun setActiveForegroundOverride(override: EffectiveForegroundOverride) {
        _activeForegroundOverride.value = override
        _isLauncherGuarded.value = override.isLauncherGuard()
    }

    private fun markOwnCameraHandoffWindow() {
        ownHandoffRetryUntilMs = clockMs() + OWN_CAMERA_HANDOFF_GRACE_MS
    }

    private fun isInDarkBackoff(): Boolean {
        val backoff = settings.sensitivityProfile.darkBackoffMs
        return backoff > 0L && clockMs() < darkBackoffUntilMs
    }

    private fun clearDarkBackoff() {
        darkBackoffUntilMs = 0L
    }

    private fun resetUprightRescueProgress() {
        uprightRescueTarget = null
        uprightRescueSinceMs = 0L
        uprightRescueSampleCount = 0
        lastUprightSampleMs = 0L
    }

    private fun disarmLowConfidenceRescue() {
        lowConfidenceRescueArmed = false
        resetUprightRescueProgress()
    }

    private fun isRotation180Allowed(): Boolean =
        settings.allowReversePortrait ||
            currentIsNaturalLandscape ||
            currentFoldProfile == DisplayFoldProfile.INNER_UNFOLDED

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
            pendingUnlockRecheck ||
            pendingFoldRecheck ||
            awaitingFreshGravityHeading ||
            cameraRecoveryAtMs != 0L ||
            preLockedFromPassThrough ||
            needsUprightRescueSampling() ||
            deferredSettledEvent != null ||
            pendingNudge != null ||
            followUpJob?.isActive == true
    }

    /**
     * Pure in-memory guard mirroring policy vetoes in [evaluateZeroCameraUprightRescue] so
     * blocked postures never spin on Binder/Display IPC or pin L2 sensors awake needlessly.
     */
    private fun isUprightRescueBlockedByPolicy(
        curOrient: ScreenOrientation,
        proposedGravity: ScreenOrientation
    ): Boolean {
        if (!currentIsNaturalLandscape &&
            curOrient == ScreenOrientation.PORTRAIT &&
            hasAppliedControl &&
            !_isYieldedToSystem.value &&
            proposedGravity != ScreenOrientation.PORTRAIT
        ) {
            return true
        }
        if (settings.fallbackPolicy == FallbackPolicy.KEEP_CURRENT &&
            hasAppliedControl &&
            !_isYieldedToSystem.value &&
            (currentIsNaturalLandscape || proposedGravity != ScreenOrientation.PORTRAIT)
        ) {
            return true
        }
        return false
    }

    // A miss can remain armed for minutes while reading at an angle. Keep the
    // original high-rate vote window and a margin wider than the L1 wake angle.
    // Only the monitor may actually enter cruise, after its own stillness checks.
    private fun needsUprightRescueSampling(): Boolean {
        if (!lowConfidenceRescueArmed) return false
        val target = lastKnownGravity
        if (target != null && isUprightRescueBlockedByPolicy(_currentOrientation.value, target)) {
            return false
        }
        // Tiers 3-5 preserve high-rate gyro continuity during armed recovery for short nudges;
        // Tiers 1-2 prioritize gyro-off L1 cruise outside the upright rescue geometry band.
        val preserveNudge = settings.pitchNudgeEnabled && settings.sensitivityProfile.preserveConflictGyro
        if (preserveNudge || uprightRescueTarget != null || !lastKnownGravityCcwDeg.isFinite()) return true
        if (target == null) return true
        return lastKnownUnitZ >= UPRIGHT_RESCUE_MIN_UNIT_Z - 0.10f &&
            lastKnownUnitZ <= UPRIGHT_RESCUE_MAX_UNIT_Z + 0.10f &&
            ScreenOrientation.angularDistance(lastKnownGravityCcwDeg, target.degrees.toFloat()) <=
            UPRIGHT_RESCUE_MAX_TILT_DEG + 8f
    }

    fun currentLivePostureTelemetry(): LivePostureTelemetry {
        val now = clockMs()
        val backoffRem = if (isInDarkBackoff()) (darkBackoffUntilMs - now).coerceAtLeast(0L) else 0L
        val rescueElapsed = if (lowConfidenceRescueArmed && uprightRescueSinceMs > 0L && uprightRescueTarget != null) {
            (now - uprightRescueSinceMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val activeSettings = settings
        return LivePostureTelemetry(
            proposedGravity = lastKnownGravity,
            gravityCcwDeg = lastKnownGravityCcwDeg,
            tiltFromCurrentDeg = lastKnownTiltFromCurrentDeg,
            unitZ = lastKnownUnitZ,
            isFlat = lastKnownIsFlat,
            isMoving = isDeviceMoving,
            hasAppliedControl = hasAppliedControl,
            inDarkBackoff = backoffRem > 0L,
            darkBackoffRemainingMs = backoffRem,
            lowConfidenceRescueArmed = lowConfidenceRescueArmed,
            uprightRescueTarget = if (lowConfidenceRescueArmed) uprightRescueTarget else null,
            uprightRescueElapsedMs = rescueElapsed,
            fallbackPolicy = activeSettings.fallbackPolicy,
            sensitivityProfile = activeSettings.sensitivityProfile,
            darkEnhancementMode = activeSettings.darkEnhancementMode
        )
    }

    private fun cancelUnlockDeferral() {
        pendingUnlockRecheck = false
        unlockDeferDeadlineMs = 0L
        unlockDeferProposedGravity = null
        unlockDeferJob?.cancel()
        unlockDeferJob = null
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

    fun currentSceneDiagnosticTag(): String? {
        val st = _state.value
        if (st == ServiceState.STOPPED || st == ServiceState.DEGRADED || st == ServiceState.PAUSED_SCREEN_OFF) {
            return null
        }
        return MotionTriggerPolicy.sceneDiagnosticTag(
            scene = currentForegroundScene(),
            profile = settings.sensitivityProfile,
            inDarkBackoff = isInDarkBackoff()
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
        if (!newSettings.recheckOnUnlock && pendingUnlockRecheck) {
            cameraRecoveryAtMs = 0L
            cancelUnlockDeferral()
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
        val st = _state.value
        val active = st != ServiceState.STOPPED &&
            st != ServiceState.DEGRADED &&
            st != ServiceState.PAUSED_SCREEN_OFF
        if (!active || _isYieldedToSystem.value || externalCameraBusy || holdingFixedInRecents) return

        val currentOverride = _activeForegroundOverride.value
        if (currentOverride != EffectiveForegroundOverride.None &&
            currentOverride != EffectiveForegroundOverride.LauncherWithdrawOverlayOnly
        ) return

        // Changing the engine releases the old controller. Replay the verified state on
        // the new one unless a simultaneous override change already restored it above.
        val replay = engineChanged && hasAppliedControl && previousOverride == currentOverride
        if (prevPassThroughPref && !newSettings.gravityAlignedPassThroughEnabled) {
            val wasPassing = _isGravityPassThroughActive.value || preLockedFromPassThrough
            _isGravityPassThroughActive.value = false
            preLockedFromPassThrough = false
            withheldPassThroughBecauseFlat = false
            if (wasPassing || replay) applyVerifiedLock()
            return
        }
        if (!prevPassThroughPref && newSettings.gravityAlignedPassThroughEnabled &&
            hasAppliedControl && !isDeviceMoving
        ) {
            withheldPassThroughBecauseFlat = lastKnownIsFlat
            if (canUseGravityAlignedPassThrough(
                    targetOrientation = _currentOrientation.value,
                    proposedGravity = lastKnownGravity,
                    isFlatPosture = lastKnownIsFlat,
                    activeSettings = newSettings
                )
            ) {
                _isGravityPassThroughActive.value = true
                preLockedFromPassThrough = false
                clearPendingReapply()
                rotationApplier.enableGravityAlignedPassThrough(_currentOrientation.value)
                return
            }
        }
        if (replay) {
            if (_isGravityPassThroughActive.value && preconditions.canEnableSystemAutoRotate()) {
                rotationApplier.enableGravityAlignedPassThrough(_currentOrientation.value)
            } else {
                _isGravityPassThroughActive.value = false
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
            markOwnCameraHandoffWindow()
        }
        probeJob = null
        probeWork = null
        rescueWork = null
        probeStartedAtMs = null
        deferredSettledEvent = null
        _isDebugCaptureRunning.value = false
        capture?.cancel()
        // A queued debug job may have superseded an old cooldown before dispatch.
        if (_state.value != ServiceState.STOPPED && _state.value != ServiceState.DEGRADED &&
            _state.value != ServiceState.PAUSED_SCREEN_OFF
        ) {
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
        resetUprightRescueProgress()
        clearSuspendedMotion()
        pendingFoldGravity = null
        deferredSettledEvent = null
        pendingNudge = null
        if (debounceJob?.isActive != true) {
            pendingGravityCandidate = null
            if (_state.value == ServiceState.DEBOUNCING) _state.value = ServiceState.IDLE_MONITORING
        }
        // A fresh tracker cannot emit the old motion episode's settlement. Re-arm a
        // fold timer cancelled by movement, but never duplicate an active calibration.
        if (scheduledFollowUp == null && _state.value == ServiceState.IDLE_MONITORING &&
            !externalCameraBusy && !_activeForegroundOverride.value.suspendsFaceProbes()
        ) {
            when {
                cameraRecoveryAtMs != 0L -> resumeCameraRecovery(null)
                pendingFoldRecheck -> scheduleFoldRecheckFollowUp(null)
            }
        }
    }

    fun start(
        initialOrientation: ScreenOrientation,
        initialFoldProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB,
        initialIsNaturalLandscape: Boolean = false,
        initialIsLargeScreen: Boolean = initialFoldProfile == DisplayFoldProfile.INNER_UNFOLDED
    ) {
        leaveFixedRule()
        cancelPendingWork()
        faceRuleOwner = null
        _currentOrientation.value = initialOrientation
        currentFoldProfile = initialFoldProfile
        currentIsNaturalLandscape = initialIsNaturalLandscape
        currentIsLargeScreen = initialIsLargeScreen
        _isYieldedToSystem.value = false
        _isGravityPassThroughActive.value = false
        setActiveForegroundOverride(EffectiveForegroundOverride.None)
        hasAppliedControl = false
        externalCameraBusy = false
        movedDuringExternalCameraBusy = false
        gravityBeforeExternalCameraBusy = null
        flatBeforeExternalCameraBusy = false
        clearDarkBackoff()
        disarmLowConfidenceRescue()
        ownHandoffRetryUntilMs = Long.MIN_VALUE
        recentDarkRoomAtMs = Long.MIN_VALUE
        lastPitchNudgeAtMs = Long.MIN_VALUE
        pendingFoldRecheck = false
        pendingFoldGravity = null
        lastKnownGravity = null
        lastKnownIsFlat = false
        lastKnownTiltFromCurrentDeg = Float.NaN
        lastKnownGravityCcwDeg = Float.NaN
        lastKnownUnitZ = 0f
        awaitingFreshGravityHeading = false
        preLockedFromPassThrough = false
        withheldPassThroughBecauseFlat = false
        motionGeneration = 0L
        cameraCounts = CameraCounts()
        isDeviceMoving = false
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
        leaveFixedRule()
        cancelPendingWork()
        faceRuleOwner = null
        clearDebugPreview()
        pendingFoldRecheck = false
        pendingFoldGravity = null
        lastKnownGravity = null
        lastKnownIsFlat = false
        lastKnownTiltFromCurrentDeg = Float.NaN
        lastKnownGravityCcwDeg = Float.NaN
        lastKnownUnitZ = 0f
        awaitingFreshGravityHeading = false
        preLockedFromPassThrough = false
        withheldPassThroughBecauseFlat = false
        isDeviceMoving = false
        hasAppliedControl = false
        externalCameraBusy = false
        movedDuringExternalCameraBusy = false
        gravityBeforeExternalCameraBusy = null
        flatBeforeExternalCameraBusy = false
        clearDarkBackoff()
        disarmLowConfidenceRescue()
        ownHandoffRetryUntilMs = Long.MIN_VALUE
        recentDarkRoomAtMs = Long.MIN_VALUE
        lastPitchNudgeAtMs = Long.MIN_VALUE
        _isYieldedToSystem.value = false
        _isGravityPassThroughActive.value = false
        setActiveForegroundOverride(EffectiveForegroundOverride.None)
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
            clearPassThrough()
            if (restrictToFaceRules) hasAppliedControl = false
        }
        // Always idempotently withdraw any forced overlay so standalone handoff (transfer=true),
        // FOLLOW_ROTATEYES, or OVERLAY_APP_ONLY never leaves a 1x1 overlay over the Lockscreen.
        rotationApplier.withdrawForcedOverlay()
        // Ordinary face control still owns its system snapshot. Preserve both AUTO=1
        // and its temporary pre-lock so the first fresh sample can guard or resume it.
        lastKnownTiltFromCurrentDeg = Float.NaN
        lastKnownGravityCcwDeg = Float.NaN
        lastKnownUnitZ = 0f
        externalCameraBusy = false
        movedDuringExternalCameraBusy = false
        gravityBeforeExternalCameraBusy = null
        flatBeforeExternalCameraBusy = false
        clearDarkBackoff()
        disarmLowConfidenceRescue()
        ownHandoffRetryUntilMs = Long.MIN_VALUE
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
        cancelUnlockDeferral()
        cameraRecoveryAtMs = 0L
        isDeviceMoving = false
        lastKnownGravity = proposedGravity
        // If Android rotated the display while asleep/unlocked (e.g. during AUTO=1 pass-through,
        // before first lock, or while yielded), sync _currentOrientation to reality so an immediate
        // tilt pre-lock never slams the phone back to a stale pre-sleep direction.
        if (!hasAppliedControl || _isYieldedToSystem.value || _isGravityPassThroughActive.value) {
            val liveDisplay = displayOrientationProvider?.invoke()
            if (liveDisplay != null && liveDisplay != _currentOrientation.value) {
                _currentOrientation.value = liveDisplay
                if (_isGravityPassThroughActive.value) {
                    _isGravityPassThroughActive.value = false
                    preLockedFromPassThrough = false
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
            hasAppliedControl && !_isYieldedToSystem.value && !_isGravityPassThroughActive.value &&
            rotationApplier.needsReassert(_currentOrientation.value)
        ) {
            // Screen-off removes global overlays too. A disabled or inconclusive unlock
            // probe must not leave a previously verified app without direction control.
            applyVerifiedLock()
        }
        externalCameraBusy = preconditions.hasCameraPermission() && !preconditions.isFrontCameraAvailable()
        val shouldForceFold = pendingFoldRecheck
        if (shouldForceFold) {
            // Defer screen-off fold recalibration by FOLD_TRANSITION_RECHECK_DELAY_MS so the inner/outer
            // display, front camera HAL, and GravityMonitor finish switching before the probe fires.
            if (!externalCameraBusy) {
                scheduleFoldRecheckFollowUp(lastKnownGravity ?: proposedGravity ?: pendingFoldGravity)
            }
            return
        }
        if (settings.recheckOnUnlock) {
            if (deferIfMovingDelayMs > 0L &&
                settings.sensitivityProfile.deferUnlockWhileMoving
            ) {
                pendingUnlockRecheck = true
                unlockDeferProposedGravity = proposedGravity
                val deadline = clockMs() + UNLOCK_DEFER_FALLBACK_MS
                unlockDeferDeadlineMs = deadline
                unlockDeferJob = scope.launch {
                    delay(deferIfMovingDelayMs)
                    if (!pendingUnlockRecheck) return@launch
                    if (isDeviceMoving) {
                        val remaining = (unlockDeferDeadlineMs - clockMs()).coerceAtLeast(0L)
                        if (remaining > 0L) delay(remaining)
                    }
                    if (!pendingUnlockRecheck) return@launch
                    val targetGravity = lastKnownGravity ?: unlockDeferProposedGravity
                    unlockDeferDeadlineMs = 0L
                    unlockDeferProposedGravity = null
                    unlockDeferJob = null
                    if (externalCameraBusy) {
                        // Keep pendingUnlockRecheck armed so onExternalCameraBusyChanged(false)
                        // runs UNLOCK_RECHECK once the camera is actually free, without clobbering
                        // the camera-busy report or spawning retries during an active call/selfie.
                        return@launch
                    }
                    pendingUnlockRecheck = false
                    val st = _state.value
                    if (st == ServiceState.STOPPED || st == ServiceState.DEGRADED ||
                        st == ServiceState.PAUSED_SCREEN_OFF || st == ServiceState.CAPTURING ||
                        st == ServiceState.INFERRING || _activeForegroundOverride.value.suspendsFaceProbes()
                    ) {
                        return@launch
                    }
                    cancelFollowUp()
                    debounceJob?.cancel()
                    debounceJob = null
                    pendingGravityCandidate = null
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
                            allowConfirmation = false,
                            attempt = 0,
                            isConfirmation = false
                        )
                    )
                }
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
                    allowConfirmation = false,
                    attempt = 0,
                    isConfirmation = false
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
        disarmLowConfidenceRescue()
        cancelUnlockDeferral()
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
            _isYieldedToSystem.value = false
            clearPassThrough()
            externalCameraBusy = false
            lastKnownUnitZ = 0f
            awaitingFreshGravityHeading = true
            _currentOrientation.value = liveOrientation
            pendingFoldRecheck = true
            pendingFoldGravity = proposedGravity
            return
        }
        // The old display's capture, inference and cooldown cannot control the new panel.
        leaveFixedRule()
        cancelPendingWork()
        _state.value = ServiceState.IDLE_MONITORING
        lastKnownGravity = proposedGravity
        lastKnownIsFlat = false
        lastKnownTiltFromCurrentDeg = Float.NaN
        lastKnownGravityCcwDeg = Float.NaN
        lastKnownUnitZ = 0f
        awaitingFreshGravityHeading = true
        hasAppliedControl = false
        // A busy old panel must not suppress the new one. Only inspect the camera
        // inventory after the new panel's rules have allowed face probes.
        externalCameraBusy = false
        _isYieldedToSystem.value = false
        clearPassThrough()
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
        externalCameraBusy = preconditions.hasCameraPermission() && !preconditions.isFrontCameraAvailable()
        if (externalCameraBusy) {
            return
        }

        scheduleFoldRecheckFollowUp(proposedGravity)
    }

    /**
     * Lightweight fold-recalibration trigger for early hardware hinge hints before DisplayManager
     * has actually swapped panels: schedules a clean recalibration WITHOUT wiping active
     * pass-through/controller ownership or leaking AUTO=1.
     */
    internal fun requestFoldRecalibration(proposedGravity: ScreenOrientation? = null) {
        val st = _state.value
        if (st == ServiceState.STOPPED || st == ServiceState.DEGRADED) return
        if (_activeForegroundOverride.value.suspendsFaceProbes()) return
        pendingFoldRecheck = true
        pendingFoldGravity = proposedGravity ?: lastKnownGravity
        if (st == ServiceState.PAUSED_SCREEN_OFF ||
            !preconditions.isScreenInteractive() ||
            preconditions.isKeyguardLocked() ||
            externalCameraBusy ||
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
        disarmLowConfidenceRescue()
        _currentOrientation.value = target
        _isGravityPassThroughActive.value = false
        preLockedFromPassThrough = false
        withheldPassThroughBecauseFlat = false
        clearPendingReapply()
    }

    private fun scheduleFoldRecheckFollowUp(proposedGravity: ScreenOrientation?) {
        scheduleCalibration(TriggerReason.FOLD_STATE_CHANGED, proposedGravity, FOLD_TRANSITION_RECHECK_DELAY_MS)
    }

    private fun scheduleCalibration(reason: TriggerReason, gravity: ScreenOrientation?, delayMs: Long) {
        val plan = FollowUpPlan(
            totalDelayMs = delayMs,
            reason = reason,
            nextContext = SettleContext(
                proposedGravity = gravity,
                delta3DDeg = 0f,
                pitchDeltaDeg = 0f,
                isBedPosture = false,
                allowConfirmation = false
            )
        )
        scheduleFollowUp(plan, delayMs)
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
        if (pendingDesiredOrientation != null) onDisplayChangeHint()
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

    fun onForegroundWindowChanged(isHomeOrRecents: Boolean) {
        onForegroundAppChanged(packageName = "", isHomeOrRecents = isHomeOrRecents)
    }

    private fun currentRule(): AppRotationRule =
        settings.perAppRules[currentForegroundPackage]?.ruleFor(currentFoldProfile) ?: AppRotationRule.DEFAULT

    private fun syncForegroundOverrideState(
        forceReapplyCurrentOverride: Boolean = false,
        calibrateFaceEntry: Boolean = true
    ) {
        val st = _state.value
        if (st == ServiceState.STOPPED || st == ServiceState.DEGRADED || st == ServiceState.PAUSED_SCREEN_OFF) {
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
            explicitFace && !canUseFaceRule -> EffectiveForegroundOverride.SystemNative
            else -> resolvedPolicyOverride
        }
        val prevOverride = _activeForegroundOverride.value
        val newOwner = currentForegroundPackage.takeIf { canUseFaceRule }
        if (newOwner != faceRuleOwner) {
            faceRuleOwner = newOwner
            if (!restrictToFaceRules) {
                // In GLOBAL mode, leaving FOLLOW_ROTATEYES for a normal DEFAULT app withdraws the
                // per-app forced overlay while keeping the verified face orientation seamlessly.
                if (newOwner == null) {
                    if (desiredOverride == EffectiveForegroundOverride.None && prevOverride == EffectiveForegroundOverride.None) {
                        if (hasAppliedControl && !_isYieldedToSystem.value && !externalCameraBusy) {
                            val desired = _currentOrientation.value
                            if (!isDeviceMoving &&
                                canUseGravityAlignedPassThrough(
                                    targetOrientation = desired,
                                    proposedGravity = lastKnownGravity,
                                    isFlatPosture = lastKnownIsFlat,
                                    activeSettings = settings
                                )
                            ) {
                                _isGravityPassThroughActive.value = true
                                preLockedFromPassThrough = false
                                withheldPassThroughBecauseFlat = false
                                clearPendingReapply()
                                rotationApplier.enableGravityAlignedPassThrough(desired)
                            } else {
                                rotationApplier.withdrawForcedOverlay()
                                rotationApplier.applyOrientation(desired)
                            }
                        } else {
                            rotationApplier.withdrawForcedOverlay()
                        }
                        return
                    }
                } else {
                    val releaseSuspended = prevOverride.suspendsFaceProbes() || prevOverride.isLauncherGuard()
                    val cancelledOwnCapture = probeWork?.isActive == true
                    leaveFixedRule()
                    cancelPendingWork()
                    if (cancelledOwnCapture) markOwnCameraHandoffWindow()
                    clearSuspendedMotion()
                    clearPassThrough()
                    _state.value = ServiceState.IDLE_MONITORING
                    setActiveForegroundOverride(desiredOverride)
                    if (releaseSuspended) {
                        _isYieldedToSystem.value = false
                        // Always restore control or yield so a prior ForceFixed / ForceSystemControl /
                        // ForceSystemAutoRotate rule is never leaked into the new app.
                        if (hasAppliedControl && !externalCameraBusy) {
                            applyVerifiedLock()
                        } else {
                            rotationApplier.yieldToSystem()
                        }
                    } else if (hasAppliedControl && !_isYieldedToSystem.value && !externalCameraBusy) {
                        // Escalate immediately to the forced overlay on FOLLOW_ROTATEYES entry so
                        // locked apps (WeChat/Genshin/Bilibili) cannot flash back before the probe finishes.
                        applyActiveFaceOrientation(_currentOrientation.value)
                    }
                    if (calibrateFaceEntry) {
                        pendingFoldRecheck = false
                        pendingFoldGravity = null
                        triggerManualProbe(TriggerReason.APP_RULE)
                    }
                    return
                }
            } else {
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
                if (cancelledOwnCapture) markOwnCameraHandoffWindow()
                clearSuspendedMotion()
                _state.value = ServiceState.IDLE_MONITORING
                clearPassThrough()
                _isYieldedToSystem.value = false
                hasAppliedControl = false
                if (desiredOverride == EffectiveForegroundOverride.None) {
                    if (releasePrevious) rotationApplier.yieldToSystem()
                    displayOrientationProvider?.invoke()?.let { _currentOrientation.value = it }
                    setActiveForegroundOverride(desiredOverride)
                    if (newOwner != null && calibrateFaceEntry) {
                        pendingFoldRecheck = false
                        pendingFoldGravity = null
                        triggerManualProbe(TriggerReason.APP_RULE)
                    }
                    return
                }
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
            !externalCameraBusy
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
        if (leavingRule && (_isYieldedToSystem.value || externalCameraBusy)) {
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
            disarmLowConfidenceRescue()
            _state.value = ServiceState.IDLE_MONITORING
            clearPassThrough()
            pendingFoldRecheck = false
            pendingFoldGravity = null
        }

        when (desiredOverride) {
            EffectiveForegroundOverride.None -> {
                if (prevOverride != EffectiveForegroundOverride.None) {
                    if (!_isYieldedToSystem.value && !externalCameraBusy) {
                        if (hasAppliedControl || (prevOverride.isLauncherGuard() && !retained)) {
                            // ZERO-FLASH GUARANTEE: Never yield back to ACCELEROMETER_ROTATION=1 when
                            // transitioning from Home/Recents into a launching App (even before the first
                            // visual probe finishes), UNLESS Face == Gravity pass-through is already verified.
                            val desired = _currentOrientation.value
                            if (hasAppliedControl &&
                                !isDeviceMoving &&
                                canUseGravityAlignedPassThrough(
                                    targetOrientation = desired,
                                    proposedGravity = lastKnownGravity,
                                    isFlatPosture = lastKnownIsFlat,
                                    activeSettings = settings
                                )
                            ) {
                                _isGravityPassThroughActive.value = true
                                preLockedFromPassThrough = false
                                withheldPassThroughBecauseFlat = false
                                clearPendingReapply()
                                rotationApplier.enableGravityAlignedPassThrough(desired)
                            } else {
                                _isGravityPassThroughActive.value = false
                                preLockedFromPassThrough = false
                                applyActiveFaceOrientation(desired)
                                if (hasAppliedControl && displayOrientationProvider != null) {
                                    startPendingReapplyWatchdog(desired)
                                }
                            }
                        } else {
                            // Exiting a non-launcher per-app rule (e.g. ForceFixed / ForceSystemControl) before
                            // AI has ever taken control -> cleanly restore OS control and sync display orientation.
                            _isGravityPassThroughActive.value = false
                            preLockedFromPassThrough = false
                            withheldPassThroughBecauseFlat = false
                            rotationApplier.yieldToSystem()
                            displayOrientationProvider?.invoke()?.let { _currentOrientation.value = it }
                        }
                    }
                }
            }

            EffectiveForegroundOverride.LauncherWithdrawOverlayOnly -> {
                clearPendingReapply()
                if (!_isYieldedToSystem.value && !externalCameraBusy) {
                    // Withdraw any Layer-1 overlay IMMEDIATELY while preserving coherent USER_ROTATION
                    // (or active Face==Gravity pass-through) so Landscape App -> Recents stays natively
                    // Landscape and Landscape App -> outer Home plays Android's native reverse animation!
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
                clearPendingReapply()
                _isGravityPassThroughActive.value = false
                preLockedFromPassThrough = false
                if (!_isYieldedToSystem.value && !externalCameraBusy) {
                    rotationApplier.suspendForLauncher(lockNatural = true, coherentOrientation = ScreenOrientation.PORTRAIT)
                }
            }

            EffectiveForegroundOverride.SystemNative -> {
                if (restrictToFaceRules) {
                    hasAppliedControl = false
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
                    beforeFixed = PreviousControl(_currentOrientation.value, _isYieldedToSystem.value)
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
    }

    // Sensors can be parked for the entire rule. Neither old samples nor queued callbacks
    // may enable native auto-rotate on exit.
    private fun clearSuspendedMotion() {
        lastPitchNudgeAtMs = Long.MIN_VALUE
        isDeviceMoving = false
        lastKnownGravity = null
        lastKnownIsFlat = false
        resetUprightRescueProgress()
    }

    private fun clearPassThrough() {
        _isGravityPassThroughActive.value = false
        preLockedFromPassThrough = false
        withheldPassThroughBecauseFlat = false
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

    /**
     * Checks whether Gravity-Aligned Native Auto-Rotate Pass-Through (`ACCELEROMETER_ROTATION = 1`)
     * is safe and coherent for [targetOrientation]:
     * - Toggle enabled (default ON in V0.6.0; OFF restores 100% V0.5.0 pure AUTO=0 lock),
     * - No launcher hard-lock or explicit per-app custom rule (including `FOLLOW_ROTATEYES`) active,
     * - Device is NOT flat (avoiding flat-table / ceiling-gazing gravity jitter),
     * - Resolved Earth gravity strictly equals the face-verified [targetOrientation],
     * - Avoids 180° pass-through on portrait-natural outer screens where OS AUTO=1 ignores 180°.
     */
    private fun canUseGravityAlignedPassThrough(
        targetOrientation: ScreenOrientation,
        proposedGravity: ScreenOrientation?,
        isFlatPosture: Boolean,
        activeSettings: AppSettings,
        isBedOrHighPitch: Boolean = false
    ): Boolean {
        if (!activeSettings.gravityAlignedPassThroughEnabled) return false
        // Explicit per-app FOLLOW_ROTATEYES rules must strictly enforce via overlay so locked apps
        // (WeChat, Bilibili, Genshin, etc.) never snap back when releasing to native AUTO=1.
        if (isExplicitFaceRuleActive) return false
        val ov = _activeForegroundOverride.value
        if (ov != EffectiveForegroundOverride.None &&
            ov != EffectiveForegroundOverride.LauncherWithdrawOverlayOnly
        ) {
            return false
        }
        if (isFlatPosture || isBedOrHighPitch || awaitingFreshGravityHeading) return false
        if (abs(lastKnownUnitZ) >= PASS_THROUGH_MAX_ABS_UNIT_Z ||
            lastKnownUnitZ <= PASS_THROUGH_BED_UNIT_Z
        ) {
            return false
        }
        if (proposedGravity == null || proposedGravity != targetOrientation) return false
        // Never enable native AUTO=1 when the phone is tilted sideways (e.g. 45° side-lying in bed,
        // where proposedGravity still equals targetOrientation under 55° hysteresis, yet Android's
        // WindowOrientationListener would immediately rotate 90° and ping-pong with our 26° pre-lock!).
        val tiltFromTargetDeg = when {
            lastKnownGravityCcwDeg.isFinite() ->
                ScreenOrientation.angularDistance(lastKnownGravityCcwDeg, targetOrientation.degrees.toFloat())
            targetOrientation == _currentOrientation.value && lastKnownTiltFromCurrentDeg.isFinite() ->
                lastKnownTiltFromCurrentDeg
            else -> 0f
        }
        if (tiltFromTargetDeg >= PASS_THROUGH_RESUME_MAX_TILT_DEG) return false
        // Portrait-natural displays (including portrait-natural wide foldables like 1280x1809 inner
        // screens) often reject 180° in OS AUTO=1 (WindowOrientationListener jumps to 0°/90°), so
        // only allow 180° native pass-through on true landscape-natural panels.
        if (targetOrientation == ScreenOrientation.REVERSE_PORTRAIT && !currentIsNaturalLandscape) {
            return false
        }
        // Overlay-only access cannot enable native auto-rotate. Do not report a
        // pass-through or reattach a fallback overlay on Home in that case.
        return preconditions.canEnableSystemAutoRotate()
    }

    /**
     * Ultra-lightweight 20 Hz continuous gravity tilt stream from [dev.rotateyes.sensor.GravityMonitor].
     *
     * Whenever Gravity-Aligned Pass-Through (`ACCELEROMETER_ROTATION = 1`) is active, pre-locks
     * `ACCELEROMETER_ROTATION = 0` at the current verified orientation the instant tilt crosses
     * [PASS_THROUGH_PRELOCK_TILT_DEG] (26°), fast-motion tilt crosses [PASS_THROUGH_FAST_PRELOCK_TILT_DEG]
     * (16°), high-pitch/bed pitch is entered, or the phone tilts flat — hundreds of milliseconds
     * BEFORE Android's ~55°/300ms WindowOrientationListener can flash a wrong orientation!
     */
    fun onLiveGravitySample(
        tiltFromCurrentDeg: Float,
        isFlat: Boolean,
        proposedGravity: ScreenOrientation?,
        continuousCcwDeg: Float = Float.NaN,
        unitZ: Float = 0f
    ) {
        if (_activeForegroundOverride.value.suspendsFaceProbes()) return
        lastKnownIsFlat = isFlat
        lastKnownUnitZ = if (unitZ.isFinite()) unitZ.coerceIn(-1f, 1f) else 0f
        if (isFlat) {
            // Clear stale pre-desk gravity so flat-desk probes or transitions never inherit an old bucket.
            lastKnownGravity = null
            lastKnownTiltFromCurrentDeg = Float.NaN
            lastKnownGravityCcwDeg = Float.NaN
            awaitingFreshGravityHeading = true
        } else {
            lastKnownTiltFromCurrentDeg = tiltFromCurrentDeg
            lastKnownGravityCcwDeg = continuousCcwDeg
            if (continuousCcwDeg.isFinite() || tiltFromCurrentDeg.isFinite()) {
                awaitingFreshGravityHeading = false
            }
            if (proposedGravity != null) {
                lastKnownGravity = proposedGravity
            }
        }

        if (!_isGravityPassThroughActive.value) {
            evaluateZeroCameraUprightRescue(
                isFlat = isFlat,
                proposedGravity = proposedGravity,
                continuousCcwDeg = continuousCcwDeg,
                unitZ = lastKnownUnitZ
            )
            return
        }

        val st = _state.value
        if (st == ServiceState.STOPPED ||
            st == ServiceState.DEGRADED ||
            st == ServiceState.PAUSED_SCREEN_OFF ||
            _isYieldedToSystem.value ||
            externalCameraBusy
        ) {
            return
        }

        val shouldPreLock = isFlat ||
            abs(lastKnownUnitZ) >= PASS_THROUGH_PRELOCK_ABS_UNIT_Z ||
            lastKnownUnitZ <= PASS_THROUGH_BED_UNIT_Z ||
            tiltFromCurrentDeg >= PASS_THROUGH_PRELOCK_TILT_DEG ||
            (isDeviceMoving && tiltFromCurrentDeg >= PASS_THROUGH_FAST_PRELOCK_TILT_DEG)

        if (shouldPreLock) {
            _isGravityPassThroughActive.value = false
            preLockedFromPassThrough = true
            applyVerifiedLock()
        }
    }

    /**
     * Zero-camera dark/low-confidence stuck-orientation self-rescue ("暗光低置信度防烂尾兜底"):
     * When a dark or low-confidence probe left the screen misaligned (e.g. stuck in Landscape after a
     * dark miss, or yielded while Control Center AUTO=0 kept stale USER_ROTATION), and 20 Hz/12.5 Hz
     * gravity+gyro sensors continuously confirm an unmistakable, stationary, non-bed, non-flat upright
     * posture (tilt <= 18°, unitZ in [-0.22, +0.62]) for >= 1.2s, automatically realign to gravity
     * without opening the camera — while strictly preserving verified side-lying locks.
     */
    private fun evaluateZeroCameraUprightRescue(
        isFlat: Boolean,
        proposedGravity: ScreenOrientation?,
        continuousCcwDeg: Float,
        unitZ: Float
    ) {
        if (!lowConfidenceRescueArmed) return
        val st = _state.value
        val activeIdle = st == ServiceState.IDLE_MONITORING ||
            st == ServiceState.COOLDOWN ||
            st == ServiceState.RECHECKING
        if (!activeIdle ||
            isDeviceMoving ||
            externalCameraBusy ||
            _activeForegroundOverride.value.suspendsFaceProbes()
        ) {
            resetUprightRescueProgress()
            return
        }
        if (isFlat ||
            proposedGravity == null ||
            !continuousCcwDeg.isFinite() ||
            unitZ < UPRIGHT_RESCUE_MIN_UNIT_Z ||
            unitZ > UPRIGHT_RESCUE_MAX_UNIT_Z ||
            (proposedGravity == ScreenOrientation.REVERSE_PORTRAIT && !isRotation180Allowed())
        ) {
            resetUprightRescueProgress()
            return
        }
        val tiltFromTarget = ScreenOrientation.angularDistance(continuousCcwDeg, proposedGravity.degrees.toFloat())
        val curOrient = _currentOrientation.value
        // Reject geometry- and policy-ineligible samples before calling PowerManager, KeyguardManager or Display.
        if (tiltFromTarget > UPRIGHT_RESCUE_MAX_TILT_DEG ||
            isUprightRescueBlockedByPolicy(curOrient, proposedGravity) ||
            !preconditions.isScreenInteractive() || preconditions.isKeyguardLocked()
        ) {
            resetUprightRescueProgress()
            return
        }
        val liveDisplay = displayOrientationProvider?.invoke()
        val needsCorrection = curOrient != proposedGravity || (liveDisplay != null && liveDisplay != proposedGravity)
        if (!needsCorrection) {
            disarmLowConfidenceRescue()
            return
        }

        val now = clockMs()
        val gap = now - lastUprightSampleMs
        lastUprightSampleMs = now
        if (uprightRescueTarget != proposedGravity || gap !in 0L..UPRIGHT_RESCUE_MAX_GAP_MS) {
            uprightRescueTarget = proposedGravity
            uprightRescueSinceMs = now
            uprightRescueSampleCount = 1
            return
        }
        uprightRescueSampleCount++
        val holdMs = settings.sensitivityProfile.uprightRescueHoldMs
        val minSamples = (holdMs / 200L).toInt().coerceAtLeast(4)
        if ((now - uprightRescueSinceMs) < holdMs ||
            uprightRescueSampleCount < minSamples
        ) {
            return
        }

        // Sustained steady upright posture confirmed over multiple samples — rescue with ZERO camera opens!
        disarmLowConfidenceRescue()
        clearDarkBackoff()
        cancelFollowUp()
        val prevOrient = _currentOrientation.value
        val activeSettings = settings
        val activeOv = _activeForegroundOverride.value
        val usePassThrough = canUseGravityAlignedPassThrough(
            targetOrientation = proposedGravity,
            proposedGravity = proposedGravity,
            isFlatPosture = false,
            activeSettings = activeSettings,
            isBedOrHighPitch = false
        )
        _currentOrientation.value = proposedGravity
        hasAppliedControl = true
        _isYieldedToSystem.value = false
        withheldPassThroughBecauseFlat = false
        when {
            activeOv == EffectiveForegroundOverride.LauncherNaturalLock -> {
                _isGravityPassThroughActive.value = false
                preLockedFromPassThrough = false
                clearPendingReapply()
                rotationApplier.suspendForLauncher(lockNatural = true, coherentOrientation = ScreenOrientation.PORTRAIT)
            }
            usePassThrough -> {
                _isGravityPassThroughActive.value = true
                preLockedFromPassThrough = false
                clearPendingReapply()
                rotationApplier.enableGravityAlignedPassThrough(proposedGravity)
            }
            activeOv == EffectiveForegroundOverride.LauncherWithdrawOverlayOnly -> {
                _isGravityPassThroughActive.value = false
                preLockedFromPassThrough = false
                clearPendingReapply()
                rotationApplier.suspendForLauncher(lockNatural = false, coherentOrientation = proposedGravity)
            }
            else -> {
                _isGravityPassThroughActive.value = false
                preLockedFromPassThrough = false
                if (liveDisplay != null && liveDisplay != proposedGravity && prevOrient == proposedGravity) {
                    reapplyActiveFaceOrientation(liveDisplay, proposedGravity)
                } else {
                    applyActiveFaceOrientation(proposedGravity)
                }
                if (displayOrientationProvider != null) {
                    startPendingReapplyWatchdog(proposedGravity)
                } else {
                    clearPendingReapply()
                }
            }
        }
        if (_state.value == ServiceState.RECHECKING) {
            _state.value = ServiceState.IDLE_MONITORING
        }
        onAnchorAcknowledged?.invoke()
        val summary = "暗光低置信度防烂尾兜底：重力连续确认直立（倾角 ${"%.1f".format(tiltFromTarget)}°），零前摄自动回正至 ${proposedGravity.shortLabelForDisplay(currentIsNaturalLandscape)}"
        _lastReport.value?.debugRgbaBytes?.fill(0)
        _lastReport.value = ProbeReport(
            timestampMs = System.currentTimeMillis(),
            triggerReason = TriggerReason.GRAVITY_CHANGE,
            sensorOrientationDeg = -1,
            proposedGravityOrientation = proposedGravity,
            previousOrientation = prevOrient,
            appliedOrientation = proposedGravity,
            probeElapsedMs = 0L,
            captureMs = 0L,
            inferMs = 0L,
            totalPasses = 0,
            meanLuma = _lastReport.value?.meanLuma ?: 0f,
            usedLowLightBoost = false,
            outcome = ProbeOutcome.Skipped(summary),
            decisionSummary = summary,
            displayProfile = currentFoldProfile,
            yieldedToSystem = false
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
        val provider = displayOrientationProvider ?: return
        if (!isWatchdogEligible()) return
        val desired = pendingDesiredOrientation ?: if (isExplicitFaceRuleActive && hasAppliedControl) {
            _currentOrientation.value
        } else {
            return
        }
        val liveActual = provider.invoke()
        if (liveActual == desired) {
            clearPendingReapply()
        } else {
            reapplyActiveFaceOrientation(liveActual, desired)
            if (pendingDesiredOrientation == null) {
                startPendingReapplyWatchdog(desired)
            }
        }
    }

    /**
     * Real-time external front-camera occupation hook (selfie camera, face payment / KYC liveness,
     * video calls). Strictly avoids competing for camera hardware, applies [CameraBusyPolicy], and
     * automatically schedules a single clean recovery recheck once the external app releases the camera.
     */
    fun onExternalCameraBusyChanged(busy: Boolean, proposedGravity: ScreenOrientation? = null) {
        val currentState = _state.value
        if (currentState == ServiceState.STOPPED ||
            currentState == ServiceState.DEGRADED ||
            currentState == ServiceState.PAUSED_SCREEN_OFF
        ) {
            externalCameraBusy = busy
            return
        }

        externalCameraBusy = busy
        // Camera ownership must not undo a fixed/whitelisted rule or schedule a capture in it.
        if (_activeForegroundOverride.value.suspendsFaceProbes()) return
        val activeSettings = settings

        if (busy) {
            ownHandoffRetryUntilMs = Long.MIN_VALUE
            movedDuringExternalCameraBusy = false
            gravityBeforeExternalCameraBusy = lastKnownGravity
            flatBeforeExternalCameraBusy = lastKnownIsFlat
            cancelPendingWork(preserveUnlock = true)
            _state.value = ServiceState.IDLE_MONITORING

            // Lockscreen Face Unlock briefly grabs the front camera right before entering Home.
            // Do NOT yieldToSystem() while keyguard is locked, otherwise ACCELEROMETER_ROTATION flips
            // back to 1 right before the user taps an App -> instant landscape flash!
            if (preconditions.isKeyguardLocked()) {
                return
            }

            val curOrient = _currentOrientation.value
            val wasPassThrough = _isGravityPassThroughActive.value
            _isGravityPassThroughActive.value = false
            preLockedFromPassThrough = false
            withheldPassThroughBecauseFlat = false
            val summary = if (activeSettings.cameraBusyPolicy == CameraBusyPolicy.YIELD_TO_SYSTEM) {
                beforeFixed = if (holdingFixedInRecents) beforeFixed?.copy(yielded = true) else null
                rotationApplier.yieldToSystem()
                _isYieldedToSystem.value = true
                hasAppliedControl = false
                "前摄正被其他应用占用（自拍/刷脸/通话），已避让并交还系统原生控制"
            } else {
                if (wasPassThrough) applyVerifiedLock()
                "前摄正被其他应用占用（自拍/刷脸/通话），已避让并保持 ${curOrient.shortLabel}"
            }

            _lastReport.value?.debugRgbaBytes?.fill(0)
            _lastReport.value = ProbeReport(
                timestampMs = System.currentTimeMillis(),
                triggerReason = TriggerReason.POSTURE_SETTLED,
                sensorOrientationDeg = -1,
                proposedGravityOrientation = proposedGravity,
                previousOrientation = curOrient,
                appliedOrientation = curOrient,
                captureMs = 0L,
                inferMs = 0L,
                totalPasses = 0,
                meanLuma = 0f,
                usedLowLightBoost = false,
                outcome = ProbeOutcome.Skipped(summary),
                decisionSummary = summary,
                yieldedToSystem = _isYieldedToSystem.value
            )
        } else {
            val movedWhileBusy = movedDuringExternalCameraBusy
            val gravityBeforeBusy = gravityBeforeExternalCameraBusy
            val flatBeforeBusy = flatBeforeExternalCameraBusy
            movedDuringExternalCameraBusy = false
            gravityBeforeExternalCameraBusy = null
            flatBeforeExternalCameraBusy = false
            // External app released front camera -> schedule a single clean recovery probe after 450ms
            // when state may have drifted (yielded, fold pending, uncalibrated, moved/flat/gravity/display changed, or EXTREME).
            if (!preconditions.isScreenInteractive() || preconditions.isKeyguardLocked()) return
            if (currentState == ServiceState.CAPTURING || currentState == ServiceState.INFERRING) return
            // A live unlock timer already owns this release. After it fires, an
            // interrupted capture must still be resumed even on a stationary phone.
            if (unlockDeferJob != null) return

            val curOrient = _currentOrientation.value
            val effectiveGravityNow = proposedGravity ?: lastKnownGravity
            val postureChanged = flatBeforeBusy != lastKnownIsFlat || gravityBeforeBusy != effectiveGravityNow
            val canSkipStationaryRecovery = !isDeviceMoving &&
                activeSettings.sensitivityProfile != SensitivityProfile.EXTREME &&
                !pendingFoldRecheck &&
                !pendingUnlockRecheck &&
                !_isYieldedToSystem.value &&
                hasAppliedControl &&
                !movedWhileBusy &&
                !postureChanged &&
                (displayOrientationProvider == null || displayOrientationProvider.invoke() == curOrient) &&
                !needsActiveFaceReassert(curOrient)
            if (canSkipStationaryRecovery) {
                if (!_isGravityPassThroughActive.value &&
                    canUseGravityAlignedPassThrough(
                        targetOrientation = curOrient,
                        proposedGravity = effectiveGravityNow,
                        isFlatPosture = lastKnownIsFlat,
                        activeSettings = activeSettings
                    )
                ) {
                    _isGravityPassThroughActive.value = true
                    preLockedFromPassThrough = false
                    withheldPassThroughBecauseFlat = false
                    clearPendingReapply()
                    rotationApplier.enableGravityAlignedPassThrough(curOrient)
                }
                return
            }

            // Keep the original release deadline through motion. A turn can supply its own
            // calibration, but a small return-to-start gesture cannot erase the recovery.
            cameraRecoveryAtMs = clockMs() + CAMERA_RELEASE_RECHECK_DELAY_MS
            if (!isDeviceMoving) resumeCameraRecovery(effectiveGravityNow)
        }
    }

    private fun resumeCameraRecovery(gravity: ScreenOrientation?) {
        val reason = when {
            pendingFoldRecheck -> TriggerReason.FOLD_STATE_CHANGED
            pendingUnlockRecheck -> TriggerReason.UNLOCK_RECHECK
            else -> TriggerReason.CAMERA_RELEASED_RECHECK
        }
        val remaining = (cameraRecoveryAtMs - clockMs()).coerceAtLeast(0L)
        scheduleCalibration(reason, gravity ?: pendingFoldGravity, remaining)
    }

    /**
     * Public idempotent self-heal check callable from both [onMotionEvent] and interactive service
     * watchdogs/resume hooks. Recovers automatically from:
     * 1. Stuck [ServiceState.PAUSED_SCREEN_OFF] while screen is already awake & unlocked;
     * 2. Stalled [ServiceState.CAPTURING]/[ServiceState.INFERRING] or expired [ServiceState.COOLDOWN];
     * 3. Stale cached [externalCameraBusy] when live Camera2 reports front camera available.
     */
    fun checkHealthSelfHeal(): Boolean {
        var currentState = _state.value
        if (currentState == ServiceState.STOPPED || currentState == ServiceState.DEGRADED) {
            return false
        }
        var healed = false
        if (currentState == ServiceState.PAUSED_SCREEN_OFF) {
            if (preconditions.isScreenInteractive() && !preconditions.isKeyguardLocked()) {
                onScreenUnlocked(proposedGravity = lastKnownGravity)
                return true
            } else {
                return false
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
            followUpJob?.isActive != true
        ) {
            _state.value = ServiceState.IDLE_MONITORING
            healed = true
        }
        return onCameraAvailableHint() || healed
    }

    /** A release hint and the fallback health check share a single, idempotent recovery. */
    internal fun onCameraAvailableHint(): Boolean {
        if (!externalCameraBusy || _activeForegroundOverride.value.suspendsFaceProbes() ||
            _state.value == ServiceState.PAUSED_SCREEN_OFF || _state.value == ServiceState.STOPPED ||
            _state.value == ServiceState.DEGRADED || !preconditions.isFrontCameraAvailable()
        ) return false
        onExternalCameraBusyChanged(busy = false, proposedGravity = lastKnownGravity)
        return true
    }

    /**
     * Primary V0.3+ sensor entrypoint driven by [dev.rotateyes.core.motion.MotionSettlementTracker].
     * Holds off while the phone is moving, probes once truly still, defers settlements that arrive
     * during cooldown instead of dropping them, and stays 100% quiet once settled.
     */
    fun onMotionEvent(event: MotionEvent) {
        if (_state.value == ServiceState.STOPPED || _state.value == ServiceState.DEGRADED) {
            return
        }
        // Moving events can arrive at 20 Hz. Check Camera2 on settlement, pitch-nudge, and the
        // service heartbeat, never continuously while another app is using the front camera.
        if (event is MotionEvent.Settled || event is MotionEvent.PitchNudge || _state.value == ServiceState.PAUSED_SCREEN_OFF) {
            checkHealthSelfHeal()
        }
        val currentState = _state.value
        if (currentState == ServiceState.PAUSED_SCREEN_OFF) {
            return
        }

        // While another app (selfie/payment/video call) owns the front camera OR a per-app
        // whitelist/fixed-direction rule is active, stay strictly hands-off (0 wasted camera wakes).
        if (_activeForegroundOverride.value.suspendsFaceProbes()) {
            if (event !is MotionEvent.Moving) fixedGuard.checkNow()
            return
        }
        if (externalCameraBusy) {
            when (event) {
                is MotionEvent.Moving -> {
                    motionGeneration++
                    isDeviceMoving = true
                    movedDuringExternalCameraBusy = true
                }
                is MotionEvent.Settled -> {
                    isDeviceMoving = false
                    if (event.delta3DDeg >= 10f || event.gravityBucketChanged) {
                        movedDuringExternalCameraBusy = true
                    }
                }
                is MotionEvent.PitchNudge -> {
                    isDeviceMoving = false
                    movedDuringExternalCameraBusy = true
                }
            }
            return
        }

        when (event) {
            is MotionEvent.PitchNudge -> {
                clearDarkBackoff()
                disarmLowConfidenceRescue()
                cancelUnlockDeferral()
                isDeviceMoving = false
                val nudgeIsFlat = event.isFaceUpFlat || event.isFaceDownFlat
                lastKnownIsFlat = nudgeIsFlat
                if (nudgeIsFlat) {
                    lastKnownGravity = null
                } else if (event.proposedGravity != null) {
                    lastKnownGravity = event.proposedGravity
                }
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
                cancelFollowUp()
                debounceJob?.cancel()
                debounceJob = null
                pendingGravityCandidate = null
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
                        attempt = 0,
                        isConfirmation = false,
                        isFaceUpFlat = event.isFaceUpFlat
                    )
                )
            }

            is MotionEvent.Moving -> {
                // Keep PitchNudgeDetector's snappy 38°/s settle trigger untouched while ignoring
                // brief wrist-recoil tail Moving (<22° & <65°/s) within 260ms so dark rescue is not killed.
                val isPitchNudgeTailBounce = lastPitchNudgeAtMs != Long.MIN_VALUE &&
                    (clockMs() - lastPitchNudgeAtMs) in 0L..PITCH_NUDGE_TAIL_GUARD_MS &&
                    event.peakExcursionDeg < PITCH_NUDGE_TAIL_MAX_EXCURSION_DEG &&
                    event.speedDegPerSec < PITCH_NUDGE_TAIL_MAX_SPEED_DEG_PER_SEC
                if (isPitchNudgeTailBounce) {
                    return
                }
                lastPitchNudgeAtMs = Long.MIN_VALUE
                motionGeneration++
                isDeviceMoving = true
                resetUprightRescueProgress()
                cancelFollowUp()
                debounceJob?.cancel()
                debounceJob = null
                pendingGravityCandidate = null
                deferredSettledEvent = null
                invalidateRescue()
                if (currentState == ServiceState.IDLE_MONITORING || currentState == ServiceState.RECHECKING) {
                    _state.value = ServiceState.DEBOUNCING
                }
            }

            is MotionEvent.Settled -> {
                lastPitchNudgeAtMs = Long.MIN_VALUE
                isDeviceMoving = false
                val settledIsFlat = event.isFaceUpFlat || event.isFaceDownFlat
                lastKnownIsFlat = settledIsFlat
                if (settledIsFlat) {
                    lastKnownGravity = null
                } else if (event.proposedGravity != null) {
                    lastKnownGravity = event.proposedGravity
                }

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
                    cancelUnlockDeferral()
                    cancelFollowUp()
                    debounceJob?.cancel()
                    debounceJob = null
                    pendingGravityCandidate = null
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
                            attempt = 0,
                            isConfirmation = false,
                            isFaceUpFlat = event.isFaceUpFlat
                        )
                    )
                    return
                }

                // Pocket-pull unlock deferral: hands settled after biometric unlock -> run the
                // single clean UNLOCK_RECHECK probe now instead of wasting a blind mid-air frame.
                if (pendingUnlockRecheck &&
                    currentState != ServiceState.CAPTURING && currentState != ServiceState.INFERRING
                ) {
                    val targetGravity = event.proposedGravity ?: unlockDeferProposedGravity ?: lastKnownGravity
                    cancelUnlockDeferral()
                    cancelFollowUp()
                    debounceJob?.cancel()
                    debounceJob = null
                    pendingGravityCandidate = null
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
                            attempt = 0,
                            isConfirmation = false,
                            isFaceUpFlat = event.isFaceUpFlat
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
                    inDarkBackoff = isInDarkBackoff()
                )

                if (!decision.shouldTrigger) {
                    if (cameraRecoveryAtMs != 0L) {
                        resumeCameraRecovery(event.proposedGravity)
                        return
                    }
                    if (decision.shouldAcknowledgeAnchor) {
                        onAnchorAcknowledged?.invoke()
                    }
                    // Two zero-camera pass-through resume paths when the phone settles upright/tilted
                    // with gravity strictly matching the already face-verified orientation:
                    // 1) Brief tilt pre-locked AUTO=0 and returned to the same Face==Gravity posture;
                    // 2) Phone was previously verified flat on a desk (withheldPassThroughBecauseFlat)
                    //    and user gently lifted/propped it up so Bilibili/video auto-rotate works again!
                    if ((preLockedFromPassThrough || withheldPassThroughBecauseFlat) &&
                        !_isYieldedToSystem.value &&
                        !isDeviceMoving &&
                        liveDisplayOrient == curOrient &&
                        canUseGravityAlignedPassThrough(
                            targetOrientation = curOrient,
                            proposedGravity = event.proposedGravity ?: lastKnownGravity,
                            isFlatPosture = settledIsFlat,
                            activeSettings = activeSettings,
                            isBedOrHighPitch = event.isBedPosture || event.isHighPitch
                        )
                    ) {
                        _isGravityPassThroughActive.value = true
                        preLockedFromPassThrough = false
                        withheldPassThroughBecauseFlat = false
                        clearPendingReapply()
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
                        cancelFollowUp()
                        _state.value = ServiceState.COOLDOWN
                        followUpJob = scope.launch {
                            if (remainingMs > 0L) delay(remainingMs)
                            val pending = deferredSettledEvent
                            deferredSettledEvent = null
                            if (_state.value == ServiceState.COOLDOWN) {
                                if (pending != null) dispatchSettledProbe(pending)
                                else _state.value = ServiceState.IDLE_MONITORING
                            }
                        }
                    }
                    return
                }

                dispatchSettledProbe(event, allowConfirmationOverride = decision.allowConfirmation)
            }
        }
    }

    private fun dispatchSettledProbe(
        event: MotionEvent.Settled,
        allowConfirmationOverride: Boolean? = null
    ) {
        cancelFollowUp()
        debounceJob?.cancel()
        debounceJob = null
        pendingGravityCandidate = null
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
                attempt = 0,
                isConfirmation = false,
                isFaceUpFlat = event.isFaceUpFlat,
                isHighPitch = event.isHighPitch,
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
        if (externalCameraBusy || _activeForegroundOverride.value.suspendsFaceProbes()) {
            return
        }

        if (candidate == _currentOrientation.value) {
            if (currentState == ServiceState.DEBOUNCING) {
                debounceJob?.cancel()
                debounceJob = null
                pendingGravityCandidate = null
                _state.value = ServiceState.IDLE_MONITORING
            }
            return
        }

        if (clockMs() < cooldownUntilMs) return

        if (pendingGravityCandidate == candidate && debounceJob?.isActive == true) {
            return
        }

        pendingGravityCandidate = candidate
        debounceJob?.cancel()
        _state.value = ServiceState.DEBOUNCING
        val debounceDuration = settings.debounceMs
        debounceJob = scope.launch {
            delay(debounceDuration)
            pendingGravityCandidate = null
            launchProbe(
                reason = TriggerReason.GRAVITY_CHANGE,
                proposedGravity = candidate,
                includeDebugImage = false,
                settleContext = null
            )
        }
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
            (currentState == ServiceState.STOPPED || currentState == ServiceState.DEGRADED ||
                currentState == ServiceState.PAUSED_SCREEN_OFF || _activeForegroundOverride.value.suspendsFaceProbes())
        ) {
            return
        }
        if (!bypassCooldown && clockMs() < cooldownUntilMs) {
            return
        }
        if (reason != TriggerReason.MANUAL_DEBUG) {
            clearDarkBackoff()
            cancelUnlockDeferral()
        }
        debounceJob?.cancel()
        debounceJob = null
        cancelFollowUp()
        pendingGravityCandidate = null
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
            !_isYieldedToSystem.value &&
            !_isGravityPassThroughActive.value
        val curOrientation = if (!curOrientationVerified) {
            displayOrientationProvider?.invoke() ?: _currentOrientation.value
        } else {
            _currentOrientation.value
        }
        val requestSettings = settings
        val recoveringCamera = cameraRecoveryAtMs != 0L
        cameraRecoveryAtMs = 0L
        val standaloneDiagnostic = isDebug && (prevState == ServiceState.STOPPED ||
            prevState == ServiceState.DEGRADED || prevState == ServiceState.PAUSED_SCREEN_OFF)

        if (!isDebug && (_activeForegroundOverride.value.suspendsFaceProbes() ||
                (restrictToFaceRules && faceRuleOwner == null))
        ) return
        val permitted = preconditions.hasCameraPermission()
        if (!isDebug && !permitted && faceRuleOwner != null) {
            syncForegroundOverrideState()
            return
        }
        if (!isDebug || !permitted) {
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
            if (skipReason != null) {
                if (reason == TriggerReason.UNLOCK_RECHECK) {
                    pendingUnlockRecheck = cameraBusyOnly && requestSettings.recheckOnUnlock
                    if (pendingUnlockRecheck) externalCameraBusy = true
                }
                val inOwnCameraHandoff = cameraBusyOnly &&
                    ownHandoffRetryUntilMs != Long.MIN_VALUE &&
                    clockMs() < ownHandoffRetryUntilMs
                // Switching apps can cancel our own capture before Camera2 has released the
                // lens. Its release callback may be suppressed as self-capture. Let the
                // existing interactive health check recover this entry even when stationary.
                val busyRule = faceRuleOwner != null && reason == TriggerReason.APP_RULE
                if (cameraBusyOnly && (busyRule || recoveringCamera || inOwnCameraHandoff ||
                        reason == TriggerReason.PITCH_NUDGE)
                ) {
                    externalCameraBusy = true
                    movedDuringExternalCameraBusy = true
                }
                // During brief unlock Face-Auth HAL teardown, foldable inner/outer camera swap,
                // or our own recently cancelled capture handoff, keep existing rotation lock intact
                // instead of flipping ACCELEROMETER_ROTATION=1!
                val isTransientSystemHandoff = reason == TriggerReason.UNLOCK_RECHECK ||
                    reason == TriggerReason.FOLD_STATE_CHANGED ||
                    inOwnCameraHandoff
                if (reason == TriggerReason.FOLD_STATE_CHANGED) {
                    pendingFoldRecheck = true
                    pendingFoldGravity = proposedGravity ?: pendingFoldGravity
                }
                val effectiveReason = if (cameraBusyOnly &&
                    !isTransientSystemHandoff &&
                    requestSettings.cameraBusyPolicy == CameraBusyPolicy.YIELD_TO_SYSTEM
                ) {
                    clearPendingReapply()
                    _isGravityPassThroughActive.value = false
                    preLockedFromPassThrough = false
                    beforeFixed = if (holdingFixedInRecents) beforeFixed?.copy(yielded = true) else null
                    rotationApplier.yieldToSystem()
                    _isYieldedToSystem.value = true
                    hasAppliedControl = false
                    "前摄正被其他应用占用（自拍/刷脸/通话），已避让并交还系统原生控制"
                } else {
                    skipReason
                }
                val skippedOutcome = ProbeOutcome.Skipped(effectiveReason)
                _lastReport.value?.debugRgbaBytes?.fill(0)
                _lastReport.value = ProbeReport(
                    timestampMs = System.currentTimeMillis(),
                    triggerReason = reason,
                    sensorOrientationDeg = -1,
                    proposedGravityOrientation = proposedGravity,
                    previousOrientation = curOrientation,
                    appliedOrientation = curOrientation,
                    captureMs = 0L,
                    inferMs = 0L,
                    totalPasses = 0,
                    meanLuma = 0f,
                    usedLowLightBoost = false,
                    outcome = skippedOutcome,
                    decisionSummary = effectiveReason,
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
                // handoff, allow a gentle retry; for sustained external usage, release wakes us.
                if (cameraBusyOnly &&
                    isTransientSystemHandoff &&
                    requestSettings.postSettleRecheckEnabled &&
                    settleContext != null
                ) {
                    val plan = computeFollowUpPlan(
                        outcome = skippedOutcome,
                        appliedOrientation = curOrientation,
                        meanLuma = 0f,
                        context = settleContext,
                        settings = requestSettings
                    )
                    if (plan != null) {
                        // Preserve handoff semantics on retries. A blocked fold retry must neither
                        // yield nor trigger a second fold probe when the camera finally opens.
                        scheduleFollowUp(plan.copy(reason = reason), delayMs = plan.totalDelayMs)
                        return
                    }
                }
                if (!standaloneDiagnostic) {
                    _state.value = ServiceState.IDLE_MONITORING
                }
                return
            }
            externalCameraBusy = false
            ownHandoffRetryUntilMs = Long.MIN_VALUE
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
        val wasVerifiedBeforeProbe = hasAppliedControl && !_isYieldedToSystem.value
        val startVisit = foregroundVisit
        if (reason == TriggerReason.UNLOCK_RECHECK) pendingUnlockRecheck = true
        val startMotionGen = motionGeneration
        val startPreviewGeneration = previewGeneration
        val startedAtMs = clockMs()
        probeStartedAtMs = startedAtMs
        // Publish ownership before running the executor, including on Dispatchers.Main.immediate.
        // A standalone diagnostic must never masquerade as a running foreground service.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            if (!standaloneDiagnostic) _state.value = ServiceState.CAPTURING
            val execResult = try {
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
                                        !pendingFoldRecheck && !externalCameraBusy &&
                                        !_activeForegroundOverride.value.suspendsFaceProbes()
                                    ))
                            },
                            onRescueJob = { stage ->
                                if (probeWork === work) rescueWork = stage
                            },
                            preferLowLightExposure = preferLowLight,
                            currentOrientationVerified = curOrientationVerified,
                            onCameraOpened = if (isDebug) null else cameraCounts
                        )
                    )
                }
            } catch (_: ReplacedByGesture) {
                null
            } catch (tce: TimeoutCancellationException) {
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
                if (probeJob === coroutineContext[Job] && !standaloneDiagnostic) {
                    markOwnCameraHandoffWindow()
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
                if (probeJob === coroutineContext[Job]) {
                    probeWork = null
                    rescueWork = null
                    probeStartedAtMs = null
                    _isDebugCaptureRunning.value = false
                }
            }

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
                markOwnCameraHandoffWindow()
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
                // If a fold calibration was discarded as stale while the user moved, keep
                // pendingFoldRecheck armed so the next settlement never loses panel calibration.
                if (reason == TriggerReason.FOLD_STATE_CHANGED && pending == null) {
                    pendingFoldRecheck = true
                    pendingFoldGravity = lastKnownGravity ?: proposedGravity
                }
                _state.value = if (pending == null && isDeviceMoving) {
                    ServiceState.DEBOUNCING
                } else {
                    ServiceState.IDLE_MONITORING
                }
                if (probeJob === coroutineContext[Job]) probeJob = null
                if (pending != null) onMotionEvent(pending)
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
            if (reason == TriggerReason.UNLOCK_RECHECK) pendingUnlockRecheck = false

            // A settings change during inference (e.g. disabling pass-through) takes effect now.
            val activeSettings = settings
            // An inconclusive POST_SETTLE_CONFIRM (dark OR bright!) has zero affirmative evidence
            // contradicting the verified orientation from ~1.65s ago — never strip control or yield
            // AUTO=1 and flash a side-lying user's screen to Landscape.
            val isInconclusiveConfirm = reason == TriggerReason.POST_SETTLE_CONFIRM &&
                (contextAtStart?.confirmingRescuedFace == true || (hasAppliedControl && !_isYieldedToSystem.value)) &&
                when (execResult.outcome) {
                    is ProbeOutcome.NoFaceFound, is ProbeOutcome.Ambiguous180, is ProbeOutcome.Failed -> true
                    else -> false
                }
            val preserveRescuedReport = isInconclusiveConfirm && contextAtStart?.confirmingRescuedFace == true
            // When already face-verified and a bright-room NoFaceFound will immediately schedule
            // a POST_SETTLE_RETRY in ~1.25s, hold the current orientation during the retry window
            // instead of slamming AUTO=1 (which flashes Landscape -> Portrait on tilted bed postures).
            val willRetryBrightNoFace = !isDebug &&
                hasAppliedControl &&
                !_isYieldedToSystem.value &&
                activeSettings.fallbackPolicy == FallbackPolicy.YIELD_TO_SYSTEM &&
                activeSettings.postSettleRecheckEnabled &&
                execResult.outcome is ProbeOutcome.NoFaceFound &&
                !execResult.outcome.isDark &&
                contextAtStart != null &&
                !contextAtStart.isConfirmation &&
                !contextAtStart.isFaceUpFlat &&
                contextAtStart.attempt < MotionTriggerPolicy.maxRetriesForOutcome(
                    profile = activeSettings.sensitivityProfile,
                    fallbackPolicy = activeSettings.fallbackPolicy,
                    outcome = execResult.outcome,
                    meanLuma = execResult.meanLuma,
                    isFaceUpFlat = contextAtStart.isFaceUpFlat
                )
            // Protect a face-verified side-lying lock from being violently slammed into Landscape by
            // yieldToSystem() (AUTO=1) when the user barely moved (no gravity bucket change):
            // 1) Ambiguous180 on the verified 0°/180° axis proves the face is NOT 90° sideways;
            // 2) Dark/dim NoFaceFound while holding the exact same side-lying posture (Face != Gravity)
            //    has zero evidence of a posture change.
            val isVerifiedAxisAmbiguous180 = !isDebug &&
                hasAppliedControl &&
                !_isYieldedToSystem.value &&
                execResult.outcome is ProbeOutcome.Ambiguous180 &&
                (curOrientation == execResult.outcome.bestOrientation ||
                    curOrientation == execResult.outcome.oppositeOrientation) &&
                contextAtStart?.gravityBucketChanged != true
            val isStationarySideLyingMiss = !isDebug &&
                hasAppliedControl &&
                !_isYieldedToSystem.value &&
                activeSettings.fallbackPolicy == FallbackPolicy.YIELD_TO_SYSTEM &&
                execResult.outcome is ProbeOutcome.NoFaceFound &&
                contextAtStart != null &&
                !contextAtStart.gravityBucketChanged &&
                !contextAtStart.isFaceUpFlat &&
                proposedGravity != null &&
                proposedGravity != curOrientation
            val decision = when {
                isInconclusiveConfirm -> DecisionAction.KeepOnly(
                    curOrientation,
                    if (preserveRescuedReport) {
                        "暗光复核未获有效方向，保持 ${curOrientation.shortLabel}"
                    } else {
                        "复核未获更明确方向，保持 ${curOrientation.shortLabel}"
                    }
                )
                isVerifiedAxisAmbiguous180 -> DecisionAction.KeepOnly(
                    curOrientation,
                    "正反置信度接近，保留已验证的 ${curOrientation.shortLabelForDisplay(currentIsNaturalLandscape)} 防侧躺误翻"
                )
                isStationarySideLyingMiss -> DecisionAction.KeepOnly(
                    curOrientation,
                    "暗光未见清晰人脸且握持方向未变，保持侧躺已锁定的 ${curOrientation.shortLabelForDisplay(currentIsNaturalLandscape)}"
                )
                willRetryBrightNoFace -> DecisionAction.KeepOnly(
                    curOrientation,
                    "未检测到清晰人脸，暂保持 ${curOrientation.shortLabel} 并等待复检"
                )
                else -> resolveDecision(
                    outcome = execResult.outcome,
                    currentOrientation = curOrientation,
                    proposedGravity = proposedGravity,
                    policy = activeSettings.fallbackPolicy,
                    isFaceUpFlat = contextAtStart?.isFaceUpFlat == true,
                    usedTwoModelFastPath = execResult.usedTwoModelFastPath
                )
            }

            var yieldedNow = _isYieldedToSystem.value
            var finalSummary = if (isDebug && decision is DecisionAction.Apply && decision.targetOrientation != curOrientation) {
                "${decision.summary}（仅诊断预览，不改变当前屏幕方向）"
            } else {
                decision.summary
            }
            if (!isDebug) {
                if (_activeForegroundOverride.value.suspendsFaceProbes()) {
                    finalSummary = "${decision.summary}（当前应用已配置自定义规则：${_activeForegroundOverride.value.shortLabelZh(currentIsNaturalLandscape)}）"
                } else when (decision) {
                    is DecisionAction.Apply -> {
                        beforeFixed = null
                        val activeOv = _activeForegroundOverride.value
                        val effectiveIsFlat = lastKnownIsFlat || (contextAtStart?.isFaceUpFlat == true)
                        val effectiveGravity = if (effectiveIsFlat) null else (proposedGravity ?: lastKnownGravity)
                        val isFaceMatch = execResult.outcome is ProbeOutcome.FaceMatched
                        val isBedOrHighPitch = contextAtStart?.isBedPosture == true || contextAtStart?.isHighPitch == true
                        val usePassThrough = isFaceMatch &&
                            !isDeviceMoving &&
                            canUseGravityAlignedPassThrough(
                                targetOrientation = decision.targetOrientation,
                                proposedGravity = effectiveGravity,
                                isFlatPosture = effectiveIsFlat,
                                activeSettings = activeSettings,
                                isBedOrHighPitch = isBedOrHighPitch
                            )

                        if (activeOv == EffectiveForegroundOverride.LauncherNaturalLock) {
                            // Hard-locked Desktop/Recents (0°): record verified target so leaving Home
                            // applies it in <10ms, while holding Home/Recents strictly upright 0°.
                            _currentOrientation.value = decision.targetOrientation
                            hasAppliedControl = true
                            _isYieldedToSystem.value = false
                            _isGravityPassThroughActive.value = false
                            preLockedFromPassThrough = false
                            withheldPassThroughBecauseFlat = isFaceMatch &&
                                effectiveIsFlat &&
                                activeSettings.gravityAlignedPassThroughEnabled
                            yieldedNow = false
                            clearPendingReapply()
                            rotationApplier.suspendForLauncher(
                                lockNatural = true,
                                coherentOrientation = ScreenOrientation.PORTRAIT
                            )
                            finalSummary = "${decision.summary}（桌面防乱序锁0°中，切回应用自动生效）"
                        } else if (usePassThrough) {
                            // Face == Gravity & non-flat & toggle ON: enable Gravity-Aligned Native
                            // Auto-Rotate Pass-Through (USER_ROTATION=target, ACCELEROMETER_ROTATION=1,
                            // 0 overlay) so video players using OrientationEventListener (Bilibili,
                            // YouTube, etc.) auto-enter and auto-exit fullscreen naturally!
                            // 20 Hz live tilt monitor immediately pre-locks AUTO=0 at >=26° before
                            // Android's gravity sensor (~55°/300ms) can ever flash when lying down.
                            _currentOrientation.value = decision.targetOrientation
                            hasAppliedControl = true
                            _isYieldedToSystem.value = false
                            _isGravityPassThroughActive.value = true
                            preLockedFromPassThrough = false
                            withheldPassThroughBecauseFlat = false
                            yieldedNow = false
                            clearPendingReapply()
                            rotationApplier.enableGravityAlignedPassThrough(decision.targetOrientation)
                            finalSummary = "${decision.summary}（人脸与重力同向，已放行原生自动旋转）"
                        } else if (activeOv == EffectiveForegroundOverride.LauncherWithdrawOverlayOnly) {
                            // Coherent Desktop/Recents mode: NEVER attach an overlay on Home/Recents,
                            // update coherent USER_ROTATION so native outer Home stays Portrait 0°
                            // while newly launched rotatable apps open straight in verified orientation!
                            _currentOrientation.value = decision.targetOrientation
                            hasAppliedControl = true
                            _isYieldedToSystem.value = false
                            _isGravityPassThroughActive.value = false
                            preLockedFromPassThrough = false
                            withheldPassThroughBecauseFlat = isFaceMatch &&
                                effectiveIsFlat &&
                                activeSettings.gravityAlignedPassThroughEnabled
                            yieldedNow = false
                            clearPendingReapply()
                            rotationApplier.suspendForLauncher(
                                lockNatural = false,
                                coherentOrientation = decision.targetOrientation
                            )
                            finalSummary = "${decision.summary}（桌面/多任务连贯保护中）"
                        } else {
                            val wasPassThrough = _isGravityPassThroughActive.value
                            _isGravityPassThroughActive.value = false
                            preLockedFromPassThrough = isFaceMatch &&
                                !effectiveIsFlat &&
                                effectiveGravity == decision.targetOrientation &&
                                activeOv == EffectiveForegroundOverride.None &&
                                activeSettings.gravityAlignedPassThroughEnabled
                            withheldPassThroughBecauseFlat = isFaceMatch &&
                                effectiveIsFlat &&
                                activeSettings.gravityAlignedPassThroughEnabled

                            val orientationChanged = decision.targetOrientation != curOrientation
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
                                appliedNow = true
                            } else if (!hasAppliedControl && isFaceMatch) {
                                val gravityDisagrees = effectiveGravity != null && effectiveGravity != decision.targetOrientation
                                val tiltedAwayFromUpright = lastKnownTiltFromCurrentDeg.isFinite() &&
                                    lastKnownTiltFromCurrentDeg >= PASS_THROUGH_RESUME_MAX_TILT_DEG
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
                                    appliedNow = true
                                }
                            }
                            _isYieldedToSystem.value = false
                            yieldedNow = false
                            if (appliedNow && displayOrientationProvider != null) {
                                startPendingReapplyWatchdog(decision.targetOrientation)
                            } else {
                                clearPendingReapply()
                            }
                        }
                    }
                    is DecisionAction.YieldToSystem -> {
                        beforeFixed = null
                        clearPendingReapply()
                        _isGravityPassThroughActive.value = false
                        preLockedFromPassThrough = false
                        withheldPassThroughBecauseFlat = false
                        rotationApplier.yieldToSystem()
                        _isYieldedToSystem.value = true
                        hasAppliedControl = false
                        yieldedNow = true
                    }
                    is DecisionAction.KeepOnly -> {
                        // A tilted face in the roll deadzone must NEVER remain under native AUTO=1
                        // pass-through (which would immediately flip the display sideways), nor be left
                        // uncontrolled when matching curOrientation before Rotateyes has locked.
                        if (execResult.outcome is ProbeOutcome.InRollDeadzone &&
                            (_isGravityPassThroughActive.value ||
                                (execResult.outcome.candidateOrientation == curOrientation &&
                                    (!hasAppliedControl || _isYieldedToSystem.value)))
                        ) {
                            beforeFixed = null
                            _currentOrientation.value = curOrientation
                            _isGravityPassThroughActive.value = false
                            preLockedFromPassThrough = false
                            withheldPassThroughBecauseFlat = false
                            when (_activeForegroundOverride.value) {
                                EffectiveForegroundOverride.LauncherNaturalLock -> {
                                    clearPendingReapply()
                                    rotationApplier.suspendForLauncher(
                                        lockNatural = true,
                                        coherentOrientation = ScreenOrientation.PORTRAIT
                                    )
                                }
                                EffectiveForegroundOverride.LauncherWithdrawOverlayOnly -> {
                                    clearPendingReapply()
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
                                        clearPendingReapply()
                                    }
                                }
                                else -> Unit
                            }
                            hasAppliedControl = true
                            _isYieldedToSystem.value = false
                            yieldedNow = false
                        }
                    }
                }
            }

            if (!isDebug && !isInconclusiveConfirm) {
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

            if (!isDebug) {
                when (execResult.outcome) {
                    is ProbeOutcome.FaceMatched,
                    is ProbeOutcome.InRollDeadzone -> {
                        disarmLowConfidenceRescue()
                    }
                    is ProbeOutcome.NoFaceFound,
                    is ProbeOutcome.Ambiguous180 -> {
                        if (isVerifiedAxisAmbiguous180 || isStationarySideLyingMiss || isInconclusiveConfirm) {
                            lowConfidenceRescueArmed = false
                            resetUprightRescueProgress()
                        } else if (contextAtStart?.isFaceUpFlat != true) {
                            lowConfidenceRescueArmed = true
                            resetUprightRescueProgress()
                        }
                    }
                    else -> Unit
                }
            }

            if (preserveRescuedReport) {
                // Preserve the prior dark-rescue telemetry report (frames / exposure / ISO)
                // when an unenhanced confirmation check fails to see a clear face.
                execResult.debugRgbaBytes?.fill(0)
            } else {
                // Actively zero out any previous in-memory preview frame before replacing report
                _lastReport.value?.debugRgbaBytes?.fill(0)
                val keepPreview = isDebug && includeDebugImage && startPreviewGeneration == previewGeneration
                if (!keepPreview) execResult.debugRgbaBytes?.fill(0)
                _lastReport.value = ProbeReport(
                    timestampMs = System.currentTimeMillis(),
                    triggerReason = reason,
                    sensorOrientationDeg = execResult.sensorOrientationDeg,
                    proposedGravityOrientation = proposedGravity,
                    previousOrientation = curOrientation,
                    appliedOrientation = decision.targetOrientation,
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
                    yieldedToSystem = yieldedNow,
                    orientationScores = execResult.orientationScores,
                    debugRgbaBytes = if (keepPreview) execResult.debugRgbaBytes else null,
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
            }

            if (standaloneDiagnostic) return@launch

            if (_state.value == ServiceState.PAUSED_SCREEN_OFF || _state.value == ServiceState.STOPPED) {
                return@launch
            }

            // If a fold/unfold transition arrived while this probe was in flight, immediately
            // schedule the fresh FOLD_STATE_CHANGED probe on the new screen/camera without cooldown lag!
            if (pendingFoldRecheck) {
                if (!externalCameraBusy &&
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
                computeFollowUpPlan(
                    outcome = execResult.outcome,
                    appliedOrientation = decision.targetOrientation,
                    meanLuma = execResult.meanLuma,
                    context = baseContext,
                    settings = activeSettings,
                    fusedMultipleFrames = execResult.darkBurstAttempted && execResult.darkRescueFrames >= 2
                )
            } else {
                null
            }

            // Settings and window changes can retract the plan during cooldown as well
            // as during the subsequent delay, without cancelling the cooldown itself.
            scheduledFollowUp = followUpPlan
            val cooldownMs = activeSettings.cooldownMs
            cooldownUntilMs = clockMs() + cooldownMs
            _state.value = ServiceState.COOLDOWN
            delay(cooldownMs)

            if (_state.value != ServiceState.COOLDOWN) {
                return@launch
            }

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

            if (followUpPlan != null && scheduledFollowUp === followUpPlan && motionGeneration == startMotionGen) {
                val remainingMs = (followUpPlan.totalDelayMs - cooldownMs).coerceAtLeast(100L)
                scheduleFollowUp(followUpPlan, delayMs = remainingMs)
                return@launch
            }

            _state.value = ServiceState.IDLE_MONITORING
        }
        probeWork = null
        rescueWork = null
        probeJob = job
        _isDebugCaptureRunning.value = isDebug
        job.start()
    }

    private fun cancelFollowUp() {
        followUpJob?.cancel()
        followUpJob = null
        scheduledFollowUp = null
    }

    private fun FollowUpPlan.isObsolete(): Boolean {
        if (retryVisit != null && retryVisit != foregroundVisit) return true
        if (reason == TriggerReason.UNLOCK_RECHECK && !pendingUnlockRecheck) return true
        // Primary calibrations have independent controls. Only reconsider a second shot.
        if (reason != TriggerReason.POST_SETTLE_RETRY && reason != TriggerReason.POST_SETTLE_CONFIRM) return false
        if (!settings.postSettleRecheckEnabled) return true
        val source = sourceOutcome ?: return false
        if (reason == TriggerReason.POST_SETTLE_RETRY) {
            return nextContext.attempt > MotionTriggerPolicy.maxRetriesForOutcome(
                settings.sensitivityProfile, settings.fallbackPolicy, source, meanLuma, nextContext.isFaceUpFlat
            )
        }
        return !MotionTriggerPolicy.shouldScheduleConfirmation(
            settings.sensitivityProfile, source,
            (source as? ProbeOutcome.FaceMatched)?.orientation ?: _currentOrientation.value,
            nextContext.proposedGravity, nextContext.delta3DDeg, nextContext.pitchDeltaDeg,
            nextContext.isBedPosture, nextContext.isFaceUpFlat,
            nextContext.alreadyVerifiedSameOrientation
        )
    }

    /** Cancel the timer as soon as its window or user preference no longer permits a retry. */
    private fun cancelObsoleteFollowUp() {
        if (scheduledFollowUp?.isObsolete() != true) return
        cancelFollowUp()
        if (_state.value == ServiceState.RECHECKING) _state.value = ServiceState.IDLE_MONITORING
    }

    private fun scheduleFollowUp(plan: FollowUpPlan, delayMs: Long) {
        cancelFollowUp()
        // The app may have changed during the cooldown, before this timer existed.
        if (plan.isObsolete()) {
            _state.value = ServiceState.IDLE_MONITORING
            return
        }
        scheduledFollowUp = plan
        _state.value = ServiceState.RECHECKING
        followUpJob = scope.launch {
            delay(delayMs)
            scheduledFollowUp = null
            if (_state.value != ServiceState.RECHECKING) return@launch
            onAnchorAcknowledged?.invoke()
            val effectiveGravity = if (plan.reason == TriggerReason.FOLD_STATE_CHANGED) {
                lastKnownGravity ?: plan.nextContext.proposedGravity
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
    }

    private fun computeFollowUpPlan(
        outcome: ProbeOutcome,
        appliedOrientation: ScreenOrientation,
        meanLuma: Float,
        context: SettleContext,
        settings: AppSettings,
        fusedMultipleFrames: Boolean = false
    ): FollowUpPlan? {
        val profile = settings.sensitivityProfile
        if (context.isConfirmation || context.attempt >= 2) return null

        // When a tilted face is cleanly detected for the ALREADY-ACTIVE orientation in the roll
        // deadzone (e.g. reading tilted 36°-45° in bed), keeping the current orientation is already
        // the right decision — retrying motionless camera flashes only wastes battery & flashes the green dot.
        if (outcome is ProbeOutcome.InRollDeadzone && outcome.candidateOrientation == appliedOrientation) {
            return null
        }

        val isUncertain = outcome is ProbeOutcome.NoFaceFound ||
            outcome is ProbeOutcome.InRollDeadzone ||
            outcome is ProbeOutcome.Ambiguous180 ||
            outcome is ProbeOutcome.Skipped

        if (isUncertain) {
            val maxRetries = MotionTriggerPolicy.maxRetriesForOutcome(
                profile = profile,
                fallbackPolicy = settings.fallbackPolicy,
                outcome = outcome,
                meanLuma = meanLuma,
                isFaceUpFlat = context.isFaceUpFlat
            )
            if (context.attempt >= maxRetries) return null
            val nextAttempt = context.attempt + 1
            val delayMs = if (nextAttempt == 1) settings.settleRetryDelayMs else settings.settleSecondRetryDelayMs
            return FollowUpPlan(
                totalDelayMs = delayMs,
                reason = TriggerReason.POST_SETTLE_RETRY,
                retryVisit = foregroundVisit,
                sourceOutcome = outcome,
                meanLuma = meanLuma,
                nextContext = context.copy(
                    attempt = nextAttempt,
                    isConfirmation = false
                )
            )
        }

        // Skip redundant 1.65s POST_SETTLE_CONFIRM after a clear, upright 4B multi-frame fusion hit
        // (avoids a pointless dark-room second camera open + green dot), while retaining confirmation
        // for 4A single-frame hits or tilted (>15°) / low-margin (<0.30) detections.
        if (outcome is ProbeOutcome.FaceMatched &&
            outcome.usedDarkRescue &&
            fusedMultipleFrames &&
            abs(outcome.residualRollDeg) <= HIGH_CONFIDENCE_DARK_BURST_MAX_ROLL_DEG &&
            outcome.marginVsOpposite >= HIGH_CONFIDENCE_DARK_BURST_MIN_MARGIN
        ) {
            return null
        }

        if (context.attempt == 0 &&
            context.allowConfirmation &&
            MotionTriggerPolicy.shouldScheduleConfirmation(
                profile = profile,
                outcome = outcome,
                appliedOrientation = appliedOrientation,
                proposedGravity = context.proposedGravity,
                delta3DDeg = context.delta3DDeg,
                pitchDeltaDeg = context.pitchDeltaDeg,
                isBedPosture = context.isBedPosture,
                isFaceUpFlat = context.isFaceUpFlat,
                alreadyVerifiedSameOrientation = context.alreadyVerifiedSameOrientation
            )
        ) {
            return FollowUpPlan(
                totalDelayMs = settings.settleConfirmDelayMs,
                reason = TriggerReason.POST_SETTLE_CONFIRM,
                sourceOutcome = outcome,
                nextContext = context.copy(
                    attempt = 1,
                    isConfirmation = true,
                    confirmingRescuedFace = context.rescueConsumed && outcome is ProbeOutcome.FaceMatched
                )
            )
        }

        return null
    }

    private fun resolveDecision(
        outcome: ProbeOutcome,
        currentOrientation: ScreenOrientation,
        proposedGravity: ScreenOrientation?,
        policy: FallbackPolicy,
        isFaceUpFlat: Boolean = false,
        usedTwoModelFastPath: Boolean = false
    ): DecisionAction {
        return when (outcome) {
            is ProbeOutcome.FaceMatched -> {
                val engineLabel = if (usedTwoModelFastPath) "双模型快判" else "三模型"
                val action = if (outcome.orientation == currentOrientation) {
                    "${engineLabel}确认保持 ${outcome.orientation.shortLabel}"
                } else {
                    "${engineLabel}匹配切换至 ${outcome.orientation.shortLabel}"
                }
                val partialTag = if (outcome.usedPartialFaceExpansion) ", 半脸/局部补全" else ""
                val rescueTag = if (outcome.usedDarkRescue) ", 暗光深度增强" else ""
                DecisionAction.Apply(
                    targetOrientation = outcome.orientation,
                    summary = "$action (Roll=${"%.1f".format(outcome.residualRollDeg)}°, 优势=+${"%.2f".format(outcome.marginVsOpposite)}$partialTag$rescueTag)"
                )
            }
            is ProbeOutcome.InRollDeadzone -> {
                DecisionAction.KeepOnly(
                    targetOrientation = currentOrientation,
                    summary = "歪头死区 (Roll=${"%.1f".format(outcome.residualRollDeg)}°)，保持 ${currentOrientation.shortLabel}"
                )
            }
            is ProbeOutcome.Ambiguous180 -> {
                val detail = "正反置信度过低 (${outcome.bestOrientation.shortLabel} ${"%.2f".format(outcome.bestFusedScore)} vs ${outcome.oppositeOrientation.shortLabel} ${"%.2f".format(outcome.oppositeFusedScore)})"
                if (policy == FallbackPolicy.YIELD_TO_SYSTEM) {
                    DecisionAction.YieldToSystem(
                        targetOrientation = currentOrientation,
                        summary = "$detail，已交还系统原生决定"
                    )
                } else {
                    DecisionAction.KeepOnly(
                        targetOrientation = currentOrientation,
                        summary = "$detail，防误翻保持 ${currentOrientation.shortLabel}"
                    )
                }
            }
            is ProbeOutcome.DisallowedOrientation -> {
                DecisionAction.KeepOnly(
                    targetOrientation = currentOrientation,
                    summary = "检测到 ${outcome.detectedOrientation.shortLabel}（已关闭 180° 倒置），保持 ${currentOrientation.shortLabel}"
                )
            }
            is ProbeOutcome.NoFaceFound -> {
                if (isFaceUpFlat) {
                    return DecisionAction.KeepOnly(
                        targetOrientation = currentOrientation,
                        summary = "桌面平放未检测到人脸，保持 ${currentOrientation.shortLabel}"
                    )
                }
                val prefix = if (outcome.isDark) "黑灯暗光低置信度" else "未检测到清晰人脸"
                when (policy) {
                    FallbackPolicy.YIELD_TO_SYSTEM -> DecisionAction.YieldToSystem(
                        targetOrientation = currentOrientation,
                        summary = "$prefix，不干涉方向，已交还系统原生控制"
                    )
                    FallbackPolicy.KEEP_CURRENT -> DecisionAction.KeepOnly(
                        targetOrientation = currentOrientation,
                        summary = "$prefix，按兜底策略保持 ${currentOrientation.shortLabel}"
                    )
                    FallbackPolicy.FALLBACK_TO_GRAVITY -> {
                        val grav = proposedGravity ?: currentOrientation
                        DecisionAction.Apply(
                            targetOrientation = grav,
                            summary = "$prefix，按兜底策略回退重力方向 ${grav.shortLabel}"
                        )
                    }
                }
            }
            is ProbeOutcome.Skipped -> DecisionAction.KeepOnly(currentOrientation, outcome.reason)
            is ProbeOutcome.Failed -> {
                if (policy == FallbackPolicy.YIELD_TO_SYSTEM) {
                    DecisionAction.YieldToSystem(
                        targetOrientation = currentOrientation,
                        summary = "探测异常（${outcome.error}），已交还系统原生控制"
                    )
                } else {
                    DecisionAction.KeepOnly(
                        targetOrientation = currentOrientation,
                        summary = "探测失败（${outcome.error}），保持 ${currentOrientation.shortLabel}"
                    )
                }
            }
        }
    }

    private fun startPendingReapplyWatchdog(desired: ScreenOrientation) {
        val provider = displayOrientationProvider ?: return
        pendingReapplyJob?.cancel()
        pendingDesiredOrientation = null
        pendingReapplyJob = scope.launch {
            delay(REAPPLY_VERIFY_DELAY_MS)
            // Check early races at the same cadence. With a connected window observer,
            // let later app/display events drive correction instead of polling for 22.5s.
            for (attempt in 0..REAPPLY_MAX_ATTEMPTS) {
                if (!isWatchdogEligible()) return@launch
                val actual = provider()
                if (actual == desired) {
                    pendingDesiredOrientation = null
                    return@launch
                }
                pendingDesiredOrientation = desired
                if (attempt == REAPPLY_MAX_ATTEMPTS ||
                    (attempt >= OBSERVED_REAPPLY_ATTEMPTS && preconditions.hasWindowObserver())
                ) return@launch
                reapplyActiveFaceOrientation(actual, desired)
                delay(REAPPLY_INTERVAL_MS)
            }
        }
    }

    private fun isWatchdogEligible(): Boolean {
        val st = _state.value
        return st != ServiceState.STOPPED &&
            st != ServiceState.DEGRADED &&
            st != ServiceState.PAUSED_SCREEN_OFF &&
            !_isYieldedToSystem.value &&
            !_isGravityPassThroughActive.value &&
            _activeForegroundOverride.value == EffectiveForegroundOverride.None &&
            !externalCameraBusy &&
            preconditions.isScreenInteractive() && !preconditions.isKeyguardLocked()
    }

    private fun clearPendingReapply() {
        pendingReapplyJob?.cancel()
        pendingReapplyJob = null
        pendingDesiredOrientation = null
    }

    private fun cancelPendingWork(preserveUnlock: Boolean = false) {
        if (!preserveUnlock) cancelUnlockDeferral()
        cameraRecoveryAtMs = 0L
        pendingNudge = null
        debounceJob?.cancel()
        debounceJob = null
        // Detach first so a synchronous cancellation cannot consume the pending unlock.
        val previous = probeJob
        probeJob = null
        probeWork = null
        rescueWork = null
        previous?.cancel()
        cancelFollowUp()
        clearPendingReapply()
        _isDebugCaptureRunning.value = false
        probeStartedAtMs = null
        cooldownUntilMs = 0L
        pendingGravityCandidate = null
        deferredSettledEvent = null
    }

    companion object {
        private const val FOLD_TRANSITION_RECHECK_DELAY_MS = 550L
        private const val UNLOCK_DEFER_FALLBACK_MS = 550L
        private const val CAMERA_RELEASE_RECHECK_DELAY_MS = 450L
        private const val OWN_CAMERA_HANDOFF_GRACE_MS = 600L
        private const val DARK_ROOM_MEMORY_WINDOW_MS = 60_000L
        private const val DARK_ROOM_MEMORY_MIN_LUMA = 1.2f
        private const val DARK_ROOM_MEMORY_MAX_LUMA = 22f
        private const val DARK_ROOM_MEMORY_CLEAR_LUMA = 35f
        private const val PITCH_NUDGE_TAIL_GUARD_MS = 260L
        private const val PITCH_NUDGE_TAIL_MAX_EXCURSION_DEG = 22f
        private const val PITCH_NUDGE_TAIL_MAX_SPEED_DEG_PER_SEC = 65f
        private const val HIGH_CONFIDENCE_DARK_BURST_MAX_ROLL_DEG = 15f
        private const val HIGH_CONFIDENCE_DARK_BURST_MIN_MARGIN = 0.30f
        private const val REAPPLY_VERIFY_DELAY_MS = 350L
        private const val REAPPLY_INTERVAL_MS = 900L
        private const val REAPPLY_MAX_ATTEMPTS = 25
        private const val OBSERVED_REAPPLY_ATTEMPTS = 3
        private const val PASS_THROUGH_PRELOCK_TILT_DEG = 26f
        private const val PASS_THROUGH_RESUME_MAX_TILT_DEG = 20f
        private const val PASS_THROUGH_FAST_PRELOCK_TILT_DEG = 16f
        private const val PASS_THROUGH_MAX_ABS_UNIT_Z = 0.68f
        private const val PASS_THROUGH_PRELOCK_ABS_UNIT_Z = 0.72f
        private const val PASS_THROUGH_BED_UNIT_Z = -0.35f
        private const val UPRIGHT_RESCUE_MAX_TILT_DEG = 18f
        private const val UPRIGHT_RESCUE_MIN_UNIT_Z = -0.22f
        private const val UPRIGHT_RESCUE_MAX_UNIT_Z = 0.62f
        // Exceeds two FIFO windows even at the slowest profile, but cannot
        // let a stalled stream count a second of silence as upright evidence.
        private const val UPRIGHT_RESCUE_MAX_GAP_MS = 500L
        private const val PROBE_HARD_TIMEOUT_MS = 6_500L
        private const val PROBE_STUCK_RECOVERY_MS = 10_000L
    }
}
