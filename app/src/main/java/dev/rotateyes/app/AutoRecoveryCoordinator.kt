// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.app

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import dev.rotateyes.core.recovery.AutoRecoveryPolicy
import dev.rotateyes.core.recovery.RecoveryAction
import dev.rotateyes.core.recovery.RecoverySession
import dev.rotateyes.sensor.ScreenStateMonitor
import dev.rotateyes.service.ForegroundTrampolineActivity
import dev.rotateyes.service.LauncherGuardAccessibilityService
import dev.rotateyes.service.OemBackgroundStartHelper
import dev.rotateyes.service.SmartRotateService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coordinates multi-path service recovery after BOOT_COMPLETED, MY_PACKAGE_REPLACED,
 * AccessibilityService reconnect (OEM deep power-saving kills), Battery Saver exit, or unlock.
 */
internal class AutoRecoveryCoordinator(
    private val appContext: Context,
    private val appScope: CoroutineScope,
    private val powerManager: PowerManager,
    private val keyguardManager: KeyguardManager,
    private val hasLoadedSettings: () -> Boolean,
    private val isStatusNotificationEnabled: () -> Boolean,
    private val isServiceActive: () -> Boolean,
    private val wantsFaceService: () -> Boolean,
    private val hasPermissionsToStartService: () -> Boolean,
    private val needsAutoRecoveryFastCheck: () -> Boolean,
    private val lastFgsError: () -> String?,
    private val refreshSystemPowerSaveMode: (reason: String, allowBackgroundRecovery: Boolean) -> Boolean,
    private val recordRecoveryTrace: (String) -> Unit
) {
    private val recovery = RecoverySession()
    private var trampolineVerifyJob: Job? = null
    private var unlockRecoveryMonitor: ScreenStateMonitor? = null
    private var pendingRecoveryTapCheck = false
    private var recoveryNoticeUnavailableCycleAtMs: Long = -1L
    private var recoveryNoticePostedCycleAtMs: Long = -1L

    fun onStatusNotificationPreferenceChanged() {
        recoveryNoticeUnavailableCycleAtMs = -1L
        recoveryNoticePostedCycleAtMs = -1L
    }

    fun clearNoticeOnly() {
        recovery.clearNotice()
    }

    fun onSettingsInitiallyLoaded() {
        if (!pendingRecoveryTapCheck) return
        pendingRecoveryTapCheck = false
        if (!isServiceActive() && wantsFaceService() && hasPermissionsToStartService() &&
            (!powerManager.isInteractive || keyguardManager.isKeyguardLocked)
        ) {
            watchForRecoveryUnlock()
        }
    }

    fun onRecoveryNoticeTapped() {
        // Android auto-cancels the notification before the activity can dispatch.
        // Preserve the attempt cooldown but allow a new notice if the tap is interrupted.
        recovery.clearNotice()
        recoveryNoticeUnavailableCycleAtMs = -1L
        recoveryNoticePostedCycleAtMs = -1L
        if (!hasLoadedSettings()) {
            pendingRecoveryTapCheck = true
            return
        }
        if (needsAutoRecoveryFastCheck() && (!powerManager.isInteractive || keyguardManager.isKeyguardLocked)) {
            // noHistory activities can disappear before onResume when the screen turns off.
            watchForRecoveryUnlock()
        }
    }

    fun onRecoveryTapInterrupted() {
        if (!hasLoadedSettings()) {
            pendingRecoveryTapCheck = true
            return
        }
        if (!isServiceActive() && wantsFaceService() && hasPermissionsToStartService() &&
            (!powerManager.isInteractive || keyguardManager.isKeyguardLocked)
        ) {
            watchForRecoveryUnlock()
        }
    }

    fun markTrampolineEntered() {
        trampolineVerifyJob?.cancel()
        trampolineVerifyJob = null
    }

    fun cancelPending() {
        trampolineVerifyJob?.cancel()
        trampolineVerifyJob = null
        pendingRecoveryTapCheck = false
        recoveryNoticeUnavailableCycleAtMs = -1L
        recoveryNoticePostedCycleAtMs = -1L
        recovery.reset()
        stopUnlockRecoveryWatch()
        SmartRotateService.cancelRecoveryNotification(appContext)
    }

    fun retryAfterInterruptedLaunch() {
        if (!needsAutoRecoveryFastCheck()) return
        cancelPending()
        attemptAutoRecovery(reason = "trampoline_locked")
    }

    fun postRecoveryNotificationOnce(): Boolean {
        if (trampolineVerifyJob?.isActive == true || !isStatusNotificationEnabled() ||
            !needsAutoRecoveryFastCheck()
        ) return false
        val attemptAtMs = recovery.lastAttemptAtMs
        if (attemptAtMs > 0L && recoveryNoticeUnavailableCycleAtMs == attemptAtMs) {
            return false
        }
        if (!powerManager.isInteractive || keyguardManager.isKeyguardLocked) {
            // A lock can also interrupt promotion after dispatch.
            watchForRecoveryUnlock()
            return false
        }
        val posted = recovery.postNoticeOnce {
            runCatching { SmartRotateService.postRecoveryNotification(appContext) }.getOrDefault(false).also { ok ->
                if (ok) SmartRotateService.requestTileRefresh(appContext)
            }
        }
        if (attemptAtMs > 0L) {
            if (posted) {
                recoveryNoticeUnavailableCycleAtMs = -1L
                recoveryNoticePostedCycleAtMs = attemptAtMs
            } else {
                recoveryNoticeUnavailableCycleAtMs = attemptAtMs
            }
        }
        return posted
    }

    fun attemptAutoRecovery(reason: String): Boolean {
        // Skip repeated Binder IPC on every Accessibility window switch while inside the active
        // recovery cooldown when notification posting is off, already posted, or unavailable.
        val lastAttemptAtMs = recovery.lastAttemptAtMs
        if (reason == "accessibility_window" && lastAttemptAtMs > 0L) {
            val hasAccessibilityNow = LauncherGuardAccessibilityService.activeService() != null
            val gainedPrivilege = hasAccessibilityNow && !recovery.usedAccessibility
            val inCooldown = (SystemClock.elapsedRealtime() - lastAttemptAtMs) <
                AutoRecoveryPolicy.DEFAULT_TRAMPOLINE_COOLDOWN_MS && !gainedPrivilege
            if (inCooldown &&
                (!isStatusNotificationEnabled() ||
                    recoveryNoticeUnavailableCycleAtMs == lastAttemptAtMs ||
                    recoveryNoticePostedCycleAtMs == lastAttemptAtMs)
            ) {
                return false
            }
        }
        // This caller owns recovery. Saver exit must not recursively launch another attempt.
        refreshSystemPowerSaveMode(reason, false)
        if (!needsAutoRecoveryFastCheck()) return false
        val nowMs = SystemClock.elapsedRealtime()
        val liveAccessibility = LauncherGuardAccessibilityService.activeService()
        val hasAccessibility = liveAccessibility != null
        val action = AutoRecoveryPolicy.decide(
            isServiceActive = isServiceActive(),
            serviceDesiredEnabled = wantsFaceService(),
            hasRequiredPermissions = hasPermissionsToStartService(),
            isScreenInteractive = powerManager.isInteractive,
            isKeyguardLocked = keyguardManager.isKeyguardLocked,
            hasAccessibilityPrivilege = hasAccessibility,
            lastAttemptUsedAccessibility = recovery.usedAccessibility,
            nowMs = nowMs,
            lastTrampolineAttemptAtMs = recovery.lastAttemptAtMs
        )
        if (action == RecoveryAction.NOOP) return false

        return when (action) {
            RecoveryAction.NOOP -> false
            RecoveryAction.WAIT_FOR_UNLOCK -> {
                // Do not spam a "service paused" notification on the lockscreen before unlock
                // auto-recovery gets its chance to restore silently.
                recordRecoveryTrace("$reason → 屏幕未解锁，等待解锁后自动拉起")
                watchForRecoveryUnlock()
                false
            }
            RecoveryAction.LAUNCH_SILENT_TRAMPOLINE -> {
                trampolineVerifyJob?.cancel()
                trampolineVerifyJob = null
                recoveryNoticeUnavailableCycleAtMs = -1L
                recoveryNoticePostedCycleAtMs = -1L
                recovery.begin(nowMs, hasAccessibility)
                stopUnlockRecoveryWatch()
                val launchContext: Context = liveAccessibility ?: appContext
                val channelTag = if (hasAccessibility) "无障碍通道" else "常规通道"
                recordRecoveryTrace("$reason → 尝试经$channelTag 弹出无感跳板")
                val launched = runCatching {
                    launchContext.startActivity(ForegroundTrampolineActivity.createAutoRecoveryIntent(launchContext))
                    true
                }.getOrDefault(false)
                if (!launched) {
                    val notice = if (postRecoveryNotificationOnce()) "，已发送一键恢复通知" else ""
                    recordRecoveryTrace("$reason → 后台跳板抛出异常$notice")
                    return false
                }
                // OEM ROMs (e.g. HyperOS without "后台弹出界面") can silently drop background
                // startActivity without throwing. Verify after 2.5s if the trampoline never resumed.
                trampolineVerifyJob = appScope.launch {
                    delay(TRAMPOLINE_VERIFY_DELAY_MS)
                    trampolineVerifyJob = null
                    if (needsAutoRecoveryFastCheck()) {
                        if (!powerManager.isInteractive || keyguardManager.isKeyguardLocked) {
                            retryAfterInterruptedLaunch()
                            return@launch
                        }
                        val popupAllowed = OemBackgroundStartHelper.isHyperOsBackgroundPopupAllowed(appContext)
                        val fgsErr = lastFgsError()
                        val hint = if (popupAllowed == false) {
                            "澎湃 OS 拦截了后台跳板（未开启「后台弹出界面」）"
                        } else if (!fgsErr.isNullOrBlank()) {
                            "核心服务启动失败（$fgsErr）"
                        } else {
                            "系统拦截或延迟了后台跳板，请检查「后台弹出界面」与通知"
                        }
                        recordRecoveryTrace("$reason → $hint")
                        postRecoveryNotificationOnce()
                    }
                }
                true
            }
            RecoveryAction.POST_RECOVERY_NOTIFICATION -> {
                postRecoveryNotificationOnce()
                false
            }
        }
    }

    fun watchForRecoveryUnlock() {
        if (unlockRecoveryMonitor != null) return
        val monitor = ScreenStateMonitor(
            appContext,
            onScreenOff = {},
            onScreenUnlocked = {
                stopUnlockRecoveryWatch()
                attemptAutoRecovery(reason = "screen_unlocked")
            }
        )
        unlockRecoveryMonitor = monitor
        runCatching { monitor.start(initiallyUnlocked = false) }
            .onFailure { stopUnlockRecoveryWatch() }
    }

    private fun stopUnlockRecoveryWatch() {
        val monitor = unlockRecoveryMonitor ?: return
        unlockRecoveryMonitor = null
        monitor.stop()
    }

    companion object {
        private const val TRAMPOLINE_VERIFY_DELAY_MS = 2_500L
    }
}
