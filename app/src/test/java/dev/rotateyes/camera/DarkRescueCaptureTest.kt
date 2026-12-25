// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.camera

import android.hardware.camera2.CaptureResult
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
        for ((count, luma) in listOf(1 to 42f, 2 to 28f, 3 to 18f)) for (imageFirst in listOf(false, true)) {
            Collector(luma - 1f).use { c ->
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
        for (luma in listOf(20f, 35f, 50f)) Collector(luma).use { c ->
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
            assertNull(c.onResult(4, settled))
            checkNotNull(c.feed(4, 42f)).clear()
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
}
