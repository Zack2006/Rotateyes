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

/**
 * Quick Settings / Control Center master switch for Rotateyes.
 * Supports one-tap ON/OFF toggling directly from Android's Control Center, including Android 14+
 * foreground-camera trampoline launch and lockscreen unlock handoff.
 */
class SmartRotateTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        refreshTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val container = (application as RotateyesApplication).container
        if (container.isServiceActive()) {
            SmartRotateService.stop(this)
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
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val container = (application as RotateyesApplication).container
        val active = container.isServiceActive()
        tile.label = getString(R.string.tile_label)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        val fsm = container.stateMachine
        tile.subtitle = if (!active) "已关闭" else fsm.activeForegroundOverride.value.controlLabel(
            fsm.currentOrientation.value,
            container.currentDisplayGeometry().isNaturalLandscape,
            fsm.isYieldedToSystem.value,
            fsm.isGravityPassThroughActive.value
        )
        tile.updateTile()
    }
}
