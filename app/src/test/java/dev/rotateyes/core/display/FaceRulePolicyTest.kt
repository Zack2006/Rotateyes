// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import org.junit.Assert.*
import org.junit.Test

class FaceRulePolicyTest {
    private val game = "com.miHoYo.Yuanshen"
    private val face = AppRotationRule.FOLLOW_ROTATEYES

    @Test fun onlyDefaultDependsOnGlobalAndNeitherPanelGrantsAccessToTheOther() {
        for (global in listOf(false, true)) for (outer in AppRotationRule.entries) for (inner in AppRotationRule.entries) {
            val settings = AppSettings(
                serviceDesiredEnabled = global, perAppRules = mapOf(game to AppScreenRules(outer, inner))
            )
            val mode = when {
                global -> FaceServiceMode.GLOBAL
                outer == face || inner == face -> FaceServiceMode.RULES
                else -> FaceServiceMode.OFF
            }
            assertEquals(mode, FaceServiceMode.forSettings(settings))
            for ((profile, rule) in listOf(
                DisplayFoldProfile.OUTER_OR_SLAB to outer, DisplayFoldProfile.INNER_UNFOLDED to inner
            )) {
                val allow = rule == face || (global && rule == AppRotationRule.DEFAULT)
                assertEquals("$outer/$inner, $profile, global=$global", allow,
                    ForegroundWindow(game).allowsAutomaticCapture(settings, profile))
                assertEquals(global, ForegroundWindow("reader").allowsAutomaticCapture(settings, profile))
                assertEquals(global, ForegroundWindow().allowsAutomaticCapture(settings, profile))
                assertEquals(global, ForegroundWindow(game, WindowCategory.RECENTS_OVERVIEW)
                    .allowsAutomaticCapture(settings, profile))
            }
        }
    }

    @Test fun removingTheLastFaceRuleStopsStandbyWithoutErasingFixedRules() {
        val split = AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT, face)
        val active = AppSettings(perAppRules = mapOf(game to split))
        assertEquals(FaceServiceMode.RULES, FaceServiceMode.forSettings(active))
        val fixedOnly = active.copy(perAppRules = mapOf(game to split.copy(inner = AppRotationRule.DEFAULT)))
        assertEquals(FaceServiceMode.OFF, FaceServiceMode.forSettings(fixedOnly))
        assertEquals(FaceServiceMode.GLOBAL, FaceServiceMode.forSettings(fixedOnly.copy(serviceDesiredEnabled = true)))
    }
}
