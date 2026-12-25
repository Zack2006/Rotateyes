// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.camera

import dev.rotateyes.core.model.FrontCameraInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RescueCameraGateTest {
    @Test
    fun aFreeOppositeLensNeverAuthorizesTheBusySourceOrBypassesAReappearingPin() {
        val cover = FrontCameraInfo("cover", 270, true)
        val inner = FrontCameraInfo("inner", 90, false)
        assertFalse(RescueCameraGate.matches(listOf(cover, inner), "inner", ""))
        assertFalse(RescueCameraGate.matches(listOf(cover), "inner", ""))
        assertFalse(RescueCameraGate.matches(listOf(cover, inner), "cover", "inner"))
        assertTrue(RescueCameraGate.matches(listOf(cover), "cover", "removed"))
        assertTrue(RescueCameraGate.matches(listOf(cover, inner), "cover", "cover"))
    }

    @Test
    fun ownReleaseWakesExactlyOnceAndRechecksOnlyTheOriginalLens() = runTest {
        val gate = RescueCameraGate()
        gate.started("outer")
        gate.available("outer") // initial CameraManager registration
        gate.unavailable("outer")
        var ready = false
        var reads = 0
        val request = async { gate.await("outer", 0) { reads++; ready } }
        runCurrent()
        delay(20)
        gate.available("inner")
        assertFalse(request.isCompleted)
        assertFalse(gate.await("outer", 0) { false }) // no second waiter
        delay(10)
        ready = true
        gate.available("outer")
        assertTrue(request.await())
        assertEquals(30L, testScheduler.currentTime)
        assertEquals(2, reads)
        gate.unavailable("outer")
        assertFalse(gate.await("outer", 0) { false }) // new external owner
        assertEquals(30L, testScheduler.currentTime)
    }

    @Test
    fun unrelatedOrExpiredBusyEdgesNeverSpendTheReleaseGracePeriod() = runTest {
        val gate = RescueCameraGate()
        gate.started("outer")
        assertTrue(gate.await("outer", 0) { true })
        gate.unavailable("inner")
        assertFalse(gate.await("inner", 0) { false })
        gate.unavailable("outer")
        assertFalse(gate.await("outer", 120) { false })
        assertEquals(0L, testScheduler.currentTime)
        assertFalse(gate.await("outer", 85) { false })
        assertEquals(35L, testScheduler.currentTime)
    }

    @Test
    fun cancelPauseAndCameraReplacementDoNotLeakOrReauthorizeAnOldWaiter() = runTest {
        val gate = RescueCameraGate()
        gate.started("outer")
        gate.unavailable("outer")
        val cancelled = async { gate.await("outer", 0) { false } }
        runCurrent()
        cancelled.cancel()
        cancelled.join()
        val paused = async { gate.await("outer", 5) { false } }
        runCurrent()
        assertFalse(paused.isCompleted)
        gate.reset()
        assertFalse(paused.await())
        gate.started("outer")
        gate.unavailable("outer")
        val replaced = async { gate.await("outer", 0) { false } }
        runCurrent()
        gate.started("inner")
        gate.available("outer")
        assertFalse(replaced.await())
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun timeoutAndReleaseWithoutAStillUsableLensFailClosed() = runTest {
        val gate = RescueCameraGate()
        gate.started("outer")
        gate.unavailable("outer")
        assertFalse(gate.await("outer", 0) { false })
        assertEquals(120L, testScheduler.currentTime)
        gate.started("outer")
        gate.unavailable("outer")
        val request = async { gate.await("outer", 0) { false } }
        runCurrent()
        gate.available("outer")
        assertFalse(request.await())
        assertEquals(120L, testScheduler.currentTime)
    }
}
