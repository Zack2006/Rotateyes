package dev.rotateyes.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import dev.rotateyes.core.camera.FoldableCameraSelector
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FrontCameraInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Dynamically tracks ALL front-facing cameras via [CameraManager.AvailabilityCallback], detects
 * foldable inner (unfolded) vs outer/slab display state, and detects EXTERNAL front-camera usage
 * (selfie camera, face payment / KYC liveness, WeChat/Zoom video calls) while cleanly filtering
 * out Rotateyes's own brief one-shot captures.
 */
class CameraAvailabilityTracker(private val context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    private val availabilityById = ConcurrentHashMap<String, Boolean>()
    private val learnedWinnerByProfile = ConcurrentHashMap<DisplayFoldProfile, String>()
    private var registered = false

    // Isolate Rotateyes's own capture window so AvailabilityCallback never misclassifies it as external usage
    private val selfCaptureActive = AtomicBoolean(false)
    private val selfCaptureEndedAtMs = AtomicLong(0L)
    private val externalBusyState = AtomicBoolean(false)

    @Volatile
    var settingsProvider: () -> AppSettings = { AppSettings() }

    @Volatile
    var onExternalCameraBusyChanged: ((Boolean) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingPostCaptureRecheck: Runnable? = null

    private val callback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            availabilityById[cameraId] = true
            evaluateExternalBusyTransition()
        }

        override fun onCameraUnavailable(cameraId: String) {
            availabilityById[cameraId] = false
            evaluateExternalBusyTransition()
        }
    }

    fun start() {
        if (registered) return
        availabilityById.clear()
        externalBusyState.set(false)
        cameraManager.registerAvailabilityCallback(callback, mainHandler)
        registered = true
    }

    fun stop() {
        pendingPostCaptureRecheck?.let { mainHandler.removeCallbacks(it) }
        pendingPostCaptureRecheck = null
        if (!registered) return
        runCatching { cameraManager.unregisterAvailabilityCallback(callback) }
        registered = false
        availabilityById.clear()
        externalBusyState.set(false)
    }

    fun markSelfCaptureStarted() {
        pendingPostCaptureRecheck?.let { mainHandler.removeCallbacks(it) }
        pendingPostCaptureRecheck = null
        selfCaptureActive.set(true)
    }

    fun markSelfCaptureEnded() {
        selfCaptureEndedAtMs.set(SystemClock.elapsedRealtime())
        selfCaptureActive.set(false)
        // After the self-capture grace window expires, re-sync external busy state so a release event
        // that arrived during the grace window can NEVER leave externalBusyState stuck true!
        val recheck = Runnable {
            pendingPostCaptureRecheck = null
            if (registered) evaluateExternalBusyTransition()
        }
        pendingPostCaptureRecheck = recheck
        mainHandler.postDelayed(recheck, SELF_CAPTURE_GRACE_MS + 50L)
    }

    private fun isWithinSelfCaptureGraceWindow(): Boolean {
        if (selfCaptureActive.get()) return true
        val endedAt = selfCaptureEndedAtMs.get()
        if (endedAt == 0L) return false
        return (SystemClock.elapsedRealtime() - endedAt) < SELF_CAPTURE_GRACE_MS
    }

    private fun evaluateExternalBusyTransition() {
        val nowBusy = !isFrontCameraAvailable(settingsProvider())
        // During our own brief one-shot capture, suppress false->true (don't treat ourselves as external),
        // but ALWAYS allow true->false so a released external camera NEVER stays stuck busy!
        if (nowBusy && isWithinSelfCaptureGraceWindow()) return
        val prevBusy = externalBusyState.getAndSet(nowBusy)
        if (nowBusy != prevBusy) {
            onExternalCameraBusyChanged?.invoke(nowBusy)
        }
    }

    /**
     * Dynamically enumerates every openable front-facing camera currently exposed by Camera2.
     */
    fun listFrontCameras(): List<FrontCameraInfo> {
        return runCatching {
            cameraManager.cameraIdList.mapNotNull { id ->
                val chars = runCatching { cameraManager.getCameraCharacteristics(id) }.getOrNull()
                    ?: return@mapNotNull null
                if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT) {
                    return@mapNotNull null
                }
                val sensorOrient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
                val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                FrontCameraInfo(
                    id = id,
                    sensorOrientationDeg = sensorOrient,
                    isAvailable = availabilityById[id] ?: true,
                    pixelArrayWidth = activeRect?.width() ?: 0,
                    pixelArrayHeight = activeRect?.height() ?: 0
                )
            }
        }.getOrDefault(emptyList())
    }

    @Suppress("DEPRECATION")
    fun currentDisplayGeometry(): dev.rotateyes.core.display.DisplayGeometry {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return dev.rotateyes.core.display.DisplayGeometry.fromMetrics(
                1080,
                2400,
                2.75f,
                android.view.Surface.ROTATION_0
            )
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        return dev.rotateyes.core.display.DisplayGeometry.fromMetrics(
            widthPx = metrics.widthPixels,
            heightPx = metrics.heightPixels,
            density = metrics.density,
            surfaceRotation = display.rotation
        )
    }

    fun currentDisplayProfile(): DisplayFoldProfile = currentDisplayGeometry().foldProfile

    fun isFrontCameraAvailable(settings: AppSettings = AppSettings()): Boolean {
        val fronts = listFrontCameras()
        if (fronts.isEmpty()) return false
        val profile = currentDisplayProfile()
        val pinned = pinnedIdFor(settings, profile)
        if (pinned.isNotBlank()) {
            val match = fronts.firstOrNull { it.id == pinned }
            if (match != null) return match.isAvailable
        }
        val learned = learnedWinnerByProfile[profile]
        if (learned != null) {
            val match = fronts.firstOrNull { it.id == learned }
            if (match != null && match.isAvailable) return true
        }
        // Fallback: on foldables, if the learned camera for a profile is temporarily marked
        // unavailable during a panel swap while another front camera IS available, stay openable!
        return fronts.any { it.isAvailable }
    }

    fun getRankedFrontCameras(
        settings: AppSettings,
        profile: DisplayFoldProfile = currentDisplayProfile()
    ): List<FrontCameraInfo> {
        val fronts = listFrontCameras()
        val pinned = pinnedIdFor(settings, profile)
        val learned = learnedWinnerByProfile[profile]
        val oppositeProfile = if (profile == DisplayFoldProfile.INNER_UNFOLDED) {
            DisplayFoldProfile.OUTER_OR_SLAB
        } else {
            DisplayFoldProfile.INNER_UNFOLDED
        }
        val oppositeWinner = learnedWinnerByProfile[oppositeProfile]
            ?: pinnedIdFor(settings, oppositeProfile).takeIf { it.isNotBlank() }

        return FoldableCameraSelector.rankFrontCameraCandidates(
            cameras = fronts,
            profile = profile,
            userPinnedId = pinned,
            learnedWinnerId = learned,
            knownOppositeWinnerId = oppositeWinner
        )
    }

    fun recordCameraSuccess(profile: DisplayFoldProfile, cameraId: String) {
        if (cameraId.isNotBlank()) {
            learnedWinnerByProfile[profile] = cameraId
        }
    }

    fun isLearnedWinner(profile: DisplayFoldProfile, cameraId: String): Boolean {
        return learnedWinnerByProfile[profile] == cameraId
    }

    fun getLearnedWinner(profile: DisplayFoldProfile): String? = learnedWinnerByProfile[profile]

    private fun pinnedIdFor(settings: AppSettings, profile: DisplayFoldProfile): String {
        return when (profile) {
            DisplayFoldProfile.INNER_UNFOLDED -> settings.preferredInnerCameraId
            DisplayFoldProfile.OUTER_OR_SLAB -> settings.preferredOuterCameraId
        }
    }

    companion object {
        private const val SELF_CAPTURE_GRACE_MS = 650L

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
