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
