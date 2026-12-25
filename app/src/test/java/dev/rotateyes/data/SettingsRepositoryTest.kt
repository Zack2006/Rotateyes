// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.RotationMode
import dev.rotateyes.core.model.RuleScreenScope
import dev.rotateyes.core.model.SensitivityProfile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsRepositoryTest {
    private class Store(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
        override val data = MutableStateFlow(initial)

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }

    @Test
    fun malformedFieldsDoNotDiscardOtherPreferences() = runTest {
        val store = Store(
            preferencesOf(
                stringPreferencesKey("allow_reverse_portrait") to "bad type",
                booleanPreferencesKey("per_app_rules_v41") to true,
                stringPreferencesKey("sensitivity_profile_v4") to "DELETED",
                floatPreferencesKey("gravity_threshold_deg") to Float.NaN,
                booleanPreferencesKey("recheck_on_unlock") to false
            )
        )
        val repository = SettingsRepository(store)
        assertEquals(AppSettings(recheckOnUnlock = false), repository.settingsFlow.first())
    }

    @Test
    fun modeAndSensitivityDeriveAllRuntimeParameters() = runTest {
        val repository = SettingsRepository(Store())
        repository.setRotationMode(RotationMode.OVERLAY_FORCE)
        for (profile in SensitivityProfile.entries) {
            repository.setSensitivityProfile(profile)
            assertEquals(
                AppSettings(outerRotationEngine = OuterRotationEngine.OVERLAY_APP_ONLY, sensitivityProfile = profile),
                repository.settingsFlow.first()
            )
        }
    }

    @Test
    fun legacyPowerSaverTiersMigrateToPowerSaverAndDefaultIsTier3Responsive() = runTest {
        assertEquals(4, SensitivityProfile.entries.size)
        assertEquals(SensitivityProfile.RESPONSIVE, AppSettings().sensitivityProfile)
        assertEquals(3, SensitivityProfile.RESPONSIVE.level)
        assertEquals(SensitivityProfile.RESPONSIVE, SensitivityProfile.fromLevel(99))

        for (legacy in listOf("ULTRA_SAVER", "CONSERVATIVE")) {
            val repo = SettingsRepository(
                Store(preferencesOf(stringPreferencesKey("sensitivity_profile_v4") to legacy))
            )
            assertEquals(SensitivityProfile.POWER_SAVER, repo.settingsFlow.first().sensitivityProfile)
        }

        val repo = SettingsRepository(Store())
        assertTrue(repo.settingsFlow.first().pitchNudgeEnabled)
        repo.setPitchNudgeEnabled(false)
        assertFalse(repo.settingsFlow.first().pitchNudgeEnabled)
        repo.setPitchNudgeEnabled(true)
        assertTrue(repo.settingsFlow.first().pitchNudgeEnabled)
    }

    @Test
    fun scopeAndRuleChangeTogetherAndClearingPreservesOtherSettings() = runTest {
        val store = Store()
        val repository = SettingsRepository(store)
        repository.setAllowReversePortrait(true)
        repository.setPerAppRule("one", AppRotationRule.FORCE_PORTRAIT, RuleScreenScope.INNER_ONLY)
        repository.setPerAppRule("two", AppRotationRule.LOCK_CURRENT, RuleScreenScope.OUTER_ONLY)
        repository.setPerAppRule("one", AppRotationRule.FORCE_LANDSCAPE_LEFT)
        val persisted = SettingsRepository(store).settingsFlow.first()
        assertEquals(
            mapOf("one" to AppRotationRule.FORCE_LANDSCAPE_LEFT, "two" to AppRotationRule.LOCK_CURRENT),
            persisted.perAppRules
        )
        assertEquals(mapOf("two" to RuleScreenScope.OUTER_ONLY), persisted.perAppRuleScopes)

        repository.setPerAppRule("two", AppRotationRule.DEFAULT)
        assertTrue(repository.settingsFlow.first().perAppRuleScopes.isEmpty())
        assertEquals(setOf("one"), repository.settingsFlow.first().perAppRules.keys)
        repository.clearAllPerAppRules()
        assertEquals(AppSettings(allowReversePortrait = true), repository.settingsFlow.first())
    }

    @Test
    fun readFailureRetainsLastSnapshotAndRecoversWithoutResubscribing() = runTest {
        var attempts = 0
        val store = object : DataStore<Preferences> by Store() {
            override val data: Flow<Preferences> = flow {
                attempts++
                if (attempts == 1) emit(preferencesOf(booleanPreferencesKey("recheck_on_unlock") to false))
                if (attempts <= 2) throw IOException("temporary storage error")
                emit(preferencesOf(booleanPreferencesKey("allow_reverse_portrait") to true))
            }
        }
        val repository = SettingsRepository(store)
        val snapshots = mutableListOf<AppSettings>()
        launch { repository.settingsFlow.toList(snapshots) }
        runCurrent()
        assertTrue(repository.readFailed.value)
        advanceTimeBy(1499)
        assertEquals(2, attempts)
        assertEquals(listOf(AppSettings(recheckOnUnlock = false)), snapshots)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, attempts)
        assertFalse(repository.readFailed.value)
        assertEquals(2, snapshots.size)
        assertEquals(AppSettings(allowReversePortrait = true), snapshots.last())
    }

    @Test
    fun serviceDesiredEnabledPersistsAcrossReads() = runTest {
        val store = Store()
        val repository = SettingsRepository(store)
        assertFalse(repository.settingsFlow.first().serviceDesiredEnabled)
        repository.setServiceDesiredEnabled(true)
        assertTrue(SettingsRepository(store).settingsFlow.first().serviceDesiredEnabled)
        repository.setServiceDesiredEnabled(false)
        assertFalse(SettingsRepository(store).settingsFlow.first().serviceDesiredEnabled)
    }
}
