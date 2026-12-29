// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion

/**
 * A timer can fire before the motion tracker has ever emitted a settlement. Require
 * consecutive face-up gravity readings before applying tabletop no-face behavior.
 * All times are delivery times on the same monotonic clock, including after sleep.
 */
internal class DeskEvidence {
    private var firstAtMs = -1L
    private var lastAtMs = -1L

    fun reset() {
        lastAtMs = -1L
    }

    fun accept(nowMs: Long, flat: Boolean, gz: Float, maxAgeMs: Long = MAX_AGE_MS) {
        // Negative Z includes lying on one's back looking up at the screen.
        if (!flat || !gz.isFinite() || gz <= 0f) {
            reset()
            return
        }
        val effectiveMaxAge = maxOf(MAX_AGE_MS, maxAgeMs)
        if (lastAtMs < 0L || nowMs - lastAtMs !in 0L..effectiveMaxAge) firstAtMs = nowMs
        lastAtMs = nowMs
    }

    fun isFresh(nowMs: Long, maxAgeMs: Long = MAX_AGE_MS): Boolean {
        val effectiveMaxAge = maxOf(MAX_AGE_MS, maxAgeMs)
        return lastAtMs >= 0L &&
            lastAtMs - firstAtMs >= MIN_SPAN_MS && nowMs - lastAtMs in 0L..effectiveMaxAge
    }

    private companion object {
        const val MIN_SPAN_MS = 45L // One normal sampling interval, excluding batched callbacks.
        const val MAX_AGE_MS = 160L // Two intervals even at the 12.5 Hz low-power cadence.
    }
}
