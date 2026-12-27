// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.model.ScreenOrientation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Watchdog that recovers a verified orientation when the foreground window or launcher temporarily
 * blocks a rotation transition. Stops polling early once an Accessibility window observer is active
 * and relies on [checkOnDisplayHint] for zero-polling event-driven correction.
 */
internal class PendingReapplyWatchdog(
    private val scope: CoroutineScope
) {
    private var reapplyJob: Job? = null
    var pendingDesiredOrientation: ScreenOrientation? = null
        private set

    fun start(
        desired: ScreenOrientation,
        displayOrientationProvider: (() -> ScreenOrientation)?,
        isEligible: () -> Boolean,
        hasWindowObserver: () -> Boolean,
        reapply: (actual: ScreenOrientation, desired: ScreenOrientation) -> Unit
    ) {
        val provider = displayOrientationProvider ?: return
        reapplyJob?.cancel()
        pendingDesiredOrientation = null
        reapplyJob = scope.launch {
            delay(REAPPLY_VERIFY_DELAY_MS)
            // Check early races at the same cadence. With a connected window observer,
            // let later app/display events drive correction instead of polling for 22.5s.
            for (attempt in 0..REAPPLY_MAX_ATTEMPTS) {
                if (!isEligible()) return@launch
                val actual = provider()
                if (actual == desired) {
                    pendingDesiredOrientation = null
                    return@launch
                }
                pendingDesiredOrientation = desired
                if (attempt == REAPPLY_MAX_ATTEMPTS ||
                    (attempt >= OBSERVED_REAPPLY_ATTEMPTS && hasWindowObserver())
                ) {
                    return@launch
                }
                reapply(actual, desired)
                delay(REAPPLY_INTERVAL_MS)
            }
        }
    }

    fun checkOnDisplayHint(
        displayOrientationProvider: (() -> ScreenOrientation)?,
        isEligible: () -> Boolean,
        explicitFaceActiveAndControlled: Boolean,
        currentOrientation: ScreenOrientation,
        hasWindowObserver: () -> Boolean,
        reapply: (actual: ScreenOrientation, desired: ScreenOrientation) -> Unit
    ) {
        val provider = displayOrientationProvider ?: return
        if (!isEligible()) return
        val desired = pendingDesiredOrientation ?: if (explicitFaceActiveAndControlled) {
            currentOrientation
        } else {
            return
        }
        val liveActual = provider.invoke()
        if (liveActual == desired) {
            clear()
        } else {
            reapply(liveActual, desired)
            if (pendingDesiredOrientation == null) {
                start(
                    desired = desired,
                    displayOrientationProvider = provider,
                    isEligible = isEligible,
                    hasWindowObserver = hasWindowObserver,
                    reapply = reapply
                )
            }
        }
    }

    fun clear() {
        reapplyJob?.cancel()
        reapplyJob = null
        pendingDesiredOrientation = null
    }

    companion object {
        private const val REAPPLY_VERIFY_DELAY_MS = 350L
        private const val REAPPLY_INTERVAL_MS = 900L
        private const val REAPPLY_MAX_ATTEMPTS = 25
        private const val OBSERVED_REAPPLY_ATTEMPTS = 3
    }
}
