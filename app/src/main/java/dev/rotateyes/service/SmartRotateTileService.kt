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
import dev.rotateyes.core.recovery.AutoRecoveryPolicy
import dev.rotateyes.core.recovery.TileDisplayMode
import kotlinx.coroutines.Job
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
        refreshTile()
        val container = (application as RotateyesApplication).container
        if (!container.isServiceActive() && !container.hasLoadedSettings) {
            settingsRefreshJob?.cancel()
            settingsRefreshJob = container.appScope.launch {
                container.awaitSettings()
                if (listening) refreshTile()
            }
        }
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
        if (container.isServiceActive()) {
            SmartRotateService.stopByUser(this)
            qsTile?.let { tile ->
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "已关闭"
                tile.updateTile()
            }
            return
        }

        val launchStart = Runnable {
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
        val active = container.isServiceActive()
        val mode = AutoRecoveryPolicy.resolveTileMode(
            isServiceActive = active,
            settingsLoaded = container.hasLoadedSettings,
            serviceDesiredEnabled = container.settings.value.serviceDesiredEnabled
        )
        tile.label = getString(R.string.tile_label)
        tile.state = if (mode == TileDisplayMode.ACTIVE) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        val fsm = container.stateMachine
        tile.subtitle = when (mode) {
            TileDisplayMode.ACTIVE -> fsm.activeForegroundOverride.value.controlLabel(
                fsm.currentOrientation.value,
                container.currentDisplayGeometry().isNaturalLandscape,
                fsm.isYieldedToSystem.value,
                fsm.isGravityPassThroughActive.value
            )
            TileDisplayMode.PAUSED_TAP_TO_RESUME -> "已暂停 · 点此恢复"
            TileDisplayMode.STOPPED -> "已关闭"
        }
        tile.updateTile()
    }
}
