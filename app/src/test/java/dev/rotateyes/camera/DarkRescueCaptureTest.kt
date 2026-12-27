// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.camera

import android.hardware.camera2.CaptureResult
import dev.rotateyes.vision.sameViewAs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class DarkRescueCaptureTest {
    private val settled = CaptureResult.CONTROL_AE_STATE_CONVERGED
    private val searching = CaptureResult.CONTROL_AE_STATE_SEARCHING

    private class Input(val stamp: Long, val stats: YPlaneGridStats, val failClose: Boolean) : AutoCloseable {
        var closed = false
        override fun close() {
            check(!closed)
            closed = true
            check(!failClose) { "close failed" }
        }
    }

    private class Collector(
        baseline: Float? = null,
        private val createFrame: () -> CapturedYuvFrame = { frame() }
    ) :
        DarkRescueBurstSelector<Input, Unit>(baselineMeanLuma = baseline) {
        val copies = mutableListOf<CapturedYuvFrame>()
        override fun timestamp(image: Input) = image.stamp
        override fun readPlanes(image: Input) = Unit
        override fun sampleStats(image: Input, planes: Unit) = image.stats
        override fun copyFrame(image: Input, planes: Unit): CapturedYuvFrame {
            check(!image.closed)
            return createFrame().also { copies += it }
        }

        fun feed(
            stamp: Long,
            mean: Float = 10f,
            stats: YPlaneGridStats = YPlaneGridStats(mean, mean, mean.toInt(), mean.toInt()),
            failClose: Boolean = false
        ): CapturedYuvBurst? {
            val image = Input(stamp, stats, failClose)
            return try {
                onImage(image, totalElapsedMs = stamp * 100 + 50, sessionElapsedMs = stamp * 100)
            } finally {
                assertTrue(image.closed)
            }
        }
    }

    private companion object {
        fun frame() = CapturedYuvFrame(
            "1", 2, 2, 270, byteArrayOf(1, 2, 3, 4), byteArrayOf(5), byteArrayOf(6), 2, 1, 1, 80
        )

        fun assertWiped(value: CapturedYuvFrame) {
            assertTrue(listOf(value.yPlane, value.uPlane, value.vPlane).all { plane -> plane.all { it == 0.toByte() } })
        }
    }

    @Test
    fun oneTwoAndThreeFrameEarlyStopsRequireTheirOwnExposureResultInEitherOrder() {
        val cases = listOf(
            Triple(1, 55f, 45f), // 55 >= maxOf(45 + 8, 45 * 1.20) = 54
            Triple(2, 28f, 26f), // 28 >= 26 + 2
            Triple(3, 18f, 17f)  // 18 >= 17 + 1
        )
        for ((count, luma, baseline) in cases) for (imageFirst in listOf(false, true)) {
            Collector(baseline).use { c ->
                assertNull(c.feed(1))
                for (i in 2..count) assertNull(c.feed(i.toLong()))
                val stamp = 1L + count
                val burst = if (imageFirst) {
                    assertNull(c.feed(stamp, luma))
                    c.onResult(stamp, settled, 65_000_000L, 1600)
                } else {
                    assertNull(c.onResult(stamp, settled, 65_000_000L, 1600))
                    c.feed(stamp, luma)
                }
                checkNotNull(burst)
                assertEquals(count, burst.frames.size)
                assertEquals(65_000_000L, burst.frames.last().exposureTimeNs)
                assertEquals(1600, burst.frames.last().iso)
                assertNull(c.flushIfReady(850))
                assertNull(c.feed(6))
                burst.clear()
                c.copies.forEach(::assertWiped)
            }
        }
    }

    @Test
    fun unchangedExposureStillCollectsForFusionAndNeverExceedsFourFrames() {
        for (luma in listOf(20f, 35f, 50f, 60f)) Collector(luma).use { c ->
            assertNull(c.feed(1))
            for (stamp in 2L..4L) {
                assertNull(c.onResult(stamp, settled))
                assertNull(c.feed(stamp, luma))
            }
            val burst = checkNotNull(c.feed(5, luma))
            assertEquals(4, burst.frames.size)
            assertEquals(4, c.copies.size)
            burst.clear()
            c.copies.forEach(::assertWiped)
        }
    }

    @Test
    fun clippedOrBacklitFramesCannotEndExposureEarly() {
        Collector(20f).use { c ->
            assertNull(c.feed(1))
            assertNull(c.onResult(2, settled))
            assertNull(c.feed(2, 250f))
            assertNull(c.feed(3, stats = YPlaneGridStats(65f, 44f, 120, 210, 180)))
            assertNull(c.onResult(3, settled))
            // Sparse-grid meanLuma >= 85f with dark shadows + bright lamp must still veto early stop.
            assertNull(c.onResult(4, settled))
            assertNull(c.feed(4, stats = YPlaneGridStats(95f, 40f, 120, 220, 190)))
            checkNotNull(c.feed(5, 42f)).clear()
        }
    }

    @Test
    fun staleMetadataCannotAuthorizeNewerFramesOrPolluteBurstMaxima() {
        Collector().use { c ->
            assertNull(c.onResult(1, settled, 550L, 12000)) // warm-up
            assertNull(c.feed(1))
            assertNull(c.feed(2))
            assertNull(c.feed(3, 40f))
            assertNull(c.onResult(2, settled, 20L, 850))
            assertNull(c.onResult(4, settled, 300L, 4900)) // no matching image yet
            assertNull(c.onResult(0, settled, 800L, 20000))
            assertNull(c.onResult(3, searching, 30L, 700))
            val burst = checkNotNull(c.flushIfReady(850))
            assertEquals(30L, burst.maxExposureTimeNs)
            assertEquals(850, burst.maxIso)
            assertEquals(listOf(20L, 30L), burst.frames.map { it.exposureTimeNs })
            assertEquals(listOf(850, 700), burst.frames.map { it.iso })
            burst.clear()
        }
    }

    @Test
    fun staleAndDuplicateImagesDoNotCountAsFreshExposureSamples() {
        Collector().use { c ->
            assertNull(c.feed(1))
            assertNull(c.feed(3))
            assertNull(c.feed(3, 85f))
            assertNull(c.feed(2, 99f))
            assertNull(c.onResult(3, settled))
            assertEquals(1, c.copies.size)
            val burst = checkNotNull(c.flushIfReady(850))
            assertEquals(1, burst.frames.size)
            burst.clear()
        }
    }

    @Test
    fun oneBlackFrameNeverDiscardsAUsefulExposureAndAColdBlackFrameDoesNotCountTowardFusion() {
        Collector().use { c ->
            assertNull(c.feed(1))
            assertNull(c.feed(2, 14f))
            assertNull(c.feed(3, 0f))
            val retained = checkNotNull(c.flushIfReady(850))
            assertFalse(retained.abortedPitchBlack)
            assertSame(c.copies.first(), retained.frames.single())
            assertEquals(1, retained.frames.single().yPlane.first().toInt())
            retained.clear()
        }
        Collector().use { c ->
            assertNull(c.feed(1))
            assertNull(c.feed(2, 0f))
            assertNull(c.onResult(3, settled))
            assertNull(c.feed(3, 30f))
            assertWiped(c.copies.first())
            val retained = checkNotNull(c.flushIfReady(850))
            assertSame(c.copies.last(), retained.frames.single())
            retained.clear()
        }
    }

    @Test
    fun deadlineWithOnlyOneZeroExposureSkipsFusionButRetainsUnsampledDetail() {
        for (hasDetail in listOf(true, false)) Collector().use { c ->
            assertNull(c.feed(1))
            assertNull(c.feed(2, 0f))
            val y = c.copies.single().yPlane
            y.fill(0)
            if (hasDetail) y[1] = 9
            val burst = checkNotNull(c.flushIfReady(850))
            assertEquals(!hasDetail, burst.abortedPitchBlack)
            burst.clear()
            c.copies.forEach(::assertWiped)
        }
    }

    @Test
    fun confirmedBlackAndThrowingImageCloseScrubUndeliveredData() {
        Collector().use { c ->
            assertNull(c.feed(1))
            assertNull(c.feed(2, 0f))
            val black = checkNotNull(c.feed(3, 0f))
            assertTrue(black.abortedPitchBlack)
            assertWiped(c.copies.first())
            black.clear()
            assertWiped(c.copies.last())
        }
        Collector().use { c ->
            assertNull(c.feed(1))
            assertNull(c.feed(2))
            assertNull(c.onResult(3, settled))
            val failure = runCatching { c.feed(3, 44f, failClose = true) }.exceptionOrNull()
            assertEquals("close failed", failure?.message)
            assertNull(c.flushIfReady(850))
            c.copies.forEach(::assertWiped)
        }
    }

    @Test
    fun budgetIncludesPreviousTeardownWithoutAllowingOverlappingOpen() = runTest {
        val closer = AsyncCameraCloser(this)
        val budget = BurstBudget(120) { testScheduler.currentTime }
        closer.runSerialized { close -> close { delay(250) }; Unit }
        var opened = false
        val failure = runCatching { closer.runSerialized(budget) { opened = true } }.exceptionOrNull()
        assertTrue(failure is TimeoutException)
        assertFalse(opened)
        assertEquals(120, testScheduler.currentTime)
        closer.runSerialized { assertEquals(250, testScheduler.currentTime) }
    }

    @Test
    fun noFrameAndSlowSetupBothEndAtOriginalDeadlineWithoutWatchdogSlack() = runTest {
        val budget = BurstBudget(350) { testScheduler.currentTime }
        budget.awaitSetup { delay(180) }
        val empty = CompletableDeferred<CapturedYuvBurst>()
        val failure = runCatching {
            budget.awaitFrames(empty, Any(), { null }, { error("no frame") })
        }.exceptionOrNull()
        assertTrue(failure is TimeoutException)
        assertEquals(350, testScheduler.currentTime)
        val late = frame()
        empty.publishBurst(CapturedYuvBurst(listOf(late), 360))
        assertWiped(late)
        var attempted = false
        val expired = runCatching { budget.awaitSetup { attempted = true } }.exceptionOrNull()
        assertTrue(expired is TimeoutException)
        assertFalse(attempted)
        val slow = BurstBudget(500) { testScheduler.currentTime }
        val timeout = runCatching { slow.awaitSetup { delay(250) } }.exceptionOrNull()
        assertTrue(timeout is TimeoutException)
        assertEquals(500, testScheduler.currentTime)
    }

    @Test
    fun deadlinePublishesPartialBurstExactlyOnceAndNeverAcceptsLateResult() = runTest {
        val budget = BurstBudget(700) { testScheduler.currentTime }
        val deferred = CompletableDeferred<CapturedYuvBurst>()
        var published: CapturedYuvBurst? = null
        Collector().use { c ->
            assertNull(c.feed(1))
            assertNull(c.feed(2))
            delay(250)
            val delivered = budget.awaitFrames(deferred, Any(), c::flushIfReady) { published = it }
            assertEquals(700, testScheduler.currentTime)
            assertSame(published, delivered)
            assertSame(delivered, deferred.await())
            assertNull(c.onResult(2, settled))
            assertNull(c.feed(3, 55f))
            assertNull(c.flushIfReady(730))
            assertEquals(1, delivered.frames.size)
            delivered.clear()
            c.copies.forEach(::assertWiped)
        }
    }

    @Test
    fun cancellationAndOuterTimeoutDoNotFlushOrRestartAcquisition() = runTest {
        val result = CompletableDeferred<CapturedYuvBurst>()
        val budget = BurstBudget(700) { testScheduler.currentTime }
        val collector = Collector()
        val job = async {
            collector.use { c ->
                assertNull(c.feed(1))
                assertNull(c.feed(2))
                budget.awaitFrames(result, Any(), { error("cancelled") }, { error("published") })
            }
        }
        runCurrent()
        job.cancel()
        job.join()
        collector.copies.forEach(::assertWiped)
        assertNull(withTimeoutOrNull(50) {
            budget.awaitFrames(result, Any(), { error("outer timeout") }, { error("published") })
        })
        assertEquals(50, testScheduler.currentTime)
    }

    @Test
    fun clippedLastRowAndNativeBacklightPercentileAreHandledConsistently() {
        val pixels = ByteArray(64) { if (it >= 61) 180.toByte() else 44 }
        val stats = estimateYPlaneGridStats(pixels, 8, 8, 8)
        assertEquals(44, stats.p95Luma)
        assertEquals(180, stats.p96Luma)
        assertTrue(stats.isBimodalBacklight())
        assertFalse(stats.copy(medianLuma = 45f).isBimodalBacklight())
        assertFalse(stats.copy(meanLuma = 85f).isBimodalBacklight())
        val buf = ByteBuffer.wrap(byteArrayOf(123) + pixels).apply { position(1) }
        assertEquals(stats, estimateYPlaneGridStats(buf, 8, 8, 8))
        assertEquals(1, buf.position())
        assertTrue(isPlaneReadable(4, 2, 8, 2, 15))
        assertFalse(isPlaneReadable(4, 2, 8, 2, 14))
        assertFalse(isPlaneReadable(Int.MAX_VALUE, 1, Int.MAX_VALUE, 2, Int.MAX_VALUE))
        assertNull(chooseLowLightExposureCompensation(8, 2, 1f))
        assertNull(chooseLowLightExposureCompensation(-2, 2, 1f, Float.NaN))
    }

    @Test
    fun aDiscardedBlackGlitchDoesNotInvalidateTheLastRetainedAeTimestamp() {
        Collector().use { c ->
            assertNull(c.feed(1))
            assertNull(c.feed(2, 70f))
            assertNull(c.feed(3, 0f))
            assertNull(c.onResult(3, settled, 1800L, 6400))
            val burst = checkNotNull(c.onResult(2, settled, 200L, 300))
            assertEquals(1, burst.frames.size)
            assertEquals(200L, burst.maxExposureTimeNs)
            assertEquals(300, burst.maxIso)
            burst.clear()
            c.copies.forEach(::assertWiped)
        }
    }

    @Test
    fun fastCoveredBurstSkipsFusionOnlyAfterCheckingAllVisiblePixelsForDetail() {
        for (intervalMs in listOf(33L, 40L)) for (detail in listOf(0, 1, 2, 3, 255)) {
            Collector {
                frame().copy(
                    // Padding is undefined, the final row has none.
                    yPlane = byteArrayOf(1, 2, -1, 2, detail.toByte()), yRowStride = 3
                )
            }.use { c ->
                val stats = YPlaneGridStats(1.2f, 1f, 2, 2)
                for (i in 1L..5L) {
                    val image = Input(i, stats, false)
                    val burst = c.onImage(image, 100 + i * intervalMs, i * intervalMs)
                    assertTrue(image.closed)
                    if (i < 5) assertNull(burst) else {
                        checkNotNull(burst)
                        assertEquals(detail <= 2, burst.abortedPitchBlack)
                        assertEquals(4, burst.frames.size)
                        burst.clear()
                        c.copies.forEach(::assertWiped)
                    }
                }
            }
        }
    }

    @Test
    fun slowBlackAbortChecksVisibleYEvenIfGridMissesEveryBrightPixel() {
        val width = 64
        val stride = width + 8
        val offset = 13
        // The last row has no padding, and the visible image starts at a nonzero position.
        val pixels = ByteArray(offset + stride * 63 + width) { 255.toByte() }
        val plane = ByteBuffer.wrap(pixels).apply { position(offset) }
        for (row in 0 until 64) {
            val start = offset + row * stride
            pixels.fill(0, start, start + width)
        }
        pixels[offset + 25] = 80
        assertTrue(confirmBlackPlane(plane, width, 64, stride))
        for (row in 0 until 64) {
            val start = offset + row * stride
            pixels.fill(40, start + 25, start + 28)
        }
        val sparse = estimateYPlaneGridStats(plane, width, 64, stride)
        assertEquals(0, sparse.maxLuma)
        assertFalse(confirmBlackPlane(plane, width, 64, stride))
        assertEquals(offset, plane.position())
    }

    @Test
    fun oneDetailedExposureCannotBeAveragedAwayByThreeDarkFrames() {
        var index = 0
        Collector {
            frame().copy(
                width = 64, height = 64, yRowStride = 64,
                yPlane = ByteArray(4096) { 1 }.apply {
                    if (++index == 3) fill(40, 0, 48) // 1.17% in this frame, 0.29% across the burst.
                }
            )
        }.use { c ->
            val stats = YPlaneGridStats(1f, 1f, 1, 1)
            for (i in 1L..4L) assertNull(c.onImage(Input(i, stats, false), i * 33, i * 33))
            val burst = checkNotNull(c.onImage(Input(5, stats, false), 165, 165))
            assertFalse(burst.abortedPitchBlack)
            assertEquals(4, burst.frames.size)
            burst.clear()
            c.copies.forEach(::assertWiped)
        }
    }

    @Test
    fun exactDeadlineKeepsTheBoundaryImageAndItsOwnEarlierMetadata() {
        Collector().use { c ->
            assertNull(c.feed(1))
            assertNull(c.onResult(2, searching, 10_000_000, 1200))
            val image = Input(2, YPlaneGridStats(12f, 10f, 20, 30), false)
            val burst = checkNotNull(c.onImage(image, 850L, 300L))
            assertTrue(image.closed)
            assertEquals(1, burst.frames.size)
            assertEquals(10_000_000L, burst.maxExposureTimeNs)
            assertEquals(1200, burst.maxIso)
            assertEquals(850L, burst.captureDurationMs)
            assertNull(c.flushIfReady(851))
            burst.clear()
            c.copies.forEach(::assertWiped)
        }
    }

    @Test
    fun weakExposureGainsDoNotAuthorizeOneOrTwoFrameEarlyStop() {
        // 1. Old 42f floor is no longer enough for a 1-frame early stop (requires >= 55f).
        Collector(baseline = 20f).use { c ->
            assertNull(c.feed(1))
            assertNull(c.onResult(2, settled))
            assertNull(c.feed(2, 42f))
            // 2. Baseline 48f needs maxOf(48+8, 48*1.20) = 57.6f on frame 1; 55f is insufficient.
            c.close()
        }
        Collector(baseline = 48f).use { c ->
            assertNull(c.feed(1))
            assertNull(c.onResult(2, settled))
            assertNull(c.feed(2, 55f))
            c.close()
        }
        Collector(baseline = 50f).use { c ->
            assertNull(c.feed(1))
            assertNull(c.onResult(2, settled))
            assertNull(c.feed(2, 58f)) // < 50 * 1.20 = 60f
            c.close()
        }
        // 3. 2-frame early stop requires >= baseline + 2f (28f vs baseline 27f must keep collecting).
        Collector(baseline = 27f).use { c ->
            assertNull(c.feed(1))
            assertNull(c.feed(2, 20f))
            assertNull(c.onResult(3, settled))
            assertNull(c.feed(3, 28f))
            c.close()
        }
    }

    @Test
    fun clearCollectedResetsNoiseFloorAndHasNoVisibleSignalToleratesHotPixelsWithoutKillingWeakFaces() {
        fun yuv64x48(fill: (Int) -> Int): CapturedYuvFrame = CapturedYuvFrame(
            cameraId = "1",
            width = 64,
            height = 48,
            sensorOrientationDeg = 270,
            yPlane = ByteArray(64 * 48) { idx -> fill(idx).toByte() },
            uPlane = ByteArray(32 * 24) { 128.toByte() },
            vPlane = ByteArray(32 * 24) { 128.toByte() },
            yRowStride = 64,
            uvRowStride = 32,
            uvPixelStride = 1,
            captureDurationMs = 80L
        )

        // 1. Cold black frame with elevated grid max (p96=3, max=4) gets discarded via clearCollected()
        //    when real noise-floor frames arrive; noiseFloorOnly must reset instead of staying poisoned.
        Collector(createFrame = { yuv64x48 { 1 } }).use { c ->
            assertNull(c.onImage(Input(1, YPlaneGridStats(0f, 0f, 0, 0), false), 40L, 20L))
            assertNull(c.onImage(Input(2, YPlaneGridStats(0.8f, 0f, 3, 4), false), 80L, 60L))
            assertNull(c.onImage(Input(3, YPlaneGridStats(1.2f, 1f, 2, 2), false), 120L, 100L))
            assertNull(c.onImage(Input(4, YPlaneGridStats(1.2f, 1f, 2, 2), false), 160L, 140L))
            val burst = checkNotNull(c.onImage(Input(5, YPlaneGridStats(1.2f, 1f, 2, 2), false), 200L, 180L))
            assertTrue(burst.abortedPitchBlack)
            assertEquals(3, burst.frames.size)
            burst.clear()
            c.copies.forEach(::assertWiped)
        }

        // 2. Covered lens with sparse high-ISO single hot pixels (5/3072 = 0.16% at Y=80) still aborts pitch-black.
        Collector(createFrame = {
            yuv64x48 { idx -> if (idx % 600 == 17) 80 else (idx % 3) }
        }).use { c ->
            val stats = YPlaneGridStats(1.3f, 1f, 2, 80, p96Luma = 2)
            for (i in 1L..5L) {
                val burst = c.onImage(Input(i, stats, false), 100L + i * 33L, i * 33L)
                if (i < 5L) assertNull(burst) else {
                    checkNotNull(burst)
                    assertTrue(burst.abortedPitchBlack)
                    burst.clear()
                    c.copies.forEach(::assertWiped)
                }
            }
        }

        // 3. Dim OLED bedroom with 4% weak face detail (Y=8..12 on Y=1..2 background) must NEVER be killed.
        Collector(createFrame = {
            val weakFaceCount = (64 * 48 * 4) / 100
            yuv64x48 { idx -> if (idx < weakFaceCount) 8 + (idx % 5) else 1 + (idx % 2) }
        }).use { c ->
            val stats = YPlaneGridStats(1.5f, 1f, 2, 2, p96Luma = 2)
            for (i in 1L..5L) {
                val burst = c.onImage(Input(i, stats, false), 100L + i * 33L, i * 33L)
                if (i < 5L) assertNull(burst) else {
                    checkNotNull(burst)
                    assertFalse(burst.abortedPitchBlack)
                    burst.clear()
                    c.copies.forEach(::assertWiped)
                }
            }
        }
    }

    @Test
    fun v100_logicalCameraBurstWaitsForTailMetadataAndExcludesInheritedFramesOnTimeout() {
        val history = ExposureGeometryHistory(baseDegrees = 270) { phys, fallback ->
            if (phys == "3") 90 else fallback
        }
        history.record(timestamp = 100L, physicalId = "2", crop = HAL_ROTATE_AND_CROP_NONE)
        history.record(timestamp = 200L, physicalId = "2", crop = HAL_ROTATE_AND_CROP_NONE)
        assertEquals(PhysicalCameraIdSource.EXACT, history.at(200L).physicalIdSource)
        assertEquals("2", history.at(200L).physicalId)

        // Unmatched tail timestamp 300L falls back to preceding geometry tagged as INHERITED!
        val fallback = history.at(300L)
        assertEquals("2", fallback.physicalId)
        assertEquals(PhysicalCameraIdSource.INHERITED, fallback.physicalIdSource)

        // With waitForLastFrameMetadata=true, hitting targetFrames before tail TotalCaptureResult waits,
        // then finishes immediately once the tail result arrives with exact physical lens metadata.
        val selector = object : DarkRescueBurstSelector<Input, Unit>(
            targetFrames = 2,
            maxFrames = 3,
            totalBudgetMs = 850L,
            waitForLastFrameMetadata = true
        ) {
            override fun timestamp(image: Input) = image.stamp
            override fun readPlanes(image: Input) = Unit
            override fun sampleStats(image: Input, planes: Unit) = image.stats
            override fun annotateFrameMetadata(frame: CapturedYuvFrame, stamp: Long): CapturedYuvFrame =
                history.at(stamp).annotate(frame)
            override fun copyFrame(image: Input, planes: Unit): CapturedYuvFrame =
                history.at(image.stamp).annotate(frame())
        }
        selector.use { s ->
            val dim = YPlaneGridStats(10f, 10f, 10, 10)
            assertNull(s.onImage(Input(50L, dim, false), 50L, 40L)) // warmup frame #1
            assertNull(s.onImage(Input(100L, dim, false), 150L, 140L)) // frame #2 (exact "2")
            // Frame #3 (ts=300L) hits targetFrames=2 before its TotalCaptureResult arrives -> must wait!
            assertNull(s.onImage(Input(300L, dim, false), 250L, 240L))
            // Now ts=300L switches to physical lens "3" (90°)
            history.record(timestamp = 300L, physicalId = "3", crop = HAL_ROTATE_AND_CROP_NONE)
            val burst = checkNotNull(s.onResult(300L, searching, 50_000_000L, 1200, totalElapsedMs = 260L))
            assertEquals(2, burst.frames.size)
            assertEquals("2", burst.frames[0].activePhysicalCameraId)
            assertEquals(PhysicalCameraIdSource.EXACT, burst.frames[0].physicalCameraIdSource)
            assertEquals("3", burst.frames[1].activePhysicalCameraId)
            assertEquals(PhysicalCameraIdSource.EXACT, burst.frames[1].physicalCameraIdSource)
            burst.clear()
        }

        // If a burst flushes at budget expiry before tail metadata arrives, sameViewAs excludes the INHERITED tail!
        val raw = frame().copy(activePhysicalCameraId = "2", physicalCameraIdSource = PhysicalCameraIdSource.EXACT)
        val f1 = frame().copy(activePhysicalCameraId = "2", physicalCameraIdSource = PhysicalCameraIdSource.EXACT)
        val f2Inherited = frame().copy(activePhysicalCameraId = "2", physicalCameraIdSource = PhysicalCameraIdSource.INHERITED)
        val kept = listOf(f1, f2Inherited).sameViewAs(raw)
        assertEquals(1, kept.size)
        assertSame(f1, kept[0])

        // Single-sensor HALs that never report activePhysicalCameraId (UNKNOWN) keep all frames unchanged.
        val rawSingle = frame()
        val s1 = frame()
        val s2 = frame()
        val keptSingle = listOf(s1, s2).sameViewAs(rawSingle)
        assertEquals(2, keptSingle.size)

        // Dual-lens logical camera switching from lens "2" (single-shot) to low-light lens "3" (all burst frames):
        // Stage 4B evaluates burst frames independently, so sameViewAs must select the 4 exact lens-"3" frames!
        val b1 = frame().copy(activePhysicalCameraId = "3", physicalCameraIdSource = PhysicalCameraIdSource.EXACT)
        val b2 = frame().copy(activePhysicalCameraId = "3", physicalCameraIdSource = PhysicalCameraIdSource.EXACT)
        val b3 = frame().copy(activePhysicalCameraId = "3", physicalCameraIdSource = PhysicalCameraIdSource.EXACT)
        val b4 = frame().copy(activePhysicalCameraId = "3", physicalCameraIdSource = PhysicalCameraIdSource.EXACT)
        val switchedBurst = listOf(b1, b2, b3, b4).sameViewAs(raw)
        assertEquals(4, switchedBurst.size)
        assertEquals("3", switchedBurst.first().activePhysicalCameraId)

        // When raw has INHERITED/UNKNOWN lens and burst transitions [2, 3, 3, 3], select the larger settled group ["3" x 3].
        val rawInherited = frame().copy(activePhysicalCameraId = "2", physicalCameraIdSource = PhysicalCameraIdSource.INHERITED)
        val midSwitch = listOf(f1, b1, b2, b3).sameViewAs(rawInherited)
        assertEquals(3, midSwitch.size)
        assertEquals("3", midSwitch.first().activePhysicalCameraId)
    }

    @Test
    fun burstSelectorWaitsThroughExtraTwoStageIspImagesForTailMetadataAndFlushesIfTailResultSkipped() {
        val history = ExposureGeometryHistory(baseDegrees = 270) { _, fallback -> fallback }
        history.record(timestamp = 100L, physicalId = "2", crop = HAL_ROTATE_AND_CROP_NONE)

        val selector = object : DarkRescueBurstSelector<Input, Unit>(
            targetFrames = 2,
            maxFrames = 3,
            totalBudgetMs = 850L,
            waitForLastFrameMetadata = true
        ) {
            override fun timestamp(image: Input) = image.stamp
            override fun readPlanes(image: Input) = Unit
            override fun sampleStats(image: Input, planes: Unit) = image.stats
            override fun annotateFrameMetadata(frame: CapturedYuvFrame, stamp: Long): CapturedYuvFrame =
                history.at(stamp).annotate(frame)
            override fun copyFrame(image: Input, planes: Unit): CapturedYuvFrame =
                history.at(image.stamp).annotate(frame())
        }
        selector.use { s ->
            val dim = YPlaneGridStats(10f, 10f, 10, 10)
            assertNull(s.onImage(Input(50L, dim, false), 50L, 40L))
            assertNull(s.onImage(Input(100L, dim, false), 150L, 140L))
            assertNull(s.onImage(Input(200L, dim, false), 220L, 210L)) // reaches targetFrames=2; awaits ts=200L result
            // 2-stage ISP delivers extra repeating-request image #4 before ts=200L TotalCaptureResult arrives -> must wait!
            assertNull(s.onImage(Input(250L, dim, false), 255L, 245L))
            history.record(timestamp = 200L, physicalId = "2", crop = HAL_ROTATE_AND_CROP_NONE)
            val burst = checkNotNull(s.onResult(200L, searching, 50_000_000L, 1200, totalElapsedMs = 270L))
            assertEquals(2, burst.frames.size)
            assertEquals(PhysicalCameraIdSource.EXACT, burst.frames[1].physicalCameraIdSource)
            burst.clear()
        }

        // If the HAL drops ts=200L's result and delivers ts=250L instead, onResult must flush immediately.
        val dropSelector = object : DarkRescueBurstSelector<Input, Unit>(
            targetFrames = 2,
            maxFrames = 3,
            totalBudgetMs = 850L,
            waitForLastFrameMetadata = true
        ) {
            override fun timestamp(image: Input) = image.stamp
            override fun readPlanes(image: Input) = Unit
            override fun sampleStats(image: Input, planes: Unit) = image.stats
            override fun annotateFrameMetadata(frame: CapturedYuvFrame, stamp: Long): CapturedYuvFrame =
                history.at(stamp).annotate(frame)
            override fun copyFrame(image: Input, planes: Unit): CapturedYuvFrame =
                history.at(image.stamp).annotate(frame())
        }
        dropSelector.use { s ->
            val dim = YPlaneGridStats(10f, 10f, 10, 10)
            assertNull(s.onImage(Input(50L, dim, false), 50L, 40L))
            assertNull(s.onImage(Input(100L, dim, false), 150L, 140L))
            assertNull(s.onImage(Input(200L, dim, false), 220L, 210L))
            val burst = checkNotNull(s.onResult(250L, searching, 50_000_000L, 1200, totalElapsedMs = 260L))
            assertEquals(2, burst.frames.size)
            burst.clear()
        }
    }
}
