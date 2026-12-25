// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.sensor

import dev.rotateyes.sensor.ScreenCycle.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenCycleTest {
    private var screen = State.UNLOCKED
    private var paused = 0
    private var resumed = 0
    private var pending: Runnable? = null
    private val delays = mutableListOf<Long>()
    private var onResume: () -> Unit = {}
    private val cycle = ScreenCycle(
        read = { screen },
        post = { task, delay ->
            assertNull("One pending check at most", pending)
            pending = task
            delays += delay
            true
        },
        remove = { task -> if (pending === task) pending = null },
        onPause = { paused++ },
        onUnlock = { resumed++; onResume() }
    )

    private fun tick() {
        val task = checkNotNull(pending)
        pending = null
        task.run()
    }

    @Test
    fun litKeyguardWithoutScreenOffStopsMonitoringAndRestartsEvenWithoutUserPresent() {
        cycle.start(initiallyUnlocked = true)
        assertTrue(cycle.refresh())
        screen = State.LOCKED
        assertFalse(cycle.refresh())
        repeat(5) { assertFalse(cycle.refresh()) }
        assertEquals(1, paused)
        assertEquals(listOf(200L), delays)
        tick()
        screen = State.UNLOCKED
        tick()
        assertNull(pending)
        repeat(5) { assertTrue(cycle.refresh(unlockHint = true)) }
        assertEquals(1, resumed)
    }

    @Test
    fun recoveryAttachedAfterScreenOnChecksKeyguardWithoutWaitingForAnotherBroadcast() {
        screen = State.LOCKED
        onResume = cycle::stop
        cycle.start(initiallyUnlocked = false)
        assertEquals(0, paused)
        screen = State.UNLOCKED
        tick()
        assertEquals(1, resumed)
        assertNull(pending)
        assertFalse(cycle.refresh(unlockHint = true))
        assertEquals(1, resumed)
    }

    @Test
    fun delayedWakeWhileAsleepAndStaleTimerFromPriorCycleCannotResumeOrScheduleWork() {
        cycle.start(initiallyUnlocked = true)
        screen = State.LOCKED
        cycle.refresh(unlockHint = true)
        val stale = checkNotNull(pending)
        screen = State.ASLEEP
        assertFalse(cycle.refresh(unlockHint = true))
        assertNull(pending)
        assertEquals(1, paused)
        screen = State.LOCKED
        assertFalse(cycle.refresh())
        screen = State.UNLOCKED
        stale.run()
        assertEquals(0, resumed)
        tick()
        assertEquals(1, resumed)
        assertNull(pending)
    }

    @Test
    fun unlockBroadcastAndDisplayChangeInEitherOrderOnlyResumeOnce() {
        screen = State.ASLEEP
        cycle.start(initiallyUnlocked = false)
        assertNull(pending)
        for (broadcastFirst in listOf(false, true)) {
            screen = State.UNLOCKED
            assertFalse(cycle.refresh(unlockHint = broadcastFirst))
            assertTrue(cycle.refresh(unlockHint = !broadcastFirst))
            screen = State.ASLEEP
            assertFalse(cycle.refresh())
            assertFalse(cycle.refresh())
        }
        assertEquals(2, resumed)
        assertEquals(2, paused)
        assertTrue(delays.isEmpty())
    }

    @Test
    fun lockScreenDisplayTrafficCannotProlongWatchAndLateUserPresentGetsOneNewChance() {
        screen = State.LOCKED
        cycle.start(initiallyUnlocked = false)
        repeat(8) {
            cycle.refresh()
            tick()
        }
        repeat(50) { cycle.refresh() }
        assertNull(pending)
        assertEquals(listOf(200L, 300L, 500L, 800L, 1200L, 1800L, 2200L, 2500L), delays)
        cycle.refresh(unlockHint = true)
        screen = State.UNLOCKED
        tick()
        assertEquals(1, resumed)
        assertNull(pending)
    }

    @Test
    fun stopCancelsWatchEvenIfAQueuedCallbackRunsAfterRestart() {
        screen = State.LOCKED
        cycle.start(initiallyUnlocked = true)
        val stale = checkNotNull(pending)
        cycle.stop()
        assertNull(pending)
        cycle.start(initiallyUnlocked = false)
        screen = State.UNLOCKED
        stale.run()
        assertEquals(0, resumed)
        tick()
        assertEquals(1, resumed)
    }
}
