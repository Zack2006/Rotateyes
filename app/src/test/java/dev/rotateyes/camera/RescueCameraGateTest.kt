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

    @Test
    fun previousFoldableLensHasIndependentReleaseAndItsOriginalDeadline() = runTest {
        val gate = RescueCameraGate()
        val first = gate.started("cover")
        gate.unavailable("cover")
        val second = gate.started("inner")
        gate.unavailable("inner")
        assertEquals("inner", gate.mostRecentBusyLens())
        gate.ended("cover", first, 10)
        gate.ended("inner", second, 80)
        val elapsed = gate.elapsedSinceClose("cover", 105)
        assertEquals(95L, elapsed)
        assertEquals(25L, gate.elapsedSinceClose("inner", 105))
        var ready = false
        val pending = async { gate.await("cover", elapsed) { ready } }
        runCurrent()
        gate.available("inner")
        assertEquals("cover", gate.mostRecentBusyLens())
        delay(20)
        assertFalse(pending.isCompleted)
        ready = true
        gate.available("cover")
        assertTrue(pending.await())
        assertEquals(20L, testScheduler.currentTime)
        gate.unavailable("cover")
        assertFalse(gate.await("cover", 0) { false })
        assertEquals(20L, testScheduler.currentTime)
    }

    @Test
    fun reassignmentDiscardsOldCloseAndAnAlreadyDeliveredRelease() = runTest {
        val gate = RescueCameraGate()
        val old = gate.started("cover")
        gate.unavailable("cover")
        gate.started("cover")
        gate.ended("cover", old, 180L)
        gate.unavailable("cover") // repeated edge without an intervening available callback
        assertEquals(0L, gate.elapsedSinceClose("cover", 250))
        var ready = false
        val pending = async { gate.await("cover", 0) { ready } }
        runCurrent()
        assertFalse(pending.isCompleted)
        ready = true
        gate.available("cover")
        gate.started("inner")
        assertFalse(pending.await())
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun aThirdDistinctLensCannotKeepOldBusyEdgesAlive() = runTest {
        val gate = RescueCameraGate()
        for (id in listOf("cover", "inner", "other")) {
            gate.started(id)
            gate.unavailable(id)
        }
        assertFalse(gate.await("cover", 0) { false })
        gate.reset()
        assertFalse(gate.await("inner", 0) { false })
        assertFalse(gate.await("other", 0) { false })
        assertEquals(0L, testScheduler.currentTime)
    }
}
