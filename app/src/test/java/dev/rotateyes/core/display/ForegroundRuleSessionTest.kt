// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.display.EffectiveForegroundOverride.ForceFixed
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.RuleScreenScope
import dev.rotateyes.core.model.ScreenOrientation.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundRuleSessionTest {
    private val game = "com.miHoYo.Yuanshen"
    private val entry = AppSettings(perAppRules = mapOf(game to AppRotationRule.FORCE_LANDSCAPE_RIGHT))
    private val category = WindowCategory.NORMAL_APP
    private val left = DisplayGeometry.fromMetrics(1712, 1168, 2.75f, 1)
    private val right = DisplayGeometry.fromMetrics(1712, 1168, 2.75f, 3)
    private val inner = DisplayGeometry.fromMetrics(2364, 1672, 2.75f, 0)

    @Test fun existingFixedRuleCannotBeOverriddenByCurrentGripOrTime() = runTest {
        val session = ForegroundRuleSession(this, { true }) { fail("Unexpected handoff") }
        session.enter(game, category, entry) { left }
        assertEquals(ForceFixed(REVERSE_LANDSCAPE), session.overrideFor(game))
        session.onDisplaySample(LANDSCAPE)
        session.onDisplaySample(REVERSE_LANDSCAPE)
        advanceTimeBy(60_000)
        assertEquals(ForceFixed(REVERSE_LANDSCAPE), session.overrideFor(game))
    }

    @Test fun onlyKeepCurrentSamplesTheGripOncePerVisit() = runTest {
        val settings = entry.copy(perAppRules = mapOf(game to AppRotationRule.LOCK_CURRENT))
        val session = ForegroundRuleSession(this, { true }) { fail() }
        session.enter(game, category, settings) { left }
        session.enter(game, category, settings) { right }
        assertEquals(ForceFixed(LANDSCAPE), session.overrideFor(game))
        session.enter("home", WindowCategory.HOME_DESKTOP, settings) { error("No display read needed") }
        assertNull(session.overrideFor(game))
        session.enter(game, category, settings) { right }
        assertEquals(ForceFixed(REVERSE_LANDSCAPE), session.overrideFor(game))
    }

    @Test fun remapDirectionAndApplyScopeOnFoldEvenWhenClassificationIsAmbiguous() = runTest {
        val session = ForegroundRuleSession(this, { true }) { fail() }
        session.enter(game, category, entry) { left }
        session.enter(game, category, entry) { inner.copy(foldProfile = left.foldProfile) }
        assertEquals(ForceFixed(REVERSE_PORTRAIT), session.overrideFor(game))
        val outerOnly = entry.copy(perAppRuleScopes = mapOf(game to RuleScreenScope.OUTER_ONLY))
        session.enter(game, category, outerOnly) { inner }
        assertNull(session.overrideFor(game))
        session.enter(game, category, outerOnly) { left }
        assertEquals(ForceFixed(REVERSE_LANDSCAPE), session.overrideFor(game))
    }

    @Test fun optionalHandoffRechecksActualRotationAndNeverLeaksAcrossApps() = runTest {
        var stillCorrect = false
        val transitions = mutableListOf<String>()
        val session = ForegroundRuleSession(this, { stillCorrect && it == REVERSE_LANDSCAPE }) { pkg ->
            assertEquals(game, pkg)
            transitions.add(pkg)
        }
        val settings = entry.copy(perAppLaunchOnly = setOf(game))
        session.enter(game, category, settings) { left }
        session.onDisplaySample(REVERSE_LANDSCAPE)
        advanceTimeBy(2_000)
        assertTrue(transitions.isEmpty())
        stillCorrect = true
        session.onDisplaySample(REVERSE_LANDSCAPE)
        advanceTimeBy(1_100)
        session.enter("other", category, settings) { left }
        advanceTimeBy(2_000)
        assertTrue(transitions.isEmpty())
        session.enter(game, category, settings) { right }
        session.onDisplaySample(REVERSE_LANDSCAPE)
        advanceTimeBy(1_100)
        session.interruptStability()
        session.onDisplaySample(REVERSE_LANDSCAPE)
        advanceTimeBy(1_199)
        assertTrue(transitions.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        session.enter(game, category, settings) { left }
        session.onDisplaySample(REVERSE_LANDSCAPE)
        advanceTimeBy(3_000)
        assertEquals(listOf(game), transitions)
        assertEquals(EffectiveForegroundOverride.None, session.overrideFor(game))
        assertNull(session.overrideFor("other"))
    }

    @Test fun timingAppliesToBothSystemChoicesAndDependsOnRealStability() = runTest {
        for (rule in listOf(AppRotationRule.SYSTEM_NATIVE, AppRotationRule.SYSTEM_AUTO_ROTATE)) {
            val full = entry.copy(perAppRules = mapOf(game to rule))
            var transitions = 0
            val session = ForegroundRuleSession(this, { it == REVERSE_LANDSCAPE }) { transitions++ }
            session.enter(game, category, full) { left }
            session.onSystemPolicyApplied { fail("No read needed for a continuous rule"); LANDSCAPE }
            session.onDisplaySample(REVERSE_LANDSCAPE)
            advanceTimeBy(3_000)
            assertEquals(0, transitions)
            val launch = full.copy(perAppLaunchOnly = setOf(game))
            session.enter(game, category, launch) { left }
            session.onSystemPolicyApplied { LANDSCAPE }
            advanceTimeBy(850)
            session.onDisplaySample(REVERSE_LANDSCAPE)
            advanceTimeBy(600)
            assertFalse(session.launchFinished(game))
            advanceTimeBy(700)
            assertTrue(session.launchFinished(game))
            assertEquals(1, transitions)
            session.enter(game, category, launch) { right }
            assertEquals(EffectiveForegroundOverride.None, session.overrideFor(game))
        }
    }

    @Test fun explicitFaceEntryIsConsumedOnceEvenWhenGameChangesWindows() = runTest {
        val full = entry.copy(perAppRules = mapOf(game to AppRotationRule.FOLLOW_ROTATEYES))
        val launch = full.copy(perAppLaunchOnly = setOf(game))
        val session = ForegroundRuleSession(this, { true }) { fail() }
        session.enter(game, category, full) { left }
        assertFalse(session.consumeEntryProbe(game))
        session.enter(game, category, launch) { left }
        assertFalse(session.consumeEntryProbe("other"))
        assertTrue(session.consumeEntryProbe(game))
        session.enter(game, category, launch) { right }
        assertFalse(session.consumeEntryProbe(game))
        session.enter("home", WindowCategory.HOME_DESKTOP, launch) { left }
        session.enter(game, category, launch) { left }
        assertTrue(session.consumeEntryProbe(game))
    }
}
