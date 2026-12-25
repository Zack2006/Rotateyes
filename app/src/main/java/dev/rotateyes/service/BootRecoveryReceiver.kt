// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.rotateyes.app.RotateyesApplication
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Receives system boot and self-upgrade broadcasts so Rotateyes can restore monitoring
 * whenever the user had left Smart Rotation enabled.
 *
 * Keeps `goAsync()` alive up to 4.5s (safely under Android's 10s broadcast ANR budget) so
 * aggressive OEM ROMs (e.g. HyperOS) do not freeze the newly booted process mid-handoff before
 * ForegroundTrampolineActivity and SmartRotateService complete foreground promotion.
 */
class BootRecoveryReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext ?: return
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val app = appContext as? RotateyesApplication ?: return
        val container = app.container
        val pendingResult = goAsync()
        container.appScope.launch {
            try {
                withTimeoutOrNull(4_500L) {
                    container.awaitSettings() ?: return@withTimeoutOrNull
                    container.refreshSystemPowerSaveMode(reason = action)
                    if (!container.wantsFaceService() || container.isServiceActive()) {
                        return@withTimeoutOrNull
                    }
                    if (container.attemptAutoRecovery(reason = action)) {
                        // Retain process priority during promotion without waking every 200 ms.
                        withTimeoutOrNull(3_200L) {
                            combine(
                                container.stateMachine.state,
                                container.effectiveSettings
                            ) { _, _ ->
                                container.isServiceActive() || !container.wantsFaceService()
                            }.first { it }
                        }
                    }
                }
            } finally {
                SmartRotateService.requestTileRefresh(appContext)
                pendingResult.finish()
            }
        }
    }
}
