// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Main-thread owner of a single screen-off grace period. No alarm or wake lock. */
internal class ScreenOffModelRelease(
    private val scope: CoroutineScope,
    private val elapsedMs: () -> Long,
    private val lowRam: () -> Boolean,
    private val hasWorkOrModels: () -> Boolean,
    private val keepAliveTiming: () -> Pair<Long, Long> = { 15_000L to 45_000L },
    private val release: (stillPaused: () -> Boolean) -> Unit
) {
    // The engine mutex can be acquired on IO after a later unlock and re-lock.
    // Pass only this token to a deferred close, never a reference to the service.
    private class Pause : () -> Boolean {
        @Volatile var valid = true
        override fun invoke(): Boolean = valid
    }

    private var pause: Pause? = null
    private var timer: Job? = null
    private var lastPauseMs: Long? = null

    fun screenOff() {
        if (pause != null || !hasWorkOrModels()) return
        val now = elapsedMs()
        val previous = lastPauseMs
        lastPauseMs = now
        val rapidCycle = previous != null && now - previous in 0L..60_000L
        val (normalMs, rapidMs) = keepAliveTiming()
        val delayMs = when {
            lowRam() -> minOf(normalMs, 15_000L).coerceAtLeast(5_000L)
            rapidCycle -> rapidMs.coerceAtLeast(normalMs)
            else -> normalMs
        }
        val current = Pause()
        pause = current
        timer = scope.launch {
            delay(delayMs)
            if (current.valid && hasWorkOrModels()) release(current)
        }
    }

    fun cancel() {
        pause?.valid = false
        pause = null
        timer?.cancel()
        timer = null
    }
}
