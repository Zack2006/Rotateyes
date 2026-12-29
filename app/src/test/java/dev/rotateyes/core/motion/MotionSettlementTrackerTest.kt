// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion

import dev.rotateyes.core.model.ScreenOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class MotionSettlementTrackerTest {

    private fun quatFromAxisAngle(ax: Float, ay: Float, az: Float, deg: Float): FloatArray {
        val halfRad = (deg * PI / 360.0)
        val s = sin(halfRad).toFloat()
        val c = cos(halfRad).toFloat()
        return floatArrayOf(ax * s, ay * s, az * s, c)
    }

    private fun sampleForTiltZ(
        tMs: Long,
        rollDeg: Float,
        pitchDeg: Float = 0f,
        yawDeg: Float = 0f,
        withQuat: Boolean = true
    ): PoseSample {
        // Gravity for roll around Z (0 = upright portrait +Y, 90 = landscape +X) and pitch into Z
        val rRad = rollDeg * PI / 180.0
        val pRad = pitchDeg * PI / 180.0
        val horiz = cos(pRad).toFloat()
        val gx = 9.81f * horiz * sin(rRad).toFloat()
        val gy = 9.81f * horiz * cos(rRad).toFloat()
        val gz = 9.81f * sin(pRad).toFloat()

        if (!withQuat) {
            return PoseSample(tMs, gx, gy, gz, hasQuaternion = false)
        }
        // Compose simple quaternion (yaw around Z when pitch=-90, or pitch+roll)
        val qRoll = quatFromAxisAngle(0f, 0f, 1f, rollDeg + yawDeg)
        val qPitch = quatFromAxisAngle(1f, 0f, 0f, pitchDeg)
        // Hamilton product qPitch * qRoll
        val x1 = qPitch[0]; val y1 = qPitch[1]; val z1 = qPitch[2]; val w1 = qPitch[3]
        val x2 = qRoll[0]; val y2 = qRoll[1]; val z2 = qRoll[2]; val w2 = qRoll[3]
        val qx = w1 * x2 + x1 * w2 + y1 * z2 - z1 * y2
        val qy = w1 * y2 - x1 * z2 + y1 * w2 + z1 * x2
        val qz = w1 * z2 + x1 * y2 - y1 * x2 + z1 * w2
        val qw = w1 * w2 - x1 * x2 - y1 * y2 - z1 * z2
        return PoseSample(tMs, gx, gy, gz, qx, qy, qz, qw, hasQuaternion = true)
    }

    @Test
    fun staleOrInvalidSamples_cannotPoisonGravityOrPreventNextSettlement() {
        val tracker = MotionSettlementTracker()
        fun feed(sample: PoseSample) =
            tracker.onSample(sample, ScreenOrientation.PORTRAIT, false, 55f)
        val initial = sampleForTiltZ(100L, 0f, withQuat = false)
        feed(initial)
        assertNull(feed(sampleForTiltZ(90L, 90f)))
        assertNull(feed(initial.copy(timestampMs = 150L, gx = Float.NaN)))
        assertNull(feed(initial.copy(timestampMs = 200L, gz = Float.POSITIVE_INFINITY)))
        assertEquals(ScreenOrientation.PORTRAIT, tracker.currentProposedOrientation)
        val settled = (1..30).mapNotNull {
            feed(sampleForTiltZ(100L + it * 50L, 90f, withQuat = false))
        }.filterIsInstance<MotionEvent.Settled>().single()
        assertEquals(ScreenOrientation.LANDSCAPE, settled.proposedGravity)
        assertEquals(90f, settled.delta3DDeg, 1f)
    }

    @Test
    fun frozenRotationVector_doesNotHideGravityOnlyPitchChange() {
        val tracker = MotionSettlementTracker()
        val events = (0..35).mapNotNull {
            val sample = sampleForTiltZ(50L * it, 0f, pitchDeg = if (it == 0) 0f else 50f, withQuat = false)
            tracker.onSample(sample.copy(hasQuaternion = true), ScreenOrientation.PORTRAIT, false, 55f)
        }
        val settled = events.filterIsInstance<MotionEvent.Settled>().single()
        assertFalse(settled.gravityBucketChanged)
        assertEquals(50f, settled.delta3DDeg, 1f)
        assertEquals(50f, settled.pitchDeltaDeg, 1f)
    }

    @Test
    fun continuousLieDownMotion_holdsOffUntilTrulyStill() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 450L) }
        var t = 0L

        // Initial upright portrait anchor
        assertNull(tracker.onSample(sampleForTiltZ(t, rollDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f))

        // Slowly roll onto side over 1500ms (0° -> 90° roll, 0° -> -40° pitch toward face)
        val settledDuringMotion = mutableListOf<MotionEvent.Settled>()
        var sawMoving = false
        for (step in 1..15) {
            t += 100L
            val frac = step / 15f
            val ev = tracker.onSample(
                sampleForTiltZ(t, rollDeg = 90f * frac, pitchDeg = -40f * frac),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
            if (ev is MotionEvent.Moving) sawMoving = true
            if (ev is MotionEvent.Settled) settledDuringMotion += ev
        }
        assertTrue("Expected Moving events during lie-down", sawMoving)
        assertTrue("Must NOT emit Settled while still moving", settledDuringMotion.isEmpty())

        // Now hold completely steady for 900ms; should emit Settled once after ~450ms stillness
        val settledAfterStop = mutableListOf<MotionEvent.Settled>()
        for (step in 1..9) {
            t += 100L
            val ev = tracker.onSample(
                sampleForTiltZ(t, rollDeg = 90f, pitchDeg = -40f),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
            if (ev is MotionEvent.Settled) settledAfterStop += ev
        }
        assertEquals("Should emit exactly one Settled event after holding still", 1, settledAfterStop.size)
        val settled = settledAfterStop.first()
        assertEquals(ScreenOrientation.LANDSCAPE, settled.proposedGravity)
        assertTrue("Expected large 3D delta (>= 80°), got ${settled.delta3DDeg}", settled.delta3DDeg >= 80f)
        assertTrue("Expected pitch delta (>= 30°), got ${settled.pitchDeltaDeg}", settled.pitchDeltaDeg >= 30f)
        assertTrue("Expected bed posture flag when tilted toward face", settled.isBedPosture)
        assertFalse(settled.isFaceUpFlat)
    }

    @Test
    fun sideLyingStillnessAfterAnchor_emitsZeroRepeatedEvents() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 400L) }
        var t = 0L

        // User is already lying on side (gravity = LANDSCAPE) while screen stays PORTRAIT
        assertNull(tracker.onSample(sampleForTiltZ(t, rollDeg = 90f, pitchDeg = -20f), ScreenOrientation.PORTRAIT, false, 55f))
        tracker.acknowledgeAnchor()

        // Remain still for 10 full seconds while gravity != screen orientation
        for (i in 1..100) {
            t += 100L
            val ev = tracker.onSample(
                sampleForTiltZ(t, rollDeg = 90f, pitchDeg = -20f),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
            assertNull("Must remain 100% quiet while lying still, got $ev at t=$t", ev)
        }
    }

    @Test
    fun sameGravityBucket_3dAimAdjustment_triggersSettled() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 400L) }
        var t = 0L

        // Already anchored in LANDSCAPE (screen = LANDSCAPE, gravity = LANDSCAPE)
        tracker.onSample(sampleForTiltZ(t, rollDeg = 90f, pitchDeg = 0f), ScreenOrientation.LANDSCAPE, false, 55f)
        tracker.acknowledgeAnchor()

        // User tilts phone 38° toward their face (pitch 0° -> -38°), still in LANDSCAPE gravity bucket!
        for (step in 1..4) {
            t += 100L
            tracker.onSample(
                sampleForTiltZ(t, rollDeg = 90f, pitchDeg = -38f * (step / 4f)),
                ScreenOrientation.LANDSCAPE,
                false,
                55f
            )
        }

        // Hold steady until settled
        var settled: MotionEvent.Settled? = null
        for (step in 1..8) {
            t += 100L
            val ev = tracker.onSample(
                sampleForTiltZ(t, rollDeg = 90f, pitchDeg = -38f),
                ScreenOrientation.LANDSCAPE,
                false,
                55f
            )
            if (ev is MotionEvent.Settled) settled = ev
        }

        assertNotNull("3D posture adjustment within same gravity bucket must emit Settled", settled)
        assertTrue("Expected delta3DDeg >= 28°, got ${settled!!.delta3DDeg}", settled.delta3DDeg >= 28f)
        assertFalse("Discrete gravity bucket stayed LANDSCAPE", settled.gravityBucketChanged)
    }

    @Test
    fun flatOnBackOverheadSpin_detectedViaQuaternion() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 400L) }
        var t = 0L

        // Lying flat on back, phone face-down overhead (pitch = -90°, gz = -9.81)
        tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = -90f, yawDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f)
        tracker.acknowledgeAnchor()

        // Spin phone 90° overhead while gravity stays (0, 0, -9.81)
        for (step in 1..5) {
            t += 100L
            tracker.onSample(
                sampleForTiltZ(t, rollDeg = 0f, pitchDeg = -90f, yawDeg = 90f * (step / 5f)),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
        }

        var settled: MotionEvent.Settled? = null
        for (step in 1..8) {
            t += 100L
            val ev = tracker.onSample(
                sampleForTiltZ(t, rollDeg = 0f, pitchDeg = -90f, yawDeg = 90f),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
            if (ev is MotionEvent.Settled) settled = ev
        }

        assertNotNull("Overhead spin while lying on back must emit Settled", settled)
        assertTrue("Expected ~90° 3D rotation, got ${settled!!.delta3DDeg}", settled.delta3DDeg >= 75f)
        assertTrue("Expected face-down flat flag", settled.isFaceDownFlat)
        assertFalse("Face-down overhead must NOT be flagged as face-up desk flat", settled.isFaceUpFlat)
    }

    @Test
    fun faceUpOnTable_flaggedAndIgnoredThenPickupTriggers() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 400L) }
        var t = 0L

        tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f)

        // Put phone down face-up on table (pitch -> +90°, gz = +9.81)
        for (step in 1..5) {
            t += 100L
            tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 90f * (step / 5f)), ScreenOrientation.PORTRAIT, false, 55f)
        }
        var deskSettled: MotionEvent.Settled? = null
        for (step in 1..8) {
            t += 100L
            val ev = tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 90f), ScreenOrientation.PORTRAIT, false, 55f)
            if (ev is MotionEvent.Settled) deskSettled = ev
        }
        assertNotNull(deskSettled)
        assertTrue("Phone face-up on desk must set isFaceUpFlat=true", deskSettled!!.isFaceUpFlat)

        // Now pick phone back up to upright portrait
        for (step in 1..5) {
            t += 100L
            tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 90f * (1f - step / 5f)), ScreenOrientation.PORTRAIT, false, 55f)
        }
        var pickupSettled: MotionEvent.Settled? = null
        for (step in 1..8) {
            t += 100L
            val ev = tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f)
            if (ev is MotionEvent.Settled) pickupSettled = ev
        }
        assertNotNull("Picking phone up from table should emit Settled", pickupSettled)
        assertFalse(pickupSettled!!.isFaceUpFlat)
        assertTrue(pickupSettled.delta3DDeg >= 70f)
    }

    @Test
    fun faceUpFlatOnDeskSpin_90DegInPlane_detectedViaQuaternion() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 320L) }
        var t = 0L

        // Phone resting face-up flat on a desk (pitch = +90°, gz = +9.81, yaw = 0°)
        tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 90f, yawDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f)
        tracker.acknowledgeAnchor()

        // Spin phone 90° flat on the desk without lifting it (gravity stays 0, 0, +9.81!)
        for (step in 1..5) {
            t += 100L
            tracker.onSample(
                sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 90f, yawDeg = 90f * (step / 5f)),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
        }

        var settled: MotionEvent.Settled? = null
        for (step in 1..8) {
            t += 100L
            val ev = tracker.onSample(
                sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 90f, yawDeg = 90f),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
            if (ev is MotionEvent.Settled) settled = ev
        }

        assertNotNull("In-plane 90° spin while flat on desk must emit Settled", settled)
        assertTrue("Expected ~90° quaternion spin delta, got ${settled!!.delta3DDeg}", settled.delta3DDeg >= 75f)
        assertTrue("Phone remained face-up flat on desk", settled.isFaceUpFlat)
        assertNull("Gravity cannot distinguish yaw on flat desk", settled.proposedGravity)
    }

    @Test
    fun stationaryFlatDesk_slowMemsGyroYawDrift_absorbedWithZeroEvents() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 320L) }
        var t = 0L

        // Phone placed face-up flat on a desk and probed once
        tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 90f, yawDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f)
        tracker.acknowledgeAnchor()

        // Simulate 10 full minutes (600s) of 0.05°/s MEMS gyro yaw bias drift (= 30° total > 26° trigger!)
        // on a completely motionless phone lying on a desk. Must absorb drift with ZERO events!
        val events = mutableListOf<MotionEvent>()
        var yaw = 0f
        for (step in 1..600) {
            t += 1000L
            yaw += 0.05f
            val ev = tracker.onSample(
                sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 90f, yawDeg = yaw),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
            if (ev != null) events += ev
        }
        assertTrue("Ultra-slow stationary gyro yaw drift must NEVER wake camera, got $events", events.isEmpty())
    }

    @Test
    fun microHandTremorWhileReading_triggersNothing() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 400L) }
        var t = 0L
        tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = -15f), ScreenOrientation.PORTRAIT, false, 55f)

        for (i in 1..40) {
            t += 100L
            val wobble = if (i % 2 == 0) 2.5f else -2.5f
            val ev = tracker.onSample(
                sampleForTiltZ(t, rollDeg = wobble, pitchDeg = -15f + wobble * 0.5f),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
            assertNull("Small reading tremor should never trigger motion events, got $ev", ev)
        }
    }

    @Test
    fun wristTwistOutAndBack_capturesPeakExcursion() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 400L) }
        var t = 0L
        tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f)

        // Deliberate 45° wrist twist out and right back to 0°
        val angles = listOf(15f, 30f, 45f, 30f, 15f, 0f)
        for (deg in angles) {
            t += 100L
            tracker.onSample(sampleForTiltZ(t, rollDeg = deg, pitchDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f)
        }

        var settled: MotionEvent.Settled? = null
        for (step in 1..8) {
            t += 100L
            val ev = tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f)
            if (ev is MotionEvent.Settled) settled = ev
        }
        assertNotNull("Wrist twist out and back should emit Settled", settled)
        assertTrue("Expected peakExcursionDeg >= 35°, got ${settled!!.peakExcursionDeg}", settled.peakExcursionDeg >= 35f)
    }

    @Test
    fun uprightHandheldMicroSway_doesNotStallSettlement() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 320L) }
        var t = 0L

        // Start lying sideways (LANDSCAPE)
        tracker.onSample(sampleForTiltZ(t, rollDeg = 90f, pitchDeg = -15f), ScreenOrientation.LANDSCAPE, false, 55f)

        // User turns phone upright to PORTRAIT over 400ms
        for (step in 1..4) {
            t += 100L
            val frac = step / 4f
            tracker.onSample(
                sampleForTiltZ(t, rollDeg = 90f * (1f - frac), pitchDeg = -15f * (1f - frac)),
                ScreenOrientation.LANDSCAPE,
                false,
                55f
            )
        }

        // Now user holds phone upright in one hand with natural ±1.8° micro-sway (~18°/s)
        var settledAtMs: Long? = null
        val stopTimeMs = t
        for (step in 1..10) {
            t += 100L
            val sway = if (step % 2 == 0) 1.5f else -1.5f
            val ev = tracker.onSample(
                sampleForTiltZ(t, rollDeg = sway, pitchDeg = sway * 0.5f),
                ScreenOrientation.LANDSCAPE,
                false,
                55f
            )
            if (ev is MotionEvent.Settled && settledAtMs == null) {
                settledAtMs = t
            }
        }

        assertNotNull("Upright handheld micro-sway must NOT stall settlement", settledAtMs)
        val settleLatency = settledAtMs!! - stopTimeMs
        assertTrue("Expected crisp upright settle <= 600ms, got ${settleLatency}ms", settleLatency <= 600L)
    }

    @Test
    fun maxMotionHoldCap_preventsInfiniteStarvationOnShakyWalk() {
        val tracker = MotionSettlementTracker {
            SettlementConfig(stillnessWindowMs = 320L, maxMotionHoldMs = 1400L)
        }
        var t = 0L

        tracker.onSample(sampleForTiltZ(t, rollDeg = 90f, pitchDeg = 0f), ScreenOrientation.LANDSCAPE, false, 55f)

        // Turn upright, then keep wobbling ±4° every 100ms while walking (exceeds quiet threshold!)
        for (step in 1..3) {
            t += 100L
            tracker.onSample(sampleForTiltZ(t, rollDeg = 90f - 30f * step, pitchDeg = 0f), ScreenOrientation.LANDSCAPE, false, 55f)
        }
        var settled: MotionEvent.Settled? = null
        for (step in 1..20) {
            t += 100L
            val wobble = if (step % 2 == 0) 4.0f else -4.0f
            val ev = tracker.onSample(sampleForTiltZ(t, rollDeg = wobble, pitchDeg = 0f), ScreenOrientation.LANDSCAPE, false, 55f)
            if (ev is MotionEvent.Settled && settled == null) settled = ev
        }

        assertNotNull("Max-hold anti-starvation cap must eventually emit Settled while walking", settled)
        assertEquals(ScreenOrientation.PORTRAIT, settled!!.proposedGravity)
    }

    @Test
    fun lateQuaternionWarmup_upgradesAnchorSoFlatDeskSpinTriggers() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 320L) }
        var t = 0L

        // Initial flat-desk samples arrive BEFORE GAME_ROTATION_VECTOR finishes warming up (hasQuaternion=false)
        tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 90f, yawDeg = 0f, withQuat = false), ScreenOrientation.PORTRAIT, false, 55f)
        t += 100L
        tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 90f, yawDeg = 0f, withQuat = false), ScreenOrientation.PORTRAIT, false, 55f)

        // Quaternion finally warms up while still resting flat on desk -> anchor MUST auto-upgrade!
        t += 100L
        tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 90f, yawDeg = 0f, withQuat = true), ScreenOrientation.PORTRAIT, false, 55f)

        // Now spin phone 90° horizontally on the desk without lifting it
        for (step in 1..5) {
            t += 100L
            tracker.onSample(
                sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 90f, yawDeg = 90f * (step / 5f), withQuat = true),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
        }
        var settled: MotionEvent.Settled? = null
        for (step in 1..8) {
            t += 100L
            val ev = tracker.onSample(
                sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 90f, yawDeg = 90f, withQuat = true),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
            if (ev is MotionEvent.Settled) settled = ev
        }

        assertNotNull("Late-arriving quaternion must upgrade anchor so flat-desk 90° spin fires", settled)
        assertTrue("Expected delta3DDeg >= 75°, got ${settled!!.delta3DDeg}", settled.delta3DDeg >= 75f)
        assertTrue(settled.isFaceUpFlat)
    }

    @Test
    fun flatDeskHardwareGyroscopeOnly_noQuaternion_detects90DegSpinAndRejectsSmallNoise() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 320L) }
        var t = 0L

        // Phone flat on desk, NO rotation-vector quaternion at all (hasQuaternion=false), ONLY gravity + gyro!
        tracker.onSample(
            PoseSample(t, gx = 0f, gy = 0f, gz = 9.81f, hasQuaternion = false, gyroZRadPerSec = 0f, hasGyroscope = true),
            ScreenOrientation.PORTRAIT,
            false,
            55f
        )
        tracker.acknowledgeAnchor()

        // 1. 10 seconds of tiny stationary MEMS gyro noise (0.01 rad/s ≈ 0.57°/s < 4.5°/s deadband) -> ZERO events!
        for (i in 1..100) {
            t += 100L
            val ev = tracker.onSample(
                PoseSample(t, gx = 0f, gy = 0f, gz = 9.81f, hasQuaternion = false, gyroZRadPerSec = 0.01f, hasGyroscope = true),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
            assertNull("Tiny stationary gyro bias must stay completely silent, got $ev", ev)
        }

        // 2. Spin phone horizontally on desk at 2.0 rad/s (~114.6°/s) around Z for 800ms (~91.7° total!)
        for (step in 1..16) {
            t += 50L
            tracker.onSample(
                PoseSample(t, gx = 0f, gy = 0f, gz = 9.81f, hasQuaternion = false, gyroZRadPerSec = 2.0f, hasGyroscope = true),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
        }

        // 3. Stop spinning flat on desk and hold still for 600ms -> MUST emit Settled!
        var settled: MotionEvent.Settled? = null
        for (step in 1..12) {
            t += 50L
            val ev = tracker.onSample(
                PoseSample(t, gx = 0f, gy = 0f, gz = 9.81f, hasQuaternion = false, gyroZRadPerSec = 0f, hasGyroscope = true),
                ScreenOrientation.PORTRAIT,
                false,
                55f
            )
            if (ev is MotionEvent.Settled) settled = ev
        }

        assertNotNull("Hardware gyroscope yaw fusion must detect 90° flat-desk spin without quaternion", settled)
        assertTrue("Expected fused yaw delta >= 75°, got ${settled!!.delta3DDeg}", settled.delta3DDeg >= 75f)
        assertTrue(settled.isFaceUpFlat)
    }

    @Test
    fun landscapeCoarseConfig_ignores30DegGameJitter_whileAllowing180FlipAndPitchNudge() {
        val coarseConfig = SettlementConfig(
            stillnessWindowMs = 280L,
            motionEpisodeStartDeg = 35f,
            settleTrigger3DDeg = 95f,
            peakExcursionTriggerDeg = 110f,
            pitchNudge = PitchNudgeConfig(enabled = true)
        )
        val tracker = MotionSettlementTracker { coarseConfig }
        var t = 0L

        // Start in LANDSCAPE (roll = 90°)
        tracker.onSample(sampleForTiltZ(t, rollDeg = 90f, pitchDeg = 0f), ScreenOrientation.LANDSCAPE, false, 55f)
        tracker.acknowledgeAnchor()

        // 1. Small 28° grip shift while gaming -> 0 Moving and 0 Settled events!
        for (step in 1..4) {
            t += 50L
            val ev = tracker.onSample(
                sampleForTiltZ(t, rollDeg = 90f, pitchDeg = 7f * step),
                ScreenOrientation.LANDSCAPE,
                false,
                55f
            )
            assertNull("Gaming grip jitter below 35° must not start motion episode: $ev", ev)
        }
        for (step in 1..8) {
            t += 50L
            val ev = tracker.onSample(
                sampleForTiltZ(t, rollDeg = 90f, pitchDeg = 28f),
                ScreenOrientation.LANDSCAPE,
                false,
                55f
            )
            assertNull("Settling after 28° gaming jitter must emit no Settled event: $ev", ev)
        }

        // 2. Deliberate pitch-axis "把手机顶一下" nod in LANDSCAPE (+X up -> nodding top toward +Z is -gyroY)
        val nudgeWaveRadPerSec = listOf(-1.6f, -2.4f, -2.0f, -0.2f, 0f)
        var nudge: MotionEvent.PitchNudge? = null
        for (wy in nudgeWaveRadPerSec) {
            t += 50L
            val ev = tracker.onSample(
                PoseSample(
                    timestampMs = t,
                    gx = 9.81f,
                    gy = 0f,
                    gz = 0f,
                    hasQuaternion = false,
                    gyroXRadPerSec = 0f,
                    gyroYRadPerSec = wy,
                    gyroZRadPerSec = 0f,
                    hasGyroscope = true
                ),
                ScreenOrientation.LANDSCAPE,
                false,
                55f
            )
            if (ev is MotionEvent.PitchNudge) nudge = ev
        }
        assertNotNull("Pitch-Nudge must remain 100% active during landscape coarse mode", nudge)
        tracker.acknowledgeAnchor()

        // 3. Full 180° flip (LANDSCAPE 90° -> REVERSE_LANDSCAPE -90°) -> fires Settled!
        for (step in 1..8) {
            t += 50L
            val roll = 90f - 22.5f * step
            tracker.onSample(
                sampleForTiltZ(t, rollDeg = roll, pitchDeg = 0f),
                ScreenOrientation.LANDSCAPE,
                false,
                55f
            )
        }
        var flipSettled: MotionEvent.Settled? = null
        for (step in 1..10) {
            t += 50L
            val ev = tracker.onSample(
                sampleForTiltZ(t, rollDeg = -90f, pitchDeg = 0f),
                ScreenOrientation.LANDSCAPE,
                false,
                55f
            )
            if (ev is MotionEvent.Settled) flipSettled = ev
        }
        assertNotNull("180° flip must emit Settled under coarse landscape config", flipSettled)
        assertEquals(ScreenOrientation.REVERSE_LANDSCAPE, flipSettled!!.proposedGravity)
        assertTrue("Expected delta3DDeg >= 140°, got ${flipSettled.delta3DDeg}", flipSettled.delta3DDeg >= 140f)
    }

    @Test
    fun gyroWindowIntegrator_conservesAngularDisplacementWithoutDoubleCounting_andPreserves12HzPeak() {
        val integrator = dev.rotateyes.sensor.GyroWindowIntegrator()
        val degToRad = (PI / 180.0).toFloat()

        // 1. Seed initial gyro timestamp at t=0ms
        integrator.onGyroSample(timestampNs = 0L, wallMs = 1_000L, wx = 0f, wy = 0f, wz = 0f)
        // First real hardware timestamp at t=1000ms
        integrator.onGyroSample(timestampNs = 1_000_000_000L, wallMs = 1_050L, wx = 0f, wy = 0f, wz = 0f)
        integrator.consume(0.050f)

        // 2. Phase-beat sequence at 20 Hz gravity (50ms ticks) with steady 100°/s yaw:
        //    - Tick 1: 1 sample (dt=50ms) -> 5.0°
        //    - Tick 2: 0 samples (phase beat) -> MUST emit 0 (no 2x double counting!)
        //    - Tick 3: 2 samples (dt=52ms + dt=48ms = 100ms) -> 10.0°
        //    Total integrated angle across 150ms MUST be exact 15.0°!
        val w100 = 100f * degToRad
        var totalIntegratedYawRad = 0f

        integrator.onGyroSample(1_050_000_000L, 1_100L, 0f, 0f, w100)
        assertTrue(integrator.consume(0.050f))
        totalIntegratedYawRad += integrator.outAvgZ * 0.050f

        // Empty window -> returns false and outputs 0
        assertFalse(integrator.consume(0.050f))
        assertEquals(0f, integrator.outAvgZ, 1e-6f)
        assertEquals(0f, integrator.outPeakZ, 1e-6f)
        totalIntegratedYawRad += integrator.outAvgZ * 0.050f

        // Catch-up window with 2 gyro samples spanning 100ms inside a 50ms gravity tick
        integrator.onGyroSample(1_102_000_000L, 1_152L, 0f, 0f, w100)
        integrator.onGyroSample(1_150_000_000L, 1_200L, 0f, 0f, w100)
        assertTrue(integrator.consume(0.050f))
        totalIntegratedYawRad += integrator.outAvgZ * 0.050f
        // True hardware peak must stay 100°/s, NOT doubled to 200°/s!
        assertEquals(w100, integrator.outPeakZ, 1e-4f)
        assertEquals(15.0f, (totalIntegratedYawRad * 180.0 / PI).toFloat(), 0.05f)

        // 3. Deep-sleep / pause jump (> 0.15s) must NOT integrate bogus angle
        integrator.onGyroSample(1_650_000_000L, 1_700L, 0f, 0f, 5.0f) // dt = 0.50s > 0.15s
        assertFalse(integrator.consume(0.050f))
        assertEquals(0f, integrator.outAvgZ, 1e-6f)

        // 4. Tier 1 POWER_SAVER (12.5 Hz = 80ms gravity window) with 50 Hz gyro (20ms samples):
        //    A brief crisp pitch-nudge peak of 120°/s inside an 80ms window (avg=75°/s < 95°/s)
        //    MUST preserve its 120°/s peak while conserving exact pitch angle!
        val tier1 = dev.rotateyes.core.model.SensitivityProfile.POWER_SAVER
        val tracker = MotionSettlementTracker {
            SettlementConfig(
                stillnessWindowMs = tier1.stillnessWindowMs,
                pitchNudge = PitchNudgeConfig(
                    enabled = true,
                    minPeakSpeedDegPerSec = tier1.nudgeMinPeakSpeedDegPerSec,
                    minAngleDeg = tier1.nudgeMinAngleDeg,
                    maxAngleDeg = tier1.nudgeMaxAngleDeg,
                    minAxisPurity = tier1.nudgeMinAxisPurity,
                    maxOffAxisDeg = tier1.nudgeMaxOffAxisDeg,
                    maxRollZDeg = tier1.nudgeMaxRollZDeg,
                    maxImpulseMs = tier1.nudgeMaxImpulseMs,
                    cooldownMs = tier1.nudgeCooldownMs
                )
            )
        }
        integrator.resetAll()
        var tMs = 2_000L
        // Establish upright portrait anchor
        tracker.onRawSample(
            timestampMs = tMs, gx = 0f, gy = 9.81f, gz = 0f,
            qx = 0f, qy = 0f, qz = 0f, qw = 1f, hasQuaternion = false,
            gyroXRadPerSec = 0f, gyroYRadPerSec = 0f, gyroZRadPerSec = 0f,
            hasGyroscope = true, proposedOrientation = ScreenOrientation.PORTRAIT
        )
        integrator.onGyroSample(tMs * 1_000_000L, tMs, 0f, 0f, 0f)

        // Two 80ms windows of 20ms gyro samples (BOTH windows avg < 95°/s, but peak = 120°/s, total angle = 14.6°!)
        val subSamplesPerWindow = listOf(
            listOf(40f, 120f, 110f, 90f), // 80ms -> avg = 90.0°/s (< 95°/s), peak = 120°/s, angle = 7.2°
            listOf(110f, 110f, 80f, 70f), // 80ms -> avg = 92.5°/s (< 95°/s), peak = 110°/s, angle = 7.4° (total 14.6°)
            listOf(0f, 0f, 0f, 0f)        // calm -> fires!
        )
        var detected: MotionEvent.PitchNudge? = null
        var gyroMs = tMs
        for (window in subSamplesPerWindow) {
            for (wxDeg in window) {
                gyroMs += 20L
                integrator.onGyroSample(gyroMs * 1_000_000L, gyroMs, wxDeg * degToRad, 0f, 0f)
            }
            tMs += 80L
            integrator.consume(0.080f)
            val ev = tracker.onRawSample(
                timestampMs = tMs, gx = 0f, gy = 9.81f, gz = 0f,
                qx = 0f, qy = 0f, qz = 0f, qw = 1f, hasQuaternion = false,
                gyroXRadPerSec = integrator.outAvgX,
                gyroYRadPerSec = integrator.outAvgY,
                gyroZRadPerSec = integrator.outAvgZ,
                hasGyroscope = true,
                proposedOrientation = ScreenOrientation.PORTRAIT,
                peakGyroXRadPerSec = integrator.outPeakX,
                peakGyroYRadPerSec = integrator.outPeakY,
                peakGyroZRadPerSec = integrator.outPeakZ
            )
            if (ev is MotionEvent.PitchNudge) detected = ev
        }
        assertNotNull("12.5 Hz 80ms window must preserve 120°/s peak and fire Tier 1 PitchNudge", detected)
        assertEquals(14.6f, detected!!.detection.pitchAngleDeg, 0.2f)
        assertEquals(120f, detected.detection.peakSpeedDegPerSec, 0.5f)
    }

    @Test
    fun emptyGyroWindowIsNeitherACalmSampleNorAnInterruptedGesture() {
        // 50 ms gravity with one empty window and two gyro deliveries in the next one.
        // A 6° first impulse must not be lost, a 12° first impulse must not fire early.
        for (first in listOf(120f, 240f)) {
            val tracker = MotionSettlementTracker()
            val window = dev.rotateyes.sensor.GyroWindowIntegrator()
            fun gyro(t: Long, wx: Float) {
                if (!window.onGyroSample(t * 1_000_000L, t, wx * (PI / 180).toFloat(), 0f, 0f)) {
                    tracker.onGyroGap()
                }
            }
            fun gravity(t: Long): MotionEvent? {
                val fresh = window.consume(0.05f)
                return tracker.onRawSample(
                    t, 0f, 9.81f, 0f, 0f, 0f, 0f, 1f, false,
                    window.outAvgX, 0f, 0f, true, ScreenOrientation.PORTRAIT,
                    peakGyroXRadPerSec = window.outPeakX, freshGyroWindow = fresh,
                    stoppedAtWindowEnd = window.stoppedAtWindowEnd
                )
            }
            gyro(1000, 0f)
            gravity(1000)
            gyro(1050, first)
            gravity(1050)
            assertFalse(gravity(1100) is MotionEvent.PitchNudge)
            gyro(1102, 100f)
            gyro(1150, 90f)
            gravity(1150)
            gyro(1200, 0f)
            val got = gravity(1200) as MotionEvent.PitchNudge
            assertEquals(first * 0.05f + 100f * 0.052f + 90f * 0.048f, got.detection.pitchAngleDeg, 0.001f)
            tracker.reset()
            gyro(1210, 0f)
            gravity(1210)
            gyro(1260, first)
            gravity(1260)
            assertFalse(gravity(1310) is MotionEvent.PitchNudge)
            gyro(1312, 120f)
            gyro(1360, 0f)
            assertTrue(gravity(1360) is MotionEvent.PitchNudge)
            tracker.reset()
            gyro(1410, 0f)
            gravity(1410)
            gyro(1460, 240f)
            gravity(1460)
            // Even a gap shorter than the 180 ms stale threshold breaks continuity.
            gyro(1620, 0f)
            gyro(1660, 0f)
            assertFalse(gravity(1660) is MotionEvent.PitchNudge)
        }
    }

    @Test
    fun stationaryAt45Deg_orientationFlipNeverSynthesizesFakeBucketMotion() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 190L) }
        var t = 0L

        // Establish anchor resting at 45° CCW with PORTRAIT currentOrientation (45° < 55° -> PORTRAIT bucket).
        assertNull(tracker.onSample(sampleForTiltZ(t, rollDeg = 45f, pitchDeg = -15f), ScreenOrientation.PORTRAIT, false, 55f))
        tracker.acknowledgeAnchor()

        // Now flip currentOrientation PORTRAIT <-> LANDSCAPE repeatedly with ZERO physical movement
        // (and with mild ±1.5° reading tremor): proposedOrientation jumps PORTRAIT <-> LANDSCAPE purely
        // due to 55° hysteresis, and must NEVER synthesize fake Moving or Settled events!
        val fakeEvents = mutableListOf<MotionEvent>()
        val orientations = listOf(
            ScreenOrientation.LANDSCAPE,
            ScreenOrientation.LANDSCAPE,
            ScreenOrientation.PORTRAIT,
            ScreenOrientation.PORTRAIT,
            ScreenOrientation.LANDSCAPE
        )
        for (cycle in orientations.indices) {
            val curOrient = orientations[cycle]
            for (step in 1..12) {
                t += 50L
                val tremor = if (step % 2 == 0) 1.2f else -1.2f
                val ev = tracker.onSample(
                    sampleForTiltZ(t, rollDeg = 45f + tremor, pitchDeg = -15f),
                    curOrient,
                    false,
                    55f
                )
                if (ev != null) fakeEvents += ev
            }
        }
        assertTrue(
            "Zero-movement hysteresis bucket flips near 45° must emit ZERO events, got $fakeEvents",
            fakeEvents.isEmpty()
        )

        // Real physical rotation crossing the 55° threshold (45° -> 60°, +15° genuine tilt) STILL triggers cleanly!
        var realSettled: MotionEvent.Settled? = null
        for (step in 1..4) {
            t += 50L
            val deg = 45f + 15f * (step / 4f)
            tracker.onSample(sampleForTiltZ(t, rollDeg = deg, pitchDeg = -15f), ScreenOrientation.PORTRAIT, false, 55f)
        }
        for (step in 1..10) {
            t += 50L
            val ev = tracker.onSample(sampleForTiltZ(t, rollDeg = 60f, pitchDeg = -15f), ScreenOrientation.PORTRAIT, false, 55f)
            if (ev is MotionEvent.Settled) realSettled = ev
        }
        assertNotNull("Real 15° physical tilt crossing 55° must still emit Settled", realSettled)
        assertTrue(realSettled!!.gravityBucketChanged)
        assertEquals(ScreenOrientation.LANDSCAPE, realSettled.proposedGravity)
    }

    @Test
    fun v093_ghostPeakDoesNotLeakAndTapSpikeDoesNotWakeRest() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 150L) }
        var t = 0L

        // 1. Establish upright anchor
        tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f)
        tracker.acknowledgeAnchor()

        // 2. Swing 22° and bounce back to 0° -> settles with peak ~22° (say filtered by policy, anchor NOT acked)
        for (deg in listOf(10f, 22f, 12f, 0f)) {
            t += 50L
            tracker.onSample(sampleForTiltZ(t, rollDeg = deg, pitchDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f)
        }
        var firstSettled: MotionEvent.Settled? = null
        repeat(6) {
            t += 50L
            val ev = tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f)
            if (ev is MotionEvent.Settled) firstSettled = ev
        }
        assertNotNull(firstSettled)
        assertTrue("First bounce should report ~22° peak", firstSettled!!.peakExcursionDeg >= 18f)

        // 3. Subsequent tiny 2° tremor MUST NOT inherit the stale 22° ghost peak!
        var secondSettled: MotionEvent.Settled? = null
        for (deg in listOf(3f, 2f, 2f, 2f, 2f, 2f)) {
            t += 50L
            val ev = tracker.onSample(sampleForTiltZ(t, rollDeg = deg, pitchDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f)
            if (ev is MotionEvent.Settled) secondSettled = ev
        }
        if (secondSettled != null) {
            assertTrue(
                "Ghost peakExcursionDeg leaked across settles: ${secondSettled!!.peakExcursionDeg}",
                secondSettled!!.peakExcursionDeg < 10f
            )
        }

        // 4. Single-tick screen-tap peak gyro spike (180°/s peak, 4°/s window avg) must NOT wake rest!
        val degToRad = (PI / 180.0).toFloat()
        t += 50L
        val tapEv = tracker.onRawSample(
            timestampMs = t, gx = 0f, gy = 9.81f, gz = 0f,
            qx = 0f, qy = 0f, qz = 0f, qw = 1f, hasQuaternion = false,
            gyroXRadPerSec = 4f * degToRad, gyroYRadPerSec = 0f, gyroZRadPerSec = 0f,
            hasGyroscope = true, proposedOrientation = ScreenOrientation.PORTRAIT,
            peakGyroXRadPerSec = 180f * degToRad
        )
        assertFalse("Screen-tap peak spike must not wake rest into Moving", tapEv is MotionEvent.Moving)
    }

    @Test
    fun v093_highPitchFlagsIsHighPitchAndFlatBedHysteresisSuppressesBoundaryJitter() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 150L) }
        var t = 0L

        // 1. High-pitch posture (~53°, unitZ = 0.80 >= 0.72) sets isHighPitch = true and requires >= 14°
        //    physical 3D movement before reporting gravityBucketChanged.
        tracker.onRawSample(
            timestampMs = t, gx = 0f, gy = 9.81f * 0.60f, gz = 9.81f * 0.80f,
            qx = 0f, qy = 0f, qz = 0f, qw = 1f, hasQuaternion = false,
            gyroXRadPerSec = 0f, gyroYRadPerSec = 0f, gyroZRadPerSec = 0f,
            hasGyroscope = false, proposedOrientation = ScreenOrientation.PORTRAIT
        )
        tracker.acknowledgeAnchor()
        // Move only ~9° in 3D while proposedOrientation flips due to 1/cosθ amplification
        t += 50L
        tracker.onRawSample(
            timestampMs = t, gx = 9.81f * 0.16f, gy = 9.81f * 0.58f, gz = 9.81f * 0.80f,
            qx = 0f, qy = 0f, qz = 0f, qw = 1f, hasQuaternion = false,
            gyroXRadPerSec = 0f, gyroYRadPerSec = 0f, gyroZRadPerSec = 0f,
            hasGyroscope = false, proposedOrientation = ScreenOrientation.LANDSCAPE
        )
        var settledHighPitch: MotionEvent.Settled? = null
        repeat(6) {
            t += 50L
            val ev = tracker.onRawSample(
                timestampMs = t, gx = 9.81f * 0.16f, gy = 9.81f * 0.58f, gz = 9.81f * 0.80f,
                qx = 0f, qy = 0f, qz = 0f, qw = 1f, hasQuaternion = false,
                gyroXRadPerSec = 0f, gyroYRadPerSec = 0f, gyroZRadPerSec = 0f,
                hasGyroscope = false, proposedOrientation = ScreenOrientation.LANDSCAPE
            )
            if (ev is MotionEvent.Settled) settledHighPitch = ev
        }
        // Small 9° shift at high pitch should NOT even trigger a false bucket-change settlement!
        if (settledHighPitch != null) {
            assertTrue(settledHighPitch!!.isHighPitch)
            assertFalse("High-pitch <14° wobble must not set gravityBucketChanged", settledHighPitch!!.gravityBucketChanged)
        }

        // 2. Bed boundary (-0.35) hysteresis: after entering bed at ugz = -0.40, small jitter to -0.30
        //    (above -0.35 yet below -0.25 exit) MUST stay in bed without firing spurious bedTransition!
        tracker.reset()
        t = 1_000L
        fun feedUgz(ugz: Float): MotionEvent? {
            val ugy = kotlin.math.sqrt((1f - ugz * ugz).coerceAtLeast(0f))
            t += 50L
            return tracker.onRawSample(
                timestampMs = t, gx = 0f, gy = 9.81f * ugy, gz = 9.81f * ugz,
                qx = 0f, qy = 0f, qz = 0f, qw = 1f, hasQuaternion = false,
                gyroXRadPerSec = 0f, gyroYRadPerSec = 0f, gyroZRadPerSec = 0f,
                hasGyroscope = false, proposedOrientation = ScreenOrientation.PORTRAIT
            )
        }
        feedUgz(-0.40f)
        tracker.acknowledgeAnchor()
        val jitterEvents = mutableListOf<MotionEvent>()
        for (ugz in listOf(-0.30f, -0.36f, -0.31f, -0.37f, -0.32f, -0.32f, -0.32f, -0.32f)) {
            feedUgz(ugz)?.let { jitterEvents += it }
        }
        assertTrue(
            "Small ±0.03 jitter across -0.35 bed boundary must stay latched with zero events, got $jitterEvents",
            jitterEvents.isEmpty()
        )
    }

    @Test
    fun v100_isReadyForSensorSleepReturnsTrueAfterFilteredSettlementWithoutAcknowledgeAnchor() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 200L) }
        var t = 0L

        // Establish upright portrait anchor.
        tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = 0f), ScreenOrientation.PORTRAIT, false, 55f)
        tracker.acknowledgeAnchor()

        // Tilt 40° in pitch within same portrait bucket -> settles and emits Settled.
        // Caller (e.g. policy-filtered skip or dark backoff) intentionally does NOT call acknowledgeAnchor()!
        for (step in 1..4) {
            t += 50L
            tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = -10f * step), ScreenOrientation.PORTRAIT, false, 55f)
        }
        var settled: MotionEvent.Settled? = null
        repeat(8) {
            t += 50L
            val ev = tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = -40f), ScreenOrientation.PORTRAIT, false, 55f)
            if (ev is MotionEvent.Settled) settled = ev
        }
        assertNotNull("Expected 40° pitch shift to emit Settled", settled)

        // Remain still for 6 seconds without acknowledgeAnchor(). Because settledEmittedForCurrentRest
        // is already true, the L1 sensor sleep gate MUST allow sleeping instead of pinning the 6-DoF gyro awake!
        repeat(60) {
            t += 100L
            assertNull(tracker.onSample(sampleForTiltZ(t, rollDeg = 0f, pitchDeg = -40f), ScreenOrientation.PORTRAIT, false, 55f))
        }
        assertTrue(
            "Settled rest without acknowledgeAnchor must still allow L1 gyroscope sleep",
            tracker.isReadyForSensorSleep(nowSampleMs = t, minQuietMs = 3_000L)
        )
    }

    @Test
    fun v102_nonFlatCompassYawIsIgnoredWhileOverheadBedAndFlatSpinStillTrigger() {
        val tracker = MotionSettlementTracker { SettlementConfig(stillnessWindowMs = 200L) }
        var t = 0L

        // 1. Holding phone reclined upright (uZ = -0.50 -> gy = 8.496, gz = -4.905) and turning 45°
        //    in a swivel chair (pure Earth-vertical yaw in quaternion + gyroZ) MUST produce zero motion!
        val gyReclined = 9.81f * kotlin.math.sqrt(1f - 0.50f * 0.50f)
        val gzReclined = -9.81f * 0.50f
        tracker.onSample(
            PoseSample(t, 0f, gyReclined, gzReclined, 0f, 0f, 0f, 1f, hasQuaternion = true, hasGyroscope = true),
            ScreenOrientation.PORTRAIT, false, 55f
        )
        tracker.acknowledgeAnchor()

        val swivelEvents = mutableListOf<MotionEvent>()
        for (step in 1..20) {
            t += 50L
            val yawRad = Math.toRadians((step * 2.5).coerceAtMost(45.0))
            val qz = kotlin.math.sin(yawRad * 0.5).toFloat()
            val qw = kotlin.math.cos(yawRad * 0.5).toFloat()
            val ev = tracker.onSample(
                PoseSample(
                    timestampMs = t,
                    gx = 0f, gy = gyReclined, gz = gzReclined,
                    qx = 0f, qy = 0f, qz = qz, qw = qw, hasQuaternion = true,
                    gyroZRadPerSec = if (step <= 18) 0.45f else 0f, hasGyroscope = true
                ),
                ScreenOrientation.PORTRAIT, false, 55f
            )
            if (ev != null) swivelEvents += ev
        }
        assertTrue(
            "Pure Earth-vertical compass yaw while upright/reclined (uZ=-0.50) must NOT trigger spurious motion, got $swivelEvents",
            swivelEvents.isEmpty()
        )

        // 2. True overhead bed holding (uZ = -0.82 <= -0.75) turning 50° around screen-normal Z DOES emit Settled with isOverheadBed=true!
        tracker.reset()
        t = 5_000L
        val gyOver = 9.81f * kotlin.math.sqrt(1f - 0.82f * 0.82f)
        val gzOver = -9.81f * 0.82f
        tracker.onSample(
            PoseSample(t, 0f, gyOver, gzOver, 0f, 0f, 0f, 1f, hasQuaternion = true, hasGyroscope = true),
            ScreenOrientation.PORTRAIT, false, 55f
        )
        tracker.acknowledgeAnchor()
        var overheadSettled: MotionEvent.Settled? = null
        for (step in 1..22) {
            t += 50L
            val yawRad = Math.toRadians((step * 5.0).coerceAtMost(50.0))
            val qz = kotlin.math.sin(yawRad * 0.5).toFloat()
            val qw = kotlin.math.cos(yawRad * 0.5).toFloat()
            val ev = tracker.onSample(
                PoseSample(
                    timestampMs = t,
                    gx = 0f, gy = gyOver, gz = gzOver,
                    qx = 0f, qy = 0f, qz = qz, qw = qw, hasQuaternion = true,
                    gyroZRadPerSec = if (step <= 10) 1.75f else 0f, hasGyroscope = true
                ),
                ScreenOrientation.PORTRAIT, false, 55f
            )
            if (ev is MotionEvent.Settled) overheadSettled = ev
        }
        assertNotNull("Overhead bed 50° horizontal turn must emit Settled", overheadSettled)
        assertTrue("Overhead bed uZ=-0.82 must set isOverheadBed=true", overheadSettled!!.isOverheadBed)
    }
}
