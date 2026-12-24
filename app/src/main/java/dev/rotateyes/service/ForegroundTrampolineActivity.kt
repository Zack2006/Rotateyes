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

/** Start a while-in-use camera service only while this tile/recovery activity is visible. */
class ForegroundTrampolineActivity : ComponentActivity() {
    private var startJob: Job? = null

    override fun onResume() {
        super.onResume()
        startJob = lifecycleScope.launch {
            val container = (application as RotateyesApplication).container
            val settings = container.awaitSettings()
            if (settings == null || !SmartRotateService.startFromForeground(this@ForegroundTrampolineActivity)) {
                startActivity(
                    Intent(this@ForegroundTrampolineActivity, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
            }
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onPause() {
        startJob?.cancel()
        super.onPause()
    }

    companion object {
        fun createStartIntent(context: Context): Intent =
            Intent(context, ForegroundTrampolineActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }
}
