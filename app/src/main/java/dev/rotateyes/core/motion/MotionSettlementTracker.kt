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
        val yawDeltaDeg: Float = 0f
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
            lastObservedIsFlat = abs(rawPose.ugz) >= cfg.faceUpFlatZRatio
            return null
        }

        val dtMs = timestampMs - prevTimestampMs
        prevTimestampMs = timestampMs

        prevPose.copyFrom(currPose)
        smoothIntoCurr(prevPose, rawPose, dtMs)
        lastObservedIsFlat = abs(currPose.ugz) >= cfg.faceUpFlatZRatio

        // Critical fix: if the rotation-vector quaternion sensor finished warming up AFTER the
        // initial gravity-only anchor was created, immediately upgrade anchor & quietStart so
        // flat-desk quaternion rotations are never permanently stuck comparing gravity-only (0°)!
        if (!hasAnchorPose) {
            anchorPose.copyFrom(currPose)
            hasAnchorPose = true
            anchorGravityBucket = currentBucket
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

        // Direct hardware gyroscope:
        // 1) Deliberate "把手机顶一下" pitch-axis nod detection (fires immediately across ALL tiers)
        // 2) Horizontal-plane yaw integration around Earth's vertical axis (flat-desk & overhead spins)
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
                    val isFaceUpFlat = currPose.ugz >= cfg.faceUpFlatZRatio
                    val isFaceDownFlat = currPose.ugz <= cfg.faceDownFlatZRatio
                    val isBedPosture = currPose.ugz <= cfg.bedPostureZRatio
                    inMotionEpisode = false
                    motionEpisodeStartMs = 0L
                    settledEmittedForCurrentRest = true
                    anchorPose.copyFrom(currPose)
                    hasAnchorPose = true
                    anchorGravityBucket = currentBucket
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

            val gyroMagDeg = (sqrt(pwx * pwx + pwy * pwy + pwz * pwz) * RAD_TO_DEG).toFloat()
            if (gyroMagDeg.isFinite() && gyroMagDeg >= GYRO_YAW_DEADBAND_DEG_PER_SEC) {
                gyroSpeedDegPerSec = gyroMagDeg
            }
            val yawRateDeg = ((wx * currPose.ugx + wy * currPose.ugy + wz * currPose.ugz) * RAD_TO_DEG).toFloat()
            if (gyroSpeedDegPerSec >= GYRO_YAW_DEADBAND_DEG_PER_SEC &&
                yawRateDeg.isFinite() &&
                abs(yawRateDeg) >= GYRO_YAW_DEADBAND_DEG_PER_SEC
            ) {
                val stepYawDeg = yawRateDeg * dtSec
                integratedYawDeg += stepYawDeg
                quietIntegratedYawDeg += stepYawDeg
            }
        } else if (!hasGyroscope || !cfg.pitchNudge.enabled || dtSec > MAX_GYRO_INTEGRATION_DT_SEC) {
            // Preserve a partial impulse only for a fresh stream with no delivery in
            // this gravity window. Never invent a calm sample, or reuse its angle.
            pitchNudgeDetector.resetImpulse()
        }

        // Compare the original clamped Float cosines before converting.
        // Equal cosines give identical angles, including at rest.
        val stepCos = distanceCosine(prevPose, currPose)
        val stepAngle = angleDegrees(stepCos)
        val speedDegPerSec = max(stepAngle / dtSec, gyroSpeedDegPerSec)
        val anchorCos = distanceCosine(anchorPose, currPose)
        val anchorAngle = if (anchorCos == stepCos) stepAngle else angleDegrees(anchorCos)
        val deltaFromAnchor = max(anchorAngle, abs(integratedYawDeg))
        val rawBucketChanged = currentBucket != null && currentBucket != anchorGravityBucket
        val bucketChanged = if (rawBucketChanged &&
            deltaFromAnchor < BUCKET_CHANGE_MIN_PHYSICAL_DEG &&
            peakExcursionDeg < BUCKET_CHANGE_MIN_PHYSICAL_DEG
        ) {
            // A bucket flip with < 6° physical rotation is a software hysteresis artifact
            // (e.g. currentOrientation changed while holding still near 45°). Re-sync silently
            // so it can never synthesize fake motion or wake the camera in a motionless loop.
            anchorGravityBucket = currentBucket
            false
        } else {
            rawBucketChanged
        }

        lastObservedDelta3DDeg = deltaFromAnchor
        lastObservedYawDeg = integratedYawDeg

        // Track maximum instantaneous speed observed during the current quiet span so only genuine
        // ultra-slow stationary MEMS gyro bias (<2.5°/s throughout) is absorbed, never a real turn!
        quietMaxSpeedDegPerSec = max(quietMaxSpeedDegPerSec, speedDegPerSec)

        val movingBySpeed = speedDegPerSec >= cfg.movingSpeedThresholdDegPerSec
        // Only the movement and bias checks need drift. Skip it when speed
        // already decides both, even if the hold cap subsequently forces a settle.
        val driftFromQuietStart = if (movingBySpeed && quietMaxSpeedDegPerSec >= GYRO_DRIFT_MAX_AVG_RATE_DEG_PER_SEC) {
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
        val isSlowGyroBiasDrift = !inMotionEpisode &&
            !bucketChanged &&
            abs(quietIntegratedYawDeg) < 1.0f &&
            quietMaxSpeedDegPerSec < GYRO_DRIFT_MAX_AVG_RATE_DEG_PER_SEC &&
            driftFromQuietStart >= cfg.quietDriftThresholdDeg &&
            quietElapsedSoFarMs >= GYRO_DRIFT_MIN_WINDOW_MS &&
            (driftFromQuietStart / (quietElapsedSoFarMs / 1000f)) < GYRO_DRIFT_MAX_AVG_RATE_DEG_PER_SEC

        if (isSlowGyroBiasDrift) {
            quietStartMs = timestampMs
            quietStartPose.copyFrom(currPose)
            quietMaxSpeedDegPerSec = 0f
            quietIntegratedYawDeg = 0f
            if (settledEmittedForCurrentRest || peakExcursionDeg < cfg.motionEpisodeStartDeg) {
                anchorPose.copyFrom(currPose)
                anchorGravityBucket = currentBucket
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

        val isFaceUpFlat = currPose.ugz >= cfg.faceUpFlatZRatio
        val isFaceDownFlat = currPose.ugz <= cfg.faceDownFlatZRatio
        val isBedPosture = currPose.ugz <= cfg.bedPostureZRatio
        val wasFaceUpFlat = anchorPose.ugz >= cfg.faceUpFlatZRatio
        val wasBedPosture = anchorPose.ugz <= cfg.bedPostureZRatio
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
            yawDeltaDeg = integratedYawDeg
        )

        inMotionEpisode = false
        motionEpisodeStartMs = 0L
        settledEmittedForCurrentRest = true
        quietStartMs = timestampMs
        quietStartPose.copyFrom(currPose)
        quietMaxSpeedDegPerSec = 0f
        quietIntegratedYawDeg = 0f
        // Landing on a desk establishes the reference for the next pickup.
        // While already flat, a filtered or deferred spin must retain its net yaw
        // until the state machine accepts it. Do not carry over a round-trip peak.
        if (isFaceUpFlat && !wasFaceUpFlat) {
            acknowledgeAnchor()
        } else if (isFaceUpFlat) {
            peakExcursionDeg = deltaFromAnchor
        } else if (deltaFromAnchor < cfg.settleTrigger3DDeg &&
            peakExcursionDeg < cfg.peakExcursionTriggerDeg &&
            !bucketChanged
        ) {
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
        // Rotation cannot be smaller than the change of gravity direction. A delayed or frozen
        // virtual rotation vector must not suppress a physical tilt. Compare cosines before acos.
        var cosAngle = a.ugx * b.ugx + a.ugy * b.ugy + a.ugz * b.ugz
        if (a.hasQuaternion && b.hasQuaternion) {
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
        private const val BUCKET_CHANGE_MIN_PHYSICAL_DEG = 6.0f
    }
}
