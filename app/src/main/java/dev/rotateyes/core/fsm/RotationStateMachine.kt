package dev.rotateyes.core.fsm

import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ProbeReport
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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
 * Event-driven state machine coordinating gravity debounce, screen/camera guards,
 * one-shot visual probes, fallback policies, and cooldowns.
 */
class RotationStateMachine(
    private val scope: CoroutineScope,
    private val probeExecutor: ProbeExecutor,
    private val rotationApplier: RotationApplier,
    private val preconditions: PreconditionChecker,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val _state = MutableStateFlow(ServiceState.STOPPED)
    val state: StateFlow<ServiceState> = _state.asStateFlow()

    private val _currentOrientation = MutableStateFlow(ScreenOrientation.PORTRAIT)
    val currentOrientation: StateFlow<ScreenOrientation> = _currentOrientation.asStateFlow()

    private val _lastReport = MutableStateFlow<ProbeReport?>(null)
    val lastReport: StateFlow<ProbeReport?> = _lastReport.asStateFlow()

    @Volatile
    private var settings: AppSettings = AppSettings()

    private var debounceJob: Job? = null
    private var probeJob: Job? = null
    private var cooldownUntilMs: Long = 0L
    private var pendingGravityCandidate: ScreenOrientation? = null

    fun updateSettings(newSettings: AppSettings) {
        settings = newSettings
    }

    fun start(initialOrientation: ScreenOrientation) {
        cancelTimers()
        _currentOrientation.value = initialOrientation
        cooldownUntilMs = 0L
        _state.value = if (preconditions.isScreenInteractive()) {
            ServiceState.IDLE_MONITORING
        } else {
            ServiceState.PAUSED_SCREEN_OFF
        }
    }

    fun stop() {
        cancelTimers()
        pendingGravityCandidate = null
        _state.value = ServiceState.STOPPED
    }

    fun markDegraded() {
        cancelTimers()
        pendingGravityCandidate = null
        _state.value = ServiceState.DEGRADED
    }

    fun onScreenOff() {
        if (_state.value == ServiceState.STOPPED || _state.value == ServiceState.DEGRADED) return
        debounceJob?.cancel()
        debounceJob = null
        pendingGravityCandidate = null
        _state.value = ServiceState.PAUSED_SCREEN_OFF
    }

    fun onScreenUnlocked(proposedGravity: ScreenOrientation? = null) {
        if (_state.value == ServiceState.STOPPED || _state.value == ServiceState.DEGRADED) return
        _state.value = ServiceState.IDLE_MONITORING
        if (settings.recheckOnUnlock) {
            triggerManualProbe(
                reason = TriggerReason.UNLOCK_RECHECK,
                proposedGravity = proposedGravity,
                bypassCooldown = true
            )
        }
    }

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
                includeDebugImage = false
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
        pendingGravityCandidate = null
        launchProbe(reason, proposedGravity, includeDebugImage)
    }

    private fun launchProbe(
        reason: TriggerReason,
        proposedGravity: ScreenOrientation?,
        includeDebugImage: Boolean
    ) {
        val prevState = _state.value
        val curOrientation = _currentOrientation.value
        val activeSettings = settings

        if (reason != TriggerReason.MANUAL_DEBUG) {
            val skipReason = when {
                !preconditions.isScreenInteractive() -> "屏幕已熄灭，跳过探测"
                preconditions.isKeyguardLocked() -> "锁屏状态，避免与人脸解锁冲突"
                !preconditions.isFrontCameraAvailable() -> "前摄正被其他应用占用，已避让"
                else -> null
            }
            if (skipReason != null) {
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
                    outcome = ProbeOutcome.Skipped(skipReason),
                    decisionSummary = skipReason
                )
                if (_state.value != ServiceState.STOPPED && _state.value != ServiceState.PAUSED_SCREEN_OFF) {
                    _state.value = ServiceState.IDLE_MONITORING
                }
                return
            }
        }

        probeJob?.cancel()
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

            val cooldownMs = activeSettings.cooldownMs
            cooldownUntilMs = clockMs() + cooldownMs
            _state.value = ServiceState.COOLDOWN
            delay(cooldownMs)
            if (_state.value == ServiceState.COOLDOWN) {
                _state.value = ServiceState.IDLE_MONITORING
            }
        }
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
    }
}
