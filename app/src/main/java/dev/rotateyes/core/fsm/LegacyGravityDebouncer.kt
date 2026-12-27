// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.model.ScreenOrientation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Isolates the legacy gravity-bucket-only debounce timer preserved for unit tests and direct
 * fallback callers without cluttering the primary 3D motion-settlement coordinator.
 */
internal class LegacyGravityDebouncer(
    private val scope: CoroutineScope
) {
    private var debounceJob: Job? = null
    private var pendingCandidate: ScreenOrientation? = null

    val isActive: Boolean
        get() = debounceJob?.isActive == true

    fun cancel() {
        debounceJob?.cancel()
        debounceJob = null
        pendingCandidate = null
    }

    fun clearIfInactive(): Boolean {
        if (debounceJob?.isActive == true) return false
        pendingCandidate = null
        return true
    }

    fun schedule(
        candidate: ScreenOrientation,
        debounceDurationMs: Long,
        onEnterDebouncing: () -> Unit,
        onFire: (ScreenOrientation) -> Unit
    ) {
        if (pendingCandidate == candidate && debounceJob?.isActive == true) {
            return
        }
        pendingCandidate = candidate
        debounceJob?.cancel()
        onEnterDebouncing()
        debounceJob = scope.launch {
            delay(debounceDurationMs)
            pendingCandidate = null
            onFire(candidate)
        }
    }
}
