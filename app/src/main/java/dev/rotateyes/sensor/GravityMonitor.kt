package dev.rotateyes.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.model.ScreenOrientation

/**
 * Low-power hardware sensor monitor using TYPE_GRAVITY (falling back to TYPE_ACCELEROMETER
 * with a simple low-pass filter when TYPE_GRAVITY is unavailable).
 */
class GravityMonitor(
    context: Context,
    private val currentOrientationProvider: () -> ScreenOrientation,
    private val allowReversePortraitProvider: () -> Boolean,
    private val switchThresholdProvider: () -> Float,
    private val onCandidateChanged: (ScreenOrientation) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gravitySensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var registered = false
    private var usingRawAccel = false

    // Low-pass filter state when falling back to raw accelerometer
    private var filteredX = 0f
    private var filteredY = 9.81f
    private var filteredZ = 0f
    private var hasFilterInit = false

    @Volatile
    var latestProposedOrientation: ScreenOrientation? = null
        private set

    fun start() {
        if (registered) return
        val sensor = gravitySensor ?: accelSensor ?: return
        usingRawAccel = (sensor.type == Sensor.TYPE_ACCELEROMETER)
        hasFilterInit = false
        // SENSOR_DELAY_NORMAL (~200ms) runs on Sensor Hub with microamp power draw
        registered = sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
    }

    fun stop() {
        if (!registered) return
        sensorManager.unregisterListener(this)
        registered = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        val gx: Float
        val gy: Float
        val gz: Float

        if (usingRawAccel) {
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
            gx = filteredX
            gy = filteredY
            gz = filteredZ
        } else {
            gx = event.values[0]
            gy = event.values[1]
            gz = event.values[2]
        }

        val reading = CoordinateMapper.computeGravityOrientation(
            gx = gx,
            gy = gy,
            gz = gz,
            currentOrientation = currentOrientationProvider(),
            allowReversePortrait = allowReversePortraitProvider(),
            switchThresholdDeg = switchThresholdProvider()
        )
        if (!reading.isFlat && reading.proposedOrientation != null) {
            latestProposedOrientation = reading.proposedOrientation
            onCandidateChanged(reading.proposedOrientation)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
