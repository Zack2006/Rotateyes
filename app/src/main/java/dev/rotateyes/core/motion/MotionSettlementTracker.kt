package dev.rotateyes.core.motion

import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.model.ScreenOrientation
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Timestamped 3D device posture sample (pure Kotlin, zero Android framework dependency).
 * Combines gravity vector (m/s^2) with optional unit quaternion from GAME_ROTATION_VECTOR
 * or ROTATION_VECTOR so in-plane rotations while lying flat on one's back are also detected.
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
    val hasQuaternion: Boolean = false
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
    val bedPostureZRatio: Float = -0.35f
)

/**
 * Physics-based 3D posture & motion-settlement tracker.
 *
 * Solves three real-world usage problems:
 * 1. Mid-motion misfires: waits until active rotation finishes before firing [MotionEvent.Settled].
 * 2. Upright handheld stalls: tolerates natural one-hand micro-sway (~15–22°/s) with a fast 35ms
 *    filter and bounded max-hold cap so lifting the phone upright triggers crisply without hanging.
 * 3. Stuck wrong orientation after settling: tracks full 3D attitude relative to the last probed
 *    [anchorPose] (including pitch changes, overhead face-down spins, and flat-desk horizontal spins),
 *    while absorbing ultra-slow MEMS gyro yaw drift so motionless phones stay 100% quiet (0 camera wakes).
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
        val hasQuaternion: Boolean,
        val pitchDeg: Float
    )

    private var smoothedPose: SmoothedPose? = null
    private var prevTimestampMs: Long = 0L

    private var anchorPose: SmoothedPose? = null
    private var anchorGravityBucket: ScreenOrientation? = null

    private var quietStartPose: SmoothedPose? = null
    private var quietStartMs: Long = 0L

    private var inMotionEpisode: Boolean = false
    private var motionEpisodeStartMs: Long = 0L
    private var peakExcursionDeg: Float = 0f
    private var settledEmittedForCurrentRest: Boolean = false

    // Remember the latest settled pose so acknowledgeAnchor() locks onto the exact pose that was probed
    private var latestSmoothedPose: SmoothedPose? = null
    private var latestGravityBucket: ScreenOrientation? = null

    val currentProposedOrientation: ScreenOrientation?
        get() = latestGravityBucket

    fun reset() {
        smoothedPose = null
        prevTimestampMs = 0L
        anchorPose = null
        anchorGravityBucket = null
        quietStartPose = null
        quietStartMs = 0L
        inMotionEpisode = false
        motionEpisodeStartMs = 0L
        peakExcursionDeg = 0f
        settledEmittedForCurrentRest = false
        latestSmoothedPose = null
        latestGravityBucket = null
    }

    /**
     * Marks the device's current posture as the verified reference anchor after a probe runs
     * (or when the phone rests flat face-up on a desk), preventing repeated probes while still.
     */
    fun acknowledgeAnchor() {
        val current = latestSmoothedPose ?: return
        anchorPose = current
        anchorGravityBucket = latestGravityBucket
        peakExcursionDeg = 0f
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
        val cfg = configProvider()
        val rawNorm = normalizeSample(sample) ?: return null

        val gravityReading = CoordinateMapper.computeGravityOrientation(
            gx = sample.gx,
            gy = sample.gy,
            gz = sample.gz,
            currentOrientation = currentOrientation,
            allowReversePortrait = allowReversePortrait,
            switchThresholdDeg = gravitySwitchThresholdDeg
        )
        val currentBucket = gravityReading.proposedOrientation
        latestGravityBucket = currentBucket

        val prev = smoothedPose
        if (prev == null) {
            smoothedPose = rawNorm
            latestSmoothedPose = rawNorm
            prevTimestampMs = sample.timestampMs
            anchorPose = rawNorm
            anchorGravityBucket = currentBucket
            quietStartPose = rawNorm
            quietStartMs = sample.timestampMs
            inMotionEpisode = false
            motionEpisodeStartMs = 0L
            peakExcursionDeg = 0f
            settledEmittedForCurrentRest = false
            return null
        }

        // Ignore out-of-order timestamps
        if (sample.timestampMs <= prevTimestampMs) return null
        val dtMs = sample.timestampMs - prevTimestampMs
        prevTimestampMs = sample.timestampMs

        val next = smoothPose(prev, rawNorm, dtMs)
        smoothedPose = next
        latestSmoothedPose = next

        val anchor = anchorPose ?: next.also {
            anchorPose = it
            anchorGravityBucket = currentBucket
        }
        val qStart = quietStartPose ?: next.also {
            quietStartPose = it
            quietStartMs = sample.timestampMs
        }

        val dtSec = (dtMs.coerceAtLeast(1L)) / 1000f
        val stepAngleDeg = angularDistance3DDeg(prev, next)
        val speedDegPerSec = stepAngleDeg / dtSec
        val deltaFromAnchor = angularDistance3DDeg(anchor, next)
        val rawDeltaFromAnchor = angularDistance3DDeg(anchor, rawNorm)
        val driftFromQuietStart = angularDistance3DDeg(qStart, next)
        val bucketChanged = currentBucket != null && currentBucket != anchorGravityBucket

        // Absorb ultra-slow stationary MEMS gyroscope yaw drift (TYPE_GAME_ROTATION_VECTOR has no
        // magnetometer and can drift ~0.01–0.05°/s on an untouched phone lying flat on a desk).
        // Any real human turn (even a gentle 5-second 45° spin = 9°/s) exceeds 2.5°/s cleanly.
        val quietElapsedSoFarMs = (sample.timestampMs - quietStartMs).coerceAtLeast(0L)
        val isSlowGyroBiasDrift = !inMotionEpisode &&
            !bucketChanged &&
            speedDegPerSec < GYRO_DRIFT_MAX_INSTANT_SPEED_DEG_PER_SEC &&
            driftFromQuietStart >= cfg.quietDriftThresholdDeg &&
            quietElapsedSoFarMs >= GYRO_DRIFT_MIN_WINDOW_MS &&
            (driftFromQuietStart / (quietElapsedSoFarMs / 1000f)) < GYRO_DRIFT_MAX_AVG_RATE_DEG_PER_SEC

        if (isSlowGyroBiasDrift) {
            quietStartMs = sample.timestampMs
            quietStartPose = next
            if (settledEmittedForCurrentRest || peakExcursionDeg < cfg.motionEpisodeStartDeg) {
                anchorPose = next
                anchorGravityBucket = currentBucket
                peakExcursionDeg = 0f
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
        if (isFaceUpFlat &&
            (deltaFromAnchor >= cfg.settleTrigger3DDeg || peakExcursionDeg >= cfg.peakExcursionTriggerDeg)
        ) {
            anchorPose = next
            anchorGravityBucket = currentBucket
            peakExcursionDeg = 0f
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
        if (gMag < 1e-3f) return null
        val ugx = sample.gx / gMag
        val ugy = sample.gy / gMag
        val ugz = (sample.gz / gMag).coerceIn(-1f, 1f)
        val pitchDeg = (asin(ugz.toDouble()) * 180.0 / PI).toFloat()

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
            if (qMag > 1e-4f) {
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
            hasQuaternion = hasQ,
            pitchDeg = pitchDeg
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
        val pitchDeg = (asin(ugz.toDouble()) * 180.0 / PI).toFloat()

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
            hasQuaternion = hasQ,
            pitchDeg = pitchDeg
        )
    }

    private fun angularDistance3DDeg(a: SmoothedPose, b: SmoothedPose): Float {
        return if (a.hasQuaternion && b.hasQuaternion) {
            val dot = abs(a.qx * b.qx + a.qy * b.qy + a.qz * b.qz + a.qw * b.qw).coerceIn(0f, 1f)
            (2.0 * acos(dot.toDouble()) * 180.0 / PI).toFloat()
        } else {
            val dot = (a.ugx * b.ugx + a.ugy * b.ugy + a.ugz * b.ugz).coerceIn(-1f, 1f)
            (acos(dot.toDouble()) * 180.0 / PI).toFloat()
        }
    }

    companion object {
        private const val GYRO_DRIFT_MIN_WINDOW_MS = 4_000L
        private const val GYRO_DRIFT_MAX_INSTANT_SPEED_DEG_PER_SEC = 4.0f
        private const val GYRO_DRIFT_MAX_AVG_RATE_DEG_PER_SEC = 2.5f
    }
}
