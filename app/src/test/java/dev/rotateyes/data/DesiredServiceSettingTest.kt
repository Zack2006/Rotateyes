// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DesiredServiceSettingTest {
    @Test
    fun onlyTheFirstExplicitChoiceEndsFollowingStorage() = runTest {
        val writes = mutableListOf<Boolean>()
        val setting = DesiredServiceSetting(this, { writes += it }, { error("unexpected failure") })
        assertFalse(setting.resolve(false))
        assertTrue(setting.resolve(true))
        setting.request(true)
        assertTrue(setting.resolve(false))
        setting.request(false)
        setting.request(true)
        advanceUntilIdle()
        assertTrue(writes.isEmpty())

        setting.request(false)
        setting.request(false)
        assertFalse(setting.resolve(true))
        advanceUntilIdle()
        assertFalse(setting.resolve(false))
        assertFalse(setting.resolve(true))
        setting.request(false)
        advanceUntilIdle()
        assertEquals(listOf(false), writes)
    }

    @Test
    fun explicitStopBeforeInitialReadOverridesAnOlderEnabledSnapshot() = runTest {
        val writes = mutableListOf<Boolean>()
        val setting = DesiredServiceSetting(this, { writes += it }, { error("unexpected failure") })
        setting.request(false)
        assertFalse(setting.resolve(true))
        advanceUntilIdle()
        assertEquals(listOf(false), writes)
        assertFalse(setting.resolve(true))
    }

    @Test
    fun failedStopRetriesWithBackoffReportsOnceAndRemainsOffUntilExplicitChange() = runTest {
        val times = mutableListOf<Long>()
        var failures = 0
        val setting = DesiredServiceSetting(this, {
            times += testScheduler.currentTime
            if (times.size <= 3) throw IOException("storage full")
        }, { failures++ })
        assertTrue(setting.resolve(true))
        setting.request(false)
        advanceTimeBy(749)
        assertFalse(setting.resolve(true))
        assertEquals(0, failures)
        setting.request(false)
        advanceUntilIdle()
        assertEquals(listOf(0L, 250L, 750L), times)
        assertEquals(1, failures)
        assertFalse(setting.resolve(true))

        // A new attempt can save the same choice after storage recovers.
        setting.request(false)
        advanceUntilIdle()
        assertEquals(4, times.size)
        assertEquals(1, failures)
        assertFalse(setting.resolve(true))
    }

    @Test
    fun transientFailureDoesNotNotifyOrScheduleAnotherWriteAfterSuccess() = runTest {
        val writes = mutableListOf<Boolean>()
        val setting = DesiredServiceSetting(this, {
            writes += it
            if (writes.size == 1) throw IOException("transient")
        }, { error("unexpected failure") })
        setting.request(true)
        runCurrent()
        assertTrue(setting.resolve(false))
        advanceUntilIdle()
        setting.request(true)
        advanceUntilIdle()
        assertEquals(listOf(true, true), writes)
    }

    @Test
    fun stopCancelsAnOlderEnableRetry() = runTest {
        val writes = mutableListOf<Boolean>()
        val setting = DesiredServiceSetting(this, {
            writes += it
            if (it) throw IOException("enable failed")
        }, { error("superseded request must stay silent") })
        assertFalse(setting.resolve(false))
        setting.request(true)
        advanceTimeBy(100)
        setting.request(false)
        advanceUntilIdle()
        assertEquals(listOf(true, false), writes)
        assertFalse(setting.resolve(true))
    }

    @Test
    fun anAlreadyCommittingEnableCannotOvertakeALaterStop() = runTest {
        val committed = mutableListOf<Boolean>()
        val setting = DesiredServiceSetting(this, { enabled ->
            withContext(NonCancellable) {
                if (enabled) delay(100)
                committed += enabled
            }
        }, { error("unexpected failure") })
        assertFalse(setting.resolve(false))
        setting.request(true)
        runCurrent()
        setting.request(false)
        runCurrent()
        setting.request(true)
        runCurrent()
        setting.request(false)
        assertFalse(setting.resolve(true))
        advanceUntilIdle()
        assertEquals(listOf(true, false), committed)
        assertFalse(setting.resolve(true))
    }

    @Test
    fun nonIoStorageExceptionReportsFailureAndAllowsSubsequentWrites() = runTest {
        val writes = mutableListOf<Boolean>()
        var failures = 0
        val setting = DesiredServiceSetting(this, { enabled ->
            writes += enabled
            if (writes.size == 1) throw IllegalStateException("corrupt datastore")
        }, { failures++ })
        setting.request(true)
        advanceUntilIdle()
        assertEquals(1, failures)

        // Writer must NOT remain permanently wedged after a non-IOException.
        setting.request(false)
        advanceUntilIdle()
        assertEquals(listOf(true, false), writes)
        assertFalse(setting.resolve(true))
    }
}
