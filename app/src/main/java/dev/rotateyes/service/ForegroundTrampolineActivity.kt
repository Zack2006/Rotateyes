package dev.rotateyes.service

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.content.ContextCompat
import dev.rotateyes.app.RotateyesApplication
import dev.rotateyes.ui.MainActivity

/**
 * Invisible zero-animation trampoline activity used on Android 14+ to satisfy the
 * "while-in-use" foreground requirement when starting FOREGROUND_SERVICE_TYPE_CAMERA
 * from Quick Settings Tile or Recovery Notification.
 */
class ForegroundTrampolineActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val container = (application as RotateyesApplication).container
        val hasCamera = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        val hasRotationPerm = container.getControllerForMode(container.settings.value.rotationMode).hasPermission()

        if (hasCamera && hasRotationPerm) {
            SmartRotateService.startFromForeground(this)
        } else {
            // Missing required permission -> bring user to MainActivity permission setup
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }

        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        fun createStartIntent(context: Context): Intent =
            Intent(context, ForegroundTrampolineActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }
}
