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
    private var watch: UnlockWatch? = null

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
        } else if (next == State.LOCKED && unlockHint) {
            // Display and health callbacks alone never extend the biometric window.
            watch?.expedite() ?: startWatch()
        }
        return previous == State.UNLOCKED && state == State.UNLOCKED
    }

    private class Checks(var dueAt: Long, private val limit: Int) {
        var spent = 0
            private set

        fun advance(now: Long) {
            if (dueAt > now) return
            dueAt = if (++spent < limit) now + DELAYS_MS[spent] else Long.MAX_VALUE
        }
    }

    private inner class UnlockWatch(
        private val regular: Checks = Checks(uptimeMs() + DELAYS_MS[0], DELAYS_MS.size),
        private var hint: Checks? = null
    ) : Runnable {
        private fun nextDue() = minOf(regular.dueAt, hint?.dueAt ?: Long.MAX_VALUE)

        fun expedite() {
            // Keep the original deadlines. Replacing a check due in 250 ms with
            // 200 + 300 ms can slow down a keyguard that clears after 220 ms.
            // Reuse only spent slots, so a signal leaves at most eight checks.
            if (regular.spent == 0) return
            val fast = uptimeMs() + DELAYS_MS[0]
            val queued = hint
            if (queued != null && queued.dueAt <= fast) {
                // A second broadcast can race the final supplemental check too.
                if (queued.spent > 0) hint = Checks(queued.dueAt, regular.spent)
                return
            }
            val early = Checks(fast, regular.spent)
            if (regular.dueAt <= fast) {
                hint = early
            } else {
                cancelWatch()
                startWatch(UnlockWatch(regular, early))
            }
        }

        fun schedule() {
            val due = nextDue()
            if (due == Long.MAX_VALUE || !post(this, (due - uptimeMs()).coerceAtLeast(0L))) watch = null
        }

        override fun run() {
            if (watch !== this) return
            val now = uptimeMs()
            refresh()
            if (watch !== this) return
            regular.advance(now)
            hint?.advance(now)
            schedule()
        }
    }

    private fun startWatch(task: UnlockWatch = UnlockWatch()) {
        watch = task
        task.schedule()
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
