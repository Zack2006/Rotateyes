// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.model.ScreenOrientation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FixedOrientationGuardTest {
    @Test
    fun delayedOrientationChangeBelongsToNewWindowEvenIfInitiallyCorrect() = runTest {
        for (elapsed in listOf(4_950L, 6_000L)) {
            var drift = false
            var writes = 0
            val guard = FixedOrientationGuard(this) { testScheduler.currentTime }
            guard.start("game", ScreenOrientation.LANDSCAPE, { true }, { drift }) {
                writes++
                drift = false
            }
            advanceTimeBy(elapsed)
            assertFalse(guard.onNewWindow())
            advanceTimeBy(120)
            drift = true
            advanceTimeBy(60)
            runCurrent()
            assertEquals(1, writes)
            advanceUntilIdle()
            assertEquals(1, writes)
            guard.clear()
        }
    }

    @Test
    fun replacingWindowCoalescesChecksAndReleaseStopsAllPendingWork() = runTest {
        var reads = 0
        val guard = FixedOrientationGuard(this) { testScheduler.currentTime }
        guard.start("game", ScreenOrientation.PORTRAIT, { true }, { reads++; false }) {
            error("Correct lock must not be rewritten")
        }
        repeat(3) { guard.onNewWindow() }
        advanceUntilIdle()
        assertEquals(8, reads)
        guard.onNewWindow()
        guard.clear()
        advanceUntilIdle()
        assertEquals(9, reads)
    }
}
