// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.PowerSaveModePolicy
import dev.rotateyes.core.model.PowerSavePolicyResolver
import dev.rotateyes.core.model.SensitivityProfile
import org.junit.Assert.*
import org.junit.Test

class FaceRulePolicyTest {
    private val game = "com.miHoYo.Yuanshen"
    private val face = AppRotationRule.FOLLOW_ROTATEYES

    @Test fun explicitRuleUsesItsOwnBackendEvenWithTheGlobalSwitchOff() {
        val profile = DisplayFoldProfile.OUTER_OR_SLAB
        val flags = listOf(false, true)
        for (global in flags) for (overlay in flags) for (write in flags) {
            for (engine in dev.rotateyes.core.model.OuterRotationEngine.entries) {
                val settings = AppSettings(
                    serviceDesiredEnabled = global, outerRotationEngine = engine,
                    perAppRules = mapOf(game to AppScreenRules(outer = face, inner = AppRotationRule.DEFAULT))
                )
                val globalGranted = engine.hasRotationPermission(false, write, overlay)
                fun granted(mode: FaceServiceMode) = mode.canControl(
                    global = { globalGranted }, overlay = { overlay }, write = { write }
                )
                val window = ForegroundWindow(game)
                assertEquals(overlay || write, window.allowsAutomaticCapture(settings, profile, ::granted))
                assertEquals(global && globalGranted,
                    window.allowsAutomaticCapture(settings, DisplayFoldProfile.INNER_UNFOLDED, ::granted))
                assertFalse(window.copy(confirmed = false).allowsAutomaticCapture(settings, profile) {
                    error("Unconfirmed window cannot initiate a permission check")
                })
                assertEquals(if (global) globalGranted else overlay || write,
                    granted(FaceServiceMode.forSettings(settings)))
                assertFalse(granted(FaceServiceMode.OFF))
                assertEquals(globalGranted, granted(FaceServiceMode.GLOBAL))
            }
        }
    }

    @Test fun capabilityChecksDoNotQueryUnusedAppOps() {
        fun unused(): Boolean = error("Unused permission should not be queried")
        assertTrue(FaceServiceMode.RULES.canControl(::unused, { true }, ::unused))
        assertTrue(FaceServiceMode.GLOBAL.canControl({ true }, ::unused, ::unused))
        assertFalse(FaceServiceMode.OFF.canControl(::unused, ::unused, ::unused))
    }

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

    @Test fun saverAndWindowReconnectionNeverGrantTheWrongScreenCameraAccess() {
        val toggles = listOf(false, true)
        for (tier in SensitivityProfile.entries) for (policy in PowerSaveModePolicy.entries) {
            for (outer in AppRotationRule.entries) for (inner in AppRotationRule.entries) {
                for (global in toggles) for (saving in toggles) {
                    val raw = AppSettings(
                        sensitivityProfile = tier, serviceDesiredEnabled = global, powerSaveModePolicy = policy,
                        perAppRules = mapOf(game to AppScreenRules(outer, inner))
                    )
                    val effective = PowerSavePolicyResolver.resolve(raw, saving).effectiveSettings
                    val enabled = global && !(saving && policy == PowerSaveModePolicy.PAUSE_GLOBAL)
                    val mode = FaceServiceMode.forSettings(effective)
                    assertEquals(enabled, mode.needsService(windowObserverConnected = false))
                    assertEquals(enabled || outer == face || inner == face, mode.needsService(true))
                    for (profile in DisplayFoldProfile.entries) for (confirmed in toggles) {
                        val active = if (profile == DisplayFoldProfile.OUTER_OR_SLAB) outer else inner
                        val window = ForegroundWindow(game, confirmed = confirmed)
                        val allowed = when (active) {
                            AppRotationRule.DEFAULT -> enabled
                            face -> confirmed
                            else -> false
                        }
                        assertEquals(allowed, window.allowsAutomaticCapture(effective, profile))
                    }
                    assertSame(raw, PowerSavePolicyResolver.resolve(raw, false).effectiveSettings)
                }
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
