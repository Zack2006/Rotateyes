// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.recovery

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundStartGateTest {
    @Test fun concurrentEntryPointsShareOneDispatchAndWaitForSamePromotion() = runTest {
        val gate = ForegroundStartGate { testScheduler.currentTime }
        var starts = 0
        gate.dispatch { starts++ }
        val first = async { gate.awaitPromotion() }
        runCurrent()
        repeat(50) { gate.dispatch { starts++ } }
        val second = async { gate.awaitPromotion() }
        advanceTimeBy(150)
        assertTrue(gate.inFlight)
        assertEquals(1, starts)
        gate.complete(1L, true)
        assertTrue(first.await())
        assertTrue(second.await())
        assertFalse(gate.inFlight)
    }

    @Test fun timeoutMeasuredFromDispatchDoesNotBlockRetry() = runTest {
        val gate = ForegroundStartGate { testScheduler.currentTime }
        gate.dispatch {}
        advanceTimeBy(ForegroundStartGate.TIMEOUT_MS - 10)
        assertFalse(gate.awaitPromotion())
        assertEquals(ForegroundStartGate.TIMEOUT_MS, testScheduler.currentTime)
        assertFalse(gate.inFlight)
        gate.dispatch {}
        assertTrue(gate.inFlight)
        val task = async { gate.awaitPromotion() }
        runCurrent()
        assertFalse(gate.complete(1L, false))
        assertTrue(gate.inFlight)
        assertFalse(task.isCompleted)
        assertTrue(gate.complete(2L, true))
        assertTrue(task.await())
    }

    @Test fun deniedDispatchOrStopNeverKeepsAnOrphanWaiter() = runTest {
        val gate = ForegroundStartGate { testScheduler.currentTime }
        assertThrows(SecurityException::class.java) { gate.dispatch { throw SecurityException() } }
        assertFalse(gate.inFlight)
        assertFalse(gate.awaitPromotion())
        gate.dispatch {}
        val waiting = async { gate.awaitPromotion() }
        runCurrent()
        gate.complete(2L, false)
        assertFalse(waiting.await())
        gate.dispatch {}
        assertTrue(gate.inFlight)
        gate.complete(3L, true)
        assertFalse(gate.inFlight)
    }

    @Test fun cancellingOneUiDoesNotCancelSharedRequest() = runTest {
        val gate = ForegroundStartGate { testScheduler.currentTime }
        gate.dispatch {}
        val activity = async { gate.awaitPromotion() }
        runCurrent()
        activity.cancel()
        val replacement = async { gate.awaitPromotion() }
        runCurrent()
        gate.dispatch { fail("Duplicate service start") }
        gate.complete(1L, true)
        assertTrue(replacement.await())
    }

    @Test fun deadlineReleasesTheGenerationEvenIfElapsedClockLagsByAMillisecond() = runTest {
        val gate = ForegroundStartGate { (testScheduler.currentTime - 1L).coerceAtLeast(0) }
        gate.dispatch {}
        val joined = async { gate.awaitPromotion() }
        assertFalse(gate.awaitPromotion())
        assertEquals(ForegroundStartGate.TIMEOUT_MS, testScheduler.currentTime)
        assertFalse(gate.inFlight)
        assertFalse(gate.owns(1L))
        assertFalse(gate.complete(1L, true))
        gate.dispatch {}
        assertFalse(joined.await())
        assertTrue(gate.owns(2L))
        assertTrue(gate.complete(2L, true))
    }
}
