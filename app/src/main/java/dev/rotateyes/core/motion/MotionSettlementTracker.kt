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
        val isBedPosture: Boolean,
        val wasFaceUpFlat: Boolean = false,
        val wasBedPosture: Boolean = false,
        val yawDeltaDeg: Float = 0f,
        val isHighPitch: Boolean = false,
        val isOverheadBed: Boolean = false,
        val wasOverheadBed: Boolean = false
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
    val maxMotionHoldMs: Long = 1600L,
    val maxHoldSettleSpeedDegPerSec: Float = 75f,
    val settleTrigger3DDeg: Float = 26f,
    val peakExcursionTriggerDeg: Float = 34f,
    val faceUpFlatZRatio: Float = 0.88f,
    val faceDownFlatZRatio: Float = -0.88f,
    val bedPostureZRatio: Float = -0.35f,
    val overheadBedZRatio: Float = -0.75f,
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
 *    projected onto the gravity axis (active only at high pitch / flat where gravity loses azimuth,
 *    eliminating non-flat compass-yaw and typing-vibration ratcheting).
 * 4. Stuck stillness: stays 100% quiet (0 camera wakes) when the user lies or leaves the phone still.
 */
class MotionSettlementTracker(
    private val configProvider: () -> SettlementConfig = { SettlementConfig() }
) {
    private class PoseSlot(
        var ugx: Float = 0f,
        var ugy: Float = 1f,
        var ugz: Float = 0f,
        var qx: Float = 0f,
        var qy: Float = 0f,
        var qz: Float = 0f,
        var qw: Float = 1f,
        var hasQuaternion: Boolean = false
    ) {
        // Pitch is only reported at settlement, never needed while filtering live samples.
        val pitchDeg: Float get() = (asin(ugz.toDouble()) * 180.0 / PI).toFloat()

        fun copyFrom(other: PoseSlot) {
            ugx = other.ugx
            ugy = other.ugy
            ugz = other.ugz
            qx = other.qx
            qy = other.qy
            qz = other.qz
            qw = other.qw
            hasQuaternion = other.hasQuaternion
        }

        fun copyQuatFrom(other: PoseSlot) {
            qx = other.qx
            qy = other.qy
            qz = other.qz
            qw = other.qw
            hasQuaternion = other.hasQuaternion
        }
    }

    private val prevPose = PoseSlot()
    private val currPose = PoseSlot()
    private val rawPose = PoseSlot()
    private val anchorPose = PoseSlot()
    private val quietStartPose = PoseSlot()
    private var hasSmoothedPose: Boolean = false
    private var hasAnchorPose: Boolean = false
    private var hasQuietStartPose: Boolean = false
    private var prevTimestampMs: Long = 0L

    private var anchorGravityBucket: ScreenOrientation? = null
    private var quietStartMs: Long = 0L
    private var quietMaxSpeedDegPerSec: Float = 0f

    private var integratedYawDeg: Float = 0f
    private var quietIntegratedYawDeg: Float = 0f

    private var inMotionEpisode: Boolean = false
    private var motionEpisodeStartMs: Long = 0L
    private var peakExcursionDeg: Float = 0f
    private var settledEmittedForCurrentRest: Boolean = false
    private var latchedFaceUpFlat: Boolean = false
    private var latchedFaceDownFlat: Boolean = false
    private var latchedBedPosture: Boolean = false
    private var latchedOverheadBed: Boolean = false
    private var anchorWasFaceUpFlat: Boolean = false
    private var anchorWasBedPosture: Boolean = false
    private var anchorWasOverheadBed: Boolean = false

    private val pitchNudgeDetector = PitchNudgeDetector()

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

    private fun updatePostureLatches(ugz: Float, cfg: SettlementConfig) {
        val flatExitMargin = FLAT_Z_HYSTERESIS_MARGIN
        val bedExitMargin = BED_Z_HYSTERESIS_MARGIN
        val overheadExitMargin = OVERHEAD_Z_HYSTERESIS_MARGIN
        latchedFaceUpFlat = if (latchedFaceUpFlat) {
            ugz > cfg.faceUpFlatZRatio - flatExitMargin
        } else {
            ugz >= cfg.faceUpFlatZRatio
        }
        latchedFaceDownFlat = if (latchedFaceDownFlat) {
            ugz < cfg.faceDownFlatZRatio + flatExitMargin
        } else {
            ugz <= cfg.faceDownFlatZRatio
        }
        latchedBedPosture = if (latchedBedPosture) {
            ugz < cfg.bedPostureZRatio + bedExitMargin
        } else {
            ugz <= cfg.bedPostureZRatio
        }
        latchedOverheadBed = if (latchedOverheadBed) {
            ugz < cfg.overheadBedZRatio + overheadExitMargin
        } else {
            ugz <= cfg.overheadBedZRatio
        }
    }

    fun reset() {
        hasSmoothedPose = false
        hasAnchorPose = false
        hasQuietStartPose = false
        prevTimestampMs = 0L
        anchorGravityBucket = null
        quietStartMs = 0L
        quietMaxSpeedDegPerSec = 0f
        integratedYawDeg = 0f
        quietIntegratedYawDeg = 0f
        inMotionEpisode = false
        motionEpisodeStartMs = 0L
        peakExcursionDeg = 0f
        settledEmittedForCurrentRest = false
        latchedFaceUpFlat = false
        latchedFaceDownFlat = false
        latchedBedPosture = false
        latchedOverheadBed = false
        anchorWasFaceUpFlat = false
        anchorWasBedPosture = false
        anchorWasOverheadBed = false
        pitchNudgeDetector.reset()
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
        if (!hasSmoothedPose) return
        anchorPose.copyFrom(currPose)
        hasAnchorPose = true
        anchorGravityBucket = latestGravityBucket
        anchorWasFaceUpFlat = latchedFaceUpFlat
        anchorWasBedPosture = latchedBedPosture
        anchorWasOverheadBed = latchedOverheadBed
        peakExcursionDeg = 0f
        integratedYawDeg = 0f
        quietIntegratedYawDeg = 0f
        quietMaxSpeedDegPerSec = 0f
        lastObservedYawDeg = 0f
        if (!inMotionEpisode) {
            quietStartPose.copyFrom(currPose)
            hasQuietStartPose = true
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
    internal fun onSample(sample: PoseSample, gravityReading: GravityReading): MotionEvent? = onRawSample(
        timestampMs = sample.timestampMs,
        gx = sample.gx,
        gy = sample.gy,
        gz = sample.gz,
        qx = sample.qx,
        qy = sample.qy,
        qz = sample.qz,
        qw = sample.qw,
        hasQuaternion = sample.hasQuaternion,
        gyroXRadPerSec = sample.gyroXRadPerSec,
        gyroYRadPerSec = sample.gyroYRadPerSec,
        gyroZRadPerSec = sample.gyroZRadPerSec,
        hasGyroscope = sample.hasGyroscope,
        proposedOrientation = gravityReading.proposedOrientation
    )

    /** An actual hub outage must not join two unrelated wrist movements. */
    internal fun onGyroGap() = pitchNudgeDetector.resetImpulse()

    /**
     * Clears quaternion references when the Sensor Hub powers down the gyroscope in L1 sleep.
     * Preserves gravity vectors, buckets, and posture latches so waking back to L2 cleanly adopts
     * the new arbitrary GAME_ROTATION_VECTOR yaw frame without a false 0°–180° jump.
     */
    internal fun clearQuaternionReference() {
        anchorPose.hasQuaternion = false
        quietStartPose.hasQuaternion = false
        currPose.hasQuaternion = false
        prevPose.hasQuaternion = false
    }

    /**
     * True only when the device has rested steadily in a non-flat posture with no pending shift,
     * active gesture, or un-emitted gravity bucket change — safe to power down the MEMS gyroscope.
     */
    internal fun isReadyForSensorSleep(nowSampleMs: Long, minQuietMs: Long): Boolean {
        if (!hasSmoothedPose || !hasAnchorPose || !hasQuietStartPose) return false
        if (inMotionEpisode || lastObservedIsFlat || pitchNudgeDetector.isTrackingActive()) return false
        if ((nowSampleMs - quietStartMs) < minQuietMs) return false
        if (!settledEmittedForCurrentRest) {
            val cfg = configProvider()
            if (lastObservedDelta3DDeg >= cfg.settleTrigger3DDeg) return false
            if (peakExcursionDeg >= cfg.peakExcursionTriggerDeg) return false
            if (latestGravityBucket != null && latestGravityBucket != anchorGravityBucket) return false
        }
        return true
    }

    /** Zero-allocation primitive hot path driven by [dev.rotateyes.sensor.GravityMonitor]. */
    internal fun onRawSample(
        timestampMs: Long,
        gx: Float,
        gy: Float,
        gz: Float,
        qx: Float,
        qy: Float,
        qz: Float,
        qw: Float,
        hasQuaternion: Boolean,
        gyroXRadPerSec: Float,
        gyroYRadPerSec: Float,
        gyroZRadPerSec: Float,
        hasGyroscope: Boolean,
        proposedOrientation: ScreenOrientation?,
        peakGyroXRadPerSec: Float = gyroXRadPerSec,
        peakGyroYRadPerSec: Float = gyroYRadPerSec,
        peakGyroZRadPerSec: Float = gyroZRadPerSec,
        freshGyroWindow: Boolean = true,
        stoppedAtWindowEnd: Boolean = false
    ): MotionEvent? {
        // Do not let invalid samples poison the filter or overwrite the anchor's gravity bucket.
        if (hasSmoothedPose && timestampMs <= prevTimestampMs) return null
        if (!normalizeIntoRaw(gx, gy, gz, qx, qy, qz, qw, hasQuaternion)) return null
        val cfg = configProvider()
        val currentBucket = proposedOrientation
        latestGravityBucket = currentBucket

        if (!hasSmoothedPose) {
            currPose.copyFrom(rawPose)
            hasSmoothedPose = true
            prevTimestampMs = timestampMs
            anchorPose.copyFrom(rawPose)
            hasAnchorPose = true
            anchorGravityBucket = currentBucket
            quietStartPose.copyFrom(rawPose)
            hasQuietStartPose = true
            quietStartMs = timestampMs
            quietMaxSpeedDegPerSec = 0f
            integratedYawDeg = 0f
            quietIntegratedYawDeg = 0f
            inMotionEpisode = false
            motionEpisodeStartMs = 0L
            peakExcursionDeg = 0f
            settledEmittedForCurrentRest = false
            latchedFaceUpFlat = rawPose.ugz >= cfg.faceUpFlatZRatio
            latchedFaceDownFlat = rawPose.ugz <= cfg.faceDownFlatZRatio
            latchedBedPosture = rawPose.ugz <= cfg.bedPostureZRatio
            latchedOverheadBed = rawPose.ugz <= cfg.overheadBedZRatio
            anchorWasFaceUpFlat = latchedFaceUpFlat
            anchorWasBedPosture = latchedBedPosture
            anchorWasOverheadBed = latchedOverheadBed
            lastObservedIsFlat = latchedFaceUpFlat || latchedFaceDownFlat
            return null
        }

        val dtMs = timestampMs - prevTimestampMs
        prevTimestampMs = timestampMs

        prevPose.copyFrom(currPose)
        smoothIntoCurr(prevPose, rawPose, dtMs)
        updatePostureLatches(currPose.ugz, cfg)
        lastObservedIsFlat = latchedFaceUpFlat || latchedFaceDownFlat

        // Critical fix: if the rotation-vector quaternion sensor finished warming up AFTER the
        // initial gravity-only anchor was created, immediately upgrade anchor & quietStart so
        // flat-desk quaternion rotations are never permanently stuck comparing gravity-only (0°)!
        if (!hasAnchorPose) {
            anchorPose.copyFrom(currPose)
            hasAnchorPose = true
            anchorGravityBucket = currentBucket
            anchorWasFaceUpFlat = latchedFaceUpFlat
            anchorWasBedPosture = latchedBedPosture
            anchorWasOverheadBed = latchedOverheadBed
        }
        if (!hasQuietStartPose) {
            quietStartPose.copyFrom(currPose)
            hasQuietStartPose = true
            quietStartMs = timestampMs
        }
        if (!anchorPose.hasQuaternion && currPose.hasQuaternion) {
            // Preserve gravity/pitch displacement accumulated while the quaternion warmed up.
            anchorPose.copyQuatFrom(currPose)
        }
        if (!quietStartPose.hasQuaternion && currPose.hasQuaternion) {
            quietStartPose.copyFrom(currPose)
            quietStartMs = timestampMs
        }

        val dtSec = (dtMs.coerceAtLeast(1L)) / 1000f
        val isHighPitch = abs(currPose.ugz) >= HIGH_PITCH_Z_RATIO
        val yawTrackingActive = isHighPitch || latchedFaceUpFlat || latchedFaceDownFlat || latchedOverheadBed

        // Direct hardware gyroscope:
        // 1) Deliberate "把手机顶一下" pitch-axis nod detection (fires immediately across ALL tiers)
        // 2) Horizontal-plane yaw integration around Earth's vertical axis ONLY at flat/high-pitch
        //    where gravity loses azimuth — never while holding upright/reclined, eliminating
        //    compass-yaw swivel-chair triggers and asymmetric-deadband typing yaw ratcheting!
        var gyroSpeedDegPerSec = 0f
        if (hasGyroscope && freshGyroWindow && dtSec <= MAX_GYRO_INTEGRATION_DT_SEC) {
            val wx = gyroXRadPerSec
            val wy = gyroYRadPerSec
            val wz = gyroZRadPerSec
            val pwx = peakGyroXRadPerSec
            val pwy = peakGyroYRadPerSec
            val pwz = peakGyroZRadPerSec
            if (cfg.pitchNudge.enabled) {
                val wxDeg = (wx * RAD_TO_DEG).toFloat()
                val wyDeg = (wy * RAD_TO_DEG).toFloat()
                val wzDeg = (wz * RAD_TO_DEG).toFloat()
                val peakWxDeg = (pwx * RAD_TO_DEG).toFloat()
                val peakWyDeg = (pwy * RAD_TO_DEG).toFloat()
                val peakWzDeg = (pwz * RAD_TO_DEG).toFloat()
                val nudge = pitchNudgeDetector.onSample(
                    timestampMs = timestampMs,
                    dtSec = dtSec,
                    wxDegPerSec = wxDeg,
                    wyDegPerSec = wyDeg,
                    wzDegPerSec = wzDeg,
                    ugx = currPose.ugx,
                    ugy = currPose.ugy,
                    cfg = cfg.pitchNudge,
                    peakWxDegPerSec = peakWxDeg,
                    peakWyDegPerSec = peakWyDeg,
                    peakWzDegPerSec = peakWzDeg,
                    stoppedAtWindowEnd = stoppedAtWindowEnd
                )
                if (nudge != null) {
                    val isFaceUpFlat = latchedFaceUpFlat
                    val isFaceDownFlat = latchedFaceDownFlat
                    val isBedPosture = latchedBedPosture
                    val isOverheadBed = latchedOverheadBed
                    inMotionEpisode = false
                    motionEpisodeStartMs = 0L
                    settledEmittedForCurrentRest = true
                    anchorPose.copyFrom(currPose)
                    hasAnchorPose = true
                    anchorGravityBucket = currentBucket
                    anchorWasFaceUpFlat = isFaceUpFlat
                    anchorWasBedPosture = isBedPosture
                    anchorWasOverheadBed = isOverheadBed
                    quietStartMs = timestampMs
                    quietStartPose.copyFrom(currPose)
                    hasQuietStartPose = true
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

            // Use integrated window-average angular velocity for motion settlement (resists brief
            // screen-tap vibration spikes) while PitchNudgeDetector above keeps true peak components.
            val gyroMagDeg = (sqrt(wx * wx + wy * wy + wz * wz) * RAD_TO_DEG).toFloat()
            if (gyroMagDeg.isFinite() && gyroMagDeg >= GYRO_YAW_DEADBAND_DEG_PER_SEC) {
                gyroSpeedDegPerSec = gyroMagDeg
            }
            if (yawTrackingActive) {
                val yawRateDeg = ((wx * currPose.ugx + wy * currPose.ugy + wz * currPose.ugz) * RAD_TO_DEG).toFloat()
                if (gyroSpeedDegPerSec >= GYRO_YAW_DEADBAND_DEG_PER_SEC &&
                    yawRateDeg.isFinite() &&
                    abs(yawRateDeg) >= GYRO_YAW_DEADBAND_DEG_PER_SEC
                ) {
                    val stepYawDeg = yawRateDeg * dtSec
                    integratedYawDeg += stepYawDeg
                    quietIntegratedYawDeg += stepYawDeg
                }
            } else {
                integratedYawDeg = 0f
                quietIntegratedYawDeg = 0f
            }
        } else if (!hasGyroscope || !cfg.pitchNudge.enabled || dtSec > MAX_GYRO_INTEGRATION_DT_SEC) {
            // Preserve a partial impulse only for a fresh stream with no delivery in
            // this gravity window. Never invent a calm sample, or reuse its angle.
            pitchNudgeDetector.resetImpulse()
            if (!yawTrackingActive) {
                integratedYawDeg = 0f
                quietIntegratedYawDeg = 0f
            }
        }

        // Compare the original clamped Float cosines before converting.
        // Equal cosines give identical angles, including at rest.
        val stepCos = distanceCosine(prevPose, currPose)
        val stepAngle = angleDegrees(stepCos)
        val speedDegPerSec = max(stepAngle / dtSec, gyroSpeedDegPerSec)
        val anchorCos = distanceCosine(anchorPose, currPose)
        val anchorAngle = if (anchorCos == stepCos) stepAngle else angleDegrees(anchorCos)
        val deltaFromAnchor = max(anchorAngle, abs(integratedYawDeg))
        val minPhysicalForBucket = if (isHighPitch) {
            BUCKET_CHANGE_HIGH_PITCH_MIN_PHYSICAL_DEG
        } else {
            BUCKET_CHANGE_MIN_PHYSICAL_DEG
        }
        val rawBucketChanged = currentBucket != null && currentBucket != anchorGravityBucket
        val bucketChanged = if (rawBucketChanged &&
            deltaFromAnchor < minPhysicalForBucket &&
            peakExcursionDeg < minPhysicalForBucket
        ) {
            // A bucket flip with minimal physical rotation is a software hysteresis or high-pitch
            // 1/cos(theta) amplification artifact. Re-sync silently so it never wakes the camera.
            anchorGravityBucket = currentBucket
            false
        } else {
            rawBucketChanged
        }

        lastObservedDelta3DDeg = deltaFromAnchor
        lastObservedYawDeg = integratedYawDeg

        // Track maximum instantaneous speed observed during the current quiet span so genuine
        // stationary MEMS gyro bias is absorbed without being disabled by mild screen-tap jitter.
        quietMaxSpeedDegPerSec = max(quietMaxSpeedDegPerSec, speedDegPerSec)

        val movingBySpeed = speedDegPerSec >= cfg.movingSpeedThresholdDegPerSec
        // Only the movement and bias checks need drift. Skip it when speed
        // already decides both, even if the hold cap subsequently forces a settle.
        val driftFromQuietStart = if (movingBySpeed && quietMaxSpeedDegPerSec >= GYRO_DRIFT_MAX_PEAK_SPEED_DEG_PER_SEC) {
            0f
        } else {
            val quietCos = distanceCosine(quietStartPose, currPose)
            val quietAngle = when (quietCos) {
                stepCos -> stepAngle
                anchorCos -> anchorAngle
                else -> angleDegrees(quietCos)
            }
            max(quietAngle, abs(quietIntegratedYawDeg))
        }
        val quietElapsedSoFarMs = (timestampMs - quietStartMs).coerceAtLeast(0L)
        // Only treat ultra-slow quaternion drift as MEMS gyro bias when physical gravity barely moved
        // (< 2.5°); real slow tilting of the phone must never be silently erased.
        val gravQuietCos = (quietStartPose.ugx * currPose.ugx +
            quietStartPose.ugy * currPose.ugy +
            quietStartPose.ugz * currPose.ugz).coerceIn(-1f, 1f)
        val gravDriftDeg = angleDegrees(gravQuietCos)
        val isSlowGyroBiasDrift = !inMotionEpisode &&
            !bucketChanged &&
            gravDriftDeg < GYRO_DRIFT_MAX_GRAVITY_DEG &&
            abs(quietIntegratedYawDeg) < 1.0f &&
            quietMaxSpeedDegPerSec < GYRO_DRIFT_MAX_PEAK_SPEED_DEG_PER_SEC &&
            driftFromQuietStart >= cfg.quietDriftThresholdDeg &&
            quietElapsedSoFarMs >= GYRO_DRIFT_MIN_WINDOW_MS &&
            (driftFromQuietStart / (quietElapsedSoFarMs / 1000f)) < GYRO_DRIFT_MAX_AVG_RATE_DEG_PER_SEC

        if (isSlowGyroBiasDrift) {
            quietStartMs = timestampMs
            quietStartPose.copyFrom(currPose)
            quietMaxSpeedDegPerSec = 0f
            quietIntegratedYawDeg = 0f
            if (anchorAngle < cfg.motionEpisodeStartDeg &&
                (settledEmittedForCurrentRest || peakExcursionDeg < cfg.motionEpisodeStartDeg)
            ) {
                anchorPose.copyFrom(currPose)
                anchorGravityBucket = currentBucket
                anchorWasFaceUpFlat = latchedFaceUpFlat
                anchorWasBedPosture = latchedBedPosture
                anchorWasOverheadBed = latchedOverheadBed
                peakExcursionDeg = 0f
                integratedYawDeg = 0f
                lastObservedYawDeg = 0f
            }
            return null
        }

        // acos is decreasing, so a larger raw cosine cannot raise the peak.
        val rawCos = distanceCosine(anchorPose, rawPose)
        val peak = if (rawCos >= anchorCos) deltaFromAnchor else max(deltaFromAnchor, angleDegrees(rawCos))
        peakExcursionDeg = max(peakExcursionDeg, peak)

        val isMovingNow = movingBySpeed || driftFromQuietStart >= cfg.quietDriftThresholdDeg

        // Anti-starvation cap: if user holds phone upright in one hand / walking so slight sway keeps
        // nudging the quiet window, settle cleanly once maxMotionHoldMs elapses and active spin subsides.
        val holdCapExceeded = inMotionEpisode &&
            !settledEmittedForCurrentRest &&
            (timestampMs - motionEpisodeStartMs) >= cfg.maxMotionHoldMs &&
            speedDegPerSec < cfg.maxHoldSettleSpeedDegPerSec &&
            (deltaFromAnchor >= cfg.settleTrigger3DDeg || bucketChanged)

        if (isMovingNow && !holdCapExceeded) {
            quietStartMs = timestampMs
            quietStartPose.copyFrom(currPose)
            quietMaxSpeedDegPerSec = 0f
            quietIntegratedYawDeg = 0f
            settledEmittedForCurrentRest = false

            val significantMotion = inMotionEpisode ||
                peakExcursionDeg >= cfg.motionEpisodeStartDeg ||
                bucketChanged

            if (significantMotion) {
                if (!inMotionEpisode) {
                    motionEpisodeStartMs = timestampMs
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

        val quietElapsedMs = timestampMs - quietStartMs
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

        val isFaceUpFlat = latchedFaceUpFlat
        val isFaceDownFlat = latchedFaceDownFlat
        val isBedPosture = latchedBedPosture
        val isOverheadBed = latchedOverheadBed
        val wasFaceUpFlat = anchorWasFaceUpFlat
        val wasBedPosture = anchorWasBedPosture
        val wasOverheadBed = anchorWasOverheadBed
        val pitchDeltaDeg = abs(currPose.pitchDeg - anchorPose.pitchDeg)

        val event = MotionEvent.Settled(
            proposedGravity = currentBucket,
            delta3DDeg = deltaFromAnchor,
            peakExcursionDeg = peakExcursionDeg,
            pitchDeltaDeg = pitchDeltaDeg,
            gravityBucketChanged = bucketChanged,
            isFaceUpFlat = isFaceUpFlat,
            isFaceDownFlat = isFaceDownFlat,
            isBedPosture = isBedPosture,
            wasFaceUpFlat = wasFaceUpFlat,
            wasBedPosture = wasBedPosture,
            yawDeltaDeg = integratedYawDeg,
            isHighPitch = isHighPitch,
            isOverheadBed = isOverheadBed,
            wasOverheadBed = wasOverheadBed
        )

        inMotionEpisode = false
        motionEpisodeStartMs = 0L
        settledEmittedForCurrentRest = true
        quietStartMs = timestampMs
        quietStartPose.copyFrom(currPose)
        quietMaxSpeedDegPerSec = 0f
        quietIntegratedYawDeg = 0f
        // Landing on a desk establishes the reference for the next pickup.
        // Otherwise always decay peakExcursionDeg down to the actual resting displacement
        // deltaFromAnchor so a rejected bounce/fidget peak never leaks into future taps!
        if (isFaceUpFlat && !wasFaceUpFlat) {
            acknowledgeAnchor()
        } else {
            peakExcursionDeg = deltaFromAnchor
        }

        return event
    }

    private fun normalizeIntoRaw(
        gx: Float,
        gy: Float,
        gz: Float,
        qx: Float,
        qy: Float,
        qz: Float,
        qw: Float,
        hasQuaternion: Boolean
    ): Boolean {
        val gMag = sqrt(gx * gx + gy * gy + gz * gz)
        if (!gMag.isFinite() || gMag < 1e-3f) return false
        rawPose.ugx = gx / gMag
        rawPose.ugy = gy / gMag
        rawPose.ugz = (gz / gMag).coerceIn(-1f, 1f)

        var nqx = 0f
        var nqy = 0f
        var nqz = 0f
        var nqw = 1f
        var hasQ = false
        if (hasQuaternion) {
            val qMag = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
            if (qMag.isFinite() && qMag > 1e-4f) {
                nqx = qx / qMag
                nqy = qy / qMag
                nqz = qz / qMag
                nqw = qw / qMag
                hasQ = true
            }
        }
        rawPose.qx = nqx
        rawPose.qy = nqy
        rawPose.qz = nqz
        rawPose.qw = nqw
        rawPose.hasQuaternion = hasQ
        return true
    }

    private fun smoothIntoCurr(prev: PoseSlot, raw: PoseSlot, dtMs: Long) {
        // Fast ~35ms low-pass filter: rejects micro-vibration without lagging behind upright stops
        val alpha = (dtMs.toFloat() / (dtMs.toFloat() + 35f)).coerceIn(0.35f, 0.90f)
        val inv = 1f - alpha

        val gx = inv * prev.ugx + alpha * raw.ugx
        val gy = inv * prev.ugy + alpha * raw.ugy
        val gz = inv * prev.ugz + alpha * raw.ugz
        val gMag = sqrt(gx * gx + gy * gy + gz * gz).coerceAtLeast(1e-4f)
        currPose.ugx = gx / gMag
        currPose.ugy = gy / gMag
        currPose.ugz = (gz / gMag).coerceIn(-1f, 1f)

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
        currPose.qx = qx
        currPose.qy = qy
        currPose.qz = qz
        currPose.qw = qw
        currPose.hasQuaternion = hasQ
    }

    private fun distanceCosine(a: PoseSlot, b: PoseSlot): Float {
        // When non-flat and non-overhead (|uZ| < 0.72, in-plane gravity >= 70% of 1g), screen-relative
        // orientation changes are fully captured by the gravity-vector angle in body frame, while
        // excluding Earth-vertical compass yaw (swivel chairs, walking corners, torso shifts in bed).
        // Engage full SO(3) quaternion distance when flat or high-pitch/overhead where gravity loses azimuth.
        var cosAngle = a.ugx * b.ugx + a.ugy * b.ugy + a.ugz * b.ugz
        if (a.hasQuaternion && b.hasQuaternion &&
            max(abs(a.ugz), abs(b.ugz)) >= HIGH_PITCH_Z_RATIO
        ) {
            val dot = a.qx * b.qx + a.qy * b.qy + a.qz * b.qz + a.qw * b.qw
            cosAngle = minOf(cosAngle, 2f * dot * dot - 1f)
        }
        return cosAngle.coerceIn(-1f, 1f)
    }

    private fun angleDegrees(cosAngle: Float): Float {
        if (cosAngle >= 1f) return 0f
        if (cosAngle <= -1f) return 180f
        return (acos(cosAngle.toDouble()) * RAD_TO_DEG).toFloat()
    }

    companion object {
        private const val RAD_TO_DEG = 180.0 / PI
        private const val GYRO_YAW_DEADBAND_DEG_PER_SEC = 4.5f
        private const val MAX_GYRO_INTEGRATION_DT_SEC = 0.5f
        private const val GYRO_DRIFT_MIN_WINDOW_MS = 4_000L
        private const val GYRO_DRIFT_MAX_AVG_RATE_DEG_PER_SEC = 2.5f
        private const val GYRO_DRIFT_MAX_PEAK_SPEED_DEG_PER_SEC = 12.0f
        private const val GYRO_DRIFT_MAX_GRAVITY_DEG = 2.5f
        private const val BUCKET_CHANGE_MIN_PHYSICAL_DEG = 6.0f
        private const val BUCKET_CHANGE_HIGH_PITCH_MIN_PHYSICAL_DEG = 14.0f
        private const val HIGH_PITCH_Z_RATIO = 0.72f
        private const val FLAT_Z_HYSTERESIS_MARGIN = 0.06f
        private const val BED_Z_HYSTERESIS_MARGIN = 0.10f
        private const val OVERHEAD_Z_HYSTERESIS_MARGIN = 0.08f
    }
}
