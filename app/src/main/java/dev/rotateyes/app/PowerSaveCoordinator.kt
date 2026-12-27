// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.EffectivePowerSaveState
import dev.rotateyes.core.model.PowerSavePolicyResolver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Non-destructive OS Battery Saver coordinator. Observes [PowerManager.ACTION_POWER_SAVE_MODE_CHANGED]
 * and computes effective runtime [AppSettings] overlays without ever mutating persisted DataStore
 * user preferences — guaranteeing exact restoration across reboots, deep sleep kills, and rapid toggles.
 */
internal class PowerSaveCoordinator(
    private val appContext: Context,
    private val powerManager: PowerManager,
    initialSettings: AppSettings
) {
    private val _systemPowerSaveMode = MutableStateFlow(
        runCatching { powerManager.isPowerSaveMode }.getOrDefault(false)
    )

    private val _effectiveState = MutableStateFlow(
        PowerSavePolicyResolver.resolve(initialSettings, _systemPowerSaveMode.value)
    )
    val effectiveState: StateFlow<EffectivePowerSaveState> = _effectiveState.asStateFlow()

    private val _effectiveSettings = MutableStateFlow(_effectiveState.value.effectiveSettings)
    val effectiveSettings: StateFlow<AppSettings> = _effectiveSettings.asStateFlow()

    fun registerBroadcastReceiver(onChanged: (reason: String) -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) {
                    onChanged("power_save_broadcast")
                }
            }
        }
        runCatching {
            // ACTION_POWER_SAVE_MODE_CHANGED is an OS-protected system broadcast.
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED
            )
        }
    }

    /** Refreshes live Battery Saver flag; returns Pair(liveState, didChange). */
    fun pollSystemMode(): Pair<Boolean, Boolean> {
        val live = runCatching { powerManager.isPowerSaveMode }.getOrDefault(_systemPowerSaveMode.value)
        val changed = live != _systemPowerSaveMode.value
        if (changed) {
            _systemPowerSaveMode.value = live
        }
        return live to changed
    }

    /** Recomputes effective state for [rawSettings]; returns Pair(previous, next). */
    fun recompute(rawSettings: AppSettings): Pair<EffectivePowerSaveState, EffectivePowerSaveState> {
        val prev = _effectiveState.value
        val next = PowerSavePolicyResolver.resolve(rawSettings, _systemPowerSaveMode.value)
        _effectiveState.value = next
        _effectiveSettings.value = next.effectiveSettings
        return prev to next
    }
}
