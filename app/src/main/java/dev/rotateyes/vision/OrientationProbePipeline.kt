// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision

import android.os.SystemClock
import dev.rotateyes.camera.CameraAvailabilityTracker
import dev.rotateyes.camera.CapturedYuvFrame
import dev.rotateyes.camera.OneShotCameraCapture
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.fsm.ProbeExecutionResult
import dev.rotateyes.core.fsm.ProbeExecutor
import dev.rotateyes.core.fsm.ProbeRequest
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.math.FaceRollEvaluation
import dev.rotateyes.core.math.FourWayCandidate
import dev.rotateyes.core.math.RollVerdict
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.FrontCameraInfo
import dev.rotateyes.core.model.OrientationScoreCard
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.TriggerReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Ultra-strict opposite-pair dual-model shortcut predicate:
 * Allows skipping the 2 perpendicular orientations (and 478-pt FaceMesh) ONLY when the first
 * candidate orientation has high-confidence, well-centered, tightly-aligned dual-model consensus
 * in good lighting AND its 180° opposite has zero face / low BlazeFace score.
 */
internal fun canShortCircuitOppositePair(
    orientation: ScreenOrientation,
    primaryFace: FaceDetection?,
    rollEval: FaceRollEvaluation?,
    imageWidth: Int,
    blazeScore: Float,
    oppositeFace: FaceDetection?,
    oppositeBlazeScore: Float,
    isDarkFrame: Boolean,
    allowReversePortrait: Boolean
): Boolean {
    if (isDarkFrame) return false
    if (primaryFace == null || primaryFace.score < 0.85f) return false
    if (rollEval == null || rollEval.verdict != RollVerdict.CONFIRMED_UPRIGHT) return false
    if (abs(rollEval.residualRollDeg) > 18f) return false
    if (blazeScore < 0.78f) return false
    if (oppositeFace != null || oppositeBlazeScore >= 0.30f) return false
    if (imageWidth <= 0 || primaryFace.width < imageWidth * 0.14f) return false
    if (!allowReversePortrait && orientation == ScreenOrientation.REVERSE_PORTRAIT) return false
    return true
}

/**
 * V0.4.0 Foldable-Aware 3-Model Anti-180° Visual Probe Pipeline:
 * 1. Detects current display profile (unfolded inner screen vs outer/slab) and ranks available
 *    front cameras; automatically falls back to a secondary front camera on foldables if the first
 *    camera fails to open or sees no face, and caches the winning camera per display profile.
 * 2. One-shot Camera2 low-res YUV capture overlapped with cold model init -> async serialized
 *    camera close off the inference critical path.
 * 3. Ultra-strict opposite-pair dual-model fast-path on unambiguous upright faces, falling through
 *    seamlessly to exhaustive 4-way scan (0°, 90°, 180°, 270°) with ncnn YuNet + BlazeFace + 478-pt FaceMesh.
 * 4. Dynamic dim-light weight redistribution so low-screen-brightness bedrooms remain accurate
 *    even when BlazeFace is dark-blind, plus Pass-2 Native Gamma boost when luma < 55.
 */
class OrientationProbePipeline private constructor(
    private val captureFrame: suspend (cameraId: String, displayProfile: DisplayFoldProfile, onCameraClosed: () -> Unit) -> CapturedYuvFrame,
    private val currentDisplayProfile: () -> DisplayFoldProfile,
    private val currentDisplayGeometry: () -> DisplayGeometry,
    private val getRankedFrontCameras: (AppSettings, DisplayFoldProfile) -> List<FrontCameraInfo>,
    private val isLearnedWinner: (DisplayFoldProfile, String) -> Boolean,
    private val recordCameraSuccess: (DisplayFoldProfile, String) -> Unit,
    private val markSelfCaptureStarted: () -> Unit,
    private val markSelfCaptureEnded: () -> Unit,
    private val detector: FaceOrientationDetector,
    private val anatomyVerifier: AnatomicalOrientationVerifier?,
    private val canProbeDisplay: (DisplayFoldProfile) -> Boolean,
    private val ioDispatcher: CoroutineDispatcher,
    private val inferDispatcher: CoroutineDispatcher,
    private val elapsedRealtimeMs: () -> Long
) : ProbeExecutor {

    constructor(
        cameraCapture: OneShotCameraCapture,
        cameraTracker: CameraAvailabilityTracker,
        detector: FaceOrientationDetector,
        anatomyVerifier: AnatomicalOrientationVerifier? = null,
        canProbeDisplay: (DisplayFoldProfile) -> Boolean = { true }
    ) : this(
        captureFrame = { camId, profile, onClosed ->
            cameraCapture.captureSingleFrame(
                targetCameraId = camId,
                displayProfile = profile,
                onCameraClosed = onClosed
            )
        },
        currentDisplayProfile = cameraTracker::currentDisplayProfile,
        currentDisplayGeometry = cameraTracker::currentDisplayGeometry,
        getRankedFrontCameras = cameraTracker::getRankedFrontCameras,
        isLearnedWinner = cameraTracker::isLearnedWinner,
        recordCameraSuccess = cameraTracker::recordCameraSuccess,
        markSelfCaptureStarted = cameraTracker::markSelfCaptureStarted,
        markSelfCaptureEnded = cameraTracker::markSelfCaptureEnded,
        detector = detector,
        anatomyVerifier = anatomyVerifier,
        canProbeDisplay = canProbeDisplay,
        ioDispatcher = Dispatchers.IO,
        inferDispatcher = Dispatchers.Default,
        elapsedRealtimeMs = SystemClock::elapsedRealtime
    )

    private val engineLifecycleMutex = Mutex()
    private val activeProbes = AtomicInteger(0)

    fun isProbing(): Boolean = activeProbes.get() > 0

    /**
     * Releases offline vision engines only when no probe is in flight and [shouldSkip] is false.
     * Serialized via [engineLifecycleMutex] against [execute] acquisition so `close()` can never
     * tear down a native handle underneath a concurrently starting probe.
     */
    suspend fun releaseIdleEnginesIfInactive(shouldSkip: () -> Boolean = { false }) {
        engineLifecycleMutex.withLock {
            if (activeProbes.get() > 0 || shouldSkip()) return
            runCatching { detector.close() }
            runCatching { anatomyVerifier?.close() }
        }
    }

    private suspend fun authorizedDisplay(reason: TriggerReason, target: DisplayFoldProfile? = null) =
        requireProbeDisplay(reason, target, currentDisplayProfile, canProbeDisplay)

    override suspend fun execute(request: ProbeRequest): ProbeExecutionResult {
        engineLifecycleMutex.withLock {
            activeProbes.incrementAndGet()
        }
        return try {
            ProbeImages().use { images ->
                val target = authorizedDisplay(request.reason)
                val result = runProbe(request, images, target)
                // A panel swap or rule change during inference invalidates even a successful match.
                authorizedDisplay(request.reason, target)
                if (result.outcome.sawDefiniteFace()) recordCameraSuccess(target, result.cameraId)
                images.transfer(result.debugRgbaBytes)
                result
            }
        } finally {
            withContext(NonCancellable) {
                engineLifecycleMutex.withLock {
                    activeProbes.decrementAndGet()
                }
            }
        }
    }

    private fun ProbeOutcome.sawDefiniteFace(): Boolean = this is ProbeOutcome.FaceMatched ||
        this is ProbeOutcome.InRollDeadzone || this is ProbeOutcome.DisallowedOrientation

    private suspend fun runProbe(
        request: ProbeRequest,
        images: ProbeImages,
        displayProfile: DisplayFoldProfile
    ): ProbeExecutionResult {
        val rankedCameras = withContext(ioDispatcher) {
            getRankedFrontCameras(request.settings, displayProfile)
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

        return coroutineScope {
            authorizedDisplay(request.reason, displayProfile)

            // Overlap cold model initialization (ncnn YuNet + LiteRT BlazeFace/FaceMesh) with Camera2 open/AE.
            val detInit: Deferred<Boolean>? = if (!detector.isInitialized()) {
                async(ioDispatcher) {
                    try {
                        detector.initialize()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        false
                    }
                }
            } else {
                null
            }
            val verInit: Deferred<Boolean>? = if (anatomyVerifier != null && !anatomyVerifier.isInitialized()) {
                async(ioDispatcher) {
                    try {
                        anatomyVerifier.initialize()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        false
                    }
                }
            } else {
                null
            }

            var firstResult: ProbeExecutionResult? = null
            var lastError: Throwable? = null

            for (camIdx in 0 until maxCamerasToTry) {
                val cam = rankedCameras[camIdx]
                val wasLearnedBefore = isLearnedWinner(displayProfile, cam.id)

                // Ranking and the first camera can both suspend. Recheck before *each*
                // attempt, outside the camera error handler so denial never triggers a retry.
                authorizedDisplay(request.reason, displayProfile)

                val endedMarked = AtomicBoolean(false)
                val markEndedOnce = {
                    if (endedMarked.compareAndSet(false, true)) {
                        markSelfCaptureEnded()
                    }
                }
                var captureSucceeded = false
                val frame = try {
                    markSelfCaptureStarted()
                    captureFrame(cam.id, displayProfile, markEndedOnce).also { captureSucceeded = true }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastError = t
                    continue
                } finally {
                    if (!captureSucceeded) {
                        markEndedOnce()
                    }
                }

                val result = try {
                    val detOk = detInit?.await() ?: detector.isInitialized()
                    if (!detOk) {
                        verInit?.cancel()
                        return@coroutineScope ProbeExecutionResult(
                            sensorOrientationDeg = -1,
                            captureMs = 0L,
                            inferMs = 0L,
                            totalPasses = 0,
                            meanLuma = 0f,
                            usedLowLightBoost = false,
                            displayProfile = displayProfile,
                            outcome = ProbeOutcome.Failed("离线视觉模型初始化失败")
                        )
                    }
                    val verifierReady = verInit?.await() ?: (anatomyVerifier?.isInitialized() == true)

                    withContext(inferDispatcher) {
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

                if (result.outcome.sawDefiniteFace()) return@coroutineScope result

                if (firstResult == null) {
                    firstResult = result
                }

                // Decide whether to try a secondary front camera (foldable inner vs outer auto-discovery):
                // Skip secondary camera if this camera was already verified for this fold profile and
                // opened cleanly (except on explicit MANUAL_DEBUG so user can always auto-discover).
                val shouldTryNext = (camIdx + 1 < maxCamerasToTry) &&
                    (!wasLearnedBefore || request.reason == TriggerReason.MANUAL_DEBUG)
                if (!shouldTryNext) {
                    return@coroutineScope result
                }
            }

            detInit?.cancel()
            verInit?.cancel()
            firstResult ?: ProbeExecutionResult(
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
    }

    private suspend fun evaluateCapturedFrame(
        frame: CapturedYuvFrame,
        request: ProbeRequest,
        verifierReady: Boolean,
        displayProfile: DisplayFoldProfile,
        images: ProbeImages
    ): ProbeExecutionResult {
        val context = currentCoroutineContext()
        val display = currentDisplayGeometry()
        if (display.foldProfile != displayProfile) throw CancellationException("Display changed during capture")
        val allow180 = display.shouldAllowRotation180(request.settings.allowReversePortrait)
        val inferStartMs = elapsedRealtimeMs()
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
            val blazeEvaluated = HashSet<ScreenOrientation>(4)
            var meanLuma = 0f

            fun scanOrientation(orientation: ScreenOrientation): RawOrientationProbe {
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

                return RawOrientationProbe(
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

            fun runBlazeIfNeeded(ori: ScreenOrientation) {
                if (!blazeEvaluated.add(ori)) return
                context.ensureActive()
                val probe = perOrientation[ori] ?: return
                val bgr = probe.bgr ?: return
                val blazeRes = anatomyVerifier!!.detectBlazeFace(bgr, probe.width, probe.height)
                perOrientation[ori] = probe.copy(
                    blazeScore = blazeRes.score,
                    blazeBox = blazeRes.detection
                )
            }

            // Ultra-strict opposite-pair dual-model fast-path (ori0 + ori0.opposite()):
            // On a bright, high-confidence, tightly-aligned face at orientations[0] with a clean
            // 180° opposite, skip the 2 perpendicular YuNet scans and FaceMesh (~50% faster).
            if (!request.includeDebugImage &&
                !partialFaceExpand &&
                !enhanceLowLight &&
                verifierReady &&
                orientations.size == 4
            ) {
                val ori0 = orientations[0]
                val opp0 = ori0.opposite()
                val raw0 = scanOrientation(ori0)
                perOrientation[ori0] = raw0
                val ori0PreCheckOk = meanLuma >= LOW_LIGHT_LUMA_THRESHOLD &&
                    raw0.primaryFace != null &&
                    raw0.primaryFace.score >= 0.85f &&
                    raw0.rollEval != null &&
                    raw0.rollEval.verdict == RollVerdict.CONFIRMED_UPRIGHT &&
                    abs(raw0.rollEval.residualRollDeg) <= 18f &&
                    raw0.width > 0 &&
                    raw0.primaryFace.width >= raw0.width * 0.14f &&
                    (allow180 || ori0 != ScreenOrientation.REVERSE_PORTRAIT)

                if (ori0PreCheckOk) {
                    val rawOpp = scanOrientation(opp0)
                    perOrientation[opp0] = rawOpp
                    if (rawOpp.primaryFace == null && meanLuma >= LOW_LIGHT_LUMA_THRESHOLD) {
                        runBlazeIfNeeded(ori0)
                        runBlazeIfNeeded(opp0)
                        val p0 = perOrientation.getValue(ori0)
                        val pOpp = perOrientation.getValue(opp0)
                        if (canShortCircuitOppositePair(
                                orientation = ori0,
                                primaryFace = p0.primaryFace,
                                rollEval = p0.rollEval,
                                imageWidth = p0.width,
                                blazeScore = p0.blazeScore,
                                oppositeFace = pOpp.primaryFace,
                                oppositeBlazeScore = pOpp.blazeScore,
                                isDarkFrame = meanLuma < LOW_LIGHT_LUMA_THRESHOLD,
                                allowReversePortrait = allow180
                            )
                        ) {
                            val face0 = p0.primaryFace!!
                            val roll0 = p0.rollEval!!
                            val fused0 = (0.55f * face0.score + 0.45f * p0.blazeScore).coerceIn(0f, 1f)
                            val fusedOpp = (0.45f * pOpp.blazeScore).coerceIn(0f, 1f)
                            val marginVsOpposite = (fused0 - fusedOpp).coerceAtLeast(0f)
                            val scoreCards = orientations.map { ori ->
                                when (ori) {
                                    ori0 -> OrientationScoreCard(
                                        orientation = ori0,
                                        cwRotateDeg = p0.cwRotateDeg,
                                        yunetScore = face0.score,
                                        blazeScore = p0.blazeScore,
                                        meshLogit = NO_MESH.faceFlagLogit,
                                        meshProb = NO_MESH.faceFlagProb,
                                        fusedScore = fused0,
                                        rollDeg = roll0.residualRollDeg,
                                        anatomyOrderValid = false
                                    )
                                    opp0 -> OrientationScoreCard(
                                        orientation = opp0,
                                        cwRotateDeg = pOpp.cwRotateDeg,
                                        yunetScore = 0f,
                                        blazeScore = pOpp.blazeScore,
                                        meshLogit = NO_MESH.faceFlagLogit,
                                        meshProb = NO_MESH.faceFlagProb,
                                        fusedScore = fusedOpp,
                                        rollDeg = null,
                                        anatomyOrderValid = false
                                    )
                                    else -> OrientationScoreCard(
                                        orientation = ori,
                                        cwRotateDeg = CoordinateMapper.frontCameraCwRotationDeg(
                                            sensorOrientationDeg = frame.sensorOrientationDeg,
                                            candidateDisplayOrientation = ori
                                        ),
                                        yunetScore = 0f,
                                        blazeScore = 0f,
                                        meshLogit = NO_MESH.faceFlagLogit,
                                        meshProb = NO_MESH.faceFlagProb,
                                        fusedScore = 0f,
                                        rollDeg = null,
                                        anatomyOrderValid = false
                                    )
                                }
                            }.sortedBy { it.orientation.degrees }

                            images.discard(p0.bgr)
                            images.discard(pOpp.bgr)
                            return PassEvaluation(
                                meanLuma = meanLuma,
                                isDark = false,
                                outcome = ProbeOutcome.FaceMatched(
                                    orientation = ori0,
                                    detection = face0,
                                    residualRollDeg = roll0.residualRollDeg,
                                    probePassIndex = 0,
                                    rotatedWidth = p0.width,
                                    rotatedHeight = p0.height,
                                    cwRotateDeg = p0.cwRotateDeg,
                                    fusedScore = fused0,
                                    marginVsOpposite = marginVsOpposite,
                                    anatomy = null,
                                    usedPartialFaceExpansion = false
                                ),
                                scoreCards = scoreCards,
                                debugBgr = null,
                                debugWidth = 0,
                                debugHeight = 0
                            )
                        }
                    }
                }
            }

            // Step A: Ultra-fast ncnn FP16 YuNet scan for any orientations not yet evaluated
            for (orientation in orientations) {
                if (perOrientation.containsKey(orientation)) continue
                perOrientation[orientation] = scanOrientation(orientation)
            }

            // Step B: Keep the original orientation order, including opposite-pair verification.
            if (verifierReady) {
                val blazeTargets: Collection<ScreenOrientation> = if (request.includeDebugImage || partialFaceExpand) {
                    orientations
                } else {
                    buildSet<ScreenOrientation> {
                        for (ori in orientations) {
                            val probe = perOrientation[ori] ?: continue
                            if (probe.primaryFace == null) continue
                            add(ori)
                            add(ori.opposite())
                        }
                    }.ifEmpty { orientations }
                }
                for (ori in blazeTargets) {
                    runBlazeIfNeeded(ori)
                }
            }

            val isDark = meanLuma < LOW_LIGHT_LUMA_THRESHOLD
            val maxBlazeScore = perOrientation.values.maxOfOrNull { it.blazeScore } ?: 0f
            val blazeActive = maxBlazeScore >= 0.35f

            // Step C: Smart-gated 478-pt FaceMesh (256x256):
            // Feeds YuNet box when available, OR BlazeFace decoded box when YuNet missed a partial face!
            val topYunetProbe = perOrientation.values
                .filter { it.primaryFace != null }
                .maxByOrNull { it.primaryFace!!.score }
            val singleYunetDetection = topYunetProbe != null &&
                perOrientation.values.count { it.primaryFace != null } == 1
            val perpendicularBlazeClean = topYunetProbe != null &&
                perOrientation.values.all { probe ->
                    probe.orientation == topYunetProbe.orientation ||
                        probe.orientation == topYunetProbe.orientation.opposite() ||
                        probe.blazeScore < 0.30f
                }
            val unanimousFastPath = !request.includeDebugImage &&
                !partialFaceExpand &&
                !isDark &&
                verifierReady &&
                singleYunetDetection &&
                perpendicularBlazeClean &&
                canShortCircuitOppositePair(
                    orientation = topYunetProbe.orientation,
                    primaryFace = topYunetProbe.primaryFace,
                    rollEval = topYunetProbe.rollEval,
                    imageWidth = topYunetProbe.width,
                    blazeScore = topYunetProbe.blazeScore,
                    oppositeFace = perOrientation[topYunetProbe.orientation.opposite()]?.primaryFace,
                    oppositeBlazeScore = perOrientation[topYunetProbe.orientation.opposite()]?.blazeScore ?: 0f,
                    isDarkFrame = false,
                    allowReversePortrait = allow180
                )

            val meshBoxes = HashMap<ScreenOrientation, FaceDetection>()
            if (verifierReady && !unanimousFastPath) {
                for (ori in orientations) {
                    val probe = perOrientation.getValue(ori)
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

        // Pass 1: Standard fast multi-model evaluation (opposite-pair fast-path or 4-way arbitration)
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
        val inferMs = elapsedRealtimeMs() - inferStartMs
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

        internal fun createForTest(
            captureFrame: suspend (cameraId: String, onCameraClosed: () -> Unit) -> CapturedYuvFrame,
            detector: FaceOrientationDetector,
            anatomyVerifier: AnatomicalOrientationVerifier? = null,
            displayGeometry: () -> DisplayGeometry = {
                DisplayGeometry.fromMetrics(1080, 2400, 3f, ScreenOrientation.PORTRAIT.surfaceRotation)
            },
            rankedFrontCameras: (AppSettings, DisplayFoldProfile) -> List<FrontCameraInfo> = { _, _ ->
                listOf(FrontCameraInfo(id = "1", sensorOrientationDeg = 270, isAvailable = true))
            },
            isLearnedWinner: (DisplayFoldProfile, String) -> Boolean = { _, _ -> false },
            recordCameraSuccess: (DisplayFoldProfile, String) -> Unit = { _, _ -> },
            markSelfCaptureStarted: () -> Unit = {},
            markSelfCaptureEnded: () -> Unit = {},
            canProbeDisplay: (DisplayFoldProfile) -> Boolean = { true },
            ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
            inferDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
            elapsedRealtimeMs: () -> Long = { 0L }
        ): OrientationProbePipeline = OrientationProbePipeline(
            captureFrame = { camId, _, onClosed -> captureFrame(camId, onClosed) },
            currentDisplayProfile = { displayGeometry().foldProfile },
            currentDisplayGeometry = displayGeometry,
            getRankedFrontCameras = rankedFrontCameras,
            isLearnedWinner = isLearnedWinner,
            recordCameraSuccess = recordCameraSuccess,
            markSelfCaptureStarted = markSelfCaptureStarted,
            markSelfCaptureEnded = markSelfCaptureEnded,
            detector = detector,
            anatomyVerifier = anatomyVerifier,
            canProbeDisplay = canProbeDisplay,
            ioDispatcher = ioDispatcher,
            inferDispatcher = inferDispatcher,
            elapsedRealtimeMs = elapsedRealtimeMs
        )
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
