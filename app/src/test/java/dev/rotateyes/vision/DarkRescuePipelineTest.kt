// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.rotateyes.vision

import android.hardware.camera2.CaptureResult
import dev.rotateyes.camera.CapturedYuvBurst
import dev.rotateyes.camera.CapturedYuvFrame
import dev.rotateyes.camera.DarkRescueBurstSelector
import dev.rotateyes.camera.YPlaneGridStats
import dev.rotateyes.camera.chooseLowLightExposureCompensation
import dev.rotateyes.camera.chooseLowLightRescueAeFpsRange
import dev.rotateyes.camera.estimateYPlaneGridStats
import dev.rotateyes.core.fsm.PreconditionChecker
import dev.rotateyes.core.fsm.ProbeExecutionResult
import dev.rotateyes.core.fsm.ProbeRequest
import dev.rotateyes.core.fsm.RescueInvalidated
import dev.rotateyes.core.fsm.RotationApplier
import dev.rotateyes.core.fsm.RotationStateMachine
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.model.AnatomyLandmarks
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.FrontCameraInfo
import dev.rotateyes.core.motion.MotionEvent
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.model.TriggerReason
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DarkRescuePipelineTest {

    private fun solidYuvFrame(
        width: Int = 64,
        height: Int = 48,
        yValue: Int = 12,
        cameraId: String = "1",
        captureMs: Long = 140L
    ): CapturedYuvFrame = CapturedYuvFrame(
        cameraId = cameraId,
        width = width,
        height = height,
        sensorOrientationDeg = 270,
        yPlane = ByteArray(width * height) { yValue.toByte() },
        uPlane = ByteArray((width / 2) * (height / 2)) { 128.toByte() },
        vPlane = ByteArray((width / 2) * (height / 2)) { 128.toByte() },
        yRowStride = width,
        uvRowStride = width / 2,
        uvPixelStride = 1,
        captureDurationMs = captureMs
    )

    private fun bimodalBacklitFrame(width: Int = 64, height: Int = 48): CapturedYuvFrame {
        // Top quarter is a bright lamp, the other three quarters are in shadow.
        val y = ByteArray(width * height) { idx ->
            val row = idx / width
            if (row < height / 4) 245.toByte() else 20.toByte()
        }
        return CapturedYuvFrame(
            cameraId = "1",
            width = width,
            height = height,
            sensorOrientationDeg = 270,
            yPlane = y,
            uPlane = ByteArray((width / 2) * (height / 2)) { 128.toByte() },
            vPlane = ByteArray((width / 2) * (height / 2)) { 128.toByte() },
            yRowStride = width,
            uvRowStride = width / 2,
            uvPixelStride = 1,
            captureDurationMs = 130L
        )
    }

    private fun uprightFace(score: Float = 0.88f) = FaceDetection(
        x = 60f, y = 40f, width = 80f, height = 90f, score = score,
        rightEye = Point2D(82f, 68f),
        leftEye = Point2D(118f, 68f),
        nose = Point2D(100f, 88f),
        rightMouth = Point2D(86f, 108f),
        leftMouth = Point2D(114f, 108f)
    )

    private class FakeImage(val ts: Long, val luma: Float, val maxLuma: Int = luma.toInt()) : AutoCloseable {
        var closed = false
        override fun close() { closed = true }
    }

    private fun createSelector(
        targetFrames: Int = 4,
        maxFrames: Int = 5,
        totalBudgetMs: Long = 850L
    ): DarkRescueBurstSelector<FakeImage, Unit> = object : DarkRescueBurstSelector<FakeImage, Unit>(
        targetFrames = targetFrames,
        maxFrames = maxFrames,
        totalBudgetMs = totalBudgetMs
    ) {
        override fun timestamp(image: FakeImage) = image.ts
        override fun readPlanes(image: FakeImage) = Unit
        override fun sampleStats(image: FakeImage, planes: Unit) =
            YPlaneGridStats(image.luma, image.luma, image.maxLuma, image.maxLuma)
        override fun copyFrame(image: FakeImage, planes: Unit) = solidYuvFrame(yValue = image.luma.toInt())
    }

    @Test
    fun lowLightCameraHelpersSelectRelaxedFpsAndClampedPositiveEv() {
        val ranges = listOf(15 to 15, 15 to 30, 8 to 30, 30 to 30, 60 to 60)
        assertEquals(8 to 30, chooseLowLightRescueAeFpsRange(ranges))
        assertEquals(15 to 30, chooseLowLightRescueAeFpsRange(listOf(30 to 30, 15 to 30, 15 to 15)))
        assertNull(chooseLowLightRescueAeFpsRange(emptyList()))

        assertEquals(11, chooseLowLightExposureCompensation(-12, 12, 1f / 6f, targetEv = 1.8f))
        assertEquals(6, chooseLowLightExposureCompensation(-6, 6, 1f / 6f, targetEv = 1.8f))
        assertNull(chooseLowLightExposureCompensation(0, 0, 1f / 3f))
    }

    @Test
    fun burstSelectorDropsWarmupCapsAtFourFramesRecordsExposureAndIsoAndEarlyStopsWhenUsable() {
        // 1. Usable early-stop at 2 frames when AE converges and luma >= 28
        createSelector().use { sel ->
            val f1 = FakeImage(100L, 12f)
            assertNull(sel.onImage(f1, totalElapsedMs = 120L, sessionElapsedMs = 33L))
            assertTrue(f1.closed)

            val f2 = FakeImage(200L, 20f)
            assertNull(sel.onImage(f2, totalElapsedMs = 190L, sessionElapsedMs = 100L))
            assertTrue(f2.closed)

            val f3 = FakeImage(300L, 32f)
            assertNull(sel.onImage(f3, totalElapsedMs = 260L, sessionElapsedMs = 170L))
            val burst = sel.onResult(
                sensorTimestampNs = 300L,
                aeState = CaptureResult.CONTROL_AE_STATE_CONVERGED,
                exposureTimeNs = 66_700_000L,
                iso = 3200,
                totalElapsedMs = 270L
            )
            assertNotNull(burst)
            assertEquals(2, burst!!.frames.size)
            assertFalse(burst.abortedPitchBlack)
            assertEquals(66_700_000L, burst.maxExposureTimeNs)
            assertEquals(3200, burst.maxIso)
            assertEquals(270L, burst.captureDurationMs)
            burst.clear()
        }

        // 2. Hard totalBudgetMs (850 ms from 4B decision) stops immediately even if camera open was slow
        createSelector(totalBudgetMs = 850L).use { sel ->
            assertNull(sel.onImage(FakeImage(10L, 6f), totalElapsedMs = 760L, sessionElapsedMs = 40L))
            val burst = sel.onImage(FakeImage(20L, 8f), totalElapsedMs = 855L, sessionElapsedMs = 135L)
            assertNotNull(burst)
            assertEquals(1, burst!!.frames.size)
            assertEquals(855L, burst.captureDurationMs)
            burst.clear()
        }

        // 3. Covered pitch-black lens aborts early at frame 3 and scrubs prior buffered frames
        createSelector().use { sel ->
            assertNull(sel.onImage(FakeImage(10L, 0.2f, maxLuma = 1), totalElapsedMs = 110L, sessionElapsedMs = 40L))
            assertNull(sel.onImage(FakeImage(20L, 0.2f, maxLuma = 1), totalElapsedMs = 190L, sessionElapsedMs = 120L))
            val aborted = sel.onImage(FakeImage(30L, 0.3f, maxLuma = 2), totalElapsedMs = 310L, sessionElapsedMs = 240L)
            assertNotNull(aborted)
            assertTrue(aborted!!.abortedPitchBlack)
            assertEquals(1, aborted.frames.size)
            aborted.clear()
        }

        // 4. Max 4 collected frames (1 warm-up + 4 frames = 5 total)
        createSelector().use { sel ->
            assertNull(sel.onImage(FakeImage(1L, 5f), 80L, 30L))
            assertNull(sel.onImage(FakeImage(2L, 6f), 140L, 90L))
            assertNull(sel.onImage(FakeImage(3L, 7f), 200L, 150L))
            assertNull(sel.onImage(FakeImage(4L, 8f), 260L, 210L))
            val burst = sel.onImage(FakeImage(5L, 9f), 320L, 270L)
            assertNotNull(burst)
            assertEquals(4, burst!!.frames.size)
            burst.clear()
        }

        // 5. Deadline flush preserves already-collected frames instead of discarding them on slow FPS
        createSelector(totalBudgetMs = 700L).use { sel ->
            assertNull(sel.flushIfReady(700L))
            assertNull(sel.onImage(FakeImage(1L, 5f), 420L, 40L))
            assertNull(sel.onImage(FakeImage(2L, 9f), 540L, 160L))
            assertNull(sel.onImage(FakeImage(3L, 11f), 660L, 280L))
            val flushed = sel.flushIfReady(700L)
            assertNotNull(flushed)
            assertEquals(2, flushed!!.frames.size)
            assertEquals(700L, flushed.captureDurationMs)
            assertNull(sel.flushIfReady(750L))
            flushed.clear()
        }
    }

    @Test
    fun brightRoomNoFaceNeverTriggersStage4AOrStage4B() = runTest {
        var fuseCalls = 0
        var burstCalls = 0
        val detector = object : FaceOrientationDetector {
            override val engineName = "fake"
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun detectFromYuv(
                frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
                scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
                returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
            ) = DetectorFrameResult(emptyList(), 256, 192, meanLuma = 120f, bgr = ByteArray(256 * 192 * 3))
            override fun fuseAndRestoreDarkBurst(frames: List<CapturedYuvFrame>): FusedDarkFrameResult? {
                fuseCalls++
                return null
            }
            override fun close() = Unit
        }
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, _ -> solidYuvFrame(yValue = 120) },
            detector = detector,
            captureDarkRescueBurst = { _, _, _, _ ->
                burstCalls++
                CapturedYuvBurst(listOf(solidYuvFrame(yValue = 120)), 200L)
            }
        )
        val result = pipeline.execute(
            ProbeRequest(TriggerReason.POSTURE_SETTLED, ScreenOrientation.LANDSCAPE, ScreenOrientation.PORTRAIT, AppSettings())
        )
        assertTrue(result.outcome is ProbeOutcome.NoFaceFound)
        assertFalse((result.outcome as ProbeOutcome.NoFaceFound).isDark)
        assertFalse(result.usedDarkRescue)
        assertEquals(0, fuseCalls)
        assertEquals(0, burstCalls)
    }

    @Test
    fun bimodalBacklightRunsZeroReopenStage4AOnlyAndNeverReopensForStage4B() = runTest {
        val backlit = bimodalBacklitFrame()
        val stats = estimateYPlaneGridStats(backlit.yPlane, backlit.width, backlit.height, backlit.yRowStride)
        assertTrue("Expected bimodal backlight stats=$stats", stats.isBimodalBacklight())

        var fuseCalls = 0
        var burstCalls = 0
        val detector = object : FaceOrientationDetector {
            override val engineName = "fake"
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun detectFromYuv(
                frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
                scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
                returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
            ): DetectorFrameResult {
                // Only detect on Stage 4A restored frame (marked by yValue == 99) at LANDSCAPE (cwRotateDeg == 0)
                val isRestored = (frame.yPlane[0].toInt() and 0xFF) == 99
                val dets = if (isRestored && cwRotateDeg == 0) listOf(uprightFace(0.86f)) else emptyList()
                return DetectorFrameResult(dets, 256, 192, meanLuma = if (isRestored) 110f else stats.meanLuma)
            }
            override fun fuseAndRestoreDarkBurst(frames: List<CapturedYuvFrame>): FusedDarkFrameResult {
                fuseCalls++
                return FusedDarkFrameResult(
                    frame = solidYuvFrame(yValue = 99),
                    rawMeanLuma = stats.meanLuma,
                    alignedFrames = frames.size,
                    droppedFrames = 0
                )
            }
            override fun close() = Unit
        }
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, _ -> bimodalBacklitFrame() },
            detector = detector,
            captureDarkRescueBurst = { _, _, _, _ ->
                burstCalls++
                CapturedYuvBurst(listOf(solidYuvFrame(yValue = 99)), 200L)
            }
        )
        val result = pipeline.execute(
            ProbeRequest(TriggerReason.POSTURE_SETTLED, ScreenOrientation.LANDSCAPE, ScreenOrientation.PORTRAIT, AppSettings())
        )
        assertTrue(result.outcome is ProbeOutcome.FaceMatched)
        assertEquals(ScreenOrientation.LANDSCAPE, (result.outcome as ProbeOutcome.FaceMatched).orientation)
        assertTrue((result.outcome as ProbeOutcome.FaceMatched).usedDarkRescue)
        assertTrue(result.usedDarkRescue)
        assertEquals(1, result.darkRescueFrames)
        assertEquals(1, fuseCalls)
        assertEquals(0, burstCalls) // zero camera reopen!
        // Physical scene luma must remain honest (not overwritten by stretched 110f)
        assertEquals(stats.meanLuma, result.meanLuma, 0.5f)
    }

    @Test
    fun darkFallbackEscalatesToStage4BWithSharedBudgetAndRecordsExposureIsoAndScrubsFrames() = runTest {
        var nowMs = 1_000L
        var observedBudgetMs = -1L
        val rawBurstFrames = mutableListOf<CapturedYuvFrame>()
        val detector = object : FaceOrientationDetector {
            override val engineName = "fake"
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun detectFromYuv(
                frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
                scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
                returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
            ): DetectorFrameResult {
                // Stage 4A takes 60 ms across scans; only Stage 4B fused frame (yValue == 77) detects face
                val v = frame.yPlane[0].toInt() and 0xFF
                if (v == 55) nowMs += 15L
                val dets = if (v == 77 && cwRotateDeg == 0) listOf(uprightFace(0.84f)) else emptyList()
                return DetectorFrameResult(dets, 256, 192, meanLuma = if (v == 77) 95f else 8f)
            }
            override fun fuseAndRestoreDarkBurst(frames: List<CapturedYuvFrame>): FusedDarkFrameResult {
                val tag = if (frames.size == 1) 55 else 77
                return FusedDarkFrameResult(
                    frame = solidYuvFrame(yValue = tag),
                    rawMeanLuma = if (frames.size == 1) 8f else 21f,
                    alignedFrames = frames.size,
                    droppedFrames = 0
                )
            }
            override fun close() = Unit
        }
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, _ -> dim().copy(captureDurationMs = 150L) },
            detector = detector,
            captureDarkRescueBurst = { _, totalBudgetMs, _, _ ->
                observedBudgetMs = totalBudgetMs
                val burst = List(4) { solidYuvFrame(yValue = 21) }
                rawBurstFrames.addAll(burst)
                CapturedYuvBurst(
                    frames = burst,
                    captureDurationMs = 420L,
                    abortedPitchBlack = false,
                    maxExposureTimeNs = 66_700_000L,
                    maxIso = 3200
                )
            },
            elapsedRealtimeMs = { nowMs }
        )
        val result = pipeline.execute(
            ProbeRequest(TriggerReason.POSTURE_SETTLED, ScreenOrientation.LANDSCAPE, ScreenOrientation.PORTRAIT, AppSettings())
        )
        assertTrue(result.outcome is ProbeOutcome.FaceMatched)
        assertTrue(result.usedDarkRescue)
        assertEquals(4, result.darkRescueFrames)
        assertEquals(66.7f, result.darkRescueExposureMs!!, 0.05f)
        assertEquals(3200, result.darkRescueIso)
        assertEquals(570L, result.captureMs) // 150 + 420
        assertEquals(21f, result.meanLuma, 0.1f) // honest physical burst luma, not stretched 95f
        // Stage 4A consumed 120 ms (8 scans * 15 ms), so Stage 4B received the exact shared remainder (730 ms)
        assertTrue("Expected shared remainder < 850 ms, got $observedBudgetMs", observedBudgetMs in 600L..800L)
        // Every raw burst frame must be zeroed after fusion
        assertTrue(rawBurstFrames.all { f -> f.yPlane.all { it == 0.toByte() } })
    }

    @Test
    fun stage4BSkippedWhenExternalCameraBusyOrBudgetExhausted() = runTest {
        var burstCalls = 0
        val failingDetector = object : FaceOrientationDetector {
            override val engineName = "fake"
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun detectFromYuv(
                frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
                scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
                returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
            ) = DetectorFrameResult(emptyList(), 256, 192, meanLuma = 6f)
            override fun fuseAndRestoreDarkBurst(frames: List<CapturedYuvFrame>) = FusedDarkFrameResult(
                frame = solidYuvFrame(yValue = 40), rawMeanLuma = 6f, alignedFrames = frames.size, droppedFrames = 0
            )
            override fun close() = Unit
        }
        val pipelineBusy = OrientationProbePipeline.createForTest(
            captureFrame = { _, _ -> dim() },
            detector = failingDetector,
            captureDarkRescueBurst = { _, _, _, _ ->
                burstCalls++
                CapturedYuvBurst(listOf(solidYuvFrame(yValue = 20)), 300L)
            },
            isCameraAvailable = { false }
        )
        val res = pipelineBusy.execute(
            ProbeRequest(TriggerReason.POSTURE_SETTLED, ScreenOrientation.LANDSCAPE, ScreenOrientation.PORTRAIT, AppSettings())
        )
        assertTrue(res.outcome is ProbeOutcome.NoFaceFound)
        assertTrue((res.outcome as ProbeOutcome.NoFaceFound).isDark)
        assertEquals(0, burstCalls)
    }

    @Test
    fun stateMachineEnforcesAtMostOneDarkRescueBurstPerMotionCycle() = runTest {
        val observedRequests = mutableListOf<ProbeRequest>()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                observedRequests += req
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 450L,
                    inferMs = 40L,
                    totalPasses = 8,
                    meanLuma = 8f,
                    usedLowLightBoost = true,
                    usedDarkRescue = req.allowDarkRescueBurst,
                    darkRescueFrames = if (req.allowDarkRescueBurst) 4 else 0,
                    outcome = ProbeOutcome.NoFaceFound(isDark = true)
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) = Unit
            },
            preconditions = object : PreconditionChecker {
                override fun isScreenInteractive() = true
                override fun isKeyguardLocked() = false
                override fun isFrontCameraAvailable() = true
            },
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.ULTRA_RESPONSIVE,
                fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                cooldownMs = 400L,
                settleRetryDelayMs = 1_000L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onMotionEvent(
            MotionEvent.Settled(ScreenOrientation.LANDSCAPE, 80f, 80f, 5f, true, false, false, false)
        )
        advanceTimeBy(3_000L)
        assertEquals(2, observedRequests.size)
        assertEquals(TriggerReason.POSTURE_SETTLED, observedRequests[0].reason)
        assertTrue("Initial motion probe may use 4B burst", observedRequests[0].allowDarkRescueBurst)
        assertEquals(TriggerReason.POST_SETTLE_RETRY, observedRequests[1].reason)
        assertFalse("Retry in same motion must NOT reopen 4B burst", observedRequests[1].allowDarkRescueBurst)

        // After dark backoff expires, a brand-new motion gets a fresh 4B allowance
        advanceTimeBy(15_000L)
        fsm.onMotionEvent(
            MotionEvent.Settled(ScreenOrientation.REVERSE_LANDSCAPE, 90f, 90f, 5f, true, false, false, false)
        )
        advanceTimeBy(100L)
        assertTrue("New motion resets per-motion 4B allowance", observedRequests.last().allowDarkRescueBurst)
        fsm.stop()
    }

    @Test
    fun disablingDarkRescueSwitchFallsBackDirectlyToLegacyLowLightBehavior() = runTest {
        var fuseCalls = 0
        var burstCalls = 0
        val detector = object : FaceOrientationDetector {
            override val engineName = "fake"
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun detectFromYuv(
                frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
                scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
                returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
            ) = DetectorFrameResult(emptyList(), 256, 192, meanLuma = 9f)
            override fun fuseAndRestoreDarkBurst(frames: List<CapturedYuvFrame>): FusedDarkFrameResult {
                fuseCalls++
                return FusedDarkFrameResult(
                    frame = solidYuvFrame(yValue = 60),
                    rawMeanLuma = 9f,
                    alignedFrames = frames.size,
                    droppedFrames = 0
                )
            }
            override fun close() = Unit
        }
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, _ -> solidYuvFrame(yValue = 9, captureMs = 140L) },
            detector = detector,
            captureDarkRescueBurst = { _, _, _, _ ->
                burstCalls++
                CapturedYuvBurst(listOf(solidYuvFrame(yValue = 20)), 300L)
            }
        )
        // 默认值必须开启
        assertTrue(AppSettings().darkRescueEnabled)
        // 关闭暗光深度兜底总开关时，保留原有 Pass 2 低光提亮（usedLowLightBoost == true），但完全跳过 4A/4B
        val result = pipeline.execute(
            ProbeRequest(
                reason = TriggerReason.POSTURE_SETTLED,
                proposedGravityOrientation = ScreenOrientation.LANDSCAPE,
                currentOrientation = ScreenOrientation.PORTRAIT,
                settings = AppSettings(lowLightBoostEnabled = true, darkRescueEnabled = false)
            )
        )
        assertTrue(result.outcome is ProbeOutcome.NoFaceFound)
        assertTrue((result.outcome as ProbeOutcome.NoFaceFound).isDark)
        assertTrue(result.usedLowLightBoost)
        assertFalse(result.usedDarkRescue)
        assertEquals(0, result.darkRescueFrames)
        assertEquals(0, fuseCalls)
        assertEquals(0, burstCalls)
    }

    private val normalRequest = ProbeRequest(
        TriggerReason.POSTURE_SETTLED, ScreenOrientation.LANDSCAPE, ScreenOrientation.PORTRAIT, AppSettings()
    )

    private fun dim(camera: String = "1") =
        solidYuvFrame(yValue = 8, cameraId = camera).also { it.yPlane[1] = 9 }

    private inner class TestDetector : FaceOrientationDetector {
        override val engineName = "test"
        override suspend fun initialize() = true
        override fun isInitialized() = true
        override fun close() = Unit
        val restored = mutableListOf<CapturedYuvFrame>()
        val buffers = mutableListOf<ByteArray>()
        var onRestore: (Int) -> Unit = {}
        var onScan: (Int) -> Unit = {}
        var face: (String, Int) -> Boolean = { _, _ -> false }
        var ambiguous = false

        override fun detectFromYuv(
            frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
            scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
            returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
        ): DetectorFrameResult {
            val tag = frame.yPlane[0].toInt() and 255
            onScan(tag)
            val boxes = if ((face(frame.cameraId, tag) && cwRotateDeg == 0) ||
                (ambiguous && tag == 8 && cwRotateDeg % 180 == 0)
            ) listOf(uprightFace()) else emptyList()
            val bgr = if (returnBgr) ByteArray(256 * 192 * 3) { tag.toByte() }.also(buffers::add) else null
            return DetectorFrameResult(boxes, 256, 192, tag.toFloat(), bgr)
        }

        override fun fuseAndRestoreDarkBurst(frames: List<CapturedYuvFrame>): FusedDarkFrameResult {
            onRestore(frames.size)
            val tag = if (frames.size == 1) 71 else 72
            val output = solidYuvFrame(yValue = tag, cameraId = frames.first().cameraId)
            restored += output
            return FusedDarkFrameResult(output, 23f, frames.size, 0)
        }

        fun assertClean() {
            assertTrue(restored.all { it.cleared() })
            assertTrue(buffers.all { bytes -> bytes.all { it == 0.toByte() } })
        }
    }

    private fun CapturedYuvFrame.cleared() =
        listOf(yPlane, uPlane, vPlane).all { bytes -> bytes.all { it == 0.toByte() } }

    @Test
    fun noBurstOnBlackPedestalBacklitShadowOrQuietDesk() = runTest {
        val detector = TestDetector()
        val lamp = solidYuvFrame(yValue = 20).also {
            it.yPlane.fill(230.toByte(), it.width * it.height * 7 / 8)
        }
        val cases = listOf(
            solidYuvFrame(yValue = 0) to false,
            solidYuvFrame(yValue = 16) to false,
            lamp to true, dim() to true, dim() to false
        )
        cases.forEachIndexed { i, (input, single) ->
            val request = normalRequest.copy(isFaceUpFlat = i == 3, rescueConsumed = i == 4)
            val result = OrientationProbePipeline.createForTest(
                captureFrame = { _, _ -> input }, detector = detector,
                captureDarkRescueBurst = { _, _, _, _ -> throw AssertionError("unexpected camera reopen") }
            ).execute(request)
            assertEquals("case $i", single, result.usedDarkRescue)
            assertFalse(result.darkBurstAttempted)
            assertTrue(input.cleared())
        }
        assertEquals(2, detector.restored.size)
        detector.assertClean()
    }

    @Test
    fun lateNativeResultCannotReplaceOrdinaryDecisionOrLeakItsPreview() = runTest {
        var now = 0L
        val detector = TestDetector().apply {
            face = { _, tag -> tag == 72 }
            onScan = { if (it == 72) now += 250 }
        }
        val raw = dim()
        val burst = listOf(dim(), dim())
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, _ -> raw }, detector = detector, elapsedRealtimeMs = { now },
            captureDarkRescueBurst = { _, _, _, _ -> CapturedYuvBurst(burst, 0) }
        )
        val result = pipeline.execute(normalRequest.copy(includeDebugImage = true))
        assertTrue(result.outcome is ProbeOutcome.NoFaceFound)
        assertTrue(result.darkBurstAttempted)
        assertEquals(8f, result.meanLuma, 0f)
        assertEquals(1000L, result.inferMs)
        val preview = requireNotNull(result.debugRgbaBytes)
        assertEquals(8.toByte(), preview[0])
        preview.fill(0)
        assertTrue(raw.cleared() && burst.all { it.cleared() })
        detector.assertClean()
    }

    @Test
    fun interruptedBurstFallsBackButOuterCancellationPropagates() = runTest {
        for (cancel in listOf(false, true)) {
            val raw = dim()
            val detector = TestDetector()
            var ended = 0
            val pipeline = OrientationProbePipeline.createForTest(
                captureFrame = { _, close -> close(); raw }, detector = detector,
                elapsedRealtimeMs = { testScheduler.currentTime },
                markSelfCaptureEnded = { ended++ },
                captureDarkRescueBurst = { _, _, _, _ ->
                    if (cancel) throw kotlinx.coroutines.CancellationException("owner left")
                    kotlinx.coroutines.delay(2_000L)
                    throw AssertionError("late capture")
                }
            )
            try {
                val result = pipeline.execute(normalRequest)
                assertFalse(cancel)
                assertTrue(result.outcome is ProbeOutcome.NoFaceFound)
                assertEquals(850L, result.captureMs - raw.captureDurationMs)
                assertTrue(result.darkBurstAttempted)
                assertEquals(0, result.darkRescueFrames)
            } catch (_: kotlinx.coroutines.CancellationException) {
                assertTrue(cancel)
            }
            assertEquals(2, ended)
            assertTrue(raw.cleared())
            detector.assertClean()
        }
    }

    @Test
    fun staleVisitAndFusionFailureKeepOriginalConflictAndEvidence() = runTest {
        for (stale in listOf(false, true)) {
            var current = true
            val detector = TestDetector().apply {
                ambiguous = true
                onRestore = {
                    if (stale) current = false else throw IllegalStateException("no fusion")
                }
            }
            val pipeline = OrientationProbePipeline.createForTest(
                captureFrame = { _, _ -> dim() }, detector = detector,
                captureDarkRescueBurst = { _, _, _, _ -> throw AssertionError("unexpected reopen") }
            )
            val baseline = pipeline.execute(normalRequest.copy(rescueConsumed = true))
            assertTrue(baseline.outcome is ProbeOutcome.Ambiguous180)
            val result = pipeline.execute(normalRequest.copy(isRescueCurrent = { current }))
            assertEquals(baseline.outcome, result.outcome)
            assertEquals(baseline.orientationScores, result.orientationScores)
            assertFalse(result.darkBurstAttempted)
            detector.assertClean()
        }
    }

    @Test
    fun releaseSupersededBurstImmediatelyWithoutLosingNewSettlementOrCancellingDebug() = runTest {
        val landscape = ScreenOrientation.LANDSCAPE
        val settled = MotionEvent.Settled(landscape, 85f, 85f, 1f, true, false, false, false)
        for (event in listOf("move", "visit", "settle", "lock", "disable", "debug", "lockDuringHandoff")) {
            var endedAt = -1L
            var busy = false
            var releases = 0
            var handoffs = 0
            val captures = mutableListOf<CapturedYuvFrame>()
            val detector = TestDetector().apply { face = { _, tag -> tag == 100 } }
            val pipeline = OrientationProbePipeline.createForTest(
                captureFrame = { _, close ->
                    assertFalse(busy)
                    close()
                    (if (captures.isEmpty()) dim() else solidYuvFrame(yValue = 100)).also(captures::add)
                },
                captureDarkRescueBurst = { _, _, _, close ->
                    busy = true
                    try {
                        delay(650)
                        CapturedYuvBurst(listOf(dim()), 650)
                    } finally {
                        endedAt = testScheduler.currentTime
                        busy = false
                        close()
                    }
                },
                detector = detector,
                markSelfCaptureEnded = { releases++ },
                elapsedRealtimeMs = { testScheduler.currentTime }
            )
            val fsm = RotationStateMachine(this, pipeline, object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) = Unit
            }, object : PreconditionChecker {
                override fun isScreenInteractive() = true
                override fun isKeyguardLocked() = false
                override fun isFrontCameraAvailable() = !busy
                override suspend fun awaitOwnCameraHandoff() {
                    handoffs++
                    delay(20)
                }
            }, { testScheduler.currentTime })
            fsm.start(ScreenOrientation.PORTRAIT)
            val start = testScheduler.currentTime
            if (event == "debug") fsm.triggerManualProbe(TriggerReason.MANUAL_DEBUG)
            else fsm.onMotionEvent(settled)
            advanceTimeBy(75)
            assertTrue(event, busy)
            when (event) {
                "move", "debug" -> fsm.onMotionEvent(MotionEvent.Moving(landscape, 55f, 75f))
                "visit" -> fsm.onForegroundAppChanged("other", false)
                "settle", "lockDuringHandoff" -> fsm.onMotionEvent(settled)
                "lock" -> fsm.onScreenOff()
                "disable" -> fsm.updateSettings(AppSettings(darkRescueEnabled = false))
            }
            runCurrent()
            if (event == "lockDuringHandoff") fsm.onScreenOff()
            assertEquals(event, event == "debug", busy)
            assertEquals(1, captures.size)
            advanceTimeBy(800)
            assertEquals(event, if (event == "debug") 650L else 75L, endedAt - start)
            assertEquals(event, if (event == "settle") 2 else 1, captures.size)
            assertEquals(event, captures.size + 1, releases)
            assertTrue(captures.all { it.cleared() })
            assertFalse(pipeline.isProbing())
            if (event == "settle") {
                assertEquals(1, handoffs)
                assertTrue(fsm.lastReport.value?.outcome is ProbeOutcome.FaceMatched)
            } else if (event == "disable") {
                assertNotNull(fsm.lastReport.value)
                assertFalse(fsm.lastReport.value!!.usedDarkRescue)
            } else if (event == "move") {
                assertNull(fsm.lastReport.value)
                assertFalse(fsm.isYieldedToSystem.value)
            } else if (event != "debug") {
                assertNull(fsm.lastReport.value)
                assertFalse(fsm.isYieldedToSystem.value)
            }
            fsm.stop()
            detector.assertClean()
        }
    }

    @Test
    fun unavailableNativeRestoreNeverReopensCamera() = runTest {
        val detector = object : FaceOrientationDetector by TestDetector() {
            override fun fuseAndRestoreDarkBurst(frames: List<CapturedYuvFrame>): FusedDarkFrameResult? = null
        }
        val result = OrientationProbePipeline.createForTest(
            captureFrame = { _, _ -> dim() }, detector = detector,
            captureDarkRescueBurst = { _, _, _, _ -> throw AssertionError("unusable burst") }
        ).execute(normalRequest)
        assertTrue(result.outcome is ProbeOutcome.NoFaceFound)
        assertEquals(0, result.darkRescueFrames)
        assertFalse(result.darkBurstAttempted)
    }

    @Test
    fun debugLockBeforeOpenOrDuringCaptureNeverPublishesOrTriesAnotherLens() = runTest {
        for (initiallyUnlocked in listOf(false, true)) {
            var unlocked = initiallyUnlocked
            val inputs = mutableListOf<CapturedYuvFrame>()
            val detector = TestDetector()
            val pipeline = OrientationProbePipeline.createForTest(
                captureFrame = { id, close ->
                    unlocked = false
                    close()
                    dim(id).also(inputs::add)
                },
                detector = detector,
                rankedFrontCameras = { _, _ -> listOf("1", "2").map { FrontCameraInfo(it, 270, true) } },
                canRunDiagnostic = { unlocked }
            )
            val failed = runCatching {
                pipeline.execute(normalRequest.copy(reason = TriggerReason.MANUAL_DEBUG, includeDebugImage = true))
            }.exceptionOrNull()
            assertTrue(failed is kotlinx.coroutines.CancellationException)
            assertEquals(if (initiallyUnlocked) 1 else 0, inputs.size)
            assertFalse(pipeline.isProbing())
            assertTrue(inputs.all { it.cleared() })
            detector.assertClean()
        }
    }

    @Test
    fun warmPathChecksRulesAtEntryEachLensAndPublication() = runTest {
        var checks = 0
        val detector = TestDetector().apply { face = { id, _ -> id == "2" } }
        val result = OrientationProbePipeline.createForTest(
            captureFrame = { id, close -> close(); dim(id) },
            detector = detector,
            rankedFrontCameras = { _, _ -> listOf("1", "2").map { FrontCameraInfo(it, 270, true) } },
            canProbeDisplay = { checks++; true }
        ).execute(normalRequest)
        assertEquals(4, checks)
        assertEquals("2", result.cameraId)
        assertTrue(result.outcome is ProbeOutcome.FaceMatched)
    }

    @Test
    fun bothLensOrdersKeepFailedRecoveryBoundToTheUsableFrame() = runTest {
        for (low in listOf(0, 4)) for (usableFirst in listOf(false, true)) {
            val a = solidYuvFrame(yValue = low).also { it.yPlane[2] = 1 }
            val b = dim("2")
            val order = if (usableFirst) listOf("2", "1") else listOf("1", "2")
            val detector = TestDetector()
            val burstIds = mutableListOf<String>()
            val result = OrientationProbePipeline.createForTest(
                captureFrame = { id, close -> close(); if (id == "1") a else b },
                detector = detector,
                rankedFrontCameras = { _, _ -> order.map { FrontCameraInfo(it, 270, true) } },
                captureDarkRescueBurst = { id, _, _, close ->
                    burstIds += id
                    close()
                    CapturedYuvBurst(listOf(dim(id)), 70, abortedPitchBlack = true, maxIso = 1600)
                }
            ).execute(normalRequest.copy(includeDebugImage = true))
            assertEquals(listOf("2"), burstIds)
            assertEquals("2", result.cameraId)
            assertEquals(8f, result.meanLuma, 0f)
            assertEquals(350L, result.captureMs)
            assertEquals(1600, result.darkRescueIso)
            assertEquals(0, result.darkRescueFrames)
            val preview = requireNotNull(result.debugRgbaBytes)
            assertEquals(8.toByte(), preview[0])
            preview.fill(0)
            assertTrue(a.cleared() && b.cleared())
            detector.assertClean()
        }
    }

    @Test
    fun fullFrameCostAndReleaseWaitCountAgainstTheSameBudgetWithoutDroppingHalfFaceScan() = runTest {
        for (scanMs in listOf(10L, 36L, 42L)) {
            var now = 0L
            var scans = 0
            var burstBudget = 0L
            val detector = TestDetector().apply { onScan = { if (it == 71) { now += scanMs; scans++ } } }
            val result = OrientationProbePipeline.createForTest(
                captureFrame = { _, close -> close(); dim() },
                detector = detector,
                elapsedRealtimeMs = { now },
                isCameraAvailable = { now += 20; true },
                captureDarkRescueBurst = { _, budget, _, close ->
                    burstBudget = budget
                    now += 90
                    close()
                    CapturedYuvBurst(emptyList(), 90, abortedPitchBlack = true)
                }
            ).execute(normalRequest)
            // Fast & mid-range phones (10 ms / 36 ms) keep full 8-scan Stage 4A half-face zero-reopen path;
            // slow phones (42 ms) dynamically defer 4A half-face so Stage 4B is not starved of its 350 ms floor.
            // The empty burst returns early enough to run the deferred single-frame view.
            val expectedScans = 8
            assertEquals(expectedScans, scans)
            assertEquals(expectedScans * scanMs, result.inferMs)
            assertEquals(when (scanMs) {
                10L -> 670L  // 850 - 80 - 20 - 80
                36L -> 398L  // 850 - 288 - 20 - 144
                else -> 494L // 850 - 168 - 20 - 168 (4A half-face deferred to protect 4B!)
            }, burstBudget)
            assertEquals(250L, result.captureMs)
            detector.assertClean()
        }
    }

    @Test
    fun brightGridCannotOverrideDarkPhysicalMeanToReopenBacklitCamera() = runTest {
        val lamp = solidYuvFrame(yValue = 30)
        // Oversample sparse lights at 24 of the 64 grid locations.
        for (row in 0..2) for (column in 0..7) {
            lamp.yPlane[(row * 6 + 3) * lamp.width + column * 8 + 4] = 245.toByte()
        }
        assertTrue(estimateYPlaneGridStats(lamp.yPlane, 64, 48, 64).meanLuma > 85)
        val result = OrientationProbePipeline.createForTest(
            captureFrame = { _, close -> close(); lamp }, detector = TestDetector(),
            captureDarkRescueBurst = { _, _, _, _ -> throw AssertionError("backlit camera reopened") }
        ).execute(normalRequest)
        assertTrue(result.usedDarkRescue)
        assertFalse(result.darkBurstAttempted)
        assertTrue(lamp.cleared())
    }

    @Test
    fun preferOrdinarySecondLensAndRecoverOnItWhenFirstIsCovered() = runTest {
        for (covered in listOf(false, true)) {
            val detector = TestDetector().apply {
                face = { id, tag -> id == "2" && tag == (if (covered) 71 else 8) }
            }
            val a = if (covered) solidYuvFrame(yValue = 0) else dim()
            val b = dim("2")
            val result = OrientationProbePipeline.createForTest(
                captureFrame = { id, _ -> if (id == "1") a else b },
                detector = detector,
                rankedFrontCameras = { _, _ -> listOf("1", "2").map { FrontCameraInfo(it, 270, true) } }
            ).execute(normalRequest)
            assertTrue(result.outcome is ProbeOutcome.FaceMatched)
            assertEquals("2", result.cameraId)
            assertEquals(covered, result.usedDarkRescue)
            assertEquals(280L, result.captureMs)
            assertEquals(if (covered) 1 else 0, detector.restored.size)
            assertTrue(a.cleared() && b.cleared())
            detector.assertClean()
        }
    }

    @Test
    fun cancelledNativeReturnScrubsFusedPixelsBeforeResumingCaller() = runTest {
        for (cancelOnBurst in listOf(false, true)) {
            var rescue: Job? = null
            val detector = TestDetector().apply {
                onRestore = { count ->
                    if ((count > 1) == cancelOnBurst) checkNotNull(rescue).cancel(RescueInvalidated())
                }
            }
            val pipeline = OrientationProbePipeline.createForTest(
                captureFrame = { _, close -> close(); dim() },
                detector = detector,
                inferDispatcher = StandardTestDispatcher(testScheduler, "worker"),
                captureDarkRescueBurst = { _, _, _, close ->
                    close()
                    CapturedYuvBurst(listOf(dim(), dim()), 40L)
                }
            )
            val result = pipeline.execute(normalRequest.copy(onRescueJob = { rescue = it }))
            assertFalse(result.usedDarkRescue)
            assertEquals(if (cancelOnBurst) 2 else 1, detector.restored.size)
            detector.assertClean()
        }
    }

    @Test
    fun failedBurstKeepsDeferredSingleFrameOpportunityWithinBudgetOnly() = runTest {
        for (failure in listOf("open", "empty", "stale", "deadline", "success")) {
            var now = 0L
            var scans = 0
            var current = true
            val detector = TestDetector().apply {
                onScan = { if (it == 71) { now += 42; scans++ } }
                face = { _, tag -> (tag == 71 && scans > 4) || tag == 72 }
            }
            var attempts = 0
            val result = OrientationProbePipeline.createForTest(
                captureFrame = { _, close -> close(); dim() }, detector = detector,
                elapsedRealtimeMs = { now },
                captureDarkRescueBurst = { _, _, _, close ->
                    attempts++
                    now += if (failure == "deadline") 681 else 30
                    close()
                    if (failure == "open") error("camera disconnected")
                    if (failure == "stale") current = false
                    CapturedYuvBurst(if (failure == "success") listOf(dim(), dim()) else emptyList(), 30L)
                }
            ).execute(normalRequest.copy(isRescueCurrent = { current }))
            val backfilled = failure == "open" || failure == "empty"
            assertEquals(failure, backfilled || failure == "success", result.outcome is ProbeOutcome.FaceMatched)
            assertEquals(failure, backfilled, result.usedPartialFaceExpansion)
            assertEquals(failure, if (backfilled) 8 else 4, scans)
            assertEquals(1, attempts)
            assertTrue(result.darkBurstAttempted)
            assertEquals(if (failure == "success") 2 else 0, result.darkRescueFrames)
            detector.assertClean()
        }
    }

    @Test
    fun slowDeviceBackfillsDeferredHalfFaceWhenBurstIsSkippedForBusyCamera() = runTest {
        var now = 0L
        var scans = 0
        val restored = mutableListOf<CapturedYuvFrame>()
        val detector = object : FaceOrientationDetector {
            override val engineName = "slow-half-face"
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun close() = Unit
            override fun detectFromYuv(
                frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
                scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
                returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
            ): DetectorFrameResult {
                val tag = frame.yPlane[0].toInt() and 0xFF
                if (tag == 71) {
                    now += 42L
                    scans++
                }
                val boxes = if (tag == 71 && canvasExpandMode != CanvasExpandMode.NONE && cwRotateDeg == 0) {
                    listOf(uprightFace(0.86f))
                } else {
                    emptyList()
                }
                return DetectorFrameResult(boxes, 256, 192, meanLuma = tag.toFloat())
            }
            override fun fuseAndRestoreDarkBurst(frames: List<CapturedYuvFrame>): FusedDarkFrameResult {
                val out = solidYuvFrame(yValue = 71, cameraId = frames.first().cameraId)
                restored += out
                return FusedDarkFrameResult(out, rawMeanLuma = 8f, alignedFrames = 1, droppedFrames = 0)
            }
        }
        val result = OrientationProbePipeline.createForTest(
            captureFrame = { _, close -> close(); dim() },
            detector = detector,
            elapsedRealtimeMs = { now },
            isCameraAvailable = { now += 20; false },
            captureDarkRescueBurst = { _, _, _, _ -> throw AssertionError("busy camera must not reopen") }
        ).execute(normalRequest)

        assertTrue(result.outcome is ProbeOutcome.FaceMatched)
        assertTrue((result.outcome as ProbeOutcome.FaceMatched).usedDarkRescue)
        assertTrue(result.usedDarkRescue)
        assertTrue(result.usedPartialFaceExpansion)
        assertFalse(result.darkBurstAttempted)
        assertEquals(8, scans) // 4 full-frame + 4 deferred half-face backfill
        assertEquals(8 * 42L, result.inferMs)
        assertTrue(restored.all { it.cleared() })
    }

    @Test
    fun pitchBlackPass1ShortCircuitsAfterFirstOrientationUnlessDebugImageRequested() = runTest {
        for (withVerifier in listOf(false, true)) for (debug in listOf(false, true)) {
            val emittedBgrs = mutableListOf<ByteArray>()
            var yunetCalls = 0
            var blazeCalls = 0
            var meshCalls = 0
            val detector = object : FaceOrientationDetector {
                override val engineName = "pitch-black-test"
                override suspend fun initialize() = true
                override fun isInitialized() = true
                override fun close() = Unit
                override fun detectFromYuv(
                    frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
                    scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
                    returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
                ): DetectorFrameResult {
                    yunetCalls++
                    val bgr = if (returnBgr) ByteArray(256 * 192 * 3) { 7 }.also(emittedBgrs::add) else null
                    return DetectorFrameResult(emptyList(), 256, 192, meanLuma = 0.5f, bgr = bgr)
                }
            }
            val verifier = if (withVerifier) object : AnatomicalOrientationVerifier {
                override suspend fun initialize() = true
                override fun isInitialized() = true
                override fun close() = Unit
                override fun detectBlazeFace(bgr: ByteArray, width: Int, height: Int): BlazeFaceDetection {
                    blazeCalls++
                    return BlazeFaceDetection(0.02f, null)
                }
                override fun verifyFaceMesh(
                    bgr: ByteArray, width: Int, height: Int, faceBox: FaceDetection
                ): MeshVerificationResult {
                    meshCalls++
                    return MeshVerificationResult(-20f, 0.02f, false, 0f, null)
                }
            } else null

            val result = OrientationProbePipeline.createForTest(
                captureFrame = { _, close -> close(); solidYuvFrame(yValue = 0) },
                detector = detector,
                anatomyVerifier = verifier
            ).execute(normalRequest.copy(includeDebugImage = debug))

            assertTrue(result.outcome is ProbeOutcome.NoFaceFound)
            assertTrue((result.outcome as ProbeOutcome.NoFaceFound).isDark)
            assertEquals(0.5f, result.meanLuma, 0.01f)
            assertEquals(if (debug) 4 else 1, yunetCalls)
            assertEquals(if (debug) 4 else 1, result.totalPasses)
            assertEquals(if (debug && withVerifier) 4 else 0, blazeCalls)
            assertEquals(0, meshCalls)
            if (debug) {
                assertNotNull(result.debugRgbaBytes)
                result.debugRgbaBytes?.fill(0)
            } else {
                assertNull(result.debugRgbaBytes)
                assertTrue(result.orientationScores.isEmpty())
            }
            assertTrue(emittedBgrs.all { bytes -> bytes.all { it == 0.toByte() } })
        }
    }

    @Test
    fun preferLowLightExposureIsForwardedToCaptureFrame() = runTest {
        val observed = mutableListOf<Boolean>()
        val detector = TestDetector().apply { face = { _, _ -> true } }
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, close -> close(); solidYuvFrame(yValue = 120) },
            detector = detector,
            onCapturePreferLowLight = { observed += it }
        )
        pipeline.execute(normalRequest.copy(preferLowLightExposure = false))
        pipeline.execute(normalRequest.copy(preferLowLightExposure = true))
        assertEquals(listOf(false, true), observed)
    }

    @Test
    fun preferredOverPreventsZeroShadowLampFromOverridingFirstLens() {
        val frameA = solidYuvFrame(yValue = 2, cameraId = "1")
        val frameB = solidYuvFrame(yValue = 6, cameraId = "2")
        val first = RescueCandidate(
            frame = frameA, meanLuma = 2f, baselineLuma = 2f,
            allowBurst = true, shadowLuma = 0f, hasFaceEvidence = false
        )
        val zeroShadowLamp = RescueCandidate(
            frame = frameB, meanLuma = 6f, baselineLuma = 6f,
            allowBurst = false, shadowLuma = 0f, hasFaceEvidence = false
        )
        val subFloorShadow = RescueCandidate(
            frame = frameB, meanLuma = 6f, baselineLuma = 6f,
            allowBurst = false, shadowLuma = 1.9f, hasFaceEvidence = false
        )
        val usableSecond = RescueCandidate(
            frame = frameB, meanLuma = 6f, baselineLuma = 6f,
            allowBurst = true, shadowLuma = 2f, hasFaceEvidence = false
        )
        assertFalse(zeroShadowLamp.preferredOver(first))
        assertFalse(subFloorShadow.preferredOver(first))
        assertTrue(usableSecond.preferredOver(first))
    }

    @Test
    fun pitchDarkRoomWithSmallNightlightAllowsStage4BBurstWhileMediumBacklightStaysStage4AOnly() = runTest {
        // 1. Pitch-dark room (Y=8) with small nightlight (last 4 rows = 8.3% at Y=220):
        //    mean ~ 25.67 < 30, median = 8 < 20, p96 = 220 >= 180 -> must allow Stage 4B!
        val nightlight = solidYuvFrame(yValue = 8).also { f ->
            f.yPlane.fill(220.toByte(), f.width * (f.height - 4))
        }
        val nightStats = estimateYPlaneGridStats(nightlight.yPlane, nightlight.width, nightlight.height, nightlight.yRowStride)
        assertTrue("Expected median < 20 and p96 >= 180, got $nightStats", nightStats.medianLuma < 20f && nightStats.p96Luma >= 180)
        val nightNoFace = ProbeExecutionResult(
            sensorOrientationDeg = 270, captureMs = 120L, inferMs = 20L, totalPasses = 4,
            meanLuma = 25f, usedLowLightBoost = true, outcome = ProbeOutcome.NoFaceFound(isDark = true)
        )
        val nightCandidate = requireNotNull(normalRequest.rescueCandidate(nightlight, nightNoFace))
        assertTrue("Pitch-dark nightlight scene must allow 4B burst", nightCandidate.allowBurst)

        var burstCalls = 0
        val detector = TestDetector()
        val result = OrientationProbePipeline.createForTest(
            captureFrame = { _, close -> close(); nightlight },
            detector = detector,
            captureDarkRescueBurst = { _, _, _, close ->
                burstCalls++
                close()
                CapturedYuvBurst(emptyList(), 120L, abortedPitchBlack = true)
            }
        ).execute(normalRequest)
        assertEquals(1, burstCalls)
        assertTrue(result.darkBurstAttempted)
        assertTrue(nightlight.cleared())
        detector.assertClean()

        // 2. Medium-bright backlight (75% at Y=25, 25% at Y=240):
        //    mean ~ 78.75 >= 30, median = 25 >= 20, p96 = 240 >= 180 -> Stage 4A only, zero reopen!
        val mediumBacklight = solidYuvFrame(yValue = 25).also { f ->
            f.yPlane.fill(240.toByte(), f.width * (f.height * 3 / 4))
        }
        val medNoFace = nightNoFace.copy(meanLuma = 78.75f)
        val medCandidate = requireNotNull(normalRequest.rescueCandidate(mediumBacklight, medNoFace))
        assertFalse("Medium-bright backlight must block 4B burst", medCandidate.allowBurst)
    }

    @Test
    fun rescueInvalidatedCancellationPreservesOriginalWithoutClaimingUsedDarkRescue() = runTest {
        // 1. Direct RescueAttempt.finish contract checks
        val original = ProbeExecutionResult(
            sensorOrientationDeg = 270, captureMs = 100L, inferMs = 25L, totalPasses = 8,
            meanLuma = 8f, usedLowLightBoost = true, outcome = ProbeOutcome.NoFaceFound(isDark = true)
        )
        val matched = original.copy(
            outcome = ProbeOutcome.FaceMatched(
                orientation = ScreenOrientation.LANDSCAPE,
                detection = uprightFace(),
                residualRollDeg = 3f,
                probePassIndex = 1,
                rotatedWidth = 256,
                rotatedHeight = 192,
                cwRotateDeg = 0,
                usedDarkRescue = true
            )
        )
        assertFalse(RescueAttempt { 0L }.finish(original, match = null, cancelled = true).usedDarkRescue)
        assertTrue(RescueAttempt { 0L }.finish(original, match = null, cancelled = false).usedDarkRescue)
        assertTrue(RescueAttempt { 0L }.finish(original, match = matched, cancelled = true).usedDarkRescue)

        // 2. End-to-end pipeline RescueInvalidated cancellation
        val detector = TestDetector()
        var rescueJob: Job? = null
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, close -> close(); dim() },
            detector = detector,
            elapsedRealtimeMs = { testScheduler.currentTime },
            captureDarkRescueBurst = { _, _, _, close ->
                try {
                    delay(650L)
                    CapturedYuvBurst(listOf(dim()), 650L)
                } finally {
                    close()
                }
            }
        )
        val deferred = async {
            pipeline.execute(normalRequest.copy(onRescueJob = { rescueJob = it }))
        }
        advanceTimeBy(50L)
        runCurrent()
        checkNotNull(rescueJob).cancel(RescueInvalidated())
        val result = deferred.await()
        assertTrue(result.outcome is ProbeOutcome.NoFaceFound)
        assertFalse(result.usedDarkRescue)
        assertTrue(result.darkBurstAttempted)
        assertEquals(0, result.darkRescueFrames)
        detector.assertClean()
    }

    @Test
    fun scoreCardRollDegAlignsWithBlazeFaceEffectiveRollWhenYuNetMisses() = runTest {
        val rollDeg = 14f
        val rad = Math.toRadians(rollDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        fun pt(lx: Float, ly: Float) = Point2D(128f + lx * c - ly * s, 96f + lx * s + ly * c)
        val blazeBox = FaceDetection(
            x = 88f, y = 56f, width = 80f, height = 80f, score = 0.92f,
            rightEye = pt(-20f, -12f),
            leftEye = pt(20f, -12f),
            nose = pt(0f, 0f),
            rightMouth = pt(-11f, 20f),
            leftMouth = pt(11f, 20f)
        )
        val expectedRoll = CoordinateMapper.evaluateFaceRoll(blazeBox).residualRollDeg

        val detector = object : FaceOrientationDetector {
            override val engineName = "yunet-miss"
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun close() = Unit
            override fun detectFromYuv(
                frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
                scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
                returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
            ): DetectorFrameResult {
                val bgr = if (returnBgr) ByteArray(256 * 192 * 3).also { it[0] = (cwRotateDeg / 90).toByte() } else null
                return DetectorFrameResult(emptyList(), 256, 192, meanLuma = 120f, bgr = bgr)
            }
        }
        val verifier = object : AnatomicalOrientationVerifier {
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun close() = Unit
            override fun detectBlazeFace(bgr: ByteArray, width: Int, height: Int): BlazeFaceDetection {
                return if (bgr[0].toInt() == 0) BlazeFaceDetection(0.92f, blazeBox)
                else BlazeFaceDetection(0.05f, null)
            }
            override fun verifyFaceMesh(
                bgr: ByteArray, width: Int, height: Int, faceBox: FaceDetection
            ): MeshVerificationResult {
                return if (bgr[0].toInt() == 0) {
                    MeshVerificationResult(
                        faceFlagLogit = 16f,
                        faceFlagProb = 0.96f,
                        anatomyOrderValid = true,
                        meshRollDeg = -45f, // Distinct from blazeBox's effective roll (+14 deg)
                        anatomy = AnatomyLandmarks(
                            forehead = Point2D(128f, 56f),
                            rightEyeOuter = Point2D(104f, 84f),
                            leftEyeOuter = Point2D(152f, 84f),
                            noseTip = Point2D(128f, 100f),
                            upperLip = Point2D(128f, 118f),
                            lowerLip = Point2D(128f, 124f),
                            chin = Point2D(128f, 144f),
                            rightEar = Point2D(88f, 96f),
                            leftEar = Point2D(168f, 96f)
                        )
                    )
                } else {
                    MeshVerificationResult(-18f, 0.03f, false, 180f, null)
                }
            }
        }

        val result = OrientationProbePipeline.createForTest(
            captureFrame = { _, close -> close(); solidYuvFrame(yValue = 120) },
            detector = detector,
            anatomyVerifier = verifier
        ).execute(normalRequest)

        assertTrue(result.outcome is ProbeOutcome.FaceMatched)
        val landscapeCard = result.orientationScores.first { it.orientation == ScreenOrientation.LANDSCAPE }
        assertNotNull(landscapeCard.rollDeg)
        assertEquals(expectedRoll, landscapeCard.rollDeg!!, 0.05f)
    }

    @Test
    fun onlyMatchingPhysicalViewsCanParticipateInBurstFusion() = runTest {
        for (known in listOf(true, false)) {
            val fused = mutableListOf<Int>()
            val detector = TestDetector().apply {
                onRestore = { fused.add(it) }
                face = { _, tag -> tag == 72 }
            }
            val single = dim().copy(activePhysicalCameraId = if (known) "A" else null)
            val burst = listOf(
                dim().copy(activePhysicalCameraId = "A", exposureTimeNs = 10_000_000L, iso = 400),
                dim().copy(activePhysicalCameraId = "B", exposureTimeNs = 80_000_000L, iso = 3200),
                dim().copy(activePhysicalCameraId = "A", exposureTimeNs = 20_000_000L, iso = 800),
                dim().copy(activePhysicalCameraId = "A", sensorOrientationDeg = 90)
            )
            val result = OrientationProbePipeline.createForTest(
                captureFrame = { _, close -> close(); single }, detector = detector,
                captureDarkRescueBurst = { _, _, _, close ->
                    close()
                    CapturedYuvBurst(burst, 90, maxIso = 3200, maxExposureTimeNs = 80_000_000L)
                }
            ).execute(normalRequest)
            assertEquals(listOf(1, 2), fused)
            assertTrue(result.outcome is ProbeOutcome.FaceMatched)
            assertEquals(2, result.darkRescueFrames)
            assertEquals(800, result.darkRescueIso)
            assertEquals(20f, result.darkRescueExposureMs)
            assertTrue(single.cleared() && burst.all { it.cleared() })
            detector.assertClean()
        }
    }

    @Test
    fun exactBlackPedestalCanSkipScansButOneVisibleSampleStillGetsFullArbitration() = runTest {
        for (signal in listOf("none", "y", "u", "v", "debug")) {
            var scans = 0
            val detector = TestDetector().apply { onScan = { scans++ } }
            val raw = solidYuvFrame(yValue = 16)
            when (signal) {
                "y" -> raw.yPlane[raw.yPlane.lastIndex] = 17
                "u" -> raw.uPlane[raw.uPlane.lastIndex] = 127
                "v" -> raw.vPlane[raw.vPlane.lastIndex] = 127
            }
            val result = OrientationProbePipeline.createForTest(
                captureFrame = { _, close -> close(); raw }, detector = detector
            ).execute(normalRequest.copy(includeDebugImage = signal == "debug", rescueConsumed = true))
            if (signal == "none") assertTrue(scans <= 1) else assertEquals(signal, 16, scans)
            assertEquals(16f, result.meanLuma, 0f)
            assertTrue(raw.cleared())
            result.debugRgbaBytes?.fill(0)
            detector.assertClean()
        }
    }
}
