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
    val captureDurationMs: Long
) {
    fun clear() {
        yPlane.fill(0)
        uPlane.fill(0)
        vPlane.fill(0)
    }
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
 * Single-threaded fixed-capacity ring of `CaptureResult.SENSOR_TIMESTAMP` values whose hardware
 * AE state was strictly `CONVERGED` or `LOCKED`. Allows exact timestamp matching against
 * `Image.timestamp` so an earlier frame's AE result can NEVER prematurely authorize a newer image,
 * while still letting legitimately dark-bedroom (`luma < 42`) or backlit (`luma > 220`) scenes
 * stop on frame #2/#3 once hardware AE settles.
 */
internal class TimestampedAeTracker {
    private val convergedTimestamps = LongArray(RING_SIZE)
    private var writeIndex = 0
    private var count = 0

    fun recordResult(sensorTimestampNs: Long?, aeState: Int?) {
        if (sensorTimestampNs == null || sensorTimestampNs <= 0L) return
        if (aeState != CaptureResult.CONTROL_AE_STATE_CONVERGED &&
            aeState != CaptureResult.CONTROL_AE_STATE_LOCKED
        ) {
            return
        }
        convergedTimestamps[writeIndex] = sensorTimestampNs
        writeIndex = (writeIndex + 1) % RING_SIZE
        if (count < RING_SIZE) count++
    }

    fun isConvergedForImage(imageTimestampNs: Long): Boolean {
        if (imageTimestampNs <= 0L || count == 0) return false
        for (i in 0 until count) {
            if (convergedTimestamps[i] == imageTimestampNs) return true
        }
        return false
    }

    companion object {
        private const val RING_SIZE = 8
    }
}

/**
 * Skip warm-up frame #1 without materializing planes. Starting at frame #2, stop early when either
 * hardware AE explicitly converged for THIS exact image timestamp (fast dim/backlit stop) or the
 * current image's 8x8 interior luma grid is already well-exposed, capped by [maxFrames]/[maxWaitMs].
 */
internal inline fun <T : Any> selectCapturePlanes(
    frameNumber: Int,
    elapsedMs: Long,
    maxFrames: Int,
    maxWaitMs: Long,
    isAeConvergedForImage: Boolean = false,
    readPlanes: () -> T,
    sampleLuma: (T) -> Float
): T? {
    if (frameNumber < 2) return null
    val planes = readPlanes()
    if (frameNumber >= maxFrames || elapsedMs >= maxWaitMs || isAeConvergedForImage) return planes
    return if (isHealthyEarlyStopLuma(sampleLuma(planes))) planes else null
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
        val edgeMode: Int?,
        val aberrationMode: Int?,
        val noiseReductionMode: Int?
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

        return CachedCameraConfig(
            sensorOrientation = sensorOrientation,
            optimalLowResSize = optimalSize,
            targetFpsRange = targetFpsRange,
            edgeMode = edgeMode,
            aberrationMode = aberrationMode,
            noiseReductionMode = noiseReductionMode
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
        val handler = frameWorker.acquire()

        fun fail(reason: String) {
            val error = IllegalStateException(reason)
            openedDevice.completeExceptionally(error)
            configuredSession.completeExceptionally(error)
            frameResult.completeExceptionally(error)
        }

        try {
            val reader = ImageReader.newInstance(
                captureSize.width, captureSize.height, ImageFormat.YUV_420_888, 2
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
                    runCatching { camera.close() }
                    fail("前摄已断开")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    fail("前摄打开失败 (code=$error)")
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
            var frameCount = 0
            val sessionStartMs = SystemClock.elapsedRealtime()
            val aeTracker = TimestampedAeTracker()
            val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    if (frameResult.isCompleted) return
                    aeTracker.recordResult(
                        sensorTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP),
                        aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                    )
                }
            }
            reader.setOnImageAvailableListener({ r ->
                // A concurrent ImageReader.close() invalidates even an already acquired Image.
                synchronized(readerLock) {
                    if (frameResult.isCompleted) return@setOnImageAvailableListener
                    try {
                        val copied = r.acquireLatestImage()?.use { image ->
                            frameCount++
                            val planes = selectCapturePlanes(
                                frameNumber = frameCount,
                                elapsedMs = SystemClock.elapsedRealtime() - sessionStartMs,
                                maxFrames = aeMaxFrames,
                                maxWaitMs = aeMaxWaitMs,
                                isAeConvergedForImage = aeTracker.isConvergedForImage(image.timestamp),
                                readPlanes = { image.planes },
                                sampleLuma = { candidate ->
                                    val y = candidate[0]
                                    estimateYPlaneLuma(
                                        yBuffer = y.buffer,
                                        width = image.width,
                                        height = image.height,
                                        rowStride = y.rowStride,
                                        pixelStride = y.pixelStride
                                    )
                                }
                            ) ?: return@setOnImageAvailableListener
                            if (frameResult.isCompleted) return@setOnImageAvailableListener
                            copyYuvImage(frontId, image, planes, sensorOrientation, startMs)
                                .also(onFrameCopied)
                        } ?: return@setOnImageAvailableListener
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
