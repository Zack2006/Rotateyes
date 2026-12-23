package dev.rotateyes.vision

import android.os.SystemClock
import dev.rotateyes.camera.OneShotCameraCapture
import dev.rotateyes.core.fsm.ProbeExecutionResult
import dev.rotateyes.core.fsm.ProbeExecutor
import dev.rotateyes.core.fsm.ProbeRequest
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.math.RollVerdict
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Orchestrates one-shot Camera2 capture -> immediate camera close -> prioritized multi-orientation
 * ncnn YuNet probing -> optional Pass-2 low-light adaptive boost -> 5-point Roll verification.
 */
class OrientationProbePipeline(
    private val cameraCapture: OneShotCameraCapture,
    private val detector: FaceOrientationDetector
) : ProbeExecutor {

    override suspend fun execute(request: ProbeRequest): ProbeExecutionResult {
        if (!detector.isInitialized()) {
            val ok = detector.initialize()
            if (!ok) {
                return ProbeExecutionResult(
                    sensorOrientationDeg = -1,
                    captureMs = 0L,
                    inferMs = 0L,
                    totalPasses = 0,
                    meanLuma = 0f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.Failed("离线视觉模型初始化失败")
                )
            }
        }

        // 1. Capture single low-res YUV frame and immediately close Camera2 before inference
        val frame = cameraCapture.captureSingleFrame()

        // 2. Run prioritized multi-orientation probe off the main thread
        return withContext(Dispatchers.Default) {
            val inferStartMs = SystemClock.elapsedRealtime()
            val probeOrder = CoordinateMapper.buildProbeOrder(
                proposedGravity = request.proposedGravityOrientation,
                currentOrientation = request.currentOrientation,
                allowReversePortrait = request.settings.allowReversePortrait
            )

            var totalPasses = 0
            var meanLuma = 0f
            var usedBoost = false
            var bestDeadzone: DeadzoneCandidate? = null
            var fallbackDebugRgba: ByteArray? = null
            var fallbackDebugW = 0
            var fallbackDebugH = 0

            fun runPass(enhanceLowLight: Boolean, scoreThreshold: Float): ProbeExecutionResult? {
                for ((idx, candidate) in probeOrder.withIndex()) {
                    val cwRotate = CoordinateMapper.frontCameraCwRotationDeg(
                        sensorOrientationDeg = frame.sensorOrientationDeg,
                        candidateDisplayOrientation = candidate
                    )
                    val wantPreview = request.includeDebugImage
                    val res = detector.detectFromYuv(
                        frame = frame,
                        cwRotateDeg = cwRotate,
                        maxLongEdge = 256,
                        scoreThreshold = scoreThreshold,
                        nmsThreshold = 0.30f,
                        enhanceLowLight = enhanceLowLight,
                        returnPreviewRgba = wantPreview
                    )
                    totalPasses++
                    meanLuma = res.meanLuma

                    if (wantPreview && fallbackDebugRgba == null && res.previewRgba != null) {
                        fallbackDebugRgba = res.previewRgba
                        fallbackDebugW = res.rotatedWidth
                        fallbackDebugH = res.rotatedHeight
                    }

                    // Filter valid geometry faces first so corrupted dark false-positives don't win
                    val validFaces = res.detections.mapNotNull { det ->
                        val eval = CoordinateMapper.evaluateFaceRoll(
                            detection = det,
                            confirmMaxRollDeg = request.settings.rollConfirmMaxDeg,
                            deadzoneMaxRollDeg = request.settings.rollDeadzoneMaxDeg
                        )
                        if (eval.verdict != RollVerdict.REJECTED_GEOMETRY) det to eval else null
                    }

                    val primaryFace = CoordinateMapper.selectPrimaryFace(
                        detections = validFaces.map { it.first },
                        imageWidth = res.rotatedWidth,
                        imageHeight = res.rotatedHeight
                    ) ?: continue

                    val eval = validFaces.first { it.first === primaryFace }.second
                    when (eval.verdict) {
                        RollVerdict.CONFIRMED_UPRIGHT -> {
                            return ProbeExecutionResult(
                                sensorOrientationDeg = frame.sensorOrientationDeg,
                                captureMs = frame.captureDurationMs,
                                inferMs = SystemClock.elapsedRealtime() - inferStartMs,
                                totalPasses = totalPasses,
                                meanLuma = meanLuma,
                                usedLowLightBoost = enhanceLowLight,
                                outcome = ProbeOutcome.FaceMatched(
                                    orientation = candidate,
                                    detection = primaryFace,
                                    residualRollDeg = eval.residualRollDeg,
                                    probePassIndex = idx,
                                    rotatedWidth = res.rotatedWidth,
                                    rotatedHeight = res.rotatedHeight,
                                    cwRotateDeg = cwRotate
                                ),
                                debugRgbaBytes = res.previewRgba,
                                debugWidth = res.rotatedWidth,
                                debugHeight = res.rotatedHeight
                            )
                        }
                        RollVerdict.DEADZONE -> {
                            if (bestDeadzone == null || primaryFace.score > bestDeadzone!!.detection.score) {
                                bestDeadzone = DeadzoneCandidate(
                                    orientation = candidate,
                                    detection = primaryFace,
                                    residualRollDeg = eval.residualRollDeg,
                                    width = res.rotatedWidth,
                                    height = res.rotatedHeight,
                                    cwRotateDeg = cwRotate,
                                    rgba = res.previewRgba
                                )
                            }
                        }
                        RollVerdict.REJECTED_GEOMETRY -> Unit
                    }
                }
                return null
            }

            // Pass 1: Standard unenhanced detection
            runPass(enhanceLowLight = false, scoreThreshold = 0.62f)?.let { return@withContext it }

            // Pass 2: Adaptive dark-bedroom boost when frame is dim and no confirmed face found
            val isDark = meanLuma < LOW_LIGHT_LUMA_THRESHOLD
            if (bestDeadzone == null && request.settings.lowLightBoostEnabled && isDark) {
                usedBoost = true
                // Clear fallback preview so DebugScreen displays the low-light boosted frame
                fallbackDebugRgba = null
                runPass(enhanceLowLight = true, scoreThreshold = 0.52f)?.let { return@withContext it }
            }

            val inferMs = SystemClock.elapsedRealtime() - inferStartMs
            val dz = bestDeadzone
            if (dz != null) {
                return@withContext ProbeExecutionResult(
                    sensorOrientationDeg = frame.sensorOrientationDeg,
                    captureMs = frame.captureDurationMs,
                    inferMs = inferMs,
                    totalPasses = totalPasses,
                    meanLuma = meanLuma,
                    usedLowLightBoost = usedBoost,
                    outcome = ProbeOutcome.InRollDeadzone(
                        candidateOrientation = dz.orientation,
                        detection = dz.detection,
                        residualRollDeg = dz.residualRollDeg,
                        rotatedWidth = dz.width,
                        rotatedHeight = dz.height,
                        cwRotateDeg = dz.cwRotateDeg
                    ),
                    debugRgbaBytes = dz.rgba ?: fallbackDebugRgba,
                    debugWidth = dz.width,
                    debugHeight = dz.height
                )
            }

            ProbeExecutionResult(
                sensorOrientationDeg = frame.sensorOrientationDeg,
                captureMs = frame.captureDurationMs,
                inferMs = inferMs,
                totalPasses = totalPasses,
                meanLuma = meanLuma,
                usedLowLightBoost = usedBoost,
                outcome = ProbeOutcome.NoFaceFound(isDark = isDark),
                debugRgbaBytes = fallbackDebugRgba,
                debugWidth = fallbackDebugW,
                debugHeight = fallbackDebugH
            )
        }
    }

    private data class DeadzoneCandidate(
        val orientation: ScreenOrientation,
        val detection: FaceDetection,
        val residualRollDeg: Float,
        val width: Int,
        val height: Int,
        val cwRotateDeg: Int,
        val rgba: ByteArray?
    )

    companion object {
        const val LOW_LIGHT_LUMA_THRESHOLD = 45f
    }
}
