// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Zero-polling hardware hinge-angle monitor (API 30+ [Sensor.TYPE_HINGE_ANGLE]) for foldables.
 *
 * Uses Android's on-change hardware hinge sensor (0 background wakeups while stationary) with
 * folded/unfolded hysteresis (`<= 20°` closed vs `>= 35°` open) and a brief 220ms settle debounce
 * so physical fold/unfold transitions ALWAYS trigger an orientation recalibration even when the
 * user's wrist posture & gravity sensors barely move or DisplayListener lags behind.
 */
class HingeAngleMonitor(
    context: Context,
    private val onFoldPostureChanged: (isUnfolded: Boolean, hingeAngleDeg: Float) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val hingeSensor: Sensor? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        sensorManager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)
    } else {
        null
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private var registered = false
    private var lastCommittedOpen: Boolean? = null
    private var pendingTargetOpen: Boolean? = null
    private var pendingAngleDeg: Float = 0f
    private var pendingFirstCrossingAtMs: Long = 0L
    private var pendingRunnable: Runnable? = null

    fun start() {
        val sensor = hingeSensor ?: return
        if (registered) return
        lastCommittedOpen = null
        cancelPending()
        registered = runCatching {
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        }.getOrDefault(false)
    }

    fun stop() {
        cancelPending()
        if (!registered) return
        runCatching { sensorManager.unregisterListener(this) }
        registered = false
        lastCommittedOpen = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!registered || Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            event.sensor.type != Sensor.TYPE_HINGE_ANGLE
        ) {
            return
        }
        val angle = event.values.firstOrNull() ?: return
        if (!angle.isFinite()) return

        val committed = lastCommittedOpen
        if (committed == null) {
            // Establish baseline hinge state without firing a spurious startup transition
            lastCommittedOpen = angle >= INITIAL_OPEN_THRESHOLD_DEG
            return
        }

        val nextOpen = when {
            committed && angle <= FOLD_CLOSED_THRESHOLD_DEG -> false
            !committed && angle >= UNFOLD_OPEN_THRESHOLD_DEG -> true
            else -> committed
        }

        if (nextOpen == committed) {
            // User backed out of a half-fold before crossing threshold -> cancel any pending fire
            if (pendingTargetOpen != null && pendingTargetOpen != committed) {
                cancelPending()
            }
            return
        }

        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (pendingTargetOpen != nextOpen || pendingFirstCrossingAtMs == 0L) {
            pendingFirstCrossingAtMs = nowMs
        }
        pendingTargetOpen = nextOpen
        pendingAngleDeg = angle
        pendingRunnable?.let { mainHandler.removeCallbacks(it) }
        val elapsedSinceFirst = (nowMs - pendingFirstCrossingAtMs).coerceAtLeast(0L)
        val remainingCapMs = (MAX_HINGE_DEBOUNCE_WINDOW_MS - elapsedSinceFirst).coerceAtLeast(0L)
        val delayMs = minOf(HINGE_SETTLE_DEBOUNCE_MS, remainingCapMs)
        val task = object : Runnable {
            override fun run() {
                if (!registered || pendingRunnable !== this) return
                pendingRunnable = null
                pendingFirstCrossingAtMs = 0L
                val target = pendingTargetOpen ?: return
                pendingTargetOpen = null
                if (target != lastCommittedOpen) {
                    lastCommittedOpen = target
                    onFoldPostureChanged(target, pendingAngleDeg)
                }
            }
        }
        pendingRunnable = task
        mainHandler.postDelayed(task, delayMs)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun cancelPending() {
        pendingRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRunnable = null
        pendingTargetOpen = null
        pendingFirstCrossingAtMs = 0L
    }

    companion object {
        private const val INITIAL_OPEN_THRESHOLD_DEG = 30f
        private const val FOLD_CLOSED_THRESHOLD_DEG = 20f
        private const val UNFOLD_OPEN_THRESHOLD_DEG = 35f
        private const val HINGE_SETTLE_DEBOUNCE_MS = 220L
        private const val MAX_HINGE_DEBOUNCE_WINDOW_MS = 350L
    }
}
