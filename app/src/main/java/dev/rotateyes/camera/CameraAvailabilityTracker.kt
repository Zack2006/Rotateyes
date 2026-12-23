package dev.rotateyes.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tracks whether the front camera is currently free using [CameraManager.AvailabilityCallback].
 * Prevents competing with video calls (WeChat, Meet), camera apps, or face payment.
 */
class CameraAvailabilityTracker(context: Context) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val frontCameraId: String? = findFrontCameraId(cameraManager)
    private val frontAvailable = AtomicBoolean(true)
    private var registered = false

    private val callback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            if (cameraId == frontCameraId) {
                frontAvailable.set(true)
            }
        }

        override fun onCameraUnavailable(cameraId: String) {
            if (cameraId == frontCameraId) {
                frontAvailable.set(false)
            }
        }
    }

    fun start() {
        if (registered) return
        cameraManager.registerAvailabilityCallback(callback, Handler(Looper.getMainLooper()))
        registered = true
    }

    fun stop() {
        if (!registered) return
        runCatching { cameraManager.unregisterAvailabilityCallback(callback) }
        registered = false
    }

    fun isFrontCameraAvailable(): Boolean = frontCameraId != null && frontAvailable.get()

    fun getFrontCameraId(): String? = frontCameraId

    companion object {
        fun findFrontCameraId(cameraManager: CameraManager): String? {
            return runCatching {
                cameraManager.cameraIdList.firstOrNull { id ->
                    val chars = cameraManager.getCameraCharacteristics(id)
                    chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
                }
            }.getOrNull()
        }
    }
}
