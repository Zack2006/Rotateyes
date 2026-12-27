// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.rotateyes.core.display.PerAppRuleCodec
import dev.rotateyes.core.model.AppLanguage
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.CameraBusyPolicy
import dev.rotateyes.core.model.DarkEnhancementMode
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.PowerSaveModePolicy
import dev.rotateyes.core.model.RuleScreenScope
import dev.rotateyes.core.model.SensitivityProfile
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import java.io.IOException

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "rotateyes_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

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
        val POWER_SAVE_MODE_POLICY = stringPreferencesKey("power_save_mode_policy_v1")
        val CAMERA_BUSY_POLICY = stringPreferencesKey("camera_busy_policy_v4")
        val FALLBACK_POLICY_V4 = stringPreferencesKey("fallback_policy_v4")
        val PER_APP_RULES = stringPreferencesKey("per_app_rules_v41")
        val PER_APP_INNER_RULES = stringPreferencesKey("per_app_inner_rules_v1")
        val LEGACY_LAUNCH_ONLY = stringSetPreferencesKey("per_app_launch_only_v1")
        val GRAVITY_ALIGNED_PASS_THROUGH = booleanPreferencesKey("gravity_aligned_pass_through_v6")
        val ALLOW_REVERSE_PORTRAIT = booleanPreferencesKey("allow_reverse_portrait")
        val RECHECK_ON_UNLOCK = booleanPreferencesKey("recheck_on_unlock")
        val LOW_LIGHT_BOOST = booleanPreferencesKey("low_light_boost")
        val DARK_RESCUE_ENABLED = booleanPreferencesKey("dark_rescue_enabled_v814")
        val POST_SETTLE_RECHECK = booleanPreferencesKey("post_settle_recheck")
        val PITCH_NUDGE_ENABLED = booleanPreferencesKey("pitch_nudge_enabled_v84")
        val STATUS_NOTIFICATION_ENABLED = booleanPreferencesKey("status_notification_enabled")
        val EXCLUDE_FROM_RECENTS = booleanPreferencesKey("exclude_from_recents")
        val SERVICE_DESIRED_ENABLED = booleanPreferencesKey("service_desired_enabled")
        val PREFERRED_OUTER_CAMERA_ID = stringPreferencesKey("preferred_outer_camera_id")
        val PREFERRED_INNER_CAMERA_ID = stringPreferencesKey("preferred_inner_camera_id")
        val APP_LANGUAGE = stringPreferencesKey("app_language_v100")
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
            // Before v0.8.14 a user could only disable the light pass. Do not
            // implicitly reopen the camera on upgrade. An explicit rescue opt-in
            // wins in the legacy rescue-only combination and includes light first.
            val boost = prefs.read(Keys.LOW_LIGHT_BOOST) ?: defaults.lowLightBoostEnabled
            val rescue = prefs.read(Keys.DARK_RESCUE_ENABLED) ?: (boost && defaults.darkRescueEnabled)
            val settings = AppSettings(
                outerRotationEngine = prefs.readEnum(Keys.OUTER_ROTATION_ENGINE_V5, defaults.outerRotationEngine),
                outerLauncherPolicy = prefs.readEnum(Keys.OUTER_LAUNCHER_POLICY_V5, defaults.outerLauncherPolicy),
                innerLauncherPolicy = prefs.readEnum(Keys.INNER_LAUNCHER_POLICY_V5, defaults.innerLauncherPolicy),
                sensitivityProfile = readSensitivityProfile(prefs),
                powerSaveModePolicy = prefs.readEnum(Keys.POWER_SAVE_MODE_POLICY, defaults.powerSaveModePolicy),
                cameraBusyPolicy = prefs.readEnum(Keys.CAMERA_BUSY_POLICY, defaults.cameraBusyPolicy),
                fallbackPolicy = prefs.readEnum(Keys.FALLBACK_POLICY_V4, defaults.fallbackPolicy),
                perAppRules = prefs.readAppRules(),
                gravityAlignedPassThroughEnabled = prefs.read(Keys.GRAVITY_ALIGNED_PASS_THROUGH)
                    ?: defaults.gravityAlignedPassThroughEnabled,
                allowReversePortrait = prefs.read(Keys.ALLOW_REVERSE_PORTRAIT) ?: defaults.allowReversePortrait,
                recheckOnUnlock = prefs.read(Keys.RECHECK_ON_UNLOCK) ?: defaults.recheckOnUnlock,
                lowLightBoostEnabled = boost || rescue,
                darkRescueEnabled = rescue,
                postSettleRecheckEnabled = prefs.read(Keys.POST_SETTLE_RECHECK) ?: defaults.postSettleRecheckEnabled,
                pitchNudgeEnabled = prefs.read(Keys.PITCH_NUDGE_ENABLED) ?: defaults.pitchNudgeEnabled,
                statusNotificationEnabled = prefs.read(Keys.STATUS_NOTIFICATION_ENABLED) ?: defaults.statusNotificationEnabled,
                excludeFromRecentsEnabled = prefs.read(Keys.EXCLUDE_FROM_RECENTS) ?: defaults.excludeFromRecentsEnabled,
                serviceDesiredEnabled = prefs.read(Keys.SERVICE_DESIRED_ENABLED) ?: defaults.serviceDesiredEnabled,
                preferredOuterCameraId = prefs.read(Keys.PREFERRED_OUTER_CAMERA_ID).orEmpty(),
                preferredInnerCameraId = prefs.read(Keys.PREFERRED_INNER_CAMERA_ID).orEmpty(),
                appLanguage = prefs.readEnum(Keys.APP_LANGUAGE, defaults.appLanguage)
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

    suspend fun setSensitivityProfile(profile: SensitivityProfile) {
        store.edit { it[Keys.SENSITIVITY_PROFILE] = profile.name }
    }

    suspend fun setPowerSaveModePolicy(policy: PowerSaveModePolicy) {
        store.edit { it[Keys.POWER_SAVE_MODE_POLICY] = policy.name }
    }

    suspend fun setCameraBusyPolicy(policy: CameraBusyPolicy) {
        store.edit { it[Keys.CAMERA_BUSY_POLICY] = policy.name }
    }

    suspend fun setFallbackPolicy(policy: FallbackPolicy) {
        store.edit { it[Keys.FALLBACK_POLICY_V4] = policy.name }
    }

    private fun Preferences.readAppRules(): Map<String, AppScreenRules> {
        val (base, scopes) = PerAppRuleCodec.decodeWithScopes(read(Keys.PER_APP_RULES))
        if (base.isEmpty()) return emptyMap()
        val (inner, innerScopes) = PerAppRuleCodec.decodeWithScopes(read(Keys.PER_APP_INNER_RULES))
        // v0.8.5 launch-only flags are obsolete. Keep the original direction and screen scope.
        return base.mapValues { (pkg, rule) ->
            when (scopes[pkg]) {
                RuleScreenScope.INNER_ONLY -> AppScreenRules(inner = rule)
                RuleScreenScope.OUTER_ONLY -> {
                    // Only a distinct, unscoped supplement can extend an outer-only v41 entry.
                    val extra = inner[pkg]?.takeIf { it != rule && pkg !in innerScopes }
                    AppScreenRules(rule, extra ?: AppRotationRule.DEFAULT)
                }
                RuleScreenScope.BOTH, null -> AppScreenRules(rule)
            }
        }
    }

    private fun MutablePreferences.writeAppRules(entries: Map<String, AppScreenRules>) {
        val base = mutableMapOf<String, AppRotationRule>()
        val scopes = mutableMapOf<String, RuleScreenScope>()
        val inner = mutableMapOf<String, AppRotationRule>()
        for ((pkg, rules) in entries) {
            if (!rules.configured) continue
            when {
                rules.outer == rules.inner -> base[pkg] = rules.outer
                rules.outer == AppRotationRule.DEFAULT -> {
                    base[pkg] = rules.inner
                    scopes[pkg] = RuleScreenScope.INNER_ONLY
                }
                else -> {
                    // Older builds must never apply the outer direction to the inner display.
                    base[pkg] = rules.outer
                    scopes[pkg] = RuleScreenScope.OUTER_ONLY
                    if (rules.inner != AppRotationRule.DEFAULT) inner[pkg] = rules.inner
                }
            }
        }
        if (base.isEmpty()) remove(Keys.PER_APP_RULES)
        else this[Keys.PER_APP_RULES] = PerAppRuleCodec.encodeWithScopes(base, scopes)
        if (inner.isEmpty()) remove(Keys.PER_APP_INNER_RULES)
        else this[Keys.PER_APP_INNER_RULES] = PerAppRuleCodec.encode(inner)
        remove(Keys.LEGACY_LAUNCH_ONLY)
    }

    suspend fun setPerAppRule(packageName: String, rules: AppScreenRules) {
        require(PerAppRuleCodec.validKey(packageName))
        store.edit { prefs ->
            val entries = prefs.readAppRules().toMutableMap()
            if (rules.configured) entries[packageName] = rules else entries.remove(packageName)
            prefs.writeAppRules(entries)
        }
    }

    /**
     * Atomically patches only the modified display slot(s) of [packageName] inside a single
     * DataStore transaction, preventing a stale snapshot from overwriting the other screen's rule.
     */
    suspend fun patchPerAppRule(
        packageName: String,
        outer: AppRotationRule? = null,
        inner: AppRotationRule? = null
    ) {
        require(PerAppRuleCodec.validKey(packageName))
        if (outer == null && inner == null) return
        store.edit { prefs ->
            val entries = prefs.readAppRules().toMutableMap()
            val existing = entries[packageName] ?: AppScreenRules()
            val merged = AppScreenRules(
                outer = outer ?: existing.outer,
                inner = inner ?: existing.inner
            )
            if (merged.configured) entries[packageName] = merged else entries.remove(packageName)
            prefs.writeAppRules(entries)
        }
    }

    suspend fun setPerAppScreenRule(
        packageName: String,
        profile: DisplayFoldProfile,
        rule: AppRotationRule
    ) {
        when (profile) {
            DisplayFoldProfile.OUTER_OR_SLAB -> patchPerAppRule(packageName, outer = rule)
            DisplayFoldProfile.INNER_UNFOLDED -> patchPerAppRule(packageName, inner = rule)
        }
    }

    suspend fun clearAllPerAppRules() {
        store.edit { it.writeAppRules(emptyMap()) }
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

    suspend fun setDarkEnhancementMode(mode: DarkEnhancementMode) {
        store.edit {
            it[Keys.LOW_LIGHT_BOOST] = mode.lowLightBoostEnabled
            it[Keys.DARK_RESCUE_ENABLED] = mode.darkRescueEnabled
        }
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

    suspend fun setAppLanguage(language: AppLanguage) {
        store.edit { it[Keys.APP_LANGUAGE] = language.name }
    }
}
