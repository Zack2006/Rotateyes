package dev.rotateyes.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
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
import dev.rotateyes.core.model.SensitivityProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "rotateyes_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val OUTER_ROTATION_ENGINE_V5 = stringPreferencesKey("outer_rotation_engine_v5")
        val OUTER_LAUNCHER_POLICY_V5 = stringPreferencesKey("outer_launcher_policy_v5")
        val INNER_LAUNCHER_POLICY_V5 = stringPreferencesKey("inner_launcher_policy_v5")
        val SENSITIVITY_PROFILE = stringPreferencesKey("sensitivity_profile_v4")
        val CAMERA_BUSY_POLICY = stringPreferencesKey("camera_busy_policy_v4")
        val FALLBACK_POLICY_V4 = stringPreferencesKey("fallback_policy_v4")
        val LAUNCHER_ROTATION_POLICY = stringPreferencesKey("launcher_rotation_policy_v41")
        val PER_APP_RULES = stringPreferencesKey("per_app_rules_v41")
        val GRAVITY_ALIGNED_PASS_THROUGH = booleanPreferencesKey("gravity_aligned_pass_through_v6")
        val ALLOW_REVERSE_PORTRAIT = booleanPreferencesKey("allow_reverse_portrait")
        val RECHECK_ON_UNLOCK = booleanPreferencesKey("recheck_on_unlock")
        val LOW_LIGHT_BOOST = booleanPreferencesKey("low_light_boost")
        val POST_SETTLE_RECHECK = booleanPreferencesKey("post_settle_recheck")
        val STATUS_NOTIFICATION_ENABLED = booleanPreferencesKey("status_notification_enabled")
        val EXCLUDE_FROM_RECENTS = booleanPreferencesKey("exclude_from_recents")
        val PREFERRED_OUTER_CAMERA_ID = stringPreferencesKey("preferred_outer_camera_id")
        val PREFERRED_INNER_CAMERA_ID = stringPreferencesKey("preferred_inner_camera_id")
        val GRAVITY_THRESHOLD_DEG = floatPreferencesKey("gravity_threshold_deg")
    }

    val settingsFlow: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        val profile = prefs[Keys.SENSITIVITY_PROFILE]
            ?.let { runCatching { SensitivityProfile.valueOf(it) }.getOrNull() }
            ?: SensitivityProfile.BALANCED

        val outerEngine = prefs[Keys.OUTER_ROTATION_ENGINE_V5]
            ?.let { runCatching { OuterRotationEngine.valueOf(it) }.getOrNull() }
            ?: OuterRotationEngine.SYSTEM_COHERENT

        val outerLauncher = prefs[Keys.OUTER_LAUNCHER_POLICY_V5]
            ?.let { runCatching { OuterLauncherRecentsPolicy.valueOf(it) }.getOrNull() }
            ?: OuterLauncherRecentsPolicy.COHERENT_NATIVE

        val innerLauncher = prefs[Keys.INNER_LAUNCHER_POLICY_V5]
            ?.let { runCatching { InnerLauncherPolicy.valueOf(it) }.getOrNull() }
            ?: InnerLauncherPolicy.ALLOW_ROTATE

        val (decodedRules, decodedScopes) = PerAppRuleCodec.decodeWithScopes(prefs[Keys.PER_APP_RULES])

        AppSettings(
            outerRotationEngine = outerEngine,
            outerLauncherPolicy = outerLauncher,
            innerLauncherPolicy = innerLauncher,
            rotationMode = if (outerEngine == OuterRotationEngine.OVERLAY_APP_ONLY) {
                RotationMode.OVERLAY_FORCE
            } else {
                RotationMode.SYSTEM_SETTINGS
            },
            sensitivityProfile = profile,
            cameraBusyPolicy = prefs[Keys.CAMERA_BUSY_POLICY]
                ?.let { runCatching { CameraBusyPolicy.valueOf(it) }.getOrNull() }
                ?: CameraBusyPolicy.YIELD_TO_SYSTEM,
            fallbackPolicy = prefs[Keys.FALLBACK_POLICY_V4]
                ?.let { runCatching { FallbackPolicy.valueOf(it) }.getOrNull() }
                ?: FallbackPolicy.YIELD_TO_SYSTEM,
            launcherRotationPolicy = prefs[Keys.LAUNCHER_ROTATION_POLICY]
                ?.let { runCatching { LauncherRotationPolicy.valueOf(it) }.getOrNull() }
                ?: LauncherRotationPolicy.RESPECT_SYSTEM_AUTO,
            perAppRules = decodedRules,
            perAppRuleScopes = decodedScopes,
            gravityAlignedPassThroughEnabled = prefs[Keys.GRAVITY_ALIGNED_PASS_THROUGH] ?: true,
            allowReversePortrait = prefs[Keys.ALLOW_REVERSE_PORTRAIT] ?: false,
            recheckOnUnlock = prefs[Keys.RECHECK_ON_UNLOCK] ?: true,
            lowLightBoostEnabled = prefs[Keys.LOW_LIGHT_BOOST] ?: true,
            postSettleRecheckEnabled = prefs[Keys.POST_SETTLE_RECHECK] ?: true,
            statusNotificationEnabled = prefs[Keys.STATUS_NOTIFICATION_ENABLED] ?: false,
            excludeFromRecentsEnabled = prefs[Keys.EXCLUDE_FROM_RECENTS] ?: false,
            preferredOuterCameraId = prefs[Keys.PREFERRED_OUTER_CAMERA_ID] ?: "",
            preferredInnerCameraId = prefs[Keys.PREFERRED_INNER_CAMERA_ID] ?: "",
            debounceMs = profile.stillnessWindowMs,
            cooldownMs = profile.cooldownMs,
            settleConfirmDelayMs = profile.settleConfirmDelayMs,
            settleRetryDelayMs = profile.settleRetryDelayMs,
            settleSecondRetryDelayMs = profile.settleSecondRetryDelayMs,
            postureShiftTriggerDeg = profile.postureShiftTriggerDeg,
            gravitySwitchThresholdDeg = prefs[Keys.GRAVITY_THRESHOLD_DEG] ?: 55f
        )
    }

    suspend fun setOuterRotationEngine(engine: OuterRotationEngine) {
        context.settingsDataStore.edit { it[Keys.OUTER_ROTATION_ENGINE_V5] = engine.name }
    }

    suspend fun setOuterLauncherPolicy(policy: OuterLauncherRecentsPolicy) {
        context.settingsDataStore.edit { it[Keys.OUTER_LAUNCHER_POLICY_V5] = policy.name }
    }

    suspend fun setInnerLauncherPolicy(policy: InnerLauncherPolicy) {
        context.settingsDataStore.edit { it[Keys.INNER_LAUNCHER_POLICY_V5] = policy.name }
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
        context.settingsDataStore.edit { it[Keys.SENSITIVITY_PROFILE] = profile.name }
    }

    suspend fun setCameraBusyPolicy(policy: CameraBusyPolicy) {
        context.settingsDataStore.edit { it[Keys.CAMERA_BUSY_POLICY] = policy.name }
    }

    suspend fun setFallbackPolicy(policy: FallbackPolicy) {
        context.settingsDataStore.edit { it[Keys.FALLBACK_POLICY_V4] = policy.name }
    }

    suspend fun setLauncherRotationPolicy(policy: LauncherRotationPolicy) {
        context.settingsDataStore.edit { it[Keys.LAUNCHER_ROTATION_POLICY] = policy.name }
    }

    suspend fun setPerAppRule(
        packageName: String,
        rule: AppRotationRule,
        scope: dev.rotateyes.core.model.RuleScreenScope = dev.rotateyes.core.model.RuleScreenScope.BOTH
    ) {
        context.settingsDataStore.edit { prefs ->
            val (existingRules, existingScopes) = PerAppRuleCodec.decodeWithScopes(prefs[Keys.PER_APP_RULES])
            val rulesMap = existingRules.toMutableMap()
            val scopesMap = existingScopes.toMutableMap()
            if (rule == AppRotationRule.DEFAULT) {
                rulesMap.remove(packageName)
                scopesMap.remove(packageName)
            } else {
                rulesMap[packageName] = rule
                if (scope == dev.rotateyes.core.model.RuleScreenScope.BOTH) {
                    scopesMap.remove(packageName)
                } else {
                    scopesMap[packageName] = scope
                }
            }
            prefs[Keys.PER_APP_RULES] = PerAppRuleCodec.encodeWithScopes(rulesMap, scopesMap)
        }
    }

    suspend fun clearAllPerAppRules() {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PER_APP_RULES] = ""
        }
    }

    suspend fun setGravityAlignedPassThroughEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.GRAVITY_ALIGNED_PASS_THROUGH] = enabled }
    }

    suspend fun setAllowReversePortrait(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.ALLOW_REVERSE_PORTRAIT] = enabled }
    }

    suspend fun setRecheckOnUnlock(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.RECHECK_ON_UNLOCK] = enabled }
    }

    suspend fun setLowLightBoostEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.LOW_LIGHT_BOOST] = enabled }
    }

    suspend fun setPostSettleRecheckEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.POST_SETTLE_RECHECK] = enabled }
    }

    suspend fun setStatusNotificationEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.STATUS_NOTIFICATION_ENABLED] = enabled }
    }

    suspend fun setExcludeFromRecentsEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.EXCLUDE_FROM_RECENTS] = enabled }
    }

    suspend fun setPreferredOuterCameraId(cameraId: String) {
        context.settingsDataStore.edit { it[Keys.PREFERRED_OUTER_CAMERA_ID] = cameraId }
    }

    suspend fun setPreferredInnerCameraId(cameraId: String) {
        context.settingsDataStore.edit { it[Keys.PREFERRED_INNER_CAMERA_ID] = cameraId }
    }
}
