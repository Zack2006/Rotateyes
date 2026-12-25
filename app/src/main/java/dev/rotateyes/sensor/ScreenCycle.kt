// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.sensor

/**
 * Main-thread owner of one wake cycle. Broadcasts can arrive late, twice or out of order.
 * A lit keyguard is just as restrictive as a sleeping display. Only the former may poll.
 */
internal class ScreenCycle(
    private val read: () -> State,
    private val post: (Runnable, Long) -> Boolean,
    private val remove: (Runnable) -> Unit,
    private val onPause: () -> Unit,
    private val onUnlock: () -> Unit,
    private val uptimeMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    enum class State { ASLEEP, LOCKED, UNLOCKED }

    private var state: State? = null // null while detached
    private var pendingTask: Runnable? = null
    private var step = 0
    private var dueAtMs = 0L

    fun start(initiallyUnlocked: Boolean) {
        if (state != null) return
        state = if (initiallyUnlocked) State.UNLOCKED else State.ASLEEP
        refresh()
    }

    fun stop() {
        state = null
        cancelWatch()
    }

    /** True only for an already-unlocked owner. On transitions the callback handles
     * the change itself and can even detach the listener before we return. */
    fun refresh(unlockHint: Boolean = false): Boolean {
        val previous = state ?: return false
        val next = read()
        if (previous != next) {
            state = next
            cancelWatch()
            if (next == State.LOCKED) scheduleStep(0)
            if (previous == State.UNLOCKED) onPause()
            if (next == State.UNLOCKED) onUnlock()
        } else if (next == State.LOCKED && unlockHint) {
            // Display and health callbacks alone never extend the biometric window.
            // Keep an imminent check (<= 200ms away) instead of pushing it back to 200ms.
            if (pendingTask != null && (dueAtMs - uptimeMs()) <= DELAYS_MS[0]) {
                step = 0
            } else {
                cancelWatch()
                scheduleStep(0)
            }
        }
        return previous == State.UNLOCKED && state == State.UNLOCKED
    }

    private fun scheduleStep(index: Int) {
        if (index >= DELAYS_MS.size) return
        val delay = DELAYS_MS[index]
        step = index
        dueAtMs = uptimeMs() + delay
        val task = object : Runnable {
            override fun run() {
                if (pendingTask !== this) return
                pendingTask = null
                val nextIndex = step + 1
                refresh()
                if (state == State.LOCKED && pendingTask == null) scheduleStep(nextIndex)
            }
        }
        pendingTask = task
        if (!post(task, delay)) pendingTask = null
    }

    private fun cancelWatch() {
        val pending = pendingTask ?: return
        pendingTask = null
        remove(pending)
    }

    private companion object {
        // Eight bounded biometric checks (~9.5s total); zero timers on a sleeping display.
        val DELAYS_MS = longArrayOf(200L, 300L, 500L, 800L, 1_200L, 1_800L, 2_200L, 2_500L)
    }
}
