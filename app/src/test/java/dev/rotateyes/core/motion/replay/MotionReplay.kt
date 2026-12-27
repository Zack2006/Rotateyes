// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion.replay

// Shared between the Gradle regression test and scripts/compare_motion.sh.
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.math.GravityReading
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.motion.MotionEvent
import dev.rotateyes.core.motion.MotionSettlementTracker
import dev.rotateyes.core.motion.PitchNudgeConfig
import dev.rotateyes.core.motion.PoseSample
import dev.rotateyes.core.motion.SettlementConfig
import java.io.BufferedWriter
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private fun SensitivityProfile.config(enabled: Boolean) = SettlementConfig(
    stillnessWindowMs = stillnessWindowMs,
    movingSpeedThresholdDegPerSec = movingSpeedThresholdDegPerSec,
    quietDriftThresholdDeg = quietDriftThresholdDeg,
    maxMotionHoldMs = maxMotionHoldMs,
    settleTrigger3DDeg = postureShiftTriggerDeg,
    peakExcursionTriggerDeg = peakExcursionTriggerDeg,
    pitchNudge = PitchNudgeConfig(
        enabled = enabled,
        minPeakSpeedDegPerSec = nudgeMinPeakSpeedDegPerSec,
        minAngleDeg = nudgeMinAngleDeg,
        maxAngleDeg = nudgeMaxAngleDeg,
        minAxisPurity = nudgeMinAxisPurity,
        maxOffAxisDeg = nudgeMaxOffAxisDeg,
        maxRollZDeg = nudgeMaxRollZDeg,
        maxImpulseMs = nudgeMaxImpulseMs,
        cooldownMs = nudgeCooldownMs
    )
)

private data class Frame(val pose: PoseSample, val reading: GravityReading)

// Four grips × four hardware combinations. Reset between devices, never during a gesture.
private fun trajectory(lowPower: Boolean, grip: Int, sensors: Int): List<Frame> {
    val period = if (lowPower) 80L else 50L
    var time = 0L
    var previousRoll = 90.0 * grip
    var previousPitch = 0.0
    var previousYaw = 0.0
    val nod = doubleArrayOf(80.0, 125.0, 95.0, -110.0, -110.0, -80.0)
    val radians = PI / 180.0
    val facing = ScreenOrientation.entries[grip]
    val direction = if (grip < 2) 1.0 else -1.0
    return List(256) { i ->
        val dt = period + (i * 7 % 5 - 2)
        time += dt
        fun ramp(start: Int, stop: Int) = ((i - start).toDouble() / (stop - start)).coerceIn(0.0, 1.0)
        // Deliberate nod, 90° rotation and return, flat or overhead spin, tilt, then micro-sway.
        val impulse = nod.getOrElse(i - 12) { 0.0 }
        val roll = grip * 90.0 + 90.0 * (ramp(40, 53) - ramp(72, 85)) +
            if (i >= 220) 1.6 * sin(i * 0.5) else 0.0
        val pitch = if (i in 12..17) previousPitch - impulse * dt / 1000.0 else
            direction * 90.0 * (ramp(98, 113) - ramp(158, 171)) +
                (16.0 + 5 * grip) * (ramp(183, 191) - ramp(204, 212))
        val yaw = 90.0 * ramp(126, 139)
        val r = roll * radians
        val p = pitch * radians
        val z = (roll + yaw) * radians / 2
        val nodRate = direction * impulse * radians
        val spin = (roll - previousRoll + yaw - previousYaw) * radians * 1000 / dt
        val pose = PoseSample(
            time, (9.81 * cos(p) * sin(r)).toFloat(), (9.81 * cos(p) * cos(r)).toFloat(),
            (9.81 * sin(p)).toFloat(), (sin(p / 2) * cos(z)).toFloat(),
            (-sin(p / 2) * sin(z)).toFloat(), (cos(p / 2) * sin(z)).toFloat(),
            (cos(p / 2) * cos(z)).toFloat(), hasQuaternion = sensors and 1 != 0,
            gyroXRadPerSec = if (grip % 2 == 0) nodRate.toFloat() else 0f,
            gyroYRadPerSec = if (grip % 2 == 1) -nodRate.toFloat() else 0f,
            gyroZRadPerSec = spin.toFloat(), hasGyroscope = sensors and 2 != 0
        )
        previousRoll = roll
        previousPitch = pitch
        previousYaw = yaw
        Frame(pose, CoordinateMapper.computeGravityOrientation(pose.gx, pose.gy, pose.gz, facing, true, 55f))
    }
}

internal class Replay(
    private val profile: SensitivityProfile,
    private val enabled: Boolean,
    private val config: SettlementConfig = profile.config(enabled)
) {
    private val traces = List(16) { trajectory(profile.lowPowerSensorCadence, it % 4, it / 4) }

    fun run(
        out: BufferedWriter? = null,
        observe: ((device: Int, timeMs: Long, event: MotionEvent?) -> Unit)? = null
    ): Int {
        var moving = 0
        var settled = 0
        var nudges = 0
        for ((device, frames) in traces.withIndex()) {
            // A rewind to t=0 is a fresh device. reset() intentionally keeps the last gesture cooldown.
            val tracker = MotionSettlementTracker { config }
            for ((pose, reading) in frames) {
                val event = tracker.onSample(pose, reading)
                observe?.invoke(device, pose.timestampMs, event)
                // Compare all event fields, exact time, orientation and live diagnostics, even on null events.
                out?.appendLine(
                    "$profile/$enabled/$device ${pose.timestampMs} $event ${tracker.currentProposedOrientation} " +
                        "${tracker.lastObservedDelta3DDeg} ${tracker.lastObservedYawDeg} ${tracker.lastObservedIsFlat}"
                )
                when (event) {
                    is MotionEvent.Moving -> moving++
                    is MotionEvent.Settled -> { settled++; tracker.acknowledgeAnchor() }
                    is MotionEvent.PitchNudge -> { nudges++; tracker.acknowledgeAnchor() }
                    null -> Unit
                }
            }
        }
        if (out != null) {
            check(moving > 0 && settled > 0 && (nudges > 0) == enabled)
            println("$profile nudge=$enabled moving=$moving settled=$settled gestures=$nudges")
        }
        return moving + 31 * settled + 997 * nudges
    }
}
