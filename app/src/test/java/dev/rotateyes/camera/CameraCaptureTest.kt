// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.camera

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeoutException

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
}
