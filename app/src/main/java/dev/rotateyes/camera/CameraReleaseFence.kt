// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.camera

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Camera2 may deliver onOpened after a cancelled open, and onClosed after close()
 * returns. A new shot can await the previous callback, but inference and cancellation
 * never do. Confined to the serial camera dispatcher, including StateCallback events.
 */
internal class CameraReleaseFence(private val nowMs: () -> Long) {
    // Do not retain the device, its callback or any frame after teardown.
    class Signal {
        private var opened = false
        var closed = false
            private set
        var waiter: CompletableDeferred<Unit>? = null

        fun onOpened() {
            opened = true
        }

        // A rejected open may never receive onClosed. A disconnected *open*
        // device, however, still owns its resources until close has finished.
        fun onFailure() {
            if (!opened) onClosed()
        }

        fun onClosed() {
            closed = true
            waiter?.complete(Unit)
        }
    }

    private var closing: Signal? = null
    private var retiredAt = 0L

    fun retire(signal: Signal) {
        closing = if (signal.closed) null else signal
        retiredAt = nowMs()
    }

    suspend fun awaitPrevious(budget: BurstBudget?, priorWaitMs: Long = 0L) {
        val signal = closing ?: return
        if (!signal.closed) {
            // Time already spent after close() and any upstream availability wait
            // (e.g. RescueCameraGate) share the same grace window so the two fences
            // never stack into a 240 ms double wait. A missing OEM callback must
            // never permanently block future probes.
            val elapsed = maxOf((nowMs() - retiredAt).coerceAtLeast(0L), priorWaitMs.coerceAtLeast(0L))
            val remaining = RescueCameraGate.MAX_WAIT_MS - elapsed
            val waitMs = minOf(remaining, budget?.remainingMs() ?: Long.MAX_VALUE)
            if (waitMs > 0L) {
                val ready = CompletableDeferred<Unit>()
                signal.waiter = ready
                try {
                    withTimeoutOrNull(waitMs) { ready.await() }
                } finally {
                    signal.waiter = null
                }
            }
            budget?.checkRemaining()
        }
        closing = null
    }
}
