// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.display.EffectiveForegroundOverride.ForceFixed
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.ScreenOrientation.*
import org.junit.Assert.*
import org.junit.Test

class ForegroundRuleSessionTest {
    private val game = "com.miHoYo.Yuanshen"
    private val session = ForegroundRuleSession()
    private val category = WindowCategory.NORMAL_APP
    private val left = DisplayGeometry.fromMetrics(1712, 1168, 2.75f, 1)
    private val right = DisplayGeometry.fromMetrics(1712, 1168, 2.75f, 3)
    private val inner = DisplayGeometry.fromMetrics(2364, 1672, 2.75f, 0)
    private fun settings(vararg rules: Pair<String, AppScreenRules>) = AppSettings(perAppRules = mapOf(*rules))

    @Test fun fixedAndDynamicRulesNeverSampleTheCurrentGrip() {
        for (rule in AppRotationRule.entries.filterNot { it == AppRotationRule.LOCK_CURRENT }) {
            session.enter(game, category, settings(game to AppScreenRules(rule))) { error("Unnecessary display read") }
            assertNull(session.overrideFor(game))
        }
    }

    @Test fun onlyKeepCurrentSamplesTheGripOncePerVisit() {
        val rules = settings(game to AppScreenRules(AppRotationRule.LOCK_CURRENT))
        session.enter(game, category, rules) { left }
        session.enter(game, category, rules) { right }
        assertEquals(ForceFixed(LANDSCAPE), session.overrideFor(game))
        session.enter("home", WindowCategory.HOME_DESKTOP, rules) { error("No display read needed") }
        assertNull(session.overrideFor(game))
        session.enter(game, category, rules) { right }
        assertEquals(ForceFixed(REVERSE_LANDSCAPE), session.overrideFor(game))
        session.enter(game, category, rules) { inner }
        assertEquals(ForceFixed(PORTRAIT), session.overrideFor(game))
    }

    @Test fun otherScreenNeverInheritsLegacyLock() {
        for (innerRule in AppRotationRule.entries.filterNot { it == AppRotationRule.LOCK_CURRENT }) {
            val rules = settings(game to AppScreenRules(AppRotationRule.LOCK_CURRENT, innerRule))
            session.enter(game, category, rules) { left }
            assertEquals(ForceFixed(LANDSCAPE), session.overrideFor(game))
            session.enter(game, category, rules) { inner }
            assertNull(session.overrideFor(game))
            session.enter(game, category, rules) { right }
            assertEquals(ForceFixed(REVERSE_LANDSCAPE), session.overrideFor(game))
            session.enter(game, category, AppSettings()) { error("No display read needed") }
        }
    }
}
