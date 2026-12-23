package dev.rotateyes.vision

import android.os.SystemClock
import dev.rotateyes.camera.CameraAvailabilityTracker
import dev.rotateyes.camera.CapturedYuvFrame
import dev.rotateyes.camera.OneShotCameraCapture
import dev.rotateyes.core.fsm.ProbeExecutionResult
import dev.rotateyes.core.fsm.ProbeExecutor
import dev.rotateyes.core.fsm.ProbeRequest
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.math.FaceRollEvaluation
import dev.rotateyes.core.math.FourWayCandidate
import dev.rotateyes.core.math.RollVerdict
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.OrientationScoreCard
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.TriggerReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * V0.4.0 Foldable-Aware 3-Model Anti-180° Visual Probe Pipeline:
 * 1. Detects current display profile (unfolded inner screen vs outer/slab) and ranks available
 *    front cameras; automatically falls back to a secondary front camera on foldables if the first
 *    camera fails to open or sees no face, and caches the winning camera per display profile.
 * 2. One-shot Camera2 low-res YUV capture -> immediate camera close before inference.
 * 3. Exhaustive 4-way scan (0°, 90°, 180°, 270°) with ncnn YuNet + BlazeFace + 478-pt FaceMesh.
 * 4. Dynamic dim-light weight redistribution so low-screen-brightness bedrooms remain accurate
 *    even when BlazeFace is dark-blind, plus Pass-2 Native Gamma boost when luma < 55.
 */
class OrientationProbePipeline(
    private val cameraCapture: OneShotCameraCapture,
    private val cameraTracker: CameraAvailabilityTracker,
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

        val displayProfile = cameraTracker.currentDisplayProfile()
        val rankedCameras = cameraTracker.getRankedFrontCameras(request.settings, displayProfile)
        if (rankedCameras.isEmpty()) {
            return ProbeExecutionResult(
                sensorOrientationDeg = -1,
                captureMs = 0L,
                inferMs = 0L,
                totalPasses = 0,
                meanLuma = 0f,
                usedLowLightBoost = false,
                displayProfile = displayProfile,
                outcome = ProbeOutcome.Failed("未检测到可用的前置摄像头")
            )
        }

        val pinnedId = when (displayProfile) {
            DisplayFoldProfile.INNER_UNFOLDED -> request.settings.preferredInnerCameraId
            DisplayFoldProfile.OUTER_OR_SLAB -> request.settings.preferredOuterCameraId
        }
        val maxCamerasToTry = if (pinnedId.isNotBlank()) 1 else minOf(2, rankedCameras.size)

        var firstResult: ProbeExecutionResult? = null
        var lastError: Throwable? = null

        for (camIdx in 0 until maxCamerasToTry) {
            val cam = rankedCameras[camIdx]
            val wasLearnedBefore = cameraTracker.isLearnedWinner(displayProfile, cam.id)

            val frame = try {
                cameraTracker.markSelfCaptureStarted()
                cameraCapture.captureSingleFrame(targetCameraId = cam.id)
            } catch (t: Throwable) {
                lastError = t
                continue
            } finally {
                cameraTracker.markSelfCaptureEnded()
            }

            val result = evaluateCapturedFrame(
                frame = frame,
                request = request,
                verifierReady = verifierReady,
                displayProfile = displayProfile
            )

            val sawDefiniteFace = result.outcome is ProbeOutcome.FaceMatched ||
                result.outcome is ProbeOutcome.InRollDeadzone ||
                result.outcome is ProbeOutcome.DisallowedOrientation

            if (sawDefiniteFace) {
                cameraTracker.recordCameraSuccess(displayProfile, cam.id)
                return result
            }

            if (firstResult == null) {
                firstResult = result
            }

            // Decide whether to try a secondary front camera (foldable inner vs outer auto-discovery):
            // Skip secondary camera if this camera was already verified for this fold profile and
            // opened cleanly (except on explicit MANUAL_DEBUG so user can always auto-discover).
            val shouldTryNext = (camIdx + 1 < maxCamerasToTry) &&
                (!wasLearnedBefore || request.reason == TriggerReason.MANUAL_DEBUG)
            if (!shouldTryNext) {
                return result
            }
        }

        return firstResult ?: ProbeExecutionResult(
            sensorOrientationDeg = -1,
            captureMs = 0L,
            inferMs = 0L,
            totalPasses = 0,
            meanLuma = 0f,
            usedLowLightBoost = false,
            displayProfile = displayProfile,
            outcome = ProbeOutcome.Failed(lastError?.message ?: "前摄抓拍失败")
        )
    }

    private suspend fun evaluateCapturedFrame(
        frame: CapturedYuvFrame,
        request: ProbeRequest,
        verifierReady: Boolean,
        displayProfile: DisplayFoldProfile
    ): ProbeExecutionResult = withContext(Dispatchers.Default) {
        val inferStartMs = SystemClock.elapsedRealtime()
        val orientations = CoordinateMapper.buildAllFourOrientations(
            proposedGravity = request.proposedGravityOrientation,
            currentOrientation = request.currentOrientation
        )

        var totalPasses = 0

        fun evaluatePass(enhanceLowLight: Boolean): PassEvaluation {
            val perOrientation = LinkedHashMap<ScreenOrientation, RawOrientationProbe>(4)
            var meanLuma = 0f

            // Step A: Ultra-fast 4-way ncnn FP16 YuNet scan (~4ms per orientation)
            for (orientation in orientations) {
                val cwRotate = CoordinateMapper.frontCameraCwRotationDeg(
                    sensorOrientationDeg = frame.sensorOrientationDeg,
                    candidateDisplayOrientation = orientation
                )
                val needRgba = verifierReady || request.includeDebugImage
                val yunetRes = detector.detectFromYuv(
                    frame = frame,
                    cwRotateDeg = cwRotate,
                    maxLongEdge = 256,
                    scoreThreshold = if (enhanceLowLight) 0.40f else 0.44f,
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

                perOrientation[orientation] = RawOrientationProbe(
                    orientation = orientation,
                    cwRotateDeg = cwRotate,
                    width = yunetRes.rotatedWidth,
                    height = yunetRes.rotatedHeight,
                    rgba = yunetRes.previewRgba,
                    primaryFace = primaryFace,
                    rollEval = primaryEval,
                    blazeScore = 0f
                )
            }

            // Step B: Targeted BlazeFace verification (cuts 50% work in normal background mode by skipping
            // empty perpendicular axes when YuNet already localized a face; falls back to all 4 if YuNet missed all)
            val yunetHitOrientations = perOrientation.values
                .filter { it.primaryFace != null }
                .map { it.orientation }
            val blazeTargets: Set<ScreenOrientation> = if (request.includeDebugImage || yunetHitOrientations.isEmpty()) {
                orientations.toSet()
            } else {
                buildSet {
                    for (ori in yunetHitOrientations) {
                        add(ori)
                        add(ori.opposite())
                    }
                }
            }

            if (verifierReady) {
                for (ori in blazeTargets) {
                    val probe = perOrientation[ori] ?: continue
                    val rgba = probe.rgba ?: continue
                    val score = anatomyVerifier!!.scoreBlazeFace(rgba, probe.width, probe.height)
                    perOrientation[ori] = probe.copy(blazeScore = score)
                }
            }

            val maxBlazeScore = perOrientation.values.maxOfOrNull { it.blazeScore } ?: 0f
            val blazeActive = maxBlazeScore >= 0.35f

            // Step C: Smart-gated 478-pt FaceMesh (256x256):
            // In background mode, if ONE orientation has unanimous strong YuNet (>= 0.78) + BlazeFace (>= 0.70)
            // while its 180° opposite has ZERO YuNet and low BlazeFace (< 0.35), skip heavy 478-pt FaceMesh
            // (~50ms saved per probe!) with zero loss of anti-180° accuracy. Always run full FaceMesh on
            // ambiguous/close-up/dim/180°-competing frames and on DebugScreen.
            val topYunetProbe = perOrientation.values
                .filter { it.primaryFace != null }
                .maxByOrNull { it.primaryFace!!.score }
            val unanimousFastPath = !request.includeDebugImage &&
                verifierReady &&
                topYunetProbe != null &&
                topYunetProbe.primaryFace!!.score >= 0.78f &&
                topYunetProbe.blazeScore >= 0.70f &&
                perOrientation[topYunetProbe.orientation.opposite()]?.let { opp ->
                    opp.primaryFace == null && opp.blazeScore < 0.35f
                } == true

            val meshBoxes = HashMap<ScreenOrientation, FaceDetection>()
            if (verifierReady && !unanimousFastPath) {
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
                val fused = if (unanimousFastPath) {
                    // Unanimous YuNet + BlazeFace agreement with zero opposite signal: fuse YuNet + Blaze directly
                    (0.55f * yunetScore + 0.45f * probe.blazeScore).coerceIn(0f, 1f)
                } else {
                    CoordinateMapper.computeFusedUprightScore(
                        yunetScore = yunetScore,
                        blazeScore = probe.blazeScore,
                        meshLogit = meshRes.faceFlagLogit,
                        meshProb = meshRes.faceFlagProb,
                        anatomyOrderValid = meshRes.anatomyOrderValid,
                        hasAnatomyVerifier = verifierReady,
                        blazeActiveAcrossFrame = blazeActive
                    )
                }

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
            val geometry = cameraTracker.currentDisplayGeometry()
            val effectiveAllow180 = geometry.shouldAllowRotation180(request.settings.allowReversePortrait)
            val (winner, outcome) = CoordinateMapper.arbitrateFourWay(
                candidates = candidates,
                currentOrientation = request.currentOrientation,
                allowReversePortrait = effectiveAllow180,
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

        // Pass 2: Adaptive dim-bedroom boost when Pass 1 was uncertain and scene is dim
        if ((eval.outcome is ProbeOutcome.NoFaceFound || eval.outcome is ProbeOutcome.Ambiguous180) &&
            request.settings.lowLightBoostEnabled &&
            eval.isDark
        ) {
            usedBoost = true
            val boosted = evaluatePass(enhanceLowLight = true)
            if (boosted.outcome is ProbeOutcome.FaceMatched ||
                boosted.outcome is ProbeOutcome.InRollDeadzone ||
                eval.outcome is ProbeOutcome.NoFaceFound
            ) {
                eval = boosted
            }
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
            cameraId = frame.cameraId,
            displayProfile = displayProfile,
            orientationScores = eval.scoreCards,
            debugRgbaBytes = eval.debugRgba,
            debugWidth = eval.debugWidth,
            debugHeight = eval.debugHeight
        )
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
        const val LOW_LIGHT_LUMA_THRESHOLD = 55f
    }
}
