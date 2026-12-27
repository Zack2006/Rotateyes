// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * Main-thread owner of the global switch. This is the sole writer of its DataStore key.
 * A delayed settings emission must never re-enable the camera after an explicit stop.
 */
internal class DesiredServiceSetting(
    private val scope: CoroutineScope,
    private val persist: suspend (Boolean) -> Unit,
    private val onFailure: () -> Unit
) {
    private var requested: Boolean? = null
    private var knownStored: Boolean? = null
    private var writer: Job? = null
    private val writeLock = Mutex()

    fun resolve(stored: Boolean): Boolean {
        requested?.let { return it }
        knownStored = stored
        return stored
    }

    fun request(enabled: Boolean) {
        if (requested == enabled && writer?.isActive == true) return
        requested = enabled
        writer?.cancel()
        if (knownStored == enabled) return

        // Publish ownership before a Main.immediate dispatcher can invoke persist.
        val next = scope.launch(start = CoroutineStart.LAZY) {
            // An interrupted write may already have committed. Its successor must
            // persist the new choice even if it matches the last observed snapshot.
            knownStored = null
            for (attempt in 0..RETRIES) {
                try {
                    // A write already committing may finish despite cancellation.
                    writeLock.withLock { persist(enabled) }
                    ensureActive()
                    knownStored = enabled
                    return@launch
                } catch (_: IOException) {
                    ensureActive()
                    if (attempt == RETRIES) {
                        if (writer === currentCoroutineContext()[Job]) {
                            writer = null
                            onFailure()
                        }
                        return@launch
                    }
                    delay(250L shl attempt)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    ensureActive()
                    if (writer === currentCoroutineContext()[Job]) {
                        writer = null
                        onFailure()
                    }
                    return@launch
                }
            }
        }
        writer = next
        next.start()
    }

    private companion object {
        const val RETRIES = 2
    }
}
