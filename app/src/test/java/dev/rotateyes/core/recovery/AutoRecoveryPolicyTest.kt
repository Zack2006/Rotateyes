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
                canLaunchBackgroundTrampoline = true,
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
                canLaunchBackgroundTrampoline = true,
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
                canLaunchBackgroundTrampoline = true,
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
                canLaunchBackgroundTrampoline = true,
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
                canLaunchBackgroundTrampoline = true,
                nowMs = 10_000L,
                lastTrampolineAttemptAtMs = 0L
            )
        )
    }

    @Test
    fun `unlocked eligible app launches silent trampoline once per cooldown window`() {
        assertEquals(
            RecoveryAction.LAUNCH_SILENT_TRAMPOLINE,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = true,
                hasRequiredPermissions = true,
                isScreenInteractive = true,
                isKeyguardLocked = false,
                canLaunchBackgroundTrampoline = true,
                nowMs = 15_000L,
                lastTrampolineAttemptAtMs = 0L
            )
        )
        assertEquals(
            RecoveryAction.POST_RECOVERY_NOTIFICATION,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = true,
                hasRequiredPermissions = true,
                isScreenInteractive = true,
                isKeyguardLocked = false,
                canLaunchBackgroundTrampoline = true,
                nowMs = 30_000L,
                lastTrampolineAttemptAtMs = 15_000L
            )
        )
        assertEquals(
            RecoveryAction.LAUNCH_SILENT_TRAMPOLINE,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = true,
                hasRequiredPermissions = true,
                isScreenInteractive = true,
                isKeyguardLocked = false,
                canLaunchBackgroundTrampoline = true,
                nowMs = 76_000L,
                lastTrampolineAttemptAtMs = 15_000L
            )
        )
    }

    @Test
    fun `without BAL exemption posts recovery notification directly`() {
        assertEquals(
            RecoveryAction.POST_RECOVERY_NOTIFICATION,
            AutoRecoveryPolicy.decide(
                isServiceActive = false,
                serviceDesiredEnabled = true,
                hasRequiredPermissions = true,
                isScreenInteractive = true,
                isKeyguardLocked = false,
                canLaunchBackgroundTrampoline = false,
                nowMs = 15_000L,
                lastTrampolineAttemptAtMs = 0L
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
            TileDisplayMode.STOPPED,
            AutoRecoveryPolicy.resolveTileMode(
                isServiceActive = false,
                settingsLoaded = false,
                serviceDesiredEnabled = true
            )
        )
    }
}
