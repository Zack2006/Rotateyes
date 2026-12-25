// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision

import dev.rotateyes.core.display.DisplayGeometry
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
    private val cover = DisplayGeometry.fromMetrics(1080, 2400, 3f, 0)
    private val unfolded = DisplayGeometry.fromMetrics(2364, 1672, 2.5f, 0)

    @Test
    fun authorizationUsesExactlyOneFreshSampleAndRejectsDisplayGaps() = runTest {
        for (reason in TriggerReason.entries) {
            var reads = 0
            val target = requireProbeDisplay(reason, null, { reads++; cover }) { it === cover }
            assertEquals(outer, target)
            assertEquals(1, reads)
            val gap = runCatching {
                requireProbeDisplay(reason, target, { reads++; null }) { error("no display to authorize") }
            }
            assertTrue(gap.exceptionOrNull() is CancellationException)
            assertEquals(2, reads)
        }
    }

    @Test
    fun onlyExplicitDebugCaptureCanBypassForegroundRule() = runTest {
        for (reason in TriggerReason.entries) {
            val result = runCatching { requireProbeDisplay(reason, null, { unfolded }) { false } }
            if (reason == TriggerReason.MANUAL_DEBUG) assertEquals(inner, result.getOrThrow())
            else assertTrue(reason.name, result.exceptionOrNull() is CancellationException)
        }
    }

    @Test
    fun evenAnAuthorizedSecondPanelCannotInheritAnInFlightProbe() = runTest {
        for (reason in listOf(TriggerReason.APP_RULE, TriggerReason.MANUAL_DEBUG)) {
            val target = requireProbeDisplay(reason, null, { cover }) { true }
            val stale = runCatching { requireProbeDisplay(reason, target, { unfolded }) { true } }
            assertTrue(stale.exceptionOrNull() is CancellationException)
        }
    }

    @Test
    fun samePanelLosesAccessBeforeSecondaryCameraOrResultPublication() = runTest {
        var allowed = true
        val permission: (DisplayGeometry) -> Boolean = { it.foldProfile == inner && allowed }
        val target = requireProbeDisplay(TriggerReason.APP_RULE, null, { unfolded }, permission)
        assertEquals(inner, requireProbeDisplay(TriggerReason.APP_RULE, target, { unfolded }, permission))
        allowed = false
        val stale = runCatching { requireProbeDisplay(TriggerReason.APP_RULE, target, { unfolded }, permission) }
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
