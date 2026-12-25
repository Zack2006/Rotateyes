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
import androidx.datastore.preferences.core.stringSetPreferencesKey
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
        var writes = 0
            private set

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also {
                data.value = it
                writes++
            }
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

    @Test
    fun legacyRulesRemainActiveThroughoutUseAndKeepTheV41Format() = runTest {
        val original = "one=FORCE_LANDSCAPE_RIGHT@OUTER_ONLY"
        val ruleKey = stringPreferencesKey("per_app_rules_v41")
        val launchKey = stringSetPreferencesKey("per_app_launch_only_v1")
        val store = Store(preferencesOf(ruleKey to original))
        val repository = SettingsRepository(store)
        assertTrue(repository.settingsFlow.first().perAppLaunchOnly.isEmpty())
        repository.setPerAppRule(
            "one", AppRotationRule.FORCE_LANDSCAPE_RIGHT, RuleScreenScope.OUTER_ONLY, launchOnly = true
        )
        assertEquals(1, store.writes)
        assertEquals(original, store.data.value[ruleKey])
        assertEquals(setOf("one"), store.data.value[launchKey])
        val restarted = SettingsRepository(store).settingsFlow.first()
        assertEquals(setOf("one"), restarted.perAppLaunchOnly)
        assertEquals(RuleScreenScope.OUTER_ONLY, restarted.perAppRuleScopes["one"])

        repository.setPerAppRule("one", AppRotationRule.SYSTEM_NATIVE)
        assertTrue(repository.settingsFlow.first().perAppLaunchOnly.isEmpty())
        assertFalse(store.data.value.contains(launchKey))
        assertEquals("one=SYSTEM_NATIVE", store.data.value[ruleKey])
    }

    @Test
    fun launchOnlyIsIndependentOfRuleAndDefaultAlwaysDeletesIt() = runTest {
        val store = Store()
        val repository = SettingsRepository(store)
        val rules = AppRotationRule.entries.filterNot { it == AppRotationRule.DEFAULT }
        for (rule in rules) {
            repository.setPerAppRule(rule.name, rule, RuleScreenScope.INNER_ONLY, launchOnly = true)
        }
        val keys = rules.map { it.name }.toSet()
        val saved = SettingsRepository(store).settingsFlow.first()
        assertEquals(keys, saved.perAppLaunchOnly)
        assertEquals(keys, saved.perAppRuleScopes.keys)
        assertEquals(rules.associateBy { it.name }, saved.perAppRules)
        assertEquals(rules.size, store.writes)

        val deleted = AppRotationRule.LOCK_CURRENT.name
        repository.setPerAppRule(deleted, AppRotationRule.DEFAULT, launchOnly = true)
        val remaining = repository.settingsFlow.first()
        assertEquals(keys - deleted, remaining.perAppRules.keys)
        assertEquals(keys - deleted, remaining.perAppRuleScopes.keys)
        assertEquals(keys - deleted, remaining.perAppLaunchOnly)
        assertEquals(rules.size + 1, store.writes)

        repository.clearAllPerAppRules()
        assertEquals(rules.size + 2, store.writes)
        assertFalse(store.data.value.contains(stringSetPreferencesKey("per_app_launch_only_v1")))
        assertEquals(AppSettings(), SettingsRepository(store).settingsFlow.first())
    }

    @Test
    fun orphanAndMalformedLaunchFlagsAreDroppedOnReadAndNextWrite() = runTest {
        val launchKey = stringSetPreferencesKey("per_app_launch_only_v1")
        val store = Store(preferencesOf(
            stringPreferencesKey("per_app_rules_v41") to
                "one=LOCK_CURRENT\ntwo=SYSTEM_NATIVE\n@bad=LOCK_CURRENT\nthree=DEFAULT\nfour=FORCE_PORTRAIT@BAD",
            launchKey to setOf("one", "@bad", "three", "four", "orphan", "two\none", " two ")
        ))
        val repository = SettingsRepository(store)
        val settings = repository.settingsFlow.first()
        assertEquals(setOf("one", "two"), settings.perAppRules.keys)
        assertEquals(setOf("one"), settings.perAppLaunchOnly)
        val invalid = runCatching { repository.setPerAppRule("a=b", AppRotationRule.SYSTEM_NATIVE, launchOnly = true) }
        assertTrue(invalid.exceptionOrNull() is IllegalArgumentException)
        assertEquals(0, store.writes)

        repository.setPerAppRule("orphan", AppRotationRule.SYSTEM_AUTO_ROTATE)
        assertEquals(setOf("one"), store.data.value[launchKey])
    }

    @Test
    fun wrongDurationTypeFallsBackToFullUseAndCanBeRepaired() = runTest {
        val store = Store(preferencesOf(
            stringPreferencesKey("per_app_rules_v41") to "one=SYSTEM_NATIVE",
            stringPreferencesKey("per_app_launch_only_v1") to "one"
        ))
        val repository = SettingsRepository(store)
        val settings = repository.settingsFlow.first()
        assertEquals(AppRotationRule.SYSTEM_NATIVE, settings.perAppRules["one"])
        assertTrue(settings.perAppLaunchOnly.isEmpty())
        repository.setPerAppRule("one", AppRotationRule.SYSTEM_NATIVE, launchOnly = true)
        assertEquals(setOf("one"), SettingsRepository(store).settingsFlow.first().perAppLaunchOnly)
    }
}
