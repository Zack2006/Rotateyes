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
}
