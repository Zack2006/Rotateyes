// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.Trace
import android.util.Range
import android.util.Size
import dev.rotateyes.core.model.DisplayFoldProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

enum class PhysicalCameraIdSource {
    EXACT,
    INHERITED,
    UNKNOWN
}

/**
 * Self-contained YUV_420_888 frame copied into memory so the Camera2 session can be closed
 * immediately before running inference (minimizing camera-active duration & green privacy dot).
 */
data class CapturedYuvFrame(
    val cameraId: String,
    val width: Int,
    val height: Int,
    val sensorOrientationDeg: Int,
    val yPlane: ByteArray,
    val uPlane: ByteArray,
    val vPlane: ByteArray,
    val yRowStride: Int,
    val uvRowStride: Int,
    val uvPixelStride: Int,
    val captureDurationMs: Long,
    val exposureTimeNs: Long? = null,
    val iso: Int? = null,
    val activePhysicalCameraId: String? = null,
    val halRotateAndCropMode: Int? = null,
    val rawSensorOrientationDeg: Int = sensorOrientationDeg,
    val physicalCameraIdSource: PhysicalCameraIdSource = if (activePhysicalCameraId != null) {
        PhysicalCameraIdSource.EXACT
    } else {
        PhysicalCameraIdSource.UNKNOWN
    }
) {
    fun clear() {
        yPlane.fill(0)
        uPlane.fill(0)
        vPlane.fill(0)
    }
}

internal const val HAL_ROTATE_AND_CROP_NONE = 0
internal const val HAL_ROTATE_AND_CROP_90 = 1
internal const val HAL_ROTATE_AND_CROP_180 = 2
internal const val HAL_ROTATE_AND_CROP_270 = 3
internal const val HAL_ROTATE_AND_CROP_AUTO = 4

/**
 * Compensates [rawSensorOrientationDeg] when an Android 12+ Camera2 HAL reports a non-zero
 * `CaptureResult.SCALER_ROTATE_AND_CROP` rotation (90°/180°/270° clockwise already applied to
 * the output buffer). Requesting `SCALER_ROTATE_AND_CROP_NONE` prevents HAL cropping/rotation
 * on compliant devices, and this guard protects against OEM HALs that still override it.
 */
internal fun resolveEffectiveSensorOrientationDeg(
    rawSensorOrientationDeg: Int,
    halRotateAndCropMode: Int?
): Int {
    val halCwDeg = when (halRotateAndCropMode) {
        HAL_ROTATE_AND_CROP_90 -> 90
        HAL_ROTATE_AND_CROP_180 -> 180
        HAL_ROTATE_AND_CROP_270 -> 270
        else -> 0
    }
    return (((rawSensorOrientationDeg - halCwDeg) % 360) + 360) % 360
}

/** Geometry is per exposure, not per session. A logical camera can switch physical
 * sensors or HAL crop rotation while an earlier image is still queued. */
internal class ExposureGeometry(
    val physicalId: String?,
    val rawDegrees: Int,
    val rotateAndCrop: Int?,
    val physicalIdSource: PhysicalCameraIdSource = if (physicalId != null) {
        PhysicalCameraIdSource.EXACT
    } else {
        PhysicalCameraIdSource.UNKNOWN
    }
) {
    val degrees = resolveEffectiveSensorOrientationDeg(rawDegrees, rotateAndCrop)

    fun asInherited(): ExposureGeometry =
        if (physicalId == null || physicalIdSource == PhysicalCameraIdSource.INHERITED) {
            this
        } else {
            ExposureGeometry(physicalId, rawDegrees, rotateAndCrop, PhysicalCameraIdSource.INHERITED)
        }

    fun annotate(frame: CapturedYuvFrame): CapturedYuvFrame =
        if (frame.activePhysicalCameraId == physicalId && frame.rawSensorOrientationDeg == rawDegrees &&
            frame.halRotateAndCropMode == rotateAndCrop && frame.sensorOrientationDeg == degrees &&
            frame.physicalCameraIdSource == physicalIdSource
        ) frame else frame.copy(
            activePhysicalCameraId = physicalId,
            rawSensorOrientationDeg = rawDegrees,
            halRotateAndCropMode = rotateAndCrop,
            sensorOrientationDeg = degrees,
            physicalCameraIdSource = physicalIdSource
        )
}

/** Reader-lock confined. Stable sessions reuse one geometry. Keep the most recent
 * preceding metadata as a fallback at the time/frame cap, never a later lens. */
internal class ExposureGeometryHistory(
    private val baseDegrees: Int,
    private val readDegrees: (String, Int) -> Int
) {
    private val base = ExposureGeometry(null, baseDegrees, null, PhysicalCameraIdSource.UNKNOWN)
    private var latest = base
    private var history: Array<ExposureGeometry?>? = null
    private var stamps: LongArray? = null
    private var cursor = 0
    private var legacy: ExposureGeometry? = null

    fun record(timestamp: Long?, physicalId: String?, crop: Int?) {
        val prior = if (physicalId == null && latest.physicalId != null && timestamp != null) at(timestamp) else latest
        val id = physicalId ?: prior.physicalId
        val source = when {
            physicalId != null -> PhysicalCameraIdSource.EXACT
            id != null -> PhysicalCameraIdSource.INHERITED
            else -> PhysicalCameraIdSource.UNKNOWN
        }
        latest = if (id == prior.physicalId && crop == prior.rotateAndCrop && source == prior.physicalIdSource) prior else {
            val raw = if (id == null || id == prior.physicalId) prior.rawDegrees else readDegrees(id, baseDegrees)
            ExposureGeometry(id, raw, crop, source)
        }
        if (timestamp == null || timestamp <= 0L) {
            legacy = latest
            return
        }
        // No additional arrays for a camera that only reports its default geometry.
        if (history == null) {
            if (latest === base) return
            history = arrayOfNulls(16)
            stamps = LongArray(16)
        }
        history!![cursor] = latest
        stamps!![cursor] = timestamp
        cursor = (cursor + 1) % history!!.size
    }

    fun at(timestamp: Long): ExposureGeometry {
        val entries = history ?: return if (latest.physicalId != null) latest.asInherited() else latest
        if (timestamp <= 0L) return if (latest.physicalId != null) latest.asInherited() else latest
        val times = stamps!!
        var best = legacy ?: base
        var preceding = 0L
        for (offset in entries.indices) {
            val index = (cursor + entries.lastIndex - offset) % entries.size
            val t = times[index]
            if (t == timestamp) return entries[index]!!
            if (t > preceding && t < timestamp) {
                preceding = t
                best = entries[index]!!
            }
        }
        return best.asInherited()
    }
}

internal fun formatHalRotateAndCropLabel(mode: Int?): String? = when (mode) {
    null -> null
    HAL_ROTATE_AND_CROP_NONE -> "NONE"
    HAL_ROTATE_AND_CROP_90 -> "90°"
    HAL_ROTATE_AND_CROP_180 -> "180°"
    HAL_ROTATE_AND_CROP_270 -> "270°"
    HAL_ROTATE_AND_CROP_AUTO -> "AUTO"
    else -> "#$mode"
}

/**
 * Self-contained multi-frame YUV_420_888 burst captured under relaxed low-FPS + positive EV
 * Camera2 dark-rescue settings. Always call [clear] in a finally block after native fusion.
 */
data class CapturedYuvBurst(
    val frames: List<CapturedYuvFrame>,
    val captureDurationMs: Long,
    val abortedPitchBlack: Boolean = false,
    val maxExposureTimeNs: Long? = null,
    val maxIso: Int? = null
) {
    fun clear() {
        for (frame in frames) frame.clear()
    }
}

internal data class YPlaneGridStats(
    val meanLuma: Float,
    val medianLuma: Float,
    val p95Luma: Int,
    val maxLuma: Int,
    val p96Luma: Int = p95Luma
) {
    /**
     * Bimodal backlight: a bright lamp/window highlight (p96 >= 180) pins AE while the
     * majority of the scene (median < 45) stays in shadow. Keep the native thresholds in sync.
     * May enable local CLAHE or veto a burst early stop. Never triggers a camera reopen.
     */
    fun isBimodalBacklight(): Boolean = meanLuma < 85f && medianLuma < 45f && p96Luma >= 180
}

/** Treat this camera's timeout as a failed attempt. Outer probe cancellation must still propagate. */
internal suspend fun <T : Any> withCameraWatchdog(timeoutMs: Long, block: suspend () -> T): T =
    withTimeoutOrNull(timeoutMs) { block() } ?: throw TimeoutException("前摄抓拍超时")

/**
 * Picks an optimal Camera2 AE target FPS range from `(lower, upper)` pairs.
 * Prefers a responsive variable range with `upper <= 30` and a low-light-capable floor
 * (`lower in 10..15`, such as `(15, 30)` or `(12, 30)`) over fixed `(30, 30)` so bright rooms
 * still run at full 30 fps while dim bedrooms automatically extend exposure above 33 ms instead
 * of underexposing to Y≈40.
 */
internal fun chooseOptimalAeFpsRange(ranges: List<Pair<Int, Int>>): Pair<Int, Int>? {
    val valid = ranges.filter { (lo, hi) -> lo > 0 && hi >= lo }
    if (valid.isEmpty()) return null
    val capped = valid.filter { (_, hi) -> hi <= 30 }
    if (capped.isNotEmpty()) {
        val maxUpper = capped.maxOf { it.second }
        val topUpper = capped.filter { it.second == maxUpper }
        val variableIdeal = topUpper.filter { (lo, hi) -> lo < hi && lo in 10..15 }
        if (variableIdeal.isNotEmpty()) {
            return variableIdeal.maxByOrNull { it.first }
        }
        val variableUsable = topUpper.filter { (lo, hi) -> lo < hi && lo >= 8 }
        if (variableUsable.isNotEmpty()) {
            return variableUsable.minByOrNull { abs(it.first - 15) }
        }
        return topUpper.maxByOrNull { it.first }
    }
    return valid.minWithOrNull(compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first })
}

/**
 * Picks a low-light dark-rescue AE target FPS range allowing the HAL to extend exposure time
 * beyond 33 ms (e.g. (8, 30), (10, 30), (15, 30)) while keeping upper <= 30 responsive.
 */
internal fun chooseLowLightRescueAeFpsRange(ranges: List<Pair<Int, Int>>): Pair<Int, Int>? {
    val valid = ranges.filter { (lo, hi) -> lo > 0 && hi >= lo }
    if (valid.isEmpty()) return null
    val practical = valid.filter { (lo, hi) -> lo >= 5 && hi <= 30 }
    val pool = practical.ifEmpty { valid.filter { (_, hi) -> hi <= 30 }.ifEmpty { valid } }
    return pool.minWithOrNull(compareBy<Pair<Int, Int>> { it.first }.thenByDescending { it.second })
}

/**
 * Computes a positive Camera2 AE exposure compensation index targeting ~[targetEv] EV,
 * clamped safely inside `[lower, upper]`. Returns null if positive compensation is unsupported.
 */
internal fun chooseLowLightExposureCompensation(
    lower: Int,
    upper: Int,
    stepEv: Float,
    targetEv: Float = 1.8f
): Int? {
    if (lower > upper || upper <= 0 || !stepEv.isFinite() || stepEv <= 0f ||
        !targetEv.isFinite() || targetEv <= 0f
    ) return null
    val steps = kotlin.math.round(targetEv / stepEv).toInt().coerceIn(lower, upper)
    return steps.takeIf { it > 0 }
}

internal const val LOW_LIGHT_SINGLE_FRAME_AE_MAX_WAIT_MS = 420L

/**
 * Selects the single-frame AE target FPS range. When [preferLowLightExposure] is true,
 * relaxes the FPS floor while requiring an upper bound >= 24 fps so dark scenes can extend
 * exposure on the first capture without adding latency if room lights suddenly turn on.
 */
internal fun resolveSingleFrameAeFpsRange(
    targetFpsRange: Pair<Int, Int>?,
    lowLightFpsRange: Pair<Int, Int>?,
    preferLowLightExposure: Boolean
): Pair<Int, Int>? = if (preferLowLightExposure) {
    lowLightFpsRange?.takeIf { it.second >= 24 } ?: targetFpsRange
} else {
    targetFpsRange
}

/** The best range for a burst may be capped at 15 fps even when 15–30 is also supported. */
internal fun chooseLowLightSingleAeFpsRange(
    ranges: List<Pair<Int, Int>>,
    target: Pair<Int, Int>? = chooseOptimalAeFpsRange(ranges),
    burst: Pair<Int, Int>? = chooseLowLightRescueAeFpsRange(ranges)
): Pair<Int, Int>? {
    val responsive = if (burst != null && burst.second < 24) {
        chooseLowLightRescueAeFpsRange(ranges.filter { it.second in 24..30 })
    } else burst
    return resolveSingleFrameAeFpsRange(target, responsive, preferLowLightExposure = true)
}

/**
 * Gently extends single-frame AE wait when [preferLowLightExposure] is active so the relaxed
 * FPS floor has time to land a longer exposure on the first shot.
 */
internal fun resolveSingleFrameAeMaxWaitMs(
    aeMaxWaitMs: Long,
    preferLowLightExposure: Boolean
): Long = if (preferLowLightExposure) maxOf(aeMaxWaitMs, LOW_LIGHT_SINGLE_FRAME_AE_MAX_WAIT_MS) else aeMaxWaitMs

/**
 * Pure-Kotlin core of [OneShotCameraCapture.chooseOptimalLowResSize]. When
 * [activeArrayAspectRatio] is valid, strongly penalizes output aspect ratios deviating > 8%
 * from the sensor's full active array so full-FOV sizes (e.g. 640x360 on 16:9 or 480x480 on 1:1)
 * beat cropped 320x240 streams that clip close-up faces on corner foldable cameras.
 */
internal fun chooseOptimalLowResPair(
    sizes: List<Pair<Int, Int>>,
    activeArrayAspectRatio: Float? = null
): Pair<Int, Int> {
    if (sizes.isEmpty()) return 320 to 240
    val viable = sizes.filter { (w, h) -> minOf(w, h) >= 180 }
    val candidates = viable.ifEmpty { sizes }
    val sensorRatio = activeArrayAspectRatio
        ?.takeIf { it.isFinite() && it > 0f }
        ?.let { if (it < 1f) 1f / it else it }
    return candidates.minBy { (w, h) ->
        val longEdge = maxOf(w, h)
        val shortEdge = minOf(w, h).coerceAtLeast(1)
        val aspectPenalty = if (longEdge * 2 > shortEdge * 3) {
            ((longEdge * 100) / shortEdge - 150) * 2
        } else {
            0
        }
        val fovCropPenalty = if (sensorRatio != null) {
            val sizeRatio = longEdge.toFloat() / shortEdge.toFloat()
            val relDeviation = abs(sizeRatio - sensorRatio) / sensorRatio
            if (relDeviation > 0.08f) ((relDeviation - 0.08f) * 4200f).toInt() else 0
        } else {
            0
        }
        abs(longEdge - 320) * 2 + abs(shortEdge - 240) * 2 +
            (longEdge * shortEdge) / 50000 + aspectPenalty + fovCropPenalty
    }
}

// Android can omit padding on the final row. Check the last accessible pixel, using Long
// arithmetic before doing any Int indexing or allocating copies of sensitive data.
internal fun isPlaneReadable(width: Int, height: Int, rowStride: Int, pixelStride: Int, size: Int): Boolean {
    if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0 || size <= 0) return false
    val rowBytes = (width - 1L) * pixelStride + 1L
    return rowBytes <= rowStride && (height - 1L) * rowStride + rowBytes <= size
}

private inline fun sampleYPlaneGridStats(
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int,
    size: Int,
    samples: IntArray = IntArray(64),
    readUnsignedByte: (Int) -> Int
): YPlaneGridStats {
    if (!isPlaneReadable(width, height, rowStride, pixelStride, size)) {
        return YPlaneGridStats(0f, 0f, 0, 0)
    }
    try {
        var sum = 0
        var maxV = 0
        var idxOut = 0
        for (gy in 0 until 8) {
            val rowOffset = (((gy * 2 + 1L) * height) / 16).toInt() * rowStride
            for (gx in 0 until 8) {
                val x = (((gx * 2 + 1L) * width) / 16).toInt()
                val v = readUnsignedByte(rowOffset + x * pixelStride)
                sum += v
                if (v > maxV) maxV = v
                samples[idxOut++] = v
            }
        }
        samples.sort()
        val median = (samples[31] + samples[32]) * 0.5f
        return YPlaneGridStats(sum / 64f, median, samples[60], maxV, p96Luma = samples[61])
    } finally {
        samples.fill(0)
    }
}

private inline fun sampleYPlaneGridLuma(
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int,
    size: Int,
    readUnsignedByte: (Int) -> Int
): Float {
    if (!isPlaneReadable(width, height, rowStride, pixelStride, size)) return 0f
    var sum = 0
    for (gy in 0 until 8) {
        val rowOffset = (((gy * 2 + 1L) * height) / 16).toInt() * rowStride
        for (gx in 0 until 8) {
            val x = (((gx * 2 + 1L) * width) / 16).toInt()
            sum += readUnsignedByte(rowOffset + x * pixelStride)
        }
    }
    return sum / 64f
}

internal fun estimateYPlaneGridStats(
    yPlane: ByteArray,
    width: Int,
    height: Int,
    rowStride: Int
): YPlaneGridStats = sampleYPlaneGridStats(
    width = width,
    height = height,
    rowStride = rowStride,
    pixelStride = 1,
    size = yPlane.size
) { idx -> yPlane[idx].toInt() and 0xFF }

internal fun estimateYPlaneGridStats(
    yBuffer: ByteBuffer,
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int = 1,
    samples: IntArray = IntArray(64)
): YPlaneGridStats {
    require(samples.size == 64)
    val start = yBuffer.position()
    return sampleYPlaneGridStats(
        width = width,
        height = height,
        rowStride = rowStride,
        pixelStride = pixelStride,
        size = yBuffer.remaining(),
        samples = samples
    ) { idx -> yBuffer.get(start + idx).toInt() and 0xFF }
}

/**
 * Estimates mean Y-plane luma over an 8x8 interior grid (64 points, <0.02ms, zero allocations).
 */
internal fun estimateYPlaneLuma(
    yPlane: ByteArray,
    width: Int,
    height: Int,
    rowStride: Int
): Float = sampleYPlaneGridLuma(
    width = width,
    height = height,
    rowStride = rowStride,
    pixelStride = 1,
    size = yPlane.size
) { idx -> yPlane[idx].toInt() and 0xFF }

/**
 * Zero-allocation [ByteBuffer] counterpart to [estimateYPlaneLuma] for live Camera2 `Image.Plane` sampling.
 */
internal fun estimateYPlaneLuma(
    yBuffer: ByteBuffer,
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int = 1
): Float {
    val start = yBuffer.position()
    return sampleYPlaneGridLuma(
        width = width,
        height = height,
        rowStride = rowStride,
        pixelStride = pixelStride,
        size = yBuffer.remaining()
    ) { idx -> yBuffer.get(start + idx).toInt() and 0xFF }
}

/**
 * Returns true when sampled frame luma is safely well-exposed for frame-#2 early-stop
 * (excluding dim scenes `< 42` and overexposed highlights `> 220` that still need AE settling).
 */
internal fun isHealthyEarlyStopLuma(luma: Float): Boolean = luma in 42f..220f

/**
 * Fixed-capacity history for metadata delivered before the image. Remember negative
 * results too, so an already rejected frame never occupies an ImageReader slot.
 */
internal class TimestampedAeTracker {
    private val timestamps = LongArray(RING_SIZE)
    private val converged = BooleanArray(RING_SIZE)
    // The normal one-shot path never requests exposure telemetry.
    private var exposuresNs: LongArray? = null
    private var isoValues: IntArray? = null
    private var writeIndex = 0

    fun recordResult(
        sensorTimestampNs: Long?,
        aeState: Int?,
        exposureTimeNs: Long? = null,
        iso: Int? = null
    ): Boolean {
        if (sensorTimestampNs == null || sensorTimestampNs <= 0L) return false
        val settled = aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
            aeState == CaptureResult.CONTROL_AE_STATE_LOCKED
        timestamps[writeIndex] = sensorTimestampNs
        converged[writeIndex] = settled
        if (exposureTimeNs != null && exposuresNs == null) exposuresNs = LongArray(RING_SIZE)
        if (iso != null && isoValues == null) isoValues = IntArray(RING_SIZE)
        exposuresNs?.set(writeIndex, exposureTimeNs ?: 0L)
        isoValues?.set(writeIndex, iso ?: 0)
        writeIndex = (writeIndex + 1) % RING_SIZE
        return settled
    }

    private fun indexOf(stamp: Long): Int {
        if (stamp <= 0L) return -1
        var index = writeIndex
        repeat(RING_SIZE) {
            index = if (index == 0) RING_SIZE - 1 else index - 1
            if (timestamps[index] == stamp) return index
        }
        return -1
    }

    /** null = no matching result yet. An unusable timestamp can never be matched. */
    fun convergenceForImage(imageTimestampNs: Long): Boolean? {
        if (imageTimestampNs <= 0L) return false
        return converged.getOrNull(indexOf(imageTimestampNs))
    }

    fun exposureForImage(imageTimestampNs: Long): Long? =
        exposuresNs?.getOrNull(indexOf(imageTimestampNs))?.takeIf { it > 0L }

    fun isoForImage(imageTimestampNs: Long): Int? =
        isoValues?.getOrNull(indexOf(imageTimestampNs))?.takeIf { it > 0 }

    companion object {
        private const val RING_SIZE = 8
    }
}

/**
 * Both callbacks and teardown are serialized by the reader lock. Keep at most one
 * image, only until its exact metadata arrives, a newer image supersedes it or the
 * shot ends. No delayed work, extra frame copy or wait for metadata on a usable image.
 */
internal abstract class AeFrameSelector<I : AutoCloseable, P : Any>(
    private val maxFrames: Int,
    private val maxWaitMs: Long,
    private val waitForMetadataBeforeEarlyStop: Boolean = false
) : AutoCloseable {
    protected abstract fun timestamp(image: I): Long
    protected abstract fun readPlanes(image: I): P
    protected abstract fun sampleLuma(image: I, planes: P): Float
    protected abstract fun copyFrame(image: I, planes: P): CapturedYuvFrame?

    private val tracker = TimestampedAeTracker()
    private var frameNumber = 0
    private var finished = false
    private var metadataObserved = false
    private val metadataStamps = if (waitForMetadataBeforeEarlyStop) LongArray(8) else null
    private var metadataCursor = 0
    private var hasMetadataWithoutTimestamp = false
    private var pending: I? = null
    private var pendingPlanes: P? = null
    private var pendingTimestamp = 0L
    private var pendingReadyForMetadata = false
    private var newestTimestamp = 0L

    /** Takes ownership immediately, including failures while reading image metadata. */
    fun onImage(image: I, elapsedMs: Long): CapturedYuvFrame? {
        var copied: CapturedYuvFrame? = null
        try {
            if (finished) return null
            // Never let an out-of-order image displace a newer pending exposure or
            // count a duplicate warm-up frame toward the five-frame cap.
            val stamp = timestamp(image)
            if (stamp > 0L) {
                if (stamp <= newestTimestamp) return null
                newestTimestamp = stamp
            }
            // A healthy image waiting only for geometry must survive a later
            // unusable exposure. Retain at most one image between callbacks.
            if (!pendingReadyForMetadata) discardPending()
            if (++frameNumber < 2) return null
            val settled = tracker.convergenceForImage(stamp)
            val planes = selectCapturePlanes(
                frameNumber, elapsedMs, maxFrames, maxWaitMs, settled == true,
                readPlanes = { readPlanes(image) },
                sampleLuma = { sampleLuma(image, it) },
                onUnsettled = {
                    if (settled == null && !pendingReadyForMetadata) {
                        pendingTimestamp = stamp
                        pendingPlanes = it
                        pending = image
                        pendingReadyForMetadata = false
                    }
                }
            ) ?: return null
            if (pendingReadyForMetadata) {
                // At either cap selectCapturePlanes normally skips sampling. Only here
                // do we have a known healthy alternative to an unsettled final frame.
                if ((frameNumber >= maxFrames || elapsedMs >= maxWaitMs) && settled != true &&
                    !isHealthyEarlyStopLuma(sampleLuma(image, planes))
                ) {
                    copied = flushPending()
                    return copied
                }
                discardPending()
            }
            val metadataReadyForFrame = hasMetadataWithoutTimestamp ||
                (stamp > 0L && metadataStamps?.contains(stamp) == true) ||
                (stamp <= 0L && metadataObserved)
            if (waitForMetadataBeforeEarlyStop && !metadataReadyForFrame &&
                frameNumber < maxFrames && elapsedMs < maxWaitMs
            ) {
                pendingTimestamp = stamp
                pendingPlanes = planes
                pending = image
                pendingReadyForMetadata = true
                return null
            }
            finished = true
            copied = copyFrame(image, planes)
            return copied
        } finally {
            if (image !== pending) closeImage(image, copied)
        }
    }

    fun onResult(sensorTimestampNs: Long?, aeState: Int?): CapturedYuvFrame? {
        metadataObserved = true
        if (sensorTimestampNs != null && sensorTimestampNs > 0L) {
            metadataStamps?.let {
                it[metadataCursor] = sensorTimestampNs
                metadataCursor = (metadataCursor + 1) % it.size
            }
        } else {
            hasMetadataWithoutTimestamp = true
        }
        if (!finished && pending != null && pendingReadyForMetadata) {
            val matchesPendingFrame = sensorTimestampNs == null ||
                sensorTimestampNs <= 0L ||
                pendingTimestamp <= 0L ||
                sensorTimestampNs == pendingTimestamp
            if (matchesPendingFrame) {
                return flushPending()
            }
        }
        // CONTROL_AE_STATE is optional on legacy devices. An absent result must
        // neither authorize early stop nor evict the image used at the deadline.
        if (finished || aeState == null) return null
        val settled = tracker.recordResult(sensorTimestampNs, aeState)
        if (pending == null || sensorTimestampNs != pendingTimestamp) return null
        if (settled) return flushPending()
        discardPending()
        return null
    }

    /** Return the most recent unconfirmed image at the AE deadline if the HAL stalled. */
    fun flushPending(): CapturedYuvFrame? {
        val image = pending ?: return null
        var copied: CapturedYuvFrame? = null
        try {
            finished = true
            copied = copyFrame(image, checkNotNull(pendingPlanes))
            return copied
        } finally {
            discardPending(copied)
        }
    }

    val hasPending: Boolean get() = pending != null

    private fun discardPending(copied: CapturedYuvFrame? = null) {
        val image = pending ?: return
        pending = null
        pendingPlanes = null
        pendingReadyForMetadata = false
        closeImage(image, copied)
    }

    private fun closeImage(image: I, copied: CapturedYuvFrame?) {
        try {
            image.close()
        } catch (failure: Throwable) {
            copied?.clear()
            throw failure
        }
    }

    override fun close() {
        finished = true
        discardPending()
    }
}

/** Keep the warm-up, luma and hard frame/time caps independent of callback order. */
internal inline fun <T : Any> selectCapturePlanes(
    frameNumber: Int,
    elapsedMs: Long,
    maxFrames: Int,
    maxWaitMs: Long,
    isAeConvergedForImage: Boolean = false,
    readPlanes: () -> T,
    sampleLuma: (T) -> Float,
    onUnsettled: (T) -> Unit = {}
): T? {
    if (frameNumber < 2) return null
    val planes = readPlanes()
    if (frameNumber >= maxFrames || elapsedMs >= maxWaitMs || isAeConvergedForImage ||
        isHealthyEarlyStopLuma(sampleLuma(planes))
    ) return planes
    onUnsettled(planes)
    return null
}

/** Consume the image's buffers before closing it. Never leave a partially copied frame behind. */
internal inline fun copyYuvPlanes(
    y: ByteBuffer,
    u: ByteBuffer,
    v: ByteBuffer,
    yLength: Int = y.remaining(),
    uLength: Int = u.remaining(),
    vLength: Int = v.remaining(),
    assemble: (ByteArray, ByteArray, ByteArray) -> CapturedYuvFrame
): CapturedYuvFrame {
    // Allocate all destinations before copying any sensitive bytes.
    val yCopy = ByteArray(yLength)
    val uCopy = ByteArray(uLength)
    val vCopy = ByteArray(vLength)
    try {
        y.get(yCopy)
        u.get(uCopy)
        v.get(vCopy)
        return assemble(yCopy, uCopy, vCopy)
    } catch (failure: Throwable) {
        yCopy.fill(0)
        uCopy.fill(0)
        vCopy.fill(0)
        throw failure
    }
}

/**
 * Copies YUV_420_888 plane buffers into owned byte arrays. Keeps zero extra overhead on valid
 * YUV frames; if the Y plane is readable but U/V strides or sizes are malformed, degrades
 * gracefully to neutral chroma (`128.toByte()`) instead of discarding the frame.
 */
internal inline fun copyYuvBuffers(
    width: Int,
    height: Int,
    yBuffer: ByteBuffer,
    yRowStride: Int,
    yPixelStride: Int,
    uBuffer: ByteBuffer?,
    uRowStride: Int,
    uPixelStride: Int,
    vBuffer: ByteBuffer?,
    vRowStride: Int,
    vPixelStride: Int,
    assemble: (y: ByteArray, u: ByteArray, v: ByteArray, uvRowStride: Int, uvPixelStride: Int) -> CapturedYuvFrame
): CapturedYuvFrame {
    require(yPixelStride == 1 && isPlaneReadable(width, height, yRowStride, 1, yBuffer.remaining())) {
        "前摄 YUV 图像布局无效"
    }
    // isPlaneReadable proves that these extents fit in Int. Camera buffers may
    // include extra rows or allocation tails beyond the last addressable pixel.
    val yLength = (height - 1) * yRowStride + width
    val uvWidth = (width - 1) / 2 + 1
    val uvHeight = (height - 1) / 2 + 1
    if (uBuffer != null && vBuffer != null &&
        uPixelStride == vPixelStride &&
        uRowStride == vRowStride &&
        isPlaneReadable(uvWidth, uvHeight, uRowStride, uPixelStride, uBuffer.remaining()) &&
        isPlaneReadable(uvWidth, uvHeight, vRowStride, vPixelStride, vBuffer.remaining())
    ) {
        val uvLength = (uvHeight - 1) * uRowStride + (uvWidth - 1) * uPixelStride + 1
        return copyYuvPlanes(yBuffer, uBuffer, vBuffer, yLength, uvLength, uvLength) { y, u, v ->
            assemble(y, u, v, uRowStride, uPixelStride)
        }
    }
    val uvSize = uvWidth * uvHeight
    // Allocate all destinations before copying any sensitive Y bytes.
    val yCopy = ByteArray(yLength)
    val uCopy = ByteArray(uvSize) { 128.toByte() }
    val vCopy = ByteArray(uvSize) { 128.toByte() }
    try {
        yBuffer.get(yCopy)
        return assemble(yCopy, uCopy, vCopy, uvWidth, 1)
    } catch (failure: Throwable) {
        yCopy.fill(0)
        uCopy.fill(0)
        vCopy.fill(0)
        throw failure
    }
}

internal fun CompletableDeferred<CapturedYuvFrame>.publishFrame(frame: CapturedYuvFrame) {
    // Disconnect, timeout or cancellation may win while the image listener is copying.
    if (!complete(frame)) frame.clear()
}

internal fun CompletableDeferred<CapturedYuvBurst>.publishBurst(burst: CapturedYuvBurst) {
    if (!complete(burst)) burst.clear()
}

// Inspect only visible pixels. The 8x8 grid can miss a dim subject between
// samples. Never average its one useful exposure with several covered frames.
private inline fun isNoiseFloor(
    width: Int,
    height: Int,
    rowStride: Int,
    lone: Boolean,
    read: (Int) -> Int
): Boolean {
    val pixels = width.toLong() * height
    if (pixels <= 0L) return false
    // A lone exposure must be entirely zero. For multiple exposures tolerate
    // sparse high-ISO hot pixels (>= 99.5% <= 3, >= 95% <= 2, mean <= 2.2).
    val floor = if (lone) 0 else 2
    val maxAboveFloor = if (lone) 0L else pixels / 20L
    val maxAboveHot = if (lone) 0L else pixels / 200L
    var aboveFloor = 0L
    var aboveHot = 0L
    var sum = 0L
    for (row in 0 until height) {
        val offset = row * rowStride
        for (x in 0 until width) {
            val v = read(offset + x)
            sum += v
            if (v > floor) {
                if (++aboveFloor > maxAboveFloor) return false
                if (v > 3 && ++aboveHot > maxAboveHot) return false
            }
        }
    }
    return lone || sum * 10L <= pixels * 22L
}

internal fun confirmBlackPlane(buffer: ByteBuffer, width: Int, height: Int, stride: Int): Boolean {
    if (!isPlaneReadable(width, height, stride, 1, buffer.remaining())) return false
    val start = buffer.position()
    return isNoiseFloor(width, height, stride, lone = false) { buffer.get(start + it).toInt() and 0xff }
}

/**
 * Frame #1 warms up the adjusted exposure. All subsequent YUV copies are owned here until
 * handed off as a burst. A late result can annotate a retained frame, but only the latest
 * exact timestamp can authorize early stop. Never wait for metadata at the frame/time cap.
 */
internal abstract class DarkRescueBurstSelector<I : AutoCloseable, P : Any>(
    private val targetFrames: Int = 4,
    private val maxFrames: Int = 5,
    private val totalBudgetMs: Long = 850L,
    private val pitchBlackMinFrames: Int = 3,
    private val pitchBlackMinSessionMs: Long = 220L,
    private val baselineMeanLuma: Float? = null,
    private val waitForLastFrameMetadata: Boolean = false
) : AutoCloseable {
    protected abstract fun timestamp(image: I): Long
    protected abstract fun readPlanes(image: I): P
    protected abstract fun sampleStats(image: I, planes: P): YPlaneGridStats
    protected open fun confirmBlack(image: I, planes: P): Boolean = true
    protected open fun annotateFrameMetadata(frame: CapturedYuvFrame, stamp: Long): CapturedYuvFrame = frame
    protected abstract fun copyFrame(image: I, planes: P): CapturedYuvFrame?

    init {
        require(targetFrames in 1..6 && maxFrames >= 2 && totalBudgetMs > 0)
    }

    private val tracker = TimestampedAeTracker()
    private val collected = ArrayList<CapturedYuvFrame>(targetFrames)
    private val stamps = LongArray(targetFrames)
    private val exactMetadataAttached = BooleanArray(targetFrames)
    private var frameNumber = 0
    private var extraImagesAfterCap = 0
    private var finished = false
    private var newestTimestamp = 0L
    private var lastTotalElapsedMs = 0L
    private var earlyStopCandidate = false
    private var blackOnly = true
    private var noiseFloorOnly = true

    private fun enoughLight(stats: YPlaneGridStats): Boolean {
        // Check backlight directly without the sparse-grid meanLuma < 85 cap so a bright lamp
        // inflating the 8x8 grid mean while shadows stay dark never inverts the early-stop veto.
        val backlit = stats.medianLuma < 45f && stats.p96Luma >= 180
        if (backlit || stats.meanLuma > 220f) return false
        return when (collected.size) {
            1 -> stats.meanLuma >= 55f &&
                (baselineMeanLuma == null ||
                    stats.meanLuma >= maxOf(baselineMeanLuma + 8f, baselineMeanLuma * 1.20f))
            2 -> stats.meanLuma >= 28f &&
                (baselineMeanLuma == null || stats.meanLuma >= baselineMeanLuma + 2f)
            else -> stats.meanLuma >= 18f &&
                (baselineMeanLuma == null || stats.meanLuma >= baselineMeanLuma + 1f)
        }
    }

    private fun attachMetadata(index: Int, exactResultPresent: Boolean) {
        val stamp = stamps[index]
        val exposure = tracker.exposureForImage(stamp)
        val iso = tracker.isoForImage(stamp)
        var frame = collected[index]
        if (exposure != null || iso != null) {
            frame = frame.copy(exposureTimeNs = exposure, iso = iso)
        }
        frame = annotateFrameMetadata(frame, stamp)
        if (frame !== collected[index]) {
            collected[index] = frame
        }
        if (exactResultPresent) {
            exactMetadataAttached[index] = true
        }
    }

    private fun isAwaitingTailMetadata(totalElapsedMs: Long): Boolean =
        waitForLastFrameMetadata &&
            totalElapsedMs < totalBudgetMs &&
            collected.isNotEmpty() &&
            !exactMetadataAttached[collected.lastIndex] &&
            stamps[collected.lastIndex] > 0L

    fun onImage(image: I, totalElapsedMs: Long, sessionElapsedMs: Long): CapturedYuvBurst? {
        var abortBlack = false
        var earlyStop = false
        var flushAtCap = false
        try {
            if (finished) return null
            if (collected.size >= targetFrames || frameNumber >= maxFrames) {
                lastTotalElapsedMs = totalElapsedMs
                // On 2-stage ISPs where TotalCaptureResult lags ImageReader by 1-2 frames,
                // discard up to 2 extra repeating-request images while awaiting the tail frame's
                // exact metadata instead of flushing prematurely with INHERITED physical lens ID.
                if (isAwaitingTailMetadata(totalElapsedMs) && extraImagesAfterCap < MAX_EXTRA_IMAGES_WHILE_AWAITING_TAIL_METADATA) {
                    extraImagesAfterCap++
                } else {
                    flushAtCap = true
                }
            } else {
                val stamp = timestamp(image)
                if (stamp > 0L) {
                    if (stamp <= newestTimestamp) return null
                    newestTimestamp = stamp
                }
                if (++frameNumber < 2) return null
                val planes = readPlanes(image)
                val stats = sampleStats(image, planes)
                val black = stats.meanLuma < 1f && stats.maxLuma < 5 && confirmBlack(image, planes)
                // A discarded black glitch must not invalidate metadata for the last
                // retained exposure. Only a new retained frame replaces its AE candidate.
                if (!black || blackOnly) {
                    // A single bad read must never erase a usable exposure. A covered lens
                    // needs consecutive black samples after warm-up, not just a black frame #3.
                    abortBlack = black && collected.isNotEmpty() &&
                        frameNumber >= pitchBlackMinFrames && sessionElapsedMs >= pitchBlackMinSessionMs
                    val frame = copyFrame(image, planes) ?: return null
                    if (abortBlack || !black && blackOnly) clearCollected()
                    blackOnly = black
                    noiseFloorOnly = noiseFloorOnly && stats.p96Luma <= 2 && stats.meanLuma <= 2.2f
                    val slot = collected.size
                    stamps[slot] = stamp
                    exactMetadataAttached[slot] = false
                    collected.add(frame)
                    val convergence = tracker.convergenceForImage(stamp)
                    attachMetadata(slot, exactResultPresent = stamp > 0L && convergence != null)
                    earlyStopCandidate = enoughLight(stats)
                    earlyStop = earlyStopCandidate && convergence == true
                }
                lastTotalElapsedMs = totalElapsedMs
            }
        } finally {
            // Keep ownership until close succeeds. Otherwise a throwing Image.close() could
            // lose a detached burst between evaluating a return value and delivering it.
            try {
                image.close()
            } catch (failure: Throwable) {
                close()
                throw failure
            }
        }
        if (flushAtCap) return finish(totalElapsedMs)
        if (collected.size >= targetFrames || frameNumber >= maxFrames) {
            if (isAwaitingTailMetadata(totalElapsedMs)) return null
            return finish(totalElapsedMs, abortBlack)
        }
        val reachedCap = earlyStop || abortBlack || totalElapsedMs >= totalBudgetMs
        if (!reachedCap) return null
        if (!abortBlack && isAwaitingTailMetadata(totalElapsedMs)) return null
        return finish(totalElapsedMs, abortBlack)
    }

    fun onResult(
        sensorTimestampNs: Long?,
        aeState: Int?,
        exposureTimeNs: Long? = null,
        iso: Int? = null,
        totalElapsedMs: Long = lastTotalElapsedMs
    ): CapturedYuvBurst? {
        if (finished || sensorTimestampNs == null || sensorTimestampNs <= 0L) return null
        val settled = tracker.recordResult(sensorTimestampNs, aeState, exposureTimeNs, iso)
        for (index in collected.indices) {
            if (stamps[index] != sensorTimestampNs) continue
            attachMetadata(index, exactResultPresent = true)
            if (index == collected.lastIndex &&
                ((earlyStopCandidate && settled) ||
                    (waitForLastFrameMetadata && (collected.size >= targetFrames || frameNumber >= maxFrames)))
            ) {
                return finish(totalElapsedMs)
            }
            return null
        }
        // Camera2 delivers onCaptureCompleted strictly in timestamp order: if a later frame's
        // result arrives while we are waiting at cap for the tail frame, that tail result was
        // dropped by the HAL, so finish immediately instead of waiting for budget expiry.
        if (waitForLastFrameMetadata &&
            (collected.size >= targetFrames || frameNumber >= maxFrames) &&
            collected.isNotEmpty() &&
            !exactMetadataAttached[collected.lastIndex] &&
            stamps[collected.lastIndex] > 0L &&
            sensorTimestampNs > stamps[collected.lastIndex]
        ) {
            return finish(totalElapsedMs)
        }
        return null
    }

    fun flushIfReady(totalElapsedMs: Long): CapturedYuvBurst? = finish(totalElapsedMs)

    private fun hasNoVisibleSignal(): Boolean {
        if (!noiseFloorOnly || collected.isEmpty()) return false
        val lone = collected.size == 1
        return collected.all { frame ->
            isNoiseFloor(frame.width, frame.height, frame.yRowStride, lone) {
                frame.yPlane[it].toInt() and 0xff
            }
        }
    }

    private fun finish(elapsedMs: Long, aborted: Boolean = false): CapturedYuvBurst? {
        if (finished || collected.isEmpty()) return null
        for (index in collected.indices) {
            if (!exactMetadataAttached[index]) {
                val annotated = annotateFrameMetadata(collected[index], stamps[index])
                if (annotated !== collected[index]) collected[index] = annotated
            }
        }
        val result = CapturedYuvBurst(
            frames = collected.toList(),
            captureDurationMs = maxOf(lastTotalElapsedMs, elapsedMs),
            abortedPitchBlack = aborted || hasNoVisibleSignal(),
            maxExposureTimeNs = collected.maxOf { it.exposureTimeNs ?: 0L }.takeIf { it > 0L },
            maxIso = collected.maxOf { it.iso ?: 0 }.takeIf { it > 0 }
        )
        finished = true
        collected.clear()
        return result
    }

    private fun clearCollected() {
        for (frame in collected) frame.clear()
        collected.clear()
        exactMetadataAttached.fill(false)
        noiseFloorOnly = true
    }

    override fun close() {
        finished = true
        clearCollected()
    }

    companion object {
        private const val MAX_EXTRA_IMAGES_WHILE_AWAITING_TAIL_METADATA = 2
    }
}

/** All burst stages spend one monotonic budget, including the previous device's close. */
internal class BurstBudget(
    val totalMs: Long,
    private val elapsed: () -> Long
) {
    fun remainingMs(): Long = (totalMs - elapsed()).coerceAtLeast(0L)

    fun checkRemaining() {
        if (remainingMs() == 0L) throw TimeoutException("暗光补拍预算已用尽")
    }

    suspend fun <T : Any> awaitSetup(block: suspend () -> T): T =
        withCameraWatchdog(remainingMs(), block)

    /** On expiry atomically hand off what was captured. An empty stream must also terminate. */
    suspend fun awaitFrames(
        result: CompletableDeferred<CapturedYuvBurst>,
        readerLock: Any,
        flush: (Long) -> CapturedYuvBurst?,
        onReady: (CapturedYuvBurst) -> Unit
    ): CapturedYuvBurst {
        withTimeoutOrNull(remainingMs()) { result.await() }?.let { return it }
        currentCoroutineContext().ensureActive()
        synchronized(readerLock) {
            if (!result.isCompleted) {
                val burst = flush(elapsed())
                if (burst == null) result.completeExceptionally(TimeoutException("暗光补拍未及时返回图像"))
                else {
                    onReady(burst)
                    result.publishBurst(burst)
                }
            }
        }
        return result.await()
    }
}

/**
 * Serializes camera captures while allowing `CameraDevice.close()` teardown to finish
 * asynchronously off the AI inference critical path.
 *
 * The next capture always awaits any in-flight teardown inside [captureMutex] before opening a
 * camera or acquiring [FrameCallbackWorker], eliminating session overlap without stalling inference.
 */
internal class AsyncCameraCloser(
    private val teardownScope: CoroutineScope
) {
    private val captureMutex = Mutex()
    @Volatile
    private var pendingTeardown: Job? = null

    suspend fun <T> runSerialized(
        budget: BurstBudget? = null,
        block: suspend (scheduleAsyncTeardown: (suspend () -> Unit) -> Job) -> T
    ): T {
        var acquired = false
        var scheduled: Job? = null
        try {
            if (budget == null) {
                captureMutex.lock()
                acquired = true
                pendingTeardown?.join()
            } else {
                budget.awaitSetup {
                    captureMutex.lock()
                    acquired = true
                    pendingTeardown?.join()
                    Unit
                }
            }
            pendingTeardown = null
            return block { teardown ->
                check(scheduled == null) { "Async teardown already scheduled" }
                teardownScope.launch { teardown() }.also { job ->
                    scheduled = job
                    pendingTeardown = job
                }
            }
        } catch (t: Throwable) {
            val inFlight = scheduled
            if (inFlight != null) {
                withContext(NonCancellable) { inFlight.join() }
                pendingTeardown = null
            }
            throw t
        } finally {
            if (acquired) captureMutex.unlock()
        }
    }
}

/**
 * Reuse only the frame callback worker across a burst. The capture mutex serializes
 * borrowers, but a dequeued expiry can race with the next borrow on another thread.
 * No camera, reader, capture callback or frame is retained by the idle timer.
 */
internal class FrameCallbackWorker<T : Any>(
    private val create: () -> T,
    private val scheduleExpiry: (T, Runnable) -> Boolean,
    private val removeExpiry: (T, Runnable) -> Unit,
    private val quit: (T) -> Unit
) {
    private var worker: T? = null
    private var expiry: Runnable? = null

    @Synchronized
    fun acquire(): T {
        val current = worker ?: return create().also { worker = it }
        val pending = checkNotNull(expiry)
        expiry = null
        removeExpiry(current, pending)
        return current
    }

    @Synchronized
    fun release(current: T) {
        check(worker === current && expiry == null)
        val task = object : Runnable {
            override fun run() = synchronized(this@FrameCallbackWorker) {
                // removeCallbacks cannot retract a runnable that already left the queue.
                if (expiry !== this) return@synchronized
                expiry = null
                worker = null
                quit(current)
            }
        }
        expiry = task
        if (!scheduleExpiry(current, task)) task.run()
    }
}

/**
 * One-shot, preview-less front camera grabber using Camera2 with:
 * - Off-main-thread execution ([Dispatchers.IO]) so Camera2 IPC & close() never block the UI thread
 * - Per-camera metadata caching (sensor orientation, optimal size, target AE FPS range, fast ISP flags)
 * - Explicit target camera ID support (for foldable inner vs outer front cameras)
 * - Smallest viable YUV_420_888 resolution (~320x240)
 * - Fast AE + 64-point current-frame luma check (frame #2 when healthy, 5-frame / 260ms cap)
 * - Serialized async `CameraDevice.close()` off the AI inference critical path
 * - 1200ms coroutine watchdog for open/configure/capture, with mandatory cleanup on every path
 */
class OneShotCameraCapture(context: Context) {

    private data class CachedCameraConfig(
        val sensorOrientation: Int,
        val optimalLowResSize: Size,
        val targetFpsRange: Range<Int>?,
        val lowLightSingleFpsRange: Range<Int>?,
        val lowLightFpsRange: Range<Int>?,
        val lowLightExposureCompensation: Int?,
        val edgeMode: Int?,
        val aberrationMode: Int?,
        val noiseReductionMode: Int?,
        val highQualityNoiseReductionMode: Int?,
        val antibandingAutoSupported: Boolean,
        val faceDetectOffSupported: Boolean,
        val sceneModeDisabledSupported: Boolean,
        val opticalStabilizationOffSupported: Boolean,
        val highQualityHotPixelMode: Int?,
        val rotateAndCropNoneSupported: Boolean,
        val isLogicalMultiCamera: Boolean,
        val hasNonNoneRotateAndCropModes: Boolean,
        val afMode: Int
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraConfigCache = ConcurrentHashMap<String, CachedCameraConfig>()

    // Serialize Camera2 callbacks and teardown, even after a timeout. The executor still
    // receives a late onOpened and closes that device independently of the frame worker.
    private val cameraDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val cameraExecutor = cameraDispatcher.asExecutor()
    private val teardownScope = CoroutineScope(SupervisorJob() + cameraDispatcher)
    private val asyncCloser = AsyncCameraCloser(teardownScope)
    private val releaseFence = CameraReleaseFence(SystemClock::elapsedRealtime)
    private val frameWorker = FrameCallbackWorker(
        create = { Handler(HandlerThread("rotateyes-cam2").apply { start() }.looper) },
        scheduleExpiry = { handler, task -> handler.postDelayed(task, FRAME_WORKER_IDLE_MS) },
        removeExpiry = { handler, task -> handler.removeCallbacks(task) },
        quit = { handler -> handler.looper.quitSafely() }
    )

    suspend fun captureSingleFrame(
        targetCameraId: String? = null,
        displayProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB,
        watchdogTimeoutMs: Long = 1200L,
        aeMaxWaitMs: Long = 260L,
        aeMaxFrames: Int = 5,
        preferLowLightExposure: Boolean = false,
        onCameraOpened: ((Boolean) -> Unit)? = null,
        onCameraClosed: (() -> Unit)? = null
    ): CapturedYuvFrame {
        // Include serialization behind the previous camera close, setup and the actual image copy.
        val startMs = SystemClock.elapsedRealtime()
        return runCapture(watchdogTimeoutMs, null, onCameraClosed, CapturedYuvFrame::clear) { copied, teardown ->
            capture(
                targetCameraId = targetCameraId,
                displayProfile = displayProfile,
                startMs = startMs,
                aeMaxWaitMs = aeMaxWaitMs,
                aeMaxFrames = aeMaxFrames,
                preferLowLightExposure = preferLowLightExposure,
                onFrameCopied = copied,
                onCameraOpened = onCameraOpened,
                scheduleTeardown = teardown
            )
        }
    }

    /**
     * Fallback-only multi-frame low-light rescue capture. Relaxes the AE FPS floor so the ISP can
     * extend exposure time beyond 33 ms, boosts AE exposure compensation (+1.8 EV clamped to range),
     * enables HIGH_QUALITY ISP noise reduction when available, and captures up to 4 frames
     * within [totalBudgetMs] measured strictly from rescue entry (including previous camera close,
     * reopen, session setup, and exposure), with early pitch-black abort on covered lenses.
     */
    suspend fun captureDarkRescueBurst(
        targetCameraId: String? = null,
        displayProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB,
        watchdogTimeoutMs: Long = 1100L,
        targetFrames: Int = 4,
        maxFrames: Int = 5,
        totalBudgetMs: Long = 850L,
        baselineMeanLuma: Float? = null,
        priorReleaseWaitMs: Long = 0L,
        onCameraOpened: ((Boolean) -> Unit)? = null,
        onCameraClosed: (() -> Unit)? = null
    ): CapturedYuvBurst {
        val startMs = SystemClock.elapsedRealtime()
        val budget = BurstBudget(totalBudgetMs) { SystemClock.elapsedRealtime() - startMs }
        return runCapture(watchdogTimeoutMs, budget, onCameraClosed, CapturedYuvBurst::clear) { copied, teardown ->
            captureBurst(
                targetCameraId = targetCameraId,
                displayProfile = displayProfile,
                startMs = startMs,
                targetFrames = targetFrames,
                maxFrames = maxFrames,
                budget = budget,
                baselineMeanLuma = baselineMeanLuma,
                priorReleaseWaitMs = priorReleaseWaitMs,
                onBurstReady = copied,
                onCameraOpened = onCameraOpened,
                scheduleTeardown = teardown
            )
        }
    }

    /** Retain ownership through the dispatcher hand-off. Cancellation may win even after
     * the frame was copied and teardown was scheduled. Report closure only after cleanup. */
    private suspend fun <T : Any> runCapture(
        watchdogTimeoutMs: Long,
        budget: BurstBudget?,
        onCameraClosed: (() -> Unit)?,
        clear: (T) -> Unit,
        block: suspend (onCopy: (T) -> Unit, scheduleTeardown: (() -> Unit) -> Unit) -> T
    ): T {
        val copied = AtomicReference<T?>(null)
        val closedNotified = AtomicBoolean(false)
        val notifyClosedOnce: () -> Unit = {
            if (closedNotified.compareAndSet(false, true)) onCameraClosed?.invoke()
        }
        var scheduledTeardown: Job? = null
        return try {
            withCameraWatchdog(watchdogTimeoutMs) {
                asyncCloser.runSerialized(budget) { scheduleAsyncTeardown ->
                    withContext(cameraDispatcher) {
                        block({ copied.set(it) }) { teardown ->
                            scheduledTeardown = scheduleAsyncTeardown {
                                try {
                                    teardown()
                                } finally {
                                    notifyClosedOnce()
                                }
                            }
                        }
                    }
                }
            }.also { copied.set(null) }
        } catch (failure: Throwable) {
            copied.getAndSet(null)?.let(clear)
            val inFlight = scheduledTeardown
            if (inFlight != null && !inFlight.isCompleted) withContext(NonCancellable) { inFlight.join() }
            notifyClosedOnce()
            throw failure
        }
    }

    private fun loadCameraConfig(cameraId: String): CachedCameraConfig {
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
        val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
        val streamMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException("无法获取前摄输出尺寸")
        val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val activeArrayAspectRatio = activeArray?.let { rect ->
            val longEdge = maxOf(rect.width(), rect.height())
            val shortEdge = minOf(rect.width(), rect.height())
            if (shortEdge > 0 && longEdge > 0) longEdge.toFloat() / shortEdge.toFloat() else null
        }
        val optimalSize = chooseOptimalLowResSize(
            sizes = streamMap.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray(),
            activeArrayAspectRatio = activeArrayAspectRatio
        )
        val fpsRanges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { it.lower to it.upper }
            .orEmpty()
        val targetFpsRange = chooseOptimalAeFpsRange(fpsRanges)
        val lowLightFpsRange = chooseLowLightRescueAeFpsRange(fpsRanges)
        val lowLightSingle = chooseLowLightSingleAeFpsRange(fpsRanges, targetFpsRange, lowLightFpsRange)

        val aeCompRange = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val aeCompStep = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        val lowLightExposureCompensation = if (aeCompRange != null && aeCompStep != null) {
            chooseLowLightExposureCompensation(
                lower = aeCompRange.lower,
                upper = aeCompRange.upper,
                stepEv = aeCompStep.toFloat()
            )
        } else {
            null
        }

        val edgeModes = characteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        val edgeMode = when {
            edgeModes == null -> null
            CaptureRequest.EDGE_MODE_OFF in edgeModes -> CaptureRequest.EDGE_MODE_OFF
            CaptureRequest.EDGE_MODE_FAST in edgeModes -> CaptureRequest.EDGE_MODE_FAST
            else -> null
        }
        val aberrationModes = characteristics.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES)
        val aberrationMode = when {
            aberrationModes == null -> null
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_OFF in aberrationModes ->
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_OFF
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST in aberrationModes ->
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST
            else -> null
        }
        val nrModes = characteristics.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        val noiseReductionMode = when {
            nrModes == null -> null
            CaptureRequest.NOISE_REDUCTION_MODE_FAST in nrModes -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
            CaptureRequest.NOISE_REDUCTION_MODE_OFF in nrModes -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
            else -> null
        }
        val highQualityNoiseReductionMode = when {
            nrModes == null -> null
            CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY in nrModes -> CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
            else -> noiseReductionMode
        }
        val antibandingModes = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)
        val antibandingAutoSupported = antibandingModes != null &&
            CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO in antibandingModes
        val faceDetectModes = characteristics.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
        val faceDetectOffSupported = faceDetectModes != null &&
            CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF in faceDetectModes
        val sceneModes = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
        val sceneModeDisabledSupported = sceneModes != null &&
            CaptureRequest.CONTROL_SCENE_MODE_DISABLED in sceneModes
        val oisModes = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        val opticalStabilizationOffSupported = oisModes != null &&
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF in oisModes
        val hotPixelModes = characteristics.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES)
        val highQualityHotPixelMode = when {
            hotPixelModes == null -> null
            CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY in hotPixelModes -> CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY
            CaptureRequest.HOT_PIXEL_MODE_FAST in hotPixelModes -> CaptureRequest.HOT_PIXEL_MODE_FAST
            else -> null
        }
        var rotateAndCropNoneSupported = false
        var hasNonNoneRotateAndCropModes = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val rotateAndCropModes = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES)
            if (rotateAndCropModes != null) {
                rotateAndCropNoneSupported = CameraMetadata.SCALER_ROTATE_AND_CROP_NONE in rotateAndCropModes
                hasNonNoneRotateAndCropModes = rotateAndCropModes.any {
                    it != CameraMetadata.SCALER_ROTATE_AND_CROP_NONE
                }
            }
        }
        val capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        val isLogicalMultiCamera = capabilities != null &&
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in capabilities
        val minFocusDistance = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        val afMode = if (minFocusDistance > 0f && afModes != null &&
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes
        ) {
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        } else {
            CaptureRequest.CONTROL_AF_MODE_OFF
        }

        return CachedCameraConfig(
            sensorOrientation = sensorOrientation,
            optimalLowResSize = optimalSize,
            targetFpsRange = targetFpsRange?.let { (lo, hi) -> Range(lo, hi) },
            lowLightSingleFpsRange = lowLightSingle?.let { (lo, hi) -> Range(lo, hi) },
            lowLightFpsRange = lowLightFpsRange?.let { (lo, hi) -> Range(lo, hi) },
            lowLightExposureCompensation = lowLightExposureCompensation,
            edgeMode = edgeMode,
            aberrationMode = aberrationMode,
            noiseReductionMode = noiseReductionMode,
            highQualityNoiseReductionMode = highQualityNoiseReductionMode,
            antibandingAutoSupported = antibandingAutoSupported,
            faceDetectOffSupported = faceDetectOffSupported,
            sceneModeDisabledSupported = sceneModeDisabledSupported,
            opticalStabilizationOffSupported = opticalStabilizationOffSupported,
            highQualityHotPixelMode = highQualityHotPixelMode,
            rotateAndCropNoneSupported = rotateAndCropNoneSupported,
            isLogicalMultiCamera = isLogicalMultiCamera,
            hasNonNoneRotateAndCropModes = hasNonNoneRotateAndCropModes,
            afMode = afMode
        )
    }

    private fun readLiveSensorOrientationDeg(cameraId: String, fallbackDeg: Int): Int {
        return runCatching {
            cameraManager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SENSOR_ORIENTATION)
        }.getOrNull() ?: fallbackDeg
    }

    private fun ExposureGeometryHistory.observe(result: TotalCaptureResult): Long? {
        val stamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
        val id = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)?.takeIf { it.isNotBlank() }
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            result.get(CaptureResult.SCALER_ROTATE_AND_CROP)
        } else null
        record(stamp, id, mode)
        return stamp
    }

    private fun frontCameraId(targetCameraId: String?): String =
        targetCameraId?.takeIf { it.isNotBlank() }
            ?: CameraAvailabilityTracker.findFrontCameraId(cameraManager)
            ?: throw IllegalStateException("未找到前置摄像头")

    private fun configFor(frontId: String, profile: DisplayFoldProfile): CachedCameraConfig {
        // SENSOR_ORIENTATION can change with fold posture even on the same camera ID.
        val key = "${profile.name}:$frontId"
        return cameraConfigCache[key] ?: loadCameraConfig(frontId).also { cameraConfigCache[key] = it }
    }

    /**
     * Camera state callbacks and teardown share cameraDispatcher. Only image and result
     * callbacks run on the worker, under readerLock. The two capture modes differ in exposure
     * and selection, but they must have exactly the same release and cancellation protocol.
     */
    @SuppressLint("MissingPermission")
    private suspend fun <T : Any> withCameraSession(
        frontId: String,
        config: CachedCameraConfig,
        budget: BurstBudget?,
        preferLowLightExposure: Boolean,
        priorReleaseWaitMs: Long,
        result: CompletableDeferred<T>,
        readerLock: Any,
        selector: AutoCloseable,
        onCameraOpened: ((Boolean) -> Unit)?,
        scheduleTeardown: (() -> Unit) -> Unit,
        acquire: suspend (CameraCaptureSession, CaptureRequest, ImageReader, Handler) -> T
    ): T {
        releaseFence.awaitPrevious(budget, priorReleaseWaitMs)
        val captureJob = currentCoroutineContext().job
        captureJob.ensureActive()
        budget?.checkRemaining()
        val release = CameraReleaseFence.Signal()
        var openSubmitted = false
        val captureSize = config.optimalLowResSize
        val openedDevice = CompletableDeferred<CameraDevice>()
        val configuredSession = CompletableDeferred<CameraCaptureSession>()
        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var imageReader: ImageReader? = null
        var closed = false
        var closeRequested = false
        var succeeded = false
        val handler = frameWorker.acquire()

        fun closeDevice(device: CameraDevice) {
            if (closeRequested) return
            closeRequested = true
            try {
                device.close()
            } catch (_: Exception) {
                closeRequested = false // allow teardown to retry
            }
        }

        fun releaseImages() {
            synchronized(readerLock) { runCatching { selector.close() } }
        }

        fun fail(reason: String) {
            val error = IllegalStateException(reason)
            openedDevice.completeExceptionally(error)
            configuredSession.completeExceptionally(error)
            result.completeExceptionally(error)
            releaseImages()
        }

        try {
            captureJob.ensureActive()
            budget?.checkRemaining()
            // acquireLatestImage needs two free slots even while one image awaits AE.
            val reader = ImageReader.newInstance(
                captureSize.width, captureSize.height, ImageFormat.YUV_420_888, 3
            ).also { imageReader = it }

            captureJob.ensureActive()
            budget?.checkRemaining()
            cameraManager.openCamera(frontId, cameraExecutor, object : CameraDevice.StateCallback() {
                // Optional Perfetto intervals use actual device callbacks, not queue
                // time, inference time or the return of CameraDevice.close().
                private var traceName: String? = null

                override fun onOpened(camera: CameraDevice) {
                    release.onOpened()
                    if (closed || !captureJob.isActive || result.isCompleted) {
                        closeDevice(camera)
                        return
                    }
                    onCameraOpened?.invoke(budget != null)
                    if (Trace.isEnabled()) {
                        val name = if (budget == null) "Rotateyes.camera.single" else "Rotateyes.camera.rescue"
                        traceName = name
                        Trace.beginAsyncSection(name, System.identityHashCode(release))
                    }
                    cameraDevice = camera
                    openedDevice.complete(camera)
                }

                override fun onClosed(camera: CameraDevice) {
                    closeRequested = true
                    traceName?.let { Trace.endAsyncSection(it, System.identityHashCode(release)) }
                    traceName = null
                    release.onClosed()
                    if (!closed && !result.isCompleted) fail("前摄已关闭")
                }

                override fun onDisconnected(camera: CameraDevice) {
                    release.onFailure()
                    fail("前摄已断开")
                    closeDevice(camera)
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    release.onFailure()
                    fail("前摄打开失败 (code=$error)")
                    closeDevice(camera)
                }
            })

            openSubmitted = true
            captureJob.ensureActive()
            val device = budget?.awaitSetup { openedDevice.await() } ?: openedDevice.await()
            if (result.isCompleted) return result.await()
            val sessionCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (closed || !captureJob.isActive || result.isCompleted) {
                        runCatching { session.close() }
                        return
                    }
                    captureSession = session
                    configuredSession.complete(session)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    runCatching { session.close() }
                    fail("Camera2 会话配置失败")
                }

                override fun onClosed(session: CameraCaptureSession) {
                    if (!closed && !result.isCompleted) fail("Camera2 会话已中断")
                }
            }
            captureJob.ensureActive()
            budget?.checkRemaining()
            device.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(reader.surface)),
                    cameraExecutor,
                    sessionCallback
                )
            )

            captureJob.ensureActive()
            val session = budget?.awaitSetup { configuredSession.await() } ?: configuredSession.await()
            if (result.isCompleted) return result.await()
            captureJob.ensureActive()
            budget?.checkRemaining()
            // HAL calls may block even after the gesture is superseded. Recheck
            // before configuring the template and before installing any listener.
            val template = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            captureJob.ensureActive()
            budget?.checkRemaining()
            val request = template.apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AF_MODE, config.afMode)
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && config.rotateAndCropNoneSupported) {
                    // Explicitly disable Android 12+ large-screen/foldable compat rotate-and-crop so
                    // ImageReader always receives the raw full-FOV sensor buffer aligned to SENSOR_ORIENTATION.
                    set(CaptureRequest.SCALER_ROTATE_AND_CROP, CameraMetadata.SCALER_ROTATE_AND_CROP_NONE)
                }
                if (config.faceDetectOffSupported) {
                    set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF)
                }
                if (config.sceneModeDisabledSupported) {
                    set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
                }
                if (config.opticalStabilizationOffSupported) {
                    set(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                    )
                }
                config.edgeMode?.let { set(CaptureRequest.EDGE_MODE, it) }
                config.aberrationMode?.let { set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, it) }
                if (budget == null) {
                    val fpsRange = if (preferLowLightExposure) config.lowLightSingleFpsRange else config.targetFpsRange
                    fpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                    config.noiseReductionMode?.let { set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
                } else {
                    (config.lowLightFpsRange ?: config.targetFpsRange)?.let {
                        set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                    }
                    config.lowLightExposureCompensation?.let {
                        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, it)
                    }
                    if (config.antibandingAutoSupported) {
                        set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                    }
                    (config.highQualityNoiseReductionMode ?: config.noiseReductionMode)?.let {
                        set(CaptureRequest.NOISE_REDUCTION_MODE, it)
                    }
                    config.highQualityHotPixelMode?.let {
                        set(CaptureRequest.HOT_PIXEL_MODE, it)
                    }
                }
            }.build()
            captureJob.ensureActive()
            budget?.checkRemaining()
            return acquire(session, request, reader, handler).also { succeeded = true }
        } finally {
            closed = true
            result.cancel()
            // CameraDevice.close() implicitly tears down any active session without waiting for
            // captureSession.close()'s extra synchronous flush (~20-100ms faster camera release).
            val teardown: () -> Unit = {
                // Stop late image callbacks before entering potentially slow HAL IPC.
                synchronized(readerLock) {
                    runCatching { imageReader?.setOnImageAvailableListener(null, null) }
                    runCatching { selector.close() }
                }
                val dev = cameraDevice
                if (dev != null) {
                    closeDevice(dev)
                } else {
                    runCatching { captureSession?.close() }
                }
                // Record the grace start AFTER synchronous dev.close() returns so a slow HAL
                // close IPC does not consume the asynchronous onClosed grace window.
                // An explicit rejection before onOpened owns no streaming device; a pending
                // open, however, can still deliver a device after cancellation.
                if (openSubmitted && (dev != null || !openedDevice.isCompleted)) {
                    releaseFence.retire(release)
                }
                synchronized(readerLock) { runCatching { imageReader?.close() } }
                frameWorker.release(handler)
            }
            if (succeeded) {
                scheduleTeardown(teardown)
            } else {
                teardown()
            }
        }
    }

    /** A failed individual capture may be followed by a usable image. A sequence abort
     * is terminal and will never produce a result for the waiting consumer. */
    private abstract class FrameCallback(
        private val delivery: CompletableDeferred<*>
    ) : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
            delivery.completeExceptionally(IllegalStateException("Camera2 拍摄序列已中止"))
        }
    }

    private suspend fun capture(
        targetCameraId: String?,
        displayProfile: DisplayFoldProfile,
        startMs: Long,
        aeMaxWaitMs: Long,
        aeMaxFrames: Int,
        preferLowLightExposure: Boolean = false,
        onFrameCopied: (CapturedYuvFrame) -> Unit,
        onCameraOpened: ((Boolean) -> Unit)?,
        scheduleTeardown: (() -> Unit) -> Unit
    ): CapturedYuvFrame {
        val job = currentCoroutineContext().job
        job.ensureActive()
        val frontId = frontCameraId(targetCameraId)
        job.ensureActive()
        val config = configFor(frontId, displayProfile)
        // Always query live SENSOR_ORIENTATION (API 32+ allows dynamic changes with fold posture).
        val baseSensorOrientationDeg = readLiveSensorOrientationDeg(frontId, config.sensorOrientation)
        val effectiveAeMaxWaitMs = resolveSingleFrameAeMaxWaitMs(aeMaxWaitMs, preferLowLightExposure)
        val frameResult = CompletableDeferred<CapturedYuvFrame>()
        val readerLock = Any()
        val geometry = ExposureGeometryHistory(baseSensorOrientationDeg, ::readLiveSensorOrientationDeg)
        val frames = object : AeFrameSelector<Image, Array<out Image.Plane>>(
            maxFrames = aeMaxFrames,
            maxWaitMs = effectiveAeMaxWaitMs,
            waitForMetadataBeforeEarlyStop = config.isLogicalMultiCamera || config.hasNonNoneRotateAndCropModes
        ) {
            override fun timestamp(image: Image) = image.timestamp
            override fun readPlanes(image: Image) = image.planes
            override fun sampleLuma(image: Image, planes: Array<out Image.Plane>): Float {
                val y = planes[0]
                return estimateYPlaneLuma(y.buffer, image.width, image.height, y.rowStride, y.pixelStride)
            }
            override fun copyFrame(image: Image, planes: Array<out Image.Plane>): CapturedYuvFrame? {
                if (!job.isActive || frameResult.isCompleted) return null
                val view = geometry.at(image.timestamp)
                return copyYuvImage(
                    cameraId = frontId,
                    image = image,
                    planes = planes,
                    sensorOrientationDeg = view.degrees,
                    rawSensorOrientationDeg = view.rawDegrees,
                    activePhysicalCameraId = view.physicalId,
                    physicalCameraIdSource = view.physicalIdSource,
                    halRotateAndCropMode = view.rotateAndCrop,
                    startMs = startMs
                ).also(onFrameCopied)
            }
        }
        return withCameraSession(
            frontId = frontId,
            config = config,
            budget = null,
            preferLowLightExposure = preferLowLightExposure,
            priorReleaseWaitMs = 0L,
            result = frameResult,
            readerLock = readerLock,
            selector = frames,
            onCameraOpened = onCameraOpened,
            scheduleTeardown = scheduleTeardown
        ) { session, request, reader, handler ->
            // Start the AE deadline after setup. Schedule it only when pending
            // exposure or camera geometry data prevents immediate delivery.
            val sessionStartMs = SystemClock.elapsedRealtime()
            var pendingDeadline: Runnable? = null
            val captureCallback = object : FrameCallback(frameResult) {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    synchronized(readerLock) {
                        if (!job.isActive || frameResult.isCompleted) return
                        try {
                            val stamp = geometry.observe(result)
                            val copied = frames.onResult(
                                stamp,
                                result.get(CaptureResult.CONTROL_AE_STATE)
                            ) ?: return
                            frameResult.publishFrame(copied)
                        } catch (t: Throwable) {
                            frameResult.completeExceptionally(t)
                        }
                    }
                }
            }
            reader.setOnImageAvailableListener({ r ->
                // A concurrent ImageReader.close() invalidates even an already acquired Image.
                synchronized(readerLock) {
                    if (!job.isActive || frameResult.isCompleted) return@setOnImageAvailableListener
                    try {
                        val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                        val copied = frames.onImage(image, SystemClock.elapsedRealtime() - sessionStartMs)
                        if (copied != null) {
                            frameResult.publishFrame(copied)
                        } else if (frames.hasPending && pendingDeadline == null) {
                            val deadline = Runnable {
                                synchronized(readerLock) {
                                    if (!job.isActive || frameResult.isCompleted) return@Runnable
                                    try {
                                        frames.flushPending()?.let { frameResult.publishFrame(it) }
                                    } catch (t: Throwable) {
                                        frameResult.completeExceptionally(t)
                                    }
                                }
                            }
                            pendingDeadline = deadline
                            val elapsed = SystemClock.elapsedRealtime() - sessionStartMs
                            check(handler.postDelayed(deadline, (effectiveAeMaxWaitMs - elapsed).coerceAtLeast(0L))) {
                                "前摄帧回调线程已退出"
                            }
                        }
                    } catch (t: Throwable) {
                        frameResult.completeExceptionally(t)
                    }
                }
            }, handler)
            currentCoroutineContext().ensureActive()
            // CaptureCallback and OnImageAvailableListener execute on the same single-threaded
            // handler, and early-stop only honors exact CaptureResult.SENSOR_TIMESTAMP == image.timestamp.
            try {
                session.setRepeatingRequest(request, captureCallback, handler)
                frameResult.await()
            } finally {
                frameResult.cancel()
                synchronized(readerLock) { pendingDeadline?.let(handler::removeCallbacks) }
            }
        }
    }

    private suspend fun captureBurst(
        targetCameraId: String?,
        displayProfile: DisplayFoldProfile,
        startMs: Long,
        targetFrames: Int,
        maxFrames: Int,
        budget: BurstBudget,
        baselineMeanLuma: Float?,
        priorReleaseWaitMs: Long = 0L,
        onBurstReady: (CapturedYuvBurst) -> Unit,
        onCameraOpened: ((Boolean) -> Unit)?,
        scheduleTeardown: (() -> Unit) -> Unit
    ): CapturedYuvBurst {
        budget.checkRemaining()
        val job = currentCoroutineContext().job
        job.ensureActive()
        val frontId = frontCameraId(targetCameraId)
        job.ensureActive()
        val config = configFor(frontId, displayProfile)
        val baseSensorOrientationDeg = readLiveSensorOrientationDeg(frontId, config.sensorOrientation)
        val burstResult = CompletableDeferred<CapturedYuvBurst>()
        val readerLock = Any()
        val geometry = ExposureGeometryHistory(baseSensorOrientationDeg, ::readLiveSensorOrientationDeg)
        val selector = object : DarkRescueBurstSelector<Image, Array<out Image.Plane>>(
            targetFrames = targetFrames,
            maxFrames = maxFrames,
            totalBudgetMs = budget.totalMs,
            baselineMeanLuma = baselineMeanLuma,
            waitForLastFrameMetadata = config.isLogicalMultiCamera || config.hasNonNoneRotateAndCropModes
        ) {
            override fun timestamp(image: Image) = image.timestamp
            override fun readPlanes(image: Image) = image.planes
            private val samples = IntArray(64)
            override fun sampleStats(image: Image, planes: Array<out Image.Plane>): YPlaneGridStats {
                val y = planes[0]
                return estimateYPlaneGridStats(y.buffer, image.width, image.height, y.rowStride, y.pixelStride, samples)
            }
            override fun confirmBlack(image: Image, planes: Array<out Image.Plane>): Boolean {
                val y = planes[0]
                return y.pixelStride == 1 && confirmBlackPlane(y.buffer, image.width, image.height, y.rowStride)
            }
            override fun annotateFrameMetadata(frame: CapturedYuvFrame, stamp: Long) =
                geometry.at(stamp).annotate(frame)
            override fun copyFrame(image: Image, planes: Array<out Image.Plane>): CapturedYuvFrame? {
                if (!job.isActive || burstResult.isCompleted) return null
                val view = geometry.at(image.timestamp)
                return copyYuvImage(
                    cameraId = frontId,
                    image = image,
                    planes = planes,
                    sensorOrientationDeg = view.degrees,
                    rawSensorOrientationDeg = view.rawDegrees,
                    activePhysicalCameraId = view.physicalId,
                    physicalCameraIdSource = view.physicalIdSource,
                    halRotateAndCropMode = view.rotateAndCrop,
                    startMs = startMs
                )
            }
        }
        return withCameraSession(
            frontId = frontId,
            config = config,
            budget = budget,
            preferLowLightExposure = false,
            priorReleaseWaitMs = priorReleaseWaitMs,
            result = burstResult,
            readerLock = readerLock,
            selector = selector,
            onCameraOpened = onCameraOpened,
            scheduleTeardown = scheduleTeardown
        ) { session, request, reader, handler ->
            val sessionStartMs = SystemClock.elapsedRealtime()
            val captureCallback = object : FrameCallback(burstResult) {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    synchronized(readerLock) {
                        if (!job.isActive || burstResult.isCompleted) return
                        try {
                            val stamp = geometry.observe(result)
                            val now = SystemClock.elapsedRealtime()
                            val burst = selector.onResult(
                                sensorTimestampNs = stamp,
                                aeState = result.get(CaptureResult.CONTROL_AE_STATE),
                                exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                                iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                                totalElapsedMs = now - startMs
                            ) ?: return
                            onBurstReady(burst)
                            burstResult.publishBurst(burst)
                        } catch (t: Throwable) {
                            burstResult.completeExceptionally(t)
                        }
                    }
                }
            }
            reader.setOnImageAvailableListener({ r ->
                synchronized(readerLock) {
                    if (!job.isActive || burstResult.isCompleted) return@setOnImageAvailableListener
                    try {
                        val now = SystemClock.elapsedRealtime()
                        if (now - startMs > budget.totalMs) return@setOnImageAvailableListener
                        val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                        val burst = selector.onImage(
                            image = image,
                            totalElapsedMs = now - startMs,
                            sessionElapsedMs = now - sessionStartMs
                        ) ?: return@setOnImageAvailableListener
                        onBurstReady(burst)
                        burstResult.publishBurst(burst)
                    } catch (t: Throwable) {
                        burstResult.completeExceptionally(t)
                    }
                }
            }, handler)
            currentCoroutineContext().ensureActive()
            budget.checkRemaining()
            session.setRepeatingRequest(request, captureCallback, handler)
            budget.awaitFrames(burstResult, readerLock, selector::flushIfReady, onBurstReady)
        }
    }

    private fun copyYuvImage(
        cameraId: String,
        image: Image,
        planes: Array<out Image.Plane>,
        sensorOrientationDeg: Int,
        rawSensorOrientationDeg: Int = sensorOrientationDeg,
        activePhysicalCameraId: String? = null,
        physicalCameraIdSource: PhysicalCameraIdSource = if (activePhysicalCameraId != null) {
            PhysicalCameraIdSource.EXACT
        } else {
            PhysicalCameraIdSource.UNKNOWN
        },
        halRotateAndCropMode: Int? = null,
        startMs: Long
    ): CapturedYuvFrame {
        require(planes.isNotEmpty()) { "前摄 YUV 图像布局无效" }
        val yPlane = planes[0]
        val uPlane = planes.getOrNull(1)
        val vPlane = planes.getOrNull(2)
        return copyYuvBuffers(
            width = image.width,
            height = image.height,
            yBuffer = yPlane.buffer,
            yRowStride = yPlane.rowStride,
            yPixelStride = yPlane.pixelStride,
            uBuffer = uPlane?.buffer,
            uRowStride = uPlane?.rowStride ?: 0,
            uPixelStride = uPlane?.pixelStride ?: 0,
            vBuffer = vPlane?.buffer,
            vRowStride = vPlane?.rowStride ?: 0,
            vPixelStride = vPlane?.pixelStride ?: 0
        ) { y, u, v, uvRowStride, uvPixelStride ->
            CapturedYuvFrame(
                cameraId = cameraId,
                width = image.width,
                height = image.height,
                sensorOrientationDeg = sensorOrientationDeg,
                yPlane = y,
                uPlane = u,
                vPlane = v,
                yRowStride = yPlane.rowStride,
                uvRowStride = uvRowStride,
                uvPixelStride = uvPixelStride,
                captureDurationMs = SystemClock.elapsedRealtime() - startMs,
                activePhysicalCameraId = activePhysicalCameraId,
                halRotateAndCropMode = halRotateAndCropMode,
                rawSensorOrientationDeg = rawSensorOrientationDeg,
                physicalCameraIdSource = physicalCameraIdSource
            )
        }
    }

    companion object {
        // Covers the 2.4 s follow-up and immediate camera fallback. Handler delays use
        // uptime and never wake a sleeping device. Camera resources still close per shot.
        private const val FRAME_WORKER_IDLE_MS = 3_000L

        /**
         * Chooses the smallest YUV_420_888 size with short edge >= 180 and closest to 320x240,
         * mildly penalizing ultra-wide/tall aspect ratios (> 3:2) so 4:3 outputs stay preferred.
         * When [activeArrayAspectRatio] is valid, also penalizes narrow-cropped modes deviating
         * > 8% from the sensor's full active array so close-up and side-lying faces keep full FOV.
         */
        fun chooseOptimalLowResSize(sizes: Array<Size>, activeArrayAspectRatio: Float? = null): Size {
            if (sizes.isEmpty()) return Size(320, 240)
            val (width, height) = chooseOptimalLowResPair(
                sizes = sizes.map { it.width to it.height },
                activeArrayAspectRatio = activeArrayAspectRatio
            )
            return Size(width, height)
        }
    }
}
