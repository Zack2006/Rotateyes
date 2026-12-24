// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.rotateyes.app.RotateyesApplication
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Receives system boot and self-upgrade broadcasts so Rotateyes can restore monitoring
 * (via silent trampoline when eligible, unlock watcher while locked, or 1-tap recovery
 * notification) whenever the user had left Smart Rotation enabled.
 */
class BootRecoveryReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext ?: return
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val app = appContext as? RotateyesApplication ?: return
        val pendingResult = goAsync()
        app.container.appScope.launch {
            try {
                withTimeoutOrNull(3_000L) {
                    app.container.awaitSettings()
                    app.container.attemptAutoRecovery(reason = action)
                }
            } finally {
                SmartRotateService.requestTileRefresh(appContext)
                pendingResult.finish()
            }
        }
    }
}
