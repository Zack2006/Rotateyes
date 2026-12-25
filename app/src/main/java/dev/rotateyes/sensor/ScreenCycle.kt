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
    private val onUnlock: () -> Unit
) {
    enum class State { ASLEEP, LOCKED, UNLOCKED }

    private var state: State? = null // null while detached
    private var watch: Runnable? = null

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
            if (next == State.LOCKED) startWatch()
            if (previous == State.UNLOCKED) onPause()
            if (next == State.UNLOCKED) onUnlock()
        } else if (next == State.LOCKED && unlockHint && watch == null) {
            // USER_PRESENT can precede the keyguard clearing after a long lock-screen stay.
            // A display refresh or health check alone must never restart an exhausted watch.
            startWatch()
        }
        return previous == State.UNLOCKED && state == State.UNLOCKED
    }

    private fun startWatch() {
        val task = object : Runnable {
            private var step = 0
            override fun run() {
                if (watch !== this) return
                refresh()
                if (watch !== this) return
                if (++step >= DELAYS_MS.size || !post(this, DELAYS_MS[step])) watch = null
            }
        }
        watch = task
        if (!post(task, DELAYS_MS[0])) watch = null
    }

    private fun cancelWatch() {
        val pending = watch ?: return
        watch = null
        remove(pending)
    }

    private companion object {
        // Same eight biometric checks as the service, no timer on a sleeping display.
        val DELAYS_MS = longArrayOf(200L, 300L, 500L, 800L, 1_200L, 1_800L, 2_200L, 2_500L)
    }
}
