// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.motion.DeskEvidence
import dev.rotateyes.core.motion.MotionEvent
import dev.rotateyes.core.motion.MotionSettlementTracker
import dev.rotateyes.core.motion.PitchNudgeDetector
import dev.rotateyes.core.motion.SettlementConfig
import java.util.function.BooleanSupplier
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Hardware power tier for the Sensor Hub posture driver.
 */
enum class SensorPowerTier(val labelZh: String, val shortLabelZh: String, val shortLabelEn: String) {
    OFF("休眠断传", "息屏断传", "Off"),
    L1_ACCEL_CRUISE("L1 陀螺断电巡航", "L1陀螺休眠", "L1 Gyro Off"),
    L2_ACTIVE_6DOF("L2 6DoF 全速感知", "L2全速感知", "L2 6DoF")
}

/**
 * RAM-only snapshot of live sensor power-management efficiency in the current awake session.
 */
data class SensorPowerSnapshot(
    val tier: SensorPowerTier,
    val l1CruisePercent: Int,
    val l1WakeCount: Int,
    val gyroHardwareOff: Boolean,
    val activeFifoLatencyMs: Long
)

/**
 * Decide when to request accelerometer-only cruise and when to resume full motion sensing.
 */
internal object SensorSleepPolicy {
    // cos(2.5°) — matches MotionSettlementTracker.GYRO_DRIFT_MAX_GRAVITY_DEG
    const val WAKE_TILT_COS_THRESHOLD = 0.9990482f
    const val WAKE_LINEAR_IMPULSE_MPS2 = 1.15f
    const val WAKE_FLAT_Z_RATIO = 0.84f
    // Aligned monotonically with PassThroughGuard (resume <20° / pre-lock >=26°, |uZ| <0.68 / >=0.72,
    // bed >-0.65 / <=-0.72) so no posture band is ever trapped in a permanent 0% L1 deadzone.
    const val PASS_THROUGH_WAKE_TILT_DEG = 24f
    const val PASS_THROUGH_WAKE_ABS_Z = 0.70f
    const val PASS_THROUGH_WAKE_BED_Z = -0.68f
    const val ANCHOR_MAG_MIN_MPS2 = 9.3f
    const val ANCHOR_MAG_MAX_MPS2 = 10.3f
    const val INSTANT_WAKE_LINEAR_IMPULSE_MPS2 = 2.4f
    const val INSTANT_WAKE_TILT_COS_THRESHOLD = 0.99254615f // cos(7.0°)

    enum class WakeReason {
        NONE,
        FORCE_AWAKE,
        LINEAR_IMPULSE,
        RAW_TILT_DRIFT,
        FILTERED_TILT_DRIFT,
        NEAR_FLAT,
        PASS_THROUGH_BOUNDARY
    }

    fun evaluateRawL1Wake(
        forceAwake: Boolean,
        rawAx: Float,
        rawAy: Float,
        rawAz: Float,
        anchorUgX: Float,
        anchorUgY: Float,
        anchorUgZ: Float,
        anchorMag: Float,
        wakeTiltCosThreshold: Float = WAKE_TILT_COS_THRESHOLD,
        wakeLinearImpulseMps2: Float = WAKE_LINEAR_IMPULSE_MPS2
    ): WakeReason {
        if (forceAwake) return WakeReason.FORCE_AWAKE
        val rawMagSq = rawAx * rawAx + rawAy * rawAy + rawAz * rawAz
        if (!rawMagSq.isFinite() || rawMagSq < 1e-4f) return WakeReason.NONE
        val rawMag = sqrt(rawMagSq)
        val refMag = anchorMag.coerceIn(ANCHOR_MAG_MIN_MPS2, ANCHOR_MAG_MAX_MPS2)
        if (abs(rawMag - refMag) >= wakeLinearImpulseMps2) {
            return WakeReason.LINEAR_IMPULSE
        }
        val rux = rawAx / rawMag
        val ruy = rawAy / rawMag
        val ruz = (rawAz / rawMag).coerceIn(-1f, 1f)
        if (abs(ruz) >= WAKE_FLAT_Z_RATIO) {
            return WakeReason.NEAR_FLAT
        }
        val rawDot = rux * anchorUgX + ruy * anchorUgY + ruz * anchorUgZ
        if (rawDot <= wakeTiltCosThreshold) {
            return WakeReason.RAW_TILT_DRIFT
        }
        return WakeReason.NONE
    }

    /**
     * Distinguishes strong physical maneuvers (picking up / flipping phone -> instant 1-sample wake)
     * from brief single-sample keystroke micro-impulses (require 2 consecutive samples in L1 cruise).
     */
    fun isImmediateRawL1Wake(
        reason: WakeReason,
        rawAx: Float,
        rawAy: Float,
        rawAz: Float,
        anchorUgX: Float,
        anchorUgY: Float,
        anchorUgZ: Float,
        anchorMag: Float,
        wakeLinearImpulseMps2: Float = WAKE_LINEAR_IMPULSE_MPS2
    ): Boolean = when (reason) {
        WakeReason.NONE -> false
        WakeReason.FORCE_AWAKE, WakeReason.NEAR_FLAT, WakeReason.PASS_THROUGH_BOUNDARY,
        WakeReason.FILTERED_TILT_DRIFT -> true
        WakeReason.LINEAR_IMPULSE -> {
            val rawMag = sqrt((rawAx * rawAx + rawAy * rawAy + rawAz * rawAz).coerceAtLeast(1e-4f))
            val refMag = anchorMag.coerceIn(ANCHOR_MAG_MIN_MPS2, ANCHOR_MAG_MAX_MPS2)
            abs(rawMag - refMag) >= maxOf(wakeLinearImpulseMps2 * 1.85f, INSTANT_WAKE_LINEAR_IMPULSE_MPS2)
        }
        WakeReason.RAW_TILT_DRIFT -> {
            val rawMag = sqrt((rawAx * rawAx + rawAy * rawAy + rawAz * rawAz).coerceAtLeast(1e-4f))
            val dot = (rawAx / rawMag) * anchorUgX + (rawAy / rawMag) * anchorUgY + (rawAz / rawMag) * anchorUgZ
            dot <= INSTANT_WAKE_TILT_COS_THRESHOLD
        }
    }

    // This conflict previously woke the gyro on every first cruise sample. A short
    // nudge can finish before the first two gyro samples if we simply suppress it.
    // Tier 1 / Battery Saver (lowPowerCadence) prioritizes gyro-off battery cruise over
    // keeping 6DoF warm indefinitely during long side-lying reading sessions.
    fun needsConflictGyro(
        proposed: ScreenOrientation?,
        current: ScreenOrientation,
        tilt: Float,
        nudgeEnabled: Boolean,
        lowPowerCadence: Boolean = false
    ): Boolean = !lowPowerCadence &&
        nudgeEnabled &&
        proposed != null &&
        proposed != current &&
        tilt >= PASS_THROUGH_WAKE_TILT_DEG

    fun evaluateFilteredL1Wake(
        filteredUx: Float,
        filteredUy: Float,
        filteredUz: Float,
        anchorUgX: Float,
        anchorUgY: Float,
        anchorUgZ: Float,
        passThroughActive: Boolean,
        tiltFromCurrentDeg: Float,
        proposedGravity: ScreenOrientation?,
        currentOrientation: ScreenOrientation,
        unchangedMismatch: Boolean = false,
        wakeTiltCosThreshold: Float = WAKE_TILT_COS_THRESHOLD
    ): WakeReason {
        if (abs(filteredUz) >= WAKE_FLAT_Z_RATIO) return WakeReason.NEAR_FLAT
        val dot = filteredUx * anchorUgX + filteredUy * anchorUgY + filteredUz * anchorUgZ
        if (dot <= wakeTiltCosThreshold) return WakeReason.FILTERED_TILT_DRIFT
        if (passThroughActive && (
                tiltFromCurrentDeg >= PASS_THROUGH_WAKE_TILT_DEG ||
                    abs(filteredUz) >= PASS_THROUGH_WAKE_ABS_Z ||
                    filteredUz <= PASS_THROUGH_WAKE_BED_Z
                )
        ) {
            return WakeReason.PASS_THROUGH_BOUNDARY
        }
        if (!passThroughActive && !unchangedMismatch &&
            tiltFromCurrentDeg >= PASS_THROUGH_WAKE_TILT_DEG &&
            proposedGravity != null &&
            proposedGravity != currentOrientation
        ) {
            return WakeReason.FILTERED_TILT_DRIFT
        }
        return WakeReason.NONE
    }

    fun canEnterL1Sleep(
        allowL1Sleep: Boolean,
        keepAwake: Boolean,
        inWarmup: Boolean,
        trackerReady: Boolean,
        unitZ: Float,
        passThroughActive: Boolean,
        tiltFromCurrentDeg: Float
    ): Boolean {
        if (!allowL1Sleep || keepAwake || inWarmup || !trackerReady) return false
        if (abs(unitZ) >= WAKE_FLAT_Z_RATIO) return false
        if (passThroughActive && (
                tiltFromCurrentDeg >= PASS_THROUGH_WAKE_TILT_DEG ||
                    abs(unitZ) >= PASS_THROUGH_WAKE_ABS_Z ||
                    unitZ <= PASS_THROUGH_WAKE_BED_Z
                )
        ) {
            return false
        }
        return true
    }
}

/**
 * Registration, handovers and event processing share the service main looper (no custom
 * Handler). Releasing gyro-dependent subscriptions permits hardware sleep; other apps and
 * the device HAL determine actual power use and delivery latency.
 */
class GravityMonitor(
    context: Context,
    private val currentOrientationProvider: () -> ScreenOrientation,
    private val allowReversePortraitProvider: BooleanSupplier,
    private val switchThresholdProvider: SwitchThresholdProvider,
    private val settlementConfigProvider: () -> SettlementConfig = { SettlementConfig() },
    private val lowPowerCadenceProvider: () -> Boolean = { false },
    private val allowL1SleepProvider: () -> Boolean = { true },
    private val sleepProfileProvider: () -> SensitivityProfile = { SensitivityProfile.RESPONSIVE },
    private val keepAwakeProvider: () -> Boolean = { false },
    private val passThroughActiveProvider: () -> Boolean = { false },
    private val onLiveGravitySample: GravitySampleListener = GravitySampleListener { _, _, _, _, _ -> },
    private val onRestart: () -> Unit = {},
    private val disallowedOrientationProvider: (() -> ScreenOrientation?)? = null,
    private val onMotionEvent: (MotionEvent) -> Unit
) {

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
    var activePowerTier: SensorPowerTier = SensorPowerTier.OFF
        private set

    @Volatile
    var lastSensorEventAtMs: Long = 0L
        private set

    private val mainHandler: Handler? = Looper.getMainLooper()?.let { Handler(it) }
    private var usingRawAccel = false
    private var gravityHalSilentForSession = false
    private var startGeneration = 0L
    private var coldGravityFallback: Runnable? = null
    private var lastL1FifoAccepted = true
    // Separate listener identities make handovers transactional even on accelerometer-only
    // devices. A queued callback from a retired registration cannot enter a new session.
    private var activeFeed: Feed? = null
    private var bridgeFeed: Feed? = null
    private var bridgeDeadlineMs = 0L
    private var retryWakeAtMs = 0L
    private var sleepOrientation: ScreenOrientation? = null
    private var sleepProposal: ScreenOrientation? = null
    private var hasRotationSensorRegistered = false
    private var startedAtWallMs = 0L
    private var l2WarmupUntilWallMs = 0L
    private var activeBatchLatencyMs = 0L
    private var lastRawL1MicroWakeWallMs = 0L
    private var conflictGyroHoldSinceWallMs = 0L
    private var lastLiveFlatState = false

    // L1 sleep anchor (unit gravity + local calibrated magnitude)
    private var sleepAnchorUgX = 0f
    private var sleepAnchorUgY = 1f
    private var sleepAnchorUgZ = 0f
    private var sleepAnchorMag = 9.81f

    // RAM-only duty-cycle accounting for honest diagnostic visibility
    private var powerAccountingSinceWallMs = 0L
    private var totalAwakeMonitoredMs = 0L
    private var l1CruiseAccumulatedMs = 0L
    private var l1WakeCount = 0

    private val gravityClock = SensorSampleClock()
    private val quatClock = SensorSampleClock()
    private val gyroClock = SensorSampleClock()

    // Low-pass filter state when running on raw accelerometer (L1 cruise or accel-only device)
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
    private val rawImpulseScratch = CoordinateMapper.MutableGravityReading()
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

    private fun cancelColdGravityFallback() {
        coldGravityFallback?.let { mainHandler?.removeCallbacks(it) }
        coldGravityFallback = null
    }

    fun start() {
        if (isRegistered) return
        val gen = ++startGeneration
        cancelColdGravityFallback()
        val lowPower = lowPowerCadenceProvider()
        activeLowPowerCadence = lowPower
        val gravityPeriodUs = if (lowPower) LOW_POWER_GRAVITY_SAMPLE_PERIOD_US else GRAVITY_SAMPLE_PERIOD_US
        val rotationPeriodUs = if (lowPower) LOW_POWER_ROTATION_SAMPLE_PERIOD_US else ROTATION_SAMPLE_PERIOD_US
        val gyroPeriodUs = if (lowPower) LOW_POWER_GYRO_SAMPLE_PERIOD_US else GYRO_SAMPLE_PERIOD_US

        hasFilterInit = false
        gravityHalSilentForSession = false
        lastL1FifoAccepted = true
        retryWakeAtMs = 0L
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
        lastRawL1MicroWakeWallMs = 0L
        conflictGyroHoldSinceWallMs = 0L
        lastLiveFlatState = false
        val nowWall = SystemClock.elapsedRealtime()
        startedAtWallMs = nowWall
        l2WarmupUntilWallMs = nowWall + L2_STARTUP_WARMUP_MS
        activeBatchLatencyMs = 0L
        powerAccountingSinceWallMs = nowWall
        tracker.reset()
        deskEvidence.reset()

        // Gravity is required. A working gyroscope alone cannot drive the tracker.
        val feed = Feed()
        usingRawAccel = !feed.register(gravitySensor, gravityPeriodUs)
        if (usingRawAccel && !feed.register(accelSensor, gravityPeriodUs)) return
        activeFeed = feed
        isRegistered = true
        activePowerTier = SensorPowerTier.L2_ACTIVE_6DOF
        hasRotationSensorRegistered = feed.register(gameRotationSensor, rotationPeriodUs) ||
            feed.register(rotationSensor, rotationPeriodUs)
        feed.register(gyroSensor, gyroPeriodUs)

        // Issue #1 Item #9: If TYPE_GRAVITY registered successfully on cold start but the OEM HAL
        // never delivers a single gravity sample within HANDOVER_TIMEOUT_MS (500ms), fall back to
        // raw accelerometer instead of stalling until the 25-45s interactive watchdog restarts.
        if (!usingRawAccel && accelSensor != null) {
            val fallback = Runnable {
                coldGravityFallback = null
                if (!isRegistered || startGeneration != gen || usingRawAccel ||
                    activePowerTier != SensorPowerTier.L2_ACTIVE_6DOF || lastSensorEventAtMs != 0L
                ) {
                    return@Runnable
                }
                recoverMissingGravity(SystemClock.elapsedRealtime())
            }
            coldGravityFallback = fallback
            mainHandler?.postDelayed(fallback, HANDOVER_TIMEOUT_MS)
        }
    }

    private inner class Feed : SensorEventListener {
        var latencyMs = 0L
            private set

        fun register(sensor: Sensor?, periodUs: Int, maxReportLatencyUs: Int = 0): Boolean {
            if (sensor == null) return false
            if (maxReportLatencyUs > 0 && sensor.fifoMaxEventCount > 0) {
                val batched = try {
                    sensorManager.registerListener(this, sensor, periodUs, maxReportLatencyUs)
                } catch (_: RuntimeException) {
                    false
                }
                if (batched) {
                    latencyMs = maxReportLatencyUs / 1_000L
                    return true
                }
            }
            return try {
                sensorManager.registerListener(this, sensor, periodUs)
            } catch (_: RuntimeException) {
                false
            }
        }

        fun close() {
            runCatching { sensorManager.unregisterListener(this) }
        }

        override fun onSensorChanged(event: SensorEvent) {
            if (this === activeFeed || this === bridgeFeed) processEvent(this, event)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private fun finishBridge() {
        val old = bridgeFeed ?: return
        bridgeFeed = null
        old.close()
    }

    fun stop() {
        startGeneration++
        cancelColdGravityFallback()
        if (!isRegistered) return
        accumulatePowerDuration(SystemClock.elapsedRealtime())
        isRegistered = false
        gravityHalSilentForSession = false
        lastL1FifoAccepted = true
        activePowerTier = SensorPowerTier.OFF
        activeBatchLatencyMs = 0L
        finishBridge()
        val old = activeFeed
        activeFeed = null
        old?.close()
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
        lastRawL1MicroWakeWallMs = 0L
        conflictGyroHoldSinceWallMs = 0L
        lastLiveFlatState = false
        tracker.reset()
        deskEvidence.reset()
    }

    /**
     * Resets LPF, motion tracker, and posture latches when a foldable swaps physical panels
     * so OEM Sensor HAL axis flips (outer <-> inner) never inject a fake 90°–180° motion spike.
     */
    fun onPanelSwapped() {
        hasFilterInit = false
        lastLiveFlatState = false
        lastRawL1MicroWakeWallMs = 0L
        conflictGyroHoldSinceWallMs = 0L
        gyroWindow.resetAll()
        latestProposedOrientation = null
        tracker.reset()
        deskEvidence.reset()
    }

    fun hasFreshFaceUpDesk(): Boolean = isRegistered &&
        deskEvidence.isFresh(SystemClock.elapsedRealtime(), maxAgeMs = activeBatchLatencyMs + DESK_EVIDENCE_EXTRA_AGE_MS)

    fun clearDeskEvidence() = deskEvidence.reset()

    fun isSensorStreamStale(
        nowMs: Long = SystemClock.elapsedRealtime(),
        maxSilenceMs: Long = SENSOR_STALE_MS
    ): Boolean {
        if (!isRegistered) return true
        val effectiveLimit = maxOf(maxSilenceMs, activeBatchLatencyMs * 4L + 2_000L)
        val ref = if (lastSensorEventAtMs > 0L) lastSensorEventAtMs else startedAtWallMs
        return ref > 0L && (nowMs - ref) > effectiveLimit
    }

    fun forceRestart() {
        val wasSilent = gravityHalSilentForSession
        deskEvidence.reset()
        onRestart()
        stop()
        gravityHalSilentForSession = wasSilent
        start()
    }

    /**
     * Re-registers or adjusts L1/L2 parameters seamlessly when the user switches sensitivity tiers
     * (or Battery Saver overlays Tier 1 POWER_SAVER) while monitoring is active.
     */
    fun syncPowerProfile(profile: SensitivityProfile) {
        if (!isRegistered) return
        if (activeLowPowerCadence != profile.lowPowerSensorCadence) {
            forceRestart()
            return
        }
        if (!profile.allowL1SensorSleep) {
            wakeToActive(warmupMs = 0L)
            return
        }
        if (activePowerTier == SensorPowerTier.L1_ACCEL_CRUISE) {
            val targetFifoUs = if (passThroughActiveProvider()) 0 else profile.l1FifoMaxLatencyUs
            val expectedLatencyMs = if (targetFifoUs > 0 && (accelSensor?.fifoMaxEventCount ?: 0) > 0) {
                targetFifoUs / 1_000L
            } else {
                0L
            }
            val halRefusedFifo = activeBatchLatencyMs == 0L && expectedLatencyMs > 0L && !lastL1FifoAccepted
            if (activeBatchLatencyMs != expectedLatencyMs && !halRefusedFifo) {
                wakeToActive(warmupMs = profile.l2WakeHoldMs)
            }
        }
    }

    /**
     * Explicitly wakes L1 stationary cruise back to full 6-DoF L2 without wiping the tracker anchor
     * (used on fold/unfold, app switch, or switching into Tier 5 EXTREME; never called by watchdog).
     */
    fun wakeToActive(warmupMs: Long = sleepProfileProvider().l2WakeHoldMs) {
        if (!isRegistered) return
        val nowWall = SystemClock.elapsedRealtime()
        l2WarmupUntilWallMs = maxOf(l2WarmupUntilWallMs, nowWall + warmupMs)
        if (activePowerTier == SensorPowerTier.L1_ACCEL_CRUISE) {
            wakeFromL1ToL2(nowWall)
        }
    }

    /**
     * Locks the tracker's reference 3D anchor onto the current posture once a probe begins,
     * preventing repeated probes while resting still (even when gravity disagrees with screen).
     */
    fun acknowledgeAnchor() {
        tracker.acknowledgeAnchor()
    }

    fun powerSnapshot(nowWallMs: Long = SystemClock.elapsedRealtime()): SensorPowerSnapshot {
        var totalMs = totalAwakeMonitoredMs
        var l1Ms = l1CruiseAccumulatedMs
        if (isRegistered && powerAccountingSinceWallMs > 0L && nowWallMs > powerAccountingSinceWallMs) {
            val delta = nowWallMs - powerAccountingSinceWallMs
            totalMs += delta
            if (activePowerTier == SensorPowerTier.L1_ACCEL_CRUISE) l1Ms += delta
        }
        val pct = if (totalMs > 0L) ((l1Ms * 100L) / totalMs).toInt().coerceIn(0, 100) else 0
        return SensorPowerSnapshot(
            tier = activePowerTier,
            l1CruisePercent = pct,
            l1WakeCount = l1WakeCount,
            gyroHardwareOff = activePowerTier != SensorPowerTier.L2_ACTIVE_6DOF,
            activeFifoLatencyMs = activeBatchLatencyMs
        )
    }

    private fun accumulatePowerDuration(nowWallMs: Long) {
        if (isRegistered && powerAccountingSinceWallMs > 0L && nowWallMs > powerAccountingSinceWallMs) {
            val delta = nowWallMs - powerAccountingSinceWallMs
            totalAwakeMonitoredMs += delta
            if (activePowerTier == SensorPowerTier.L1_ACCEL_CRUISE) {
                l1CruiseAccumulatedMs += delta
            }
        }
        powerAccountingSinceWallMs = nowWallMs
    }

    private fun enterL1Cruise(
        wallNowMs: Long, unitX: Float, unitY: Float, unitZ: Float, mag: Float,
        orientation: ScreenOrientation,
        profile: SensitivityProfile
    ) {
        if (!isRegistered || activePowerTier != SensorPowerTier.L2_ACTIVE_6DOF) return
        val accel = accelSensor ?: return
        val next = Feed()
        // Never batch L1 accelerometer samples in hardware FIFO while native AUTO=1 pass-through
        // is active: 160-240ms batching lag directly delays tilt pre-lock against WindowManager.
        val requestedFifoUs = if (passThroughActiveProvider()) 0 else profile.l1FifoMaxLatencyUs
        if (!next.register(accel, L1_ACCEL_SAMPLE_PERIOD_US, requestedFifoUs)) {
            // Do not retry a rejected registration every sample or lose a raw-only stream.
            l2WarmupUntilWallMs = wallNowMs + profile.l2WakeHoldMs.coerceAtLeast(1_500L)
            return
        }
        cancelColdGravityFallback()
        val old = activeFeed
        activeFeed = next
        old?.close()
        accumulatePowerDuration(wallNowMs)
        activePowerTier = SensorPowerTier.L1_ACCEL_CRUISE
        activeBatchLatencyMs = next.latencyMs
        lastL1FifoAccepted = requestedFifoUs <= 0 || next.latencyMs > 0L
        hasRotationSensorRegistered = false
        sleepOrientation = orientation
        sleepProposal = latestProposedOrientation

        // Seamless LPF seeding from exact current gravity prevents any step jump on the first accel sample.
        filteredX = lastGx
        filteredY = lastGy
        filteredZ = lastGz
        hasFilterInit = true
        lastAccelMs = gravityClock.timeMs
        sleepAnchorUgX = unitX
        sleepAnchorUgY = unitY
        sleepAnchorUgZ = unitZ
        sleepAnchorMag = mag.coerceIn(SensorSleepPolicy.ANCHOR_MAG_MIN_MPS2, SensorSleepPolicy.ANCHOR_MAG_MAX_MPS2)

        // Clear gyro/quat references so waking back to L2 cleanly adopts the new GAME_ROTATION_VECTOR yaw frame.
        hasGyro = false
        lastGyroWallMs = 0L
        hasQuat = false
        lastQuatWallMs = 0L
        gyroWindow.resetAll()
        gyroClock.reset()
        quatClock.reset()
        tracker.onGyroGap()
        tracker.clearQuaternionReference()
    }

    private fun wakeFromL1ToL2(wallNowMs: Long) {
        if (!isRegistered || activePowerTier != SensorPowerTier.L1_ACCEL_CRUISE) return
        val profile = sleepProfileProvider()
        val wakeHoldMs = profile.l2WakeHoldMs
        val lowPower = activeLowPowerCadence
        val gravityPeriodUs = if (lowPower) LOW_POWER_GRAVITY_SAMPLE_PERIOD_US else GRAVITY_SAMPLE_PERIOD_US
        val rotationPeriodUs = if (lowPower) LOW_POWER_ROTATION_SAMPLE_PERIOD_US else ROTATION_SAMPLE_PERIOD_US
        val gyroPeriodUs = if (lowPower) LOW_POWER_GYRO_SAMPLE_PERIOD_US else GYRO_SAMPLE_PERIOD_US

        if (wallNowMs < retryWakeAtMs) return
        val next = Feed()
        val gravityReady = !gravityHalSilentForSession && next.register(gravitySensor, gravityPeriodUs)
        if (!gravityReady && !next.register(accelSensor, gravityPeriodUs)) {
            // Keep the last working source. The next eligible sample retries the transition.
            retryWakeAtMs = wallNowMs + HANDOVER_TIMEOUT_MS
            l2WarmupUntilWallMs = maxOf(l2WarmupUntilWallMs, wallNowMs + wakeHoldMs.coerceAtLeast(1_500L))
            return
        }
        retryWakeAtMs = 0L
        accumulatePowerDuration(wallNowMs)
        activePowerTier = SensorPowerTier.L2_ACTIVE_6DOF
        activeBatchLatencyMs = 0L
        l1WakeCount++
        l2WarmupUntilWallMs = maxOf(l2WarmupUntilWallMs, wallNowMs + wakeHoldMs)

        val old = activeFeed
        activeFeed = next
        usingRawAccel = !gravityReady
        if (gravityReady) {
            // Keep the accelerometer (including queued FIFO samples) until usable gravity.
            bridgeFeed = old
            bridgeDeadlineMs = wallNowMs + HANDOVER_TIMEOUT_MS
        } else {
            old?.close()
        }
        hasRotationSensorRegistered = next.register(gameRotationSensor, rotationPeriodUs) ||
            next.register(rotationSensor, rotationPeriodUs)
        next.register(gyroSensor, gyroPeriodUs)
    }

    private fun recoverMissingGravity(wallNowMs: Long) {
        val feed = activeFeed ?: return
        val period = if (activeLowPowerCadence) LOW_POWER_GRAVITY_SAMPLE_PERIOD_US else GRAVITY_SAMPLE_PERIOD_US
        if (feed.register(accelSensor, period)) {
            usingRawAccel = true
            gravityHalSilentForSession = true
            gravitySensor?.let { runCatching { sensorManager.unregisterListener(feed, it) } }
            finishBridge()
        } else {
            bridgeDeadlineMs = wallNowMs + sleepProfileProvider().l2WakeHoldMs.coerceAtLeast(1_500L)
        }
    }

    fun diagnosticSummary(english: Boolean = false): String {
        if (!isRegistered) return if (english) "Sensors paused (screen-off sleep)" else "传感器已暂停（息屏休眠）"
        val snap = powerSnapshot()
        if (english) {
            val liveTag = if (isSensorStreamStale()) "⚠No callbacks" else snap.tier.shortLabelEn
            val rateTag = when {
                activePowerTier == SensorPowerTier.L1_ACCEL_CRUISE ->
                    if (snap.activeFifoLatencyMs > 0L) "FIFO ${snap.activeFifoLatencyMs}ms" else "12Hz Accel"
                activeLowPowerCadence -> "12Hz Eco"
                else -> "20Hz"
            }
            val qTag = if (hasQuat) "Quat✓" else "Quat✗"
            val gTag = if (hasGyro) "Gyro✓" else "Gyro Off"
            val flatTag = if (tracker.lastObservedIsFlat) "Flat" else "Upright"
            return "$liveTag ($rateTag · L1 ${snap.l1CruisePercent}%) · $qTag · $gTag · $flatTag · Δ3D=${"%.0f".format(java.util.Locale.US, tracker.lastObservedDelta3DDeg)}° · Yaw=${"%.0f".format(java.util.Locale.US, tracker.lastObservedYawDeg)}°"
        }
        val liveTag = if (isSensorStreamStale()) "⚠无回调" else snap.tier.shortLabelZh
        val rateTag = when {
            activePowerTier == SensorPowerTier.L1_ACCEL_CRUISE ->
                if (snap.activeFifoLatencyMs > 0L) "FIFO${snap.activeFifoLatencyMs}ms" else "12Hz仅加计"
            activeLowPowerCadence -> "12Hz省电"
            else -> "20Hz"
        }
        val qTag = if (hasQuat) "四元数✓" else "四元数✗"
        val gTag = if (hasGyro) "陀螺✓" else "陀螺休眠"
        val flatTag = if (tracker.lastObservedIsFlat) "平放" else "立持"
        return "$liveTag($rateTag·巡航${snap.l1CruisePercent}%) · $qTag · $gTag · $flatTag · Δ3D=${"%.0f".format(java.util.Locale.US, tracker.lastObservedDelta3DDeg)}° · 水平=${"%.0f".format(java.util.Locale.US, tracker.lastObservedYawDeg)}°"
    }

    private fun processEvent(feed: Feed, event: SensorEvent) {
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
        var wokeByLinearImpulse = false
        var rawImpulseAx = 0f
        var rawImpulseAy = 0f
        var rawImpulseAz = 0f
        when (type) {
            Sensor.TYPE_GRAVITY -> {
                if (activePowerTier == SensorPowerTier.L1_ACCEL_CRUISE || usingRawAccel) return
                val gx = event.values[0]
                val gy = event.values[1]
                val gz = event.values[2]
                val normSq = gx * gx + gy * gy + gz * gz
                if (!normSq.isFinite() || normSq < 1e-6f) {
                    deskEvidence.reset()
                    return
                }
                if (!gravityClock.advance(event.timestamp, wallNowMs, source = type)) return
                cancelColdGravityFallback()
                if (bridgeFeed != null) finishBridge()
                lastGx = gx
                lastGy = gy
                lastGz = gz
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val acceptAccel = activePowerTier == SensorPowerTier.L1_ACCEL_CRUISE ||
                    usingRawAccel || feed === bridgeFeed
                if (!acceptAccel || !gravityClock.advance(event.timestamp, wallNowMs, source = type)) return
                if (feed === bridgeFeed && wallNowMs >= bridgeDeadlineMs) {
                    recoverMissingGravity(wallNowMs)
                }

                // Evaluate raw pickup/flick/tilt/flat wake triggers BEFORE LPF and BEFORE minFeedIntervalMs!
                // Distinguish strong physical maneuvers (instant 1-sample wake) from brief single-sample
                // keystroke micro-impulses (require 2 consecutive samples within 320ms) so typing on a
                // wide foldable no longer collapses L1 cruise to 2%.
                if (activePowerTier == SensorPowerTier.L1_ACCEL_CRUISE) {
                    val wakeProfile = sleepProfileProvider()
                    val rawWake = SensorSleepPolicy.evaluateRawL1Wake(
                        forceAwake = !allowL1SleepProvider() || !wakeProfile.allowL1SensorSleep ||
                            keepAwakeProvider() || wallNowMs < l2WarmupUntilWallMs ||
                            (passThroughActiveProvider() && activeBatchLatencyMs > 0L),
                        rawAx = event.values[0],
                        rawAy = event.values[1],
                        rawAz = event.values[2],
                        anchorUgX = sleepAnchorUgX,
                        anchorUgY = sleepAnchorUgY,
                        anchorUgZ = sleepAnchorUgZ,
                        anchorMag = sleepAnchorMag,
                        wakeTiltCosThreshold = wakeProfile.l1WakeTiltCosThreshold,
                        wakeLinearImpulseMps2 = wakeProfile.l1WakeLinearImpulseMps2
                    )
                    if (rawWake != SensorSleepPolicy.WakeReason.NONE) {
                        val immediate = SensorSleepPolicy.isImmediateRawL1Wake(
                            reason = rawWake,
                            rawAx = event.values[0],
                            rawAy = event.values[1],
                            rawAz = event.values[2],
                            anchorUgX = sleepAnchorUgX,
                            anchorUgY = sleepAnchorUgY,
                            anchorUgZ = sleepAnchorUgZ,
                            anchorMag = sleepAnchorMag,
                            wakeLinearImpulseMps2 = wakeProfile.l1WakeLinearImpulseMps2
                        )
                        val confirmed = immediate || (lastRawL1MicroWakeWallMs > 0L &&
                            (wallNowMs - lastRawL1MicroWakeWallMs) in 1L..L1_MICRO_WAKE_CONFIRM_WINDOW_MS)
                        if (confirmed) {
                            lastRawL1MicroWakeWallMs = 0L
                            wokeByLinearImpulse = rawWake == SensorSleepPolicy.WakeReason.LINEAR_IMPULSE
                            if (wokeByLinearImpulse) {
                                rawImpulseAx = event.values[0]
                                rawImpulseAy = event.values[1]
                                rawImpulseAz = event.values[2]
                            }
                            wakeFromL1ToL2(wallNowMs)
                        } else {
                            lastRawL1MicroWakeWallMs = wallNowMs
                        }
                    } else if (lastRawL1MicroWakeWallMs > 0L &&
                        (wallNowMs - lastRawL1MicroWakeWallMs) > L1_MICRO_WAKE_CONFIRM_WINDOW_MS
                    ) {
                        lastRawL1MicroWakeWallMs = 0L
                    }
                }

                val sampleTime = gravityClock.timeMs
                if (!hasFilterInit) {
                    filteredX = event.values[0]
                    filteredY = event.values[1]
                    filteredZ = event.values[2]
                    hasFilterInit = true
                } else if (!wokeByLinearImpulse || usingRawAccel) {
                    // dt-aware low-pass filter keeps cutoff frequency invariant even when another app
                    // raises accelerometer delivery to 200-400 Hz. Skip corrupting LPF on transient
                    // shock samples when TYPE_GRAVITY is waking immediately to take over.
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
                if (activePowerTier == SensorPowerTier.L1_ACCEL_CRUISE) return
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
                if (!qw.isFinite() || abs(normSq - 1f) > 0.2f) {
                    qw = sqrt((1f - xyzSq).coerceAtLeast(0f))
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
                if (activePowerTier == SensorPowerTier.L1_ACCEL_CRUISE) return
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

        fun resolveDisallowedOrientation(): ScreenOrientation? =
            if (disallowedOrientationProvider != null) {
                disallowedOrientationProvider.invoke()
            } else if (!allowReversePortraitProvider.asBoolean) {
                ScreenOrientation.REVERSE_PORTRAIT
            } else {
                null
            }

        fun dispatchRawImpulsePassThroughSample(curOrient: ScreenOrientation): Boolean {
            val rawMagSq = rawImpulseAx * rawImpulseAx + rawImpulseAy * rawImpulseAy + rawImpulseAz * rawImpulseAz
            if (!rawMagSq.isFinite() || rawMagSq < 1e-4f) return false
            val rawMag = sqrt(rawMagSq)
            val disallowed = resolveDisallowedOrientation()
            CoordinateMapper.computeGravityOrientationInto(
                gx = rawImpulseAx,
                gy = rawImpulseAy,
                gz = rawImpulseAz,
                currentOrientation = curOrient,
                allowReversePortrait = disallowed == null,
                out = rawImpulseScratch,
                switchThresholdDeg = switchThresholdProvider.degrees(),
                wasFlat = lastLiveFlatState,
                disallowedOrientation = disallowed
            )
            onLiveGravitySample.onSample(
                rawImpulseScratch.tiltFromCurrentDeg,
                rawImpulseScratch.isFlat,
                rawImpulseScratch.proposedOrientation,
                rawImpulseScratch.continuousCcwDeg,
                (rawImpulseAz / rawMag).coerceIn(-1f, 1f)
            )
            return true
        }

        // Pre-throttle BEFORE orientation math & FSM callback so 100-400 Hz co-subscribers
        // cannot multiply CPU wakeups or main-thread work.
        val minFeedIntervalMs = if (activeLowPowerCadence || activePowerTier == SensorPowerTier.L1_ACCEL_CRUISE) {
            LOW_POWER_MIN_FEED_INTERVAL_MS
        } else {
            MIN_FEED_INTERVAL_MS
        }
        if (lastFeedMs != 0L && (sampleMs - lastFeedMs) < minFeedIntervalMs) {
            if (wokeByLinearImpulse && passThroughActiveProvider()) {
                dispatchRawImpulsePassThroughSample(currentOrientationProvider())
            }
            return
        }

        if (hasQuat && (wallNowMs - lastQuatWallMs) > QUAT_MAX_AGE_MS) hasQuat = false
        if (hasGyro && (wallNowMs - lastGyroWallMs) > GYRO_MAX_AGE_MS) {
            hasGyro = false
            gyroWindow.resetAll()
        }

        val curOrient = currentOrientationProvider()
        val disallowedOrientation = resolveDisallowedOrientation()
        CoordinateMapper.computeGravityOrientationInto(
            gx = lastGx,
            gy = lastGy,
            gz = lastGz,
            currentOrientation = curOrient,
            allowReversePortrait = disallowedOrientation == null,
            out = gravityScratch,
            switchThresholdDeg = switchThresholdProvider.degrees(),
            wasFlat = lastLiveFlatState,
            disallowedOrientation = disallowedOrientation
        )
        lastLiveFlatState = gravityScratch.isFlat
        latestProposedOrientation = gravityScratch.proposedOrientation
        deskEvidence.accept(
            nowMs = wallNowMs,
            flat = gravityScratch.isFlat,
            gz = lastGz,
            maxAgeMs = activeBatchLatencyMs + DESK_EVIDENCE_EXTRA_AGE_MS
        )
        val mag = sqrt(magnitudeSquared)
        val unitX = lastGx / mag
        val unitY = lastGy / mag
        val unitZ = (lastGz / mag).coerceIn(-1f, 1f)
        val passThroughActive = passThroughActiveProvider()

        val sleepProfile = sleepProfileProvider()
        val hasRawConflictGyro = gyroSensor != null &&
            gravityScratch.proposedOrientation != curOrient &&
            SensorSleepPolicy.needsConflictGyro(
                proposed = gravityScratch.proposedOrientation,
                current = curOrient,
                tilt = gravityScratch.tiltFromCurrentDeg,
                nudgeEnabled = settlementConfigProvider().pitchNudge.enabled && sleepProfile.preserveConflictGyro,
                lowPowerCadence = activeLowPowerCadence
            )
        if (!hasRawConflictGyro) {
            conflictGyroHoldSinceWallMs = 0L
        } else if (conflictGyroHoldSinceWallMs == 0L) {
            conflictGyroHoldSinceWallMs = wallNowMs
        }
        // Keep 6DoF gyro warm for a bounded window (15s) after a conflict begins or motion settles,
        // then release cleanly into L1 gyro-off cruise during long stationary side-lying reading!
        fun preserveGesture(): Boolean = hasRawConflictGyro &&
            conflictGyroHoldSinceWallMs > 0L &&
            (wallNowMs - conflictGyroHoldSinceWallMs) < CONFLICT_GYRO_MAX_HOLD_MS

        // Secondary L1 wake check on filtered posture & pass-through proximity before feeding FSM.
        if (activePowerTier == SensorPowerTier.L1_ACCEL_CRUISE) {
            val filteredWake = SensorSleepPolicy.evaluateFilteredL1Wake(
                filteredUx = unitX,
                filteredUy = unitY,
                filteredUz = unitZ,
                anchorUgX = sleepAnchorUgX,
                anchorUgY = sleepAnchorUgY,
                anchorUgZ = sleepAnchorUgZ,
                passThroughActive = passThroughActive,
                tiltFromCurrentDeg = gravityScratch.tiltFromCurrentDeg,
                proposedGravity = gravityScratch.proposedOrientation,
                currentOrientation = curOrient,
                // An intentional face lock can disagree with gravity for the entire rest.
                // Wake on a new conflict, not the same one on every first cruise sample.
                unchangedMismatch = curOrient == sleepOrientation &&
                    gravityScratch.proposedOrientation == sleepProposal && !preserveGesture(),
                wakeTiltCosThreshold = sleepProfile.l1WakeTiltCosThreshold
            )
            if (filteredWake != SensorSleepPolicy.WakeReason.NONE) {
                wakeFromL1ToL2(wallNowMs)
            }
        }

        val currentFeed = activeFeed
        val dispatchedImpulse = wokeByLinearImpulse && passThroughActive &&
            dispatchRawImpulsePassThroughSample(curOrient)
        if (!dispatchedImpulse) {
            onLiveGravitySample.onSample(
                gravityScratch.tiltFromCurrentDeg,
                gravityScratch.isFlat,
                gravityScratch.proposedOrientation,
                gravityScratch.continuousCcwDeg,
                unitZ
            )
        }

        // A synchronous state transition can stop/restart the monitor during the callback.
        if (!isRegistered || activeFeed !== currentFeed) return

        // Wait briefly for the first quaternion sample ONLY on cold start (never after L1 -> L2 wake).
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
            if (hasRawConflictGyro) conflictGyroHoldSinceWallMs = wallNowMs
            onMotionEvent(motionEvent)
            return
        }

        // Drop cleanly into L1 stationary cruise (powering down MEMS gyroscope) once the device
        // has rested steadily in a non-flat posture outside warmup and active FSM guards.
        if (activePowerTier == SensorPowerTier.L2_ACTIVE_6DOF &&
            bridgeFeed == null && accelSensor != null &&
            SensorSleepPolicy.canEnterL1Sleep(
                allowL1Sleep = allowL1SleepProvider() && sleepProfile.allowL1SensorSleep,
                keepAwake = keepAwakeProvider(),
                inWarmup = wallNowMs < l2WarmupUntilWallMs,
                trackerReady = tracker.isReadyForSensorSleep(sampleMs, sleepProfile.l1EnterStillMs),
                unitZ = unitZ,
                passThroughActive = passThroughActive,
                tiltFromCurrentDeg = gravityScratch.tiltFromCurrentDeg
            ) && !preserveGesture()
        ) {
            enterL1Cruise(wallNowMs, unitX, unitY, unitZ, mag, curOrient, sleepProfile)
        }
    }

    companion object {
        private const val HANDOVER_TIMEOUT_MS = 500L
        private const val GRAVITY_SAMPLE_PERIOD_US = 50_000 // 20 Hz for instant tilt pre-lock
        private const val GYRO_SAMPLE_PERIOD_US = 50_000 // 20 Hz for crisp flat-desk yaw integration
        private const val ROTATION_SAMPLE_PERIOD_US = 50_000 // 20 Hz aligned with gravity/gyro to eliminate settle tail lag
        private const val LOW_POWER_GRAVITY_SAMPLE_PERIOD_US = 80_000 // 12.5 Hz power-saver cadence
        private const val LOW_POWER_GYRO_SAMPLE_PERIOD_US = 80_000 // 12.5 Hz power-saver gyro cadence
        private const val LOW_POWER_ROTATION_SAMPLE_PERIOD_US = 100_000 // 10 Hz power-saver quaternion cadence
        private const val L1_ACCEL_SAMPLE_PERIOD_US = 80_000 // 12.5 Hz accel-only cruise
        private const val L2_STARTUP_WARMUP_MS = 3_500L
        private const val L1_MICRO_WAKE_CONFIRM_WINDOW_MS = 320L
        private const val CONFLICT_GYRO_MAX_HOLD_MS = 15_000L
        private const val DESK_EVIDENCE_EXTRA_AGE_MS = 160L
        private const val MIN_FEED_INTERVAL_MS = 45L
        private const val LOW_POWER_MIN_FEED_INTERVAL_MS = 70L
        private const val QUAT_MIN_INTERVAL_MS = 42L
        private const val LOW_POWER_QUAT_MIN_INTERVAL_MS = 85L
        private const val RAW_ACCEL_LPF_TAU_MS = 180f
        private const val GYRO_MAX_AGE_MS = 180L
        private const val QUAT_MAX_AGE_MS = 1_200L
        private const val QUAT_WARMUP_MS = 120L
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
    private var previousSource = 0

    fun reset() {
        timeMs = 0L
        previousRawMs = -1L
        previousSource = 0
    }

    // Only an accepted sample can switch clock domains. Registration can precede delivery
    // by several buffered samples from the previous source, including the wake trigger.
    fun advance(timestampNs: Long, wallMs: Long, minIntervalMs: Long = 0L, source: Int = 0): Boolean {
        val hardware = timestampNs > 0L
        val raw = GravityMonitor.resolveSampleTimestampMs(timestampNs, wallMs)
        if (previousRawMs < 0L) {
            timeMs = raw
        } else if (hardware != usingHardware) {
            timeMs += (wallMs - previousWallMs).coerceAtLeast(1L)
        } else if (previousSource != source) {
            val delta = raw - previousRawMs
            if (delta in 1L..2_000L) {
                if (delta < minIntervalMs) return false
                timeMs += delta
            } else {
                val wallDelta = (wallMs - previousWallMs).coerceAtLeast(1L)
                if (wallDelta < minIntervalMs) return false
                timeMs += wallDelta
            }
        } else {
            val delta = raw - previousRawMs
            if (delta <= 0L || delta < minIntervalMs) return false
            timeMs += delta
        }
        previousSource = source
        usingHardware = hardware
        previousRawMs = raw
        previousWallMs = wallMs
        return true
    }
}
