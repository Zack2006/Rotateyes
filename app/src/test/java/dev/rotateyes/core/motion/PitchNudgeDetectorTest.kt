// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion

import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.SensitivityProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class PitchNudgeDetectorTest {

    private fun configFor(profile: SensitivityProfile) = PitchNudgeConfig(
        minPeakSpeedDegPerSec = profile.nudgeMinPeakSpeedDegPerSec,
        minAngleDeg = profile.nudgeMinAngleDeg,
        maxAngleDeg = profile.nudgeMaxAngleDeg,
        minAxisPurity = profile.nudgeMinAxisPurity,
        maxOffAxisDeg = profile.nudgeMaxOffAxisDeg,
        maxRollZDeg = profile.nudgeMaxRollZDeg,
        maxImpulseMs = profile.nudgeMaxImpulseMs,
        cooldownMs = profile.nudgeCooldownMs
    )

    private fun feedImpulse(
        detector: PitchNudgeDetector,
        cfg: PitchNudgeConfig,
        ugx: Float,
        ugy: Float,
        steps: List<Triple<Float, Float, Float>>,
        stepMs: Long = 50L,
        startMs: Long = 1_000L
    ): PitchNudgeDetection? {
        var t = startMs
        for ((wx, wy, wz) in steps) {
            val hit = detector.onSample(
                timestampMs = t,
                dtSec = stepMs / 1000f,
                wxDegPerSec = wx,
                wyDegPerSec = wy,
                wzDegPerSec = wz,
                ugx = ugx,
                ugy = ugy,
                cfg = cfg
            )
            if (hit != null) return hit
            t += stepMs
        }
        return null
    }

    @Test
    fun uprightPortrait_topTowardFacePlusX_flickAndReturnTriggersImmediately() {
        val detector = PitchNudgeDetector()
        val cfg = configFor(SensitivityProfile.RESPONSIVE)

        // Upright Portrait: ugy = +1.0, nodding top (+Y) toward face (+Z) => +wx (CCW from right edge)
        val hit = feedImpulse(
            detector = detector,
            cfg = cfg,
            ugx = 0f,
            ugy = 1f,
            steps = listOf(
                Triple(60f, 2f, 1f),    // t=1000: 3.0°
                Triple(120f, 3f, 2f),   // t=1050: +6.0° = 9.0°
                Triple(110f, 2f, 1f),   // t=1100: +5.5° = 14.5°
                Triple(-90f, -2f, 0f),  // t=1150: wrist snaps back (enters WAITING_SETTLE)
                Triple(-55f, -1f, 0f),  // t=1200: slowing down
                Triple(5f, 0f, 0f)      // t=1250: calm -> FIRES crisp detection!
            )
        )
        assertNotNull("Portrait +X nod must trigger PitchNudge", hit)
        assertEquals(PitchNudgeAxis.X_POS, hit!!.axis)
        assertTrue(hit.pitchAngleDeg >= 14f)
        assertTrue(hit.axisPurity >= cfg.minAxisPurity)
    }

    @Test
    fun uprightPortrait_loweringPhoneAwayMinusX_isRejected() {
        val detector = PitchNudgeDetector()
        val cfg = configFor(SensitivityProfile.ULTRA_RESPONSIVE)

        // Upright Portrait (ugy = +1): tilting top AWAY from face is -wx -> MUST NOT trigger!
        val hit = feedImpulse(
            detector = detector,
            cfg = cfg,
            ugx = 0f,
            ugy = 1f,
            steps = listOf(
                Triple(-80f, 0f, 0f),
                Triple(-120f, 0f, 0f),
                Triple(-100f, 0f, 0f),
                Triple(0f, 0f, 0f),
                Triple(0f, 0f, 0f)
            )
        )
        assertNull("Lowering upright portrait phone away from face must not trigger", hit)
    }

    @Test
    fun leftLandscape90_topTowardFaceMinusY_triggersOnPowerSaverTier() {
        val detector = PitchNudgeDetector()
        val cfg = configFor(SensitivityProfile.POWER_SAVER)

        // Left Landscape 90°: +X points up (ugx = +1), nodding +X toward +Z => -wy!
        // Also test at 12.5 Hz (80ms) step interval matching Tier 1 low-power cadence.
        val hit = feedImpulse(
            detector = detector,
            cfg = cfg,
            ugx = 1f,
            ugy = 0f,
            stepMs = 80L,
            steps = listOf(
                Triple(2f, -75f, 1f),   // 6.0°
                Triple(3f, -125f, 2f),  // +10.0° = 16.0°
                Triple(0f, -10f, 0f),   // calm stop at apex -> fires immediately!
                Triple(0f, 0f, 0f)
            )
        )
        assertNotNull("Left landscape -Y nod must trigger even on Tier 1 POWER_SAVER at 12.5Hz", hit)
        assertEquals(PitchNudgeAxis.Y_NEG, hit!!.axis)
    }

    @Test
    fun rightLandscape270_topTowardFacePlusY_triggersAndAwayMinusYRejected() {
        val detector = PitchNudgeDetector()
        val cfg = configFor(SensitivityProfile.BALANCED)

        // Right Landscape 270°: -X points up (ugx = -1), nodding -X toward +Z => +wy
        val away = feedImpulse(
            detector = detector,
            cfg = cfg,
            ugx = -1f,
            ugy = 0f,
            steps = listOf(
                Triple(0f, -110f, 0f),
                Triple(0f, -130f, 0f),
                Triple(0f, -100f, 0f),
                Triple(0f, 0f, 0f)
            )
        )
        assertNull("Tilting 270° right-landscape phone away (-wy) must be rejected", away)

        val toward = feedImpulse(
            detector = detector,
            cfg = cfg,
            ugx = -1f,
            ugy = 0f,
            startMs = 3_000L,
            steps = listOf(
                Triple(2f, 95f, 1f),
                Triple(2f, 120f, 1f),
                Triple(1f, 80f, 1f),
                Triple(0f, 0f, 0f)
            )
        )
        assertNotNull("270° right-landscape +Y nod must trigger", toward)
        assertEquals(PitchNudgeAxis.Y_POS, toward!!.axis)
    }

    @Test
    fun sideLyingInBed_bothSignsOnHorizontalAxisWorkEvenWhenScreenWrong() {
        val detector = PitchNudgeDetector()
        val cfg = configFor(SensitivityProfile.RESPONSIVE)

        // Lying on side holding phone in Portrait: gravity along +X (ugx = 1, ugy = 0).
        // Head could be toward +Y (+wx) or -Y (-wx) -> BOTH X signs allowed!
        val hitNegX = feedImpulse(
            detector = detector,
            cfg = cfg,
            ugx = 1f,
            ugy = 0f,
            steps = listOf(
                Triple(-85f, 2f, 1f),
                Triple(-115f, 2f, 1f),
                Triple(-70f, 1f, 1f),
                Triple(0f, 0f, 0f)
            )
        )
        assertNotNull("Side-lying -X nod must work when Y axis is horizontal", hitNegX)
        assertEquals(PitchNudgeAxis.X_NEG, hitNegX!!.axis)
    }

    @Test
    fun normal90DegScreenSpinAroundZ_andOffAxisShake_areRejected() {
        val detector = PitchNudgeDetector()
        val cfg = configFor(SensitivityProfile.ULTRA_RESPONSIVE)

        // 90° portrait <-> landscape spin is dominated by Z-axis angular velocity (wz)
        val zSpin = feedImpulse(
            detector = detector,
            cfg = cfg,
            ugx = 0f,
            ugy = 1f,
            steps = listOf(
                Triple(35f, 10f, 140f),
                Triple(45f, 15f, 180f),
                Triple(30f, 10f, 120f),
                Triple(0f, 0f, 0f)
            )
        )
        assertNull("Normal Z-axis screen rotation must never trigger PitchNudge", zSpin)

        // Diagonal/messy off-axis wrist shake (large wy + wz alongside wx)
        val shake = feedImpulse(
            detector = detector,
            cfg = cfg,
            ugx = 0f,
            ugy = 1f,
            startMs = 3_000L,
            steps = listOf(
                Triple(100f, 65f, 55f),
                Triple(110f, 70f, 60f),
                Triple(80f, 50f, 45f),
                Triple(0f, 0f, 0f)
            )
        )
        assertNull("Off-axis wobble/shake must be rejected by purity & off-axis caps", shake)
    }

    @Test
    fun gentleNod_triggersOnTier3Responsive_butRejectedByStricterTier1PowerSaver() {
        // Gentle nod: ~11° total, peak 75°/s, small off-axis
        val gentleSteps = listOf(
            Triple(55f, 5f, 4f),    // 2.75°
            Triple(75f, 6f, 5f),    // +3.75° = 6.5°
            Triple(70f, 5f, 4f),    // +3.5° = 10.0°
            Triple(30f, 2f, 2f),    // +1.5° = 11.5°
            Triple(5f, 0f, 0f)      // calm
        )
        val hitTier1 = feedImpulse(
            detector = PitchNudgeDetector(),
            cfg = configFor(SensitivityProfile.POWER_SAVER),
            ugx = 0f,
            ugy = 1f,
            steps = gentleSteps
        )
        val hitTier3 = feedImpulse(
            detector = PitchNudgeDetector(),
            cfg = configFor(SensitivityProfile.RESPONSIVE),
            ugx = 0f,
            ugy = 1f,
            steps = gentleSteps
        )
        assertNull("Tier 1 POWER_SAVER requires a crisper deliberate nod to avoid false wakes", hitTier1)
        assertNotNull("Tier 3 RESPONSIVE (default) should trigger smoothly on a gentle nod", hitTier3)
    }

    @Test
    fun trackerEmitsPitchNudgeImmediatelyWithoutDuplicateSettledEvent() {
        val cfg = SettlementConfig(
            stillnessWindowMs = 320L,
            pitchNudge = configFor(SensitivityProfile.POWER_SAVER)
        )
        val tracker = MotionSettlementTracker { cfg }
        val degToRad = (PI / 180.0).toFloat()

        // Establish upright portrait anchor
        tracker.onSample(
            PoseSample(timestampMs = 0L, gx = 0f, gy = 9.81f, gz = 0f, hasGyroscope = true),
            ScreenOrientation.PORTRAIT, false, 55f
        )

        val events = mutableListOf<MotionEvent>()
        val gyroSeq = listOf(
            0f, 80f, 130f, 110f, 10f, 0f, 0f, 0f, 0f, 0f, 0f
        )
        var t = 80L
        for (wxDeg in gyroSeq) {
            tracker.onSample(
                PoseSample(
                    timestampMs = t,
                    gx = 0f,
                    gy = 9.81f,
                    gz = 0f,
                    gyroXRadPerSec = wxDeg * degToRad,
                    gyroYRadPerSec = 0f,
                    gyroZRadPerSec = 0f,
                    hasGyroscope = true
                ),
                ScreenOrientation.PORTRAIT, false, 55f
            )?.let { events += it }
            t += 80L
        }

        val nudges = events.filterIsInstance<MotionEvent.PitchNudge>()
        val settled = events.filterIsInstance<MotionEvent.Settled>()
        assertEquals("Should fire exactly one immediate PitchNudge", 1, nudges.size)
        assertEquals("Must not emit a duplicate Settled event right after PitchNudge", 0, settled.size)
    }

    @Test
    fun trackerWithPitchNudgeDisabled_skipsSpecialGesture_butPreservesNormalPitchSettlement() {
        val cfg = SettlementConfig(
            stillnessWindowMs = 320L,
            settleTrigger3DDeg = 26f,
            pitchNudge = configFor(SensitivityProfile.RESPONSIVE).copy(enabled = false)
        )
        val tracker = MotionSettlementTracker { cfg }
        val degToRad = (PI / 180.0).toFloat()

        // Establish upright portrait anchor (pitch = 0°)
        tracker.onSample(
            PoseSample(timestampMs = 0L, gx = 0f, gy = 9.81f, gz = 0f, hasGyroscope = true),
            ScreenOrientation.PORTRAIT, false, 55f
        )

        val events = mutableListOf<MotionEvent>()
        // 1. Brisk "顶一下" flick & return (net gravity angle returns to upright) -> must NOT fire PitchNudge
        val flickSeq = listOf(80f, 130f, 110f, -90f, -60f, 0f, 0f, 0f)
        var t = 50L
        for (wxDeg in flickSeq) {
            tracker.onSample(
                PoseSample(
                    timestampMs = t,
                    gx = 0f,
                    gy = 9.81f,
                    gz = 0f,
                    gyroXRadPerSec = wxDeg * degToRad,
                    hasGyroscope = true
                ),
                ScreenOrientation.PORTRAIT, false, 55f
            )?.let { events += it }
            t += 50L
        }
        assertEquals("Disabled switch must emit 0 PitchNudge events", 0, events.filterIsInstance<MotionEvent.PitchNudge>().size)

        // 2. Normal 40° pitch posture change & settle -> MUST still emit normal MotionEvent.Settled untouched!
        val gxTilt = 0f
        val gyTilt = 9.81f * kotlin.math.cos(40.0 * PI / 180.0).toFloat()
        val gzTilt = 9.81f * kotlin.math.sin(40.0 * PI / 180.0).toFloat()
        repeat(15) {
            tracker.onSample(
                PoseSample(
                    timestampMs = t,
                    gx = gxTilt,
                    gy = gyTilt,
                    gz = gzTilt,
                    hasGyroscope = true
                ),
                ScreenOrientation.PORTRAIT, false, 55f
            )?.let { events += it }
            t += 50L
        }
        val settled = events.filterIsInstance<MotionEvent.Settled>()
        assertTrue("Normal 3D pitch dynamics must remain 100% intact when PitchNudge is off", settled.isNotEmpty())
        assertTrue(settled.last().delta3DDeg >= 35f)
    }

    @Test
    fun disablingOrLosingAGyroSampleCancelsThePendingGesture() {
        val cfg = configFor(SensitivityProfile.RESPONSIVE)
        for (invalid in listOf(false, true)) {
            val detector = PitchNudgeDetector()
            feedImpulse(detector, cfg, 0f, 1f, List(3) { Triple(100f, 0f, 0f) })
            assertNull(detector.onSample(
                1_150L, 0.05f, if (invalid) Float.NaN else 0f, 0f, 0f,
                0f, 1f, cfg.copy(enabled = invalid)
            ))
            assertNull(detector.onSample(1_200L, 0.05f, 0f, 0f, 0f, 0f, 1f, cfg))
        }
    }

    @Test
    fun missingGyroBreaksTheGestureWithoutChangingTheNextOne() {
        val tracker = MotionSettlementTracker()
        fun sample(t: Long, wx: Float, available: Boolean = true) = tracker.onSample(
            PoseSample(t, 0f, 9.81f, 0f, gyroXRadPerSec = wx, hasGyroscope = available),
            ScreenOrientation.PORTRAIT, false, 55f
        )
        sample(0L, 0f)
        for (step in 1..3) sample(step * 50L, 1.6f)
        sample(200L, 0f, available = false)
        assertNull(sample(250L, 0f))
        for (step in 1..3) sample(250L + step * 50L, 1.6f)
        assertTrue(sample(450L, 0f) is MotionEvent.PitchNudge)
    }

    @Test
    fun resetClearsCooldownSoImmediateReTriggerWorks() {
        val detector = PitchNudgeDetector()
        val cfg = configFor(SensitivityProfile.RESPONSIVE)
        val nodSteps = listOf(
            Triple(60f, 1f, 0f),
            Triple(120f, 2f, 1f),
            Triple(110f, 1f, 0f),
            Triple(5f, 0f, 0f)
        )
        assertNotNull(feedImpulse(detector, cfg, 0f, 1f, nodSteps, startMs = 1_000L))
        // Without reset, another nod within cooldown (t=1250ms) is blocked.
        assertNull(feedImpulse(detector, cfg, 0f, 1f, nodSteps, startMs = 1_250L))
        // After reset(), cooldown is cleared and an immediate nod triggers cleanly.
        detector.reset()
        assertNotNull(feedImpulse(detector, cfg, 0f, 1f, nodSteps, startMs = 1_250L))
    }

    @Test
    fun v093_waitingSettleSustainedFastDropOrReverseSwing_abortsInsteadOfFiringMidDrop() {
        val cfg = configFor(SensitivityProfile.RESPONSIVE)

        // Case 1: Phone starts pitching fast and keeps tumbling/dropping past 240ms at 160°/s
        // (off-axis / continuous motion entering WAITING_SETTLE): 240ms timeout MUST abort, NOT fire!
        val det1 = PitchNudgeDetector()
        val fastDrop = listOf(
            Triple(100f, 0f, 0f), // +5°
            Triple(130f, 0f, 0f), // +6.5° (11.5° -> enters WAITING_SETTLE if off-axis or decelerates)
            Triple(110f, 0f, 0f), // +5.5° (17°)
            Triple(20f, 65f, 0f), // primary drops below 30 -> WAITING_SETTLE, still spinning fast off-axis
            Triple(0f, 160f, 0f),
            Triple(0f, 160f, 0f),
            Triple(0f, 160f, 0f),
            Triple(0f, 160f, 0f),
            Triple(0f, 160f, 0f),
            Triple(0f, 160f, 0f)
        )
        assertNull("Mid-drop sustained 160°/s spin must NOT fire PitchNudge on 240ms timeout", feedImpulse(det1, cfg, 0f, 1f, fastDrop))

        // Case 2: Violent reverse swing (-180°/s) during WAITING_SETTLE (back-and-forth shake / drop) must abort!
        val det2 = PitchNudgeDetector()
        val reverseShake = listOf(
            Triple(100f, 0f, 0f),
            Triple(130f, 0f, 0f),
            Triple(110f, 0f, 0f),
            Triple(10f, 45f, 0f), // enters WAITING_SETTLE (totalSpeed = 46.1 > 38 calm threshold)
            Triple(-180f, 0f, 0f), // violent opposite pitch swing (> 135°/s) -> MUST abort!
            Triple(0f, 0f, 0f)
        )
        assertNull("Violent opposite swing during WAITING_SETTLE must abort PitchNudge", feedImpulse(det2, cfg, 0f, 1f, reverseShake))
    }
}
