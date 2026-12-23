package dev.rotateyes.vision

import android.os.SystemClock
import dev.rotateyes.camera.CapturedYuvFrame
import dev.rotateyes.camera.OneShotCameraCapture
import dev.rotateyes.core.fsm.ProbeExecutionResult
import dev.rotateyes.core.fsm.ProbeExecutor
import dev.rotateyes.core.fsm.ProbeRequest
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.math.FaceRollEvaluation
import dev.rotateyes.core.math.FourWayCandidate
import dev.rotateyes.core.math.RollVerdict
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.OrientationScoreCard
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * V0.2.0 3-Model Anti-180° Visual Probe Pipeline:
 * 1. One-shot Camera2 low-res YUV capture -> immediate camera close
 * 2. Exhaustive 4-way scan (0°, 90°, 180°, 270°) with ncnn YuNet (no blind early-stop!)
 * 3. Independent 4-way upright verification with MediaPipe BlazeFace Short-Range (6-pt incl. ears)
 * 4. Targeted 478-pt FaceMesh anatomy check (forehead < eyes < nose < lips < chin) on detected boxes
 *    AND their 180°-opposite boxes so upside-down hallucinations are decisively eliminated
 * 5. Optional Pass-2 Native low-light Gamma/Percentile boost when the frame is dark
 */
class OrientationProbePipeline(
    private val cameraCapture: OneShotCameraCapture,
    private val detector: FaceOrientationDetector,
    private val anatomyVerifier: AnatomicalOrientationVerifier? = null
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
        val verifierReady = anatomyVerifier?.let { v ->
            if (!v.isInitialized()) v.initialize() else true
        } ?: false

        // 1. Capture single low-res YUV frame and immediately close Camera2 before inference
        val frame = cameraCapture.captureSingleFrame()

        // 2. Run exhaustive 4-way multi-model arbitration off the main thread
        return withContext(Dispatchers.Default) {
            val inferStartMs = SystemClock.elapsedRealtime()
            val orientations = CoordinateMapper.buildAllFourOrientations(
                proposedGravity = request.proposedGravityOrientation,
                currentOrientation = request.currentOrientation
            )

            var totalPasses = 0

            fun evaluatePass(enhanceLowLight: Boolean): PassEvaluation {
                val perOrientation = LinkedHashMap<ScreenOrientation, RawOrientationProbe>(4)
                var meanLuma = 0f

                // Step A: Run YuNet + BlazeFace on all 4 orientations (0°, 90°, 180°, 270°)
                for (orientation in orientations) {
                    val cwRotate = CoordinateMapper.frontCameraCwRotationDeg(
                        sensorOrientationDeg = frame.sensorOrientationDeg,
                        candidateDisplayOrientation = orientation
                    )
                    // Need RGBA when anatomy verifier is active OR debug image is requested
                    val needRgba = verifierReady || request.includeDebugImage
                    val yunetRes = detector.detectFromYuv(
                        frame = frame,
                        cwRotateDeg = cwRotate,
                        maxLongEdge = 256,
                        scoreThreshold = if (enhanceLowLight) 0.42f else 0.45f,
                        nmsThreshold = 0.30f,
                        enhanceLowLight = enhanceLowLight,
                        returnPreviewRgba = needRgba
                    )
                    totalPasses++
                    meanLuma = yunetRes.meanLuma

                    val validFaces = yunetRes.detections.mapNotNull { det ->
                        val eval = CoordinateMapper.evaluateFaceRoll(
                            detection = det,
                            confirmMaxRollDeg = request.settings.rollConfirmMaxDeg,
                            deadzoneMaxRollDeg = request.settings.rollDeadzoneMaxDeg
                        )
                        if (eval.verdict != RollVerdict.REJECTED_GEOMETRY) det to eval else null
                    }
                    val primaryFace = CoordinateMapper.selectPrimaryFace(
                        detections = validFaces.map { it.first },
                        imageWidth = yunetRes.rotatedWidth,
                        imageHeight = yunetRes.rotatedHeight
                    )
                    val primaryEval = primaryFace?.let { pf -> validFaces.first { it.first === pf }.second }

                    val blazeScore = if (verifierReady && yunetRes.previewRgba != null) {
                        anatomyVerifier!!.scoreBlazeFace(
                            rgba = yunetRes.previewRgba,
                            width = yunetRes.rotatedWidth,
                            height = yunetRes.rotatedHeight
                        )
                    } else {
                        0f
                    }

                    perOrientation[orientation] = RawOrientationProbe(
                        orientation = orientation,
                        cwRotateDeg = cwRotate,
                        width = yunetRes.rotatedWidth,
                        height = yunetRes.rotatedHeight,
                        rgba = yunetRes.previewRgba,
                        primaryFace = primaryFace,
                        rollEval = primaryEval,
                        blazeScore = blazeScore
                    )
                }

                // Step B: Run 478-pt FaceMesh on every orientation with a YuNet box AND its 180° opposite!
                val meshBoxes = HashMap<ScreenOrientation, FaceDetection>()
                if (verifierReady) {
                    for ((ori, probe) in perOrientation) {
                        val face = probe.primaryFace ?: continue
                        meshBoxes[ori] = face
                        val opp = ori.opposite()
                        val oppProbe = perOrientation[opp]
                        if (oppProbe != null && oppProbe.primaryFace == null && !meshBoxes.containsKey(opp)) {
                            meshBoxes[opp] = CoordinateMapper.rotateFaceBox180(face, oppProbe.width, oppProbe.height)
                        }
                    }
                }

                val candidates = orientations.map { ori ->
                    val probe = perOrientation.getValue(ori)
                    val meshBox = meshBoxes[ori]
                    val meshRes = if (verifierReady && meshBox != null && probe.rgba != null) {
                        anatomyVerifier!!.verifyFaceMesh(
                            rgba = probe.rgba,
                            width = probe.width,
                            height = probe.height,
                            faceBox = meshBox
                        )
                    } else {
                        MeshVerificationResult(
                            faceFlagLogit = -50f,
                            faceFlagProb = 0f,
                            anatomyOrderValid = false,
                            meshRollDeg = null,
                            anatomy = null
                        )
                    }

                    val yunetScore = probe.primaryFace?.score ?: 0f
                    val fused = CoordinateMapper.computeFusedUprightScore(
                        yunetScore = yunetScore,
                        blazeScore = probe.blazeScore,
                        meshLogit = meshRes.faceFlagLogit,
                        meshProb = meshRes.faceFlagProb,
                        anatomyOrderValid = meshRes.anatomyOrderValid,
                        hasAnatomyVerifier = verifierReady
                    )

                    val scoreCard = OrientationScoreCard(
                        orientation = ori,
                        cwRotateDeg = probe.cwRotateDeg,
                        yunetScore = yunetScore,
                        blazeScore = probe.blazeScore,
                        meshLogit = meshRes.faceFlagLogit,
                        meshProb = meshRes.faceFlagProb,
                        fusedScore = fused,
                        rollDeg = probe.rollEval?.residualRollDeg ?: meshRes.meshRollDeg,
                        anatomyOrderValid = meshRes.anatomyOrderValid
                    )

                    FourWayCandidate(
                        scoreCard = scoreCard,
                        detection = probe.primaryFace,
                        rollEvaluation = probe.rollEval,
                        anatomy = meshRes.anatomy,
                        rotatedWidth = probe.width,
                        rotatedHeight = probe.height
                    )
                }

                val isDark = meanLuma < LOW_LIGHT_LUMA_THRESHOLD
                val (winner, outcome) = CoordinateMapper.arbitrateFourWay(
                    candidates = candidates,
                    currentOrientation = request.currentOrientation,
                    allowReversePortrait = request.settings.allowReversePortrait,
                    isDarkFrame = isDark,
                    hasAnatomyVerifier = verifierReady
                )

                val displayProbe = if (request.includeDebugImage) {
                    val chosenOri = winner?.scoreCard?.orientation
                        ?: candidates.maxByOrNull { it.scoreCard.fusedScore }?.scoreCard?.orientation
                        ?: request.currentOrientation
                    perOrientation[chosenOri]
                } else {
                    null
                }

                return PassEvaluation(
                    meanLuma = meanLuma,
                    isDark = isDark,
                    outcome = outcome,
                    scoreCards = candidates.map { it.scoreCard }.sortedBy { it.orientation.degrees },
                    debugRgba = displayProbe?.rgba,
                    debugWidth = displayProbe?.width ?: 0,
                    debugHeight = displayProbe?.height ?: 0
                )
            }

            // Pass 1: Standard 4-way multi-model evaluation
            var eval = evaluatePass(enhanceLowLight = false)
            var usedBoost = false

            // Pass 2: Adaptive dark-bedroom boost when no confident face was found and scene is dim
            if (eval.outcome is ProbeOutcome.NoFaceFound &&
                request.settings.lowLightBoostEnabled &&
                eval.isDark
            ) {
                usedBoost = true
                eval = evaluatePass(enhanceLowLight = true)
            }

            val inferMs = SystemClock.elapsedRealtime() - inferStartMs
            ProbeExecutionResult(
                sensorOrientationDeg = frame.sensorOrientationDeg,
                captureMs = frame.captureDurationMs,
                inferMs = inferMs,
                totalPasses = totalPasses,
                meanLuma = eval.meanLuma,
                usedLowLightBoost = usedBoost,
                outcome = eval.outcome,
                orientationScores = eval.scoreCards,
                debugRgbaBytes = eval.debugRgba,
                debugWidth = eval.debugWidth,
                debugHeight = eval.debugHeight
            )
        }
    }

    private data class RawOrientationProbe(
        val orientation: ScreenOrientation,
        val cwRotateDeg: Int,
        val width: Int,
        val height: Int,
        val rgba: ByteArray?,
        val primaryFace: FaceDetection?,
        val rollEval: FaceRollEvaluation?,
        val blazeScore: Float
    )

    private data class PassEvaluation(
        val meanLuma: Float,
        val isDark: Boolean,
        val outcome: ProbeOutcome,
        val scoreCards: List<OrientationScoreCard>,
        val debugRgba: ByteArray?,
        val debugWidth: Int,
        val debugHeight: Int
    )

    companion object {
        const val LOW_LIGHT_LUMA_THRESHOLD = 45f
    }
}
