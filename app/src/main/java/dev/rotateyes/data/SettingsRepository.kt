package dev.rotateyes.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.CameraBusyPolicy
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.RotationMode
import dev.rotateyes.core.model.SensitivityProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "rotateyes_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val ROTATION_MODE = stringPreferencesKey("rotation_mode")
        val SENSITIVITY_PROFILE = stringPreferencesKey("sensitivity_profile_v4")
        val CAMERA_BUSY_POLICY = stringPreferencesKey("camera_busy_policy_v4")
        val FALLBACK_POLICY_V4 = stringPreferencesKey("fallback_policy_v4")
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

        AppSettings(
            rotationMode = prefs[Keys.ROTATION_MODE]
                ?.let { runCatching { RotationMode.valueOf(it) }.getOrNull() }
                ?: RotationMode.SYSTEM_SETTINGS,
            sensitivityProfile = profile,
            cameraBusyPolicy = prefs[Keys.CAMERA_BUSY_POLICY]
                ?.let { runCatching { CameraBusyPolicy.valueOf(it) }.getOrNull() }
                ?: CameraBusyPolicy.YIELD_TO_SYSTEM,
            fallbackPolicy = prefs[Keys.FALLBACK_POLICY_V4]
                ?.let { runCatching { FallbackPolicy.valueOf(it) }.getOrNull() }
                ?: FallbackPolicy.YIELD_TO_SYSTEM,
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

    suspend fun setRotationMode(mode: RotationMode) {
        context.settingsDataStore.edit { it[Keys.ROTATION_MODE] = mode.name }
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
