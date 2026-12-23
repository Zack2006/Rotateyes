package dev.rotateyes.service

import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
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
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "已关闭"
                }
                tile.updateTile()
            }
            return
        }

        val launchStart = Runnable {
            val trampoline = ForegroundTrampolineActivity.createStartIntent(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pending = PendingIntent.getActivity(
                    this,
                    100,
                    trampoline,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(trampoline)
            }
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !active -> "已关闭"
                container.stateMachine.isYieldedToSystem.value -> "系统接管"
                else -> container.stateMachine.currentOrientation.value.shortLabel
            }
        }
        tile.updateTile()
    }
}
