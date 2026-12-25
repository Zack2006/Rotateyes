// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    private val anatomyVerifier: AnatomicalOrientationVerifier? = null,
    private val canProbeDisplay: (DisplayFoldProfile) -> Boolean = { true }
) : ProbeExecutor {

    private val activeProbes = java.util.concurrent.atomic.AtomicInteger(0)

    fun isProbing(): Boolean = activeProbes.get() > 0

    private suspend fun authorizedDisplay(reason: TriggerReason, target: DisplayFoldProfile? = null) =
        requireProbeDisplay(reason, target, cameraTracker::currentDisplayProfile, canProbeDisplay)

    override suspend fun execute(request: ProbeRequest): ProbeExecutionResult {
        activeProbes.incrementAndGet()
        return try {
            ProbeImages().use { images ->
                val target = authorizedDisplay(request.reason)
                val result = runProbe(request, images, target)
                // A panel swap or rule change during inference invalidates even a successful match.
                authorizedDisplay(request.reason, target)
                if (result.outcome.sawDefiniteFace()) cameraTracker.recordCameraSuccess(target, result.cameraId)
                images.transfer(result.debugRgbaBytes)
                result
            }
        } finally {
            activeProbes.decrementAndGet()
        }
    }

    private fun ProbeOutcome.sawDefiniteFace(): Boolean = this is ProbeOutcome.FaceMatched ||
        this is ProbeOutcome.InRollDeadzone || this is ProbeOutcome.DisallowedOrientation

    private suspend fun runProbe(
        request: ProbeRequest,
        images: ProbeImages,
        displayProfile: DisplayFoldProfile
    ): ProbeExecutionResult {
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

        val rankedCameras = withContext(Dispatchers.IO) {
            cameraTracker.getRankedFrontCameras(request.settings, displayProfile)
        }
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
        val maxCamerasToTry = if (rankedCameras.first().id == pinnedId) 1 else minOf(2, rankedCameras.size)

        var firstResult: ProbeExecutionResult? = null
        var lastError: Throwable? = null

        for (camIdx in 0 until maxCamerasToTry) {
            val cam = rankedCameras[camIdx]
            val wasLearnedBefore = cameraTracker.isLearnedWinner(displayProfile, cam.id)

            // Ranking and the first camera can both suspend. Recheck before *each*
            // attempt, outside the camera error handler so denial never triggers a retry.
            authorizedDisplay(request.reason, displayProfile)
            val frame = try {
                cameraTracker.markSelfCaptureStarted()
                cameraCapture.captureSingleFrame(targetCameraId = cam.id)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
                continue
            } finally {
                cameraTracker.markSelfCaptureEnded()
            }

            val result = try {
                withContext(Dispatchers.Default) {
                    try {
                        evaluateCapturedFrame(frame, request, verifierReady, displayProfile, images)
                    } finally {
                        if (verifierReady) anatomyVerifier?.clearFrameBuffers()
                    }
                }
            } finally {
                // Also runs if cancellation wins before the inference dispatcher starts.
                frame.clear()
            }

            if (result.outcome.sawDefiniteFace()) return result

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
        displayProfile: DisplayFoldProfile,
        images: ProbeImages
    ): ProbeExecutionResult {
        val context = currentCoroutineContext()
        val display = cameraTracker.currentDisplayGeometry()
        if (display.foldProfile != displayProfile) throw CancellationException("Display changed during capture")
        val allow180 = display.shouldAllowRotation180(request.settings.allowReversePortrait)
        val inferStartMs = SystemClock.elapsedRealtime()
        val orientations = CoordinateMapper.buildAllFourOrientations(
            proposedGravity = request.proposedGravityOrientation,
            currentOrientation = request.currentOrientation
        )

        var totalPasses = 0

        fun evaluatePass(
            enhanceLowLight: Boolean,
            partialFaceExpand: Boolean = false
        ): PassEvaluation {
            val perOrientation = LinkedHashMap<ScreenOrientation, RawOrientationProbe>(4)
            var meanLuma = 0f

            // Step A: Ultra-fast 4-way ncnn FP16 YuNet scan (~4-5ms per orientation)
            for (orientation in orientations) {
                context.ensureActive()
                val cwRotate = CoordinateMapper.frontCameraCwRotationDeg(
                    sensorOrientationDeg = frame.sensorOrientationDeg,
                    candidateDisplayOrientation = orientation
                )
                val yunetRes = detector.detectFromYuv(
                    frame = frame,
                    cwRotateDeg = cwRotate,
                    maxLongEdge = if (partialFaceExpand) 160 else 256,
                    scoreThreshold = when {
                        partialFaceExpand -> 0.30f
                        enhanceLowLight -> 0.40f
                        else -> 0.44f
                    },
                    nmsThreshold = 0.30f,
                    enhanceLowLight = enhanceLowLight,
                    returnBgr = verifierReady || request.includeDebugImage,
                    expandPartialFaceCanvas = partialFaceExpand
                )
                images.track(yunetRes.bgr)
                totalPasses++
                meanLuma = yunetRes.meanLuma

                fun validRoll(det: FaceDetection) = CoordinateMapper.evaluateFaceRoll(
                    detection = det,
                    confirmMaxRollDeg = request.settings.rollConfirmMaxDeg,
                    deadzoneMaxRollDeg = request.settings.rollDeadzoneMaxDeg,
                    partialFaceMode = partialFaceExpand
                ).takeUnless { it.verdict == RollVerdict.REJECTED_GEOMETRY }

                // The common empty/single-face orientations need no candidate lists or pairs.
                val primaryFace: FaceDetection?
                val primaryEval: FaceRollEvaluation?
                if (yunetRes.detections.size <= 1) {
                    val only = yunetRes.detections.firstOrNull()
                    primaryEval = only?.let { validRoll(it) }
                    primaryFace = if (primaryEval == null) null else only
                } else {
                    val validFaces = yunetRes.detections.mapNotNull { det ->
                        validRoll(det)?.let { det to it }
                    }
                    primaryFace = CoordinateMapper.selectPrimaryFace(
                        detections = validFaces.map { it.first },
                        imageWidth = yunetRes.rotatedWidth,
                        imageHeight = yunetRes.rotatedHeight
                    )
                    primaryEval = primaryFace?.let { pf -> validFaces.first { it.first === pf }.second }
                }

                perOrientation[orientation] = RawOrientationProbe(
                    orientation = orientation,
                    cwRotateDeg = cwRotate,
                    width = yunetRes.rotatedWidth,
                    height = yunetRes.rotatedHeight,
                    bgr = yunetRes.bgr,
                    primaryFace = primaryFace,
                    rollEval = primaryEval,
                    blazeScore = 0f,
                    blazeBox = null
                )
            }

            // Step B: Keep the original orientation order, including opposite-pair verification.
            if (verifierReady) {
                val blazeTargets: Collection<ScreenOrientation> = if (request.includeDebugImage || partialFaceExpand) {
                    orientations
                } else {
                    buildSet<ScreenOrientation> {
                        for ((ori, probe) in perOrientation) {
                            if (probe.primaryFace == null) continue
                            add(ori)
                            add(ori.opposite())
                        }
                    }.ifEmpty { orientations }
                }
                for (ori in blazeTargets) {
                    context.ensureActive()
                    val probe = perOrientation[ori] ?: continue
                    val bgr = probe.bgr ?: continue
                    val blazeRes = anatomyVerifier!!.detectBlazeFace(bgr, probe.width, probe.height)
                    perOrientation[ori] = probe.copy(
                        blazeScore = blazeRes.score,
                        blazeBox = blazeRes.detection
                    )
                }
            }

            val maxBlazeScore = perOrientation.values.maxOfOrNull { it.blazeScore } ?: 0f
            val blazeActive = maxBlazeScore >= 0.35f

            // Step C: Smart-gated 478-pt FaceMesh (256x256):
            // Feeds YuNet box when available, OR BlazeFace decoded box when YuNet missed a partial face!
            val topYunetProbe = perOrientation.values
                .filter { it.primaryFace != null }
                .maxByOrNull { it.primaryFace!!.score }
            val unanimousFastPath = !request.includeDebugImage &&
                !partialFaceExpand &&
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
                    val face = probe.primaryFace ?: probe.blazeBox?.takeIf { probe.blazeScore >= 0.42f } ?: continue
                    meshBoxes[ori] = face
                    val opp = ori.opposite()
                    val oppProbe = perOrientation[opp]
                    if (oppProbe != null &&
                        oppProbe.primaryFace == null &&
                        (oppProbe.blazeBox == null || oppProbe.blazeScore < 0.42f) &&
                        !meshBoxes.containsKey(opp)
                    ) {
                        meshBoxes[opp] = CoordinateMapper.rotateFaceBox180(face, oppProbe.width, oppProbe.height)
                    }
                }
            }

            val candidates = orientations.map { ori ->
                context.ensureActive()
                val probe = perOrientation.getValue(ori)
                val meshBox = meshBoxes[ori]
                val meshRes = if (verifierReady && meshBox != null && probe.bgr != null) {
                    anatomyVerifier!!.verifyFaceMesh(
                        bgr = probe.bgr,
                        width = probe.width,
                        height = probe.height,
                        faceBox = meshBox
                    )
                } else {
                    NO_MESH
                }

                val yunetScore = probe.primaryFace?.score ?: 0f
                val fused = if (unanimousFastPath) {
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

                val effectiveDet = probe.primaryFace ?: probe.blazeBox
                val effectiveRollEval = probe.rollEval ?: probe.blazeBox?.let { bBox ->
                    CoordinateMapper.evaluateFaceRoll(
                        detection = bBox,
                        confirmMaxRollDeg = request.settings.rollConfirmMaxDeg,
                        deadzoneMaxRollDeg = request.settings.rollDeadzoneMaxDeg,
                        partialFaceMode = partialFaceExpand
                    ).takeIf { it.verdict != RollVerdict.REJECTED_GEOMETRY }
                }

                FourWayCandidate(
                    scoreCard = scoreCard,
                    detection = effectiveDet,
                    rollEvaluation = effectiveRollEval,
                    anatomy = meshRes.anatomy,
                    rotatedWidth = probe.width,
                    rotatedHeight = probe.height
                )
            }

            val isDark = meanLuma < LOW_LIGHT_LUMA_THRESHOLD
            val (winner, outcome) = CoordinateMapper.arbitrateFourWay(
                candidates = candidates,
                currentOrientation = request.currentOrientation,
                allowReversePortrait = allow180,
                isDarkFrame = isDark,
                hasAnatomyVerifier = verifierReady,
                partialFaceMode = partialFaceExpand,
                confirmMaxRollDeg = request.settings.rollConfirmMaxDeg,
                deadzoneMaxRollDeg = request.settings.rollDeadzoneMaxDeg
            )

            val displayProbe = if (request.includeDebugImage) {
                val chosenOri = winner?.scoreCard?.orientation
                    ?: candidates.maxByOrNull { it.scoreCard.fusedScore }?.scoreCard?.orientation
                    ?: request.currentOrientation
                perOrientation[chosenOri]
            } else {
                null
            }

            for (probe in perOrientation.values) {
                if (probe !== displayProbe) images.discard(probe.bgr)
            }
            return PassEvaluation(
                meanLuma = meanLuma,
                isDark = isDark,
                outcome = outcome,
                scoreCards = candidates.map { it.scoreCard }.sortedBy { it.orientation.degrees },
                debugBgr = displayProbe?.bgr,
                debugWidth = displayProbe?.width ?: 0,
                debugHeight = displayProbe?.height ?: 0
            )
        }

        // Pass 1: Standard fast 4-way multi-model evaluation (0 extra overhead on normal full faces)
        var eval = evaluatePass(enhanceLowLight = false, partialFaceExpand = false)
        var usedBoost = false
        var usedPartial = false
        val isPitchBlack = eval.meanLuma < PITCH_BLACK_LUMA_THRESHOLD

        // Pass 2: Adaptive dim-bedroom boost on full frame when Pass 1 was uncertain and scene is dim
        // Skip in pitch-black / covered-lens frames (< 3.5 luma) where amplifying sensor noise wastes CPU.
        if (!isPitchBlack &&
            (eval.outcome is ProbeOutcome.NoFaceFound || eval.outcome is ProbeOutcome.Ambiguous180) &&
            request.settings.lowLightBoostEnabled &&
            eval.isDark
        ) {
            usedBoost = true
            val boosted = evaluatePass(enhanceLowLight = true, partialFaceExpand = false)
            if (boosted.outcome is ProbeOutcome.FaceMatched ||
                boosted.outcome is ProbeOutcome.InRollDeadzone ||
                boosted.outcome is ProbeOutcome.DisallowedOrientation ||
                eval.outcome is ProbeOutcome.NoFaceFound
            ) {
                images.discard(eval.debugBgr)
                eval = boosted
            } else {
                images.discard(boosted.debugBgr)
            }
        }

        // Pass 3: Partial-face / half-face / edge-cropped / close-up edge-completion recovery:
        // Horizontal mirror reflection (+38% L/R, strictly preserving upright vertical polarity!) +
        // dark vertical canvas padding (+30% T/B for forehead+eyes / eyes+nose / nose+mouth crops).
        if (!isPitchBlack &&
            (eval.outcome is ProbeOutcome.NoFaceFound || eval.outcome is ProbeOutcome.Ambiguous180)
        ) {
            val needPartialBoost = request.settings.lowLightBoostEnabled && (eval.isDark || eval.meanLuma < 85f)
            val partialEval = evaluatePass(
                enhanceLowLight = needPartialBoost,
                partialFaceExpand = true
            )
            if (partialEval.outcome is ProbeOutcome.FaceMatched ||
                partialEval.outcome is ProbeOutcome.InRollDeadzone ||
                partialEval.outcome is ProbeOutcome.DisallowedOrientation
            ) {
                images.discard(eval.debugBgr)
                eval = partialEval
                usedPartial = true
                if (needPartialBoost) usedBoost = true
            } else {
                images.discard(partialEval.debugBgr)
            }
        }

        context.ensureActive()
        val preview = eval.debugBgr?.let { images.renderPreview(it, eval.debugWidth, eval.debugHeight) }
        val inferMs = SystemClock.elapsedRealtime() - inferStartMs
        return ProbeExecutionResult(
            sensorOrientationDeg = frame.sensorOrientationDeg,
            captureMs = frame.captureDurationMs,
            inferMs = inferMs,
            totalPasses = totalPasses,
            meanLuma = eval.meanLuma,
            usedLowLightBoost = usedBoost,
            usedPartialFaceExpansion = usedPartial,
            outcome = eval.outcome,
            cameraId = frame.cameraId,
            displayProfile = displayProfile,
            orientationScores = eval.scoreCards,
            debugRgbaBytes = preview,
            debugWidth = eval.debugWidth,
            debugHeight = eval.debugHeight
        )
    }

    private data class RawOrientationProbe(
        val orientation: ScreenOrientation,
        val cwRotateDeg: Int,
        val width: Int,
        val height: Int,
        val bgr: ByteArray?,
        val primaryFace: FaceDetection?,
        val rollEval: FaceRollEvaluation?,
        val blazeScore: Float,
        val blazeBox: FaceDetection?
    )

    private data class PassEvaluation(
        val meanLuma: Float,
        val isDark: Boolean,
        val outcome: ProbeOutcome,
        val scoreCards: List<OrientationScoreCard>,
        val debugBgr: ByteArray?,
        val debugWidth: Int,
        val debugHeight: Int
    )

    companion object {
        const val LOW_LIGHT_LUMA_THRESHOLD = 55f
        // Only short-circuit truly pitch-black/covered lenses (< 1.2/255 mean luma);
        // ultra-dim OLED bedrooms (mean luma ~2-6) still run full Pass 2/3 recovery.
        const val PITCH_BLACK_LUMA_THRESHOLD = 1.2f
        private val NO_MESH = MeshVerificationResult(-50f, 0f, false, null, null)
    }
}

/** Pin a probe to its original panel. Revocation cancels the probe without a fallback decision. */
internal suspend inline fun requireProbeDisplay(
    reason: TriggerReason,
    target: DisplayFoldProfile?,
    readDisplay: () -> DisplayFoldProfile,
    canProbeDisplay: (DisplayFoldProfile) -> Boolean
): DisplayFoldProfile {
    currentCoroutineContext().ensureActive()
    val live = readDisplay()
    if ((target != null && live != target) ||
        (reason != TriggerReason.MANUAL_DEBUG && !canProbeDisplay(live))
    ) throw CancellationException("Probe display or foreground rule changed")
    return live
}

/** Own all BGR frames and RGBA previews until the selected debug preview is handed over to the state machine. */
internal class ProbeImages : AutoCloseable {
    private val owned = mutableSetOf<ByteArray>()

    fun track(bytes: ByteArray?) {
        if (bytes != null) owned.add(bytes)
    }

    fun discard(bytes: ByteArray?) {
        if (bytes != null && owned.remove(bytes)) bytes.fill(0)
    }

    /** Only a requested diagnostic preview needs the Android bitmap channel order and alpha. */
    fun renderPreview(bgr: ByteArray, width: Int, height: Int): ByteArray {
        val pixels = width.toLong() * height
        require(width > 0 && height > 0 && pixels <= Int.MAX_VALUE / 4 && pixels * 3 == bgr.size.toLong())
        val rgba = ByteArray(pixels.toInt() * 4)
        track(rgba)
        var src = 0
        var dst = 0
        while (src < bgr.size) {
            rgba[dst++] = bgr[src + 2]
            rgba[dst++] = bgr[src + 1]
            rgba[dst++] = bgr[src]
            rgba[dst++] = 0xff.toByte()
            src += 3
        }
        discard(bgr)
        return rgba
    }

    fun transfer(preview: ByteArray?) {
        if (preview != null) owned.remove(preview)
    }

    override fun close() {
        for (bytes in owned) bytes.fill(0)
        owned.clear()
    }
}
