// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.service

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.rotateyes.app.RotateyesApplication
import dev.rotateyes.ui.MainActivity
import kotlinx.coroutines.launch

/**
 * Invisible foreground trampoline for starting Android 14–17 while-in-use camera FGS.
 *
 * CRITICAL ANDROID 14–17 INVARIANT:
 * Calling `startForegroundService()` is asynchronous IPC. If this activity calls `finish()`
 * immediately on the next line, the activity can be destroyed BEFORE `SmartRotateService`
 * reaches `ServiceCompat.startForeground(FOREGROUND_SERVICE_TYPE_CAMERA)` on a busy cold boot,
 * causing Android 14–17 to throw `SecurityException`.
 *
 * Therefore we:
 * 1. Post one frame on `window.decorView` so the translucent window is attached & visible;
 * 2. Dispatch `SmartRotateService.startFromForeground()`;
 * 3. STAY RESUMED AND VISIBLE while awaiting `container.foregroundStart.awaitPromotion()`;
 * 4. Finish silently with 0 animation the instant `startForeground(CAMERA)` confirms completion.
 */
class ForegroundTrampolineActivity : ComponentActivity() {
    private var launchedAttempt = false
    private var escalatedToInteractive = false
    private var escalatedToUserStart = false
    private var escalationFailed = false
    private var awaitingPromotion = false
    private var recoveryNoticeTapped = false
    private var serviceStartConfirmed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        }
        if (savedInstanceState == null) acknowledgeRecoveryTap(intent)
    }

    private fun acknowledgeRecoveryTap(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_RESTORE_ONLY, false) == true &&
            !intent.getBooleanExtra(EXTRA_SILENT_AUTO_RECOVERY, false)
        ) {
            recoveryNoticeTapped = true
            (application as RotateyesApplication).container.onRecoveryNoticeTapped()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acknowledgeRecoveryTap(intent)
        val silent = intent.getBooleanExtra(EXTRA_SILENT_AUTO_RECOVERY, false)
        val restoreOnly = intent.getBooleanExtra(EXTRA_RESTORE_ONLY, silent)
        if (!silent) escalatedToInteractive = true
        if (!restoreOnly) {
            escalatedToUserStart = true
            // Commit the new tap now. A later OFF must win even if promotion is delayed.
            if (awaitingPromotion && !SmartRotateService.startFromForeground(this)) {
                escalationFailed = true
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (launchedAttempt) return
        launchedAttempt = true
        val container = (application as RotateyesApplication).container
        val initialSilent = intent?.getBooleanExtra(EXTRA_SILENT_AUTO_RECOVERY, false) == true
        val initialRestoreOnly = intent?.getBooleanExtra(EXTRA_RESTORE_ONLY, initialSilent) == true

        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            lifecycleScope.launch {
                val settings = container.awaitSettings()
                if (isFinishing || isDestroyed) return@launch
                val locked = !isScreenAwakeAndUnlocked()
                if (locked || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                    if (locked && container.needsAutoRecoveryFastCheck()) {
                        if (initialSilent) container.retryAfterInterruptedLaunch()
                        else container.attemptAutoRecovery("trampoline_locked")
                    }
                    finishSilently()
                    return@launch
                }
                val silentAutoRecovery = initialSilent && !escalatedToInteractive
                val restoreOnly = initialRestoreOnly && !escalatedToUserStart
                if (container.isServiceActive()) {
                    serviceStartConfirmed = true
                    if (!restoreOnly && !SmartRotateService.startFromForeground(this@ForegroundTrampolineActivity)) {
                        openMainActivity()
                    }
                    finishSilently()
                    return@launch
                }
                if (restoreOnly && (settings == null || !container.wantsFaceService())) {
                    if (!silentAutoRecovery) openMainActivity()
                    finishSilently()
                    return@launch
                }
                if (silentAutoRecovery) {
                    container.recordRecoveryTrace("无感跳板已弹出，正在前台启动核心服务…")
                }
                val dispatched = settings != null &&
                    SmartRotateService.startFromForeground(
                        context = this@ForegroundTrampolineActivity,
                        showToastOnFailure = !silentAutoRecovery,
                        restoreOnly = restoreOnly
                    )
                if (dispatched || initialSilent) container.markTrampolineEntered()
                if (dispatched && !restoreOnly && container.effectivePowerSaveState.value.isPausedByPowerSave) {
                    // The tile enabled a paused preference. No camera service was requested.
                    serviceStartConfirmed = true
                    finishSilently()
                    return@launch
                }
                awaitingPromotion = dispatched
                val promoted = dispatched && (container.isServiceActive() ||
                    container.foregroundStart.awaitPromotion())
                awaitingPromotion = false
                val finalSilent = initialSilent && !escalatedToInteractive

                if (promoted && !escalationFailed) {
                    serviceStartConfirmed = true
                    if (finalSilent) {
                        container.recordRecoveryTrace("自启成功：核心服务已在前台就绪")
                    }
                } else if (escalationFailed) {
                    openMainActivity()
                } else if (finalSilent) {
                    if (!container.wantsFaceService()) {
                        finishSilently()
                        return@launch
                    }
                    val alerted = container.postRecoveryNotificationOnce()
                    val notice = if (alerted) "，已发出恢复通知" else ""
                    container.recordRecoveryTrace(
                        "跳板启动超时或被系统拒绝（${container.lastFgsError ?: "未知原因"}）$notice"
                    )
                    SmartRotateService.requestTileRefresh(this@ForegroundTrampolineActivity)
                } else {
                    openMainActivity()
                }
                finishSilently()
            }
        }
    }

    override fun onDestroy() {
        if (recoveryNoticeTapped && !serviceStartConfirmed) {
            (application as RotateyesApplication).container.onRecoveryTapInterrupted()
        }
        super.onDestroy()
    }

    private fun isScreenAwakeAndUnlocked(): Boolean =
        getSystemService(android.os.PowerManager::class.java)?.isInteractive == true &&
            getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == false

    private fun openMainActivity() {
        val container = (application as RotateyesApplication).container
        if (!isScreenAwakeAndUnlocked()) {
            // Never launch MainActivity over a locked or sleeping screen; watch for unlock instead.
            if (container.hasLoadedSettings) {
                if (container.needsAutoRecoveryFastCheck()) {
                    container.watchForRecoveryUnlock()
                }
            } else if (recoveryNoticeTapped) {
                container.onRecoveryTapInterrupted()
            }
            return
        }
        startActivity(
            Intent(this@ForegroundTrampolineActivity, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }

    private fun finishSilently() {
        if (!isFinishing) {
            finish()
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val EXTRA_SILENT_AUTO_RECOVERY = "dev.rotateyes.extra.SILENT_AUTO_RECOVERY"
        private const val EXTRA_RESTORE_ONLY = "dev.rotateyes.extra.RESTORE_ONLY"

        fun createStartIntent(context: Context): Intent =
            Intent(context, ForegroundTrampolineActivity::class.java)
                .putExtra(EXTRA_SILENT_AUTO_RECOVERY, false)
                .putExtra(EXTRA_RESTORE_ONLY, false)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)

        fun createAutoRecoveryIntent(context: Context): Intent =
            Intent(context, ForegroundTrampolineActivity::class.java)
                .putExtra(EXTRA_SILENT_AUTO_RECOVERY, true)
                .putExtra(EXTRA_RESTORE_ONLY, true)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )

        /** Interactive tap on the recovery notification: restores existing mode, or opens UI on failure. */
        fun createRecoveryTapIntent(context: Context): Intent =
            Intent(context, ForegroundTrampolineActivity::class.java)
                .putExtra(EXTRA_SILENT_AUTO_RECOVERY, false)
                .putExtra(EXTRA_RESTORE_ONLY, true)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
    }
}
