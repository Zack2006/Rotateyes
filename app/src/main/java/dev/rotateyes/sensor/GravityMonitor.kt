package dev.rotateyes.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.motion.MotionEvent
import dev.rotateyes.core.motion.MotionSettlementTracker
import dev.rotateyes.core.motion.PoseSample
import dev.rotateyes.core.motion.SettlementConfig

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
    private val allowReversePortraitProvider: () -> Boolean,
    private val switchThresholdProvider: () -> Float,
    private val settlementConfigProvider: () -> SettlementConfig = { SettlementConfig() },
    private val onLiveGravitySample: (tiltFromCurrentDeg: Float, isFlat: Boolean, proposedGravity: ScreenOrientation?) -> Unit = { _, _, _ -> },
    private val onMotionEvent: (MotionEvent) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gravitySensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gameRotationSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val rotationSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val tracker = MotionSettlementTracker(settlementConfigProvider)

    @Volatile
    var isRegistered: Boolean = false
        private set

    @Volatile
    var lastSensorEventAtMs: Long = 0L
        private set

    private var usingRawAccel = false
    private var hasRotationSensorRegistered = false
    private var hasGyroSensorRegistered = false
    private var startedAtMs = 0L

    // Low-pass filter state when falling back to raw accelerometer
    private var filteredX = 0f
    private var filteredY = 9.81f
    private var filteredZ = 0f
    private var hasFilterInit = false

    // Latest fused sensor readings
    private var lastGx = 0f
    private var lastGy = 9.81f
    private var lastGz = 0f
    private var hasGravity = false

    private val quatBuf = FloatArray(4) // [w, x, y, z] from SensorManager.getQuaternionFromVector
    private var lastQx = 0f
    private var lastQy = 0f
    private var lastQz = 0f
    private var lastQw = 1f
    @Volatile
    private var hasQuat = false

    private var lastGyroX = 0f
    private var lastGyroY = 0f
    private var lastGyroZ = 0f
    @Volatile
    private var hasGyro = false

    private var lastFeedMs = 0L

    @Volatile
    var latestProposedOrientation: ScreenOrientation? = null
        private set

    fun start() {
        if (isRegistered) return
        val gSensor = gravitySensor ?: accelSensor ?: return
        usingRawAccel = (gSensor.type == Sensor.TYPE_ACCELEROMETER)

        val rSensor = gameRotationSensor ?: rotationSensor
        hasFilterInit = false
        hasGravity = false
        hasQuat = false
        hasGyro = false
        lastGyroX = 0f
        lastGyroY = 0f
        lastGyroZ = 0f
        lastFeedMs = 0L
        lastSensorEventAtMs = 0L
        startedAtMs = SystemClock.elapsedRealtime()
        tracker.reset()

        // 20 Hz gravity + 20 Hz hardware gyroscope + 10 Hz rotation vector on hardware Sensor Hub:
        // guarantees instant tilt pre-lock AND rock-solid flat-desk horizontal spin detection.
        val gOk = sensorManager.registerListener(this, gSensor, GRAVITY_SAMPLE_PERIOD_US)
        hasRotationSensorRegistered = if (rSensor != null) {
            sensorManager.registerListener(this, rSensor, ROTATION_SAMPLE_PERIOD_US)
        } else {
            false
        }
        hasGyroSensorRegistered = if (gyroSensor != null) {
            sensorManager.registerListener(this, gyroSensor, GYRO_SAMPLE_PERIOD_US)
        } else {
            false
        }
        isRegistered = gOk || hasRotationSensorRegistered || hasGyroSensorRegistered
    }

    fun stop() {
        if (!isRegistered) return
        sensorManager.unregisterListener(this)
        isRegistered = false
        hasRotationSensorRegistered = false
        hasGyroSensorRegistered = false
        hasQuat = false
        hasGyro = false
        lastSensorEventAtMs = 0L
        tracker.reset()
    }

    fun isSensorStreamStale(
        nowMs: Long = SystemClock.elapsedRealtime(),
        maxSilenceMs: Long = SENSOR_STALE_MS
    ): Boolean {
        if (!isRegistered) return true
        val ref = if (lastSensorEventAtMs > 0L) lastSensorEventAtMs else startedAtMs
        return ref > 0L && (nowMs - ref) > maxSilenceMs
    }

    fun forceRestart() {
        stop()
        start()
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
        val qTag = if (hasQuat) "四元数✓" else "四元数✗"
        val gTag = if (hasGyro) "陀螺仪✓" else "陀螺仪✗"
        val flatTag = if (tracker.lastObservedIsFlat) "平放" else "立持"
        return "$liveTag · $qTag · $gTag · $flatTag · Δ3D=${"%.0f".format(tracker.lastObservedDelta3DDeg)}° · 水平=${"%.0f".format(tracker.lastObservedYawDeg)}°"
    }

    override fun onSensorChanged(event: SensorEvent) {
        val nowMs = SystemClock.elapsedRealtime()
        lastSensorEventAtMs = nowMs
        var isGravityUpdate = false
        when (event.sensor.type) {
            Sensor.TYPE_GRAVITY -> {
                lastGx = event.values[0]
                lastGy = event.values[1]
                lastGz = event.values[2]
                hasGravity = true
                isGravityUpdate = true
            }
            Sensor.TYPE_ACCELEROMETER -> {
                if (!hasFilterInit) {
                    filteredX = event.values[0]
                    filteredY = event.values[1]
                    filteredZ = event.values[2]
                    hasFilterInit = true
                } else {
                    val alpha = 0.8f
                    filteredX = alpha * filteredX + (1f - alpha) * event.values[0]
                    filteredY = alpha * filteredY + (1f - alpha) * event.values[1]
                    filteredZ = alpha * filteredZ + (1f - alpha) * event.values[2]
                }
                lastGx = filteredX
                lastGy = filteredY
                lastGz = filteredZ
                hasGravity = true
                isGravityUpdate = true
            }
            Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_ROTATION_VECTOR -> {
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
                if (qx.isFinite() && qy.isFinite() && qz.isFinite() && qw.isFinite()) {
                    lastQw = qw
                    lastQx = qx
                    lastQy = qy
                    lastQz = qz
                    hasQuat = true
                }
            }
            Sensor.TYPE_GYROSCOPE -> {
                val wx = event.values[0]
                val wy = event.values[1]
                val wz = event.values[2]
                if (wx.isFinite() && wy.isFinite() && wz.isFinite()) {
                    lastGyroX = wx
                    lastGyroY = wy
                    lastGyroZ = wz
                    hasGyro = true
                }
            }
            else -> return
        }

        if (!hasGravity) return

        val curOrient = currentOrientationProvider()
        val allowRev = allowReversePortraitProvider()
        val switchThresh = switchThresholdProvider()

        if (isGravityUpdate) {
            val liveReading = CoordinateMapper.computeGravityOrientation(
                gx = lastGx,
                gy = lastGy,
                gz = lastGz,
                currentOrientation = curOrient,
                allowReversePortrait = allowRev,
                switchThresholdDeg = switchThresh
            )
            liveReading.proposedOrientation?.let { latestProposedOrientation = it }
            val tiltFromCurrentDeg = if (liveReading.isFlat || liveReading.continuousCcwDeg == null) {
                0f
            } else {
                ScreenOrientation.angularDistance(
                    liveReading.continuousCcwDeg,
                    curOrient.degrees.toFloat()
                )
            }
            onLiveGravitySample(tiltFromCurrentDeg, liveReading.isFlat, liveReading.proposedOrientation)
        }

        // Wait briefly for the first quaternion sample when a rotation vector sensor is registered
        // so the initial 3D anchor includes full quaternion state.
        if (hasRotationSensorRegistered && !hasQuat && (nowMs - startedAtMs) < QUAT_WARMUP_MS) {
            return
        }

        // Evaluate combined 3D + gyroscope settlement at 20 Hz max (matching gravity & gyro rate)
        if (lastFeedMs != 0L && (nowMs - lastFeedMs) < MIN_FEED_INTERVAL_MS) {
            return
        }
        lastFeedMs = nowMs

        val sample = PoseSample(
            timestampMs = nowMs,
            gx = lastGx,
            gy = lastGy,
            gz = lastGz,
            qx = lastQx,
            qy = lastQy,
            qz = lastQz,
            qw = lastQw,
            hasQuaternion = hasQuat,
            gyroXRadPerSec = lastGyroX,
            gyroYRadPerSec = lastGyroY,
            gyroZRadPerSec = lastGyroZ,
            hasGyroscope = hasGyro
        )

        val motionEvent = tracker.onSample(
            sample = sample,
            currentOrientation = curOrient,
            allowReversePortrait = allowRev,
            gravitySwitchThresholdDeg = switchThresh
        )
        tracker.currentProposedOrientation?.let { latestProposedOrientation = it }
        if (motionEvent != null) {
            onMotionEvent(motionEvent)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val GRAVITY_SAMPLE_PERIOD_US = 50_000 // 20 Hz for instant tilt pre-lock
        private const val GYRO_SAMPLE_PERIOD_US = 50_000 // 20 Hz for crisp flat-desk yaw integration
        private const val ROTATION_SAMPLE_PERIOD_US = 100_000 // 10 Hz for 3D quaternion stillness
        private const val MIN_FEED_INTERVAL_MS = 50L
        private const val QUAT_WARMUP_MS = 300L
        private const val SENSOR_STALE_MS = 4_500L
    }
}
