// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Dominant hardware in-plane pitch axis of a deliberate "pitch-nudge" ("把手机顶一下") gesture.
 *
 * Android sensor frame: +X right, +Y top, +Z out of screen toward user's face.
 * Nodding the gripped top edge toward +Z rotates purely around an in-plane axis:
 * - Portrait 0° (+Y top -> +Z): +X (counter-clockwise when viewed from right edge)
 * - Reverse Portrait 180° (-Y top -> +Z): -X
 * - Left Landscape 90° (+X top -> +Z): -Y
 * - Right Landscape 270° (-X top -> +Z): +Y
 */
enum class PitchNudgeAxis(val label: String) {
    X_POS("+X"),
    X_NEG("-X"),
    Y_POS("+Y"),
    Y_NEG("-Y")
}

data class PitchNudgeConfig(
    val enabled: Boolean = true,
    val minPeakSpeedDegPerSec: Float = 65f,
    val minAngleDeg: Float = 10f,
    val maxAngleDeg: Float = 50f,
    val minAxisPurity: Float = 0.74f,
    val maxOffAxisDeg: Float = 11f,
    val maxRollZDeg: Float = 9.5f,
    val maxImpulseMs: Long = 450L,
    val cooldownMs: Long = 900L
)

data class PitchNudgeDetection(
    val axis: PitchNudgeAxis,
    val pitchAngleDeg: Float,
    val peakSpeedDegPerSec: Float,
    val offAxisDeg: Float,
    val axisPurity: Float
)

/**
 * Pure-Kotlin 3D gyroscope gesture detector for "把手机顶一下" (deliberate pitch-axis nod toward face).
 *
 * Works across ALL grip orientations (0°/90°/180°/270°), bar phones and wide foldables, and ALL
 * postures (upright, side-lying, overhead in bed) — even when the current screen orientation is
 * currently wrong (which is precisely when the user performs this gesture!).
 *
 * Rejects everyday false positives via five independent physical invariants:
 * 1. Minimum peak angular velocity (rejects slow slouching / casual raising).
 * 2. Compact pitch angle window [minAngleDeg, maxAngleDeg] (rejects jitter & huge posture swings).
 * 3. Bounded impulse duration <= maxImpulseMs (rejects slow sustained tilting).
 * 4. Strict off-axis & screen-plane Z rejection (rejects 90° portrait<->landscape spins & shakes).
 * 5. Gravity-aware toward-face sign check whenever gravity unambiguously resolves the axis's
 *    upright edge (rejects lowering the phone away from your face while sitting/standing upright,
 *    while staying open on horizontal/bed axes where gravity cannot tell which way your head points).
 */
class PitchNudgeDetector {

    private enum class Phase {
        IDLE,
        TRACKING_IMPULSE,
        WAITING_SETTLE
    }

    private var phase: Phase = Phase.IDLE
    private var activeAxisIsX: Boolean = true
    private var activeSign: Float = 1f
    private var impulseStartMs: Long = 0L
    private var forwardAngleDeg: Float = 0f
    private var offOtherDeg: Float = 0f
    private var offZDeg: Float = 0f
    private var peakForwardSpeedDegPerSec: Float = 0f
    private var peakAvgForwardSpeedDegPerSec: Float = 0f

    private var settleStartMs: Long = 0L
    private var settleOffAxisDeg: Float = 0f
    private var settleReverseAngleDeg: Float = 0f
    private var lastTriggerMs: Long = Long.MIN_VALUE / 4

    fun reset() {
        resetImpulse()
        lastTriggerMs = Long.MIN_VALUE / 4
    }

    internal fun isTrackingActive(): Boolean = phase != Phase.IDLE

    internal fun resetImpulse() {
        if (phase == Phase.IDLE) return
        phase = Phase.IDLE
        forwardAngleDeg = 0f
        offOtherDeg = 0f
        offZDeg = 0f
        peakForwardSpeedDegPerSec = 0f
        peakAvgForwardSpeedDegPerSec = 0f
        settleStartMs = 0L
        settleOffAxisDeg = 0f
        settleReverseAngleDeg = 0f
    }

    /**
     * Feeds one gyroscope + unit-gravity sample.
     *
     * @param timestampMs Monotonic hardware sample timestamp (ms).
     * @param dtSec Elapsed seconds since previous sample.
     * @param wxDegPerSec Gyro angular velocity around device +X (deg/s).
     * @param wyDegPerSec Gyro angular velocity around device +Y (deg/s).
     * @param wzDegPerSec Gyro angular velocity around device +Z (deg/s).
     * @param ugx Unit gravity X component (+1 when +X points skyward, i.e. 90° left landscape).
     * @param ugy Unit gravity Y component (+1 when +Y points skyward, i.e. 0° upright portrait).
     */
    fun onSample(
        timestampMs: Long,
        dtSec: Float,
        wxDegPerSec: Float,
        wyDegPerSec: Float,
        wzDegPerSec: Float,
        ugx: Float,
        ugy: Float,
        cfg: PitchNudgeConfig,
        peakWxDegPerSec: Float = wxDegPerSec,
        peakWyDegPerSec: Float = wyDegPerSec,
        peakWzDegPerSec: Float = wzDegPerSec,
        stoppedAtWindowEnd: Boolean = false
    ): PitchNudgeDetection? {
        if (!cfg.enabled || !wxDegPerSec.isFinite() || !wyDegPerSec.isFinite() ||
            !wzDegPerSec.isFinite() || !peakWxDegPerSec.isFinite() ||
            !peakWyDegPerSec.isFinite() || !peakWzDegPerSec.isFinite() ||
            !ugx.isFinite() || !ugy.isFinite() ||
            !dtSec.isFinite() || dtSec <= 0f || dtSec > MAX_DT_SEC
        ) {
            resetImpulse()
            return null
        }

        val absWx = abs(wxDegPerSec)
        val absWy = abs(wyDegPerSec)
        val absWz = abs(wzDegPerSec)
        val absPeakWx = abs(peakWxDegPerSec)
        val absPeakWy = abs(peakWyDegPerSec)
        val absPeakWz = abs(peakWzDegPerSec)
        // Most samples are idle or mid-impulse. Only compute the full speed on a settle check.
        fun isCalm() = stoppedAtWindowEnd || sqrt(wxDegPerSec * wxDegPerSec + wyDegPerSec * wyDegPerSec +
            wzDegPerSec * wzDegPerSec) <= SETTLE_CALM_SPEED_DEG_PER_SEC

        when (phase) {
            Phase.IDLE -> {
                if ((timestampMs - lastTriggerMs) < cfg.cooldownMs) return null
                val startThresh = (cfg.minPeakSpeedDegPerSec * START_SPEED_RATIO).coerceAtLeast(MIN_START_SPEED_DEG_PER_SEC)
                val primaryIsX = absPeakWx >= absPeakWy
                val primaryPeakSigned = if (primaryIsX) peakWxDegPerSec else peakWyDegPerSec
                val otherPeakAbs = if (primaryIsX) absPeakWy else absPeakWx
                val primaryPeakAbs = abs(primaryPeakSigned)

                if (primaryPeakAbs < startThresh) return null
                // Must be cleanly pitch-dominant from the very beginning (not a Z-axis rotation or diagonal wobble)
                if (primaryPeakAbs < absPeakWz * START_Z_DOMINANCE_RATIO) return null
                if (primaryPeakAbs < otherPeakAbs * START_OTHER_DOMINANCE_RATIO) return null

                val sign = if (primaryPeakSigned >= 0f) 1f else -1f
                if (!isDirectionTowardFaceAllowed(primaryIsX, sign, ugx, ugy)) return null

                val primaryAvgForward = ((if (primaryIsX) wxDegPerSec else wyDegPerSec) * sign).coerceAtLeast(0f)
                val otherAvgAbs = if (primaryIsX) absWy else absWx
                phase = Phase.TRACKING_IMPULSE
                activeAxisIsX = primaryIsX
                activeSign = sign
                impulseStartMs = timestampMs
                forwardAngleDeg = primaryAvgForward * dtSec
                offOtherDeg = if (otherAvgAbs >= GYRO_NOISE_FLOOR_DEG_PER_SEC) otherAvgAbs * dtSec else 0f
                offZDeg = if (absWz >= GYRO_NOISE_FLOOR_DEG_PER_SEC) absWz * dtSec else 0f
                peakForwardSpeedDegPerSec = primaryPeakAbs
                peakAvgForwardSpeedDegPerSec = primaryAvgForward
                return null
            }

            Phase.TRACKING_IMPULSE -> {
                val primarySigned = (if (activeAxisIsX) wxDegPerSec else wyDegPerSec) * activeSign
                val primaryPeakSigned = (if (activeAxisIsX) peakWxDegPerSec else peakWyDegPerSec) * activeSign
                val otherAbs = if (activeAxisIsX) absWy else absWx
                val elapsedMs = timestampMs - impulseStartMs
                val minSustainedAvgSpeed = cfg.minPeakSpeedDegPerSec * MIN_SUSTAINED_AVG_SPEED_RATIO

                if (primarySigned > GYRO_NOISE_FLOOR_DEG_PER_SEC) {
                    forwardAngleDeg += primarySigned * dtSec
                    peakForwardSpeedDegPerSec = max(peakForwardSpeedDegPerSec, primaryPeakSigned)
                    peakAvgForwardSpeedDegPerSec = max(peakAvgForwardSpeedDegPerSec, primarySigned)
                    if (otherAbs >= GYRO_NOISE_FLOOR_DEG_PER_SEC) offOtherDeg += otherAbs * dtSec
                    if (absWz >= GYRO_NOISE_FLOOR_DEG_PER_SEC) offZDeg += absWz * dtSec
                } else {
                    // Forward impulse stopped or reversed (flick-and-return). Check if it qualifies!
                    val offAxis = hypot(offOtherDeg, offZDeg)
                    val purity = forwardAngleDeg / (forwardAngleDeg + offAxis).coerceAtLeast(1e-3f)
                    val qualified = forwardAngleDeg >= cfg.minAngleDeg &&
                        forwardAngleDeg <= cfg.maxAngleDeg &&
                        peakForwardSpeedDegPerSec >= cfg.minPeakSpeedDegPerSec &&
                        peakAvgForwardSpeedDegPerSec >= minSustainedAvgSpeed &&
                        offZDeg <= cfg.maxRollZDeg &&
                        offAxis <= cfg.maxOffAxisDeg &&
                        purity >= cfg.minAxisPurity

                    if (!qualified) {
                        resetImpulse()
                        return null
                    }

                    // If already calm (flick-and-hold came to rest right away), fire immediately!
                    if (isCalm()) {
                        return emitDetection(timestampMs, offAxis, purity)
                    }
                    // Otherwise wait briefly (<= 240ms) for the quick return swing to settle so the
                    // single camera frame is razor-sharp with zero motion blur.
                    phase = Phase.WAITING_SETTLE
                    settleStartMs = timestampMs
                    settleOffAxisDeg = 0f
                    settleReverseAngleDeg = 0f
                    return null
                }

                // Mid-impulse rejection checks
                val offAxisNow = hypot(offOtherDeg, offZDeg)
                if (elapsedMs > cfg.maxImpulseMs ||
                    forwardAngleDeg > cfg.maxAngleDeg ||
                    offZDeg > cfg.maxRollZDeg ||
                    offAxisNow > cfg.maxOffAxisDeg
                ) {
                    resetImpulse()
                    return null
                }

                // Also allow crisp trigger when forward speed drops below end threshold after peaking
                if ((primarySigned <= END_IMPULSE_SPEED_DEG_PER_SEC || stoppedAtWindowEnd) &&
                    forwardAngleDeg >= cfg.minAngleDeg &&
                    peakForwardSpeedDegPerSec >= cfg.minPeakSpeedDegPerSec &&
                    peakAvgForwardSpeedDegPerSec >= minSustainedAvgSpeed
                ) {
                    val purity = forwardAngleDeg / (forwardAngleDeg + offAxisNow).coerceAtLeast(1e-3f)
                    if (purity < cfg.minAxisPurity) {
                        resetImpulse()
                        return null
                    }
                    if (isCalm()) {
                        return emitDetection(timestampMs, offAxisNow, purity)
                    }
                    phase = Phase.WAITING_SETTLE
                    settleStartMs = timestampMs
                    settleOffAxisDeg = 0f
                    settleReverseAngleDeg = 0f
                }
                return null
            }

            Phase.WAITING_SETTLE -> {
                val otherAbs = if (activeAxisIsX) absWy else absWx
                val primarySigned = (if (activeAxisIsX) wxDegPerSec else wyDegPerSec) * activeSign
                val primaryPeakSigned = (if (activeAxisIsX) peakWxDegPerSec else peakWyDegPerSec) * activeSign
                if (primarySigned < -GYRO_NOISE_FLOOR_DEG_PER_SEC) {
                    settleReverseAngleDeg += (-primarySigned) * dtSec
                }
                val settleStepOff = hypot(
                    if (otherAbs >= GYRO_NOISE_FLOOR_DEG_PER_SEC) otherAbs * dtSec else 0f,
                    if (absWz >= GYRO_NOISE_FLOOR_DEG_PER_SEC) absWz * dtSec else 0f
                )
                settleOffAxisDeg += settleStepOff
                // Reject if the motion turned into a wild shake, 90° Z-axis spin, or rapid drop/put-down
                val maxReverseSpeed = max(cfg.minPeakSpeedDegPerSec * 1.8f, ABORT_SETTLE_PRIMARY_SPEED_DEG_PER_SEC)
                if (max(absWz, absPeakWz) > ABORT_SETTLE_Z_SPEED_DEG_PER_SEC ||
                    settleOffAxisDeg > cfg.maxOffAxisDeg * 1.5f ||
                    (-primaryPeakSigned) > maxReverseSpeed ||
                    settleReverseAngleDeg > forwardAngleDeg * 1.8f + 18f
                ) {
                    resetImpulse()
                    return null
                }
                val settleElapsedMs = timestampMs - settleStartMs
                if (isCalm()) {
                    val offAxis = hypot(offOtherDeg, offZDeg)
                    val purity = forwardAngleDeg / (forwardAngleDeg + offAxis).coerceAtLeast(1e-3f)
                    return emitDetection(timestampMs, offAxis, purity)
                }
                if (settleElapsedMs >= MAX_SETTLE_WAIT_MS) {
                    val totalSpeed = sqrt(wxDegPerSec * wxDegPerSec + wyDegPerSec * wyDegPerSec + wzDegPerSec * wzDegPerSec)
                    if (totalSpeed <= MAX_TIMEOUT_EMIT_SPEED_DEG_PER_SEC) {
                        val offAxis = hypot(offOtherDeg, offZDeg)
                        val purity = forwardAngleDeg / (forwardAngleDeg + offAxis).coerceAtLeast(1e-3f)
                        return emitDetection(timestampMs, offAxis, purity)
                    }
                    // Still actively moving fast after 240ms (e.g. putting phone down) -> abort cleanly!
                    resetImpulse()
                }
                return null
            }
        }
    }

    private fun emitDetection(
        timestampMs: Long,
        offAxisDeg: Float,
        axisPurity: Float
    ): PitchNudgeDetection {
        val axis = when {
            activeAxisIsX && activeSign > 0f -> PitchNudgeAxis.X_POS
            activeAxisIsX -> PitchNudgeAxis.X_NEG
            activeSign > 0f -> PitchNudgeAxis.Y_POS
            else -> PitchNudgeAxis.Y_NEG
        }
        val result = PitchNudgeDetection(
            axis = axis,
            pitchAngleDeg = forwardAngleDeg,
            peakSpeedDegPerSec = peakForwardSpeedDegPerSec,
            offAxisDeg = offAxisDeg,
            axisPurity = axisPurity
        )
        lastTriggerMs = timestampMs
        resetImpulse()
        return result
    }

    companion object {
        private const val MAX_DT_SEC = 0.25f
        private const val START_SPEED_RATIO = 0.45f
        private const val MIN_SUSTAINED_AVG_SPEED_RATIO = 0.52f
        private const val MIN_START_SPEED_DEG_PER_SEC = 22f
        private const val START_Z_DOMINANCE_RATIO = 1.4f
        private const val START_OTHER_DOMINANCE_RATIO = 1.35f
        internal const val GYRO_NOISE_FLOOR_DEG_PER_SEC = 3.0f
        private const val END_IMPULSE_SPEED_DEG_PER_SEC = 22f
        private const val SETTLE_CALM_SPEED_DEG_PER_SEC = 38f
        private const val MAX_TIMEOUT_EMIT_SPEED_DEG_PER_SEC = 55f
        private const val ABORT_SETTLE_Z_SPEED_DEG_PER_SEC = 75f
        private const val ABORT_SETTLE_PRIMARY_SPEED_DEG_PER_SEC = 135f
        private const val MAX_SETTLE_WAIT_MS = 240L
        private const val GRAVITY_AXIS_CERTAINTY_RATIO = 0.60f

        /**
         * When gravity unambiguously identifies which edge of the screen is pointing skyward on the
         * axis orthogonal to the pitch axis, allow ONLY the "top edge toward face (+Z)" direction
         * and reject tilting the phone away from the face (e.g. lowering phone to desk/pocket).
         * When lying sideways, flat, or overhead (orthogonal gravity component <= 0.60), both signs
         * remain valid because gravity cannot determine which side the user's head is on.
         */
        internal fun isDirectionTowardFaceAllowed(
            axisIsX: Boolean,
            sign: Float,
            ugx: Float,
            ugy: Float
        ): Boolean = if (axisIsX) {
            // +X rotates +Y -> +Z; -X rotates -Y -> +Z
            if (abs(ugy) > GRAVITY_AXIS_CERTAINTY_RATIO) sign * ugy > 0f else true
        } else {
            // -Y rotates +X -> +Z; +Y rotates -X -> +Z
            if (abs(ugx) > GRAVITY_AXIS_CERTAINTY_RATIO) (-sign) * ugx > 0f else true
        }
    }
}
