// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision

import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.TriggerReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeDisplayTest {
    private val outer = DisplayFoldProfile.OUTER_OR_SLAB
    private val inner = DisplayFoldProfile.INNER_UNFOLDED

    @Test
    fun onlyExplicitDebugCaptureCanBypassForegroundRule() = runTest {
        for (reason in TriggerReason.entries) {
            val result = runCatching { requireProbeDisplay(reason, null, { inner }) { false } }
            if (reason == TriggerReason.MANUAL_DEBUG) assertEquals(inner, result.getOrThrow())
            else assertTrue(reason.name, result.exceptionOrNull() is CancellationException)
        }
    }

    @Test
    fun evenAnAuthorizedSecondPanelCannotInheritAnInFlightProbe() = runTest {
        for (reason in listOf(TriggerReason.APP_RULE, TriggerReason.MANUAL_DEBUG)) {
            val target = requireProbeDisplay(reason, null, { outer }) { true }
            val stale = runCatching { requireProbeDisplay(reason, target, { inner }) { true } }
            assertTrue(stale.exceptionOrNull() is CancellationException)
        }
    }

    @Test
    fun samePanelLosesAccessBeforeSecondaryCameraOrResultPublication() = runTest {
        var allowed = true
        val permission: (DisplayFoldProfile) -> Boolean = { it == inner && allowed }
        val target = requireProbeDisplay(TriggerReason.APP_RULE, null, { inner }, permission)
        assertEquals(inner, requireProbeDisplay(TriggerReason.APP_RULE, target, { inner }, permission))
        allowed = false
        val stale = runCatching { requireProbeDisplay(TriggerReason.APP_RULE, target, { inner }, permission) }
        assertTrue(stale.exceptionOrNull() is CancellationException)
    }

    @Test
    fun cancelledJobCannotReadDisplayOrAttemptAnotherCamera() = runTest {
        val job = launch {
            cancel()
            requireProbeDisplay(TriggerReason.APP_RULE, outer, { error("unexpected display read") }) { true }
            error("cancelled job reached camera")
        }
        job.join()
        assertTrue(job.isCancelled)
    }
}
