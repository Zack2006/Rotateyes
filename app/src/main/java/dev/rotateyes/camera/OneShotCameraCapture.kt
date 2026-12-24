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
import android.util.Size
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeoutException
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
 * One-shot, preview-less front camera grabber using Camera2 with:
 * - Off-main-thread execution ([Dispatchers.IO]) so Camera2 IPC & close() never block the UI thread
 * - Explicit target camera ID support (for foldable inner vs outer front cameras)
 * - Smallest viable YUV_420_888 resolution (~320x240)
 * - Fast AE early-stop (converged / flash_required / 5 frames / 260ms cap)
 * - 1200ms coroutine watchdog for open/configure/capture, with mandatory cleanup in finally
 */
class OneShotCameraCapture(context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    // Serialize Camera2 callbacks and teardown, even after a timeout. Unlike a per-shot
    // HandlerThread, this executor still receives a late onOpened and can close that device.
    private val cameraDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val cameraExecutor = cameraDispatcher.asExecutor()
    // The dispatcher serializes individual callbacks, not a capture suspended between callbacks.
    private val captureMutex = Mutex()

    suspend fun captureSingleFrame(
        targetCameraId: String? = null,
        watchdogTimeoutMs: Long = 1200L,
        aeMaxWaitMs: Long = 260L,
        aeMaxFrames: Int = 5
    ): CapturedYuvFrame {
        // Cancellation can win the race between completing the copy and returning to the caller.
        var copiedFrame: CapturedYuvFrame? = null
        return try {
            withCameraWatchdog(watchdogTimeoutMs) {
                captureMutex.withLock {
                    withContext(cameraDispatcher) {
                        capture(targetCameraId, aeMaxWaitMs, aeMaxFrames) { copiedFrame = it }
                    }
                }
            }
        } catch (t: Throwable) {
            copiedFrame?.clear()
            throw t
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun capture(
        targetCameraId: String?,
        aeMaxWaitMs: Long,
        aeMaxFrames: Int,
        onFrameCopied: (CapturedYuvFrame) -> Unit
    ): CapturedYuvFrame {
        val frontId = targetCameraId?.takeIf { it.isNotBlank() }
            ?: CameraAvailabilityTracker.findFrontCameraId(cameraManager)
            ?: throw IllegalStateException("未找到前置摄像头")

        val characteristics = cameraManager.getCameraCharacteristics(frontId)
        val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
        val streamMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException("无法获取前摄输出尺寸")
        val captureSize = chooseOptimalLowResSize(
            streamMap.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
        )
        val startMs = SystemClock.elapsedRealtime()
        val openedDevice = CompletableDeferred<CameraDevice>()
        val configuredSession = CompletableDeferred<CameraCaptureSession>()
        val frameResult = CompletableDeferred<CapturedYuvFrame>()
        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var imageReader: ImageReader? = null
        var closed = false
        val readerLock = Any()
        val thread = HandlerThread("rotateyes-cam2").apply { start() }

        fun fail(reason: String) {
            val error = IllegalStateException(reason)
            openedDevice.completeExceptionally(error)
            configuredSession.completeExceptionally(error)
            frameResult.completeExceptionally(error)
        }

        try {
            val handler = Handler(thread.looper)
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
            }.build()

            // Both frame and AE callbacks use the same handler. Don't count HAL startup as AE time.
            var readyToGrab = false
            var frameCount = 0
            val sessionStartMs = SystemClock.elapsedRealtime()
            reader.setOnImageAvailableListener({ r ->
                // A concurrent ImageReader.close() invalidates even an already acquired Image.
                synchronized(readerLock) {
                    if (frameResult.isCompleted) return@setOnImageAvailableListener
                    try {
                        val copied = r.acquireLatestImage()?.use { image ->
                            frameCount++
                            val now = SystemClock.elapsedRealtime()
                            val shouldTake = readyToGrab || frameCount >= aeMaxFrames ||
                                (frameCount >= 2 && now - sessionStartMs >= aeMaxWaitMs)
                            if (!shouldTake) return@setOnImageAvailableListener
                            copyYuvImage(frontId, image, sensorOrientation, now - startMs)
                                .also(onFrameCopied)
                        } ?: return@setOnImageAvailableListener
                        frameResult.complete(copied)
                    } catch (e: Exception) {
                        frameResult.completeExceptionally(e)
                    }
                }
            }, handler)
            currentCoroutineContext().ensureActive()
            session.setRepeatingRequest(
                request,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        s: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        if (frameResult.isCompleted || frameCount < 2) return
                        val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                        if (ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                            ae == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                            ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
                        ) readyToGrab = true
                    }
                },
                handler
            )
            return frameResult.await()
        } finally {
            closed = true
            frameResult.cancel()
            runCatching { captureSession?.close() }
            runCatching { cameraDevice?.close() }
            synchronized(readerLock) { runCatching { imageReader?.close() } }
            thread.quitSafely()
        }
    }

    private fun copyYuvImage(
        cameraId: String,
        image: Image,
        sensorOrientationDeg: Int,
        captureDurationMs: Long
    ): CapturedYuvFrame {
        val (yPlaneObj, uPlaneObj, vPlaneObj) = image.planes

        fun copyBuffer(buf: java.nio.ByteBuffer): ByteArray {
            val dup = buf.duplicate()
            dup.rewind()
            return ByteArray(dup.remaining()).also { dup.get(it) }
        }

        return CapturedYuvFrame(
            cameraId = cameraId,
            width = image.width,
            height = image.height,
            sensorOrientationDeg = sensorOrientationDeg,
            yPlane = copyBuffer(yPlaneObj.buffer),
            uPlane = copyBuffer(uPlaneObj.buffer),
            vPlane = copyBuffer(vPlaneObj.buffer),
            yRowStride = yPlaneObj.rowStride,
            uvRowStride = uPlaneObj.rowStride,
            uvPixelStride = uPlaneObj.pixelStride,
            captureDurationMs = captureDurationMs
        )
    }

    companion object {
        /**
         * Chooses the smallest YUV_420_888 size with short edge >= 180 and closest to 320x240.
         */
        fun chooseOptimalLowResSize(sizes: Array<Size>): Size {
            if (sizes.isEmpty()) return Size(320, 240)
            val viable = sizes.filter { minOf(it.width, it.height) >= 180 }
            val candidates = viable.ifEmpty { sizes.toList() }
            return candidates.minBy { size ->
                val longEdge = maxOf(size.width, size.height)
                val shortEdge = minOf(size.width, size.height)
                abs(longEdge - 320) * 2 + abs(shortEdge - 240) * 2 + (longEdge * shortEdge) / 50000
            }
        }
    }
}
