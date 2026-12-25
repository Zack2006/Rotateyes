// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.recovery

import org.junit.Assert.assertEquals
import org.junit.Test

class AutoRecoveryPolicyTest {

    @Test
    fun `already active service or disabled intent returns NOOP`() {
        assertEquals(
            RecoveryAction.NOOP,
            AutoRecoveryPolicy.decide(
                isServiceActive = true,
                serviceDesiredEnabled = true,
                hasRequiredPermissions = true,
                isScreenInteractive = true,
                isKeyguardLocked = false,
                hasAccessibilityPrivilege = true,
                lastAttemptUsedAccessibility = false,
                nowMs = 10_000L,
                lastTrampolineAttemptAtMs = 0L
            )
        )
        assertEquals(
            RecoveryAction.NOOP,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = false,
                hasRequiredPermissions = true,
                isScreenInteractive = true,
                isKeyguardLocked = false,
                hasAccessibilityPrivilege = true,
                lastAttemptUsedAccessibility = false,
                nowMs = 10_000L,
                lastTrampolineAttemptAtMs = 0L
            )
        )
        assertEquals(
            RecoveryAction.NOOP,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = true,
                hasRequiredPermissions = false,
                isScreenInteractive = true,
                isKeyguardLocked = false,
                hasAccessibilityPrivilege = true,
                lastAttemptUsedAccessibility = false,
                nowMs = 10_000L,
                lastTrampolineAttemptAtMs = 0L
            )
        )
    }

    @Test
    fun `locked or screen-off device waits for unlock before launching trampoline`() {
        assertEquals(
            RecoveryAction.WAIT_FOR_UNLOCK,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = true,
                hasRequiredPermissions = true,
                isScreenInteractive = false,
                isKeyguardLocked = false,
                hasAccessibilityPrivilege = true,
                lastAttemptUsedAccessibility = false,
                nowMs = 10_000L,
                lastTrampolineAttemptAtMs = 0L
            )
        )
        assertEquals(
            RecoveryAction.WAIT_FOR_UNLOCK,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = true,
                hasRequiredPermissions = true,
                isScreenInteractive = true,
                isKeyguardLocked = true,
                hasAccessibilityPrivilege = false,
                lastAttemptUsedAccessibility = false,
                nowMs = 10_000L,
                lastTrampolineAttemptAtMs = 0L
            )
        )
    }

    @Test
    fun `unlocked boot attempts silent trampoline even before accessibility binds and retries once accessibility connects`() {
        // 1. BOOT_COMPLETED fires before AccessibilityService binds -> still tries trampoline (OEM background pop-up)
        assertEquals(
            RecoveryAction.LAUNCH_SILENT_TRAMPOLINE,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = true,
                hasRequiredPermissions = true,
                isScreenInteractive = true,
                isKeyguardLocked = false,
                hasAccessibilityPrivilege = false,
                lastAttemptUsedAccessibility = false,
                nowMs = 15_000L,
                lastTrampolineAttemptAtMs = 0L
            )
        )
        // 2. Repeated unprivileged trigger inside cooldown -> falls back to notification
        assertEquals(
            RecoveryAction.POST_RECOVERY_NOTIFICATION,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = true,
                hasRequiredPermissions = true,
                isScreenInteractive = true,
                isKeyguardLocked = false,
                hasAccessibilityPrivilege = false,
                lastAttemptUsedAccessibility = false,
                nowMs = 18_000L,
                lastTrampolineAttemptAtMs = 15_000L
            )
        )
        // 3. Two seconds later AccessibilityService binds -> immediately earns 1 privileged retry!
        assertEquals(
            RecoveryAction.LAUNCH_SILENT_TRAMPOLINE,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = true,
                hasRequiredPermissions = true,
                isScreenInteractive = true,
                isKeyguardLocked = false,
                hasAccessibilityPrivilege = true,
                lastAttemptUsedAccessibility = false,
                nowMs = 18_000L,
                lastTrampolineAttemptAtMs = 15_000L
            )
        )
        // 4. Further accessibility triggers inside cooldown do NOT spam trampoline
        assertEquals(
            RecoveryAction.POST_RECOVERY_NOTIFICATION,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = true,
                hasRequiredPermissions = true,
                isScreenInteractive = true,
                isKeyguardLocked = false,
                hasAccessibilityPrivilege = true,
                lastAttemptUsedAccessibility = true,
                nowMs = 30_000L,
                lastTrampolineAttemptAtMs = 18_000L
            )
        )
        // 5. After cooldown expires -> allowed to retry once more
        assertEquals(
            RecoveryAction.LAUNCH_SILENT_TRAMPOLINE,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = true,
                hasRequiredPermissions = true,
                isScreenInteractive = true,
                isKeyguardLocked = false,
                hasAccessibilityPrivilege = true,
                lastAttemptUsedAccessibility = true,
                nowMs = 80_000L,
                lastTrampolineAttemptAtMs = 18_000L
            )
        )
    }

    @Test
    fun `tile display mode reflects live truth instead of stale active cache`() {
        assertEquals(
            TileDisplayMode.ACTIVE,
            AutoRecoveryPolicy.resolveTileMode(
                isServiceActive = true,
                settingsLoaded = true,
                serviceDesiredEnabled = true
            )
        )
        assertEquals(
            TileDisplayMode.PAUSED_TAP_TO_RESUME,
            AutoRecoveryPolicy.resolveTileMode(
                isServiceActive = false,
                settingsLoaded = true,
                serviceDesiredEnabled = true
            )
        )
        assertEquals(
            TileDisplayMode.STOPPED,
            AutoRecoveryPolicy.resolveTileMode(
                isServiceActive = false,
                settingsLoaded = true,
                serviceDesiredEnabled = false
            )
        )
        assertEquals(
            TileDisplayMode.PAUSED_POWER_SAVE,
            AutoRecoveryPolicy.resolveTileMode(
                isServiceActive = false,
                settingsLoaded = true,
                serviceDesiredEnabled = false,
                isPausedByPowerSave = true
            )
        )
        assertEquals(
            TileDisplayMode.STOPPED,
            AutoRecoveryPolicy.resolveTileMode(
                isServiceActive = false,
                settingsLoaded = false,
                serviceDesiredEnabled = true,
                isPausedByPowerSave = true
            )
        )
    }

    @Test
    fun interruptedPreDispatchLaunchDoesNotConsumeNextUnlockAttempt() {
        val recovery = RecoverySession()
        fun decision(locked: Boolean) = AutoRecoveryPolicy.decide(
            isServiceActive = false,
            serviceDesiredEnabled = true,
            hasRequiredPermissions = true,
            isScreenInteractive = true,
            isKeyguardLocked = locked,
            hasAccessibilityPrivilege = true,
            lastAttemptUsedAccessibility = recovery.usedAccessibility,
            nowMs = 21_000L,
            lastTrampolineAttemptAtMs = recovery.lastAttemptAtMs
        )
        recovery.begin(nowMs = 20_000L, hasAccessibility = true)
        assertEquals(RecoveryAction.POST_RECOVERY_NOTIFICATION, decision(locked = false))
        recovery.reset()
        assertEquals(RecoveryAction.WAIT_FOR_UNLOCK, decision(locked = true))
        assertEquals(RecoveryAction.LAUNCH_SILENT_TRAMPOLINE, decision(locked = false))
    }

    @Test
    fun serviceFailureAndTrampolineCompletionShareOneNoticeButBlockedPostsCanRetry() {
        val recovery = RecoverySession()
        recovery.begin(nowMs = 100L, hasAccessibility = true)
        assertEquals(false, recovery.postNoticeOnce { false })
        var posts = 0
        repeat(3) {
            assertEquals(true, recovery.postNoticeOnce { posts++; true })
        }
        assertEquals(1, posts)
        recovery.clearNotice()
        recovery.postNoticeOnce { posts++; true }
        assertEquals(2, posts)
        recovery.begin(nowMs = 61_000L, hasAccessibility = true)
        recovery.postNoticeOnce { posts++; true }
        assertEquals(3, posts)
    }

    @Test fun consumedRecoveryNoticeCanReappearAfterALockedTapWithoutBypassingCooldown() {
        val session = RecoverySession()
        session.begin(nowMs = 2_000L, hasAccessibility = true)
        var notices = 0
        session.postNoticeOnce { notices++; true }
        session.clearNotice()
        val onUnlock = AutoRecoveryPolicy.decide(
            isServiceActive = false, serviceDesiredEnabled = true, hasRequiredPermissions = true,
            isScreenInteractive = true, isKeyguardLocked = false, hasAccessibilityPrivilege = true,
            lastAttemptUsedAccessibility = session.usedAccessibility, nowMs = 5_000L,
            lastTrampolineAttemptAtMs = session.lastAttemptAtMs
        )
        assertEquals(RecoveryAction.POST_RECOVERY_NOTIFICATION, onUnlock)
        repeat(5) { session.postNoticeOnce { notices++; true } }
        assertEquals(2, notices)
    }

    @Test
    fun switchToEcoPowerSaveExitTriggersRecoveryEvenThoughDesiredRemainedEnabled() {
        val persisted = dev.rotateyes.core.model.AppSettings(
            serviceDesiredEnabled = true,
            powerSaveModePolicy = dev.rotateyes.core.model.PowerSaveModePolicy.SWITCH_TO_ECO
        )
        val prev = dev.rotateyes.core.model.PowerSavePolicyResolver.resolve(persisted, isSystemPowerSaveMode = true)
        val next = dev.rotateyes.core.model.PowerSavePolicyResolver.resolve(persisted, isSystemPowerSaveMode = false)
        val shouldRecover = (!prev.effectiveSettings.serviceDesiredEnabled && next.effectiveSettings.serviceDesiredEnabled) ||
            (prev.isSystemPowerSaveMode && !next.isSystemPowerSaveMode && next.effectiveSettings.serviceDesiredEnabled)
        assertEquals(true, shouldRecover)
        assertEquals(
            RecoveryAction.LAUNCH_SILENT_TRAMPOLINE,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = next.effectiveSettings.serviceDesiredEnabled,
                hasRequiredPermissions = true,
                isScreenInteractive = true,
                isKeyguardLocked = false,
                hasAccessibilityPrivilege = true,
                lastAttemptUsedAccessibility = false,
                nowMs = 10_000L,
                lastTrampolineAttemptAtMs = 0L
            )
        )
    }
}
