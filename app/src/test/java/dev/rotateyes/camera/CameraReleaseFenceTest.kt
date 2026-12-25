// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.camera

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class CameraReleaseFenceTest {
    @Test
    fun completedReleaseOrExpiredGraceNeverArmATimer() = runTest {
        val fence = CameraReleaseFence { testScheduler.currentTime }
        val first = CameraReleaseFence.Signal()
        first.onClosed()
        fence.retire(first)
        fence.awaitPrevious(null)
        val second = CameraReleaseFence.Signal()
        fence.retire(second)
        second.onClosed()
        fence.awaitPrevious(null)
        assertEquals(0L, testScheduler.currentTime)
        val missing = CameraReleaseFence.Signal()
        fence.retire(missing)
        delay(200)
        fence.awaitPrevious(null)
        assertNull(missing.waiter)
        assertEquals(200L, testScheduler.currentTime)
    }

    @Test
    fun cancelledOpenWithLateOnClosedBlocksOnlyTheNextOpen() = runTest {
        val fence = CameraReleaseFence { testScheduler.currentTime }
        val release = CameraReleaseFence.Signal()
        fence.retire(release)
        delay(20)
        val next = async { fence.awaitPrevious(null) }
        runCurrent()
        assertFalse(next.isCompleted)
        delay(15)
        release.onClosed()
        next.await()
        assertNull(release.waiter)
        assertEquals(35L, testScheduler.currentTime)
    }

    @Test
    fun missingCallbackConsumesOnlyUnspentGraceAndCannotReleaseANewerDevice() = runTest {
        val fence = CameraReleaseFence { testScheduler.currentTime }
        val old = CameraReleaseFence.Signal()
        fence.retire(old)
        delay(85)
        fence.awaitPrevious(null)
        assertEquals(120L, testScheduler.currentTime)
        assertNull(old.waiter)
        val current = CameraReleaseFence.Signal()
        fence.retire(current)
        val next = async { fence.awaitPrevious(null) }
        runCurrent()
        old.onClosed()
        delay(20)
        assertFalse(next.isCompleted)
        current.onClosed()
        next.await()
        assertEquals(140L, testScheduler.currentTime)
    }

    @Test
    fun cancellingTheWaitRetainsTheFenceAndBurstDeadlineCannotBeExtended() = runTest {
        val fence = CameraReleaseFence { testScheduler.currentTime }
        val release = CameraReleaseFence.Signal()
        fence.retire(release)
        val pending = async { fence.awaitPrevious(null) }
        runCurrent()
        delay(10)
        pending.cancel()
        pending.join()
        assertNull(release.waiter)
        val budget = BurstBudget(25) { testScheduler.currentTime }
        val failure = runCatching { fence.awaitPrevious(budget) }.exceptionOrNull()
        assertTrue(failure is TimeoutException)
        assertEquals(25L, testScheduler.currentTime)
        assertNull(release.waiter)
        fence.awaitPrevious(null)
        assertEquals(120L, testScheduler.currentTime)
    }

    @Test
    fun priorWaitSharesGraceWindowWithoutStackingAndRespectsBurstBudget() = runTest {
        val fence = CameraReleaseFence { testScheduler.currentTime }
        val first = CameraReleaseFence.Signal()
        fence.retire(first)
        delay(10)
        // Upstream RescueCameraGate already waited 90 ms; fence may only wait the remaining 30 ms.
        val firstBudget = BurstBudget(500) { testScheduler.currentTime }
        fence.awaitPrevious(firstBudget, priorWaitMs = 90L)
        assertEquals(40L, testScheduler.currentTime)
        assertNull(first.waiter)

        // When upstream already spent the full 120 ms grace, fence waits 0 ms.
        val second = CameraReleaseFence.Signal()
        fence.retire(second)
        val secondStart = testScheduler.currentTime
        val secondBudget = BurstBudget(500) { testScheduler.currentTime - secondStart }
        fence.awaitPrevious(secondBudget, priorWaitMs = RescueCameraGate.MAX_WAIT_MS)
        assertEquals(secondStart, testScheduler.currentTime)
        assertNull(second.waiter)

        // When remaining BurstBudget (15 ms) is tighter than remaining grace (40 ms), budget wins.
        val third = CameraReleaseFence.Signal()
        fence.retire(third)
        val thirdStart = testScheduler.currentTime
        val tightBudget = BurstBudget(15) { testScheduler.currentTime - thirdStart }
        val failure = runCatching { fence.awaitPrevious(tightBudget, priorWaitMs = 80L) }.exceptionOrNull()
        assertTrue(failure is TimeoutException)
        assertEquals(thirdStart + 15L, testScheduler.currentTime)
        assertNull(third.waiter)
    }

    @Test
    fun rejectedOpenClearsFenceImmediatelyWithoutWaiting() = runTest {
        val fence = CameraReleaseFence { testScheduler.currentTime }
        // onError/onDisconnected fires before retire() -> zero wait.
        val failedBeforeRetire = CameraReleaseFence.Signal()
        failedBeforeRetire.onFailure()
        fence.retire(failedBeforeRetire)
        fence.awaitPrevious(null)
        assertEquals(0L, testScheduler.currentTime)

        // Cancelled openCamera retired, then onError/onDisconnected at +12 ms.
        val cancelledOpen = CameraReleaseFence.Signal()
        fence.retire(cancelledOpen)
        val next = async { fence.awaitPrevious(null) }
        runCurrent()
        assertFalse(next.isCompleted)
        delay(12)
        cancelledOpen.onFailure()
        next.await()
        assertEquals(12L, testScheduler.currentTime)
        assertNull(cancelledOpen.waiter)
    }

    @Test
    fun failureAfterOpenStillRequiresActualCloseOrGraceExpiry() = runTest {
        for (receiveClose in listOf(false, true)) {
            val start = testScheduler.currentTime
            val fence = CameraReleaseFence { testScheduler.currentTime }
            val signal = CameraReleaseFence.Signal()
            signal.onOpened()
            signal.onFailure()
            fence.retire(signal)
            val next = async { fence.awaitPrevious(null) }
            runCurrent()
            assertFalse(next.isCompleted)
            delay(20)
            signal.onFailure()
            assertFalse(next.isCompleted)
            if (receiveClose) signal.onClosed()
            next.await()
            assertEquals(if (receiveClose) 20L else RescueCameraGate.MAX_WAIT_MS, testScheduler.currentTime - start)
            assertNull(signal.waiter)
        }
    }

    @Test
    fun retiringAfterSlowCloseStartsGraceFromPostCloseTime() = runTest {
        val fence = CameraReleaseFence { testScheduler.currentTime }
        val release = CameraReleaseFence.Signal()
        // Simulate a slow synchronous dev.close() taking 150 ms before retire().
        delay(150)
        fence.retire(release)
        val next = async { fence.awaitPrevious(null) }
        runCurrent()
        assertFalse(next.isCompleted)
        delay(15)
        release.onClosed()
        next.await()
        assertEquals(165L, testScheduler.currentTime)
        assertNull(release.waiter)
    }
}
