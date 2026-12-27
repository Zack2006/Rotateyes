// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.camera

import android.hardware.camera2.CaptureResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class CameraCaptureTest {
    @Test
    fun cameraReleaseAvoidsIdleChecksAndLateContentionKeepsOriginalDeadline() {
        val posted = mutableListOf<Pair<Runnable, Long>>()
        val removed = mutableListOf<Runnable>()
        var checks = 0
        val check = CaptureReleaseCheck({ task, delay -> posted.add(task to delay) },
            { removed.add(it) }, { checks++ })
        repeat(1_000) { check.update(needsCheck = false, delayMs = 700) }
        assertTrue(posted.isEmpty())
        check.update(true, 700)
        check.update(false, 520)
        val stale = removed.single()
        check.update(true, 320)
        check.update(true, 120)
        assertEquals(listOf(700L, 320L), posted.map { it.second })
        stale.run()
        assertEquals(0, checks)
        posted.last().first.run()
        posted.last().first.run()
        assertEquals(1, checks)
    }

    @Test
    fun stoppingOrRejectingACameraTimerNeverRetainsTheOldCheck() {
        val posted = mutableListOf<Runnable>()
        var checks = 0
        val check = CaptureReleaseCheck({ task, _ -> posted.add(task) && posted.size > 1 }, {}, { checks++ })
        check.update(true, 700)
        check.update(true, 700)
        assertTrue(check.cancel())
        posted.forEach { it.run() }
        assertEquals(2, posted.size)
        assertEquals(0, checks)
    }

    @Test
    fun adjacentShotsReuseWorkerAndADequeuedExpiryCannotRetireANewerLease() {
        val posted = mutableListOf<Runnable>()
        val removed = mutableListOf<Runnable>()
        val retired = mutableListOf<Any>()
        val worker = FrameCallbackWorker(
            create = { Any() },
            scheduleExpiry = { _, task -> posted.add(task) },
            removeExpiry = { _, task -> removed.add(task) },
            quit = { retired.add(it) }
        )
        val first = worker.acquire()
        worker.release(first)
        val staleExpiry = posted.single()
        val second = worker.acquire()
        assertSame(first, second)
        assertSame(staleExpiry, removed.single())
        staleExpiry.run()
        assertTrue(retired.isEmpty())
        worker.release(second)
        staleExpiry.run()
        assertTrue(retired.isEmpty())
        posted.last().run()
        assertEquals(listOf(first), retired)
        val third = worker.acquire()
        assertNotSame(first, third)
        worker.release(third)
        posted.last().run()
        assertEquals(listOf(first, third), retired)
    }

    @Test
    fun rejectedIdleTimerDiscardsWorkerImmediately() {
        val retired = mutableListOf<Any>()
        val worker = FrameCallbackWorker(
            create = { Any() },
            scheduleExpiry = { _, _ -> false },
            removeExpiry = { _, _ -> error("No pending expiry") },
            quit = { retired.add(it) }
        )
        val old = worker.acquire()
        worker.release(old)
        assertEquals(listOf(old), retired)
        val next = worker.acquire()
        assertNotSame(old, next)
        worker.release(next)
        assertEquals(listOf(old, next), retired)
    }

    @Test
    fun individualWatchdogAllowsTheNextCameraToRun() = runTest {
        val failure = runCatching {
            withCameraWatchdog(100) {
                delay(200)
                "late"
            }
        }.exceptionOrNull()
        assertTrue(failure is TimeoutException)
        assertEquals("inner", withCameraWatchdog(100) { "inner" })
    }

    @Test
    fun outerProbeTimeoutStillCancelsTheCapture() = runTest {
        val result = withTimeoutOrNull(50) {
            withCameraWatchdog(100) {
                delay(200)
                "late"
            }
        }
        assertNull(result)
    }

    @Test
    fun clearScrubsEachPlaneIncludingPadding() {
        val frame = CapturedYuvFrame(
            cameraId = "1", width = 2, height = 2, sensorOrientationDeg = 270,
            yPlane = ByteArray(8) { 99 }, uPlane = byteArrayOf(1, 2), vPlane = byteArrayOf(3, 4),
            yRowStride = 4, uvRowStride = 2, uvPixelStride = 2, captureDurationMs = 100
        )
        frame.clear()
        assertTrue(listOf(frame.yPlane, frame.uPlane, frame.vPlane).all { plane ->
            plane.all { it.toInt() == 0 }
        })
    }

    @Test
    fun estimateYPlaneLumaHandlesUnsignedBytesStridePaddingAndByteBufferParity() {
        val width = 320
        val height = 240
        val rowStride = 384 // 64 bytes of stride padding per row
        val yPlane = ByteArray(rowStride * height) { 255.toByte() }
        for (y in 0 until height) {
            val rowBase = y * rowStride
            for (x in 0 until width) {
                // Use >127 unsigned luma (196) to verify unsigned masking and stride padding exclusion.
                yPlane[rowBase + x] = 196.toByte()
            }
        }

        val arrayLuma = estimateYPlaneLuma(yPlane, width, height, rowStride)
        assertEquals(196f, arrayLuma, 0.01f)

        val buf = ByteBuffer.wrap(yPlane)
        val bufferLuma = estimateYPlaneLuma(buf, width, height, rowStride)
        assertEquals(arrayLuma, bufferLuma, 0f)
        assertEquals(0, buf.position())

        assertEquals(0f, estimateYPlaneLuma(ByteArray(0), 0, 0, 0), 0f)
    }

    @Test
    fun healthyEarlyStopLumaGuardsDarkAndOverexposedScenes() {
        assertFalse(isHealthyEarlyStopLuma(0f))
        assertFalse(isHealthyEarlyStopLuma(25f))
        assertFalse(isHealthyEarlyStopLuma(41.9f))
        assertTrue(isHealthyEarlyStopLuma(42f))
        assertTrue(isHealthyEarlyStopLuma(128f))
        assertTrue(isHealthyEarlyStopLuma(220f))
        assertFalse(isHealthyEarlyStopLuma(220.1f))
        assertFalse(isHealthyEarlyStopLuma(255f))
        assertFalse(isHealthyEarlyStopLuma(Float.NaN))
    }

    @Test
    fun earlyCaptureChecksEachCandidateIncludingAfterABrightWarmupFrame() {
        var reads = 0
        var samples = 0
        fun select(index: Int, luma: Float, elapsed: Long = index * 33L, aeConverged: Boolean = false) =
            selectCapturePlanes(
                frameNumber = index,
                elapsedMs = elapsed,
                maxFrames = 5,
                maxWaitMs = 260L,
                isAeConvergedForImage = aeConverged,
                readPlanes = { reads++; luma },
                sampleLuma = { samples++; it }
            )

        assertNull(select(1, 128f))
        assertEquals(0, reads)
        assertNull(select(2, 10f))
        assertNull(select(3, 240f))
        assertNull(select(4, 41.9f))
        assertEquals(10f, select(5, 10f))
        assertEquals(4, reads)
        assertEquals(3, samples)

        // No need to wait for a third frame in normal indoor light.
        for (healthy in listOf(42f, 128f, 220f)) assertEquals(healthy, select(2, healthy))
        assertNull(select(2, 255f, 259L))
        assertEquals(255f, select(2, 255f, 260L))
        assertNull(select(1, 128f, 300L, aeConverged = true))
        assertEquals(7, samples)

        // Dim bedroom (<42) or bright backlit (>220) stops immediately on frame #2 once exact-timestamp AE converged.
        assertEquals(14f, select(2, 14f, 66L, aeConverged = true))
        assertEquals(245f, select(2, 245f, 66L, aeConverged = true))
        assertEquals(7, samples)
    }

    @Test
    fun timestampedAeTrackerOnlyHonorsExactConvergedOrLockedFrameTimestamps() {
        val tracker = TimestampedAeTracker()
        assertNull(tracker.convergenceForImage(1000L))
        assertEquals(false, tracker.convergenceForImage(0L))

        // Non-converged states (SEARCHING, FLASH_REQUIRED, INACTIVE, null) must NEVER authorize early stop.
        tracker.recordResult(1000L, CaptureResult.CONTROL_AE_STATE_SEARCHING)
        tracker.recordResult(1001L, CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED)
        tracker.recordResult(1002L, CaptureResult.CONTROL_AE_STATE_PRECAPTURE)
        tracker.recordResult(1003L, null)
        tracker.recordResult(null, CaptureResult.CONTROL_AE_STATE_CONVERGED)
        for (stamp in 1000L..1003L) assertEquals(false, tracker.convergenceForImage(stamp))

        // Exact CONVERGED / LOCKED timestamp matches ONLY its own image timestamp (immune to cross-frame race).
        tracker.recordResult(2000L, CaptureResult.CONTROL_AE_STATE_CONVERGED)
        tracker.recordResult(3000L, CaptureResult.CONTROL_AE_STATE_LOCKED)
        assertEquals(true, tracker.convergenceForImage(2000L))
        assertEquals(true, tracker.convergenceForImage(3000L))
        assertNull(tracker.convergenceForImage(2001L))
        assertNull(tracker.convergenceForImage(4000L))

        // Ring evicts oldest entries cleanly after 8 converged timestamps.
        for (i in 1..8) {
            tracker.recordResult(10_000L + i, CaptureResult.CONTROL_AE_STATE_CONVERGED)
        }
        assertNull(tracker.convergenceForImage(2000L))
        assertEquals(true, tracker.convergenceForImage(10_001L))
        assertEquals(true, tracker.convergenceForImage(10_008L))
    }

    private class TestImage(val stamp: Long, val luma: Float = 10f) : AutoCloseable {
        val planes = Any()
        var reads = 0
        var samples = 0
        var closes = 0
        var failClose = false
        override fun close() {
            check(++closes == 1) { "Image closed twice" }
            check(!failClose) { "close failed" }
        }
    }

    private inner class TestSelector(
        waitForMetadataBeforeEarlyStop: Boolean = false
    ) : AeFrameSelector<TestImage, Any>(
        maxFrames = 5,
        maxWaitMs = 260L,
        waitForMetadataBeforeEarlyStop = waitForMetadataBeforeEarlyStop
    ) {
        val copies = mutableListOf<TestImage>()
        var failCopy = false
        var copiedFrame: CapturedYuvFrame? = null
        override fun timestamp(image: TestImage) = image.stamp
        override fun readPlanes(image: TestImage): Any {
            check(++image.reads == 1 && image.closes == 0)
            return image.planes
        }
        override fun sampleLuma(image: TestImage, planes: Any): Float {
            assertSame(image.planes, planes)
            image.samples++
            return image.luma
        }
        override fun copyFrame(image: TestImage, planes: Any): CapturedYuvFrame {
            check(image.closes == 0)
            assertSame(image.planes, planes)
            copies.add(image)
            if (failCopy) error("copy failed")
            return copyTestFrame().also { copiedFrame = it }
        }
    }

    private fun warmedSelector() = TestSelector().apply {
        val first = TestImage(10, 120f)
        assertNull(onResult(first.stamp, CaptureResult.CONTROL_AE_STATE_CONVERGED))
        assertNull(onImage(first, 33))
        assertEquals(0, first.reads)
        assertEquals(1, first.closes)
    }

    @Test
    fun exactAeStopsOnSecondImageInEitherOrderWithoutCopyingBeforeConfirmation() {
        for (state in listOf(CaptureResult.CONTROL_AE_STATE_CONVERGED, CaptureResult.CONTROL_AE_STATE_LOCKED)) {
            for (luma in listOf(10f, 245f)) for (imageFirst in listOf(false, true)) {
                val image = TestImage(20, luma)
                warmedSelector().use { selector ->
                    val delivered = if (imageFirst) {
                        assertNull(selector.onImage(image, 66))
                        assertTrue(selector.copies.isEmpty())
                        assertEquals(0, image.closes)
                        assertNull(selector.onResult(19, state))
                        assertNull(selector.onResult(null, state))
                        selector.onResult(20, state)
                    } else {
                        assertNull(selector.onResult(20, state))
                        selector.onImage(image, 66)
                    }
                    checkNotNull(delivered).clear()
                    assertNull(selector.onResult(20, state))
                    assertEquals(listOf(image), selector.copies)
                }
                assertEquals(1, image.reads)
                assertEquals(if (imageFirst) 1 else 0, image.samples)
                assertEquals(1, image.closes)
            }
        }
    }

    @Test
    fun rejectedOrSupersededImagesAreReleasedAndCannotAuthorizeANewerFrame() {
        for (imageFirst in listOf(false, true)) warmedSelector().use { selector ->
            val rejected = TestImage(20)
            if (imageFirst) assertNull(selector.onImage(rejected, 66))
            assertNull(selector.onResult(20, CaptureResult.CONTROL_AE_STATE_SEARCHING))
            if (!imageFirst) assertNull(selector.onImage(rejected, 66))
            assertEquals(1, rejected.closes)
            val old = TestImage(30)
            val current = TestImage(40)
            assertNull(selector.onImage(old, 99))
            assertNull(selector.onImage(current, 132))
            assertEquals(1, old.closes)
            assertNull(selector.onResult(30, CaptureResult.CONTROL_AE_STATE_CONVERGED))
            assertEquals(0, current.closes)
            assertTrue(selector.copies.isEmpty())
            checkNotNull(selector.onResult(40, CaptureResult.CONTROL_AE_STATE_LOCKED)).clear()
            assertEquals(listOf(current), selector.copies)
            assertEquals(1, current.closes)
        }
    }

    @Test
    fun stalledMetadataNeverDelaysHealthyImagesOrFrameAndTimeCaps() {
        for (last in listOf(2, 3, 5)) warmedSelector().use { selector ->
            val images = (2..last).map { index ->
                TestImage(index * 10L, if (last == 2) 120f else 245f)
            }
            for (image in images.dropLast(1)) assertNull(selector.onImage(image, 99))
            val target = images.last()
            checkNotNull(selector.onImage(target, if (last == 3) 260 else 165)).clear()
            assertEquals(listOf(target), selector.copies)
            assertTrue(images.all { it.closes == 1 })
            assertEquals(if (last == 2) 1 else 0, target.samples)
        }
    }

    @Test
    fun aeDeadlineUsesOnlyTheLatestStillPendingCandidate() {
        warmedSelector().use { selector ->
            assertNull(selector.flushPending())
            val superseded = TestImage(20)
            val current = TestImage(30)
            assertNull(selector.onImage(superseded, 66))
            assertNull(selector.onImage(current, 99))
            assertTrue(selector.hasPending)
            checkNotNull(selector.flushPending()).clear()
            assertFalse(selector.hasPending)
            assertEquals(1, current.closes)
            assertEquals(1, superseded.closes)
            assertEquals(listOf(current), selector.copies)
            assertNull(selector.onResult(30, CaptureResult.CONTROL_AE_STATE_LOCKED))
            assertNull(selector.flushPending())
        }
        warmedSelector().use { selector ->
            val rejected = TestImage(20)
            assertNull(selector.onImage(rejected, 66))
            assertNull(selector.onResult(20, CaptureResult.CONTROL_AE_STATE_SEARCHING))
            assertNull(selector.flushPending())
            assertTrue(selector.copies.isEmpty())
        }
    }

    @Test
    fun missingAeStateKeepsLastExposureUntilDeadlineInEitherOrder() {
        for (metadataFirst in listOf(false, true)) warmedSelector().use { selector ->
            val image = TestImage(20, 10f)
            if (metadataFirst) assertNull(selector.onResult(20, null))
            assertNull(selector.onImage(image, 66))
            if (!metadataFirst) assertNull(selector.onResult(20, null))
            assertTrue(selector.hasPending)
            assertEquals(0, image.closes)
            assertTrue(selector.copies.isEmpty())
            checkNotNull(selector.flushPending()).clear()
            assertEquals(listOf(image), selector.copies)
            assertEquals(1, image.closes)
        }
    }

    @Test
    fun staleImagesCannotReplacePendingSingleShotOrCountAsFreshExposures() {
        warmedSelector().use { selector ->
            val duplicateWarmup = TestImage(10, 100f)
            assertNull(selector.onImage(duplicateWarmup, 44))
            val pending = TestImage(30)
            assertNull(selector.onImage(pending, 75))
            for (stamp in listOf(20L, 30L, 30L)) {
                val stale = TestImage(stamp, 100f)
                assertNull(selector.onImage(stale, 100))
                assertEquals(0, stale.reads)
                assertEquals(1, stale.closes)
            }
            assertTrue(selector.hasPending)
            checkNotNull(selector.onResult(30, CaptureResult.CONTROL_AE_STATE_CONVERGED)).clear()
            assertEquals(listOf(pending), selector.copies)
            assertEquals(1, pending.closes)
        }
    }

    @Test
    fun pendingImageIsReleasedOnWatchdogAndLateResultsCannotResurrectIt() = runTest {
        val selector = warmedSelector()
        val pending = TestImage(30)
        val failure = runCatching {
            withCameraWatchdog(100) {
                selector.use {
                    val invalid = TestImage(0)
                    assertNull(it.onImage(invalid, 66))
                    assertEquals(1, invalid.closes)
                    assertNull(it.onImage(pending, 99))
                    delay(200)
                }
            }
        }.exceptionOrNull()
        assertTrue(failure is TimeoutException)
        selector.close()
        assertEquals(1, pending.closes)
        assertNull(selector.onResult(30, CaptureResult.CONTROL_AE_STATE_CONVERGED))
        val late = TestImage(40, 120f)
        assertNull(selector.onImage(late, 132))
        assertEquals(1, late.closes)
        assertTrue(selector.copies.isEmpty())
    }

    @Test
    fun failedCopyClosesTheSelectedImageExactlyOnceInBothCallbackOrders() {
        for (imageFirst in listOf(false, true)) {
            val image = TestImage(20)
            val selector = warmedSelector().apply { failCopy = true }
            val failure = runCatching {
                selector.use {
                    if (imageFirst) it.onImage(image, 66)
                    it.onResult(20, CaptureResult.CONTROL_AE_STATE_CONVERGED)
                    if (!imageFirst) it.onImage(image, 66)
                }
            }.exceptionOrNull()
            assertEquals("copy failed", failure?.message)
            assertEquals(1, image.closes)
            assertEquals(listOf(image), selector.copies)
        }
    }

    @Test
    fun aThrowingImageCloseScrubsNormalCopiesInBothDeliveryOrders() {
        for (imageFirst in listOf(false, true)) {
            val image = TestImage(20).apply { failClose = true }
            val selector = warmedSelector()
            val failure = runCatching {
                selector.use {
                    if (imageFirst) it.onImage(image, 66)
                    it.onResult(20, CaptureResult.CONTROL_AE_STATE_CONVERGED)
                    if (!imageFirst) it.onImage(image, 66)
                }
            }.exceptionOrNull()
            assertEquals("close failed", failure?.message)
            assertEquals(1, image.closes)
            val copy = checkNotNull(selector.copiedFrame)
            assertTrue(listOf(copy.yPlane, copy.uPlane, copy.vPlane).all { plane ->
                plane.all { it == 0.toByte() }
            })
        }
    }

    @Test
    fun samplingUsesCurrentBufferWindowAndRejectsIncompleteExposureGrids() {
        val y = ByteBuffer.allocateDirect(32).apply {
            repeat(8) { put(255.toByte()) }
            repeat(2) { put(byteArrayOf(10, 0, 10, 0, 10, 0, 10, 0)) }
            limit(23) // Short final row, includes its last pixel.
            position(8)
        }
        assertEquals(10f, estimateYPlaneLuma(y, 4, 2, 8, 2), 0f)
        assertEquals(8, y.position())
        y.limit(22)
        assertEquals(0f, estimateYPlaneLuma(y, 4, 2, 8, 2), 0f)
        assertEquals(0f, estimateYPlaneLuma(y, Int.MAX_VALUE, 2, Int.MAX_VALUE, 2), 0f)
    }

    private fun copyTestFrame(): CapturedYuvFrame {
        val y = ByteBuffer.allocateDirect(6).apply {
            put(byteArrayOf(99, 1, 2, 3, 4, 99))
            position(1)
            limit(5)
        }
        return copyYuvPlanes(y, ByteBuffer.wrap(byteArrayOf(5)), ByteBuffer.wrap(byteArrayOf(6))) { a, b, c ->
            CapturedYuvFrame("front", 2, 2, 270, a, b, c, 2, 1, 1, 70)
        }
    }

    @Test
    fun failedAssemblyWipesEveryCopiedPlaneAndPropagatesTheError() {
        val error = IllegalStateException("frame metadata became unavailable")
        var bytes = emptyList<ByteArray>()
        val failure = runCatching {
            copyYuvPlanes(ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4)), ByteBuffer.wrap(byteArrayOf(5)),
                ByteBuffer.wrap(byteArrayOf(6))) { y, u, v ->
                bytes = listOf(y, u, v)
                throw error
            }
        }.exceptionOrNull()
        assertSame(error, failure)
        assertEquals(3, bytes.size)
        assertTrue(bytes.all { plane -> plane.isNotEmpty() && plane.all { it == 0.toByte() } })
    }

    @Test
    fun cancelledOrDisconnectedReaderWipesLateCopyWithoutTouchingTheDeliveredFrame() = runTest {
        val delivered = CompletableDeferred<CapturedYuvFrame>()
        val frame = copyTestFrame()
        delivered.publishFrame(frame)
        val cancelled = CompletableDeferred<CapturedYuvFrame>().also { it.cancel() }
        val disconnected = CompletableDeferred<CapturedYuvFrame>().also {
            it.completeExceptionally(IllegalStateException("disconnected"))
        }
        for (completed in listOf(cancelled, disconnected, delivered)) {
            val late = copyTestFrame()
            completed.publishFrame(late)
            assertArrayEquals(ByteArray(4), late.yPlane)
            assertArrayEquals(ByteArray(1), late.uPlane)
            assertArrayEquals(ByteArray(1), late.vPlane)
        }
        assertSame(frame, delivered.await())
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), frame.yPlane)
        assertArrayEquals(byteArrayOf(5), frame.uPlane)
        assertArrayEquals(byteArrayOf(6), frame.vPlane)
        frame.clear()
    }

    @Test
    fun chooseOptimalAeFpsRangePrefersFixed30AndHighestLowerUnderCap() {
        assertNull(chooseOptimalAeFpsRange(emptyList()))
        assertNull(chooseOptimalAeFpsRange(listOf(0 to 30, 30 to 15)))

        assertEquals(
            30 to 30,
            chooseOptimalAeFpsRange(listOf(7 to 30, 15 to 15, 15 to 30, 24 to 24, 30 to 30, 60 to 60))
        )
        assertEquals(
            24 to 30,
            chooseOptimalAeFpsRange(listOf(7 to 30, 15 to 30, 24 to 30, 30 to 60))
        )
        assertEquals(
            24 to 24,
            chooseOptimalAeFpsRange(listOf(10 to 24, 15 to 24, 24 to 24, 15 to 15))
        )
        assertEquals(
            60 to 60,
            chooseOptimalAeFpsRange(listOf(30 to 60, 60 to 60))
        )
    }

    @Test
    fun asyncCameraCloserOverlapsInferenceWithCloseAndSerializesNextCapture() = runTest {
        val closer = AsyncCameraCloser(backgroundScope)
        val events = mutableListOf<String>()
        val releaseClose1 = CompletableDeferred<Unit>()
        var closedCallbacks = 0

        val frame1 = closer.runSerialized { scheduleTeardown ->
            events.add("open-1")
            scheduleTeardown {
                events.add("close-1-start")
                releaseClose1.await()
                events.add("close-1-end")
                closedCallbacks++
            }
            "frame-1"
        }

        // Caller gets the copied frame and runs AI inference BEFORE CameraDevice.close() completes.
        assertEquals("frame-1", frame1)
        assertEquals(0, closedCallbacks)
        events.add("infer-1")
        runCurrent()
        assertEquals(listOf("open-1", "infer-1", "close-1-start"), events)
        assertEquals(0, closedCallbacks)

        // Next capture must strictly wait until shot #1's async teardown has finished.
        val shot2 = async {
            closer.runSerialized { scheduleTeardown ->
                events.add("open-2")
                scheduleTeardown {
                    events.add("close-2-end")
                    closedCallbacks++
                }
                "frame-2"
            }
        }
        runCurrent()
        assertFalse("Shot #2 must not open camera before shot #1 close finishes", "open-2" in events)

        releaseClose1.complete(Unit)
        assertEquals("frame-2", shot2.await())
        advanceUntilIdle()

        assertEquals(
            listOf("open-1", "infer-1", "close-1-start", "close-1-end", "open-2", "close-2-end"),
            events
        )
        assertEquals(2, closedCallbacks)
    }

    @Test
    fun asyncCameraCloserFinishesInFlightTeardownOnPostScheduleCancellation() = runTest {
        val closer = AsyncCameraCloser(backgroundScope)
        val events = mutableListOf<String>()
        val scheduled = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()

        val job = launch {
            closer.runSerialized { scheduleTeardown ->
                scheduleTeardown {
                    delay(50)
                    events.add("close-1-end")
                }
                scheduled.complete(Unit)
                gate.await()
            }
        }
        scheduled.await()
        job.cancel()
        advanceTimeBy(49)
        runCurrent()
        assertFalse("Cancelled capture must wait for in-flight teardown before completing", job.isCompleted)

        advanceTimeBy(1)
        runCurrent()

        assertTrue(job.isCancelled)
        assertTrue(job.isCompleted)
        assertEquals(listOf("close-1-end"), events)
    }

    @Test
    fun singleFrameLowLightExposureRelaxesFpsFloorAndExtendsAeWait() {
        assertEquals(30 to 30, resolveSingleFrameAeFpsRange(30 to 30, 10 to 30, preferLowLightExposure = false))
        assertEquals(10 to 30, resolveSingleFrameAeFpsRange(30 to 30, 10 to 30, preferLowLightExposure = true))
        assertEquals(8 to 24, resolveSingleFrameAeFpsRange(30 to 30, 8 to 24, preferLowLightExposure = true))
        // Low-light ranges capped below 24 fps would add bright-room latency, so fall back to targetFpsRange.
        assertEquals(30 to 30, resolveSingleFrameAeFpsRange(30 to 30, 8 to 15, preferLowLightExposure = true))
        assertEquals(30 to 30, resolveSingleFrameAeFpsRange(30 to 30, null, preferLowLightExposure = true))
        assertNull(resolveSingleFrameAeFpsRange(null, null, preferLowLightExposure = true))

        assertEquals(260L, resolveSingleFrameAeMaxWaitMs(260L, preferLowLightExposure = false))
        assertEquals(LOW_LIGHT_SINGLE_FRAME_AE_MAX_WAIT_MS, resolveSingleFrameAeMaxWaitMs(260L, preferLowLightExposure = true))
        assertEquals(500L, resolveSingleFrameAeMaxWaitMs(500L, preferLowLightExposure = true))
    }

    @Test
    fun singleShotSelectsResponsiveRangeEvenWithSlowerBurstModes() {
        val mixed = listOf(5 to 15, 30 to 30, 15 to 30)
        assertEquals(30 to 30, chooseOptimalAeFpsRange(mixed))
        assertEquals(5 to 15, chooseLowLightRescueAeFpsRange(mixed))
        for (ranges in listOf(mixed, mixed.reversed())) {
            assertEquals(15 to 30, chooseLowLightSingleAeFpsRange(ranges))
            assertEquals(8 to 24, chooseLowLightSingleAeFpsRange(ranges + (8 to 24)))
        }
        assertEquals(30 to 30, chooseLowLightSingleAeFpsRange(listOf(5 to 15, 30 to 30)))
        assertEquals(15 to 15, chooseLowLightSingleAeFpsRange(listOf(5 to 15, 15 to 15)))
        assertNull(chooseLowLightSingleAeFpsRange(emptyList()))
    }

    @Test
    fun chooseOptimalLowResPairPrefersFullSensorAspectOverNarrowCropsWithoutJumpingToHeavyModes() {
        assertEquals(320 to 240, chooseOptimalLowResPair(emptyList(), activeArrayAspectRatio = 4f / 3f))

        // On a 4:3 sensor, full-FOV 4:3 beats same-width 16:9 narrow crops.
        assertEquals(640 to 480, chooseOptimalLowResPair(listOf(640 to 360, 640 to 480), activeArrayAspectRatio = 4f / 3f))
        assertEquals(480 to 360, chooseOptimalLowResPair(listOf(480 to 270, 480 to 360), activeArrayAspectRatio = 4f / 3f))
        assertEquals(480 to 360, chooseOptimalLowResPair(listOf(480 to 270, 480 to 360), activeArrayAspectRatio = 3f / 4f))
        assertEquals(480 to 360, chooseOptimalLowResPair(listOf(320 to 180, 480 to 360), activeArrayAspectRatio = 4f / 3f))

        // Penalty stays mild and never forces a jump to heavyweight HD modes.
        assertEquals(320 to 180, chooseOptimalLowResPair(listOf(320 to 180, 1280 to 960), activeArrayAspectRatio = 4f / 3f))

        // On a native 16:9 sensor, 16:9 is full FOV and remains preferred.
        assertEquals(640 to 360, chooseOptimalLowResPair(listOf(640 to 360, 640 to 480), activeArrayAspectRatio = 16f / 9f))

        // Null or invalid sensor ratios preserve the single-arg legacy scoring verbatim.
        val legacy = chooseOptimalLowResPair(listOf(640 to 360, 640 to 480), activeArrayAspectRatio = null)
        for (invalid in listOf(0f, -1.5f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertEquals(legacy, chooseOptimalLowResPair(listOf(640 to 360, 640 to 480), activeArrayAspectRatio = invalid))
        }
    }

    @Test
    fun copyYuvBuffersExcludesTrailingAllocationWithoutChangingVisiblePixelsOrStride() {
        fun plane(offset: Int) = ByteBuffer.wrap(ByteArray(4096) { it.toByte() }).apply { position(offset) }
        for (missingChroma in listOf(false, true)) {
            val y = plane(1)
            val u = plane(17)
            val v = plane(18)
            val frame = copyYuvBuffers(
                5, 3, y, 8, 1, u, 8, 2, if (missingChroma) null else v, 8, 2
            ) { luma, cb, cr, row, pixel ->
                CapturedYuvFrame("1", 5, 3, 270, luma, cb, cr, 8, row, pixel, 80L)
            }
            assertArrayEquals(ByteArray(21) { (it + 1).toByte() }, frame.yPlane)
            if (missingChroma) {
                assertArrayEquals(ByteArray(6) { 128.toByte() }, frame.uPlane)
                assertArrayEquals(frame.uPlane, frame.vPlane)
            } else {
                assertEquals(8, frame.uvRowStride)
                assertEquals(2, frame.uvPixelStride)
                assertArrayEquals(ByteArray(13) { (it + 17).toByte() }, frame.uPlane)
                assertArrayEquals(ByteArray(13) { (it + 18).toByte() }, frame.vPlane)
            }
            frame.clear()
        }
    }

    @Test
    fun copyYuvBuffersDegradesGracefullyToNeutralChromaWhenUvIsMalformed() {
        // 1. Normal path keeps exact U/V bytes and strides.
        val normal = copyYuvBuffers(
            width = 4, height = 2,
            yBuffer = ByteBuffer.wrap(byteArrayOf(10, 20, 30, 40, 50, 60, 70, 80)), yRowStride = 4, yPixelStride = 1,
            uBuffer = ByteBuffer.wrap(byteArrayOf(11, 0, 22)), uRowStride = 4, uPixelStride = 2,
            vBuffer = ByteBuffer.wrap(byteArrayOf(33, 0, 44)), vRowStride = 4, vPixelStride = 2
        ) { y, u, v, uvRowStride, uvPixelStride ->
            CapturedYuvFrame("1", 4, 2, 270, y, u, v, 4, uvRowStride, uvPixelStride, 50L)
        }
        assertArrayEquals(byteArrayOf(10, 20, 30, 40, 50, 60, 70, 80), normal.yPlane)
        assertArrayEquals(byteArrayOf(11, 0, 22), normal.uPlane)
        assertArrayEquals(byteArrayOf(33, 0, 44), normal.vPlane)
        assertEquals(4, normal.uvRowStride)
        assertEquals(2, normal.uvPixelStride)

        // 2. Valid Y with mismatched UV strides, truncated V buffer, or missing UV planes degrades to 128 neutral chroma.
        val oddY = ByteArray(5 * 3) { (it + 1).toByte() }
        val malformedCases = listOf(
            // Mismatched UV rowStride
            copyYuvBuffers(
                width = 5, height = 3,
                yBuffer = ByteBuffer.wrap(oddY), yRowStride = 5, yPixelStride = 1,
                uBuffer = ByteBuffer.wrap(ByteArray(6) { 9 }), uRowStride = 3, uPixelStride = 1,
                vBuffer = ByteBuffer.wrap(ByteArray(8) { 9 }), vRowStride = 4, vPixelStride = 1
            ) { y, u, v, uvRowStride, uvPixelStride ->
                CapturedYuvFrame("1", 5, 3, 270, y, u, v, 5, uvRowStride, uvPixelStride, 50L)
            },
            // Truncated V plane
            copyYuvBuffers(
                width = 5, height = 3,
                yBuffer = ByteBuffer.wrap(oddY), yRowStride = 5, yPixelStride = 1,
                uBuffer = ByteBuffer.wrap(ByteArray(6) { 9 }), uRowStride = 3, uPixelStride = 1,
                vBuffer = ByteBuffer.wrap(ByteArray(2) { 9 }), vRowStride = 3, vPixelStride = 1
            ) { y, u, v, uvRowStride, uvPixelStride ->
                CapturedYuvFrame("1", 5, 3, 270, y, u, v, 5, uvRowStride, uvPixelStride, 50L)
            },
            // Missing U/V buffers
            copyYuvBuffers(
                width = 5, height = 3,
                yBuffer = ByteBuffer.wrap(oddY), yRowStride = 5, yPixelStride = 1,
                uBuffer = null, uRowStride = 0, uPixelStride = 0,
                vBuffer = null, vRowStride = 0, vPixelStride = 0
            ) { y, u, v, uvRowStride, uvPixelStride ->
                CapturedYuvFrame("1", 5, 3, 270, y, u, v, 5, uvRowStride, uvPixelStride, 50L)
            }
        )
        val expectedNeutral = ByteArray(3 * 2) { 128.toByte() }
        for (degraded in malformedCases) {
            assertArrayEquals(oddY, degraded.yPlane)
            assertArrayEquals(expectedNeutral, degraded.uPlane)
            assertArrayEquals(expectedNeutral, degraded.vPlane)
            assertEquals(3, degraded.uvRowStride)
            assertEquals(1, degraded.uvPixelStride)
        }

        // 3. Invalid Y plane must still fail fast.
        val badY = runCatching {
            copyYuvBuffers(
                width = 4, height = 2,
                yBuffer = ByteBuffer.wrap(ByteArray(4)), yRowStride = 4, yPixelStride = 1,
                uBuffer = ByteBuffer.wrap(ByteArray(2)), uRowStride = 2, uPixelStride = 1,
                vBuffer = ByteBuffer.wrap(ByteArray(2)), vRowStride = 2, vPixelStride = 1
            ) { y, u, v, uvRowStride, uvPixelStride ->
                CapturedYuvFrame("1", 4, 2, 270, y, u, v, 4, uvRowStride, uvPixelStride, 50L)
            }
        }.exceptionOrNull()
        assertTrue(badY is IllegalArgumentException)

        // 4. Failure during assembly on the degraded path still scrubs every allocated plane.
        var capturedPlanes = emptyList<ByteArray>()
        val assembleFailure = IllegalStateException("metadata lost")
        val thrown = runCatching {
            copyYuvBuffers(
                width = 4, height = 2,
                yBuffer = ByteBuffer.wrap(ByteArray(8) { 77 }), yRowStride = 4, yPixelStride = 1,
                uBuffer = null, uRowStride = 0, uPixelStride = 0,
                vBuffer = null, vRowStride = 0, vPixelStride = 0
            ) { y, u, v, _, _ ->
                capturedPlanes = listOf(y, u, v)
                throw assembleFailure
            }
        }.exceptionOrNull()
        assertSame(assembleFailure, thrown)
        assertEquals(3, capturedPlanes.size)
        assertTrue(capturedPlanes.all { plane -> plane.isNotEmpty() && plane.all { it == 0.toByte() } })
    }

    @Test
    fun resolveEffectiveSensorOrientationDeg_compensatesHalRotateAndCropAndFormatsLabels() {
        assertEquals(270, resolveEffectiveSensorOrientationDeg(270, null))
        assertEquals(270, resolveEffectiveSensorOrientationDeg(270, HAL_ROTATE_AND_CROP_NONE))
        assertEquals(270, resolveEffectiveSensorOrientationDeg(270, HAL_ROTATE_AND_CROP_AUTO))
        assertEquals(180, resolveEffectiveSensorOrientationDeg(270, HAL_ROTATE_AND_CROP_90))
        assertEquals(90, resolveEffectiveSensorOrientationDeg(270, HAL_ROTATE_AND_CROP_180))
        assertEquals(0, resolveEffectiveSensorOrientationDeg(270, HAL_ROTATE_AND_CROP_270))
        assertEquals(0, resolveEffectiveSensorOrientationDeg(90, HAL_ROTATE_AND_CROP_90))
        assertEquals(270, resolveEffectiveSensorOrientationDeg(0, HAL_ROTATE_AND_CROP_90))

        assertNull(formatHalRotateAndCropLabel(null))
        assertEquals("NONE", formatHalRotateAndCropLabel(HAL_ROTATE_AND_CROP_NONE))
        assertEquals("90°", formatHalRotateAndCropLabel(HAL_ROTATE_AND_CROP_90))
        assertEquals("180°", formatHalRotateAndCropLabel(HAL_ROTATE_AND_CROP_180))
        assertEquals("270°", formatHalRotateAndCropLabel(HAL_ROTATE_AND_CROP_270))
        assertEquals("AUTO", formatHalRotateAndCropLabel(HAL_ROTATE_AND_CROP_AUTO))
    }

    @Test
    fun aeFrameSelector_waitForMetadataBeforeEarlyStop_holdsHealthyFrame2UntilResultPopulatesHalMetadata() {
        val selector = TestSelector(waitForMetadataBeforeEarlyStop = true)
        val frame1 = TestImage(stamp = 100L, luma = 120f)
        val frame2 = TestImage(stamp = 200L, luma = 120f)

        assertNull(selector.onImage(frame1, elapsedMs = 20L))
        assertEquals(1, frame1.closes)

        // Bright healthy Frame #2 arrives BEFORE any TotalCaptureResult: hold pending instead of copying
        // with stale/null activePhysicalId and SCALER_ROTATE_AND_CROP metadata!
        assertNull(selector.onImage(frame2, elapsedMs = 55L))
        assertTrue(selector.hasPending)
        assertEquals(0, frame2.closes)
        assertTrue(selector.copies.isEmpty())

        // Stale Frame #1 metadata (stamp=100L < pendingTimestamp=200L) must NOT prematurely flush Frame #2!
        assertNull(selector.onResult(sensorTimestampNs = 100L, aeState = null))
        assertTrue(selector.hasPending)
        assertEquals(0, frame2.closes)

        // Exact matching Frame #2 metadata (stamp=200L) flushes Frame #2 immediately!
        val copied = selector.onResult(sensorTimestampNs = 200L, aeState = null)
        assertNotNull(copied)
        assertEquals(listOf(frame2), selector.copies)
        assertEquals(1, frame2.closes)
        assertFalse(selector.hasPending)
        selector.close()

        // Legacy HAL with null SENSOR_TIMESTAMP still flushes immediately once first metadata arrives.
        val legacySelector = TestSelector(waitForMetadataBeforeEarlyStop = true)
        val f1 = TestImage(stamp = 100L, luma = 120f)
        val f2 = TestImage(stamp = 200L, luma = 120f)
        assertNull(legacySelector.onImage(f1, elapsedMs = 20L))
        assertNull(legacySelector.onImage(f2, elapsedMs = 55L))
        assertNotNull(legacySelector.onResult(sensorTimestampNs = null, aeState = null))
        legacySelector.close()
    }

    @Test
    fun darkRescueBurstSelector_backfillsConsistentHalMetadataAcrossAllCollectedFrames() {
        var resolvedSensorDeg = 270
        var metadataSeen = false
        val selector = object : DarkRescueBurstSelector<TestImage, Unit>(
            targetFrames = 2,
            maxFrames = 4,
            totalBudgetMs = 850L
        ) {
            override fun timestamp(image: TestImage) = image.stamp
            override fun readPlanes(image: TestImage) = Unit
            override fun sampleStats(image: TestImage, planes: Unit) =
                YPlaneGridStats(meanLuma = image.luma, medianLuma = image.luma, p95Luma = 40, maxLuma = 60)
            override fun annotateFrameMetadata(frame: CapturedYuvFrame, stamp: Long): CapturedYuvFrame =
                if (!metadataSeen || frame.sensorOrientationDeg == resolvedSensorDeg) frame
                else frame.copy(sensorOrientationDeg = resolvedSensorDeg)
            override fun copyFrame(image: TestImage, planes: Unit) = CapturedYuvFrame(
                cameraId = "1",
                width = 4,
                height = 4,
                sensorOrientationDeg = resolvedSensorDeg,
                yPlane = ByteArray(16) { 20 },
                uPlane = ByteArray(4) { 128.toByte() },
                vPlane = ByteArray(4) { 128.toByte() },
                yRowStride = 4,
                uvRowStride = 2,
                uvPixelStride = 1,
                captureDurationMs = 10L
            )
        }
        // Warm-up frame #1
        assertNull(selector.onImage(TestImage(stamp = 100L, luma = 20f), 20L, 20L))
        // Frame #2 arrives BEFORE TotalCaptureResult -> initially copied with base 270°
        assertNull(selector.onImage(TestImage(stamp = 200L, luma = 20f), 60L, 60L))
        // TotalCaptureResult arrives revealing HAL rotated output -> effective sensorOrientationDeg = 0°
        resolvedSensorDeg = 0
        metadataSeen = true
        assertNull(selector.onResult(sensorTimestampNs = 200L, aeState = null, exposureTimeNs = 33_000_000L, iso = 800))
        // Frame #3 completes the 2-frame burst; BOTH frames must carry consistent sensorOrientationDeg = 0°!
        val burst = selector.onImage(TestImage(stamp = 300L, luma = 20f), 110L, 110L)
        assertNotNull(burst)
        assertEquals(2, burst!!.frames.size)
        assertTrue(
            "All burst frames must share consistent HAL-corrected sensorOrientationDeg=0°, got ${burst.frames.map { it.sensorOrientationDeg }}",
            burst.frames.all { it.sensorOrientationDeg == 0 }
        )
        selector.close()
    }

    @Test
    fun delayedHealthyImageWaitsForItsOwnGeometryEvenWhenNewerResultArrived() {
        for (resultFirst in listOf(true, false)) {
            TestSelector(waitForMetadataBeforeEarlyStop = true).use { selector ->
                assertNull(selector.onImage(TestImage(stamp = 100L, luma = 120f), 20L))
                if (resultFirst) assertNull(selector.onResult(300L, null))
                val target = TestImage(stamp = 200L, luma = 120f)
                assertNull(selector.onImage(target, 60L))
                if (!resultFirst) assertNull(selector.onResult(300L, null))
                assertTrue(selector.hasPending)
                assertNotNull(selector.onResult(200L, null))
                assertEquals(1, target.closes)
            }
        }
    }

    @Test
    fun physicalCameraAndRotationAreMatchedByExposureTime() {
        val history = ExposureGeometryHistory(270) { id, _ -> if (id == "A") 90 else 270 }
        history.record(200, "A", HAL_ROTATE_AND_CROP_90)
        history.record(400, "B", HAL_ROTATE_AND_CROP_180)
        history.record(300, "A", HAL_ROTATE_AND_CROP_NONE)
        assertEquals(270, history.at(100).degrees)
        assertNull(history.at(100).physicalId)
        assertEquals(0, history.at(200).degrees)
        assertEquals("A", history.at(200).physicalId)
        assertEquals(90, history.at(300).degrees)
        assertEquals("B", history.at(400).physicalId)
        assertEquals("B", history.at(500).physicalId)
        assertEquals(90, history.at(500).degrees)
        history.record(500, null, HAL_ROTATE_AND_CROP_NONE)
        assertEquals("B", history.at(500).physicalId)
        assertEquals(270, history.at(500).degrees)
        history.record(null, "B", HAL_ROTATE_AND_CROP_270)
        assertEquals(0, history.at(0).degrees)
        assertEquals(90, history.at(400).degrees)
    }

    @Test
    fun pendingHealthyExposureSurvivesUnsettledReplacementUntilExactResultOrDeadline() {
        for (resultFirst in listOf(true, false)) for (exact in listOf(true, false)) {
            TestSelector(waitForMetadataBeforeEarlyStop = true).use { selector ->
                assertNull(selector.onImage(TestImage(10L), 30L))
                val healthy = TestImage(20L, 120f)
                val rejected = TestImage(30L, 4f)
                assertNull(selector.onImage(healthy, 60L))
                val searching = CaptureResult.CONTROL_AE_STATE_SEARCHING
                if (resultFirst) assertNull(selector.onResult(30L, searching))
                assertNull(selector.onImage(rejected, 90L))
                if (!resultFirst) assertNull(selector.onResult(30L, searching))
                assertEquals(1, rejected.closes)
                assertEquals(0, healthy.closes)
                assertTrue(selector.copies.isEmpty())
                val selected = if (exact) selector.onResult(20L, null) else selector.flushPending()
                checkNotNull(selected).clear()
                assertEquals(listOf(healthy), selector.copies)
                assertEquals(1, healthy.closes)
                assertNull(selector.flushPending())
            }
        }
    }

    @Test
    fun pendingGeometryNeverExtendsCapsAndNewUsableExposureStillWins() {
        for (last in listOf(3, 5)) for (bright in listOf(true, false)) {
            TestSelector(waitForMetadataBeforeEarlyStop = true).use { selector ->
                assertNull(selector.onImage(TestImage(10L), 30L))
                val healthy = TestImage(20L, 120f)
                assertNull(selector.onImage(healthy, 60L))
                for (n in 3 until last) {
                    val dark = TestImage(n * 10L, 5f)
                    assertNull(selector.onImage(dark, n * 30L))
                    assertEquals(1, dark.closes)
                }
                val finalImage = TestImage(last * 10L, if (bright) 90f else 245f)
                checkNotNull(selector.onImage(finalImage, if (last == 3) 260L else 150L)).clear()
                assertEquals(listOf(if (bright) finalImage else healthy), selector.copies)
                assertEquals(1, finalImage.closes)
                assertEquals(1, healthy.closes)
                assertFalse(selector.hasPending)
            }
        }
        TestSelector(waitForMetadataBeforeEarlyStop = true).use { selector ->
            assertNull(selector.onImage(TestImage(10L), 30L))
            val healthy = TestImage(20L, 120f)
            val confirmed = TestImage(30L, 5f)
            assertNull(selector.onImage(healthy, 60L))
            assertNull(selector.onResult(30L, CaptureResult.CONTROL_AE_STATE_CONVERGED))
            checkNotNull(selector.onImage(confirmed, 90L)).clear()
            assertEquals(listOf(confirmed), selector.copies)
            assertEquals(1, healthy.closes)
            assertEquals(1, confirmed.closes)
        }
    }

    @Test
    fun darkRescueBurstSelector_preservesAlreadyExactFrameGeometryAfterRingEviction() {
        val history = ExposureGeometryHistory(270) { id, _ -> if (id == "inner") 90 else 270 }
        val selector = object : DarkRescueBurstSelector<TestImage, Unit>(
            targetFrames = 2,
            maxFrames = 5,
            totalBudgetMs = 850L
        ) {
            override fun timestamp(image: TestImage) = image.stamp
            override fun readPlanes(image: TestImage) = Unit
            override fun sampleStats(image: TestImage, planes: Unit) =
                YPlaneGridStats(meanLuma = image.luma, medianLuma = image.luma, p95Luma = 25, maxLuma = 45)
            override fun annotateFrameMetadata(frame: CapturedYuvFrame, stamp: Long): CapturedYuvFrame =
                history.at(stamp).annotate(frame)
            override fun copyFrame(image: TestImage, planes: Unit) = CapturedYuvFrame(
                cameraId = "0",
                width = 4,
                height = 4,
                sensorOrientationDeg = 270,
                yPlane = ByteArray(16) { 20 },
                uPlane = ByteArray(4) { 128.toByte() },
                vPlane = ByteArray(4) { 128.toByte() },
                yRowStride = 4,
                uvRowStride = 2,
                uvPixelStride = 1,
                captureDurationMs = 10L
            )
        }

        // Warm-up frame #1
        assertNull(selector.onImage(TestImage(stamp = 100L, luma = 18f), 20L, 20L))
        // Frame #2 arrives and receives its exact physical lens ("inner", 90 deg)
        assertNull(selector.onImage(TestImage(stamp = 200L, luma = 18f), 60L, 60L))
        history.record(200L, "inner", HAL_ROTATE_AND_CROP_NONE)
        assertNull(selector.onResult(sensorTimestampNs = 200L, aeState = null, exposureTimeNs = 40_000_000L, iso = 1600))

        // 20 subsequent repeating results evict stamp=200L from the 16-slot ExposureGeometryHistory ring!
        for (i in 1..20) {
            val ts = 200L + i * 33L
            history.record(ts, "outer", HAL_ROTATE_AND_CROP_180)
            assertNull(selector.onResult(sensorTimestampNs = ts, aeState = null))
        }

        // Frame #3 completes the burst: frame #2 MUST retain its already-exact "inner"/90 deg geometry
        // instead of being overwritten back to base (null/270 deg) inside finish().
        val burst = selector.onImage(TestImage(stamp = 200L + 20 * 33L, luma = 18f), 400L, 400L)
        assertNotNull(burst)
        assertEquals(2, burst!!.frames.size)
        assertEquals("inner", burst.frames[0].activePhysicalCameraId)
        assertEquals(90, burst.frames[0].sensorOrientationDeg)
        assertEquals("outer", burst.frames[1].activePhysicalCameraId)
        assertEquals(90, burst.frames[1].sensorOrientationDeg) // 270 + 180 mod 360 = 90
        selector.close()
    }
}
