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
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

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
    val iso: Int? = null
) {
    fun clear() {
        yPlane.fill(0)
        uPlane.fill(0)
        vPlane.fill(0)
    }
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
    val maxLuma: Int
) {
    /**
     * True bimodal backlight: a bright lamp/window highlight (p95 >= 180) pins AE while the
     * majority of the scene (median < 42) stays crushed in shadow, even though meanLuma is 55..85.
     * Used ONLY for zero-camera-reopen Stage 4A local CLAHE (never triggers Stage 4B reopen).
     */
    fun isBimodalBacklight(): Boolean = meanLuma < 85f && medianLuma < 42f && p95Luma >= 180
}

/** Treat this camera's timeout as a failed attempt. Outer probe cancellation must still propagate. */
internal suspend fun <T : Any> withCameraWatchdog(timeoutMs: Long, block: suspend () -> T): T =
    withTimeoutOrNull(timeoutMs) { block() } ?: throw TimeoutException("前摄抓拍超时")

/**
 * Picks an optimal Camera2 AE target FPS range from `(lower, upper)` pairs.
 * Prefers fixed high-fps ranges such as `(30, 30)` or otherwise the highest `upper <= 30`
 * with the highest `lower` so the HAL does not throttle down to 15 fps during one-shot capture.
 */
internal fun chooseOptimalAeFpsRange(ranges: List<Pair<Int, Int>>): Pair<Int, Int>? {
    val valid = ranges.filter { (lo, hi) -> lo > 0 && hi >= lo }
    if (valid.isEmpty()) return null
    val capped = valid.filter { (_, hi) -> hi <= 30 }
    if (capped.isNotEmpty()) {
        return capped.maxWithOrNull(compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first })
    }
    return valid.minWithOrNull(compareBy<Pair<Int, Int>> { it.second }.thenByDescending { it.first })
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
    if (upper <= 0 || !stepEv.isFinite() || stepEv <= 0f || targetEv <= 0f) return null
    val steps = kotlin.math.round(targetEv / stepEv).toInt().coerceIn(lower, upper)
    return steps.takeIf { it > 0 }
}

private inline fun sampleYPlaneGridStats(
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int,
    size: Int,
    readUnsignedByte: (Int) -> Int
): YPlaneGridStats {
    if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0 || size <= 0) {
        return YPlaneGridStats(0f, 0f, 0, 0)
    }
    // A shortened final row is valid, but a partial grid must not authorize an early stop.
    val rowBytes = (width - 1L) * pixelStride + 1L
    if (rowBytes > rowStride || (height - 1L) * rowStride + rowBytes > size) {
        return YPlaneGridStats(0f, 0f, 0, 0)
    }
    var sum = 0
    var maxV = 0
    val samples = IntArray(64)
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
    return YPlaneGridStats(meanLuma = sum / 64f, medianLuma = median, p95Luma = samples[60], maxLuma = maxV)
}

private inline fun sampleYPlaneGridLuma(
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int,
    size: Int,
    readUnsignedByte: (Int) -> Int
): Float {
    if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0 || size <= 0) return 0f
    var sum = 0
    // A shortened final row is valid, but a partial grid must not authorize an early stop.
    val rowBytes = (width - 1L) * pixelStride + 1L
    if (rowBytes > rowStride || (height - 1L) * rowStride + rowBytes > size) return 0f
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
    pixelStride: Int = 1
): YPlaneGridStats {
    val start = yBuffer.position()
    return sampleYPlaneGridStats(
        width = width,
        height = height,
        rowStride = rowStride,
        pixelStride = pixelStride,
        size = yBuffer.remaining()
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
    private val exposuresNs = LongArray(RING_SIZE)
    private val isoValues = IntArray(RING_SIZE)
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
        exposuresNs[writeIndex] = (exposureTimeNs ?: 0L).coerceAtLeast(0L)
        isoValues[writeIndex] = (iso ?: 0).coerceAtLeast(0)
        writeIndex = (writeIndex + 1) % RING_SIZE
        return settled
    }

    /** null = no matching result yet. An unusable timestamp can never be matched. */
    fun convergenceForImage(imageTimestampNs: Long): Boolean? {
        if (imageTimestampNs <= 0L) return false
        for (i in timestamps.indices) {
            if (timestamps[i] == imageTimestampNs) return converged[i]
        }
        return null
    }

    fun exposureForImage(imageTimestampNs: Long): Long? {
        if (imageTimestampNs <= 0L) return null
        for (i in timestamps.indices) {
            if (timestamps[i] == imageTimestampNs) return exposuresNs[i].takeIf { it > 0L }
        }
        return null
    }

    fun isoForImage(imageTimestampNs: Long): Int? {
        if (imageTimestampNs <= 0L) return null
        for (i in timestamps.indices) {
            if (timestamps[i] == imageTimestampNs) return isoValues[i].takeIf { it > 0 }
        }
        return null
    }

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
    private val maxWaitMs: Long
) : AutoCloseable {
    protected abstract fun timestamp(image: I): Long
    protected abstract fun readPlanes(image: I): P
    protected abstract fun sampleLuma(image: I, planes: P): Float
    protected abstract fun copyFrame(image: I, planes: P): CapturedYuvFrame?

    private val tracker = TimestampedAeTracker()
    private var frameNumber = 0
    private var finished = false
    private var pending: I? = null
    private var pendingPlanes: P? = null
    private var pendingTimestamp = 0L

    /** Takes ownership immediately, including failures while reading image metadata. */
    fun onImage(image: I, elapsedMs: Long): CapturedYuvFrame? {
        try {
            if (finished) return null
            discardPending()
            val stamp = if (++frameNumber > 1) timestamp(image) else 0L
            val settled = tracker.convergenceForImage(stamp)
            val planes = selectCapturePlanes(
                frameNumber, elapsedMs, maxFrames, maxWaitMs, settled == true,
                readPlanes = { readPlanes(image) },
                sampleLuma = { sampleLuma(image, it) },
                onUnsettled = {
                    if (settled == null) {
                        pendingTimestamp = stamp
                        pendingPlanes = it
                        pending = image
                    }
                }
            ) ?: return null
            finished = true
            return copyFrame(image, planes)
        } finally {
            if (image !== pending) image.close()
        }
    }

    fun onResult(sensorTimestampNs: Long?, aeState: Int?): CapturedYuvFrame? {
        if (finished) return null
        val settled = tracker.recordResult(sensorTimestampNs, aeState)
        val image = pending ?: return null
        if (sensorTimestampNs != pendingTimestamp) return null
        try {
            if (!settled) return null
            finished = true
            return copyFrame(image, checkNotNull(pendingPlanes))
        } finally {
            discardPending()
        }
    }

    private fun discardPending() {
        val image = pending ?: return
        pending = null
        pendingPlanes = null
        image.close()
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
    assemble: (ByteArray, ByteArray, ByteArray) -> CapturedYuvFrame
): CapturedYuvFrame {
    // Allocate all destinations before copying any sensitive bytes.
    val yCopy = ByteArray(y.remaining())
    val uCopy = ByteArray(u.remaining())
    val vCopy = ByteArray(v.remaining())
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

internal fun CompletableDeferred<CapturedYuvFrame>.publishFrame(frame: CapturedYuvFrame) {
    // Disconnect, timeout or cancellation may win while the image listener is copying.
    if (!complete(frame)) frame.clear()
}

internal fun CompletableDeferred<CapturedYuvBurst>.publishBurst(burst: CapturedYuvBurst) {
    if (!complete(burst)) burst.clear()
}

/**
 * Rolling multi-frame collector for Camera2 dark-rescue bursts.
 * - Drops frame #1 (cold-start warm-up before relaxed FPS + positive EV takes effect).
 * - Keeps a rolling window of the latest [targetFrames] frames (scrubbing evicted frames immediately)
 *   so fast 30fps HALs finish AE ramp-up while slow 8-12fps long-exposure HALs keep every long frame.
 * - Early-aborts covered/pitch-black lenses once [pitchBlackMinFrames] & [pitchBlackMinElapsedMs]
 *   confirm near-zero photons even under boosted exposure.
 * - Closes every incoming [Image] immediately in `finally` and scrubs buffered frames on [close].
 */
internal abstract class DarkRescueBurstSelector<I : AutoCloseable, P : Any>(
    private val targetFrames: Int = 4,
    private val maxFrames: Int = 5,
    private val totalBudgetMs: Long = 850L,
    private val pitchBlackMinFrames: Int = 3,
    private val pitchBlackMinSessionMs: Long = 220L
) : AutoCloseable {
    protected abstract fun timestamp(image: I): Long
    protected abstract fun readPlanes(image: I): P
    protected abstract fun sampleStats(image: I, planes: P): YPlaneGridStats
    protected abstract fun copyFrame(image: I, planes: P): CapturedYuvFrame?

    private val tracker = TimestampedAeTracker()
    private val collected = ArrayDeque<CapturedYuvFrame>(targetFrames + 1)
    private var frameNumber = 0
    private var finished = false
    private var lastTimestamp = 0L
    private var lastTotalElapsedMs = 0L
    private var lastMeanLuma = 0f
    private var maxExposureTimeNs: Long? = null
    private var maxIso: Int? = null

    private fun isEnoughForEarlyStop(count: Int, meanLuma: Float, aeSettled: Boolean): Boolean {
        if (!aeSettled) return false
        return when {
            count >= 1 && meanLuma >= 42f -> true
            count >= 2 && meanLuma >= 28f -> true
            count >= 3 && meanLuma >= 18f -> true
            else -> false
        }
    }

    private fun updateMaxTelemetry(exposureTimeNs: Long?, iso: Int?) {
        if (exposureTimeNs != null && exposureTimeNs > 0L) {
            maxExposureTimeNs = maxOf(maxExposureTimeNs ?: 0L, exposureTimeNs)
        }
        if (iso != null && iso > 0) {
            maxIso = maxOf(maxIso ?: 0, iso)
        }
    }

    fun onImage(image: I, totalElapsedMs: Long, sessionElapsedMs: Long): CapturedYuvBurst? {
        try {
            if (finished) return null
            if (++frameNumber < 2) return null
            val stamp = timestamp(image)
            val planes = readPlanes(image)
            val stats = sampleStats(image, planes)
            val isPitchBlack = frameNumber >= pitchBlackMinFrames &&
                sessionElapsedMs >= pitchBlackMinSessionMs &&
                stats.meanLuma < 1.0f && stats.maxLuma < 5

            val rawCopied = copyFrame(image, planes) ?: return null
            val expNs = tracker.exposureForImage(stamp)
            val iso = tracker.isoForImage(stamp)
            updateMaxTelemetry(expNs, iso)
            val copied = if (expNs != null || iso != null) {
                rawCopied.copy(exposureTimeNs = expNs, iso = iso)
            } else {
                rawCopied
            }
            lastTimestamp = stamp
            lastTotalElapsedMs = totalElapsedMs
            lastMeanLuma = stats.meanLuma

            if (isPitchBlack) {
                clearCollected()
                finished = true
                return CapturedYuvBurst(
                    frames = listOf(copied),
                    captureDurationMs = totalElapsedMs,
                    abortedPitchBlack = true,
                    maxExposureTimeNs = maxExposureTimeNs,
                    maxIso = maxIso
                )
            }

            collected.addLast(copied)
            while (collected.size > targetFrames) {
                collected.removeFirst().clear()
            }

            val aeSettled = tracker.convergenceForImage(stamp) == true
            val ready = isEnoughForEarlyStop(collected.size, stats.meanLuma, aeSettled) ||
                collected.size >= targetFrames ||
                totalElapsedMs >= totalBudgetMs ||
                frameNumber >= maxFrames
            if (!ready) return null

            finished = true
            val out = collected.toList()
            collected.clear()
            return CapturedYuvBurst(
                frames = out,
                captureDurationMs = totalElapsedMs,
                abortedPitchBlack = false,
                maxExposureTimeNs = maxExposureTimeNs,
                maxIso = maxIso
            )
        } finally {
            image.close()
        }
    }

    fun onResult(
        sensorTimestampNs: Long?,
        aeState: Int?,
        exposureTimeNs: Long? = null,
        iso: Int? = null,
        totalElapsedMs: Long = lastTotalElapsedMs
    ): CapturedYuvBurst? {
        if (finished) return null
        updateMaxTelemetry(exposureTimeNs, iso)
        val settled = tracker.recordResult(sensorTimestampNs, aeState, exposureTimeNs, iso)
        if (!settled || collected.isEmpty() || sensorTimestampNs != lastTimestamp) return null
        if (!isEnoughForEarlyStop(collected.size, lastMeanLuma, aeSettled = true) && collected.size < targetFrames) {
            return null
        }
        finished = true
        val out = collected.toList()
        collected.clear()
        return CapturedYuvBurst(
            frames = out,
            captureDurationMs = maxOf(lastTotalElapsedMs, totalElapsedMs),
            abortedPitchBlack = false,
            maxExposureTimeNs = maxExposureTimeNs,
            maxIso = maxIso
        )
    }

    /** Flush any already-collected frames when the wall-clock [totalBudgetMs] deadline fires. */
    fun flushIfReady(totalElapsedMs: Long): CapturedYuvBurst? {
        if (finished || collected.isEmpty()) return null
        finished = true
        val out = collected.toList()
        collected.clear()
        return CapturedYuvBurst(
            frames = out,
            captureDurationMs = maxOf(lastTotalElapsedMs, totalElapsedMs),
            abortedPitchBlack = false,
            maxExposureTimeNs = maxExposureTimeNs,
            maxIso = maxIso
        )
    }

    private fun clearCollected() {
        while (collected.isNotEmpty()) {
            collected.removeFirst().clear()
        }
    }

    override fun close() {
        finished = true
        clearCollected()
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
        block: suspend (scheduleAsyncTeardown: (suspend () -> Unit) -> Job) -> T
    ): T = captureMutex.withLock {
        pendingTeardown?.join()
        pendingTeardown = null
        var scheduled: Job? = null
        try {
            block { teardown ->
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
        val lowLightFpsRange: Range<Int>?,
        val lowLightExposureCompensation: Int?,
        val edgeMode: Int?,
        val aberrationMode: Int?,
        val noiseReductionMode: Int?,
        val highQualityNoiseReductionMode: Int?,
        val antibandingAutoSupported: Boolean
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraConfigCache = ConcurrentHashMap<String, CachedCameraConfig>()

    // Serialize Camera2 callbacks and teardown, even after a timeout. The executor still
    // receives a late onOpened and closes that device independently of the frame worker.
    private val cameraDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val cameraExecutor = cameraDispatcher.asExecutor()
    private val teardownScope = CoroutineScope(SupervisorJob() + cameraDispatcher)
    private val asyncCloser = AsyncCameraCloser(teardownScope)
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
        onCameraClosed: (() -> Unit)? = null
    ): CapturedYuvFrame {
        // Include serialization behind the previous camera close, setup and the actual image copy.
        val startMs = SystemClock.elapsedRealtime()
        // Cancellation can win the race between completing the copy and returning to the caller.
        val copiedFrame = AtomicReference<CapturedYuvFrame?>(null)
        val closedNotified = AtomicBoolean(false)
        val notifyClosedOnce: () -> Unit = {
            if (closedNotified.compareAndSet(false, true)) {
                onCameraClosed?.invoke()
            }
        }
        var scheduledTeardown: Job? = null
        return try {
            withCameraWatchdog(watchdogTimeoutMs) {
                asyncCloser.runSerialized { scheduleAsyncTeardown ->
                    withContext(cameraDispatcher) {
                        capture(
                            targetCameraId = targetCameraId,
                            displayProfile = displayProfile,
                            startMs = startMs,
                            aeMaxWaitMs = aeMaxWaitMs,
                            aeMaxFrames = aeMaxFrames,
                            onFrameCopied = { copiedFrame.set(it) },
                            scheduleTeardown = { teardown ->
                                scheduledTeardown = scheduleAsyncTeardown {
                                    try {
                                        teardown()
                                    } finally {
                                        notifyClosedOnce()
                                    }
                                }
                            }
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            copiedFrame.getAndSet(null)?.clear()
            val inFlight = scheduledTeardown
            if (inFlight != null) {
                withContext(NonCancellable) { inFlight.join() }
            }
            notifyClosedOnce()
            throw t
        }
    }

    /**
     * Fallback-only multi-frame low-light rescue capture. Relaxes the AE FPS floor so the ISP can
     * extend exposure time beyond 33 ms, boosts AE exposure compensation (+1.8 EV clamped to range),
     * enables HIGH_QUALITY ISP noise reduction when available, and captures a rolling 4-frame burst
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
        onCameraClosed: (() -> Unit)? = null
    ): CapturedYuvBurst {
        val startMs = SystemClock.elapsedRealtime()
        val copiedBurst = AtomicReference<CapturedYuvBurst?>(null)
        val closedNotified = AtomicBoolean(false)
        val notifyClosedOnce: () -> Unit = {
            if (closedNotified.compareAndSet(false, true)) {
                onCameraClosed?.invoke()
            }
        }
        var scheduledTeardown: Job? = null
        return try {
            withCameraWatchdog(watchdogTimeoutMs) {
                asyncCloser.runSerialized { scheduleAsyncTeardown ->
                    withContext(cameraDispatcher) {
                        captureBurst(
                            targetCameraId = targetCameraId,
                            displayProfile = displayProfile,
                            startMs = startMs,
                            targetFrames = targetFrames,
                            maxFrames = maxFrames,
                            totalBudgetMs = totalBudgetMs,
                            onBurstReady = { copiedBurst.set(it) },
                            scheduleTeardown = { teardown ->
                                scheduledTeardown = scheduleAsyncTeardown {
                                    try {
                                        teardown()
                                    } finally {
                                        notifyClosedOnce()
                                    }
                                }
                            }
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            copiedBurst.getAndSet(null)?.clear()
            val inFlight = scheduledTeardown
            if (inFlight != null) {
                withContext(NonCancellable) { inFlight.join() }
            }
            notifyClosedOnce()
            throw t
        }
    }

    private fun loadCameraConfig(cameraId: String): CachedCameraConfig {
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
        val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
        val streamMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException("无法获取前摄输出尺寸")
        val optimalSize = chooseOptimalLowResSize(
            streamMap.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
        )
        val fpsRanges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { it.lower to it.upper }
            .orEmpty()
        val targetFpsRange = chooseOptimalAeFpsRange(fpsRanges)?.let { (lo, hi) -> Range(lo, hi) }
        val lowLightFpsRange = chooseLowLightRescueAeFpsRange(fpsRanges)?.let { (lo, hi) -> Range(lo, hi) }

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

        return CachedCameraConfig(
            sensorOrientation = sensorOrientation,
            optimalLowResSize = optimalSize,
            targetFpsRange = targetFpsRange,
            lowLightFpsRange = lowLightFpsRange,
            lowLightExposureCompensation = lowLightExposureCompensation,
            edgeMode = edgeMode,
            aberrationMode = aberrationMode,
            noiseReductionMode = noiseReductionMode,
            highQualityNoiseReductionMode = highQualityNoiseReductionMode,
            antibandingAutoSupported = antibandingAutoSupported
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun capture(
        targetCameraId: String?,
        displayProfile: DisplayFoldProfile,
        startMs: Long,
        aeMaxWaitMs: Long,
        aeMaxFrames: Int,
        onFrameCopied: (CapturedYuvFrame) -> Unit,
        scheduleTeardown: (() -> Unit) -> Unit
    ): CapturedYuvFrame {
        val frontId = targetCameraId?.takeIf { it.isNotBlank() }
            ?: CameraAvailabilityTracker.findFrontCameraId(cameraManager)
            ?: throw IllegalStateException("未找到前置摄像头")

        // Characteristics (notably SENSOR_ORIENTATION on API 32+ foldables) can change per fold posture.
        val cacheKey = "${displayProfile.name}:$frontId"
        val config = cameraConfigCache[cacheKey]
            ?: loadCameraConfig(frontId).also { cameraConfigCache[cacheKey] = it }
        val sensorOrientation = config.sensorOrientation
        val captureSize = config.optimalLowResSize
        val openedDevice = CompletableDeferred<CameraDevice>()
        val configuredSession = CompletableDeferred<CameraCaptureSession>()
        val frameResult = CompletableDeferred<CapturedYuvFrame>()
        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var imageReader: ImageReader? = null
        var closed = false
        var succeeded = false
        val readerLock = Any()
        val frames = object : AeFrameSelector<Image, Array<out Image.Plane>>(aeMaxFrames, aeMaxWaitMs) {
            override fun timestamp(image: Image) = image.timestamp
            override fun readPlanes(image: Image) = image.planes
            override fun sampleLuma(image: Image, planes: Array<out Image.Plane>): Float {
                val y = planes[0]
                return estimateYPlaneLuma(y.buffer, image.width, image.height, y.rowStride, y.pixelStride)
            }
            override fun copyFrame(image: Image, planes: Array<out Image.Plane>): CapturedYuvFrame? {
                if (frameResult.isCompleted) return null
                return copyYuvImage(frontId, image, planes, sensorOrientation, startMs).also(onFrameCopied)
            }
        }
        val handler = frameWorker.acquire()

        fun releasePendingImage() {
            synchronized(readerLock) { runCatching { frames.close() } }
        }

        fun fail(reason: String) {
            val error = IllegalStateException(reason)
            openedDevice.completeExceptionally(error)
            configuredSession.completeExceptionally(error)
            frameResult.completeExceptionally(error)
            releasePendingImage()
        }

        try {
            // acquireLatestImage needs two free slots even while one image awaits AE.
            val reader = ImageReader.newInstance(
                captureSize.width, captureSize.height, ImageFormat.YUV_420_888, 3
            ).also { imageReader = it }

            currentCoroutineContext().ensureActive()
            cameraManager.openCamera(frontId, cameraExecutor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (closed) {
                        runCatching { camera.close() }
                        return
                    }
                    cameraDevice = camera
                    openedDevice.complete(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    fail("前摄已断开")
                    runCatching { camera.close() }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    fail("前摄打开失败 (code=$error)")
                    runCatching { camera.close() }
                }
            })

            val device = openedDevice.await()
            val sessionCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (closed) {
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
            }
            device.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(reader.surface)),
                    cameraExecutor,
                    sessionCallback
                )
            )

            val session = configuredSession.await()
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                config.targetFpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                config.edgeMode?.let { set(CaptureRequest.EDGE_MODE, it) }
                config.aberrationMode?.let { set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, it) }
                config.noiseReductionMode?.let { set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            }.build()

            // Don't count HAL startup as AE time.
            val sessionStartMs = SystemClock.elapsedRealtime()
            val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    synchronized(readerLock) {
                        if (frameResult.isCompleted) return
                        try {
                            val copied = frames.onResult(
                                result.get(CaptureResult.SENSOR_TIMESTAMP),
                                result.get(CaptureResult.CONTROL_AE_STATE)
                            ) ?: return
                            frameResult.publishFrame(copied)
                        } catch (e: Exception) {
                            frameResult.completeExceptionally(e)
                        }
                    }
                }
            }
            reader.setOnImageAvailableListener({ r ->
                // A concurrent ImageReader.close() invalidates even an already acquired Image.
                synchronized(readerLock) {
                    if (frameResult.isCompleted) return@setOnImageAvailableListener
                    try {
                        val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                        val copied = frames.onImage(image, SystemClock.elapsedRealtime() - sessionStartMs)
                            ?: return@setOnImageAvailableListener
                        frameResult.publishFrame(copied)
                    } catch (e: Exception) {
                        frameResult.completeExceptionally(e)
                    }
                }
            }, handler)
            currentCoroutineContext().ensureActive()
            // CaptureCallback and OnImageAvailableListener execute on the same single-threaded
            // handler, and early-stop only honors exact CaptureResult.SENSOR_TIMESTAMP == image.timestamp.
            session.setRepeatingRequest(request, captureCallback, handler)
            return frameResult.await().also { succeeded = true }
        } finally {
            closed = true
            frameResult.cancel()
            // CameraDevice.close() implicitly tears down any active session without waiting for
            // captureSession.close()'s extra synchronous flush (~20-100ms faster camera release).
            val teardown: () -> Unit = {
                releasePendingImage()
                val dev = cameraDevice
                if (dev != null) {
                    runCatching { dev.close() }
                } else {
                    runCatching { captureSession?.close() }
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

    @SuppressLint("MissingPermission")
    private suspend fun captureBurst(
        targetCameraId: String?,
        displayProfile: DisplayFoldProfile,
        startMs: Long,
        targetFrames: Int,
        maxFrames: Int,
        totalBudgetMs: Long,
        onBurstReady: (CapturedYuvBurst) -> Unit,
        scheduleTeardown: (() -> Unit) -> Unit
    ): CapturedYuvBurst {
        val frontId = targetCameraId?.takeIf { it.isNotBlank() }
            ?: CameraAvailabilityTracker.findFrontCameraId(cameraManager)
            ?: throw IllegalStateException("未找到前置摄像头")

        val cacheKey = "${displayProfile.name}:$frontId"
        val config = cameraConfigCache[cacheKey]
            ?: loadCameraConfig(frontId).also { cameraConfigCache[cacheKey] = it }
        val sensorOrientation = config.sensorOrientation
        val captureSize = config.optimalLowResSize
        val openedDevice = CompletableDeferred<CameraDevice>()
        val configuredSession = CompletableDeferred<CameraCaptureSession>()
        val burstResult = CompletableDeferred<CapturedYuvBurst>()
        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var imageReader: ImageReader? = null
        var closed = false
        var succeeded = false
        val readerLock = Any()
        val selector = object : DarkRescueBurstSelector<Image, Array<out Image.Plane>>(
            targetFrames = targetFrames,
            maxFrames = maxFrames,
            totalBudgetMs = totalBudgetMs
        ) {
            override fun timestamp(image: Image) = image.timestamp
            override fun readPlanes(image: Image) = image.planes
            override fun sampleStats(image: Image, planes: Array<out Image.Plane>): YPlaneGridStats {
                val y = planes[0]
                return estimateYPlaneGridStats(y.buffer, image.width, image.height, y.rowStride, y.pixelStride)
            }
            override fun copyFrame(image: Image, planes: Array<out Image.Plane>): CapturedYuvFrame? {
                if (burstResult.isCompleted) return null
                return copyYuvImage(frontId, image, planes, sensorOrientation, startMs)
            }
        }
        val handler = frameWorker.acquire()

        fun releaseBufferedFrames() {
            synchronized(readerLock) { runCatching { selector.close() } }
        }

        fun fail(reason: String) {
            val error = IllegalStateException(reason)
            openedDevice.completeExceptionally(error)
            configuredSession.completeExceptionally(error)
            burstResult.completeExceptionally(error)
            releaseBufferedFrames()
        }

        try {
            val reader = ImageReader.newInstance(
                captureSize.width, captureSize.height, ImageFormat.YUV_420_888, 3
            ).also { imageReader = it }

            currentCoroutineContext().ensureActive()
            cameraManager.openCamera(frontId, cameraExecutor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (closed) {
                        runCatching { camera.close() }
                        return
                    }
                    cameraDevice = camera
                    openedDevice.complete(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    fail("前摄已断开")
                    runCatching { camera.close() }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    fail("前摄打开失败 (code=$error)")
                    runCatching { camera.close() }
                }
            })

            val device = openedDevice.await()
            val sessionCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (closed) {
                        runCatching { session.close() }
                        return
                    }
                    captureSession = session
                    configuredSession.complete(session)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    runCatching { session.close() }
                    fail("Camera2 暗光补拍会话配置失败")
                }
            }
            device.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(reader.surface)),
                    cameraExecutor,
                    sessionCallback
                )
            )

            val session = configuredSession.await()
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                (config.lowLightFpsRange ?: config.targetFpsRange)?.let {
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                }
                config.lowLightExposureCompensation?.let {
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, it)
                }
                if (config.antibandingAutoSupported) {
                    set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO)
                }
                config.edgeMode?.let { set(CaptureRequest.EDGE_MODE, it) }
                config.aberrationMode?.let { set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, it) }
                (config.highQualityNoiseReductionMode ?: config.noiseReductionMode)?.let {
                    set(CaptureRequest.NOISE_REDUCTION_MODE, it)
                }
            }.build()

            val sessionStartMs = SystemClock.elapsedRealtime()
            val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    synchronized(readerLock) {
                        if (burstResult.isCompleted) return
                        try {
                            val now = SystemClock.elapsedRealtime()
                            val burst = selector.onResult(
                                sensorTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP),
                                aeState = result.get(CaptureResult.CONTROL_AE_STATE),
                                exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                                iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                                totalElapsedMs = now - startMs
                            ) ?: return
                            onBurstReady(burst)
                            burstResult.publishBurst(burst)
                        } catch (e: Exception) {
                            burstResult.completeExceptionally(e)
                        }
                    }
                }
            }
            reader.setOnImageAvailableListener({ r ->
                synchronized(readerLock) {
                    if (burstResult.isCompleted) return@setOnImageAvailableListener
                    try {
                        val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                        val now = SystemClock.elapsedRealtime()
                        val burst = selector.onImage(
                            image = image,
                            totalElapsedMs = now - startMs,
                            sessionElapsedMs = now - sessionStartMs
                        ) ?: return@setOnImageAvailableListener
                        onBurstReady(burst)
                        burstResult.publishBurst(burst)
                    } catch (e: Exception) {
                        burstResult.completeExceptionally(e)
                    }
                }
            }, handler)
            val remainingToBudgetMs = (startMs + totalBudgetMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
            val budgetDeadline = Runnable {
                synchronized(readerLock) {
                    if (burstResult.isCompleted) return@Runnable
                    val burst = selector.flushIfReady(SystemClock.elapsedRealtime() - startMs) ?: return@Runnable
                    onBurstReady(burst)
                    burstResult.publishBurst(burst)
                }
            }
            currentCoroutineContext().ensureActive()
            handler.postDelayed(budgetDeadline, remainingToBudgetMs)
            try {
                session.setRepeatingRequest(request, captureCallback, handler)
                return burstResult.await().also { succeeded = true }
            } finally {
                handler.removeCallbacks(budgetDeadline)
            }
        } finally {
            closed = true
            burstResult.cancel()
            val teardown: () -> Unit = {
                releaseBufferedFrames()
                val dev = cameraDevice
                if (dev != null) {
                    runCatching { dev.close() }
                } else {
                    runCatching { captureSession?.close() }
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

    private fun copyYuvImage(
        cameraId: String,
        image: Image,
        planes: Array<out Image.Plane>,
        sensorOrientationDeg: Int,
        startMs: Long
    ): CapturedYuvFrame {
        val (yPlane, uPlane, vPlane) = planes
        return copyYuvPlanes(yPlane.buffer, uPlane.buffer, vPlane.buffer) { y, u, v ->
            CapturedYuvFrame(
                cameraId = cameraId,
                width = image.width,
                height = image.height,
                sensorOrientationDeg = sensorOrientationDeg,
                yPlane = y,
                uPlane = u,
                vPlane = v,
                yRowStride = yPlane.rowStride,
                uvRowStride = uPlane.rowStride,
                uvPixelStride = uPlane.pixelStride,
                captureDurationMs = SystemClock.elapsedRealtime() - startMs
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
         */
        fun chooseOptimalLowResSize(sizes: Array<Size>): Size {
            if (sizes.isEmpty()) return Size(320, 240)
            val viable = sizes.filter { minOf(it.width, it.height) >= 180 }
            val candidates = viable.ifEmpty { sizes.toList() }
            return candidates.minBy { size ->
                val longEdge = maxOf(size.width, size.height)
                val shortEdge = minOf(size.width, size.height).coerceAtLeast(1)
                val aspectPenalty = if (longEdge * 2 > shortEdge * 3) {
                    ((longEdge * 100) / shortEdge - 150) * 2
                } else {
                    0
                }
                abs(longEdge - 320) * 2 + abs(shortEdge - 240) * 2 + (longEdge * shortEdge) / 50000 + aspectPenalty
            }
        }
    }
}
