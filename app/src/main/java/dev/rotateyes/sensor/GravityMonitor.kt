// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.motion.DeskEvidence
import dev.rotateyes.core.motion.MotionEvent
import dev.rotateyes.core.motion.MotionSettlementTracker
import dev.rotateyes.core.motion.PitchNudgeDetector
import dev.rotateyes.core.motion.SettlementConfig
import java.util.function.BooleanSupplier

/**
 * Low-power 3D posture & motion-settlement monitor running on the Android Sensor Hub.
 *
 * Combines:
 * - TYPE_GRAVITY (fallback TYPE_ACCELEROMETER with low-pass) for Earth-frame upright/flat/bed pitch
 *   and 20 Hz continuous tilt tracking (powering instant ~1ms pre-lock when Gravity-Aligned
 *   Pass-Through is active, well ahead of Android WindowOrientationListener's ~55°/300ms threshold)
 * - TYPE_GAME_ROTATION_VECTOR (fallback TYPE_ROTATION_VECTOR, optional) for full 3D quaternion tracking
 *   (including in-plane phone spins while lying flat on one's back, and smooth angular-speed stillness).
 *
 * Completely unregisters all sensors when stopped / screen off (0 power draw while asleep).
 */
class GravityMonitor(
    context: Context,
    private val currentOrientationProvider: () -> ScreenOrientation,
    private val allowReversePortraitProvider: BooleanSupplier,
    private val switchThresholdProvider: SwitchThresholdProvider,
    private val settlementConfigProvider: () -> SettlementConfig = { SettlementConfig() },
    private val lowPowerCadenceProvider: () -> Boolean = { false },
    private val onLiveGravitySample: GravitySampleListener = GravitySampleListener { _, _, _, _, _ -> },
    private val onRestart: () -> Unit = {},
    private val onMotionEvent: (MotionEvent) -> Unit
) : SensorEventListener {

    // Primitive callback signatures avoid boxing the threshold and tilt at each sample.
    fun interface SwitchThresholdProvider {
        fun degrees(): Float
    }

    fun interface GravitySampleListener {
        fun onSample(
            tiltFromCurrentDeg: Float,
            isFlat: Boolean,
            proposedGravity: ScreenOrientation?,
            continuousCcwDeg: Float,
            unitZ: Float
        )
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gravitySensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gameRotationSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val rotationSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val tracker = MotionSettlementTracker(settlementConfigProvider)
    private val deskEvidence = DeskEvidence()

    @Volatile
    var isRegistered: Boolean = false
        private set

    @Volatile
    private var activeLowPowerCadence: Boolean = false

    @Volatile
    var lastSensorEventAtMs: Long = 0L
        private set

    private var usingRawAccel = false
    private var hasRotationSensorRegistered = false
    private var startedAtWallMs = 0L

    private val gravityClock = SensorSampleClock()
    private val quatClock = SensorSampleClock()
    private val gyroClock = SensorSampleClock()

    // Low-pass filter state when falling back to raw accelerometer
    private var filteredX = 0f
    private var filteredY = 9.81f
    private var filteredZ = 0f
    private var hasFilterInit = false

    // Latest fused sensor readings
    private var lastGx = 0f
    private var lastGy = 9.81f
    private var lastGz = 0f

    private val quatBuf = FloatArray(4) // [w, x, y, z] from SensorManager.getQuaternionFromVector
    private val gravityScratch = CoordinateMapper.MutableGravityReading()
    private var lastQx = 0f
    private var lastQy = 0f
    private var lastQz = 0f
    private var lastQw = 1f
    @Volatile
    private var hasQuat = false
    private var lastQuatWallMs = 0L

    private val gyroWindow = GyroWindowIntegrator()
    @Volatile
    private var hasGyro = false
    private var lastGyroWallMs = 0L

    private var lastAccelMs = 0L
    private var lastFeedMs = 0L

    @Volatile
    var latestProposedOrientation: ScreenOrientation? = null
        private set

    fun start() {
        if (isRegistered) return
        val lowPower = lowPowerCadenceProvider()
        activeLowPowerCadence = lowPower
        val gravityPeriodUs = if (lowPower) LOW_POWER_GRAVITY_SAMPLE_PERIOD_US else GRAVITY_SAMPLE_PERIOD_US
        val rotationPeriodUs = if (lowPower) LOW_POWER_ROTATION_SAMPLE_PERIOD_US else ROTATION_SAMPLE_PERIOD_US
        val gyroPeriodUs = if (lowPower) LOW_POWER_GYRO_SAMPLE_PERIOD_US else GYRO_SAMPLE_PERIOD_US

        hasFilterInit = false
        hasQuat = false
        hasGyro = false
        gyroWindow.resetAll()
        lastAccelMs = 0L
        gravityClock.reset()
        quatClock.reset()
        gyroClock.reset()
        lastQuatWallMs = 0L
        lastGyroWallMs = 0L
        lastFeedMs = 0L
        lastSensorEventAtMs = 0L
        latestProposedOrientation = null
        startedAtWallMs = SystemClock.elapsedRealtime()
        tracker.reset()
        deskEvidence.reset()

        // Gravity is required. A working gyroscope alone cannot drive the tracker.
        usingRawAccel = !register(gravitySensor, gravityPeriodUs)
        if (usingRawAccel && !register(accelSensor, gravityPeriodUs)) return
        isRegistered = true
        hasRotationSensorRegistered = register(gameRotationSensor, rotationPeriodUs) ||
            register(rotationSensor, rotationPeriodUs)
        register(gyroSensor, gyroPeriodUs)
    }

    private fun register(sensor: Sensor?, periodUs: Int): Boolean =
        sensor != null && try {
            sensorManager.registerListener(this, sensor, periodUs)
        } catch (_: RuntimeException) {
            // Some vendor HALs reject optional sensors. Keep gravity and its fallback usable.
            false
        }

    fun stop() {
        if (!isRegistered) return
        isRegistered = false
        runCatching { sensorManager.unregisterListener(this) }
        hasRotationSensorRegistered = false
        hasQuat = false
        hasGyro = false
        gyroWindow.resetAll()
        lastAccelMs = 0L
        gravityClock.reset()
        quatClock.reset()
        gyroClock.reset()
        lastQuatWallMs = 0L
        lastGyroWallMs = 0L
        lastSensorEventAtMs = 0L
        latestProposedOrientation = null
        tracker.reset()
        deskEvidence.reset()
    }

    fun hasFreshFaceUpDesk(): Boolean = isRegistered && deskEvidence.isFresh(SystemClock.elapsedRealtime())

    fun clearDeskEvidence() = deskEvidence.reset()

    fun isSensorStreamStale(
        nowMs: Long = SystemClock.elapsedRealtime(),
        maxSilenceMs: Long = SENSOR_STALE_MS
    ): Boolean {
        if (!isRegistered) return true
        val ref = if (lastSensorEventAtMs > 0L) lastSensorEventAtMs else startedAtWallMs
        return ref > 0L && (nowMs - ref) > maxSilenceMs
    }

    fun forceRestart() {
        deskEvidence.reset()
        onRestart()
        stop()
        start()
    }

    /**
     * Re-registers sensors seamlessly when the user switches between Tier 1 POWER_SAVER (12.5 Hz)
     * and standard tiers (20 Hz) while monitoring is active.
     */
    fun syncSensorCadence(lowPower: Boolean) {
        if (isRegistered && activeLowPowerCadence != lowPower) {
            forceRestart()
        }
    }

    /**
     * Locks the tracker's reference 3D anchor onto the current posture once a probe begins,
     * preventing repeated probes while resting still (even when gravity disagrees with screen).
     */
    fun acknowledgeAnchor() {
        tracker.acknowledgeAnchor()
    }

    fun diagnosticSummary(): String {
        if (!isRegistered) return "传感器已暂停（息屏休眠）"
        val liveTag = if (isSensorStreamStale()) "⚠无回调" else "活跃"
        val rateTag = if (activeLowPowerCadence) "12Hz省电" else "20Hz"
        val qTag = if (hasQuat) "四元数✓" else "四元数✗"
        val gTag = if (hasGyro) "陀螺仪✓" else "陀螺仪✗"
        val flatTag = if (tracker.lastObservedIsFlat) "平放" else "立持"
        return "$liveTag($rateTag) · $qTag · $gTag · $flatTag · Δ3D=${"%.0f".format(java.util.Locale.US, tracker.lastObservedDelta3DDeg)}° · 水平=${"%.0f".format(java.util.Locale.US, tracker.lastObservedYawDeg)}°"
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!isRegistered) return
        val type = event.sensor.type
        if (event.values.size < 3 ||
            !event.values[0].isFinite() || !event.values[1].isFinite() || !event.values[2].isFinite()
        ) {
            // An invalid gravity sample interrupts the face-up sequence even during warmup.
            if (type == Sensor.TYPE_GRAVITY || type == Sensor.TYPE_ACCELEROMETER) deskEvidence.reset()
            return
        }

        // Strictly separate clock domains:
        // - wallNowMs (CLOCK_BOOTTIME via elapsedRealtime) drives heartbeat staleness, warmup & freshness.
        // - sampleMs (Sensor Hub hardware timestamp, falling back to wallNowMs if HAL reports <= 0)
        //   drives per-sensor monotonicity and MotionSettlementTracker dt — NEVER compared against
        //   startedAtWallMs because many OEM Sensor Hubs run on CLOCK_MONOTONIC which lags behind
        //   CLOCK_BOOTTIME after deep sleep!
        val wallNowMs = SystemClock.elapsedRealtime()
        when (type) {
            Sensor.TYPE_GRAVITY -> {
                if (usingRawAccel || !gravityClock.advance(event.timestamp, wallNowMs)) return
                lastGx = event.values[0]
                lastGy = event.values[1]
                lastGz = event.values[2]
            }
            Sensor.TYPE_ACCELEROMETER -> {
                if (!usingRawAccel || !gravityClock.advance(event.timestamp, wallNowMs)) return
                val sampleTime = gravityClock.timeMs
                if (!hasFilterInit) {
                    filteredX = event.values[0]
                    filteredY = event.values[1]
                    filteredZ = event.values[2]
                    hasFilterInit = true
                } else {
                    // dt-aware low-pass filter keeps cutoff frequency invariant even when another app
                    // raises accelerometer delivery to 200-400 Hz.
                    val dtMs = (sampleTime - lastAccelMs).coerceIn(1L, 500L).toFloat()
                    val alpha = (RAW_ACCEL_LPF_TAU_MS / (RAW_ACCEL_LPF_TAU_MS + dtMs)).coerceIn(0.45f, 0.96f)
                    filteredX = alpha * filteredX + (1f - alpha) * event.values[0]
                    filteredY = alpha * filteredY + (1f - alpha) * event.values[1]
                    filteredZ = alpha * filteredZ + (1f - alpha) * event.values[2]
                }
                lastAccelMs = sampleTime
                lastGx = filteredX
                lastGy = filteredY
                lastGz = filteredZ
            }
            Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_ROTATION_VECTOR -> {
                // Co-subscriber guard: throttle 100-400 Hz game/AR streams before quaternion math.
                val minQuatMs = if (activeLowPowerCadence) LOW_POWER_QUAT_MIN_INTERVAL_MS else QUAT_MIN_INTERVAL_MS
                // Callbacks queued by a busy main thread can arrive together. Use
                // sample spacing for rate limiting, delivery time for freshness.
                if (!quatClock.advance(event.timestamp, wallNowMs, if (hasQuat) minQuatMs else 0L)) return
                SensorManager.getQuaternionFromVector(quatBuf, event.values)
                val qx = quatBuf[1]
                val qy = quatBuf[2]
                val qz = quatBuf[3]
                var qw = quatBuf[0]
                // Guard against OEM HALs that leave rv[3] == 0 on 4-element arrays
                val xyzSq = qx * qx + qy * qy + qz * qz
                val normSq = xyzSq + qw * qw
                if (!qw.isFinite() || kotlin.math.abs(normSq - 1f) > 0.2f) {
                    qw = kotlin.math.sqrt((1f - xyzSq).coerceAtLeast(0f))
                }
                if (xyzSq.isFinite() && xyzSq <= 1.2f && qw.isFinite()) {
                    lastQw = qw
                    lastQx = qx
                    lastQy = qy
                    lastQz = qz
                    lastQuatWallMs = wallNowMs
                    hasQuat = true
                }
                return
            }
            Sensor.TYPE_GYROSCOPE -> {
                if (!gyroClock.advance(event.timestamp, wallNowMs)) return
                val continuous = gyroWindow.onGyroSample(
                    timestampNs = event.timestamp,
                    wallMs = wallNowMs,
                    wx = event.values[0],
                    wy = event.values[1],
                    wz = event.values[2]
                )
                if (!continuous) tracker.onGyroGap()
                lastGyroWallMs = wallNowMs
                hasGyro = true
                return
            }
            else -> return
        }

        // Only a usable gravity sample counts as a heartbeat. Optional sensor callbacks
        // must not mask a dead gravity stream or integrate a stale non-zero angular rate.
        val magnitudeSquared = lastGx * lastGx + lastGy * lastGy + lastGz * lastGz
        if (!magnitudeSquared.isFinite() || magnitudeSquared < 1e-6f) {
            deskEvidence.reset()
            return
        }
        val sampleMs = gravityClock.timeMs
        lastSensorEventAtMs = wallNowMs

        // Pre-throttle BEFORE orientation math & FSM callback so 100-400 Hz co-subscribers
        // cannot multiply CPU wakeups or main-thread work.
        val minFeedIntervalMs = if (activeLowPowerCadence) LOW_POWER_MIN_FEED_INTERVAL_MS else MIN_FEED_INTERVAL_MS
        if (lastFeedMs != 0L && (sampleMs - lastFeedMs) < minFeedIntervalMs) {
            return
        }

        if (hasQuat && (wallNowMs - lastQuatWallMs) > QUAT_MAX_AGE_MS) hasQuat = false
        if (hasGyro && (wallNowMs - lastGyroWallMs) > GYRO_MAX_AGE_MS) {
            hasGyro = false
            gyroWindow.resetAll()
        }

        val curOrient = currentOrientationProvider()
        CoordinateMapper.computeGravityOrientationInto(
            gx = lastGx,
            gy = lastGy,
            gz = lastGz,
            currentOrientation = curOrient,
            allowReversePortrait = allowReversePortraitProvider.asBoolean,
            out = gravityScratch,
            switchThresholdDeg = switchThresholdProvider.degrees()
        )
        latestProposedOrientation = gravityScratch.proposedOrientation
        deskEvidence.accept(wallNowMs, gravityScratch.isFlat, lastGz)
        val unitZ = (lastGz / kotlin.math.sqrt(magnitudeSquared)).coerceIn(-1f, 1f)
        onLiveGravitySample.onSample(
            gravityScratch.tiltFromCurrentDeg,
            gravityScratch.isFlat,
            gravityScratch.proposedOrientation,
            gravityScratch.continuousCcwDeg,
            unitZ
        )

        // Wait briefly for the first quaternion sample when a rotation vector sensor is registered
        // so the initial 3D anchor includes full quaternion state.
        if (hasRotationSensorRegistered && !hasQuat && (wallNowMs - startedAtWallMs) < QUAT_WARMUP_MS) {
            return
        }

        val prevFeedMs = lastFeedMs
        lastFeedMs = sampleMs

        // Consume the true hardware-timestamp gyro integral since the previous gravity tick.
        // Dividing accumulated angle by gravityDtSec conserves total angular displacement across
        // arbitrary gyro/gravity cadence ratios, while passing window peak components prevents
        // 12.5 Hz (80ms) averaging from hiding crisp PitchNudge peaks. Empty windows feed 0
        // (eliminating the old single-tick reuse that double-counted angular displacement).
        val gravityDtSec = if (prevFeedMs != 0L) (sampleMs - prevFeedMs).coerceAtLeast(1L) / 1000f else 0f
        // A phase beat gives zero integrated displacement but no evidence that
        // the wrist has actually stopped. Only a real sample can settle a gesture.
        val freshGyroWindow = hasGyro && gyroWindow.consume(gravityDtSec)

        val motionEvent = tracker.onRawSample(
            timestampMs = sampleMs,
            gx = lastGx,
            gy = lastGy,
            gz = lastGz,
            qx = lastQx,
            qy = lastQy,
            qz = lastQz,
            qw = lastQw,
            hasQuaternion = hasQuat,
            gyroXRadPerSec = gyroWindow.outAvgX,
            gyroYRadPerSec = gyroWindow.outAvgY,
            gyroZRadPerSec = gyroWindow.outAvgZ,
            hasGyroscope = hasGyro,
            freshGyroWindow = freshGyroWindow,
            stoppedAtWindowEnd = gyroWindow.stoppedAtWindowEnd,
            proposedOrientation = gravityScratch.proposedOrientation,
            peakGyroXRadPerSec = gyroWindow.outPeakX,
            peakGyroYRadPerSec = gyroWindow.outPeakY,
            peakGyroZRadPerSec = gyroWindow.outPeakZ
        )
        if (motionEvent != null) {
            onMotionEvent(motionEvent)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val GRAVITY_SAMPLE_PERIOD_US = 50_000 // 20 Hz for instant tilt pre-lock
        private const val GYRO_SAMPLE_PERIOD_US = 50_000 // 20 Hz for crisp flat-desk yaw integration
        private const val ROTATION_SAMPLE_PERIOD_US = 50_000 // 20 Hz aligned with gravity/gyro to eliminate settle tail lag
        private const val LOW_POWER_GRAVITY_SAMPLE_PERIOD_US = 80_000 // 12.5 Hz power-saver cadence
        private const val LOW_POWER_GYRO_SAMPLE_PERIOD_US = 80_000 // 12.5 Hz power-saver gyro cadence
        private const val LOW_POWER_ROTATION_SAMPLE_PERIOD_US = 100_000 // 10 Hz power-saver quaternion cadence
        private const val MIN_FEED_INTERVAL_MS = 45L
        private const val LOW_POWER_MIN_FEED_INTERVAL_MS = 70L
        private const val QUAT_MIN_INTERVAL_MS = 42L
        private const val LOW_POWER_QUAT_MIN_INTERVAL_MS = 85L
        private const val RAW_ACCEL_LPF_TAU_MS = 180f
        private const val GYRO_MAX_AGE_MS = 180L
        private const val QUAT_MAX_AGE_MS = 1_200L
        private const val QUAT_WARMUP_MS = 300L
        private const val SENSOR_STALE_MS = 4_500L

        internal fun resolveSampleTimestampMs(eventTimestampNs: Long, wallFallbackMs: Long): Long =
            if (eventTimestampNs > 0L) eventTimestampNs / 1_000_000L else wallFallbackMs
    }
}

/**
 * Zero-allocation hardware-timestamp gyroscope window integrator.
 *
 * Accumulates real angular displacement (`sumAngle += w * dtSec`) and signed peak angular
 * velocity components across all gyroscope events arriving between two gravity ticks, rejecting
 * deep-sleep / pause gaps (`dtSec > MAX_GYRO_SAMPLE_DT_SEC`). On consumption, emits the
 * equivalent average velocity (`sumAngle / gravityDtSec`) alongside the window's true peak
 * components so total angular displacement is physically conserved without losing 80ms peaks.
 */
internal class GyroWindowIntegrator {
    var sumAngleX: Float = 0f
        private set
    var sumAngleY: Float = 0f
        private set
    var sumAngleZ: Float = 0f
        private set
    var sumDtSec: Float = 0f
        private set
    var peakX: Float = 0f
        private set
    var peakY: Float = 0f
        private set
    var peakZ: Float = 0f
        private set
    var sampleCount: Int = 0
        private set

    var outAvgX: Float = 0f
        private set
    var outAvgY: Float = 0f
        private set
    var outAvgZ: Float = 0f
        private set
    var outPeakX: Float = 0f
        private set
    var outPeakY: Float = 0f
        private set
    var outPeakZ: Float = 0f
        private set

    var stoppedAtWindowEnd = false
        private set
    private var catchingUp = false

    private var lastSampleNs: Long = 0L
    private var lastWallMs: Long = 0L
    private var hasPrevious: Boolean = false

    fun resetAll() {
        resetWindow()
        outAvgX = 0f
        outAvgY = 0f
        outAvgZ = 0f
        outPeakX = 0f
        outPeakY = 0f
        outPeakZ = 0f
        stoppedAtWindowEnd = false
        catchingUp = false
        lastSampleNs = 0L
        lastWallMs = 0L
        hasPrevious = false
    }

    fun resetWindow() {
        sumAngleX = 0f
        sumAngleY = 0f
        sumAngleZ = 0f
        sumDtSec = 0f
        peakX = 0f
        peakY = 0f
        peakZ = 0f
        sampleCount = 0
    }

    /** False only for a real discontinuity in the sensor timeline. */
    fun onGyroSample(
        timestampNs: Long,
        wallMs: Long,
        wx: Float,
        wy: Float,
        wz: Float
    ): Boolean {
        val dtSec = when {
            lastSampleNs > 0L && timestampNs > 0L -> (timestampNs - lastSampleNs) * 1e-9f
            hasPrevious -> (wallMs - lastWallMs).coerceAtLeast(1L) / 1000f
            else -> 0f
        }
        lastSampleNs = if (timestampNs > 0L) timestampNs else 0L
        lastWallMs = wallMs
        hasPrevious = true
        if (dtSec > MAX_GYRO_SAMPLE_DT_SEC) {
            catchingUp = false
            stoppedAtWindowEnd = false
            resetWindow()
            return false
        }
        if (dtSec > 0f) {
            // If an empty window is followed by a delayed impulse and a real
            // stationary reading, do not make the user wait a further gravity
            // tick. Keep the complete displacement and peak of the catch-up.
            stoppedAtWindowEnd = catchingUp && sampleCount > 0 &&
                wx * wx + wy * wy + wz * wz < NOISE_FLOOR_RAD * NOISE_FLOOR_RAD
            sumAngleX += wx * dtSec
            sumAngleY += wy * dtSec
            sumAngleZ += wz * dtSec
            sumDtSec += dtSec
            if (kotlin.math.abs(wx) > kotlin.math.abs(peakX)) peakX = wx
            if (kotlin.math.abs(wy) > kotlin.math.abs(peakY)) peakY = wy
            if (kotlin.math.abs(wz) > kotlin.math.abs(peakZ)) peakZ = wz
            sampleCount++
        }
        return true
    }

    fun consume(gravityDtSec: Float): Boolean {
        if (sampleCount > 0 && sumDtSec > 0f && gravityDtSec > 0f) {
            outAvgX = sumAngleX / gravityDtSec
            outAvgY = sumAngleY / gravityDtSec
            outAvgZ = sumAngleZ / gravityDtSec
            outPeakX = peakX
            outPeakY = peakY
            outPeakZ = peakZ
            catchingUp = false
            resetWindow()
            return true
        }
        outAvgX = 0f
        outAvgY = 0f
        outAvgZ = 0f
        outPeakX = 0f
        outPeakY = 0f
        outPeakZ = 0f
        stoppedAtWindowEnd = false
        catchingUp = hasPrevious && gravityDtSec > 0f
        resetWindow()
        return false
    }

    companion object {
        internal const val MAX_GYRO_SAMPLE_DT_SEC = 0.15f
        private const val NOISE_FLOOR_RAD = PitchNudgeDetector.GYRO_NOISE_FLOOR_DEG_PER_SEC *
            (kotlin.math.PI / 180.0)
    }
}

/**
 * One monotonic timeline per sensor. A single missing HAL timestamp must not jump the
 * timeline by the device's entire deep-sleep history and reject all later hardware events.
 * Across clock-source changes only the elapsed interval between deliveries is meaningful.
 */
internal class SensorSampleClock {
    var timeMs: Long = 0L
        private set
    private var previousRawMs = -1L
    private var previousWallMs = 0L
    private var usingHardware = false

    fun reset() {
        timeMs = 0L
        previousRawMs = -1L
    }

    fun advance(timestampNs: Long, wallMs: Long, minIntervalMs: Long = 0L): Boolean {
        val hardware = timestampNs > 0L
        val raw = GravityMonitor.resolveSampleTimestampMs(timestampNs, wallMs)
        if (previousRawMs < 0L) {
            timeMs = raw
        } else if (hardware != usingHardware) {
            timeMs += (wallMs - previousWallMs).coerceAtLeast(1L)
        } else {
            val delta = raw - previousRawMs
            if (delta <= 0L || delta < minIntervalMs) return false
            timeMs += delta
        }
        usingHardware = hardware
        previousRawMs = raw
        previousWallMs = wallMs
        return true
    }
}
