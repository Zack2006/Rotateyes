// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision

import android.os.SystemClock
import dev.rotateyes.camera.CameraAvailabilityTracker
import dev.rotateyes.camera.CapturedYuvBurst
import dev.rotateyes.camera.CapturedYuvFrame
import dev.rotateyes.camera.OneShotCameraCapture
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.fsm.ProbeExecutionResult
import dev.rotateyes.core.fsm.ProbeExecutor
import dev.rotateyes.core.fsm.ProbeRequest
import dev.rotateyes.core.fsm.RescueInvalidated
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.math.FaceRollEvaluation
import dev.rotateyes.core.math.FourWayCandidate
import dev.rotateyes.core.math.RollVerdict
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.FrontCameraInfo
import dev.rotateyes.core.model.OrientationScoreCard
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.TriggerReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

// Candidate gate only. The pipeline also checks spatial agreement and both side views.
internal fun canShortCircuitOppositePair(
    orientation: ScreenOrientation,
    primaryFace: FaceDetection?,
    rollEval: FaceRollEvaluation?,
    imageWidth: Int,
    blazeScore: Float,
    oppositeFace: FaceDetection?,
    oppositeBlazeScore: Float,
    isDarkFrame: Boolean,
    allowReversePortrait: Boolean,
    isNaturalLandscape: Boolean = false,
    proposedGravity: ScreenOrientation? = null
): Boolean {
    if (isDarkFrame) return false
    if (primaryFace == null || primaryFace.score !in 0.85f..1f) return false
    if (rollEval == null || rollEval.verdict != RollVerdict.CONFIRMED_UPRIGHT) return false
    if (rollEval.residualRollDeg !in -18f..18f) return false
    if (blazeScore !in 0.78f..1f) return false
    if (oppositeFace != null || !isCleanBlazeScore(oppositeBlazeScore)) return false
    if (imageWidth <= 0 || !primaryFace.width.isFinite() || primaryFace.width < imageWidth * 0.14f) return false
    // Close-up selfies trigger strong multi-direction YuNet/BlazeFace canonical priors; require FaceMesh.
    if (primaryFace.width > imageWidth * 0.44f) return false
    // Never skip 478-pt FaceMesh when winning semantic upside-down portrait or contradicting gravity.
    val upsideDown = DisplayGeometry.upsideDownPortrait(isNaturalLandscape)
    if (orientation == upsideDown) return false
    if (proposedGravity != null && orientation != proposedGravity) return false
    return true
}

private fun isCleanBlazeScore(score: Float) = score >= 0f && score < 0.30f

private fun BlazeFaceDetection.isUsable(): Boolean {
    if (score !in 0f..1f) return false
    fun Point2D.valid() = x.isFinite() && y.isFinite()
    fun FaceDetection.validBox() = score in 0f..1f && centerX.isFinite() && centerY.isFinite() &&
        width > 0f && height > 0f &&
        rightEye.valid() && leftEye.valid() && nose.valid() &&
        rightMouth.valid() && leftMouth.valid()
    if (detection != null && !detection.validBox()) return false
    return detections.all { it.validBox() }
}

// Avoid treating two detections of different people or mismatched sub-patches as model agreement.
private fun boxesAgree(a: FaceDetection?, b: FaceDetection?): Boolean {
    if (a == null || b == null) return false
    val minW = minOf(a.width, b.width)
    val maxW = maxOf(a.width, b.width)
    val minH = minOf(a.height, b.height)
    val maxH = maxOf(a.height, b.height)
    if (minW <= 0f || minH <= 0f || maxW > minW * 2.2f || maxH > minH * 2.2f) return false
    val dx = abs((a.x + a.width * 0.5f) - (b.x + b.width * 0.5f))
    val dy = abs((a.y + a.height * 0.5f) - (b.y + b.height * 0.5f))
    return dx < minW * 0.5f && dy < minH * 0.5f
}

private fun boxesAndLandmarksAgree(a: FaceDetection?, b: FaceDetection?): Boolean {
    if (!boxesAgree(a, b)) return false
    val fa = a!!
    val fb = b!!
    val ref = minOf(fa.width, fb.width, fa.height, fb.height).coerceAtLeast(12f)
    val eyeMidAx = (fa.rightEye.x + fa.leftEye.x) * 0.5f
    val eyeMidAy = (fa.rightEye.y + fa.leftEye.y) * 0.5f
    val eyeMidBx = (fb.rightEye.x + fb.leftEye.x) * 0.5f
    val eyeMidBy = (fb.rightEye.y + fb.leftEye.y) * 0.5f
    val eyeDist = kotlin.math.hypot(eyeMidAx - eyeMidBx, eyeMidAy - eyeMidBy)
    val noseDist = kotlin.math.hypot(fa.nose.x - fb.nose.x, fa.nose.y - fb.nose.y)
    return eyeDist <= ref * 0.45f && noseDist <= ref * 0.45f
}

/**
 * Returns true iff downsampling `srcWidth x srcHeight` with `maxLongEdge` (matching native
 * `preprocessYuvToRotatedBgr`) has exact mirror-symmetric sampling indices on BOTH axes:
 * `p(i) + p(D - 1 - i) == S - 1` for every `i`. When true (e.g. 320x240->256x192, 320x240->320x320,
 * 640x480->256x192), rotating the first BGR buffer by {90, 180, 270} is bit-for-bit identical on
 * both Y and UV to running native YUV->BGR preprocessing separately for each orientation.
 */
internal fun canReuseRotatedBgr(srcWidth: Int, srcHeight: Int, maxLongEdge: Int): Boolean {
    if (srcWidth <= 0 || srcHeight <= 0) return false
    val longEdge = maxOf(srcWidth, srcHeight)
    var dstW = srcWidth
    var dstH = srcHeight
    if (maxLongEdge > 32 && longEdge > maxLongEdge) {
        val scale = maxLongEdge.toFloat() / longEdge.toFloat()
        dstW = maxOf(32, kotlin.math.round(srcWidth * scale).toInt() and 1.inv())
        dstH = maxOf(32, kotlin.math.round(srcHeight * scale).toInt() and 1.inv())
    }
    fun axisSymmetric(src: Int, dst: Int): Boolean {
        if (src == dst) return true
        val scale = src.toFloat() / dst.toFloat()
        val half = (dst + 1) / 2
        for (i in 0 until half) {
            val p = minOf(src - 1, ((i + 0.5f) * scale).toInt())
            val q = minOf(src - 1, (((dst - 1 - i) + 0.5f) * scale).toInt())
            if (p + q != src - 1) return false
        }
        return true
    }
    return axisSymmetric(srcWidth, dstW) && axisSymmetric(srcHeight, dstH)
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
 * 4. Fallback-only Dark Rescue layer sharing a single 850 ms budget: Stage 4A (in-memory 2-pass
 *    sliding box denoise + 10-bit shadow stretch / backlight-only restrained CLAHE, zero reopen)
 *    followed on strict dark-only fallback by Stage 4B (max-4-frame relaxed-FPS + EV burst fusion).
 */
class OrientationProbePipeline private constructor(
    private val captureFrame: suspend (
        cameraId: String,
        displayProfile: DisplayFoldProfile,
        preferLowLightExposure: Boolean,
        onOpened: ((Boolean) -> Unit)?,
        onCameraClosed: () -> Unit
    ) -> CapturedYuvFrame,
    private val captureDarkRescueBurst: (suspend (
        cameraId: String,
        displayProfile: DisplayFoldProfile,
        targetFrames: Int,
        maxFrames: Int,
        totalBudgetMs: Long,
        watchdogTimeoutMs: Long,
        baselineMeanLuma: Float,
        priorReleaseWaitMs: Long,
        onOpened: ((Boolean) -> Unit)?,
        onCameraClosed: () -> Unit
    ) -> CapturedYuvBurst)?,
    private val awaitRescueCamera: suspend (String, AppSettings) -> Boolean,
    private val currentDisplayGeometry: () -> DisplayGeometry?,
    private val getRankedFrontCameras: (AppSettings, DisplayFoldProfile) -> List<FrontCameraInfo>,
    private val isLearnedWinner: (DisplayFoldProfile, String) -> Boolean,
    private val recordCameraSuccess: (DisplayFoldProfile, String) -> Unit,
    private val beginCapture: (String) -> (() -> Unit),
    private val detector: FaceOrientationDetector,
    private val anatomyVerifier: AnatomicalOrientationVerifier?,
    private val canProbeDisplay: (DisplayGeometry) -> Boolean,
    private val canRunDiagnostic: () -> Boolean,
    private val ioDispatcher: CoroutineDispatcher,
    private val inferDispatcher: CoroutineDispatcher,
    private val performanceInferDispatcher: (() -> CoroutineDispatcher)?,
    private val elapsedRealtimeMs: () -> Long
) : ProbeExecutor {

    constructor(
        cameraCapture: OneShotCameraCapture,
        cameraTracker: CameraAvailabilityTracker,
        detector: FaceOrientationDetector,
        anatomyVerifier: AnatomicalOrientationVerifier? = null,
        canRunDiagnostic: () -> Boolean = { true },
        canProbeDisplay: (DisplayGeometry) -> Boolean = { true }
    ) : this(
        captureFrame = { camId, profile, preferLowLight, onOpened, onClosed ->
            cameraCapture.captureSingleFrame(
                targetCameraId = camId,
                displayProfile = profile,
                preferLowLightExposure = preferLowLight,
                onCameraOpened = onOpened,
                onCameraClosed = onClosed
            )
        },
        captureDarkRescueBurst = { camId, profile, targetFrames, maxFrames, totalBudgetMs, watchdogMs, baselineMeanLuma, priorReleaseWaitMs, onOpened, onClosed ->
            cameraCapture.captureDarkRescueBurst(
                targetCameraId = camId,
                displayProfile = profile,
                watchdogTimeoutMs = watchdogMs,
                targetFrames = targetFrames,
                maxFrames = maxFrames,
                totalBudgetMs = totalBudgetMs,
                baselineMeanLuma = baselineMeanLuma,
                priorReleaseWaitMs = priorReleaseWaitMs,
                onCameraOpened = onOpened,
                onCameraClosed = onClosed
            )
        },
        awaitRescueCamera = cameraTracker::awaitRescueCamera,
        currentDisplayGeometry = cameraTracker::currentDisplayGeometry,
        getRankedFrontCameras = cameraTracker::getRankedFrontCameras,
        isLearnedWinner = cameraTracker::isLearnedWinner,
        recordCameraSuccess = cameraTracker::recordCameraSuccess,
        beginCapture = cameraTracker::beginCapture,
        detector = detector,
        anatomyVerifier = anatomyVerifier,
        canProbeDisplay = canProbeDisplay,
        canRunDiagnostic = canRunDiagnostic,
        ioDispatcher = Dispatchers.IO,
        inferDispatcher = EFFICIENCY_INFER_DISPATCHER,
        performanceInferDispatcher = { PERFORMANCE_INFER_DISPATCHER },
        elapsedRealtimeMs = SystemClock::elapsedRealtime
    )

    private fun inferDispatcherFor(request: ProbeRequest): CoroutineDispatcher =
        if (request.settings.sensitivityProfile.preferPerformanceInferThread) {
            performanceInferDispatcher?.invoke() ?: inferDispatcher
        } else {
            inferDispatcher
        }

    private val engineLifecycleMutex = Mutex()
    private val activeProbes = AtomicInteger(0)
    // Protected by engineLifecycleMutex. Keep one live ownership check, never an Activity or a waiter.
    private var releaseOnIdle: (() -> Boolean)? = null

    fun isProbing(): Boolean = activeProbes.get() > 0

    /**
     * Memory hints are best effort. A service or diagnostic session ending can opt into one
     * deferred release while cancelled native work unwinds. Recheck ownership on the IO dispatcher
     * under the same lock as [execute] so a restarted service never loses a live model.
     */
    suspend fun releaseIdleEnginesIfInactive(
        deferIfBusy: Boolean = false,
        shouldSkip: () -> Boolean = { false }
    ) {
        if (!deferIfBusy && isProbing()) return
        withContext(ioDispatcher) {
            engineLifecycleMutex.withLock {
                if (shouldSkip()) return@withLock
                if (isProbing()) {
                    if (deferIfBusy) releaseOnIdle = shouldSkip
                    return@withLock
                }
                if (!detector.isInitialized() && anatomyVerifier?.isInitialized() != true) return@withLock
                runCatching { detector.close() }
                runCatching { anatomyVerifier?.close() }
            }
        }
    }

    private suspend fun authorizedDisplay(reason: TriggerReason, target: DisplayFoldProfile? = null): DisplayGeometry {
        val live = requireProbeDisplayGeometry(reason, target, currentDisplayGeometry, canProbeDisplay)
        // A manual diagnostic bypasses per-app rotation rules, never the lock screen.
        if (reason == TriggerReason.MANUAL_DEBUG && !canRunDiagnostic()) {
            throw CancellationException("Diagnostic is no longer visible")
        }
        return live
    }

    override suspend fun execute(request: ProbeRequest): ProbeExecutionResult {
        engineLifecycleMutex.withLock {
            activeProbes.incrementAndGet()
        }
        return try {
            ProbeImages().use { images ->
                val targetGeo = authorizedDisplay(request.reason)
                val target = targetGeo.foldProfile
                val result = runProbe(request, images, target)
                    .copy(isNaturalLandscape = targetGeo.isNaturalLandscape)
                // A panel swap or rule change during inference invalidates even a successful match.
                authorizedDisplay(request.reason, target)
                if (result.outcome.sawDefiniteFace()) recordCameraSuccess(target, result.cameraId)
                result.debugRgbaBytes?.let { request.onDebugPreviewCreated?.invoke(it) }
                images.transfer(result.debugRgbaBytes)
                result
            }
        } finally {
            withContext(NonCancellable) {
                val pending = engineLifecycleMutex.withLock {
                    if (activeProbes.decrementAndGet() == 0) {
                        releaseOnIdle.also { releaseOnIdle = null }
                    } else null
                }
                if (pending != null) {
                    releaseIdleEnginesIfInactive(deferIfBusy = true, shouldSkip = pending)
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
            val coldDetector = !detector.isInitialized()
            val coldVerifier = anatomyVerifier != null && !anatomyVerifier.isInitialized()
            // With warm engines there is no setup between ranking and the
            // per-lens authorization below. Avoid duplicate system queries.
            if (coldDetector || coldVerifier) authorizedDisplay(request.reason, displayProfile)

            // Overlap cold model initialization (ncnn YuNet + LiteRT BlazeFace/FaceMesh) with Camera2 open/AE.
            val detInit: Deferred<Boolean>? = if (coldDetector) {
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
            val verInit: Deferred<Boolean>? = if (anatomyVerifier != null && coldVerifier) {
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
            var firstCoveredCamera = false
            var lastError: Throwable? = null
            var lastVerifierReady = anatomyVerifier?.isInitialized() == true

            for (camIdx in 0 until maxCamerasToTry) {
                val cam = rankedCameras[camIdx]
                val wasLearnedBefore = isLearnedWinner(displayProfile, cam.id)

                // Ranking and the first camera can both suspend. Recheck before *each*
                // attempt, outside the camera error handler so denial never triggers a retry.
                authorizedDisplay(request.reason, displayProfile)

                val markEndedOnce = beginCapture(cam.id)
                var captureSucceeded = false
                val frame = try {
                    captureFrame(cam.id, displayProfile, request.preferLowLightExposure, request.onCameraOpened, markEndedOnce)
                        .also { captureSucceeded = true }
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

                var currentBlackPedestal = false
                var cachedBlackPedestal: Boolean? = null
                val checkBlackPedestal: () -> Boolean = {
                    cachedBlackPedestal ?: frame.isBlackPedestal().also { cachedBlackPedestal = it }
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
                    lastVerifierReady = verifierReady

                    withContext(inferDispatcherFor(request)) {
                        try {
                            evaluateCapturedFrame(
                                frame = frame,
                                request = request,
                                verifierReady = verifierReady,
                                displayProfile = displayProfile,
                                images = images,
                                checkBlackPedestal = checkBlackPedestal
                            ).also { result ->
                                currentBlackPedestal = result.meanLuma == 16f &&
                                    !result.outcome.sawDefiniteFace() &&
                                    checkBlackPedestal()
                                val next = if (!currentBlackPedestal) {
                                    request.rescueCandidate(frame, result)
                                } else {
                                    null
                                }
                                if (next != null && next.preferredOver(images.pending)) {
                                    images.pending?.frame?.clear()
                                    images.pending = next
                                }
                            }
                        } finally {
                            if (verifierReady) anatomyVerifier?.clearFrameBuffers()
                        }
                    }
                } finally {
                    if (images.pending?.frame !== frame) frame.clear()
                }

                val currentCovered = result.meanLuma < PITCH_BLACK_LUMA_THRESHOLD || currentBlackPedestal
                val first = firstResult
                val definite = result.outcome.sawDefiniteFace()
                val selection = if (first == null) {
                    firstCoveredCamera = currentCovered
                    result
                } else {
                    // Keep the fallback, preview and rescue telemetry on the same lens.
                    val replaceCovered = firstCoveredCamera &&
                        !currentCovered && result.outcome !is ProbeOutcome.Failed
                    val useNext = definite || images.pending?.frame === frame || replaceCovered
                    if (useNext) firstCoveredCamera = currentCovered
                    val selected = if (useNext) result else first
                    images.discard(if (useNext) first.debugRgbaBytes else result.debugRgbaBytes)
                    selected.copy(
                        captureMs = first.captureMs + result.captureMs,
                        inferMs = first.inferMs + result.inferMs,
                        totalPasses = first.totalPasses + result.totalPasses
                    )
                }
                if (definite) return@coroutineScope selection
                firstResult = selection

                // Decide whether to try a secondary front camera (foldable inner vs outer auto-discovery):
                // Skip secondary camera if this camera was already verified for this fold profile and
                // opened cleanly (except on explicit MANUAL_DEBUG so user can always auto-discover).
                val shouldTryNext = (camIdx + 1 < maxCamerasToTry) &&
                    (!wasLearnedBefore || request.reason == TriggerReason.MANUAL_DEBUG)
                if (!shouldTryNext) {
                    break
                }
            }

            // Let a real match from either normal lens win before doing extra work.
            val candidate = firstResult
            val raw = images.pending
            if (candidate != null && raw != null) {
                return@coroutineScope rescueFallback(request, candidate, raw, lastVerifierReady, images)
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

    private enum class RescueEvalMode {
        FULL_AND_PARTIAL,
        FULL_ONLY,
        PARTIAL_ONLY,
        PARTIAL_BEFORE_BURST
    }

    /** Enhancement is optional. Only fresh, definite evidence can replace the ordinary decision. */
    private suspend fun rescueFallback(
        request: ProbeRequest,
        original: ProbeExecutionResult,
        source: RescueCandidate,
        verifierReady: Boolean,
        images: ProbeImages
    ): ProbeExecutionResult {
        val profile = original.displayProfile
        val sensitivityProfile = request.settings.sensitivityProfile
        val activeInferDispatcher = inferDispatcherFor(request)
        suspend fun current(): Boolean {
            authorizedDisplay(request.reason, profile)
            return request.isRescueCurrent?.invoke() != false
        }
        if (!current()) return original
        val attempt = RescueAttempt(elapsedRealtimeMs, sensitivityProfile.darkRescueBudgetMs)
        val raw = source.frame

        suspend fun fuse(frames: List<CapturedYuvFrame>): FusedDarkFrameResult? {
            // withContext can discard a successful JNI return if the caller was
            // cancelled during native work. Retain ownership across that handoff.
            var pending: FusedDarkFrameResult? = null
            try {
                withContext(activeInferDispatcher) {
                    attempt.checkBudget()
                    pending = detector.fuseAndRestoreDarkBurst(frames)
                }
                return pending.also { pending = null }
            } finally {
                pending?.frame?.clear()
            }
        }

        suspend fun evaluateRestored(
            fused: FusedDarkFrameResult,
            burst: Boolean,
            mode: RescueEvalMode
        ): ProbeExecutionResult = withContext(activeInferDispatcher) {
            try {
                currentCoroutineContext().ensureActive()
                attempt.checkBudget()
                evaluateCapturedFrame(
                    frame = fused.frame,
                    request = request,
                    verifierReady = verifierReady,
                    displayProfile = profile,
                    images = images,
                    rescue = attempt,
                    rawPhysicalMeanLuma = if (burst) fused.rawMeanLuma else source.meanLuma,
                    rescueEvalMode = mode
                )
            } finally {
                if (verifierReady) anatomyVerifier?.clearFrameBuffers()
            }
        }

        var invalidated = false
        val match = try {
            withTimeoutOrNull(attempt.remainingMs) {
                request.onRescueJob?.invoke(coroutineContext[Job])
                // If the native restore operation itself is unavailable, a second
                // exposure cannot reach the detector either.
                val singleFused = fuse(listOf(raw)) ?: return@withTimeoutOrNull null
                var singleCleared = false
                fun clearSingleFused() {
                    if (!singleCleared) {
                        singleCleared = true
                        singleFused.frame.clear()
                    }
                }
                try {
                    attempt.aligned = singleFused.alignedFrames
                    if (attempt.aligned == 0) return@withTimeoutOrNull null

                    val fullEval = evaluateRestored(singleFused, burst = false, mode = RescueEvalMode.FULL_ONLY)
                    if (fullEval.outcome.sawDefiniteFace()) return@withTimeoutOrNull fullEval
                    images.discard(fullEval.debugRgbaBytes)

                    val canPartial = fullEval.outcome is ProbeOutcome.NoFaceFound ||
                        fullEval.outcome is ProbeOutcome.Ambiguous180
                    val burstCapture = if (source.allowBurst) captureDarkRescueBurst else null
                    var deferredPartial = false
                    if (canPartial) {
                        // Run Stage 4A half-face right away whenever 4B is disallowed or the
                        // remaining budget can comfortably hold both 4A half-face and 4B.
                        // Only defer on slow devices where 4A half-face would crowd out 4B.
                        if (burstCapture == null || attempt.canFitHalfFaceBeforeBurst()) {
                            val partialEval = evaluateRestored(
                                singleFused,
                                burst = false,
                                mode = if (burstCapture == null) RescueEvalMode.PARTIAL_ONLY else RescueEvalMode.PARTIAL_BEFORE_BURST
                            )
                            if (partialEval.outcome.sawDefiniteFace()) return@withTimeoutOrNull partialEval
                            images.discard(partialEval.debugRgbaBytes)
                        } else {
                            deferredPartial = true
                        }
                    }

                    val reserve = attempt.inferenceReserveMs()
                    suspend fun runDeferredPartialIfPossible(): ProbeExecutionResult? {
                        if (!deferredPartial || attempt.remainingMs <= 0L || !current()) return null
                        // A failed open still leaves the original single frame usable.
                        // Do not start more model work in an exhausted capture window.
                        if (attempt.burstAttempted && attempt.remainingMs < reserve) return null
                        deferredPartial = false
                        val partialEval = evaluateRestored(
                            singleFused, burst = false, mode = RescueEvalMode.PARTIAL_BEFORE_BURST
                        )
                        if (partialEval.outcome.sawDefiniteFace()) return partialEval
                        images.discard(partialEval.debugRgbaBytes)
                        return null
                    }

                    if (burstCapture == null) return@withTimeoutOrNull null
                    if (!current()) return@withTimeoutOrNull null
                    if (attempt.remainingMs - reserve < MIN_BURST_BUDGET_MS) {
                        return@withTimeoutOrNull runDeferredPartialIfPossible()
                    }
                    val waitStart = elapsedRealtimeMs()
                    val available = try {
                        awaitRescueCamera(raw.cameraId, request.settings)
                    } finally {
                        attempt.captureMs = (elapsedRealtimeMs() - waitStart).coerceAtLeast(0L)
                    }
                    if (!current()) return@withTimeoutOrNull null
                    if (!available) return@withTimeoutOrNull runDeferredPartialIfPossible()
                    // Leave room for native fusion and arbitration. Camera acquisition
                    // cannot use the entire deadline, even on a slow device.
                    val remaining = attempt.remainingMs
                    if (remaining - reserve < MIN_BURST_BUDGET_MS) {
                        return@withTimeoutOrNull runDeferredPartialIfPossible()
                    }
                    if (!deferredPartial) clearSingleFused()
                    val priorReleaseWaitMs = attempt.captureMs
                    val started = elapsedRealtimeMs()
                    val onClosed = beginCapture(raw.cameraId)
                    var received = false
                    attempt.burstAttempted = true
                    attempt.aligned = 0
                    val targetFrames = sensitivityProfile.darkRescueBurstTargetFrames
                    val burst = try {
                        burstCapture.invoke(
                            raw.cameraId,
                            profile,
                            targetFrames,
                            targetFrames + 1,
                            remaining - reserve,
                            remaining,
                            source.baselineLuma,
                            priorReleaseWaitMs,
                            request.onCameraOpened,
                            onClosed
                        ).also { received = true }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    } finally {
                        if (!received) {
                            attempt.captureMs += elapsedRealtimeMs() - started
                            onClosed()
                        }
                    }
                    if (burst == null) return@withTimeoutOrNull runDeferredPartialIfPossible()
                    try {
                        attempt.captureMs += burst.captureDurationMs
                        attempt.exposureMs = burst.maxExposureTimeNs?.let { it / 1_000_000f }
                        attempt.iso = burst.maxIso
                        if (burst.abortedPitchBlack || burst.frames.isEmpty()) {
                            return@withTimeoutOrNull runDeferredPartialIfPossible()
                        }
                        if (!current()) return@withTimeoutOrNull null
                        val exposures = burst.frames.sameViewAs(raw)
                        if (exposures !== burst.frames) {
                            attempt.exposureMs = exposures.mapNotNull { it.exposureTimeNs }.maxOrNull()?.div(1_000_000f)
                            attempt.iso = exposures.mapNotNull { it.iso }.maxOrNull()
                            if (exposures.isEmpty()) return@withTimeoutOrNull runDeferredPartialIfPossible()
                        }
                        val burstFused = fuse(exposures)
                            ?: return@withTimeoutOrNull runDeferredPartialIfPossible()
                        try {
                            clearSingleFused()
                            attempt.aligned = burstFused.alignedFrames
                            val burstEval = evaluateRestored(
                                burstFused, burst = true, mode = RescueEvalMode.FULL_AND_PARTIAL
                            )
                            if (burstEval.outcome.sawDefiniteFace()) {
                                burstEval
                            } else {
                                images.discard(burstEval.debugRgbaBytes)
                                null
                            }
                        } finally {
                            burstFused.frame.clear()
                        }
                    } finally {
                        burst.clear()
                    }
                } finally {
                    clearSingleFused()
                }
            }
        } catch (_: RescueInvalidated) {
            // Never swallow cancellation of the enclosing probe (lock, fold, stop).
            currentCoroutineContext().ensureActive()
            invalidated = true
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Camera in use, unavailable enhancement or a cooperative deadline.
            null
        } finally {
            request.onRescueJob?.invoke(null)
        }
        val accepted = match?.takeIf { attempt.remainingMs > 0 && current() }
        return attempt.finish(original, accepted, cancelled = invalidated)
    }

    private suspend fun evaluateCapturedFrame(
        frame: CapturedYuvFrame,
        request: ProbeRequest,
        verifierReady: Boolean,
        displayProfile: DisplayFoldProfile,
        images: ProbeImages,
        rescue: RescueAttempt? = null,
        rawPhysicalMeanLuma: Float? = null,
        rescueEvalMode: RescueEvalMode = RescueEvalMode.FULL_AND_PARTIAL,
        checkBlackPedestal: () -> Boolean = { frame.isBlackPedestal() }
    ): ProbeExecutionResult {
        val context = currentCoroutineContext()
        val display = currentDisplayGeometry()
        if (display?.foldProfile != displayProfile) throw CancellationException("Display changed during capture")
        val inferStartMs = elapsedRealtimeMs()
        val orientations = CoordinateMapper.buildAllFourOrientations(
            proposedGravity = request.proposedGravityOrientation,
            currentOrientation = request.currentOrientation
        )

        var totalPasses = 0
        var blackPedestal = false

        fun evaluatePass(
            enhanceLowLight: Boolean,
            canvasExpandMode: CanvasExpandMode = CanvasExpandMode.NONE,
            preEnhancedRescue: Boolean = false,
            forceDarkFrame: Boolean = false
        ): PassEvaluation {
            val isPartialMode = canvasExpandMode != CanvasExpandMode.NONE
            val isMirroredCanvas = canvasExpandMode == CanvasExpandMode.MIRROR_SIDES
            val maxLongEdge = when (canvasExpandMode) {
                CanvasExpandMode.NONE -> request.settings.sensitivityProfile.yuNetFullFrameMaxLongEdge
                CanvasExpandMode.NEUTRAL_BORDER -> 224
                CanvasExpandMode.MIRROR_SIDES -> 176
            }
            val canReuseBgr = canvasExpandMode == CanvasExpandMode.NONE &&
                (!verifierReady || anatomyVerifier?.supportsRotatedViews == true) &&
                canReuseRotatedBgr(frame.width, frame.height, maxLongEdge)
            val perOrientation = LinkedHashMap<ScreenOrientation, RawOrientationProbe>(4)
            var baseProbe: RawOrientationProbe? = null
            var meanLuma = 0f

            fun scanOrientation(orientation: ScreenOrientation): RawOrientationProbe {
                context.ensureActive()
                rescue?.checkBudget()
                val cwRotate = CoordinateMapper.frontCameraCwRotationDeg(
                    sensorOrientationDeg = frame.sensorOrientationDeg,
                    candidateDisplayOrientation = orientation
                )
                val scoreThreshold = when {
                    canvasExpandMode == CanvasExpandMode.MIRROR_SIDES -> 0.34f
                    canvasExpandMode == CanvasExpandMode.NEUTRAL_BORDER -> 0.32f
                    preEnhancedRescue -> 0.38f
                    enhanceLowLight -> 0.40f
                    else -> 0.44f
                }

                val detections: List<FaceDetection>
                val rotWidth: Int
                val rotHeight: Int
                val bgr: ByteArray?
                val bgrSrcWidth: Int
                val bgrSrcHeight: Int
                val bgrRelCwDeg: Int

                val base = baseProbe
                val reusedDetections = if (canReuseBgr && base?.bgr != null) {
                    val relCw = ((cwRotate - base.cwRotateDeg) % 360 + 360) % 360
                    detector.detectFromBgrRotated(
                        bgr = base.bgr,
                        srcWidth = base.width,
                        srcHeight = base.height,
                        relCwRotateDeg = relCw,
                        scoreThreshold = scoreThreshold,
                        nmsThreshold = 0.30f
                    )?.let { relCw to it }
                } else {
                    null
                }

                if (reusedDetections != null && base != null) {
                    val (relCw, dets) = reusedDetections
                    val turned = relCw == 90 || relCw == 270
                    detections = dets
                    rotWidth = if (turned) base.height else base.width
                    rotHeight = if (turned) base.width else base.height
                    bgr = base.bgr
                    bgrSrcWidth = base.width
                    bgrSrcHeight = base.height
                    bgrRelCwDeg = relCw
                    totalPasses++
                    if (rescue != null) rescue.passes++
                } else {
                    val yunetRes = detector.detectFromYuv(
                        frame = frame,
                        cwRotateDeg = cwRotate,
                        maxLongEdge = maxLongEdge,
                        scoreThreshold = scoreThreshold,
                        nmsThreshold = 0.30f,
                        enhanceLowLight = if (preEnhancedRescue) false else enhanceLowLight,
                        returnBgr = verifierReady || request.includeDebugImage || canReuseBgr,
                        canvasExpandMode = canvasExpandMode
                    )
                    images.track(yunetRes.bgr)
                    totalPasses++
                    if (rescue != null) rescue.passes++
                    meanLuma = yunetRes.meanLuma
                    detections = yunetRes.detections
                    rotWidth = yunetRes.rotatedWidth
                    rotHeight = yunetRes.rotatedHeight
                    bgr = yunetRes.bgr
                    bgrSrcWidth = yunetRes.rotatedWidth
                    bgrSrcHeight = yunetRes.rotatedHeight
                    bgrRelCwDeg = 0
                }

                fun validRoll(det: FaceDetection): FaceRollEvaluation? {
                    if (isMirroredCanvas && !CoordinateMapper.isGroundedInMirroredCanvas(
                            det, rotWidth, rotHeight
                        )
                    ) {
                        return null
                    }
                    return CoordinateMapper.evaluateFaceRoll(
                        detection = det,
                        confirmMaxRollDeg = request.settings.rollConfirmMaxDeg,
                        deadzoneMaxRollDeg = request.settings.rollDeadzoneMaxDeg,
                        partialFaceMode = isPartialMode,
                        imageWidth = rotWidth,
                        imageHeight = rotHeight
                    ).takeUnless { it.verdict == RollVerdict.REJECTED_GEOMETRY }
                }

                // The common empty/single-face orientations need no candidate lists or pairs.
                val primaryFace: FaceDetection?
                val primaryEval: FaceRollEvaluation?
                var rejectedYunetBox: FaceDetection? = null
                if (detections.size <= 1) {
                    val only = detections.firstOrNull()
                    primaryEval = only?.let { validRoll(it) }
                    primaryFace = if (primaryEval == null) null else only
                    if (only != null && primaryFace == null) rejectedYunetBox = only
                } else {
                    val validFaces = detections.mapNotNull { det ->
                        validRoll(det)?.let { det to it }
                    }
                    primaryFace = CoordinateMapper.selectPrimaryFace(
                        detections = validFaces.map { it.first },
                        imageWidth = rotWidth,
                        imageHeight = rotHeight
                    )
                    primaryEval = primaryFace?.let { pf -> validFaces.first { it.first === pf }.second }
                    if (primaryFace == null) rejectedYunetBox = detections.firstOrNull()
                }

                val probe = RawOrientationProbe(
                    orientation = orientation,
                    cwRotateDeg = cwRotate,
                    width = rotWidth,
                    height = rotHeight,
                    bgr = bgr,
                    bgrSrcWidth = bgrSrcWidth,
                    bgrSrcHeight = bgrSrcHeight,
                    bgrRelCwDeg = bgrRelCwDeg,
                    primaryFace = primaryFace,
                    rollEval = primaryEval,
                    detectionCount = detections.size,
                    rejectedYunetBox = rejectedYunetBox
                )
                if (canReuseBgr && baseProbe == null && bgr != null && bgrRelCwDeg == 0) {
                    baseProbe = probe
                }
                return probe
            }

            fun runBlazeIfNeeded(ori: ScreenOrientation) {
                val probe = perOrientation[ori] ?: return
                if (probe.blaze != null) return
                val bgr = probe.bgr ?: return
                context.ensureActive()
                rescue?.checkBudget()
                val rawBlaze = if (probe.bgrRelCwDeg != 0) {
                    anatomyVerifier!!.detectBlazeFaceRotated(
                        bgr, probe.bgrSrcWidth, probe.bgrSrcHeight, probe.bgrRelCwDeg
                    ) ?: INVALID_BLAZE
                } else {
                    anatomyVerifier!!.detectBlazeFace(bgr, probe.width, probe.height)
                }
                val sanitizedBlaze = when {
                    !rawBlaze.isUsable() -> INVALID_BLAZE
                    isMirroredCanvas && rawBlaze.detections.isNotEmpty() -> {
                        val grounded = rawBlaze.detections.filter {
                            CoordinateMapper.isGroundedInMirroredCanvas(it, probe.width, probe.height)
                        }
                        if (grounded.isEmpty()) BlazeFaceDetection(0f, null, emptyList())
                        else BlazeFaceDetection(grounded.first().score, grounded.first(), grounded)
                    }
                    else -> rawBlaze
                }
                perOrientation[ori] = probe.copy(blaze = sanitizedBlaze)
            }

            fun runMeshOn(probe: RawOrientationProbe, box: FaceDetection): MeshVerificationResult {
                val bgr = probe.bgr ?: return NO_MESH
                context.ensureActive()
                rescue?.checkBudget()
                return if (probe.bgrRelCwDeg != 0) {
                    anatomyVerifier!!.verifyFaceMeshRotated(
                        bgr = bgr,
                        srcWidth = probe.bgrSrcWidth,
                        srcHeight = probe.bgrSrcHeight,
                        relCwRotateDeg = probe.bgrRelCwDeg,
                        faceBox = box
                    ) ?: NO_MESH
                } else {
                    anatomyVerifier!!.verifyFaceMesh(
                        bgr = bgr,
                        width = probe.width,
                        height = probe.height,
                        faceBox = box
                    )
                }
            }

            val allowShortcut = !request.includeDebugImage && !isPartialMode &&
                !enhanceLowLight && !preEnhancedRescue && verifierReady && orientations.size == 4 &&
                !request.settings.sensitivityProfile.disableOppositeShortCircuit

            fun pairAgrees(probe: RawOrientationProbe): Boolean {
                val opposite = perOrientation[probe.orientation.opposite()] ?: return false
                val matchedBlaze = probe.matchingBlazeBox(probe.primaryFace) ?: return false
                val blazeRoll = CoordinateMapper.evaluateFaceRoll(
                    detection = matchedBlaze,
                    confirmMaxRollDeg = 24f,
                    deadzoneMaxRollDeg = request.settings.rollDeadzoneMaxDeg,
                    partialFaceMode = false,
                    imageWidth = probe.width,
                    imageHeight = probe.height
                )
                return probe.detectionCount == 1 && opposite.detectionCount == 0 &&
                    blazeRoll.verdict == RollVerdict.CONFIRMED_UPRIGHT &&
                    boxesAndLandmarksAgree(probe.primaryFace, matchedBlaze) &&
                    canShortCircuitOppositePair(
                        orientation = probe.orientation,
                        primaryFace = probe.primaryFace,
                        rollEval = probe.rollEval,
                        imageWidth = probe.width,
                        blazeScore = matchedBlaze.score,
                        oppositeFace = opposite.primaryFace,
                        oppositeBlazeScore = opposite.blaze?.score ?: return false,
                        isDarkFrame = meanLuma < LOW_LIGHT_LUMA_THRESHOLD,
                        allowReversePortrait = request.settings.allowReversePortrait,
                        isNaturalLandscape = display.isNaturalLandscape,
                        proposedGravity = request.proposedGravityOrientation
                    )
            }

            // Screen the remaining directions directly from the first BGR. No extra
            // YUV conversion, rotated image or YuNet pass on an unambiguous face.
            fun screenSide(probe: RawOrientationProbe, clockwise: Boolean): Boolean {
                context.ensureActive()
                rescue?.checkBudget()
                val blaze = anatomyVerifier!!.detectQuarterTurnBlazeFace(
                    probe.bgr ?: return false, probe.width, probe.height, clockwise
                ) ?: return false
                if (!blaze.isUsable()) return false
                val offset = if (clockwise) 90 else 270
                val ori = orientations.first { it.degrees == (probe.orientation.degrees + offset) % 360 }
                perOrientation[ori] = RawOrientationProbe(
                    orientation = ori,
                    cwRotateDeg = (probe.cwRotateDeg + offset) % 360,
                    width = probe.height,
                    height = probe.width,
                    bgr = null,
                    bgrSrcWidth = 0,
                    bgrSrcHeight = 0,
                    bgrRelCwDeg = 0,
                    primaryFace = null,
                    rollEval = null,
                    detectionCount = null,
                    blaze = blaze
                )
                return isCleanBlazeScore(blaze.score) && blaze.detection == null
            }

            val allowPitchBlackShortCircuit =
                !request.includeDebugImage && !preEnhancedRescue && !isPartialMode

            fun pitchBlackExitIfTriggered(probe: RawOrientationProbe): PassEvaluation? {
                if (!allowPitchBlackShortCircuit || !meanLuma.isFinite()) return null
                if (meanLuma >= PITCH_BLACK_LUMA_THRESHOLD) {
                    if (enhanceLowLight || meanLuma != 16f || probe.detectionCount != 0 ||
                        !checkBlackPedestal()
                    ) return null
                    blackPedestal = true
                }
                images.discard(probe.bgr)
                return PassEvaluation(
                    meanLuma = meanLuma,
                    isDark = true,
                    outcome = ProbeOutcome.NoFaceFound(isDark = true),
                    scoreCards = emptyList(),
                    debugBgr = null,
                    debugWidth = 0,
                    debugHeight = 0,
                    debugSrcWidth = 0,
                    debugSrcHeight = 0,
                    debugRelCwDeg = 0,
                    debugOrientation = null,
                    debugCwRotateDeg = null
                )
            }

            var needsFullVerification = false
            if (allowShortcut) {
                val first = orientations.first()
                val raw = scanOrientation(first)
                pitchBlackExitIfTriggered(raw)?.let { return it }
                perOrientation[first] = raw
                if (meanLuma >= LOW_LIGHT_LUMA_THRESHOLD && raw.detectionCount == 1 &&
                    raw.primaryFace != null && raw.primaryFace.score >= 0.85f &&
                    raw.rollEval?.verdict == RollVerdict.CONFIRMED_UPRIGHT &&
                    abs(raw.rollEval.residualRollDeg) <= 18f &&
                    raw.primaryFace.width >= raw.width * 0.14f &&
                    raw.primaryFace.width <= raw.width * 0.44f &&
                    first != display.upsideDownPortrait &&
                    (request.proposedGravityOrientation == null || first == request.proposedGravityOrientation)
                ) {
                    val opposite = first.opposite()
                    val other = scanOrientation(opposite)
                    perOrientation[opposite] = other
                    if (other.detectionCount == 0) {
                        runBlazeIfNeeded(first)
                        runBlazeIfNeeded(opposite)
                        val probe = perOrientation.getValue(first)
                        if (pairAgrees(probe)) {
                            needsFullVerification = !screenSide(probe, clockwise = true) ||
                                !screenSide(probe, clockwise = false)
                        }
                    }
                }
            }

            // Step A: Ultra-fast ncnn FP16 YuNet scan for any orientations not yet evaluated.
            // On a side conflict with fresh BGR conversion, let Step B rerun BlazeFace for pixel
            // consistency; when reusing the identical base BGR, keep the bit-identical quarter-turn BlazeFace.
            for ((index, orientation) in orientations.withIndex()) {
                val previous = perOrientation[orientation]
                if (previous != null && (!needsFullVerification || previous.detectionCount != null)) continue
                val scanned = scanOrientation(orientation)
                if (index == 0 && perOrientation.isEmpty()) {
                    pitchBlackExitIfTriggered(scanned)?.let { return it }
                }
                val reusableBlaze = previous?.blaze?.takeIf {
                    canReuseBgr && scanned.bgr != null && scanned.bgr === baseProbe?.bgr && it.isUsable()
                }
                perOrientation[orientation] = if (reusableBlaze != null) scanned.copy(blaze = reusableBlaze) else scanned
            }

            // Step B: Always evaluate BlazeFace across all 4 orientations (reusing any already-run
            // fast-path/side-screen results with zero duplicate work). Eliminates the production-only
            // blind spot where a sideways YuNet false positive suppressed BlazeFace+FaceMesh on the
            // true orthogonal upright orientation.
            if (verifierReady) {
                for (ori in orientations) {
                    runBlazeIfNeeded(ori)
                }
            }

            val isDark = forceDarkFrame || meanLuma < LOW_LIGHT_LUMA_THRESHOLD
            // An unmeasured BlazeFace score cannot be treated as zero. Evaluate
            // both sides before deciding to skip FaceMesh, even on a late winner.
            val onlyFace = perOrientation.values.singleOrNull { it.primaryFace != null }
            val checkSides = allowShortcut && !needsFullVerification &&
                onlyFace != null && pairAgrees(onlyFace) &&
                perOrientation.values.none { it !== onlyFace && (it.detectionCount ?: 0) > 0 }
            val unanimousFastPath = checkSides && perOrientation.values.all { probe ->
                probe === onlyFace || probe.blaze?.let { isCleanBlazeScore(it.score) } == true
            }
            val blazeActive = perOrientation.values.any { it.blazeScore >= 0.35f }

            // Step C: verify all candidate faces and their 180° opposites with FaceMesh.
            // Separate direct candidate boxes from anti-180° projected boxes so traversal order
            // can never overwrite a disjoint real face on the opposite orientation (Issue #1 #5).
            val blazeRollEvals = HashMap<ScreenOrientation, FaceRollEvaluation?>(4)
            if (verifierReady && !unanimousFastPath) {
                for (ori in orientations) {
                    val probe = perOrientation.getValue(ori)
                    val bBox = if (probe.primaryFace != null) probe.matchingBlazeBox(probe.primaryFace) else probe.blazeBox
                    blazeRollEvals[ori] = bBox?.let {
                        CoordinateMapper.evaluateFaceRoll(
                            detection = it,
                            confirmMaxRollDeg = request.settings.rollConfirmMaxDeg,
                            deadzoneMaxRollDeg = request.settings.rollDeadzoneMaxDeg,
                            partialFaceMode = isPartialMode,
                            imageWidth = probe.width,
                            imageHeight = probe.height
                        )
                    }
                }
            }

            val directMeshBoxes = HashMap<ScreenOrientation, FaceDetection>(4)
            val anti180MeshBoxes = HashMap<ScreenOrientation, FaceDetection>(4)
            if (verifierReady && !unanimousFastPath) {
                for (ori in orientations) {
                    val probe = perOrientation.getValue(ori)
                    val blazeGeomValid = blazeRollEvals[ori]?.verdict != RollVerdict.REJECTED_GEOMETRY
                    // When BlazeFace decoded a geometry-valid square box agreeing with YuNet's face
                    // and landmarks, prefer BlazeFace's native MediaPipe box for FaceMesh ROI cropping
                    // (avoids YuNet's tall chin/hair box inflating the crop & adding border artifacts).
                    val face = if (probe.primaryFace != null) {
                        val matchedBlaze = probe.matchingBlazeBox(probe.primaryFace)
                        val blazeMatches = matchedBlaze != null &&
                            blazeGeomValid &&
                            boxesAndLandmarksAgree(probe.primaryFace, matchedBlaze)
                        if (blazeMatches) matchedBlaze!! else probe.primaryFace
                    } else {
                        probe.blazeBox?.takeIf { probe.blazeScore >= 0.42f && blazeGeomValid }
                    } ?: continue
                    directMeshBoxes[ori] = face
                }
                for ((ori, face) in directMeshBoxes) {
                    val opp = ori.opposite()
                    val oppProbe = perOrientation[opp] ?: continue
                    val mirrored = CoordinateMapper.rotateFaceBox180(face, oppProbe.width, oppProbe.height)
                    val oppDirect = directMeshBoxes[opp]
                    if (oppDirect == null || !boxesAgree(mirrored, oppDirect)) {
                        anti180MeshBoxes[ori] = mirrored
                    }
                }
            }

            val directMeshResults = HashMap<ScreenOrientation, MeshVerificationResult>(4)
            val anti180MeshResults = HashMap<ScreenOrientation, MeshVerificationResult>(4)
            if (verifierReady && !unanimousFastPath) {
                for (ori in orientations) {
                    val directBox = directMeshBoxes[ori]
                    if (directBox != null) {
                        directMeshResults[ori] = runMeshOn(perOrientation.getValue(ori), directBox)
                    }
                    val antiBox = anti180MeshBoxes[ori]
                    if (antiBox != null) {
                        val oppProbe = perOrientation.getValue(ori.opposite())
                        anti180MeshResults[ori] = runMeshOn(oppProbe, antiBox)
                    }
                }
            }

            val candidates = orientations.map { ori ->
                context.ensureActive()
                rescue?.checkBudget()
                val probe = perOrientation.getValue(ori)
                val opp = ori.opposite()
                // When ori has its own direct box, use ONLY its own direct FaceMesh result.
                // When ori has NO direct box (the common single-person case), display the
                // opposite face's anti-180° FaceMesh check on ori's scoreCard for telemetry.
                val meshRes = directMeshResults[ori]
                    ?: anti180MeshResults[opp]
                    ?: NO_MESH

                // Match BlazeFace spatially to primaryFace when BlazeFace returned decoded boxes,
                // preventing a background poster/second face from crediting a different face's score.
                val matchedBlazeBox = if (probe.primaryFace != null) {
                    probe.matchingBlazeBox(probe.primaryFace)
                } else {
                    probe.blazeBox
                }
                val blazeRollEval = if (ori in blazeRollEvals) {
                    blazeRollEvals[ori]
                } else {
                    matchedBlazeBox?.let { bBox ->
                        CoordinateMapper.evaluateFaceRoll(
                            detection = bBox,
                            confirmMaxRollDeg = request.settings.rollConfirmMaxDeg,
                            deadzoneMaxRollDeg = request.settings.rollDeadzoneMaxDeg,
                            partialFaceMode = isPartialMode,
                            imageWidth = probe.width,
                            imageHeight = probe.height
                        )
                    }
                }
                val blazeBoxRejectedGeometry = matchedBlazeBox != null &&
                    blazeRollEval?.verdict == RollVerdict.REJECTED_GEOMETRY
                val blazeLandmarksDisagree = probe.primaryFace != null &&
                    matchedBlazeBox != null &&
                    !boxesAndLandmarksAgree(probe.primaryFace, matchedBlazeBox)
                val blazeRollDisagrees = probe.primaryFace != null &&
                    probe.rollEval != null &&
                    blazeRollEval != null &&
                    blazeRollEval.verdict != RollVerdict.REJECTED_GEOMETRY &&
                    ScreenOrientation.angularDistance(probe.rollEval.residualRollDeg, blazeRollEval.residualRollDeg) > 35f
                val effectiveBlazeScore = when {
                    !probe.blazeScore.isFinite() -> probe.blazeScore
                    blazeBoxRejectedGeometry || blazeLandmarksDisagree || blazeRollDisagrees -> 0f
                    probe.primaryFace != null && (probe.blaze?.detections?.isNotEmpty() == true || probe.blaze?.detection != null) ->
                        matchedBlazeBox?.score ?: 0f
                    // Sub-decode (< 0.35) BlazeFace scores lack a decoded box for geometry verification.
                    probe.primaryFace != null && probe.blazeScore < 0.35f -> 0f
                    else -> probe.blazeScore
                }

                val yunetScore = probe.primaryFace?.score ?: 0f
                val fused = if (probe.detectionCount == null) {
                    0f // Side screening only, no YuNet score to fuse.
                } else if (unanimousFastPath) {
                    (0.55f * yunetScore + 0.45f * effectiveBlazeScore).coerceIn(0f, 1f)
                } else {
                    CoordinateMapper.computeFusedUprightScore(
                        yunetScore = yunetScore,
                        blazeScore = effectiveBlazeScore,
                        meshLogit = meshRes.faceFlagLogit,
                        meshProb = meshRes.faceFlagProb,
                        anatomyOrderValid = meshRes.anatomyOrderValid,
                        hasAnatomyVerifier = verifierReady,
                        blazeActiveAcrossFrame = blazeActive
                    )
                }

                // When the opposite orientation owns a disjoint direct face box, evaluate ori's
                // dedicated anti-180° projected FaceMesh check as anti180OppositeFusedScore so
                // ori cannot bypass anti-180° rejection AND never clobbers opp's own scoreCard.
                val anti180OppositeFused = if (verifierReady && !unanimousFastPath &&
                    directMeshBoxes[opp] != null && anti180MeshResults[ori] != null
                ) {
                    val antiMesh = anti180MeshResults.getValue(ori)
                    val mirroredBox = anti180MeshBoxes.getValue(ori)
                    val oppProbe = perOrientation.getValue(opp)
                    val matchingOppBlaze = oppProbe.matchingBlazeBox(mirroredBox)
                    val matchingOppBlazeValid = matchingOppBlaze?.let {
                        CoordinateMapper.evaluateFaceRoll(
                            detection = it,
                            confirmMaxRollDeg = request.settings.rollConfirmMaxDeg,
                            deadzoneMaxRollDeg = request.settings.rollDeadzoneMaxDeg,
                            partialFaceMode = isPartialMode,
                            imageWidth = oppProbe.width,
                            imageHeight = oppProbe.height
                        ).verdict != RollVerdict.REJECTED_GEOMETRY
                    } == true
                    CoordinateMapper.computeFusedUprightScore(
                        yunetScore = 0f,
                        blazeScore = if (matchingOppBlazeValid) matchingOppBlaze!!.score else 0f,
                        meshLogit = antiMesh.faceFlagLogit,
                        meshProb = antiMesh.faceFlagProb,
                        anatomyOrderValid = antiMesh.anatomyOrderValid,
                        hasAnatomyVerifier = true,
                        blazeActiveAcrossFrame = blazeActive
                    )
                } else {
                    null
                }

                val effectiveDet = probe.primaryFace ?: matchedBlazeBox
                // Preserve REJECTED_GEOMETRY from BlazeFace AND do not let BlazeFace resurrect a
                // face on the exact spot where YuNet already rejected geometry unless FaceMesh
                // itself strongly confirms a valid upright face (logit >= 8.0 & anatomyOrderValid).
                val suppressedByRejectedYunet = probe.primaryFace == null &&
                    probe.rejectedYunetBox != null &&
                    matchedBlazeBox != null &&
                    boxesAgree(probe.rejectedYunetBox, matchedBlazeBox) &&
                    !(meshRes.anatomyOrderValid && meshRes.faceFlagLogit >= 8.0f)
                val effectiveRollEval = when {
                    probe.rollEval != null -> probe.rollEval
                    suppressedByRejectedYunet -> FaceRollEvaluation(
                        verdict = RollVerdict.REJECTED_GEOMETRY,
                        residualRollDeg = blazeRollEval?.residualRollDeg ?: 180f,
                        geometryReason = "yunet_geometry_rejected"
                    )
                    else -> blazeRollEval
                }
                val cardRollDeg = when {
                    effectiveRollEval == null -> meshRes.meshRollDeg
                    effectiveRollEval.verdict == RollVerdict.REJECTED_GEOMETRY &&
                        effectiveRollEval.geometryReason == "eye_distance_too_small" -> null
                    else -> effectiveRollEval.residualRollDeg
                }

                val scoreCard = OrientationScoreCard(
                    orientation = ori,
                    cwRotateDeg = probe.cwRotateDeg,
                    yunetScore = yunetScore,
                    blazeScore = effectiveBlazeScore,
                    meshLogit = meshRes.faceFlagLogit,
                    meshProb = meshRes.faceFlagProb,
                    fusedScore = fused,
                    rollDeg = cardRollDeg,
                    anatomyOrderValid = meshRes.anatomyOrderValid
                )

                FourWayCandidate(
                    scoreCard = scoreCard,
                    detection = effectiveDet,
                    rollEvaluation = effectiveRollEval,
                    anatomy = meshRes.anatomy,
                    rotatedWidth = probe.width,
                    rotatedHeight = probe.height,
                    anti180OppositeFusedScore = anti180OppositeFused
                )
            }

            val (winner, outcome) = CoordinateMapper.arbitrateFourWay(
                candidates = candidates,
                currentOrientation = request.currentOrientation,
                allowReversePortrait = request.settings.allowReversePortrait,
                isDarkFrame = isDark,
                hasAnatomyVerifier = verifierReady,
                partialFaceMode = isPartialMode,
                confirmMaxRollDeg = request.settings.rollConfirmMaxDeg,
                deadzoneMaxRollDeg = request.settings.rollDeadzoneMaxDeg,
                currentOrientationVerified = request.currentOrientationVerified,
                isMirroredCanvas = isMirroredCanvas,
                proposedGravity = request.proposedGravityOrientation,
                isNaturalLandscape = display.isNaturalLandscape
            )

            if (outcome is ProbeOutcome.Failed) {
                perOrientation.values.forEach { images.discard(it.bgr) }
                return PassEvaluation(meanLuma, isDark, outcome, emptyList(), null, 0, 0, 0, 0, 0, null, null)
            }

            val displayProbe = if (request.includeDebugImage) {
                // On NoFaceFound (winner == null), always show the user's current screen perspective
                // instead of picking an arbitrary 180°/90° view from noise scores.
                val chosenOri = winner?.scoreCard?.orientation ?: request.currentOrientation
                perOrientation[chosenOri]
            } else {
                null
            }

            for (probe in perOrientation.values) {
                if (probe.bgr !== displayProbe?.bgr) images.discard(probe.bgr)
            }
            return PassEvaluation(
                meanLuma = meanLuma,
                isDark = isDark,
                outcome = outcome,
                scoreCards = candidates.map { it.scoreCard }.sortedBy { it.orientation.degrees },
                debugBgr = displayProbe?.bgr,
                debugWidth = displayProbe?.width ?: 0,
                debugHeight = displayProbe?.height ?: 0,
                debugSrcWidth = displayProbe?.bgrSrcWidth ?: 0,
                debugSrcHeight = displayProbe?.bgrSrcHeight ?: 0,
                debugRelCwDeg = displayProbe?.bgrRelCwDeg ?: 0,
                debugOrientation = displayProbe?.orientation,
                debugCwRotateDeg = displayProbe?.cwRotateDeg
            )
        }

        val usedDarkRescue = rescue != null
        var usedBoost = false
        var usedPartial = false
        var physicalMeanLuma = rawPhysicalMeanLuma

        fun PassEvaluation.hasVerifiedMeshWinner(): Boolean {
            val matchedOri = (outcome as? ProbeOutcome.FaceMatched)?.orientation ?: return false
            return scoreCards.firstOrNull { it.orientation == matchedOri }?.anatomyOrderValid == true
        }

        fun PassEvaluation.ranMeshWithoutConfirm(): Boolean {
            val matchedOri = (outcome as? ProbeOutcome.FaceMatched)?.orientation ?: return false
            val card = scoreCards.firstOrNull { it.orientation == matchedOri } ?: return false
            return card.meshLogit > -45f && !card.anatomyOrderValid
        }

        fun runTwoStagePartialPass(
            enhanceLowLight: Boolean,
            preEnhancedRescue: Boolean,
            forceDarkFrame: Boolean,
            allowMirrorFallback: () -> Boolean = { true },
            requireVerifiedMesh: Boolean = false
        ): PassEvaluation {
            val neutralEval = evaluatePass(
                enhanceLowLight = enhanceLowLight,
                canvasExpandMode = CanvasExpandMode.NEUTRAL_BORDER,
                preEnhancedRescue = preEnhancedRescue,
                forceDarkFrame = forceDarkFrame
            )
            val neutralAccepted = if (requireVerifiedMesh) {
                neutralEval.hasVerifiedMeshWinner()
            } else {
                neutralEval.outcome.sawDefiniteFace()
            }
            if (neutralAccepted || !allowMirrorFallback()) {
                return neutralEval
            }
            if (rescue != null && rescue.remainingMs <= 0L) {
                return neutralEval
            }
            val mirrorEval = evaluatePass(
                enhanceLowLight = enhanceLowLight,
                canvasExpandMode = CanvasExpandMode.MIRROR_SIDES,
                preEnhancedRescue = preEnhancedRescue,
                forceDarkFrame = forceDarkFrame
            )
            val mirrorAccepted = if (requireVerifiedMesh) {
                mirrorEval.hasVerifiedMeshWinner()
            } else {
                mirrorEval.outcome.sawDefiniteFace()
            }
            return if (mirrorAccepted) {
                images.discard(neutralEval.debugBgr)
                mirrorEval
            } else {
                images.discard(mirrorEval.debugBgr)
                neutralEval
            }
        }

        var eval: PassEvaluation
        if (usedDarkRescue) {
            // Both restored views need full arbitration, including peripheral conflicts.
            if (rescueEvalMode == RescueEvalMode.PARTIAL_ONLY ||
                rescueEvalMode == RescueEvalMode.PARTIAL_BEFORE_BURST
            ) {
                eval = runTwoStagePartialPass(
                    enhanceLowLight = false,
                    preEnhancedRescue = true,
                    forceDarkFrame = true,
                    allowMirrorFallback = { rescueEvalMode == RescueEvalMode.PARTIAL_ONLY }
                )
                if (eval.outcome.sawDefiniteFace()) usedPartial = true
            } else {
                eval = evaluatePass(
                    enhanceLowLight = false,
                    canvasExpandMode = CanvasExpandMode.NONE,
                    preEnhancedRescue = true,
                    forceDarkFrame = true
                )
                rescue?.recordFullFrame()
                if (rescueEvalMode == RescueEvalMode.FULL_AND_PARTIAL &&
                    (eval.outcome is ProbeOutcome.NoFaceFound || eval.outcome is ProbeOutcome.Ambiguous180)
                ) {
                    val partialRescue = runTwoStagePartialPass(
                        enhanceLowLight = false,
                        preEnhancedRescue = true,
                        forceDarkFrame = true
                    )
                    if (partialRescue.outcome.sawDefiniteFace()) {
                        images.discard(eval.debugBgr)
                        eval = partialRescue
                        usedPartial = true
                    } else {
                        images.discard(partialRescue.debugBgr)
                    }
                }
            }
        } else {
            // Pass 1: Standard fast multi-model evaluation (opposite-pair fast-path or 4-way arbitration)
            eval = evaluatePass(enhanceLowLight = false, canvasExpandMode = CanvasExpandMode.NONE)
            physicalMeanLuma = eval.meanLuma
            val isPitchBlack = blackPedestal || eval.meanLuma < PITCH_BLACK_LUMA_THRESHOLD

            // Pass 2: Adaptive dim-bedroom boost on full frame when Pass 1 was uncertain or ran
            // FaceMesh without confirming anatomy in dim light. Fast-path & confirmed faces skip with 0 overhead.
            val pass1UnverifiedMesh = verifierReady && eval.ranMeshWithoutConfirm()
            if (!isPitchBlack &&
                (eval.outcome is ProbeOutcome.NoFaceFound ||
                    eval.outcome is ProbeOutcome.Ambiguous180 ||
                    pass1UnverifiedMesh) &&
                request.settings.lowLightBoostEnabled &&
                eval.isDark
            ) {
                val boosted = evaluatePass(enhanceLowLight = true, canvasExpandMode = CanvasExpandMode.NONE)
                val shouldAcceptBoost = if (pass1UnverifiedMesh) {
                    boosted.hasVerifiedMeshWinner()
                } else {
                    boosted.outcome.sawDefiniteFace() || eval.outcome is ProbeOutcome.NoFaceFound
                }
                if (shouldAcceptBoost) {
                    usedBoost = true
                    images.discard(eval.debugBgr)
                    eval = boosted
                } else {
                    images.discard(boosted.debugBgr)
                }
            }

            // Pass 3A -> 3B: Partial-face / edge-cropped recovery:
            // First try Pass 3A (NeutralBorder at 224px, zero mirroring, smooth 4-sided fade) for
            // missing-forehead / missing-chin vertical crops; only if 3A misses, fall back to
            // Pass 3B (MirrorSides at 176px with strict real-frame grounding) for side-cropped faces.
            // Also upgrade weak Pass-1 InRollDeadzone OR edge-cropped/multi-direction/gravity-contradicting
            // unverified-Mesh Pass-1 matches when canvas expansion unlocks true 478-pt FaceMesh confirmation.
            val weakPass1Deadzone = (eval.outcome as? ProbeOutcome.InRollDeadzone)?.let { dz ->
                eval.scoreCards.firstOrNull { it.orientation == dz.candidateOrientation }
                    ?.let { it.fusedScore < 0.55f && it.meshLogit < 5.0f } == true
            } == true
            val stillUnverifiedMesh = verifierReady && eval.ranMeshWithoutConfirm()
            val winnerMatched = eval.outcome as? ProbeOutcome.FaceMatched
            val winnerEdgeCropped = winnerMatched?.let { fm ->
                val d = fm.detection
                val w = fm.rotatedWidth.toFloat()
                val h = fm.rotatedHeight.toFloat()
                w > 0f && h > 0f && (
                    d.x <= w * 0.06f || d.y <= h * 0.06f ||
                        (d.x + d.width) >= w * 0.94f || (d.y + d.height) >= h * 0.94f
                    )
            } == true
            val competingYunet = eval.scoreCards.count { it.yunetScore >= 0.60f } >= 2
            val unverifiedContradictingSwitch = stillUnverifiedMesh && winnerMatched != null &&
                winnerMatched.orientation != request.currentOrientation &&
                request.proposedGravityOrientation != null &&
                winnerMatched.orientation != request.proposedGravityOrientation
            val unverifiedNeedsPartialUpgrade = stillUnverifiedMesh &&
                (winnerEdgeCropped || competingYunet || unverifiedContradictingSwitch)
            if (!isPitchBlack &&
                (eval.outcome is ProbeOutcome.NoFaceFound ||
                    eval.outcome is ProbeOutcome.Ambiguous180 ||
                    weakPass1Deadzone ||
                    unverifiedNeedsPartialUpgrade)
            ) {
                val needPartialBoost = request.settings.lowLightBoostEnabled && (eval.isDark || eval.meanLuma < 85f)
                val partialEval = runTwoStagePartialPass(
                    enhanceLowLight = needPartialBoost,
                    preEnhancedRescue = false,
                    forceDarkFrame = false,
                    allowMirrorFallback = { !weakPass1Deadzone },
                    requireVerifiedMesh = unverifiedNeedsPartialUpgrade
                )
                val shouldAcceptPartial = when {
                    unverifiedNeedsPartialUpgrade -> partialEval.hasVerifiedMeshWinner()
                    weakPass1Deadzone -> partialEval.outcome is ProbeOutcome.FaceMatched
                    else -> partialEval.outcome.sawDefiniteFace()
                }
                if (shouldAcceptPartial) {
                    images.discard(eval.debugBgr)
                    eval = partialEval
                    usedPartial = true
                    if (needPartialBoost) usedBoost = true
                } else {
                    images.discard(partialEval.debugBgr)
                }
            }

            // Closure guard: if Pass 1→2→3 STILL failed to obtain 478-pt FaceMesh confirmation on
            // a match that wants to switch AWAY from currentOrientation against live gravity with
            // negative FaceMesh logit or multi-direction YuNet confusion, downgrade it instead of
            // letting an unverified Pass-1 guess flip a stable screen (and allow Stage 4A/4B Dark
            // Rescue to run cleanly in dim light!).
            if (verifierReady && eval.ranMeshWithoutConfirm()) {
                val fm = eval.outcome as ProbeOutcome.FaceMatched
                val winCard = eval.scoreCards.firstOrNull { it.orientation == fm.orientation }
                val oppCard = eval.scoreCards.firstOrNull { it.orientation == fm.orientation.opposite() }
                val switchingAway = fm.orientation != request.currentOrientation
                val disagreesWithGravity = request.proposedGravityOrientation != null &&
                    fm.orientation != request.proposedGravityOrientation
                val weakOrConfused = (winCard != null && winCard.meshLogit < 0f) ||
                    eval.scoreCards.count { it.yunetScore >= 0.60f } >= 2 ||
                    !eval.isDark
                if (switchingAway && disagreesWithGravity && weakOrConfused) {
                    val downgraded = if (oppCard != null && oppCard.yunetScore >= 0.55f && winCard != null) {
                        ProbeOutcome.Ambiguous180(
                            bestOrientation = fm.orientation,
                            oppositeOrientation = oppCard.orientation,
                            bestFusedScore = winCard.fusedScore,
                            oppositeFusedScore = oppCard.fusedScore
                        )
                    } else {
                        ProbeOutcome.NoFaceFound(isDark = eval.isDark)
                    }
                    eval = eval.copy(outcome = downgraded)
                }
            }
        }

        context.ensureActive()
        rescue?.checkBudget()
        val finalOutcome = when (val o = eval.outcome) {
            is ProbeOutcome.FaceMatched -> if (usedDarkRescue) o.copy(usedDarkRescue = true) else o
            else -> o
        }
        val preview = eval.debugBgr?.let {
            images.renderPreview(
                bgr = it,
                width = eval.debugSrcWidth,
                height = eval.debugSrcHeight,
                relCwRotateDeg = eval.debugRelCwDeg
            )
        }
        val inferMs = elapsedRealtimeMs() - inferStartMs
        return ProbeExecutionResult(
            sensorOrientationDeg = frame.sensorOrientationDeg,
            captureMs = frame.captureDurationMs,
            inferMs = inferMs,
            totalPasses = totalPasses,
            meanLuma = physicalMeanLuma ?: eval.meanLuma,
            usedLowLightBoost = usedBoost,
            usedPartialFaceExpansion = usedPartial,
            usedDarkRescue = usedDarkRescue,
            darkRescueFrames = rescue?.aligned ?: 0,
            outcome = finalOutcome,
            cameraId = frame.cameraId,
            displayProfile = displayProfile,
            orientationScores = eval.scoreCards,
            debugRgbaBytes = preview,
            debugWidth = eval.debugWidth,
            debugHeight = eval.debugHeight,
            rawSensorOrientationDeg = frame.rawSensorOrientationDeg,
            activePhysicalCameraId = frame.activePhysicalCameraId,
            halRotateAndCropMode = frame.halRotateAndCropMode,
            captureWidth = frame.width,
            captureHeight = frame.height,
            debugOrientation = eval.debugOrientation,
            debugCwRotateDeg = eval.debugCwRotateDeg
        )
    }

    private data class RawOrientationProbe(
        val orientation: ScreenOrientation,
        val cwRotateDeg: Int,
        val width: Int,
        val height: Int,
        val bgr: ByteArray?,
        val bgrSrcWidth: Int = width,
        val bgrSrcHeight: Int = height,
        val bgrRelCwDeg: Int = 0,
        val primaryFace: FaceDetection?,
        val rollEval: FaceRollEvaluation?,
        val detectionCount: Int?, // null for a perpendicular BlazeFace-only view
        val blaze: BlazeFaceDetection? = null,
        val rejectedYunetBox: FaceDetection? = null
    ) {
        val blazeScore get() = blaze?.score ?: 0f
        val blazeBox get() = blaze?.detection
        fun matchingBlazeBox(target: FaceDetection?): FaceDetection? {
            if (target == null) return blazeBox
            val list = blaze?.detections
            if (list.isNullOrEmpty()) return blazeBox?.takeIf { boxesAgree(target, it) }
            return list.firstOrNull { boxesAndLandmarksAgree(target, it) }
                ?: list.firstOrNull { boxesAgree(target, it) }
        }
    }

    private data class PassEvaluation(
        val meanLuma: Float,
        val isDark: Boolean,
        val outcome: ProbeOutcome,
        val scoreCards: List<OrientationScoreCard>,
        val debugBgr: ByteArray?,
        val debugWidth: Int,
        val debugHeight: Int,
        val debugSrcWidth: Int,
        val debugSrcHeight: Int,
        val debugRelCwDeg: Int,
        val debugOrientation: ScreenOrientation?,
        val debugCwRotateDeg: Int?
    )

    companion object {
        const val LOW_LIGHT_LUMA_THRESHOLD = 55f
        // Only short-circuit truly pitch-black/covered lenses (< 1.2/255 mean luma);
        // ultra-dim OLED bedrooms (mean luma ~2-6) still run full Pass 2/3 recovery.
        const val PITCH_BLACK_LUMA_THRESHOLD = 1.2f
        // Shared wall-clock budget for Stage 4A + Stage 4B (including camera close/reopen/burst).
        const val TOTAL_DARK_RESCUE_BUDGET_MS = 850L
        const val MIN_BURST_BUDGET_MS = 350L
        private val NO_MESH = MeshVerificationResult(-50f, 0f, false, null, null)
        private val INVALID_BLAZE = BlazeFaceDetection(Float.NaN, null)

        // Dedicated 2-thread daemon pool at nice +2 (normal foreground cgroup, NOT background cgroup):
        // keeps inference fast on mid-cores while discouraging Linux EAS from spiking Prime cores to >4W.
        private val EFFICIENCY_INFER_DISPATCHER: CoroutineDispatcher by lazy {
            val counter = AtomicInteger(1)
            val executor = java.util.concurrent.Executors.newFixedThreadPool(2) { runnable ->
                Thread({
                    runCatching {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT + 2)
                    }
                    runnable.run()
                }, "rotateyes-infer-${counter.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
            executor.asCoroutineDispatcher()
        }

        // Foreground-priority pool lazily initialized ONLY when Tier 5 (EXTREME) executes a probe,
        // allowing Linux EAS to schedule on big/prime cores without impacting Tiers 1-4.
        private val PERFORMANCE_INFER_DISPATCHER: CoroutineDispatcher by lazy {
            val counter = AtomicInteger(1)
            val executor = java.util.concurrent.Executors.newFixedThreadPool(2) { runnable ->
                Thread({
                    runCatching {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT)
                    }
                    runnable.run()
                }, "rotateyes-infer-perf-${counter.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
            executor.asCoroutineDispatcher()
        }

        internal fun createForTest(
            captureFrame: suspend (cameraId: String, onCameraClosed: () -> Unit) -> CapturedYuvFrame,
            detector: FaceOrientationDetector,
            anatomyVerifier: AnatomicalOrientationVerifier? = null,
            captureDarkRescueBurst: (suspend (
                cameraId: String,
                totalBudgetMs: Long,
                watchdogTimeoutMs: Long,
                onCameraClosed: () -> Unit
            ) -> CapturedYuvBurst)? = null,
            isCameraAvailable: (AppSettings) -> Boolean = { true },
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
            canProbeDisplay: (DisplayGeometry) -> Boolean = { true },
            canRunDiagnostic: () -> Boolean = { true },
            ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
            inferDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
            performanceInferDispatcher: (() -> CoroutineDispatcher)? = null,
            elapsedRealtimeMs: () -> Long = { 0L },
            onCapturePreferLowLight: ((Boolean) -> Unit)? = null,
            onBurstFramePlan: ((targetFrames: Int, maxFrames: Int) -> Unit)? = null
        ): OrientationProbePipeline = OrientationProbePipeline(
            captureFrame = { camId, _, preferLowLight, _, onClosed ->
                onCapturePreferLowLight?.invoke(preferLowLight)
                captureFrame(camId, onClosed)
            },
            captureDarkRescueBurst = captureDarkRescueBurst?.let { fn ->
                { camId, _, targetFrames, maxFrames, budgetMs, watchdogMs, _, _, _, onClosed ->
                    onBurstFramePlan?.invoke(targetFrames, maxFrames)
                    fn(camId, budgetMs, watchdogMs, onClosed)
                }
            },
            awaitRescueCamera = { _, settings -> isCameraAvailable(settings) },
            currentDisplayGeometry = displayGeometry,
            getRankedFrontCameras = rankedFrontCameras,
            isLearnedWinner = isLearnedWinner,
            recordCameraSuccess = recordCameraSuccess,
            beginCapture = {
                markSelfCaptureStarted()
                val ended = AtomicBoolean()
                val close: () -> Unit = { if (ended.compareAndSet(false, true)) markSelfCaptureEnded() }
                close
            },
            detector = detector,
            anatomyVerifier = anatomyVerifier,
            canProbeDisplay = canProbeDisplay,
            canRunDiagnostic = canRunDiagnostic,
            ioDispatcher = ioDispatcher,
            inferDispatcher = inferDispatcher,
            performanceInferDispatcher = performanceInferDispatcher,
            elapsedRealtimeMs = elapsedRealtimeMs
        )
    }
}

/** Pin a probe to its original panel. Revocation cancels the probe without a fallback decision. */
internal suspend inline fun requireProbeDisplayGeometry(
    reason: TriggerReason,
    target: DisplayFoldProfile?,
    readDisplay: () -> DisplayGeometry?,
    canProbeDisplay: (DisplayGeometry) -> Boolean
): DisplayGeometry {
    currentCoroutineContext().ensureActive()
    val live = readDisplay()
    if (live == null || (target != null && live.foldProfile != target) ||
        (reason != TriggerReason.MANUAL_DEBUG && !canProbeDisplay(live))
    ) throw CancellationException("Probe display or foreground rule changed")
    return live
}

internal suspend inline fun requireProbeDisplay(
    reason: TriggerReason,
    target: DisplayFoldProfile?,
    readDisplay: () -> DisplayGeometry?,
    canProbeDisplay: (DisplayGeometry) -> Boolean
): DisplayFoldProfile = requireProbeDisplayGeometry(reason, target, readDisplay, canProbeDisplay).foldProfile

/** Own all BGR frames and RGBA previews until the selected debug preview is handed over to the state machine. */
internal class ProbeImages : AutoCloseable {
    var pending: RescueCandidate? = null
    private val owned = mutableSetOf<ByteArray>()

    fun track(bytes: ByteArray?) {
        if (bytes != null) owned.add(bytes)
    }

    fun discard(bytes: ByteArray?) {
        if (bytes != null && owned.remove(bytes)) bytes.fill(0)
    }

    /** Only a requested diagnostic preview needs the Android bitmap channel order and alpha. */
    fun renderPreview(bgr: ByteArray, width: Int, height: Int, relCwRotateDeg: Int = 0): ByteArray {
        val pixels = width.toLong() * height
        require(width > 0 && height > 0 && pixels <= Int.MAX_VALUE / 4 && pixels * 3 == bgr.size.toLong())
        val rot = ((relCwRotateDeg % 360) + 360) % 360
        val rgba = ByteArray(pixels.toInt() * 4)
        track(rgba)
        when (rot) {
            0 -> {
                var src = 0
                var dst = 0
                while (src < bgr.size) {
                    rgba[dst++] = bgr[src + 2]
                    rgba[dst++] = bgr[src + 1]
                    rgba[dst++] = bgr[src]
                    rgba[dst++] = 0xff.toByte()
                    src += 3
                }
            }
            180 -> {
                var dst = 0
                for (dy in 0 until height) {
                    val sy = height - 1 - dy
                    val rowBase = sy * width * 3
                    for (dx in 0 until width) {
                        val s = rowBase + (width - 1 - dx) * 3
                        rgba[dst++] = bgr[s + 2]
                        rgba[dst++] = bgr[s + 1]
                        rgba[dst++] = bgr[s]
                        rgba[dst++] = 0xff.toByte()
                    }
                }
            }
            90 -> {
                val outW = height
                val outH = width
                var dst = 0
                for (dy in 0 until outH) {
                    val sxOff = dy * 3
                    for (dx in 0 until outW) {
                        val s = (height - 1 - dx) * width * 3 + sxOff
                        rgba[dst++] = bgr[s + 2]
                        rgba[dst++] = bgr[s + 1]
                        rgba[dst++] = bgr[s]
                        rgba[dst++] = 0xff.toByte()
                    }
                }
            }
            270 -> {
                val outW = height
                val outH = width
                var dst = 0
                for (dy in 0 until outH) {
                    val sxOff = (width - 1 - dy) * 3
                    for (dx in 0 until outW) {
                        val s = dx * width * 3 + sxOff
                        rgba[dst++] = bgr[s + 2]
                        rgba[dst++] = bgr[s + 1]
                        rgba[dst++] = bgr[s]
                        rgba[dst++] = 0xff.toByte()
                    }
                }
            }
            else -> throw IllegalArgumentException("Unsupported preview rotation: $relCwRotateDeg")
        }
        discard(bgr)
        return rgba
    }

    fun transfer(preview: ByteArray?) {
        if (preview != null) owned.remove(preview)
    }

    override fun close() {
        pending?.frame?.clear()
        pending = null
        for (bytes in owned) bytes.fill(0)
        owned.clear()
    }
}
