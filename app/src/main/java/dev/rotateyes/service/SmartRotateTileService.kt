// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.service

import android.app.PendingIntent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import dev.rotateyes.R
import dev.rotateyes.app.RotateyesApplication
import dev.rotateyes.core.display.FaceServiceMode
import dev.rotateyes.core.recovery.AutoRecoveryPolicy
import dev.rotateyes.core.recovery.TileDisplayMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Passive-mode Quick Settings / Control Center master switch for Rotateyes.
 * Because ACTIVE_TILE is disabled, SystemUI binds and calls [onStartListening] every time the
 * user opens Control Center, guaranteeing the tile NEVER stays falsely lit after a reboot or
 * OEM deep power-saving process kill.
 */
class SmartRotateTileService : TileService() {

    private var listening = false
    private var settingsRefreshJob: Job? = null

    override fun onTileAdded() {
        super.onTileAdded()
        refreshTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        listening = true
        val container = (application as RotateyesApplication).container
        container.refreshSystemPowerSaveMode(reason = "tile_listening")
        refreshTile()
        settingsRefreshJob?.cancel()
        settingsRefreshJob = container.appScope.launch {
            if (!container.hasLoadedSettings) container.awaitSettings()
            val fsm = container.stateMachine
            val control = combine(
                fsm.currentOrientation, fsm.isYieldedToSystem, fsm.isGravityPassThroughActive,
                fsm.activeForegroundOverride
            ) { _, _, _, _ -> Unit }
            combine(
                control,
                fsm.state.map { container.isServiceActive() }.distinctUntilChanged(),
                container.effectivePowerSaveState
            ) { _, _, _ -> Unit }.collect {
                if (listening) refreshTile()
            }
        }
    }

    override fun onDestroy() {
        listening = false
        settingsRefreshJob?.cancel()
        super.onDestroy()
    }

    override fun onStopListening() {
        listening = false
        settingsRefreshJob?.cancel()
        settingsRefreshJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val container = (application as RotateyesApplication).container
        container.refreshSystemPowerSaveMode(reason = "tile_click")
        val powerState = container.effectivePowerSaveState.value
        val effectiveGlobal = powerState.effectiveSettings.serviceDesiredEnabled
        if (powerState.isPausedByPowerSave || (container.isServiceActive() && effectiveGlobal)) {
            SmartRotateService.stopByUser(this)
            qsTile?.let { tile ->
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = if (container.wantsFaceService()) "仅应用规则" else "已关闭"
                tile.updateTile()
            }
            return
        }

        val launchStart = Runnable {
            // unlockAndRun can resume long after the tap. Read the live policy again
            // and use the same permission checks as the main switch.
            val saving = container.refreshSystemPowerSaveMode("tile_unlocked", allowBackgroundRecovery = false)
            val pausedByPowerSave = saving && container.settings.value.powerSaveModePolicy ==
                dev.rotateyes.core.model.PowerSaveModePolicy.PAUSE_GLOBAL
            if (container.hasLoadedSettings &&
                container.hasPermissionsToStartService(FaceServiceMode.GLOBAL) &&
                (container.isServiceActive() || pausedByPowerSave) &&
                SmartRotateService.startFromForeground(this, showToastOnFailure = pausedByPowerSave)
            ) {
                refreshTile()
                return@Runnable
            }
            val trampoline = ForegroundTrampolineActivity.createStartIntent(this)
            TileServiceCompat.startActivityAndCollapse(
                this,
                PendingIntentActivityWrapper(this, 100, trampoline, PendingIntent.FLAG_UPDATE_CURRENT, false)
            )
        }

        if (isLocked) {
            unlockAndRun(launchStart)
        } else {
            launchStart.run()
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val container = (application as RotateyesApplication).container
        val powerState = container.effectivePowerSaveState.value
        val effectiveGlobal = powerState.effectiveSettings.serviceDesiredEnabled
        val active = container.isServiceActive() && effectiveGlobal
        val mode = AutoRecoveryPolicy.resolveTileMode(
            isServiceActive = active,
            settingsLoaded = container.hasLoadedSettings,
            serviceDesiredEnabled = effectiveGlobal,
            isPausedByPowerSave = powerState.isPausedByPowerSave
        )
        val label = getString(R.string.tile_label)
        val state = if (mode == TileDisplayMode.ACTIVE) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        val fsm = container.stateMachine
        val subtitle = when (mode) {
            TileDisplayMode.ACTIVE -> {
                val base = fsm.activeForegroundOverride.value.controlLabel(
                    fsm.currentOrientation.value,
                    container.currentDisplayGeometry().isNaturalLandscape,
                    fsm.isYieldedToSystem.value,
                    fsm.isGravityPassThroughActive.value
                )
                if (powerState.isDowngradedToEcoByPowerSave) "省电能效 · $base" else base
            }
            TileDisplayMode.PAUSED_POWER_SAVE -> "省电已暂停"
            TileDisplayMode.PAUSED_TAP_TO_RESUME -> "已暂停 · 点此恢复"
            TileDisplayMode.STOPPED -> if (container.isServiceActive()) "仅应用规则" else "已关闭"
        }
        if (tile.state == state && tile.label == label && tile.subtitle == subtitle) return
        tile.label = label
        tile.state = state
        tile.subtitle = subtitle
        tile.updateTile()
    }
}
