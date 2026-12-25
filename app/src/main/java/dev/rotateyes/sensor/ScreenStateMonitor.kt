// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.sensor

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/**
 * Tracks SCREEN_OFF, SCREEN_ON, and USER_PRESENT so sensors unregister completely while asleep
 * and ALWAYS resume reliably when the user wakes the phone — including:
 * - Wake without lockscreen (lock grace timeout, Smart Lock, no-PIN, quick fold/unfold);
 * - Fast biometric (fingerprint / face) unlock where ACTION_SCREEN_ON fires while keyguard is
 *   still locked for 100–500ms and OEM ROMs occasionally omit or delay ACTION_USER_PRESENT.
 */
class ScreenStateMonitor(
    private val context: Context,
    onScreenOff: () -> Unit,
    onScreenUnlocked: () -> Unit
) {
    private val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var registered = false
    private val cycle = ScreenCycle(
        read = {
            when {
                !powerManager.isInteractive -> ScreenCycle.State.ASLEEP
                keyguardManager.isKeyguardLocked -> ScreenCycle.State.LOCKED
                else -> ScreenCycle.State.UNLOCKED
            }
        },
        post = mainHandler::postDelayed,
        remove = mainHandler::removeCallbacks,
        onPause = onScreenOff,
        onUnlock = onScreenUnlocked
    )

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> cycle.refresh()
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> cycle.refresh(unlockHint = true)
            }
        }
    }

    /** Reconcile a missing broadcast. Continue the caller's work only when already
     * unlocked, since an unlock callback itself resumes monitoring and reapplies rules. */
    fun refresh(): Boolean = cycle.refresh()

    fun start(initiallyUnlocked: Boolean = true) {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // ACTION_SCREEN_OFF / SCREEN_ON / USER_PRESENT are OS-protected system broadcasts;
            // RECEIVER_EXPORTED avoids OEM/Android 15+ delivery filtering issues.
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }
        registered = true
        // Permission/recovery setup can finish after SCREEN_ON, halfway through biometric unlock.
        cycle.start(initiallyUnlocked)
    }

    fun stop() {
        cycle.stop()
        if (!registered) return
        registered = false
        runCatching { context.unregisterReceiver(receiver) }
    }
}
