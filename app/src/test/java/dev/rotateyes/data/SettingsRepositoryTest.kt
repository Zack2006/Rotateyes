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
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DarkEnhancementMode
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.SensitivityProfile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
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
    fun legacyEnhancementPreferencesResolveToTheSingleDisplayedMode() = runTest {
        val light = booleanPreferencesKey("low_light_boost")
        val deep = booleanPreferencesKey("dark_rescue_enabled_v814")
        for (boost in listOf(null, false, true)) for (rescue in listOf(null, false, true)) {
            val initial = androidx.datastore.preferences.core.mutablePreferencesOf()
            if (boost != null) initial[light] = boost
            if (rescue != null) initial[deep] = rescue
            val store = Store(initial)
            val repository = SettingsRepository(store)
            val expected = when {
                rescue == true -> DarkEnhancementMode.DEEP_RESCUE
                boost == false -> DarkEnhancementMode.OFF
                rescue == false -> DarkEnhancementMode.LIGHT_BOOST_ONLY
                else -> DarkEnhancementMode.DEEP_RESCUE
            }
            val settings = repository.settingsFlow.first()
            assertEquals("boost=$boost rescue=$rescue", expected, settings.darkEnhancementMode)
            assertEquals(expected.lowLightBoostEnabled, settings.lowLightBoostEnabled)
            assertEquals(expected.darkRescueEnabled, settings.darkRescueEnabled)
            assertEquals(0, store.writes)
            for (mode in DarkEnhancementMode.entries) {
                repository.setDarkEnhancementMode(mode)
                val read = repository.settingsFlow.first()
                assertEquals(mode, read.darkEnhancementMode)
                assertEquals(mode.lowLightBoostEnabled, read.lowLightBoostEnabled)
                assertEquals(mode.darkRescueEnabled, read.darkRescueEnabled)
            }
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
        repository.setOuterRotationEngine(OuterRotationEngine.OVERLAY_APP_ONLY)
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
        assertEquals(5, SensitivityProfile.entries.size)
        assertEquals(SensitivityProfile.RESPONSIVE, AppSettings().sensitivityProfile)
        assertEquals(3, SensitivityProfile.RESPONSIVE.level)
        assertEquals(5, SensitivityProfile.EXTREME.level)
        assertEquals(SensitivityProfile.EXTREME, SensitivityProfile.fromLevel(5))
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
    fun powerSaveModePolicyDefaultsToSwitchToEcoAndPersistsCleanly() = runTest {
        val store = Store()
        val repository = SettingsRepository(store)
        assertEquals(
            dev.rotateyes.core.model.PowerSaveModePolicy.SWITCH_TO_ECO,
            repository.settingsFlow.first().powerSaveModePolicy
        )
        for (policy in dev.rotateyes.core.model.PowerSaveModePolicy.entries) {
            repository.setPowerSaveModePolicy(policy)
            assertEquals(policy, SettingsRepository(store).settingsFlow.first().powerSaveModePolicy)
        }
        val malformed = SettingsRepository(
            Store(preferencesOf(stringPreferencesKey("power_save_mode_policy_v1") to "INVALID"))
        )
        assertEquals(
            dev.rotateyes.core.model.PowerSaveModePolicy.SWITCH_TO_ECO,
            malformed.settingsFlow.first().powerSaveModePolicy
        )
    }

    private val baseKey = stringPreferencesKey("per_app_rules_v41")
    private val innerKey = stringPreferencesKey("per_app_inner_rules_v1")
    private val legacyKey = stringSetPreferencesKey("per_app_launch_only_v1")

    @Test
    fun upgradingV85PreservesRuleAndScreenButDropsLaunchTiming() = runTest {
        val original = "both=SYSTEM_NATIVE\ninner=FOLLOW_ROTATEYES@INNER_ONLY\nouter=LOCK_CURRENT@OUTER_ONLY"
        val store = Store(preferencesOf(
            baseKey to original,
            legacyKey to setOf("both", "inner", "outer", "orphan")
        ))
        val expected = mapOf(
            "both" to AppScreenRules(AppRotationRule.SYSTEM_NATIVE),
            "inner" to AppScreenRules(inner = AppRotationRule.FOLLOW_ROTATEYES),
            "outer" to AppScreenRules(AppRotationRule.LOCK_CURRENT, AppRotationRule.DEFAULT)
        )
        val repo = SettingsRepository(store)
        assertEquals(expected, repo.settingsFlow.first().perAppRules)
        assertEquals(0, store.writes)
        repo.setPerAppRule("both", expected.getValue("both"))
        assertEquals(1, store.writes)
        assertEquals(original, store.data.value[baseKey])
        assertFalse(store.data.value.contains(innerKey))
        assertFalse(store.data.value.contains(legacyKey))
        assertEquals(expected, SettingsRepository(store).settingsFlow.first().perAppRules)
    }

    @Test
    fun everyPairRoundTripsAndSelectsOnlyItsOwnScreen() = runTest {
        val store = Store()
        val repo = SettingsRepository(store)
        for (outer in AppRotationRule.entries) {
            for (inner in AppRotationRule.entries) {
                val pair = AppScreenRules(outer, inner)
                val configured = outer != AppRotationRule.DEFAULT || inner != AppRotationRule.DEFAULT
                assertEquals(configured, pair.configured)
                assertEquals(outer, pair.ruleFor(DisplayFoldProfile.OUTER_OR_SLAB))
                assertEquals(inner, pair.ruleFor(DisplayFoldProfile.INNER_UNFOLDED))
                repo.setPerAppRule("game", pair)
                val saved = SettingsRepository(store).settingsFlow.first().perAppRules
                assertEquals(if (configured) mapOf("game" to pair) else emptyMap(), saved)
                val distinct = outer != inner && outer != AppRotationRule.DEFAULT && inner != AppRotationRule.DEFAULT
                assertEquals(distinct, store.data.value.contains(innerKey))
            }
        }
    }

    @Test
    fun separateDirectionsAreAtomicAndCompatibleWithOlderReaders() = runTest {
        val store = Store()
        val repo = SettingsRepository(store)
        val pair = AppScreenRules(AppRotationRule.FORCE_PORTRAIT, AppRotationRule.FORCE_LANDSCAPE_RIGHT)
        repo.setPerAppRule("game", pair)
        assertEquals(1, store.writes)
        assertEquals("game=FORCE_PORTRAIT@OUTER_ONLY", store.data.value[baseKey])
        assertEquals("game=FORCE_LANDSCAPE_RIGHT", store.data.value[innerKey])
        repo.setPerAppRule("game", AppScreenRules(inner = pair.inner))
        assertEquals("game=FORCE_LANDSCAPE_RIGHT@INNER_ONLY", store.data.value[baseKey])
        assertFalse(store.data.value.contains(innerKey))
        repo.setPerAppRule("game", pair)
        repo.setPerAppRule("game", AppScreenRules(pair.outer))
        assertEquals("game=FORCE_PORTRAIT", store.data.value[baseKey])
        assertFalse(store.data.value.contains(innerKey))
        assertEquals(4, store.writes)
    }

    @Test
    fun bothDefaultsDeleteOnlyThisPackageAndClearAllPreservesUnrelatedSettings() = runTest {
        val store = Store(preferencesOf(booleanPreferencesKey("allow_reverse_portrait") to true))
        val repo = SettingsRepository(store)
        val pair = AppScreenRules(AppRotationRule.SYSTEM_AUTO_ROTATE, AppRotationRule.FORCE_LANDSCAPE_LEFT)
        repo.setPerAppRule("one", pair)
        repo.setPerAppRule("two", pair)
        repo.setPerAppRule("one", AppScreenRules())
        assertEquals(mapOf("two" to pair), repo.settingsFlow.first().perAppRules)
        assertEquals("two=FORCE_LANDSCAPE_LEFT", store.data.value[innerKey])
        repo.clearAllPerAppRules()
        assertEquals(4, store.writes)
        assertFalse(store.data.value.contains(baseKey))
        assertFalse(store.data.value.contains(innerKey))
        assertEquals(AppSettings(allowReversePortrait = true), SettingsRepository(store).settingsFlow.first())
    }

    @Test
    fun corruptOrOrphanedSupplementNeverCreatesOrWidensARule() = runTest {
        val store = Store(preferencesOf(
            baseKey to "same=SYSTEM_NATIVE\ninside=LOCK_CURRENT@INNER_ONLY\nouter=FORCE_PORTRAIT@OUTER_ONLY" +
                "\nbad=SYSTEM_NATIVE@UNKNOWN\nscoped=LOCK_CURRENT@OUTER_ONLY\nequal=LOCK_CURRENT@OUTER_ONLY",
            innerKey to "same=LOCK_CURRENT\ninside=SYSTEM_NATIVE\nouter=NOT_A_RULE\nbad=LOCK_CURRENT" +
                "\nscoped=SYSTEM_NATIVE@OUTER_ONLY\nequal=LOCK_CURRENT\norphan=LOCK_CURRENT"
        ))
        val repo = SettingsRepository(store)
        val outerLock = AppScreenRules(AppRotationRule.LOCK_CURRENT, AppRotationRule.DEFAULT)
        assertEquals(
            mapOf(
                "same" to AppScreenRules(AppRotationRule.SYSTEM_NATIVE),
                "inside" to AppScreenRules(inner = AppRotationRule.LOCK_CURRENT),
                "outer" to AppScreenRules(AppRotationRule.FORCE_PORTRAIT, AppRotationRule.DEFAULT),
                "scoped" to outerLock,
                "equal" to outerLock
            ),
            repo.settingsFlow.first().perAppRules
        )
        val invalid = runCatching { repo.setPerAppRule("a=b", outerLock) }
        assertTrue(invalid.exceptionOrNull() is IllegalArgumentException)
        assertEquals(0, store.writes)
        repo.setPerAppRule("orphan", outerLock)
        assertFalse(store.data.value.contains(innerKey))
    }

    @Test
    fun incorrectPreferenceTypesDoNotEraseTheOuterDirection() = runTest {
        val store = Store(preferencesOf(
            baseKey to "one=SYSTEM_NATIVE@OUTER_ONLY",
            booleanPreferencesKey("per_app_inner_rules_v1") to true,
            stringPreferencesKey("per_app_launch_only_v1") to "one"
        ))
        val repo = SettingsRepository(store)
        val outer = AppScreenRules(AppRotationRule.SYSTEM_NATIVE, AppRotationRule.DEFAULT)
        assertEquals(outer, repo.settingsFlow.first().perAppRules["one"])
        repo.setPerAppRule("one", outer)
        assertFalse(store.data.value.contains(innerKey))
        assertFalse(store.data.value.contains(legacyKey))
    }

    @Test
    fun concurrentSavesMergeAgainstTheLatestCommittedPairs() = runTest {
        val backing = Store()
        val lock = Mutex()
        val store = object : DataStore<Preferences> by backing {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                lock.withLock {
                    // Let all callers enqueue before DataStore applies their serialized transforms.
                    yield()
                    backing.updateData(transform)
                }
        }
        val rules = mapOf(
            "one" to AppScreenRules(AppRotationRule.SYSTEM_NATIVE, AppRotationRule.FORCE_LANDSCAPE_LEFT),
            "two" to AppScreenRules(AppRotationRule.FORCE_PORTRAIT, AppRotationRule.FOLLOW_ROTATEYES),
            "three" to AppScreenRules(inner = AppRotationRule.SYSTEM_AUTO_ROTATE)
        )
        rules.map { (pkg, pair) -> launch { SettingsRepository(store).setPerAppRule(pkg, pair) } }.joinAll()
        assertEquals(rules.size, backing.writes)
        assertEquals(rules, SettingsRepository(store).settingsFlow.first().perAppRules)
    }

    @Test
    fun v100_patchPerAppRule_mergesSingleScreenWithoutClobberingOtherScreen() = runTest {
        val backing = Store()
        val lock = Mutex()
        val store = object : DataStore<Preferences> by backing {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                lock.withLock {
                    yield()
                    backing.updateData(transform)
                }
        }
        val repo = SettingsRepository(store)
        val j1 = launch { repo.setPerAppScreenRule("com.example.fold", DisplayFoldProfile.OUTER_OR_SLAB, AppRotationRule.FORCE_PORTRAIT) }
        val j2 = launch { repo.setPerAppScreenRule("com.example.fold", DisplayFoldProfile.INNER_UNFOLDED, AppRotationRule.FORCE_LANDSCAPE_LEFT) }
        listOf(j1, j2).joinAll()

        assertEquals(
            AppScreenRules(outer = AppRotationRule.FORCE_PORTRAIT, inner = AppRotationRule.FORCE_LANDSCAPE_LEFT),
            SettingsRepository(store).settingsFlow.first().perAppRules["com.example.fold"]
        )

        // Resetting only outer back to DEFAULT preserves inner!
        repo.setPerAppScreenRule("com.example.fold", DisplayFoldProfile.OUTER_OR_SLAB, AppRotationRule.DEFAULT)
        assertEquals(
            AppScreenRules(outer = AppRotationRule.DEFAULT, inner = AppRotationRule.FORCE_LANDSCAPE_LEFT),
            SettingsRepository(store).settingsFlow.first().perAppRules["com.example.fold"]
        )
    }

    @Test
    fun v100_appLanguageDefaultsToSystemAndPersistsCleanly() = runTest {
        val store = Store()
        val repo = SettingsRepository(store)
        assertEquals(dev.rotateyes.core.model.AppLanguage.SYSTEM, repo.settingsFlow.first().appLanguage)
        for (lang in dev.rotateyes.core.model.AppLanguage.entries) {
            repo.setAppLanguage(lang)
            assertEquals(lang, SettingsRepository(store).settingsFlow.first().appLanguage)
        }
    }
}
