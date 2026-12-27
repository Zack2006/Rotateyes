// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenOffModelReleaseTest {
    @Test fun rapidCyclesKeepModelsWarmButNeverCarryADeferredCloseAcrossUnlock() = runTest {
        val releases = mutableListOf<() -> Boolean>()
        val owner = ScreenOffModelRelease(this, { testScheduler.currentTime }, { false }, { true }) {
            releases.add(it)
        }
        owner.screenOff()
        advanceTimeBy(14_999)
        owner.screenOff()
        assertTrue(releases.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertTrue(releases.single()())
        owner.cancel()
        owner.screenOff()
        assertFalse(releases.single()())
        advanceTimeBy(20_000)
        owner.cancel()
        owner.screenOff()
        advanceTimeBy(44_999)
        assertEquals(1, releases.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, releases.size)
        assertTrue(releases.last()())
        owner.cancel()
        advanceTimeBy(60_001)
        owner.screenOff()
        advanceTimeBy(15_001)
        assertEquals(3, releases.size)
        owner.cancel()
        assertTrue(releases.none { it() })
    }

    @Test fun emptySessionsDoNotScheduleAndLowRamKeepsShortGrace() = runTest {
        var resident = false
        var releases = 0
        val owner = ScreenOffModelRelease(this, { testScheduler.currentTime }, { true }, { resident }) {
            releases++
        }
        owner.screenOff()
        resident = true
        advanceTimeBy(70_000)
        assertEquals(0, releases)
        repeat(3) {
            owner.screenOff()
            advanceTimeBy(15_001)
            owner.cancel()
        }
        assertEquals(3, releases)
        owner.screenOff()
        resident = false
        advanceTimeBy(45_001)
        assertEquals(3, releases)
    }

    @Test fun tierKeepAliveTimingAppliesPerProfileAndCapsLowRam() = runTest {
        var profile = dev.rotateyes.core.model.SensitivityProfile.POWER_SAVER
        var isLowRam = false
        var releases = 0
        val owner = ScreenOffModelRelease(
            scope = this,
            elapsedMs = { testScheduler.currentTime },
            lowRam = { isLowRam },
            hasWorkOrModels = { true },
            keepAliveTiming = { profile.screenOffModelKeepAliveMs to profile.screenOffRapidCycleKeepAliveMs }
        ) {
            releases++
        }

        // Tier 1 POWER_SAVER releases after 10s normal, 20s rapid-cycle
        owner.screenOff()
        advanceTimeBy(9_999)
        assertEquals(0, releases)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, releases)
        owner.cancel()

        // Tier 4 ULTRA_RESPONSIVE keeps models warm 45s normal (90s rapid-cycle within 60s)
        advanceTimeBy(65_000)
        profile = dev.rotateyes.core.model.SensitivityProfile.ULTRA_RESPONSIVE
        owner.screenOff()
        advanceTimeBy(44_999)
        assertEquals(1, releases)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, releases)
        owner.cancel()

        // Tier 5 EXTREME stays warm 120s normal on standard RAM, but caps at 15s on low-RAM devices
        advanceTimeBy(65_000)
        profile = dev.rotateyes.core.model.SensitivityProfile.EXTREME
        owner.screenOff()
        advanceTimeBy(119_999)
        assertEquals(2, releases)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, releases)
        owner.cancel()

        isLowRam = true
        owner.screenOff()
        advanceTimeBy(14_999)
        assertEquals(3, releases)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(4, releases)
        owner.cancel()
    }
}
