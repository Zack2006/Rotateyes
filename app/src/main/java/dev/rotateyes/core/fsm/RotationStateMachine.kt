package dev.rotateyes.core.fsm

import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.display.LauncherGuardPolicy
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ProbeReport
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.core.motion.MotionEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.math.abs

data class ProbeRequest(
    val reason: TriggerReason,
    val proposedGravityOrientation: ScreenOrientation?,
    val currentOrientation: ScreenOrientation,
    val settings: AppSettings,
    val includeDebugImage: Boolean = false
)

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
    val usedPartialFaceExpansion: Boolean = false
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
    fun forceSystemAutoRotate() {}
    fun yieldToSystem() {}
}

interface PreconditionChecker {
    fun isScreenInteractive(): Boolean
    fun isKeyguardLocked(): Boolean
    fun isFrontCameraAvailable(): Boolean
}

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
    private val clockMs: () -> Long = { System.currentTimeMillis() },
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
        val isFaceUpFlat: Boolean = false
    )

    private data class FollowUpPlan(
        val totalDelayMs: Long,
        val reason: TriggerReason,
        val nextContext: SettleContext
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

    /**
     * Optional hook wired by the active sensor monitor so the 3D motion tracker locks its
     * reference anchor onto the exact posture that was probed.
     */
    @Volatile
    var onAnchorAcknowledged: (() -> Unit)? = null

    @Volatile
    private var settings: AppSettings = AppSettings()

    private var debounceJob: Job? = null
    private var probeJob: Job? = null
    private var followUpJob: Job? = null
    private var pendingReapplyJob: Job? = null
    private var cooldownUntilMs: Long = 0L
    private var pendingGravityCandidate: ScreenOrientation? = null
    private var deferredSettledEvent: MotionEvent.Settled? = null
    private var pendingDesiredOrientation: ScreenOrientation? = null
    private var motionGeneration: Long = 0L
    private var isDeviceMoving: Boolean = false
    private var hasAppliedControl: Boolean = false
    private var externalCameraBusy: Boolean = false
    private var probeStartedAtMs: Long = 0L
    private var currentFoldProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB
    private var currentIsNaturalLandscape: Boolean = false
    private var currentForegroundPackage: String = ""
    private var currentWindowCategory: WindowCategory = WindowCategory.NORMAL_APP
    private var pendingFoldRecheck: Boolean = false
    private var pendingFoldGravity: ScreenOrientation? = null
    private var lastKnownGravity: ScreenOrientation? = null
    private var lastKnownIsFlat: Boolean = false
    private var preLockedFromPassThrough: Boolean = false
    private var withheldPassThroughBecauseFlat: Boolean = false

    fun updateSettings(newSettings: AppSettings, forceReapplyForeground: Boolean = false) {
        val prevPassThroughPref = settings.gravityAlignedPassThroughEnabled
        settings = newSettings
        syncForegroundOverrideState(forceReapplyCurrentOverride = forceReapplyForeground)
        val st = _state.value
        val active = st != ServiceState.STOPPED &&
            st != ServiceState.DEGRADED &&
            st != ServiceState.PAUSED_SCREEN_OFF
        if (!active || _isYieldedToSystem.value || externalCameraBusy) return

        if (prevPassThroughPref && !newSettings.gravityAlignedPassThroughEnabled) {
            withheldPassThroughBecauseFlat = false
            if (_isGravityPassThroughActive.value || preLockedFromPassThrough) {
                _isGravityPassThroughActive.value = false
                preLockedFromPassThrough = false
                if (_activeForegroundOverride.value == EffectiveForegroundOverride.None ||
                    _activeForegroundOverride.value == EffectiveForegroundOverride.LauncherWithdrawOverlayOnly
                ) {
                    rotationApplier.applyOrientation(_currentOrientation.value)
                }
            }
        } else if (!prevPassThroughPref && newSettings.gravityAlignedPassThroughEnabled) {
            if (hasAppliedControl && !isDeviceMoving) {
                if (canUseGravityAlignedPassThrough(
                        targetOrientation = _currentOrientation.value,
                        proposedGravity = lastKnownGravity,
                        isFlatPosture = lastKnownIsFlat,
                        activeSettings = newSettings
                    )
                ) {
                    _isGravityPassThroughActive.value = true
                    preLockedFromPassThrough = false
                    withheldPassThroughBecauseFlat = false
                    clearPendingReapply()
                    rotationApplier.enableGravityAlignedPassThrough(_currentOrientation.value)
                } else if (lastKnownIsFlat) {
                    withheldPassThroughBecauseFlat = true
                }
            }
        }
    }

    /**
     * Immediately zeroes out any in-memory debug preview frame (RAM-only, never persisted to disk)
     * and removes the reference from [lastReport] while keeping text diagnostics intact.
     */
    fun clearDebugPreview() {
        val current = _lastReport.value ?: return
        val bytes = current.debugRgbaBytes ?: return
        bytes.fill(0)
        _lastReport.value = current.copy(
            debugRgbaBytes = null,
            debugWidth = 0,
            debugHeight = 0
        )
    }

    fun start(
        initialOrientation: ScreenOrientation,
        initialFoldProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB,
        initialIsNaturalLandscape: Boolean = false
    ) {
        cancelTimers()
        _currentOrientation.value = initialOrientation
        currentFoldProfile = initialFoldProfile
        currentIsNaturalLandscape = initialIsNaturalLandscape
        _isYieldedToSystem.value = false
        _isLauncherGuarded.value = false
        _isGravityPassThroughActive.value = false
        _activeForegroundOverride.value = EffectiveForegroundOverride.None
        hasAppliedControl = false
        externalCameraBusy = false
        probeStartedAtMs = 0L
        pendingDesiredOrientation = null
        pendingFoldRecheck = false
        pendingFoldGravity = null
        lastKnownGravity = null
        lastKnownIsFlat = false
        preLockedFromPassThrough = false
        withheldPassThroughBecauseFlat = false
        cooldownUntilMs = 0L
        pendingGravityCandidate = null
        deferredSettledEvent = null
        motionGeneration = 0L
        isDeviceMoving = false
        _state.value = if (preconditions.isScreenInteractive()) {
            ServiceState.IDLE_MONITORING
        } else {
            ServiceState.PAUSED_SCREEN_OFF
        }
        syncForegroundOverrideState()
    }

    fun stop() {
        cancelTimers()
        pendingGravityCandidate = null
        deferredSettledEvent = null
        pendingDesiredOrientation = null
        pendingFoldRecheck = false
        pendingFoldGravity = null
        lastKnownGravity = null
        lastKnownIsFlat = false
        preLockedFromPassThrough = false
        withheldPassThroughBecauseFlat = false
        isDeviceMoving = false
        hasAppliedControl = false
        externalCameraBusy = false
        probeStartedAtMs = 0L
        _isYieldedToSystem.value = false
        _isLauncherGuarded.value = false
        _isGravityPassThroughActive.value = false
        _activeForegroundOverride.value = EffectiveForegroundOverride.None
        _state.value = ServiceState.STOPPED
    }

    fun markDegraded() {
        cancelTimers()
        pendingGravityCandidate = null
        deferredSettledEvent = null
        pendingDesiredOrientation = null
        pendingFoldRecheck = false
        pendingFoldGravity = null
        lastKnownGravity = null
        lastKnownIsFlat = false
        preLockedFromPassThrough = false
        withheldPassThroughBecauseFlat = false
        isDeviceMoving = false
        hasAppliedControl = false
        externalCameraBusy = false
        probeStartedAtMs = 0L
        _isYieldedToSystem.value = false
        _isLauncherGuarded.value = false
        _isGravityPassThroughActive.value = false
        _activeForegroundOverride.value = EffectiveForegroundOverride.None
        _state.value = ServiceState.DEGRADED
    }

    fun onScreenOff() {
        if (_state.value == ServiceState.STOPPED || _state.value == ServiceState.DEGRADED) return
        debounceJob?.cancel()
        debounceJob = null
        followUpJob?.cancel()
        followUpJob = null
        clearPendingReapply()
        pendingGravityCandidate = null
        deferredSettledEvent = null
        preLockedFromPassThrough = false
        withheldPassThroughBecauseFlat = false
        isDeviceMoving = false
        externalCameraBusy = false
        probeStartedAtMs = 0L
        _isLauncherGuarded.value = false
        _isGravityPassThroughActive.value = false
        _activeForegroundOverride.value = EffectiveForegroundOverride.None
        _state.value = ServiceState.PAUSED_SCREEN_OFF
    }

    fun onScreenUnlocked(proposedGravity: ScreenOrientation? = null) {
        if (_state.value == ServiceState.STOPPED || _state.value == ServiceState.DEGRADED) return
        isDeviceMoving = false
        preLockedFromPassThrough = false
        withheldPassThroughBecauseFlat = false
        _isGravityPassThroughActive.value = false
        probeStartedAtMs = 0L
        proposedGravity?.let { lastKnownGravity = it }
        externalCameraBusy = !preconditions.isFrontCameraAvailable()
        _state.value = ServiceState.IDLE_MONITORING
        syncForegroundOverrideState()
        if (_activeForegroundOverride.value.suspendsFaceProbes()) {
            pendingFoldRecheck = false
            return
        }
        val shouldForceFold = pendingFoldRecheck
        if (settings.recheckOnUnlock || shouldForceFold) {
            pendingFoldRecheck = false
            pendingFoldGravity = null
            onAnchorAcknowledged?.invoke()
            launchProbe(
                reason = if (shouldForceFold) TriggerReason.FOLD_STATE_CHANGED else TriggerReason.UNLOCK_RECHECK,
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
    fun onFoldProfileChanged(
        newProfile: DisplayFoldProfile,
        liveOrientation: ScreenOrientation,
        proposedGravity: ScreenOrientation? = null,
        isNaturalLandscape: Boolean = false
    ) {
        currentFoldProfile = newProfile
        currentIsNaturalLandscape = isNaturalLandscape
        val st = _state.value
        if (st == ServiceState.STOPPED || st == ServiceState.DEGRADED) {
            _currentOrientation.value = liveOrientation
            return
        }
        if (st == ServiceState.PAUSED_SCREEN_OFF) {
            // Folding shut can briefly turn screen off during cover handoff; arm sticky recheck
            // so waking onto cover screen immediately recalibrates even if recheckOnUnlock=false.
            _currentOrientation.value = liveOrientation
            pendingFoldRecheck = true
            pendingFoldGravity = proposedGravity
            return
        }
        clearPendingReapply()
        debounceJob?.cancel()
        debounceJob = null
        followUpJob?.cancel()
        followUpJob = null
        pendingGravityCandidate = null
        deferredSettledEvent = null
        hasAppliedControl = false
        // Re-evaluate live front camera availability for the new panel so an unavailable camera on
        // the closed panel can NEVER leave externalCameraBusy stuck true on the active panel!
        externalCameraBusy = !preconditions.isFrontCameraAvailable()
        _isYieldedToSystem.value = false
        _isGravityPassThroughActive.value = false
        preLockedFromPassThrough = false
        withheldPassThroughBecauseFlat = false
        _currentOrientation.value = liveOrientation
        syncForegroundOverrideState(forceReapplyCurrentOverride = true)

        if (_activeForegroundOverride.value.suspendsFaceProbes()) {
            pendingFoldRecheck = false
            pendingFoldGravity = null
            return
        }

        // Always arm sticky fold recalibration regardless of momentary motion, cooldown, or in-flight probe!
        pendingFoldRecheck = true
        pendingFoldGravity = proposedGravity
        cooldownUntilMs = 0L

        if (externalCameraBusy || !preconditions.isScreenInteractive() || preconditions.isKeyguardLocked()) {
            return
        }
        if (st == ServiceState.CAPTURING || st == ServiceState.INFERRING) {
            // In-flight probe completion will immediately dispatch the pending fold recalibration
            return
        }

        scheduleFoldRecheckFollowUp(proposedGravity)
    }

    private fun scheduleFoldRecheckFollowUp(proposedGravity: ScreenOrientation?) {
        val foldPlan = FollowUpPlan(
            totalDelayMs = FOLD_TRANSITION_RECHECK_DELAY_MS,
            reason = TriggerReason.FOLD_STATE_CHANGED,
            nextContext = SettleContext(
                proposedGravity = proposedGravity,
                delta3DDeg = 0f,
                pitchDeltaDeg = 0f,
                isBedPosture = false,
                allowConfirmation = false,
                attempt = 0,
                isConfirmation = false
            )
        )
        scheduleFollowUp(foldPlan, delayMs = FOLD_TRANSITION_RECHECK_DELAY_MS)
    }

    /**
     * Instant foreground app / Desktop / Recents notification from the optional lightweight
     * [dev.rotateyes.service.LauncherGuardAccessibilityService] (package/class name only).
     */
    fun onForegroundAppChanged(packageName: String, windowCategory: WindowCategory) {
        if (currentForegroundPackage == packageName && currentWindowCategory == windowCategory) return
        val pkgChanged = currentForegroundPackage != packageName
        currentForegroundPackage = packageName
        currentWindowCategory = windowCategory
        syncForegroundOverrideState(forceReapplyCurrentOverride = pkgChanged)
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

    private fun syncForegroundOverrideState(forceReapplyCurrentOverride: Boolean = false) {
        val st = _state.value
        if (st == ServiceState.STOPPED || st == ServiceState.DEGRADED || st == ServiceState.PAUSED_SCREEN_OFF) {
            _isLauncherGuarded.value = false
            _activeForegroundOverride.value = EffectiveForegroundOverride.None
            return
        }

        val rule = settings.perAppRules[currentForegroundPackage] ?: AppRotationRule.DEFAULT
        val ruleScope = settings.perAppRuleScopes[currentForegroundPackage]
            ?: dev.rotateyes.core.model.RuleScreenScope.BOTH
        val desiredOverride = LauncherGuardPolicy.resolveForegroundOverride(
            rule = rule,
            windowCategory = currentWindowCategory,
            outerPolicy = settings.outerLauncherPolicy,
            innerPolicy = settings.innerLauncherPolicy,
            foldProfile = currentFoldProfile,
            ruleScope = ruleScope,
            isNaturalLandscape = currentIsNaturalLandscape
        )
        val prevOverride = _activeForegroundOverride.value
        if (desiredOverride == prevOverride && !forceReapplyCurrentOverride) {
            return
        }

        _activeForegroundOverride.value = desiredOverride
        _isLauncherGuarded.value = desiredOverride.isLauncherGuard()

        when (desiredOverride) {
            EffectiveForegroundOverride.None -> {
                if (prevOverride != EffectiveForegroundOverride.None) {
                    if (!_isYieldedToSystem.value && !externalCameraBusy) {
                        if (hasAppliedControl || prevOverride.isLauncherGuard()) {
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
                                rotationApplier.applyOrientation(desired)
                                if (hasAppliedControl && displayOrientationProvider != null) {
                                    startPendingReapplyWatchdog(desired)
                                }
                            }
                        } else {
                            // Exiting a non-launcher per-app rule (e.g. ForceFixed / SystemNative) before
                            // AI has ever taken control -> cleanly restore OS control.
                            _isGravityPassThroughActive.value = false
                            preLockedFromPassThrough = false
                            withheldPassThroughBecauseFlat = false
                            rotationApplier.yieldToSystem()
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
                    rotationApplier.suspendForLauncher(lockNatural = false, coherentOrientation = null)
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
                suspendActiveProbesForPerAppRule()
                _isGravityPassThroughActive.value = false
                preLockedFromPassThrough = false
                withheldPassThroughBecauseFlat = false
                rotationApplier.yieldToSystem()
            }

            EffectiveForegroundOverride.ForceSystemAutoRotate -> {
                suspendActiveProbesForPerAppRule()
                _isGravityPassThroughActive.value = false
                preLockedFromPassThrough = false
                withheldPassThroughBecauseFlat = false
                rotationApplier.forceSystemAutoRotate()
            }

            EffectiveForegroundOverride.LockCurrent -> {
                suspendActiveProbesForPerAppRule()
                _isGravityPassThroughActive.value = false
                preLockedFromPassThrough = false
                withheldPassThroughBecauseFlat = false
                val liveNow = displayOrientationProvider?.invoke() ?: _currentOrientation.value
                rotationApplier.applyOrientation(liveNow)
            }

            is EffectiveForegroundOverride.ForceFixed -> {
                suspendActiveProbesForPerAppRule()
                _isGravityPassThroughActive.value = false
                preLockedFromPassThrough = false
                withheldPassThroughBecauseFlat = false
                rotationApplier.applyForceFixedOrientation(desiredOverride.orientation)
            }
        }
    }

    private fun suspendActiveProbesForPerAppRule() {
        debounceJob?.cancel()
        debounceJob = null
        followUpJob?.cancel()
        followUpJob = null
        clearPendingReapply()
        pendingGravityCandidate = null
        deferredSettledEvent = null
        val st = _state.value
        if (st == ServiceState.DEBOUNCING || st == ServiceState.RECHECKING) {
            _state.value = ServiceState.IDLE_MONITORING
        }
    }

    /**
     * Checks whether Gravity-Aligned Native Auto-Rotate Pass-Through (`ACCELEROMETER_ROTATION = 1`)
     * is safe and coherent for [targetOrientation]:
     * - Toggle enabled (default ON in V0.6.0; OFF restores 100% V0.5.0 pure AUTO=0 lock),
     * - No launcher hard-lock or per-app fixed/whitelist override active,
     * - Device is NOT flat (avoiding flat-table / ceiling-gazing gravity jitter),
     * - Resolved Earth gravity strictly equals the face-verified [targetOrientation],
     * - Avoids 180° pass-through on portrait-natural outer screens where OS AUTO=1 ignores 180°.
     */
    private fun canUseGravityAlignedPassThrough(
        targetOrientation: ScreenOrientation,
        proposedGravity: ScreenOrientation?,
        isFlatPosture: Boolean,
        activeSettings: AppSettings
    ): Boolean {
        if (!activeSettings.gravityAlignedPassThroughEnabled) return false
        val ov = _activeForegroundOverride.value
        if (ov != EffectiveForegroundOverride.None &&
            ov != EffectiveForegroundOverride.LauncherWithdrawOverlayOnly
        ) {
            return false
        }
        if (isFlatPosture) return false
        if (proposedGravity == null || proposedGravity != targetOrientation) return false
        if (targetOrientation == ScreenOrientation.REVERSE_PORTRAIT &&
            currentFoldProfile != DisplayFoldProfile.INNER_UNFOLDED
        ) {
            return false
        }
        return true
    }

    /**
     * Ultra-lightweight 20 Hz continuous gravity tilt stream from [dev.rotateyes.sensor.GravityMonitor].
     *
     * Whenever Gravity-Aligned Pass-Through (`ACCELEROMETER_ROTATION = 1`) is active, pre-locks
     * `ACCELEROMETER_ROTATION = 0` at the current verified orientation the instant tilt crosses
     * [PASS_THROUGH_PRELOCK_TILT_DEG] (26°), fast-motion tilt crosses [PASS_THROUGH_FAST_PRELOCK_TILT_DEG]
     * (16°), or the phone tilts flat — hundreds of milliseconds BEFORE Android's ~55°/300ms
     * WindowOrientationListener can flash a wrong orientation when lying down in bed or setting on a desk!
     */
    fun onLiveGravitySample(
        tiltFromCurrentDeg: Float,
        isFlat: Boolean,
        proposedGravity: ScreenOrientation?
    ) {
        lastKnownIsFlat = isFlat
        if (isFlat) {
            // Clear stale pre-desk gravity so flat-desk probes or transitions never inherit an old bucket.
            lastKnownGravity = null
        } else if (proposedGravity != null) {
            lastKnownGravity = proposedGravity
        }

        if (!_isGravityPassThroughActive.value) return

        val st = _state.value
        if (st == ServiceState.STOPPED ||
            st == ServiceState.DEGRADED ||
            st == ServiceState.PAUSED_SCREEN_OFF ||
            _isYieldedToSystem.value ||
            externalCameraBusy ||
            _activeForegroundOverride.value.suspendsFaceProbes()
        ) {
            return
        }

        val shouldPreLock = isFlat ||
            tiltFromCurrentDeg >= PASS_THROUGH_PRELOCK_TILT_DEG ||
            (isDeviceMoving && tiltFromCurrentDeg >= PASS_THROUGH_FAST_PRELOCK_TILT_DEG)

        if (shouldPreLock) {
            _isGravityPassThroughActive.value = false
            preLockedFromPassThrough = true
            rotationApplier.applyOrientation(_currentOrientation.value)
        }
    }

    /**
     * Lightweight hint triggered by [android.hardware.display.DisplayManager.DisplayListener]
     * (e.g. display mode/refresh/fold change when switching from portrait-locked launcher to a rotatable app).
     * Zero camera opens: if a prior verified orientation was blocked, immediately re-checks and nudges it.
     */
    fun onDisplayChangeHint() {
        val desired = pendingDesiredOrientation ?: return
        val provider = displayOrientationProvider ?: return
        val st = _state.value
        if (st == ServiceState.STOPPED ||
            st == ServiceState.DEGRADED ||
            st == ServiceState.PAUSED_SCREEN_OFF ||
            _isYieldedToSystem.value ||
            _isGravityPassThroughActive.value ||
            _activeForegroundOverride.value != EffectiveForegroundOverride.None ||
            externalCameraBusy ||
            !preconditions.isScreenInteractive()
        ) {
            return
        }
        val liveActual = provider.invoke()
        if (liveActual == desired) {
            clearPendingReapply()
        } else {
            rotationApplier.reapplyOrientation(liveActual, desired)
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
        val activeSettings = settings

        if (busy) {
            debounceJob?.cancel()
            debounceJob = null
            followUpJob?.cancel()
            followUpJob = null
            clearPendingReapply()
            pendingGravityCandidate = null
            deferredSettledEvent = null

            // Lockscreen Face Unlock briefly grabs the front camera right before entering Home.
            // Do NOT yieldToSystem() while keyguard is locked, otherwise ACCELEROMETER_ROTATION flips
            // back to 1 right before the user taps an App -> instant landscape flash!
            if (preconditions.isKeyguardLocked()) {
                if (currentState == ServiceState.DEBOUNCING || currentState == ServiceState.RECHECKING) {
                    _state.value = ServiceState.IDLE_MONITORING
                }
                return
            }

            val curOrient = _currentOrientation.value
            _isGravityPassThroughActive.value = false
            preLockedFromPassThrough = false
            withheldPassThroughBecauseFlat = false
            val summary = if (activeSettings.cameraBusyPolicy == dev.rotateyes.core.model.CameraBusyPolicy.YIELD_TO_SYSTEM) {
                rotationApplier.yieldToSystem()
                _isYieldedToSystem.value = true
                hasAppliedControl = false
                "前摄正被其他应用占用（自拍/刷脸/通话），已避让并交还系统原生控制"
            } else {
                "前摄正被其他应用占用（自拍/刷脸/通话），已避让并保持 ${curOrient.shortLabel}"
            }

            _lastReport.value?.debugRgbaBytes?.fill(0)
            _lastReport.value = ProbeReport(
                timestampMs = clockMs(),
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
            if (currentState == ServiceState.DEBOUNCING || currentState == ServiceState.RECHECKING) {
                _state.value = ServiceState.IDLE_MONITORING
            }
        } else {
            // External app released front camera -> schedule a single clean recovery probe after 450ms
            if (!preconditions.isScreenInteractive() || preconditions.isKeyguardLocked()) return
            if (currentState == ServiceState.CAPTURING || currentState == ServiceState.INFERRING) return
            if (isDeviceMoving) return

            val recoveryReason = if (pendingFoldRecheck) {
                TriggerReason.FOLD_STATE_CHANGED
            } else {
                TriggerReason.CAMERA_RELEASED_RECHECK
            }
            val recoveryPlan = FollowUpPlan(
                totalDelayMs = CAMERA_RELEASE_RECHECK_DELAY_MS,
                reason = recoveryReason,
                nextContext = SettleContext(
                    proposedGravity = proposedGravity ?: pendingFoldGravity,
                    delta3DDeg = 0f,
                    pitchDeltaDeg = 0f,
                    isBedPosture = false,
                    allowConfirmation = false,
                    attempt = 0,
                    isConfirmation = false
                )
            )
            scheduleFollowUp(recoveryPlan, delayMs = CAMERA_RELEASE_RECHECK_DELAY_MS)
        }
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
                _state.value = ServiceState.IDLE_MONITORING
                currentState = ServiceState.IDLE_MONITORING
                externalCameraBusy = !preconditions.isFrontCameraAvailable()
                syncForegroundOverrideState()
                healed = true
            } else {
                return false
            }
        }
        if ((currentState == ServiceState.CAPTURING || currentState == ServiceState.INFERRING) &&
            (probeJob?.isActive != true || (probeStartedAtMs > 0L && (clockMs() - probeStartedAtMs) > PROBE_STUCK_RECOVERY_MS))
        ) {
            probeJob?.cancel()
            probeJob = null
            probeStartedAtMs = 0L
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
        if (externalCameraBusy && preconditions.isFrontCameraAvailable()) {
            externalCameraBusy = false
            healed = true
        }
        return healed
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
        checkHealthSelfHeal()
        val currentState = _state.value
        if (currentState == ServiceState.PAUSED_SCREEN_OFF) {
            return
        }

        // While another app (selfie/payment/video call) owns the front camera OR a per-app
        // whitelist/fixed-direction rule is active, stay strictly hands-off (0 wasted camera wakes).
        if (externalCameraBusy || _activeForegroundOverride.value.suspendsFaceProbes()) {
            if (event is MotionEvent.Moving) {
                motionGeneration++
                isDeviceMoving = true
            } else if (event is MotionEvent.Settled) {
                isDeviceMoving = false
            }
            return
        }

        when (event) {
            is MotionEvent.Moving -> {
                motionGeneration++
                isDeviceMoving = true
                followUpJob?.cancel()
                followUpJob = null
                debounceJob?.cancel()
                debounceJob = null
                pendingGravityCandidate = null
                deferredSettledEvent = null
                if (currentState == ServiceState.IDLE_MONITORING || currentState == ServiceState.RECHECKING) {
                    _state.value = ServiceState.DEBOUNCING
                }
            }

            is MotionEvent.Settled -> {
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
                    followUpJob?.cancel()
                    followUpJob = null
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

                val activeSettings = settings
                val curOrient = _currentOrientation.value
                val bucketActionable = event.gravityBucketChanged &&
                    event.proposedGravity != null &&
                    event.proposedGravity != curOrient
                val peakThreshold = activeSettings.sensitivityProfile.peakExcursionTriggerDeg
                    .coerceAtLeast(activeSettings.postureShiftTriggerDeg + 6f)
                val shouldTrigger = event.delta3DDeg >= activeSettings.postureShiftTriggerDeg ||
                    event.peakExcursionDeg >= peakThreshold ||
                    bucketActionable

                if (!shouldTrigger) {
                    // Two zero-camera pass-through resume paths when the phone settles upright/tilted
                    // with gravity strictly matching the already face-verified orientation:
                    // 1) Brief tilt pre-locked AUTO=0 and returned to the same Face==Gravity posture;
                    // 2) Phone was previously verified flat on a desk (withheldPassThroughBecauseFlat)
                    //    and user gently lifted/propped it up so Bilibili/video auto-rotate works again!
                    if ((preLockedFromPassThrough || withheldPassThroughBecauseFlat) &&
                        !_isYieldedToSystem.value &&
                        canUseGravityAlignedPassThrough(
                            targetOrientation = curOrient,
                            proposedGravity = event.proposedGravity ?: lastKnownGravity,
                            isFlatPosture = settledIsFlat,
                            activeSettings = activeSettings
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
                    if (probeJob?.isActive != true) {
                        val remainingMs = (cooldownUntilMs - clockMs()).coerceAtLeast(0L)
                        followUpJob?.cancel()
                        _state.value = ServiceState.COOLDOWN
                        followUpJob = scope.launch {
                            if (remainingMs > 0L) delay(remainingMs)
                            val pending = deferredSettledEvent ?: return@launch
                            deferredSettledEvent = null
                            if (_state.value == ServiceState.COOLDOWN) {
                                dispatchSettledProbe(pending)
                            }
                        }
                    }
                    return
                }

                dispatchSettledProbe(event)
            }
        }
    }

    private fun dispatchSettledProbe(event: MotionEvent.Settled) {
        followUpJob?.cancel()
        followUpJob = null
        debounceJob?.cancel()
        debounceJob = null
        pendingGravityCandidate = null
        onAnchorAcknowledged?.invoke()
        launchProbe(
            reason = TriggerReason.POSTURE_SETTLED,
            proposedGravity = event.proposedGravity,
            includeDebugImage = false,
            settleContext = SettleContext(
                proposedGravity = event.proposedGravity,
                delta3DDeg = event.delta3DDeg,
                pitchDeltaDeg = event.pitchDeltaDeg,
                isBedPosture = event.isBedPosture,
                allowConfirmation = true,
                attempt = 0,
                isConfirmation = false,
                isFaceUpFlat = event.isFaceUpFlat
            )
        )
    }

    /**
     * Legacy gravity-bucket-only entrypoint preserved for unit tests and direct fallback callers.
     */
    fun onGravityCandidate(candidate: ScreenOrientation) {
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
        val currentState = _state.value
        if (currentState == ServiceState.CAPTURING || currentState == ServiceState.INFERRING) {
            return
        }
        if (currentState == ServiceState.STOPPED && reason != TriggerReason.MANUAL_DEBUG) {
            return
        }
        if (!bypassCooldown && clockMs() < cooldownUntilMs) {
            return
        }
        debounceJob?.cancel()
        debounceJob = null
        followUpJob?.cancel()
        followUpJob = null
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
        val curOrientation = _currentOrientation.value
        val activeSettings = settings

        if (reason != TriggerReason.MANUAL_DEBUG) {
            val cameraBusyOnly = preconditions.isScreenInteractive() &&
                !preconditions.isKeyguardLocked() &&
                !preconditions.isFrontCameraAvailable()
            val skipReason = when {
                !preconditions.isScreenInteractive() -> "屏幕已熄灭，跳过探测"
                preconditions.isKeyguardLocked() -> "锁屏状态，避免与人脸解锁冲突"
                !preconditions.isFrontCameraAvailable() -> "前摄正被其他应用占用，已避让"
                else -> null
            }
            if (skipReason != null) {
                // During brief unlock Face-Auth HAL teardown or foldable inner/outer camera swap,
                // keep existing rotation lock intact instead of flipping ACCELEROMETER_ROTATION=1!
                val isTransientSystemHandoff = reason == TriggerReason.UNLOCK_RECHECK ||
                    reason == TriggerReason.FOLD_STATE_CHANGED
                if (reason == TriggerReason.FOLD_STATE_CHANGED) {
                    pendingFoldRecheck = true
                    pendingFoldGravity = proposedGravity ?: pendingFoldGravity
                }
                val effectiveReason = if (cameraBusyOnly &&
                    !isTransientSystemHandoff &&
                    activeSettings.cameraBusyPolicy == dev.rotateyes.core.model.CameraBusyPolicy.YIELD_TO_SYSTEM
                ) {
                    clearPendingReapply()
                    _isGravityPassThroughActive.value = false
                    preLockedFromPassThrough = false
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
                    timestampMs = clockMs(),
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
                // For brief unlock face-auth handoff or foldable camera swap, allow a gentle retry;
                // for sustained external usage, onExternalCameraBusyChanged(false) wakes us automatically.
                if (cameraBusyOnly &&
                    isTransientSystemHandoff &&
                    activeSettings.postSettleRecheckEnabled &&
                    settleContext != null
                ) {
                    val plan = computeFollowUpPlan(
                        outcome = skippedOutcome,
                        appliedOrientation = curOrientation,
                        context = settleContext,
                        settings = activeSettings
                    )
                    if (plan != null) {
                        scheduleFollowUp(plan, delayMs = plan.totalDelayMs)
                        return
                    }
                }
                if (_state.value != ServiceState.STOPPED && _state.value != ServiceState.PAUSED_SCREEN_OFF) {
                    _state.value = ServiceState.IDLE_MONITORING
                }
                return
            }
        }

        if (reason == TriggerReason.FOLD_STATE_CHANGED) {
            // Clear BEFORE executing so a second fold/unfold mid-capture re-arms pendingFoldRecheck!
            pendingFoldRecheck = false
            pendingFoldGravity = null
        }

        probeJob?.cancel()
        val startMotionGen = motionGeneration
        probeStartedAtMs = clockMs()
        probeJob = scope.launch {
            val restoreStoppedAfter = (prevState == ServiceState.STOPPED)
            _state.value = ServiceState.CAPTURING
            val execResult = try {
                withTimeout(PROBE_HARD_TIMEOUT_MS) {
                    probeExecutor.execute(
                        ProbeRequest(
                            reason = reason,
                            proposedGravityOrientation = proposedGravity,
                            currentOrientation = curOrientation,
                            settings = activeSettings,
                            includeDebugImage = includeDebugImage
                        )
                    )
                }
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
                probeStartedAtMs = 0L
            }

            _state.value = ServiceState.INFERRING

            val decision = resolveDecision(
                outcome = execResult.outcome,
                currentOrientation = curOrientation,
                proposedGravity = proposedGravity,
                policy = activeSettings.fallbackPolicy,
                isFaceUpFlat = settleContext?.isFaceUpFlat == true
            )

            var yieldedNow = _isYieldedToSystem.value
            var finalSummary = decision.summary
            if (!restoreStoppedAfter && reason != TriggerReason.MANUAL_DEBUG) {
                if (_activeForegroundOverride.value.suspendsFaceProbes()) {
                    finalSummary = "${decision.summary}（当前应用已配置自定义规则：${_activeForegroundOverride.value.shortLabelZh()}）"
                } else when (decision) {
                    is DecisionAction.Apply -> {
                        val activeOv = _activeForegroundOverride.value
                        val effectiveIsFlat = lastKnownIsFlat || (settleContext?.isFaceUpFlat == true)
                        val effectiveGravity = if (effectiveIsFlat) null else (proposedGravity ?: lastKnownGravity)
                        val isFaceMatch = execResult.outcome is ProbeOutcome.FaceMatched
                        val usePassThrough = isFaceMatch &&
                            canUseGravityAlignedPassThrough(
                                targetOrientation = decision.targetOrientation,
                                proposedGravity = effectiveGravity,
                                isFlatPosture = effectiveIsFlat,
                                activeSettings = activeSettings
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
                            // Android's gyroscope (~55°/300ms) can ever flash when lying down.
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
                            preLockedFromPassThrough = false
                            withheldPassThroughBecauseFlat = isFaceMatch &&
                                effectiveIsFlat &&
                                activeSettings.gravityAlignedPassThroughEnabled

                            val orientationChanged = decision.targetOrientation != curOrientation
                            val actualMismatch = displayOrientationProvider != null &&
                                displayOrientationProvider.invoke() != decision.targetOrientation
                            val controllerNeedsReassert = rotationApplier.needsReassert(decision.targetOrientation)
                            var appliedNow = false

                            if (orientationChanged ||
                                actualMismatch ||
                                _isYieldedToSystem.value ||
                                wasPassThrough ||
                                (controllerNeedsReassert && isFaceMatch)
                            ) {
                                _currentOrientation.value = decision.targetOrientation
                                rotationApplier.applyOrientation(decision.targetOrientation)
                                hasAppliedControl = true
                                appliedNow = true
                            } else if (!hasAppliedControl && isFaceMatch) {
                                val gravityDisagrees = effectiveGravity != null && effectiveGravity != decision.targetOrientation
                                val forceAssertReason = reason == TriggerReason.SERVICE_STARTED ||
                                    reason == TriggerReason.FOLD_STATE_CHANGED
                                if (forceAssertReason ||
                                    effectiveIsFlat ||
                                    (gravityDisagrees && reason != TriggerReason.GRAVITY_CHANGE)
                                ) {
                                    rotationApplier.applyOrientation(decision.targetOrientation)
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
                        // Keep current control state unchanged
                    }
                }
            }

            // Actively zero out any previous in-memory preview frame before replacing report
            _lastReport.value?.debugRgbaBytes?.fill(0)
            _lastReport.value = ProbeReport(
                timestampMs = clockMs(),
                triggerReason = reason,
                sensorOrientationDeg = execResult.sensorOrientationDeg,
                proposedGravityOrientation = proposedGravity,
                previousOrientation = curOrientation,
                appliedOrientation = decision.targetOrientation,
                captureMs = execResult.captureMs,
                inferMs = execResult.inferMs,
                totalPasses = execResult.totalPasses,
                meanLuma = execResult.meanLuma,
                usedLowLightBoost = execResult.usedLowLightBoost,
                usedPartialFaceExpansion = execResult.usedPartialFaceExpansion,
                outcome = execResult.outcome,
                decisionSummary = finalSummary,
                cameraId = execResult.cameraId,
                displayProfile = execResult.displayProfile,
                yieldedToSystem = yieldedNow,
                orientationScores = execResult.orientationScores,
                debugRgbaBytes = execResult.debugRgbaBytes,
                debugWidth = execResult.debugWidth,
                debugHeight = execResult.debugHeight
            )

            if (restoreStoppedAfter) {
                _state.value = ServiceState.STOPPED
                return@launch
            }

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
                settleContext != null &&
                deferredSettledEvent == null &&
                motionGeneration == startMotionGen &&
                !isDeviceMoving
            ) {
                computeFollowUpPlan(
                    outcome = execResult.outcome,
                    appliedOrientation = decision.targetOrientation,
                    context = settleContext,
                    settings = activeSettings
                )
            } else {
                null
            }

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

            if (followUpPlan != null && motionGeneration == startMotionGen) {
                val remainingMs = (followUpPlan.totalDelayMs - cooldownMs).coerceAtLeast(100L)
                scheduleFollowUp(followUpPlan, delayMs = remainingMs)
                return@launch
            }

            _state.value = ServiceState.IDLE_MONITORING
        }
    }

    private fun scheduleFollowUp(plan: FollowUpPlan, delayMs: Long) {
        followUpJob?.cancel()
        _state.value = ServiceState.RECHECKING
        followUpJob = scope.launch {
            delay(delayMs)
            if (_state.value != ServiceState.RECHECKING) return@launch
            onAnchorAcknowledged?.invoke()
            launchProbe(
                reason = plan.reason,
                proposedGravity = plan.nextContext.proposedGravity,
                includeDebugImage = false,
                settleContext = plan.nextContext
            )
        }
    }

    private fun computeFollowUpPlan(
        outcome: ProbeOutcome,
        appliedOrientation: ScreenOrientation,
        context: SettleContext,
        settings: AppSettings
    ): FollowUpPlan? {
        val profile = settings.sensitivityProfile
        if (context.isConfirmation || context.attempt >= 2) return null

        // When placed face-up flat on a desk showing only the ceiling (NoFaceFound),
        // never spam follow-up retries staring at the ceiling.
        if (context.isFaceUpFlat && outcome is ProbeOutcome.NoFaceFound) return null

        // Under YIELD_TO_SYSTEM, pitch-black no-face or low-confidence ambiguity yields immediately
        // without flashing the camera repeatedly in the dark.
        if (settings.fallbackPolicy == FallbackPolicy.YIELD_TO_SYSTEM) {
            if (outcome is ProbeOutcome.NoFaceFound && outcome.isDark) return null
            if (outcome is ProbeOutcome.Ambiguous180) return null
        }

        val isUncertain = outcome is ProbeOutcome.NoFaceFound ||
            outcome is ProbeOutcome.InRollDeadzone ||
            outcome is ProbeOutcome.Ambiguous180 ||
            outcome is ProbeOutcome.Skipped

        if (isUncertain) {
            val baseMaxRetries = if (settings.fallbackPolicy == FallbackPolicy.YIELD_TO_SYSTEM &&
                outcome is ProbeOutcome.NoFaceFound
            ) {
                1
            } else {
                2
            }
            val maxRetries = minOf(baseMaxRetries, profile.maxUncertainRetries)
            if (context.attempt >= maxRetries) return null
            val nextAttempt = context.attempt + 1
            val delayMs = if (nextAttempt == 1) settings.settleRetryDelayMs else settings.settleSecondRetryDelayMs
            return FollowUpPlan(
                totalDelayMs = delayMs,
                reason = TriggerReason.POST_SETTLE_RETRY,
                nextContext = context.copy(
                    attempt = nextAttempt,
                    isConfirmation = false
                )
            )
        }

        if (context.attempt == 0 &&
            context.allowConfirmation &&
            profile.allowConfirmRecheck &&
            (outcome is ProbeOutcome.FaceMatched || outcome is ProbeOutcome.DisallowedOrientation)
        ) {
            val rollBorderline = outcome is ProbeOutcome.FaceMatched && abs(outcome.residualRollDeg) >= 15f
            val gravityDisagrees = context.proposedGravity != null && context.proposedGravity != appliedOrientation
            // On a flat desk, once a crisp tabletop face match succeeds (|roll| < 15°), there is no
            // pillow-settling delay to wait for — skip redundant 2s confirmation probe.
            val majorTransition = if (context.isFaceUpFlat) {
                rollBorderline
            } else {
                context.delta3DDeg >= 45f ||
                    context.pitchDeltaDeg >= 20f ||
                    context.isBedPosture ||
                    gravityDisagrees ||
                    rollBorderline
            }

            if (majorTransition) {
                return FollowUpPlan(
                    totalDelayMs = settings.settleConfirmDelayMs,
                    reason = TriggerReason.POST_SETTLE_CONFIRM,
                    nextContext = context.copy(
                        attempt = 1,
                        isConfirmation = true
                    )
                )
            }
        }

        return null
    }

    private fun resolveDecision(
        outcome: ProbeOutcome,
        currentOrientation: ScreenOrientation,
        proposedGravity: ScreenOrientation?,
        policy: FallbackPolicy,
        isFaceUpFlat: Boolean = false
    ): DecisionAction {
        return when (outcome) {
            is ProbeOutcome.FaceMatched -> {
                val action = if (outcome.orientation == currentOrientation) {
                    "三模型确认保持 ${outcome.orientation.shortLabel}"
                } else {
                    "三模型匹配切换至 ${outcome.orientation.shortLabel}"
                }
                val partialTag = if (outcome.usedPartialFaceExpansion) ", 半脸/局部补全" else ""
                DecisionAction.Apply(
                    targetOrientation = outcome.orientation,
                    summary = "$action (Roll=${"%.1f".format(outcome.residualRollDeg)}°, 优势=+${"%.2f".format(outcome.marginVsOpposite)}$partialTag)"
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
            if (!isWatchdogEligible()) return@launch
            val initialActual = provider.invoke()
            if (initialActual == desired) {
                pendingDesiredOrientation = null
                return@launch
            }

            // Foreground window (e.g. foldable cover-screen portrait-locked launcher) rejected rotation.
            // Silently nudge WindowManager until the user opens a rotatable app (0 camera usage).
            pendingDesiredOrientation = desired
            repeat(REAPPLY_MAX_ATTEMPTS) {
                if (!isWatchdogEligible() || pendingDesiredOrientation != desired) return@launch
                val liveActual = provider.invoke()
                if (liveActual == desired) {
                    pendingDesiredOrientation = null
                    return@launch
                }
                rotationApplier.reapplyOrientation(liveActual, desired)
                delay(REAPPLY_INTERVAL_MS)
            }
            if (provider.invoke() == desired) {
                pendingDesiredOrientation = null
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
            preconditions.isScreenInteractive()
    }

    private fun clearPendingReapply() {
        pendingReapplyJob?.cancel()
        pendingReapplyJob = null
        pendingDesiredOrientation = null
    }

    private fun cancelTimers() {
        debounceJob?.cancel()
        debounceJob = null
        probeJob?.cancel()
        probeJob = null
        followUpJob?.cancel()
        followUpJob = null
        pendingReapplyJob?.cancel()
        pendingReapplyJob = null
    }

    companion object {
        private const val FOLD_TRANSITION_RECHECK_DELAY_MS = 550L
        private const val CAMERA_RELEASE_RECHECK_DELAY_MS = 450L
        private const val REAPPLY_VERIFY_DELAY_MS = 350L
        private const val REAPPLY_INTERVAL_MS = 900L
        private const val REAPPLY_MAX_ATTEMPTS = 25
        private const val PASS_THROUGH_PRELOCK_TILT_DEG = 26f
        private const val PASS_THROUGH_FAST_PRELOCK_TILT_DEG = 16f
        private const val PROBE_HARD_TIMEOUT_MS = 6_500L
        private const val PROBE_STUCK_RECOVERY_MS = 10_000L
    }
}
