// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.rotateyes.core.display.PerAppRuleCodec
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.CameraBusyPolicy
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.LauncherRotationPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.RotationMode
import dev.rotateyes.core.model.RuleScreenScope
import dev.rotateyes.core.model.SensitivityProfile
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import java.io.IOException

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "rotateyes_settings")

// A previous build may have written the same preference name with a different type.
// Read mismatched fields as unset, without discarding the rest of the saved preferences.
private inline fun <reified T> Preferences.read(key: Preferences.Key<T>): T? {
    val value: Any? = this[key]
    return value as? T
}

private inline fun <reified T : Enum<T>> Preferences.readEnum(key: Preferences.Key<String>, default: T): T {
    val name = read(key) ?: return default
    return enumValues<T>().firstOrNull { it.name == name } ?: default
}

class SettingsRepository internal constructor(private val store: DataStore<Preferences>) {
    constructor(context: Context) : this(context.settingsDataStore)

    private object Keys {
        val OUTER_ROTATION_ENGINE_V5 = stringPreferencesKey("outer_rotation_engine_v5")
        val OUTER_LAUNCHER_POLICY_V5 = stringPreferencesKey("outer_launcher_policy_v5")
        val INNER_LAUNCHER_POLICY_V5 = stringPreferencesKey("inner_launcher_policy_v5")
        val SENSITIVITY_PROFILE = stringPreferencesKey("sensitivity_profile_v4")
        val CAMERA_BUSY_POLICY = stringPreferencesKey("camera_busy_policy_v4")
        val FALLBACK_POLICY_V4 = stringPreferencesKey("fallback_policy_v4")
        val LAUNCHER_ROTATION_POLICY = stringPreferencesKey("launcher_rotation_policy_v41")
        val PER_APP_RULES = stringPreferencesKey("per_app_rules_v41")
        val PER_APP_LAUNCH_ONLY = stringSetPreferencesKey("per_app_launch_only_v1")
        val GRAVITY_ALIGNED_PASS_THROUGH = booleanPreferencesKey("gravity_aligned_pass_through_v6")
        val ALLOW_REVERSE_PORTRAIT = booleanPreferencesKey("allow_reverse_portrait")
        val RECHECK_ON_UNLOCK = booleanPreferencesKey("recheck_on_unlock")
        val LOW_LIGHT_BOOST = booleanPreferencesKey("low_light_boost")
        val POST_SETTLE_RECHECK = booleanPreferencesKey("post_settle_recheck")
        val PITCH_NUDGE_ENABLED = booleanPreferencesKey("pitch_nudge_enabled_v84")
        val STATUS_NOTIFICATION_ENABLED = booleanPreferencesKey("status_notification_enabled")
        val EXCLUDE_FROM_RECENTS = booleanPreferencesKey("exclude_from_recents")
        val SERVICE_DESIRED_ENABLED = booleanPreferencesKey("service_desired_enabled")
        val PREFERRED_OUTER_CAMERA_ID = stringPreferencesKey("preferred_outer_camera_id")
        val PREFERRED_INNER_CAMERA_ID = stringPreferencesKey("preferred_inner_camera_id")
        val GRAVITY_THRESHOLD_DEG = floatPreferencesKey("gravity_threshold_deg")
    }

    private val readFailure = MutableStateFlow(false)
    val readFailed = readFailure.asStateFlow()

    private val defaults = AppSettings()

    // Keep the last good snapshot while storage is unavailable. Emitting empty preferences
    // here would silently remove active rules, and a one-shot catch would stop future updates.
    val settingsFlow: Flow<AppSettings> = store.data
        .retryWhen { cause, attempt ->
            if (cause !is IOException) return@retryWhen false
            readFailure.value = true
            delay(500L shl attempt.coerceAtMost(6).toInt())
            true
        }
        .map { prefs ->
            val (rules, scopes) = PerAppRuleCodec.decodeWithScopes(prefs.read(Keys.PER_APP_RULES))
            val settings = AppSettings(
                outerRotationEngine = prefs.readEnum(Keys.OUTER_ROTATION_ENGINE_V5, defaults.outerRotationEngine),
                outerLauncherPolicy = prefs.readEnum(Keys.OUTER_LAUNCHER_POLICY_V5, defaults.outerLauncherPolicy),
                innerLauncherPolicy = prefs.readEnum(Keys.INNER_LAUNCHER_POLICY_V5, defaults.innerLauncherPolicy),
                sensitivityProfile = readSensitivityProfile(prefs),
                cameraBusyPolicy = prefs.readEnum(Keys.CAMERA_BUSY_POLICY, defaults.cameraBusyPolicy),
                fallbackPolicy = prefs.readEnum(Keys.FALLBACK_POLICY_V4, defaults.fallbackPolicy),
                launcherRotationPolicy = prefs.readEnum(Keys.LAUNCHER_ROTATION_POLICY, defaults.launcherRotationPolicy),
                perAppRules = rules,
                perAppRuleScopes = scopes,
                perAppLaunchOnly = prefs.read(Keys.PER_APP_LAUNCH_ONLY)?.intersect(rules.keys).orEmpty(),
                gravityAlignedPassThroughEnabled = prefs.read(Keys.GRAVITY_ALIGNED_PASS_THROUGH)
                    ?: defaults.gravityAlignedPassThroughEnabled,
                allowReversePortrait = prefs.read(Keys.ALLOW_REVERSE_PORTRAIT) ?: defaults.allowReversePortrait,
                recheckOnUnlock = prefs.read(Keys.RECHECK_ON_UNLOCK) ?: defaults.recheckOnUnlock,
                lowLightBoostEnabled = prefs.read(Keys.LOW_LIGHT_BOOST) ?: defaults.lowLightBoostEnabled,
                postSettleRecheckEnabled = prefs.read(Keys.POST_SETTLE_RECHECK) ?: defaults.postSettleRecheckEnabled,
                pitchNudgeEnabled = prefs.read(Keys.PITCH_NUDGE_ENABLED) ?: defaults.pitchNudgeEnabled,
                statusNotificationEnabled = prefs.read(Keys.STATUS_NOTIFICATION_ENABLED) ?: defaults.statusNotificationEnabled,
                excludeFromRecentsEnabled = prefs.read(Keys.EXCLUDE_FROM_RECENTS) ?: defaults.excludeFromRecentsEnabled,
                serviceDesiredEnabled = prefs.read(Keys.SERVICE_DESIRED_ENABLED) ?: defaults.serviceDesiredEnabled,
                preferredOuterCameraId = prefs.read(Keys.PREFERRED_OUTER_CAMERA_ID).orEmpty(),
                preferredInnerCameraId = prefs.read(Keys.PREFERRED_INNER_CAMERA_ID).orEmpty(),
                gravitySwitchThresholdDeg = prefs.read(Keys.GRAVITY_THRESHOLD_DEG)?.takeIf { it in 0f..90f }
                    ?: defaults.gravitySwitchThresholdDeg
            )
            readFailure.value = false
            settings
        }

    private fun readSensitivityProfile(prefs: Preferences): SensitivityProfile =
        when (val raw = prefs.read(Keys.SENSITIVITY_PROFILE)) {
            null -> defaults.sensitivityProfile
            "ULTRA_SAVER", "CONSERVATIVE" -> SensitivityProfile.POWER_SAVER
            else -> SensitivityProfile.entries.firstOrNull { it.name == raw } ?: defaults.sensitivityProfile
        }

    suspend fun setOuterRotationEngine(engine: OuterRotationEngine) {
        store.edit { it[Keys.OUTER_ROTATION_ENGINE_V5] = engine.name }
    }

    suspend fun setOuterLauncherPolicy(policy: OuterLauncherRecentsPolicy) {
        store.edit { it[Keys.OUTER_LAUNCHER_POLICY_V5] = policy.name }
    }

    suspend fun setInnerLauncherPolicy(policy: InnerLauncherPolicy) {
        store.edit { it[Keys.INNER_LAUNCHER_POLICY_V5] = policy.name }
    }

    suspend fun setRotationMode(mode: RotationMode) {
        val engine = if (mode == RotationMode.OVERLAY_FORCE) {
            OuterRotationEngine.OVERLAY_APP_ONLY
        } else {
            OuterRotationEngine.SYSTEM_COHERENT
        }
        setOuterRotationEngine(engine)
    }

    suspend fun setSensitivityProfile(profile: SensitivityProfile) {
        store.edit { it[Keys.SENSITIVITY_PROFILE] = profile.name }
    }

    suspend fun setCameraBusyPolicy(policy: CameraBusyPolicy) {
        store.edit { it[Keys.CAMERA_BUSY_POLICY] = policy.name }
    }

    suspend fun setFallbackPolicy(policy: FallbackPolicy) {
        store.edit { it[Keys.FALLBACK_POLICY_V4] = policy.name }
    }

    suspend fun setLauncherRotationPolicy(policy: LauncherRotationPolicy) {
        store.edit { it[Keys.LAUNCHER_ROTATION_POLICY] = policy.name }
    }

    suspend fun setPerAppRule(
        packageName: String,
        rule: AppRotationRule,
        scope: RuleScreenScope = RuleScreenScope.BOTH,
        launchOnly: Boolean = false
    ) {
        require(PerAppRuleCodec.validKey(packageName))
        store.edit { prefs ->
            val (existingRules, existingScopes) = PerAppRuleCodec.decodeWithScopes(prefs.read(Keys.PER_APP_RULES))
            val rulesMap = existingRules.toMutableMap()
            val scopesMap = existingScopes.toMutableMap()
            if (rule == AppRotationRule.DEFAULT) {
                rulesMap.remove(packageName)
                scopesMap.remove(packageName)
            } else {
                rulesMap[packageName] = rule
                if (scope == RuleScreenScope.BOTH) {
                    scopesMap.remove(packageName)
                } else {
                    scopesMap[packageName] = scope
                }
            }
            // Keep the v41 format intact and commit duration with the rule and screen scope.
            // Drop stale flags before adding a new rule so it never inherits an orphaned option.
            val launchPackages = prefs.read(Keys.PER_APP_LAUNCH_ONLY).orEmpty()
                .filterTo(mutableSetOf()) { it in existingRules }
            if (launchOnly && rule != AppRotationRule.DEFAULT) {
                launchPackages.add(packageName)
            } else {
                launchPackages.remove(packageName)
            }
            if (launchPackages.isEmpty()) prefs.remove(Keys.PER_APP_LAUNCH_ONLY)
            else prefs[Keys.PER_APP_LAUNCH_ONLY] = launchPackages
            prefs[Keys.PER_APP_RULES] = PerAppRuleCodec.encodeWithScopes(rulesMap, scopesMap)
        }
    }

    suspend fun clearAllPerAppRules() {
        store.edit { prefs ->
            prefs[Keys.PER_APP_RULES] = ""
            prefs.remove(Keys.PER_APP_LAUNCH_ONLY)
        }
    }

    suspend fun setGravityAlignedPassThroughEnabled(enabled: Boolean) {
        store.edit { it[Keys.GRAVITY_ALIGNED_PASS_THROUGH] = enabled }
    }

    suspend fun setAllowReversePortrait(enabled: Boolean) {
        store.edit { it[Keys.ALLOW_REVERSE_PORTRAIT] = enabled }
    }

    suspend fun setRecheckOnUnlock(enabled: Boolean) {
        store.edit { it[Keys.RECHECK_ON_UNLOCK] = enabled }
    }

    suspend fun setLowLightBoostEnabled(enabled: Boolean) {
        store.edit { it[Keys.LOW_LIGHT_BOOST] = enabled }
    }

    suspend fun setPostSettleRecheckEnabled(enabled: Boolean) {
        store.edit { it[Keys.POST_SETTLE_RECHECK] = enabled }
    }

    suspend fun setPitchNudgeEnabled(enabled: Boolean) {
        store.edit { it[Keys.PITCH_NUDGE_ENABLED] = enabled }
    }

    suspend fun setStatusNotificationEnabled(enabled: Boolean) {
        store.edit { it[Keys.STATUS_NOTIFICATION_ENABLED] = enabled }
    }

    suspend fun setExcludeFromRecentsEnabled(enabled: Boolean) {
        store.edit { it[Keys.EXCLUDE_FROM_RECENTS] = enabled }
    }

    suspend fun setServiceDesiredEnabled(enabled: Boolean) {
        store.edit { it[Keys.SERVICE_DESIRED_ENABLED] = enabled }
    }

    suspend fun setPreferredOuterCameraId(cameraId: String) {
        store.edit { it[Keys.PREFERRED_OUTER_CAMERA_ID] = cameraId }
    }

    suspend fun setPreferredInnerCameraId(cameraId: String) {
        store.edit { it[Keys.PREFERRED_INNER_CAMERA_ID] = cameraId }
    }
}
