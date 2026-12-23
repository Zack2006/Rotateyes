package dev.rotateyes.core.fsm

import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ProbeReport
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.core.motion.MotionEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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
    val orientationScores: List<dev.rotateyes.core.model.OrientationScoreCard> = emptyList(),
    val debugRgbaBytes: ByteArray? = null,
    val debugWidth: Int = 0,
    val debugHeight: Int = 0
)

fun interface ProbeExecutor {
    suspend fun execute(request: ProbeRequest): ProbeExecutionResult
}

fun interface RotationApplier {
    fun applyOrientation(orientation: ScreenOrientation)
}

interface PreconditionChecker {
    fun isScreenInteractive(): Boolean
    fun isKeyguardLocked(): Boolean
    fun isFrontCameraAvailable(): Boolean
}

/**
 * Event-driven state machine coordinating 3D motion-settlement detection, bounded post-settle
 * confirmation/retry rechecks, screen/camera guards, one-shot visual probes, and cooldowns.
 */
class RotationStateMachine(
    private val scope: CoroutineScope,
    private val probeExecutor: ProbeExecutor,
    private val rotationApplier: RotationApplier,
    private val preconditions: PreconditionChecker,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private data class SettleContext(
        val proposedGravity: ScreenOrientation?,
        val delta3DDeg: Float,
        val pitchDeltaDeg: Float,
        val isBedPosture: Boolean,
        val allowConfirmation: Boolean,
        val attempt: Int = 0,
        val isConfirmation: Boolean = false
    )

    private data class FollowUpPlan(
        val totalDelayMs: Long,
        val reason: TriggerReason,
        val nextContext: SettleContext
    )

    private val _state = MutableStateFlow(ServiceState.STOPPED)
    val state: StateFlow<ServiceState> = _state.asStateFlow()

    private val _currentOrientation = MutableStateFlow(ScreenOrientation.PORTRAIT)
    val currentOrientation: StateFlow<ScreenOrientation> = _currentOrientation.asStateFlow()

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
    private var cooldownUntilMs: Long = 0L
    private var pendingGravityCandidate: ScreenOrientation? = null
    private var deferredSettledEvent: MotionEvent.Settled? = null
    private var motionGeneration: Long = 0L
    private var isDeviceMoving: Boolean = false

    fun updateSettings(newSettings: AppSettings) {
        settings = newSettings
    }

    fun start(initialOrientation: ScreenOrientation) {
        cancelTimers()
        _currentOrientation.value = initialOrientation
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
    }

    fun stop() {
        cancelTimers()
        pendingGravityCandidate = null
        deferredSettledEvent = null
        isDeviceMoving = false
        _state.value = ServiceState.STOPPED
    }

    fun markDegraded() {
        cancelTimers()
        pendingGravityCandidate = null
        deferredSettledEvent = null
        isDeviceMoving = false
        _state.value = ServiceState.DEGRADED
    }

    fun onScreenOff() {
        if (_state.value == ServiceState.STOPPED || _state.value == ServiceState.DEGRADED) return
        debounceJob?.cancel()
        debounceJob = null
        followUpJob?.cancel()
        followUpJob = null
        pendingGravityCandidate = null
        deferredSettledEvent = null
        isDeviceMoving = false
        _state.value = ServiceState.PAUSED_SCREEN_OFF
    }

    fun onScreenUnlocked(proposedGravity: ScreenOrientation? = null) {
        if (_state.value == ServiceState.STOPPED || _state.value == ServiceState.DEGRADED) return
        isDeviceMoving = false
        _state.value = ServiceState.IDLE_MONITORING
        if (settings.recheckOnUnlock) {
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
     * Primary V0.3+ sensor entrypoint driven by [dev.rotateyes.core.motion.MotionSettlementTracker].
     * Holds off while the phone is moving, probes once truly still, defers settlements that arrive
     * during cooldown instead of dropping them, and stays 100% quiet once settled.
     */
    fun onMotionEvent(event: MotionEvent) {
        val currentState = _state.value
        if (currentState == ServiceState.STOPPED ||
            currentState == ServiceState.DEGRADED ||
            currentState == ServiceState.PAUSED_SCREEN_OFF
        ) {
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
                if (event.isFaceUpFlat) {
                    followUpJob?.cancel()
                    followUpJob = null
                    deferredSettledEvent = null
                    if (currentState == ServiceState.DEBOUNCING || currentState == ServiceState.RECHECKING) {
                        _state.value = ServiceState.IDLE_MONITORING
                    }
                    return
                }

                val activeSettings = settings
                val curOrient = _currentOrientation.value
                val bucketActionable = event.gravityBucketChanged &&
                    event.proposedGravity != null &&
                    event.proposedGravity != curOrient
                val shouldTrigger = event.delta3DDeg >= activeSettings.postureShiftTriggerDeg ||
                    event.peakExcursionDeg >= (activeSettings.postureShiftTriggerDeg + 7f) ||
                    bucketActionable

                if (!shouldTrigger) {
                    if (currentState == ServiceState.DEBOUNCING) {
                        _state.value = ServiceState.IDLE_MONITORING
                    }
                    return
                }

                // If currently busy or in cooldown, retain this settled pose so it runs right after
                // cooldown finishes (unless superseded by newer motion).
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
                isConfirmation = false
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
                val skippedOutcome = ProbeOutcome.Skipped(skipReason)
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
                    decisionSummary = skipReason
                )
                if (cameraBusyOnly && activeSettings.postSettleRecheckEnabled && settleContext != null) {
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

        probeJob?.cancel()
        val startMotionGen = motionGeneration
        probeJob = scope.launch {
            val restoreStoppedAfter = (prevState == ServiceState.STOPPED)
            _state.value = ServiceState.CAPTURING
            val execResult = try {
                probeExecutor.execute(
                    ProbeRequest(
                        reason = reason,
                        proposedGravityOrientation = proposedGravity,
                        currentOrientation = curOrientation,
                        settings = activeSettings,
                        includeDebugImage = includeDebugImage
                    )
                )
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
            }

            _state.value = ServiceState.INFERRING

            val (targetOrientation, summary) = resolveDecision(
                outcome = execResult.outcome,
                currentOrientation = curOrientation,
                proposedGravity = proposedGravity,
                policy = activeSettings.fallbackPolicy
            )

            if (!restoreStoppedAfter && reason != TriggerReason.MANUAL_DEBUG) {
                if (targetOrientation != curOrientation) {
                    _currentOrientation.value = targetOrientation
                    rotationApplier.applyOrientation(targetOrientation)
                }
            }

            _lastReport.value = ProbeReport(
                timestampMs = clockMs(),
                triggerReason = reason,
                sensorOrientationDeg = execResult.sensorOrientationDeg,
                proposedGravityOrientation = proposedGravity,
                previousOrientation = curOrientation,
                appliedOrientation = targetOrientation,
                captureMs = execResult.captureMs,
                inferMs = execResult.inferMs,
                totalPasses = execResult.totalPasses,
                meanLuma = execResult.meanLuma,
                usedLowLightBoost = execResult.usedLowLightBoost,
                outcome = execResult.outcome,
                decisionSummary = summary,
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

            val followUpPlan = if (activeSettings.postSettleRecheckEnabled &&
                settleContext != null &&
                deferredSettledEvent == null &&
                motionGeneration == startMotionGen &&
                !isDeviceMoving
            ) {
                computeFollowUpPlan(
                    outcome = execResult.outcome,
                    appliedOrientation = targetOrientation,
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

            // If user moved and settled into a brand-new posture during capture/cooldown, serve it now
            val pendingDeferred = deferredSettledEvent
            if (pendingDeferred != null) {
                deferredSettledEvent = null
                dispatchSettledProbe(pendingDeferred)
                return@launch
            }

            // If user is currently mid-motion, wait for their fresh MotionEvent.Settled
            if (isDeviceMoving) {
                _state.value = ServiceState.DEBOUNCING
                return@launch
            }

            // Otherwise, run bounded post-settle confirmation or uncertain-outcome retry if no newer motion occurred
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
        // Hard cap: never repeat after confirmation or more than 2 retries
        if (context.isConfirmation || context.attempt >= 2) return null

        val isUncertain = outcome is ProbeOutcome.NoFaceFound ||
            outcome is ProbeOutcome.InRollDeadzone ||
            outcome is ProbeOutcome.Ambiguous180 ||
            outcome is ProbeOutcome.Skipped

        if (isUncertain) {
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

        // Initial settled probe matched a face: schedule 1 single confirmation recheck after a major
        // posture transition (e.g. lying down in bed where head settles onto pillow ~1-2s after hand).
        if (context.attempt == 0 &&
            context.allowConfirmation &&
            (outcome is ProbeOutcome.FaceMatched || outcome is ProbeOutcome.DisallowedOrientation)
        ) {
            val rollBorderline = outcome is ProbeOutcome.FaceMatched && abs(outcome.residualRollDeg) >= 15f
            val gravityDisagrees = context.proposedGravity != null && context.proposedGravity != appliedOrientation
            val majorTransition = context.delta3DDeg >= 45f ||
                context.pitchDeltaDeg >= 20f ||
                context.isBedPosture ||
                gravityDisagrees ||
                rollBorderline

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
        policy: FallbackPolicy
    ): Pair<ScreenOrientation, String> {
        return when (outcome) {
            is ProbeOutcome.FaceMatched -> {
                val action = if (outcome.orientation == currentOrientation) {
                    "三模型确认保持 ${outcome.orientation.shortLabel}"
                } else {
                    "三模型匹配切换至 ${outcome.orientation.shortLabel}"
                }
                outcome.orientation to "$action (Roll=${"%.1f".format(outcome.residualRollDeg)}°, 优势=+${"%.2f".format(outcome.marginVsOpposite)})"
            }
            is ProbeOutcome.InRollDeadzone -> {
                currentOrientation to "歪头死区 (Roll=${"%.1f".format(outcome.residualRollDeg)}°)，保持 ${currentOrientation.shortLabel}"
            }
            is ProbeOutcome.Ambiguous180 -> {
                currentOrientation to "正反差值过小 (${outcome.bestOrientation.shortLabel} ${"%.2f".format(outcome.bestFusedScore)} vs ${outcome.oppositeOrientation.shortLabel} ${"%.2f".format(outcome.oppositeFusedScore)})，防误翻保持 ${currentOrientation.shortLabel}"
            }
            is ProbeOutcome.DisallowedOrientation -> {
                currentOrientation to "检测到 ${outcome.detectedOrientation.shortLabel}（已关闭 180° 倒置），保持 ${currentOrientation.shortLabel}"
            }
            is ProbeOutcome.NoFaceFound -> {
                val prefix = if (outcome.isDark) "暗光无人脸" else "未检测到人脸"
                when (policy) {
                    FallbackPolicy.KEEP_CURRENT ->
                        currentOrientation to "$prefix，按兜底策略保持 ${currentOrientation.shortLabel}"
                    FallbackPolicy.FALLBACK_TO_GRAVITY -> {
                        val grav = proposedGravity ?: currentOrientation
                        grav to "$prefix，按兜底策略回退重力方向 ${grav.shortLabel}"
                    }
                }
            }
            is ProbeOutcome.Skipped -> currentOrientation to outcome.reason
            is ProbeOutcome.Failed -> currentOrientation to "探测失败（${outcome.error}），保持 ${currentOrientation.shortLabel}"
        }
    }

    private fun cancelTimers() {
        debounceJob?.cancel()
        debounceJob = null
        probeJob?.cancel()
        probeJob = null
        followUpJob?.cancel()
        followUpJob = null
    }
}
