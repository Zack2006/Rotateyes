package dev.rotateyes.service

import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.rotateyes.app.RotateyesApplication

class SmartRotateTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val container = (application as RotateyesApplication).container
        if (container.isServiceActive()) {
            SmartRotateService.stop(this)
        } else {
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
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val container = (application as RotateyesApplication).container
        val active = container.isServiceActive()
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) {
                container.stateMachine.currentOrientation.value.shortLabel
            } else {
                "已关闭"
            }
        }
        tile.updateTile()
    }
}
