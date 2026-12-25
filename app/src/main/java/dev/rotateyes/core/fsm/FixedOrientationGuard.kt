// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.model.ScreenOrientation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A splash screen can accept a rotation before the game's real Activity requests the other
 * landscape direction. Check beyond the first success, then go completely idle until a hint.
 * All calls and callbacks run on the owner's main dispatcher.
 */
internal class FixedOrientationGuard(
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private class Watch(
        val packageName: String,
        val target: ScreenOrientation,
        val isEligible: () -> Boolean,
        val needsReassert: () -> Boolean,
        val reassert: () -> Unit
    ) {
        var nextCheckMs = Long.MIN_VALUE
        var attempts = 0
        var retryAfterMs = Long.MIN_VALUE
    }

    private var watch: Watch? = null
    private var verification: Job? = null
    private var trailingHint: Job? = null

    val isWatching: Boolean get() = watch != null

    fun owns(packageName: String, target: ScreenOrientation): Boolean =
        watch?.let { it.packageName == packageName && it.target == target } == true

    /** The owner has already applied the initial lock. Even an identical target gets a new owner. */
    fun start(
        packageName: String,
        target: ScreenOrientation,
        isEligible: () -> Boolean,
        needsReassert: () -> Boolean,
        reassert: () -> Unit
    ) {
        clear()
        val current = Watch(packageName, target, isEligible, needsReassert, reassert)
        watch = current
        current.nextCheckMs = clockMs() + CHECK_DELAYS_MS[0]
        schedule(current)
    }

    fun clear() {
        watch = null
        verification?.cancel()
        verification = null
        trailingHint?.cancel()
        trailingHint = null
    }

    /** Coalesce feedback from our own WindowManager writes, retaining the last display change. */
    fun checkNow(): Boolean {
        val current = watch ?: return false
        val remaining = current.nextCheckMs - clockMs()
        if (remaining > 0) {
            if (trailingHint?.isActive != true) {
                trailingHint = scope.launch {
                    delay(remaining)
                    trailingHint = null
                    handleHint(current)
                }
            }
            return false
        }
        return handleHint(current)
    }

    /**
     * Explicit new-Activity / new-window transition inside the same configured package
     * (e.g. portrait SplashActivity -> landscape UnityPlayerActivity) gets a fresh verification
     * budget instead of being suppressed by a prior splash screen's 6 s backoff.
     */
    fun onNewWindow(): Boolean {
        val current = watch ?: return false
        current.attempts = 0
        current.retryAfterMs = Long.MIN_VALUE
        current.nextCheckMs = Long.MIN_VALUE
        trailingHint?.cancel()
        trailingHint = null
        // The first display sample can still reflect the splash Activity. Replace
        // its verification schedule even when the new window is initially correct.
        verification?.cancel()
        val repaired = verify(current)
        if (watch === current) schedule(current)
        return repaired
    }

    private fun handleHint(current: Watch): Boolean {
        if (!verify(current)) return false
        if (watch === current && verification?.isActive != true) schedule(current)
        return true
    }

    private fun schedule(current: Watch) {
        verification = scope.launch {
            for (interval in CHECK_DELAYS_MS) {
                delay(interval)
                if (watch !== current) return@launch
                verify(current)
            }
            // Give the last write time to commit, then publish its actual outcome without looping.
            if (current.attempts > 0) {
                delay(FINAL_READ_DELAY_MS)
                verify(current, readOnly = true)
            }
        }
    }

    private fun verify(current: Watch, readOnly: Boolean = false): Boolean {
        val now = clockMs()
        if (watch !== current || now < current.nextCheckMs || !current.isEligible()) return false
        current.nextCheckMs = now + CHECK_INTERVAL_MS
        if (!current.needsReassert()) {
            current.attempts = 0
            return false
        }
        if (readOnly || watch !== current) return false
        if (current.attempts >= CHECK_DELAYS_MS.size) {
            // A permanently blocked app must not create a display-event/write loop.
            if (now < current.retryAfterMs) return false
            current.attempts = 0
        }
        current.attempts++
        current.retryAfterMs = now + BLOCKED_BACKOFF_MS
        current.reassert()
        return true
    }

    private companion object {
        // Absolute checks at 180, 500, 1200, 2600 and 5000 ms.
        val CHECK_DELAYS_MS = longArrayOf(180L, 320L, 700L, 1400L, 2400L)
        const val CHECK_INTERVAL_MS = 150L
        const val FINAL_READ_DELAY_MS = 500L
        const val BLOCKED_BACKOFF_MS = 6_000L
    }
}
