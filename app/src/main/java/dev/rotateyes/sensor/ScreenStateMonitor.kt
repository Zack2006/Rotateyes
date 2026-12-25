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
    private val onScreenOff: () -> Unit,
    private val onScreenUnlocked: () -> Unit
) {
    private val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var registered = false
    private var unlockWatchActive = false
    private var unlockWatchStep = 0
    private var unlockDeliveredForCycle = false

    private val unlockWatchRunnable = object : Runnable {
        override fun run() {
            if (!registered || !unlockWatchActive || !powerManager.isInteractive) {
                cancelUnlockWatch()
                return
            }
            if (!keyguardManager.isKeyguardLocked) {
                deliverUnlockOnce()
                return
            }
            val nextStep = unlockWatchStep + 1
            if (nextStep < UNLOCK_WATCH_BACKOFF_MS.size) {
                unlockWatchStep = nextStep
                mainHandler.postDelayed(this, UNLOCK_WATCH_BACKOFF_MS[nextStep])
            } else {
                cancelUnlockWatch()
            }
        }
    }

    internal fun handleScreenOff() {
        if (!registered) return
        unlockDeliveredForCycle = false
        cancelUnlockWatch()
        onScreenOff()
    }

    private fun deliverUnlockOnce() {
        cancelUnlockWatch()
        if (unlockDeliveredForCycle) return
        unlockDeliveredForCycle = true
        onScreenUnlocked()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> handleScreenOff()
                Intent.ACTION_SCREEN_ON -> {
                    unlockDeliveredForCycle = false
                    if (!keyguardManager.isKeyguardLocked) {
                        deliverUnlockOnce()
                    } else {
                        startUnlockWatch(forceRestart = true)
                    }
                }
                // A delayed USER_PRESENT can arrive after the next screen-off.
                Intent.ACTION_USER_PRESENT -> nudgeUnlockWatch()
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
            deliverUnlockOnce()
        } else if (!unlockWatchActive) {
            startUnlockWatch(forceRestart = false)
        }
    }

    private fun startUnlockWatch(forceRestart: Boolean) {
        if (unlockWatchActive && !forceRestart) return
        mainHandler.removeCallbacks(unlockWatchRunnable)
        unlockWatchActive = true
        unlockWatchStep = 0
        mainHandler.postDelayed(unlockWatchRunnable, UNLOCK_WATCH_BACKOFF_MS[0])
    }

    private fun cancelUnlockWatch() {
        mainHandler.removeCallbacks(unlockWatchRunnable)
        unlockWatchActive = false
        unlockWatchStep = 0
    }

    fun start() {
        if (registered) return
        unlockDeliveredForCycle = false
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
        unlockDeliveredForCycle = false
        if (!registered) return
        runCatching { context.unregisterReceiver(receiver) }
        registered = false
    }

    companion object {
        // Stepped backoff (~9.5s total span across 8 checks vs 50 fixed polls) cuts lockscreen
        // wakeups by 84% while catching fast biometric unlock in <= 200ms.
        private val UNLOCK_WATCH_BACKOFF_MS = longArrayOf(200L, 300L, 500L, 800L, 1_200L, 1_800L, 2_200L, 2_500L)
    }
}
