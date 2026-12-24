// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.service

import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.rotateyes.app.RotateyesApplication
import dev.rotateyes.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Start a while-in-use camera service only while this invisible trampoline activity is visible.
 * Supports both explicit user actions (QS tile / recovery notification) and silent background
 * auto-recovery (after reboot or OEM deep power saving) without popping MainActivity unexpectedly.
 */
class ForegroundTrampolineActivity : ComponentActivity() {
    private var startJob: Job? = null

    override fun onResume() {
        super.onResume()
        val silentAutoRecovery = intent?.getBooleanExtra(EXTRA_SILENT_AUTO_RECOVERY, false) == true
        startJob = lifecycleScope.launch {
            val container = (application as RotateyesApplication).container
            val settings = container.awaitSettings()
            if (container.isServiceActive()) {
                finishSilently()
                return@launch
            }
            if (silentAutoRecovery && settings?.serviceDesiredEnabled != true) {
                finishSilently()
                return@launch
            }
            val started = settings != null &&
                SmartRotateService.startFromForeground(
                    context = this@ForegroundTrampolineActivity,
                    showToastOnFailure = !silentAutoRecovery
                )
            if (started) {
                container.setServiceDesiredEnabled(true)
            } else if (silentAutoRecovery) {
                SmartRotateService.postRecoveryNotification(this@ForegroundTrampolineActivity)
                SmartRotateService.requestTileRefresh(this@ForegroundTrampolineActivity)
            } else {
                startActivity(
                    Intent(this@ForegroundTrampolineActivity, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
            }
            finishSilently()
        }
    }

    override fun onPause() {
        startJob?.cancel()
        super.onPause()
    }

    private fun finishSilently() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val EXTRA_SILENT_AUTO_RECOVERY = "dev.rotateyes.extra.SILENT_AUTO_RECOVERY"

        fun createStartIntent(context: Context): Intent =
            Intent(context, ForegroundTrampolineActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)

        fun createAutoRecoveryIntent(context: Context): Intent =
            Intent(context, ForegroundTrampolineActivity::class.java)
                .putExtra(EXTRA_SILENT_AUTO_RECOVERY, true)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
    }
}
