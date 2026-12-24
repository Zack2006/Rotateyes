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
import android.os.SystemClock

/**
 * Tracks SCREEN_OFF, SCREEN_ON, and USER_PRESENT so sensors unregister completely while asleep
 * and ALWAYS resume reliably when the user wakes the phone — including:
 * - Wake without lockscreen (lock grace timeout, Smart Lock, no-PIN, quick fold/unfold);
 * - Fast biometric (fingerprint / face) unlock where ACTION_SCREEN_ON fires while keyguard is
 *   still locked for 100–500ms and OEM ROMs occasionally omit or delay ACTION_USER_PRESENT.
 */
class ScreenStateMonitor(
    private val context: Context,
    private val onScreenOff: () -> Unit,
    private val onScreenUnlocked: () -> Unit
) {
    private val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var registered = false
    private var unlockWatchDeadlineMs = 0L

    private val unlockWatchRunnable = object : Runnable {
        override fun run() {
            if (!registered || !powerManager.isInteractive) return
            if (!keyguardManager.isKeyguardLocked) {
                onScreenUnlocked()
                return
            }
            if (SystemClock.elapsedRealtime() < unlockWatchDeadlineMs) {
                mainHandler.postDelayed(this, UNLOCK_WATCH_INTERVAL_MS)
            }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    cancelUnlockWatch()
                    onScreenOff()
                }
                Intent.ACTION_SCREEN_ON -> {
                    if (!keyguardManager.isKeyguardLocked) {
                        cancelUnlockWatch()
                        onScreenUnlocked()
                    } else {
                        startUnlockWatch()
                    }
                }
                Intent.ACTION_USER_PRESENT -> {
                    cancelUnlockWatch()
                    onScreenUnlocked()
                }
            }
        }
    }

    /**
     * Also callable from DisplayListener when Display.STATE transitions ON, providing a redundant
     * unlock watcher even if a system broadcast was delayed.
     */
    fun nudgeUnlockWatch() {
        if (!registered || !powerManager.isInteractive) return
        if (!keyguardManager.isKeyguardLocked) {
            cancelUnlockWatch()
            onScreenUnlocked()
        } else {
            startUnlockWatch()
        }
    }

    private fun startUnlockWatch() {
        mainHandler.removeCallbacks(unlockWatchRunnable)
        unlockWatchDeadlineMs = SystemClock.elapsedRealtime() + UNLOCK_WATCH_MAX_DURATION_MS
        mainHandler.postDelayed(unlockWatchRunnable, UNLOCK_WATCH_INTERVAL_MS)
    }

    private fun cancelUnlockWatch() {
        mainHandler.removeCallbacks(unlockWatchRunnable)
        unlockWatchDeadlineMs = 0L
    }

    fun start() {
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
    }

    fun stop() {
        cancelUnlockWatch()
        if (!registered) return
        runCatching { context.unregisterReceiver(receiver) }
        registered = false
    }

    companion object {
        private const val UNLOCK_WATCH_INTERVAL_MS = 300L
        private const val UNLOCK_WATCH_MAX_DURATION_MS = 15_000L
    }
}
