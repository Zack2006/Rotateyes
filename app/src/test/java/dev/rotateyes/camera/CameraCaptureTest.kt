// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.camera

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
        assertFalse(tracker.isConvergedForImage(1000L))
        assertFalse(tracker.isConvergedForImage(0L))

        // Non-converged states (SEARCHING, FLASH_REQUIRED, INACTIVE, null) must NEVER authorize early stop.
        tracker.recordResult(1000L, android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_SEARCHING)
        tracker.recordResult(1001L, android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED)
        tracker.recordResult(1002L, android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_PRECAPTURE)
        tracker.recordResult(1003L, null)
        tracker.recordResult(null, android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_CONVERGED)
        assertFalse(tracker.isConvergedForImage(1000L))
        assertFalse(tracker.isConvergedForImage(1001L))
        assertFalse(tracker.isConvergedForImage(1002L))
        assertFalse(tracker.isConvergedForImage(1003L))

        // Exact CONVERGED / LOCKED timestamp matches ONLY its own image timestamp (immune to cross-frame race).
        tracker.recordResult(2000L, android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_CONVERGED)
        tracker.recordResult(3000L, android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_LOCKED)
        assertTrue(tracker.isConvergedForImage(2000L))
        assertTrue(tracker.isConvergedForImage(3000L))
        assertFalse(tracker.isConvergedForImage(2001L))
        assertFalse(tracker.isConvergedForImage(4000L))

        // Ring evicts oldest entries cleanly after 8 converged timestamps.
        for (i in 1..8) {
            tracker.recordResult(10_000L + i, android.hardware.camera2.CaptureResult.CONTROL_AE_STATE_CONVERGED)
        }
        assertFalse(tracker.isConvergedForImage(2000L))
        assertTrue(tracker.isConvergedForImage(10_001L))
        assertTrue(tracker.isConvergedForImage(10_008L))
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
}
