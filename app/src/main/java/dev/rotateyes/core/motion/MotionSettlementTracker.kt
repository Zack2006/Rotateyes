// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion

import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.math.GravityReading
import dev.rotateyes.core.model.ScreenOrientation
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Timestamped 3D device posture sample (pure Kotlin, zero Android framework dependency).
 * Combines gravity vector (m/s^2), optional unit quaternion (GAME_ROTATION_VECTOR / ROTATION_VECTOR),
 * and optional calibrated hardware gyroscope angular velocity (rad/s) for bulletproof in-plane
 * flat-desk & overhead horizontal rotation detection even if virtual rotation vectors stall.
 */
data class PoseSample(
    val timestampMs: Long,
    val gx: Float,
    val gy: Float,
    val gz: Float,
    val qx: Float = 0f,
    val qy: Float = 0f,
    val qz: Float = 0f,
    val qw: Float = 1f,
    val hasQuaternion: Boolean = false,
    val gyroXRadPerSec: Float = 0f,
    val gyroYRadPerSec: Float = 0f,
    val gyroZRadPerSec: Float = 0f,
    val hasGyroscope: Boolean = false
)

sealed class MotionEvent {
    /**
     * Device is actively moving/repositioning; state machine should hold off probing and
     * cancel any pending post-settle confirmation/retry until motion finishes.
     */
    data class Moving(
        val proposedGravity: ScreenOrientation?,
        val speedDegPerSec: Float,
        val peakExcursionDeg: Float
    ) : MotionEvent()

    /**
     * Device has remained physically steady across the quiet window after moving.
     */
    data class Settled(
        val proposedGravity: ScreenOrientation?,
        val delta3DDeg: Float,
        val peakExcursionDeg: Float,
        val pitchDeltaDeg: Float,
        val gravityBucketChanged: Boolean,
        val isFaceUpFlat: Boolean,
        val isFaceDownFlat: Boolean,
        val isBedPosture: Boolean
    ) : MotionEvent()

    /**
     * Deliberate "把手机顶一下" pitch-axis wrist nod toward the user's face.
     * Triggers immediate recalibration across all sensitivity tiers (including Power Saver).
     */
    data class PitchNudge(
        val proposedGravity: ScreenOrientation?,
        val detection: PitchNudgeDetection,
        val isFaceUpFlat: Boolean,
        val isFaceDownFlat: Boolean,
        val isBedPosture: Boolean
    ) : MotionEvent()
}

data class SettlementConfig(
    val stillnessWindowMs: Long = 320L,
    val movingSpeedThresholdDegPerSec: Float = 26f,
    val quietDriftThresholdDeg: Float = 7.5f,
    val motionEpisodeStartDeg: Float = 10f,
    val motionEpisodeStartSpeedDegPerSec: Float = 28f,
    val maxMotionHoldMs: Long = 1600L,
    val maxHoldSettleSpeedDegPerSec: Float = 75f,
    val settleTrigger3DDeg: Float = 26f,
    val peakExcursionTriggerDeg: Float = 34f,
    val faceUpFlatZRatio: Float = 0.88f,
    val faceDownFlatZRatio: Float = -0.88f,
    val bedPostureZRatio: Float = -0.35f,
    val pitchNudge: PitchNudgeConfig = PitchNudgeConfig()
)

/**
 * Physics-based 3D posture & motion-settlement tracker.
 *
 * Solves four real-world usage problems:
 * 1. Mid-motion misfires: waits until active rotation finishes before firing [MotionEvent.Settled].
 * 2. Upright handheld stalls: tolerates natural one-hand micro-sway (~15–22°/s) with a fast 35ms
 *    filter and bounded max-hold cap so lifting the phone upright triggers crisply without hanging.
 * 3. Flat-desk & overhead horizontal spins: fuses both 3D quaternion deltas (with automatic upgrade
 *    when the rotation vector finishes warming up) AND direct hardware gyroscope yaw integration
 *    projected onto the gravity axis (with deadband so stationary bias never drifts).
 * 4. Stuck stillness: stays 100% quiet (0 camera wakes) when the user lies or leaves the phone still.
 */
class MotionSettlementTracker(
    private val configProvider: () -> SettlementConfig = { SettlementConfig() }
) {
    private data class SmoothedPose(
        val ugx: Float,
        val ugy: Float,
        val ugz: Float,
        val qx: Float,
        val qy: Float,
        val qz: Float,
        val qw: Float,
        val hasQuaternion: Boolean
    ) {
        // Pitch is only reported at settlement, never needed while filtering live samples.
        val pitchDeg: Float get() = (asin(ugz.toDouble()) * 180.0 / PI).toFloat()
    }

    private var smoothedPose: SmoothedPose? = null
    private var prevTimestampMs: Long = 0L

    private var anchorPose: SmoothedPose? = null
    private var anchorGravityBucket: ScreenOrientation? = null

    private var quietStartPose: SmoothedPose? = null
    private var quietStartMs: Long = 0L
    private var quietMaxSpeedDegPerSec: Float = 0f

    private var integratedYawDeg: Float = 0f
    private var quietIntegratedYawDeg: Float = 0f

    private var inMotionEpisode: Boolean = false
    private var motionEpisodeStartMs: Long = 0L
    private var peakExcursionDeg: Float = 0f
    private var settledEmittedForCurrentRest: Boolean = false

    private val pitchNudgeDetector = PitchNudgeDetector()

    // Remember the latest settled pose so acknowledgeAnchor() locks onto the exact pose that was probed
    private var latestSmoothedPose: SmoothedPose? = null
    private var latestGravityBucket: ScreenOrientation? = null

    @Volatile
    var lastObservedDelta3DDeg: Float = 0f
        private set

    @Volatile
    var lastObservedYawDeg: Float = 0f
        private set

    @Volatile
    var lastObservedIsFlat: Boolean = false
        private set

    val currentProposedOrientation: ScreenOrientation?
        get() = latestGravityBucket

    fun reset() {
        smoothedPose = null
        prevTimestampMs = 0L
        anchorPose = null
        anchorGravityBucket = null
        quietStartPose = null
        quietStartMs = 0L
        quietMaxSpeedDegPerSec = 0f
        integratedYawDeg = 0f
        quietIntegratedYawDeg = 0f
        inMotionEpisode = false
        motionEpisodeStartMs = 0L
        peakExcursionDeg = 0f
        settledEmittedForCurrentRest = false
        pitchNudgeDetector.reset()
        latestSmoothedPose = null
        latestGravityBucket = null
        lastObservedDelta3DDeg = 0f
        lastObservedYawDeg = 0f
        lastObservedIsFlat = false
    }

    /**
     * Marks the device's current posture as the verified reference anchor after a probe runs,
     * preventing repeated probes while still.
     */
    fun acknowledgeAnchor() {
        val current = latestSmoothedPose ?: return
        anchorPose = current
        anchorGravityBucket = latestGravityBucket
        peakExcursionDeg = 0f
        integratedYawDeg = 0f
        quietIntegratedYawDeg = 0f
        quietMaxSpeedDegPerSec = 0f
        lastObservedYawDeg = 0f
        if (!inMotionEpisode) {
            quietStartPose = current
            settledEmittedForCurrentRest = true
        }
    }

    fun onSample(
        sample: PoseSample,
        currentOrientation: ScreenOrientation,
        allowReversePortrait: Boolean,
        gravitySwitchThresholdDeg: Float
    ): MotionEvent? {
        val gravityReading = CoordinateMapper.computeGravityOrientation(
            gx = sample.gx,
            gy = sample.gy,
            gz = sample.gz,
            currentOrientation = currentOrientation,
            allowReversePortrait = allowReversePortrait,
            switchThresholdDeg = gravitySwitchThresholdDeg
        )
        return onSample(sample, gravityReading)
    }

    /** The sensor monitor has already computed this sample's reading for early tilt pre-lock. */
    internal fun onSample(sample: PoseSample, gravityReading: GravityReading): MotionEvent? {
        val prev = smoothedPose
        // Do not let invalid samples poison the filter or overwrite the anchor's gravity bucket.
        if (prev != null && sample.timestampMs <= prevTimestampMs) return null
        val rawNorm = normalizeSample(sample) ?: return null
        val cfg = configProvider()
        val currentBucket = gravityReading.proposedOrientation
        latestGravityBucket = currentBucket

        if (prev == null) {
            smoothedPose = rawNorm
            latestSmoothedPose = rawNorm
            prevTimestampMs = sample.timestampMs
            anchorPose = rawNorm
            anchorGravityBucket = currentBucket
            quietStartPose = rawNorm
            quietStartMs = sample.timestampMs
            quietMaxSpeedDegPerSec = 0f
            integratedYawDeg = 0f
            quietIntegratedYawDeg = 0f
            inMotionEpisode = false
            motionEpisodeStartMs = 0L
            peakExcursionDeg = 0f
            settledEmittedForCurrentRest = false
            lastObservedIsFlat = abs(rawNorm.ugz) >= cfg.faceUpFlatZRatio
            return null
        }

        val dtMs = sample.timestampMs - prevTimestampMs
        prevTimestampMs = sample.timestampMs

        val next = smoothPose(prev, rawNorm, dtMs)
        smoothedPose = next
        latestSmoothedPose = next
        lastObservedIsFlat = abs(next.ugz) >= cfg.faceUpFlatZRatio

        // Critical fix: if the rotation-vector quaternion sensor finished warming up AFTER the
        // initial gravity-only anchor was created, immediately upgrade anchor & quietStart so
        // flat-desk quaternion rotations are never permanently stuck comparing gravity-only (0°)!
        var anchor = anchorPose ?: next.also {
            anchorPose = it
            anchorGravityBucket = currentBucket
        }
        var qStart = quietStartPose ?: next.also {
            quietStartPose = it
            quietStartMs = sample.timestampMs
        }
        if (!anchor.hasQuaternion && next.hasQuaternion) {
            // Preserve gravity/pitch displacement accumulated while the quaternion warmed up.
            anchor = anchor.copy(qx = next.qx, qy = next.qy, qz = next.qz, qw = next.qw, hasQuaternion = true)
            anchorPose = anchor
        }
        if (!qStart.hasQuaternion && next.hasQuaternion) {
            qStart = next
            quietStartPose = next
            quietStartMs = sample.timestampMs
        }

        val dtSec = (dtMs.coerceAtLeast(1L)) / 1000f

        // Direct hardware gyroscope:
        // 1) Deliberate "把手机顶一下" pitch-axis nod detection (fires immediately across ALL tiers)
        // 2) Horizontal-plane yaw integration around Earth's vertical axis (flat-desk & overhead spins)
        var gyroSpeedDegPerSec = 0f
        if (sample.hasGyroscope && dtSec <= MAX_GYRO_INTEGRATION_DT_SEC) {
            val wx = sample.gyroXRadPerSec
            val wy = sample.gyroYRadPerSec
            val wz = sample.gyroZRadPerSec
            if (cfg.pitchNudge.enabled) {
                val wxDeg = (wx * RAD_TO_DEG).toFloat()
                val wyDeg = (wy * RAD_TO_DEG).toFloat()
                val wzDeg = (wz * RAD_TO_DEG).toFloat()
                val nudge = pitchNudgeDetector.onSample(
                    timestampMs = sample.timestampMs,
                    dtSec = dtSec,
                    wxDegPerSec = wxDeg,
                    wyDegPerSec = wyDeg,
                    wzDegPerSec = wzDeg,
                    ugx = next.ugx,
                    ugy = next.ugy,
                    cfg = cfg.pitchNudge
                )
                if (nudge != null) {
                    val isFaceUpFlat = next.ugz >= cfg.faceUpFlatZRatio
                    val isFaceDownFlat = next.ugz <= cfg.faceDownFlatZRatio
                    val isBedPosture = next.ugz <= cfg.bedPostureZRatio
                    inMotionEpisode = false
                    motionEpisodeStartMs = 0L
                    settledEmittedForCurrentRest = true
                    anchorPose = next
                    anchorGravityBucket = currentBucket
                    quietStartMs = sample.timestampMs
                    quietStartPose = next
                    quietMaxSpeedDegPerSec = 0f
                    peakExcursionDeg = 0f
                    integratedYawDeg = 0f
                    quietIntegratedYawDeg = 0f
                    lastObservedDelta3DDeg = 0f
                    lastObservedYawDeg = 0f
                    return MotionEvent.PitchNudge(
                        proposedGravity = currentBucket,
                        detection = nudge,
                        isFaceUpFlat = isFaceUpFlat,
                        isFaceDownFlat = isFaceDownFlat,
                        isBedPosture = isBedPosture
                    )
                }
            } else {
                pitchNudgeDetector.reset()
            }

            val gyroMagDeg = (sqrt(wx * wx + wy * wy + wz * wz) * RAD_TO_DEG).toFloat()
            if (gyroMagDeg.isFinite() && gyroMagDeg >= GYRO_YAW_DEADBAND_DEG_PER_SEC) {
                gyroSpeedDegPerSec = gyroMagDeg
            }
            val yawRateDeg = ((wx * next.ugx + wy * next.ugy + wz * next.ugz) * RAD_TO_DEG).toFloat()
            if (yawRateDeg.isFinite() && abs(yawRateDeg) >= GYRO_YAW_DEADBAND_DEG_PER_SEC) {
                val stepYawDeg = yawRateDeg * dtSec
                integratedYawDeg += stepYawDeg
                quietIntegratedYawDeg += stepYawDeg
            }
        } else {
            // A lost gyro stream cannot complete a gesture that began before the gap.
            pitchNudgeDetector.reset()
        }

        val poseStepAngleDeg = angularDistance3DDeg(prev, next)
        val poseSpeedDegPerSec = poseStepAngleDeg / dtSec
        val poseDeltaFromAnchor = if (anchor === prev) poseStepAngleDeg else angularDistance3DDeg(anchor, next)
        val poseRawDeltaFromAnchor = angularDistance3DDeg(anchor, rawNorm)
        val poseDriftFromQuietStart = when {
            qStart === anchor -> poseDeltaFromAnchor
            qStart === prev -> poseStepAngleDeg
            else -> angularDistance3DDeg(qStart, next)
        }

        val speedDegPerSec = max(poseSpeedDegPerSec, gyroSpeedDegPerSec)
        val deltaFromAnchor = max(poseDeltaFromAnchor, abs(integratedYawDeg))
        val rawDeltaFromAnchor = max(poseRawDeltaFromAnchor, abs(integratedYawDeg))
        val driftFromQuietStart = max(poseDriftFromQuietStart, abs(quietIntegratedYawDeg))
        val bucketChanged = currentBucket != null && currentBucket != anchorGravityBucket

        lastObservedDelta3DDeg = deltaFromAnchor
        lastObservedYawDeg = integratedYawDeg

        // Track maximum instantaneous speed observed during the current quiet span so only genuine
        // ultra-slow stationary MEMS gyro bias (<2.5°/s throughout) is absorbed, never a real turn!
        quietMaxSpeedDegPerSec = max(quietMaxSpeedDegPerSec, speedDegPerSec)

        val quietElapsedSoFarMs = (sample.timestampMs - quietStartMs).coerceAtLeast(0L)
        val isSlowGyroBiasDrift = !inMotionEpisode &&
            !bucketChanged &&
            abs(quietIntegratedYawDeg) < 1.0f &&
            quietMaxSpeedDegPerSec < GYRO_DRIFT_MAX_AVG_RATE_DEG_PER_SEC &&
            driftFromQuietStart >= cfg.quietDriftThresholdDeg &&
            quietElapsedSoFarMs >= GYRO_DRIFT_MIN_WINDOW_MS &&
            (driftFromQuietStart / (quietElapsedSoFarMs / 1000f)) < GYRO_DRIFT_MAX_AVG_RATE_DEG_PER_SEC

        if (isSlowGyroBiasDrift) {
            quietStartMs = sample.timestampMs
            quietStartPose = next
            quietMaxSpeedDegPerSec = 0f
            quietIntegratedYawDeg = 0f
            if (settledEmittedForCurrentRest || peakExcursionDeg < cfg.motionEpisodeStartDeg) {
                anchorPose = next
                anchorGravityBucket = currentBucket
                peakExcursionDeg = 0f
                integratedYawDeg = 0f
                lastObservedYawDeg = 0f
            }
            return null
        }

        peakExcursionDeg = max(peakExcursionDeg, max(deltaFromAnchor, rawDeltaFromAnchor))

        val isMovingNow = speedDegPerSec >= cfg.movingSpeedThresholdDegPerSec ||
            driftFromQuietStart >= cfg.quietDriftThresholdDeg

        // Anti-starvation cap: if user holds phone upright in one hand / walking so slight sway keeps
        // nudging the quiet window, settle cleanly once maxMotionHoldMs elapses and active spin subsides.
        val holdCapExceeded = inMotionEpisode &&
            !settledEmittedForCurrentRest &&
            (sample.timestampMs - motionEpisodeStartMs) >= cfg.maxMotionHoldMs &&
            speedDegPerSec < cfg.maxHoldSettleSpeedDegPerSec &&
            (deltaFromAnchor >= cfg.settleTrigger3DDeg || bucketChanged)

        if (isMovingNow && !holdCapExceeded) {
            quietStartMs = sample.timestampMs
            quietStartPose = next
            quietMaxSpeedDegPerSec = 0f
            quietIntegratedYawDeg = 0f
            settledEmittedForCurrentRest = false

            val significantMotion = inMotionEpisode ||
                peakExcursionDeg >= cfg.motionEpisodeStartDeg ||
                bucketChanged

            if (significantMotion) {
                if (!inMotionEpisode) {
                    motionEpisodeStartMs = sample.timestampMs
                }
                inMotionEpisode = true
                return MotionEvent.Moving(
                    proposedGravity = currentBucket,
                    speedDegPerSec = speedDegPerSec,
                    peakExcursionDeg = peakExcursionDeg
                )
            }
            return null
        }

        if (settledEmittedForCurrentRest) {
            return null
        }

        val quietElapsedMs = sample.timestampMs - quietStartMs
        if (!holdCapExceeded && quietElapsedMs < cfg.stillnessWindowMs) {
            return null
        }

        val hasActionableShift = inMotionEpisode ||
            deltaFromAnchor >= cfg.settleTrigger3DDeg ||
            peakExcursionDeg >= cfg.peakExcursionTriggerDeg ||
            bucketChanged

        if (!hasActionableShift) {
            return null
        }

        val isFaceUpFlat = next.ugz >= cfg.faceUpFlatZRatio
        val isFaceDownFlat = next.ugz <= cfg.faceDownFlatZRatio
        val isBedPosture = next.ugz <= cfg.bedPostureZRatio
        val pitchDeltaDeg = abs(next.pitchDeg - anchor.pitchDeg)

        val event = MotionEvent.Settled(
            proposedGravity = currentBucket,
            delta3DDeg = deltaFromAnchor,
            peakExcursionDeg = peakExcursionDeg,
            pitchDeltaDeg = pitchDeltaDeg,
            gravityBucketChanged = bucketChanged,
            isFaceUpFlat = isFaceUpFlat,
            isFaceDownFlat = isFaceDownFlat,
            isBedPosture = isBedPosture
        )

        inMotionEpisode = false
        motionEpisodeStartMs = 0L
        settledEmittedForCurrentRest = true
        quietStartMs = sample.timestampMs
        quietStartPose = next
        quietMaxSpeedDegPerSec = 0f
        quietIntegratedYawDeg = 0f
        if (isFaceUpFlat &&
            (deltaFromAnchor >= cfg.settleTrigger3DDeg || peakExcursionDeg >= cfg.peakExcursionTriggerDeg)
        ) {
            anchorPose = next
            anchorGravityBucket = currentBucket
            peakExcursionDeg = 0f
            integratedYawDeg = 0f
            lastObservedYawDeg = 0f
        } else if (deltaFromAnchor < cfg.settleTrigger3DDeg &&
            peakExcursionDeg < cfg.peakExcursionTriggerDeg &&
            !bucketChanged
        ) {
            peakExcursionDeg = deltaFromAnchor
        }

        return event
    }

    private fun normalizeSample(sample: PoseSample): SmoothedPose? {
        val gMag = sqrt(sample.gx * sample.gx + sample.gy * sample.gy + sample.gz * sample.gz)
        if (!gMag.isFinite() || gMag < 1e-3f) return null
        val ugx = sample.gx / gMag
        val ugy = sample.gy / gMag
        val ugz = (sample.gz / gMag).coerceIn(-1f, 1f)

        var qx = 0f
        var qy = 0f
        var qz = 0f
        var qw = 1f
        var hasQ = false
        if (sample.hasQuaternion) {
            val qMag = sqrt(
                sample.qx * sample.qx +
                    sample.qy * sample.qy +
                    sample.qz * sample.qz +
                    sample.qw * sample.qw
            )
            if (qMag.isFinite() && qMag > 1e-4f) {
                qx = sample.qx / qMag
                qy = sample.qy / qMag
                qz = sample.qz / qMag
                qw = sample.qw / qMag
                hasQ = true
            }
        }

        return SmoothedPose(
            ugx = ugx,
            ugy = ugy,
            ugz = ugz,
            qx = qx,
            qy = qy,
            qz = qz,
            qw = qw,
            hasQuaternion = hasQ
        )
    }

    private fun smoothPose(prev: SmoothedPose, raw: SmoothedPose, dtMs: Long): SmoothedPose {
        // Fast ~35ms low-pass filter: rejects micro-vibration without lagging behind upright stops
        val alpha = (dtMs.toFloat() / (dtMs.toFloat() + 35f)).coerceIn(0.35f, 0.90f)
        val inv = 1f - alpha

        val gx = inv * prev.ugx + alpha * raw.ugx
        val gy = inv * prev.ugy + alpha * raw.ugy
        val gz = inv * prev.ugz + alpha * raw.ugz
        val gMag = sqrt(gx * gx + gy * gy + gz * gz).coerceAtLeast(1e-4f)
        val ugx = gx / gMag
        val ugy = gy / gMag
        val ugz = (gz / gMag).coerceIn(-1f, 1f)

        var qx = raw.qx
        var qy = raw.qy
        var qz = raw.qz
        var qw = raw.qw
        val hasQ = raw.hasQuaternion
        if (hasQ && prev.hasQuaternion) {
            // Ensure shortest-arc quaternion blending
            val dot = prev.qx * raw.qx + prev.qy * raw.qy + prev.qz * raw.qz + prev.qw * raw.qw
            val sign = if (dot < 0f) -1f else 1f
            val bx = inv * prev.qx + alpha * (raw.qx * sign)
            val by = inv * prev.qy + alpha * (raw.qy * sign)
            val bz = inv * prev.qz + alpha * (raw.qz * sign)
            val bw = inv * prev.qw + alpha * (raw.qw * sign)
            val qMag = sqrt(bx * bx + by * by + bz * bz + bw * bw).coerceAtLeast(1e-4f)
            qx = bx / qMag
            qy = by / qMag
            qz = bz / qMag
            qw = bw / qMag
        }

        return SmoothedPose(
            ugx = ugx,
            ugy = ugy,
            ugz = ugz,
            qx = qx,
            qy = qy,
            qz = qz,
            qw = qw,
            hasQuaternion = hasQ
        )
    }

    private fun angularDistance3DDeg(a: SmoothedPose, b: SmoothedPose): Float {
        // Rotation cannot be smaller than the change of gravity direction. A delayed or frozen
        // virtual rotation vector must not suppress a physical tilt. Compare cosines before acos.
        var cosAngle = a.ugx * b.ugx + a.ugy * b.ugy + a.ugz * b.ugz
        if (a.hasQuaternion && b.hasQuaternion) {
            val dot = a.qx * b.qx + a.qy * b.qy + a.qz * b.qz + a.qw * b.qw
            cosAngle = minOf(cosAngle, 2f * dot * dot - 1f)
        }
        return (acos(cosAngle.coerceIn(-1f, 1f).toDouble()) * RAD_TO_DEG).toFloat()
    }

    companion object {
        private const val RAD_TO_DEG = 180.0 / PI
        private const val GYRO_YAW_DEADBAND_DEG_PER_SEC = 4.5f
        private const val MAX_GYRO_INTEGRATION_DT_SEC = 0.5f
        private const val GYRO_DRIFT_MIN_WINDOW_MS = 4_000L
        private const val GYRO_DRIFT_MAX_AVG_RATE_DEG_PER_SEC = 2.5f
    }
}
