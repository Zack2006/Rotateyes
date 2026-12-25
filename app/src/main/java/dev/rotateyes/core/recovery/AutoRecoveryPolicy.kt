// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.recovery

/**
 * Action chosen by [AutoRecoveryPolicy] when Rotateyes detects that the user had Smart Rotation
 * enabled before a reboot, package update, or OEM deep power-saving process kill.
 */
enum class RecoveryAction {
    /** Already running, explicitly turned off by the user, or missing required permissions. */
    NOOP,

    /** Screen is off or locked; wait for unlock (ACTION_USER_PRESENT / ACTION_SCREEN_ON). */
    WAIT_FOR_UNLOCK,

    /**
     * Screen is awake & unlocked: attempt launching the invisible ForegroundTrampolineActivity
     * (succeeds via AccessibilityService, Overlay, or OEM "Background pop-up" permission).
     */
    LAUNCH_SILENT_TRAMPOLINE,

    /** Trampoline already tried within cooldown; surface a deduplicated 1-tap recovery notice. */
    POST_RECOVERY_NOTIFICATION
}

/**
 * Live display state for the Control Center Quick Settings tile.
 */
enum class TileDisplayMode {
    ACTIVE,
    PAUSED_POWER_SAVE,
    PAUSED_TAP_TO_RESUME,
    STOPPED
}

/**
 * Main-thread state shared by the recovery trampoline and service. A cancelled request
 * (e.g. re-locking before foreground dispatch) must not consume the next unlock's chance.
 */
internal class RecoverySession {
    var lastAttemptAtMs = 0L
        private set
    var usedAccessibility = false
        private set
    private var noticePosted = false

    fun begin(nowMs: Long, hasAccessibility: Boolean) {
        lastAttemptAtMs = nowMs
        usedAccessibility = hasAccessibility
        noticePosted = false
    }

    fun reset() = begin(0L, false)

    fun clearNotice() {
        noticePosted = false
    }

    /** Both failure paths may observe the same promotion error on the same main-loop turn. */
    fun postNoticeOnce(post: () -> Boolean): Boolean {
        if (!noticePosted) noticePosted = post()
        return noticePosted
    }
}

/**
 * Pure JVM decision policy for post-reboot / post-power-saver auto-recovery and honest QS tile state.
 */
object AutoRecoveryPolicy {

    const val DEFAULT_TRAMPOLINE_COOLDOWN_MS = 60_000L

    fun decide(
        isServiceActive: Boolean,
        serviceDesiredEnabled: Boolean,
        hasRequiredPermissions: Boolean,
        isScreenInteractive: Boolean,
        isKeyguardLocked: Boolean,
        hasAccessibilityPrivilege: Boolean,
        lastAttemptUsedAccessibility: Boolean,
        nowMs: Long,
        lastTrampolineAttemptAtMs: Long,
        trampolineCooldownMs: Long = DEFAULT_TRAMPOLINE_COOLDOWN_MS
    ): RecoveryAction {
        if (isServiceActive || !serviceDesiredEnabled || !hasRequiredPermissions) {
            return RecoveryAction.NOOP
        }
        if (!isScreenInteractive || isKeyguardLocked) {
            return RecoveryAction.WAIT_FOR_UNLOCK
        }
        // If an earlier BOOT_COMPLETED attempt ran before AccessibilityService finished binding,
        // immediately grant one privileged retry once AccessibilityService connects.
        val gainedAccessibilityPrivilege = hasAccessibilityPrivilege && !lastAttemptUsedAccessibility
        val cooldownSatisfied = lastTrampolineAttemptAtMs == 0L ||
            (nowMs - lastTrampolineAttemptAtMs) >= trampolineCooldownMs ||
            gainedAccessibilityPrivilege
        return if (cooldownSatisfied) {
            RecoveryAction.LAUNCH_SILENT_TRAMPOLINE
        } else {
            RecoveryAction.POST_RECOVERY_NOTIFICATION
        }
    }

    fun resolveTileMode(
        isServiceActive: Boolean,
        settingsLoaded: Boolean,
        serviceDesiredEnabled: Boolean,
        isPausedByPowerSave: Boolean = false
    ): TileDisplayMode = when {
        isServiceActive -> TileDisplayMode.ACTIVE
        settingsLoaded && isPausedByPowerSave -> TileDisplayMode.PAUSED_POWER_SAVE
        settingsLoaded && serviceDesiredEnabled -> TileDisplayMode.PAUSED_TAP_TO_RESUME
        else -> TileDisplayMode.STOPPED
    }
}
