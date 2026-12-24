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
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
)

/**
 * One-shot, preview-less front camera grabber using Camera2 with:
 * - Off-main-thread execution ([Dispatchers.IO]) so Camera2 IPC & close() never block the UI thread
 * - Explicit target camera ID support (for foldable inner vs outer front cameras)
 * - Smallest viable YUV_420_888 resolution (~320x240)
 * - Fast AE early-stop (converged / flash_required / 5 frames / 260ms cap)
 * - Strict 1200ms watchdog timeout & guaranteed close in finally
 */
class OneShotCameraCapture(context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    @SuppressLint("MissingPermission")
    suspend fun captureSingleFrame(
        targetCameraId: String? = null,
        watchdogTimeoutMs: Long = 1200L,
        aeMaxWaitMs: Long = 260L,
        aeMaxFrames: Int = 5
    ): CapturedYuvFrame = withContext(Dispatchers.IO) {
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
        val thread = HandlerThread("rotateyes-cam2").apply { start() }
        val handler = Handler(thread.looper)

        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var imageReader: ImageReader? = null
        val aborted = AtomicBoolean(false)

        try {
            withTimeout(watchdogTimeoutMs) {
                val frameResult = CompletableDeferred<CapturedYuvFrame>()
                val finished = AtomicBoolean(false)
                val readyToGrab = AtomicBoolean(false)
                val frameCounter = AtomicInteger(0)
                val sessionStartMs = AtomicInteger(0)

                val reader = ImageReader.newInstance(
                    captureSize.width,
                    captureSize.height,
                    ImageFormat.YUV_420_888,
                    2
                ).also { imageReader = it }

                reader.setOnImageAvailableListener({ r ->
                    val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        if (finished.get() || aborted.get()) return@setOnImageAvailableListener
                        val count = frameCounter.incrementAndGet()
                        val elapsedSinceSession = (SystemClock.elapsedRealtime() - startMs)
                        val shouldTake = readyToGrab.get() ||
                            count >= aeMaxFrames ||
                            (count >= 2 && elapsedSinceSession >= aeMaxWaitMs)

                        if (shouldTake && finished.compareAndSet(false, true)) {
                            val copied = copyYuvImage(
                                cameraId = frontId,
                                image = image,
                                sensorOrientationDeg = sensorOrientation,
                                captureDurationMs = SystemClock.elapsedRealtime() - startMs
                            )
                            frameResult.complete(copied)
                        }
                    } catch (t: Throwable) {
                        if (finished.compareAndSet(false, true)) {
                            frameResult.completeExceptionally(t)
                        }
                    } finally {
                        image.close()
                    }
                }, handler)

                val openedDevice = CompletableDeferred<CameraDevice>()
                cameraManager.openCamera(frontId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (aborted.get()) {
                            runCatching { camera.close() }
                            return
                        }
                        cameraDevice = camera
                        openedDevice.complete(camera)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        runCatching { camera.close() }
                        val ex = IllegalStateException("前摄已断开")
                        openedDevice.completeExceptionally(ex)
                        frameResult.completeExceptionally(ex)
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        runCatching { camera.close() }
                        val ex = IllegalStateException("前摄打开失败 (code=$error)")
                        openedDevice.completeExceptionally(ex)
                        frameResult.completeExceptionally(ex)
                    }
                }, handler)

                val device = openedDevice.await()
                val sessionDeferred = CompletableDeferred<CameraCaptureSession>()
                @Suppress("DEPRECATION")
                device.createCaptureSession(
                    listOf(reader.surface),
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (aborted.get()) {
                                runCatching { session.close() }
                                return
                            }
                            captureSession = session
                            sessionStartMs.set((SystemClock.elapsedRealtime() - startMs).toInt())
                            sessionDeferred.complete(session)
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            sessionDeferred.completeExceptionally(
                                IllegalStateException("Camera2 会话配置失败")
                            )
                        }
                    },
                    handler
                )

                val session = sessionDeferred.await()
                val requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(reader.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                }

                session.setRepeatingRequest(
                    requestBuilder.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            s: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            if (finished.get() || aborted.get()) return
                            val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                            val frames = frameCounter.get()
                            // Accept once AE converges or indicates low light (after at least 2 frames)
                            if (frames >= 2 && (
                                    aeState == null ||
                                        aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                                        aeState == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                                        aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
                                    )
                            ) {
                                readyToGrab.set(true)
                            }
                        }
                    },
                    handler
                )

                frameResult.await()
            }
        } finally {
            aborted.set(true)
            runCatching { captureSession?.stopRepeating() }
            runCatching { captureSession?.abortCaptures() }
            runCatching { captureSession?.close() }
            runCatching { cameraDevice?.close() }
            runCatching { imageReader?.close() }
            thread.quitSafely()
        }
    }

    private fun copyYuvImage(
        cameraId: String,
        image: Image,
        sensorOrientationDeg: Int,
        captureDurationMs: Long
    ): CapturedYuvFrame {
        val yPlaneObj = image.planes[0]
        val uPlaneObj = image.planes[1]
        val vPlaneObj = image.planes[2]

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
