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

    private val tracker = MotionSettlementTracker(settlementConfigProvider)

    private var registered = false
    private var usingRawAccel = false
    private var hasRotationSensorRegistered = false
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
    private var hasQuat = false

    private var lastFeedMs = 0L

    @Volatile
    var latestProposedOrientation: ScreenOrientation? = null
        private set

    fun start() {
        if (registered) return
        val gSensor = gravitySensor ?: accelSensor ?: return
        usingRawAccel = (gSensor.type == Sensor.TYPE_ACCELEROMETER)

        val rSensor = gameRotationSensor ?: rotationSensor
        hasFilterInit = false
        hasGravity = false
        hasQuat = false
        lastFeedMs = 0L
        startedAtMs = SystemClock.elapsedRealtime()
        tracker.reset()

        // 20 Hz gravity on hardware Sensor Hub catches fast tilts >250ms before OS gyroscope triggers;
        // 10 Hz rotation vector tracks 3D quaternion stillness with minimal power draw.
        val gOk = sensorManager.registerListener(this, gSensor, GRAVITY_SAMPLE_PERIOD_US)
        hasRotationSensorRegistered = if (rSensor != null) {
            sensorManager.registerListener(this, rSensor, ROTATION_SAMPLE_PERIOD_US)
        } else {
            false
        }
        registered = gOk || hasRotationSensorRegistered
    }

    fun stop() {
        if (!registered) return
        sensorManager.unregisterListener(this)
        registered = false
        hasRotationSensorRegistered = false
        tracker.reset()
    }

    /**
     * Locks the tracker's reference 3D anchor onto the current posture once a probe begins,
     * preventing repeated probes while resting still (even when gravity disagrees with screen).
     */
    fun acknowledgeAnchor() {
        tracker.acknowledgeAnchor()
    }

    override fun onSensorChanged(event: SensorEvent) {
        val nowMs = SystemClock.elapsedRealtime()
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
                lastQw = quatBuf[0]
                lastQx = quatBuf[1]
                lastQy = quatBuf[2]
                lastQz = quatBuf[3]
                hasQuat = true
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

        // Throttle combined 3D settlement evaluations to ~12.5 Hz max when both sensors fire together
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
            hasQuaternion = hasQuat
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
        private const val ROTATION_SAMPLE_PERIOD_US = 100_000 // 10 Hz for 3D quaternion stillness
        private const val MIN_FEED_INTERVAL_MS = 80L
        private const val QUAT_WARMUP_MS = 300L
    }
}
