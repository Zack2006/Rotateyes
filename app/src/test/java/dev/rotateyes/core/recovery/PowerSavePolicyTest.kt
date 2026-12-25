// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.recovery

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.PowerSaveModePolicy
import dev.rotateyes.core.model.PowerSavePolicyResolver
import dev.rotateyes.core.model.SensitivityProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerSavePolicyTest {

    @Test
    fun `switch to eco temporarily overrides sensitivity and all derived timings while keeping persisted settings intact`() {
        val rules = mapOf(
            "com.tencent.mm" to AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES),
            "com.miHoYo.Yuanshen" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT)
        )
        for (originalTier in SensitivityProfile.entries) {
            for (originalGlobal in listOf(false, true)) {
                val persisted = AppSettings(
                    serviceDesiredEnabled = originalGlobal,
                    sensitivityProfile = originalTier,
                    powerSaveModePolicy = PowerSaveModePolicy.SWITCH_TO_ECO,
                    perAppRules = rules
                )

                // Entering system Battery Saver
                val during = PowerSavePolicyResolver.resolve(persisted, isSystemPowerSaveMode = true)
                assertTrue(during.isSystemPowerSaveMode)
                assertFalse(during.isPausedByPowerSave)
                assertEquals(originalTier != SensitivityProfile.POWER_SAVER, during.isDowngradedToEcoByPowerSave)
                assertEquals(originalGlobal, during.effectiveSettings.serviceDesiredEnabled)
                assertEquals(SensitivityProfile.POWER_SAVER, during.effectiveSettings.sensitivityProfile)
                assertEquals(SensitivityProfile.POWER_SAVER.stillnessWindowMs, during.effectiveSettings.debounceMs)
                assertEquals(SensitivityProfile.POWER_SAVER.cooldownMs, during.effectiveSettings.cooldownMs)
                assertEquals(SensitivityProfile.POWER_SAVER.settleConfirmDelayMs, during.effectiveSettings.settleConfirmDelayMs)
                assertEquals(SensitivityProfile.POWER_SAVER.settleRetryDelayMs, during.effectiveSettings.settleRetryDelayMs)
                assertEquals(SensitivityProfile.POWER_SAVER.settleSecondRetryDelayMs, during.effectiveSettings.settleSecondRetryDelayMs)
                assertEquals(SensitivityProfile.POWER_SAVER.postureShiftTriggerDeg, during.effectiveSettings.postureShiftTriggerDeg, 0f)
                assertEquals(rules, during.effectiveSettings.perAppRules)

                // Exiting system Battery Saver restores exact original configuration
                val after = PowerSavePolicyResolver.resolve(persisted, isSystemPowerSaveMode = false)
                assertFalse(after.isSystemPowerSaveMode)
                assertFalse(after.isPausedByPowerSave)
                assertFalse(after.isDowngradedToEcoByPowerSave)
                assertEquals(persisted, after.effectiveSettings)
            }
        }
    }

    @Test
    fun `pause global suspends only global smart rotation and preserves per-app custom rules`() {
        val rules = mapOf(
            "com.tencent.mm" to AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES),
            "com.miHoYo.Yuanshen" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT),
            "tv.danmaku.bili" to AppScreenRules(AppRotationRule.SYSTEM_AUTO_ROTATE)
        )
        val enabled = AppSettings(
            serviceDesiredEnabled = true,
            sensitivityProfile = SensitivityProfile.ULTRA_RESPONSIVE,
            powerSaveModePolicy = PowerSaveModePolicy.PAUSE_GLOBAL,
            perAppRules = rules
        )

        val during = PowerSavePolicyResolver.resolve(enabled, isSystemPowerSaveMode = true)
        assertTrue(during.isSystemPowerSaveMode)
        assertTrue(during.isPausedByPowerSave)
        assertFalse(during.isDowngradedToEcoByPowerSave)
        assertFalse(during.effectiveSettings.serviceDesiredEnabled)
        assertEquals(SensitivityProfile.ULTRA_RESPONSIVE, during.effectiveSettings.sensitivityProfile)
        assertEquals(rules, during.effectiveSettings.perAppRules)
        assertTrue(during.effectiveSettings.hasFaceRules)

        // When global was already OFF, entering Battery Saver must NOT report paused-by-power-save
        val alreadyOff = enabled.copy(serviceDesiredEnabled = false)
        val duringOff = PowerSavePolicyResolver.resolve(alreadyOff, isSystemPowerSaveMode = true)
        assertFalse(duringOff.isPausedByPowerSave)
        assertFalse(duringOff.effectiveSettings.serviceDesiredEnabled)

        // Exiting Battery Saver after reboot / deep power saving / rapid toggles always returns exact original
        val after = PowerSavePolicyResolver.resolve(enabled, isSystemPowerSaveMode = false)
        assertEquals(enabled, after.effectiveSettings)
        assertFalse(after.isPausedByPowerSave)
    }

    @Test
    fun `keep unchanged leaves settings untouched in both states and rapid toggles are strictly idempotent`() {
        val original = AppSettings(
            serviceDesiredEnabled = true,
            sensitivityProfile = SensitivityProfile.EXTREME,
            powerSaveModePolicy = PowerSaveModePolicy.KEEP_UNCHANGED
        )
        val during = PowerSavePolicyResolver.resolve(original, isSystemPowerSaveMode = true)
        assertTrue(during.isSystemPowerSaveMode)
        assertFalse(during.isPausedByPowerSave)
        assertFalse(during.isDowngradedToEcoByPowerSave)
        assertEquals(original, during.effectiveSettings)

        // Simulate 50 rapid on/off Battery Saver flaps + mid-session reboot while ON
        val persisted = AppSettings(
            serviceDesiredEnabled = true,
            sensitivityProfile = SensitivityProfile.BALANCED,
            powerSaveModePolicy = PowerSaveModePolicy.SWITCH_TO_ECO
        )
        repeat(50) { i ->
            val on = i % 2 == 0
            val state = PowerSavePolicyResolver.resolve(persisted, isSystemPowerSaveMode = on)
            assertEquals(
                if (on) SensitivityProfile.POWER_SAVER else SensitivityProfile.BALANCED,
                state.effectiveSettings.sensitivityProfile
            )
        }
        assertEquals(persisted, PowerSavePolicyResolver.resolve(persisted, isSystemPowerSaveMode = false).effectiveSettings)
    }
}
