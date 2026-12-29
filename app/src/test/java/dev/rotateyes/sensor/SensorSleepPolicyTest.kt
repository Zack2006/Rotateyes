// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.sensor

import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.motion.MotionEvent
import dev.rotateyes.core.motion.MotionSettlementTracker
import dev.rotateyes.core.motion.PoseSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class SensorSleepPolicyTest {

    @Test
    fun preserveShortNudgesAcrossIntentionalOrientationConflicts() {
        val locked = ScreenOrientation.LANDSCAPE
        fun needsGyro(
            proposed: ScreenOrientation?,
            enabled: Boolean = true,
            tilt: Float = 90f,
            lowPowerCadence: Boolean = false
        ) = SensorSleepPolicy.needsConflictGyro(proposed, locked, tilt, enabled, lowPowerCadence)
        assertTrue(needsGyro(ScreenOrientation.PORTRAIT))
        assertTrue(needsGyro(ScreenOrientation.PORTRAIT, tilt = 24f))
        assertFalse(needsGyro(ScreenOrientation.PORTRAIT, enabled = false))
        assertFalse(needsGyro(ScreenOrientation.PORTRAIT, lowPowerCadence = true))
        assertFalse(needsGyro(ScreenOrientation.PORTRAIT, tilt = 23.9f))
        assertFalse(needsGyro(locked))
        assertFalse(needsGyro(null))
    }


    @Test
    fun canEnterL1Sleep_blocksExtremeFlatWarmupActiveAndPassThroughBoundaries() {
        assertTrue(
            SensorSleepPolicy.canEnterL1Sleep(
                allowL1Sleep = true,
                keepAwake = false,
                inWarmup = false,
                trackerReady = true,
                unitZ = 0.25f,
                passThroughActive = false,
                tiltFromCurrentDeg = 8f
            )
        )
        // Normal reclined holding (uZ = -0.50, tilt = 15°) with pass-through active MUST enter L1 sleep!
        assertTrue(
            SensorSleepPolicy.canEnterL1Sleep(
                allowL1Sleep = true,
                keepAwake = false,
                inWarmup = false,
                trackerReady = true,
                unitZ = -0.50f,
                passThroughActive = true,
                tiltFromCurrentDeg = 15f
            )
        )
        assertFalse(
            SensorSleepPolicy.canEnterL1Sleep(
                allowL1Sleep = false, // Tier 5 EXTREME
                keepAwake = false,
                inWarmup = false,
                trackerReady = true,
                unitZ = 0.25f,
                passThroughActive = false,
                tiltFromCurrentDeg = 8f
            )
        )
        assertFalse(
            SensorSleepPolicy.canEnterL1Sleep(
                allowL1Sleep = true,
                keepAwake = true,
                inWarmup = false,
                trackerReady = true,
                unitZ = 0.25f,
                passThroughActive = false,
                tiltFromCurrentDeg = 8f
            )
        )
        assertFalse(
            SensorSleepPolicy.canEnterL1Sleep(
                allowL1Sleep = true,
                keepAwake = false,
                inWarmup = true,
                trackerReady = true,
                unitZ = 0.25f,
                passThroughActive = false,
                tiltFromCurrentDeg = 8f
            )
        )
        assertFalse(
            SensorSleepPolicy.canEnterL1Sleep(
                allowL1Sleep = true,
                keepAwake = false,
                inWarmup = false,
                trackerReady = true,
                unitZ = 0.85f, // Near flat desk -> must keep gyro + DeskEvidence alive
                passThroughActive = false,
                tiltFromCurrentDeg = 0f
            )
        )
        assertFalse(
            SensorSleepPolicy.canEnterL1Sleep(
                allowL1Sleep = true,
                keepAwake = false,
                inWarmup = false,
                trackerReady = true,
                unitZ = 0.20f,
                passThroughActive = true,
                tiltFromCurrentDeg = 24.5f // Near AUTO=1 pre-lock threshold (26°)
            )
        )
        assertFalse(
            SensorSleepPolicy.canEnterL1Sleep(
                allowL1Sleep = true,
                keepAwake = false,
                inWarmup = false,
                trackerReady = true,
                unitZ = -0.70f, // Approaching overhead bed pre-lock boundary (-0.72) under pass-through
                passThroughActive = true,
                tiltFromCurrentDeg = 5f
            )
        )
    }

    @Test
    fun evaluateRawL1Wake_staysQuietWithCalibrationOffsetAndWakesOnImpulseOrTiltOrFlat() {
        // Real MEMS accel with slight calibration offset (9.55 m/s^2) and 1.2° jitter stays in L1
        val jitterRad = 1.2 * PI / 180.0
        val jitterReason = SensorSleepPolicy.evaluateRawL1Wake(
            forceAwake = false,
            rawAx = (9.55 * sin(jitterRad)).toFloat(),
            rawAy = (9.55 * cos(jitterRad)).toFloat(),
            rawAz = 0f,
            anchorUgX = 0f,
            anchorUgY = 1f,
            anchorUgZ = 0f,
            anchorMag = 9.55f
        )
        assertEquals(SensorSleepPolicy.WakeReason.NONE, jitterReason)

        // Crisp pickup / Pitch-Nudge linear impulse (>= 1.15 m/s^2) wakes L2 immediately
        val impulseReason = SensorSleepPolicy.evaluateRawL1Wake(
            forceAwake = false,
            rawAx = 0f,
            rawAy = 9.55f,
            rawAz = 1.30f, // mag ~ 9.64? Wait: add along +Y so |mag - 9.55| >= 1.15
            anchorUgX = 0f,
            anchorUgY = 1f,
            anchorUgZ = 0f,
            anchorMag = 9.55f
        )
        assertEquals(SensorSleepPolicy.WakeReason.RAW_TILT_DRIFT, impulseReason)

        val pureLinearImpulse = SensorSleepPolicy.evaluateRawL1Wake(
            forceAwake = false,
            rawAx = 0f,
            rawAy = 10.85f,
            rawAz = 0f,
            anchorUgX = 0f,
            anchorUgY = 1f,
            anchorUgZ = 0f,
            anchorMag = 9.55f
        )
        assertEquals(SensorSleepPolicy.WakeReason.LINEAR_IMPULSE, pureLinearImpulse)

        // 3.5° tilt wakes L2 immediately on raw sample before LPF attenuation
        val tiltRad = 3.5 * PI / 180.0
        val tiltReason = SensorSleepPolicy.evaluateRawL1Wake(
            forceAwake = false,
            rawAx = (9.81 * sin(tiltRad)).toFloat(),
            rawAy = (9.81 * cos(tiltRad)).toFloat(),
            rawAz = 0f,
            anchorUgX = 0f,
            anchorUgY = 1f,
            anchorUgZ = 0f,
            anchorMag = 9.81f
        )
        assertEquals(SensorSleepPolicy.WakeReason.RAW_TILT_DRIFT, tiltReason)

        // Approaching flat desk (|uZ| >= 0.84) wakes L2 immediately
        val flatReason = SensorSleepPolicy.evaluateRawL1Wake(
            forceAwake = false,
            rawAx = 0f,
            rawAy = 4.9f,
            rawAz = 8.5f,
            anchorUgX = 0f,
            anchorUgY = 0.7f,
            anchorUgZ = 0.714f,
            anchorMag = 9.81f
        )
        assertEquals(SensorSleepPolicy.WakeReason.NEAR_FLAT, flatReason)
    }

    @Test
    fun clearQuaternionReference_preventsFalseJumpWhenGyroRebootsWithNewYawEpoch() {
        val tracker = MotionSettlementTracker()
        // Establish upright portrait anchor with initial GAME_ROTATION_VECTOR yaw = 0°
        var t = 1_000L
        repeat(65) {
            val ev = tracker.onSample(
                PoseSample(
                    timestampMs = t,
                    gx = 0f,
                    gy = 9.81f,
                    gz = 0f,
                    qx = 0f,
                    qy = 0f,
                    qz = 0f,
                    qw = 1f,
                    hasQuaternion = true
                ),
                currentOrientation = ScreenOrientation.PORTRAIT,
                allowReversePortrait = false,
                gravitySwitchThresholdDeg = 35f
            )
            assertNull(ev)
            t += 50L
        }
        assertTrue(tracker.isReadyForSensorSleep(t - 50L, 3_000L))

        // Enter L1: gyroscope powered off -> clear quaternion references
        tracker.clearQuaternionReference()

        // Several L1 accel-only samples (hasQuaternion = false)
        repeat(10) {
            val ev = tracker.onSample(
                PoseSample(timestampMs = t, gx = 0f, gy = 9.81f, gz = 0f, hasQuaternion = false),
                currentOrientation = ScreenOrientation.PORTRAIT,
                allowReversePortrait = false,
                gravitySwitchThresholdDeg = 35f
            )
            assertNull(ev)
            t += 80L
        }

        // Wake back to L2: Sensor Hub re-initializes GAME_ROTATION_VECTOR with a completely different
        // arbitrary 120° yaw origin (qz = sin(60°), qw = cos(60°)) while phone stayed physically still!
        val qzNew = sin(60.0 * PI / 180.0).toFloat()
        val qwNew = cos(60.0 * PI / 180.0).toFloat()
        repeat(20) {
            val ev = tracker.onSample(
                PoseSample(
                    timestampMs = t,
                    gx = 0f,
                    gy = 9.81f,
                    gz = 0f,
                    qx = 0f,
                    qy = 0f,
                    qz = qzNew,
                    qw = qwNew,
                    hasQuaternion = true
                ),
                currentOrientation = ScreenOrientation.PORTRAIT,
                allowReversePortrait = false,
                gravitySwitchThresholdDeg = 35f
            )
            assertNull("Re-initializing gyro yaw epoch after L1 sleep must never emit fake motion", ev)
            t += 50L
        }
        assertTrue(tracker.lastObservedDelta3DDeg < 1.0f)

        // Subsequent real 90° tilt to landscape must still settle cleanly!
        var sawSettled = false
        for (step in 1..25) {
            val frac = (step / 10f).coerceAtMost(1f)
            val ang = frac * (PI / 2.0)
            val ev = tracker.onSample(
                PoseSample(
                    timestampMs = t,
                    gx = (9.81 * sin(ang)).toFloat(),
                    gy = (9.81 * cos(ang)).toFloat(),
                    gz = 0f,
                    qx = 0f,
                    qy = 0f,
                    qz = qzNew,
                    qw = qwNew,
                    hasQuaternion = true
                ),
                currentOrientation = ScreenOrientation.PORTRAIT,
                allowReversePortrait = false,
                gravitySwitchThresholdDeg = 35f
            )
            if (ev is MotionEvent.Settled) sawSettled = true
            t += 50L
        }
        assertTrue("Real rotation after L1->L2 wakeup must still trigger Settled", sawSettled)
    }

    @Test
    fun sensorSampleClock_bridgesDisjointHalClockOffsets() {
        val clock = SensorSampleClock()
        // TYPE_GRAVITY on clock domain A (~100_000 ms)
        assertTrue(clock.advance(100_000_000_000L, wallMs = 5_000L))
        assertEquals(100_000L, clock.timeMs)
        assertTrue(clock.advance(100_050_000_000L, wallMs = 5_050L))
        assertEquals(100_050L, clock.timeMs)

        // Switch to TYPE_ACCELEROMETER whose vendor HAL reports a disjoint clock domain B (~12_000 ms)
        assertTrue(clock.advance(12_000_000_000L, wallMs = 5_130L, source = 1))
        assertEquals(100_130L, clock.timeMs)
        // Subsequent accel ticks continue advancing monotonically on domain B
        assertTrue(clock.advance(12_080_000_000L, wallMs = 5_210L, source = 1))
        assertEquals(100_210L, clock.timeMs)
    }

    @Test
    fun fifoTailStaysOnAccelerometerClockUntilGravityActuallyArrives() {
        val clock = SensorSampleClock()
        fun accel(raw: Long) = clock.advance(raw * 1_000_000L, wallMs = 5_300L, source = 1)
        fun gravity(raw: Long, wall: Long) = clock.advance(raw * 1_000_000L, wallMs = wall, source = 9)
        assertTrue(gravity(1_000L, 5_000L))
        assertTrue(accel(100_000L))
        assertEquals(1_300L, clock.timeMs)
        assertFalse(accel(100_000L))
        assertFalse(accel(99_920L))
        assertTrue(accel(100_080L))
        assertTrue(accel(100_160L))
        assertEquals(1_460L, clock.timeMs)
        assertTrue(gravity(1_400L, 5_400L))
        assertEquals(1_560L, clock.timeMs)
        assertFalse(gravity(1_400L, 5_401L))
        assertTrue(gravity(1_450L, 5_450L))
        assertEquals(1_610L, clock.timeMs)
    }

    @Test
    fun stationaryFaceLockMayDisagreeWithGravityWithoutCyclingSensors() {
        fun wake(unchanged: Boolean, passThrough: Boolean, ux: Float = 0f, uy: Float = 1f) =
            SensorSleepPolicy.evaluateFilteredL1Wake(
                ux, uy, 0f, 0f, 1f, 0f, passThrough, 90f,
                ScreenOrientation.PORTRAIT, ScreenOrientation.LANDSCAPE, unchanged
            )
        assertEquals(SensorSleepPolicy.WakeReason.NONE, wake(true, false))
        assertEquals(SensorSleepPolicy.WakeReason.FILTERED_TILT_DRIFT, wake(false, false))
        assertEquals(SensorSleepPolicy.WakeReason.FILTERED_TILT_DRIFT, wake(true, false, 0.1f, 0.995f))
        assertEquals(SensorSleepPolicy.WakeReason.PASS_THROUGH_BOUNDARY, wake(true, true))
    }

    @Test
    fun fiveTierL1WakeThresholdsDifferentiateCommuteJitterFromHairTriggerWake() {
        val t1 = dev.rotateyes.core.model.SensitivityProfile.POWER_SAVER
        val t2 = dev.rotateyes.core.model.SensitivityProfile.BALANCED
        val t3 = dev.rotateyes.core.model.SensitivityProfile.RESPONSIVE
        val t4 = dev.rotateyes.core.model.SensitivityProfile.ULTRA_RESPONSIVE
        val t5 = dev.rotateyes.core.model.SensitivityProfile.EXTREME

        // 3.0° gentle commute micro-tilt stays asleep on Tier 1 (4.0°) & Tier 2 (3.2°), wakes Tier 3 (2.5°) & Tier 4 (2.0°)
        val rad3 = 3.0 * PI / 180.0
        val ax3 = (9.81 * sin(rad3)).toFloat()
        val ay3 = (9.81 * cos(rad3)).toFloat()
        assertEquals(
            SensorSleepPolicy.WakeReason.NONE,
            SensorSleepPolicy.evaluateRawL1Wake(
                false, ax3, ay3, 0f, 0f, 1f, 0f, 9.81f,
                t1.l1WakeTiltCosThreshold, t1.l1WakeLinearImpulseMps2
            )
        )
        assertEquals(
            SensorSleepPolicy.WakeReason.NONE,
            SensorSleepPolicy.evaluateRawL1Wake(
                false, ax3, ay3, 0f, 0f, 1f, 0f, 9.81f,
                t2.l1WakeTiltCosThreshold, t2.l1WakeLinearImpulseMps2
            )
        )
        assertEquals(
            SensorSleepPolicy.WakeReason.RAW_TILT_DRIFT,
            SensorSleepPolicy.evaluateRawL1Wake(
                false, ax3, ay3, 0f, 0f, 1f, 0f, 9.81f,
                t3.l1WakeTiltCosThreshold, t3.l1WakeLinearImpulseMps2
            )
        )
        assertEquals(
            SensorSleepPolicy.WakeReason.RAW_TILT_DRIFT,
            SensorSleepPolicy.evaluateRawL1Wake(
                false, ax3, ay3, 0f, 0f, 1f, 0f, 9.81f,
                t4.l1WakeTiltCosThreshold, t4.l1WakeLinearImpulseMps2
            )
        )

        // 1.05 m/s^2 subtle finger lift stays asleep on Tiers 1-3, wakes Tier 4 (0.95 m/s^2) immediately
        assertEquals(
            SensorSleepPolicy.WakeReason.NONE,
            SensorSleepPolicy.evaluateRawL1Wake(
                false, 0f, 10.86f, 0f, 0f, 1f, 0f, 9.81f,
                t3.l1WakeTiltCosThreshold, t3.l1WakeLinearImpulseMps2
            )
        )
        assertEquals(
            SensorSleepPolicy.WakeReason.LINEAR_IMPULSE,
            SensorSleepPolicy.evaluateRawL1Wake(
                false, 0f, 10.86f, 0f, 0f, 1f, 0f, 9.81f,
                t4.l1WakeTiltCosThreshold, t4.l1WakeLinearImpulseMps2
            )
        )

        // Tiers 1-2 allow side-lying gyro sleep; Tiers 3-5 preserve conflict gyro; Tier 5 disables L1 sleep
        assertFalse(t1.preserveConflictGyro)
        assertFalse(t2.preserveConflictGyro)
        assertTrue(t3.preserveConflictGyro)
        assertTrue(t4.preserveConflictGyro)
        assertTrue(t5.preserveConflictGyro)
        assertTrue(t1.allowL1SensorSleep && t2.allowL1SensorSleep && t3.allowL1SensorSleep && t4.allowL1SensorSleep)
        assertFalse(t5.allowL1SensorSleep)
    }

    @Test
    fun v102_isImmediateRawL1Wake_debouncesSingleSampleTypingShocksButWakesImmediatelyOnRealManeuvers() {
        // Gentle single-sample keystroke shock (1.35 m/s^2, ~3° tilt) -> requires 2-sample confirmation (false)
        assertFalse(
            SensorSleepPolicy.isImmediateRawL1Wake(
                reason = SensorSleepPolicy.WakeReason.LINEAR_IMPULSE,
                rawAx = 0f, rawAy = 11.16f, rawAz = 0f,
                anchorUgX = 0f, anchorUgY = 1f, anchorUgZ = 0f, anchorMag = 9.81f
            )
        )
        val rad3 = 3.0 * PI / 180.0
        assertFalse(
            SensorSleepPolicy.isImmediateRawL1Wake(
                reason = SensorSleepPolicy.WakeReason.RAW_TILT_DRIFT,
                rawAx = (9.81 * sin(rad3)).toFloat(), rawAy = (9.81 * cos(rad3)).toFloat(), rawAz = 0f,
                anchorUgX = 0f, anchorUgY = 1f, anchorUgZ = 0f, anchorMag = 9.81f
            )
        )

        // Strong deliberate pickup / rotation (>= 2.4 m/s^2 or >= 7°) -> wakes in 1 sample (true)
        assertTrue(
            SensorSleepPolicy.isImmediateRawL1Wake(
                reason = SensorSleepPolicy.WakeReason.LINEAR_IMPULSE,
                rawAx = 0f, rawAy = 12.50f, rawAz = 0f,
                anchorUgX = 0f, anchorUgY = 1f, anchorUgZ = 0f, anchorMag = 9.81f
            )
        )
        val rad8 = 8.0 * PI / 180.0
        assertTrue(
            SensorSleepPolicy.isImmediateRawL1Wake(
                reason = SensorSleepPolicy.WakeReason.RAW_TILT_DRIFT,
                rawAx = (9.81 * sin(rad8)).toFloat(), rawAy = (9.81 * cos(rad8)).toFloat(), rawAz = 0f,
                anchorUgX = 0f, anchorUgY = 1f, anchorUgZ = 0f, anchorMag = 9.81f
            )
        )
    }
}
