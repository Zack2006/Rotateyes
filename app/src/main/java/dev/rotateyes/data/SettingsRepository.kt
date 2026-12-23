package dev.rotateyes.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.RotationMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "rotateyes_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val ROTATION_MODE = stringPreferencesKey("rotation_mode")
        val FALLBACK_POLICY = stringPreferencesKey("fallback_policy")
        val ALLOW_REVERSE_PORTRAIT = booleanPreferencesKey("allow_reverse_portrait")
        val RECHECK_ON_UNLOCK = booleanPreferencesKey("recheck_on_unlock")
        val LOW_LIGHT_BOOST = booleanPreferencesKey("low_light_boost")
        val POST_SETTLE_RECHECK = booleanPreferencesKey("post_settle_recheck")
        val SETTLE_STILLNESS_MS = longPreferencesKey("settle_stillness_ms")
        val COOLDOWN_MS = longPreferencesKey("cooldown_ms")
        val GRAVITY_THRESHOLD_DEG = floatPreferencesKey("gravity_threshold_deg")
    }

    val settingsFlow: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        AppSettings(
            rotationMode = prefs[Keys.ROTATION_MODE]
                ?.let { runCatching { RotationMode.valueOf(it) }.getOrNull() }
                ?: RotationMode.SYSTEM_SETTINGS,
            fallbackPolicy = prefs[Keys.FALLBACK_POLICY]
                ?.let { runCatching { FallbackPolicy.valueOf(it) }.getOrNull() }
                ?: FallbackPolicy.KEEP_CURRENT,
            allowReversePortrait = prefs[Keys.ALLOW_REVERSE_PORTRAIT] ?: false,
            recheckOnUnlock = prefs[Keys.RECHECK_ON_UNLOCK] ?: true,
            lowLightBoostEnabled = prefs[Keys.LOW_LIGHT_BOOST] ?: true,
            postSettleRecheckEnabled = prefs[Keys.POST_SETTLE_RECHECK] ?: true,
            debounceMs = prefs[Keys.SETTLE_STILLNESS_MS] ?: 450L,
            cooldownMs = prefs[Keys.COOLDOWN_MS] ?: 1200L,
            gravitySwitchThresholdDeg = prefs[Keys.GRAVITY_THRESHOLD_DEG] ?: 55f
        )
    }

    suspend fun setRotationMode(mode: RotationMode) {
        context.settingsDataStore.edit { it[Keys.ROTATION_MODE] = mode.name }
    }

    suspend fun setFallbackPolicy(policy: FallbackPolicy) {
        context.settingsDataStore.edit { it[Keys.FALLBACK_POLICY] = policy.name }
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

    suspend fun setDebounceMs(ms: Long) {
        context.settingsDataStore.edit { it[Keys.SETTLE_STILLNESS_MS] = ms.coerceIn(200L, 1200L) }
    }
}
