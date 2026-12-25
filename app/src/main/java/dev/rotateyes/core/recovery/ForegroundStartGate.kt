// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.recovery

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Main-thread handoff between startForegroundService() and onStartCommand().
 * An activity, settings flow and recovery trampoline can all observe STOPPED
 * before the first command arrives. Join it without replacing its waiter.
 */
internal class ForegroundStartGate(private val nowMs: () -> Long) {
    private var result: CompletableDeferred<Boolean>? = null
    private var dispatchedAt = 0L
    private var generation = 0L

    val inFlight: Boolean
        get() = result != null && nowMs() - dispatchedAt in 0L until TIMEOUT_MS

    fun dispatch(start: (Long) -> Unit) {
        if (inFlight) return
        val expired = result
        result = CompletableDeferred()
        dispatchedAt = nowMs()
        val id = ++generation
        try {
            start(id)
        } catch (failure: RuntimeException) {
            complete(id, false)
            throw failure
        } finally {
            expired?.complete(false)
        }
    }

    fun owns(id: Long): Boolean = result != null && id == generation

    /** A tardy command cannot resolve the next attempt after a timeout. */
    fun complete(id: Long, success: Boolean): Boolean {
        if (id != generation) return false
        val waiting = result ?: return false
        result = null
        return waiting.complete(success)
    }

    suspend fun awaitPromotion(): Boolean {
        val waiting = result ?: return false
        val id = generation
        val remaining = TIMEOUT_MS - (nowMs() - dispatchedAt)
        val promoted = withTimeoutOrNull(remaining) { waiting.await() }
        if (promoted != null) return promoted
        // The dispatcher timeout can precede the elapsed clock deadline by a tick.
        // Release only this generation. Cancellation of one waiter still propagates.
        complete(id, false)
        return false
    }

    companion object {
        const val TIMEOUT_MS = 3_500L
    }
}
