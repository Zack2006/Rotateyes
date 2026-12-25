// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.rotateyes.core.camera.FoldableCameraSelector
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FrontCameraInfo
import dev.rotateyes.rotation.DisplayGeometryReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** One main-thread grace check only while a lens could still be busy after a capture. */
internal class CaptureReleaseCheck(
    private val post: (Runnable, Long) -> Boolean,
    private val remove: (Runnable) -> Unit,
    private val refresh: () -> Unit
) {
    private var pending: Runnable? = null

    fun update(needsCheck: Boolean, delayMs: Long) {
        if (!needsCheck) {
            cancel()
            return
        }
        // A burst of Camera2 events must not move the deadline.
        if (pending != null) return
        val task = object : Runnable {
            override fun run() {
                if (pending !== this) return
                pending = null
                refresh()
            }
        }
        pending = task
        if (!post(task, delayMs)) pending = null
    }

    fun cancel(): Boolean {
        val task = pending ?: return false
        pending = null
        remove(task)
        return true
    }
}

/**
 * Dynamically tracks ALL front-facing cameras via [CameraManager.AvailabilityCallback], detects
 * foldable inner (unfolded) vs outer/slab display state, and detects EXTERNAL front-camera usage
 * (selfie camera, face payment / KYC liveness, WeChat/Zoom video calls) while cleanly filtering
 * out Rotateyes's own brief one-shot captures.
 */
class CameraAvailabilityTracker(context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val geometryReader = DisplayGeometryReader(context)

    // Characteristics may change with posture (especially SENSOR_ORIENTATION on API 32+).
    // Keep only the current profile's immutable metadata. Never cache availability or failed reads.
    private class MetadataCache(val profile: DisplayFoldProfile) {
        @Volatile var cameraIds: Array<String>? = null
        val byId = ConcurrentHashMap<String, Metadata>()
    }

    private class Metadata(val front: FrontCameraInfo?)

    @Volatile
    private var metadataCache: MetadataCache? = null

    private val availabilityById = ConcurrentHashMap<String, Boolean>()
    private val learnedWinnerByProfile = ConcurrentHashMap<DisplayFoldProfile, String>()
    @Volatile
    private var registered = false

    val isTrackingAvailability: Boolean get() = registered
    // Keep the cheap availability map current even while paused, but defer enumeration
    // and fold-aware ranking until the camera is relevant again.
    private var paused = false
    private var pendingRefresh = false

    fun setPaused(value: Boolean) {
        if (paused == value) return
        paused = value
        if (value && releaseCheck.cancel()) pendingRefresh = true
        if (!value && pendingRefresh && registered) {
            pendingRefresh = false
            evaluateExternalBusyTransition()
        }
    }

    // Isolate Rotateyes's own capture window so AvailabilityCallback never misclassifies it as external usage
    private val selfCaptureCount = AtomicInteger(0)
    private val selfCaptureEndedAtMs = AtomicLong(0L)
    private val externalBusyState = AtomicBoolean(false)

    @Volatile
    var settingsProvider: () -> AppSettings = { AppSettings() }

    @Volatile
    var onExternalCameraBusyChanged: ((Boolean) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    var onCameraAvailableHint: (() -> Unit)? = null
    private val releaseCheck = CaptureReleaseCheck(
        post = mainHandler::postDelayed,
        remove = mainHandler::removeCallbacks,
        refresh = { if (registered) evaluateExternalBusyTransition() }
    )

    private fun isKnownNonFrontCamera(cameraId: String): Boolean {
        val meta = metadataCache?.byId?.get(cameraId) ?: return false
        return meta.front == null
    }

    private val callback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            if (!registered) return
            val previous = availabilityById.put(cameraId, true)
            if (isKnownNonFrontCamera(cameraId)) return
            // Camera2 sends one initial callback per lens at registration. A new available
            // lens cannot make a previously available camera busy.
            // A new app may have seen our old capture as busy even though the tracker
            // correctly suppressed the "external" busy transition. Wake only a waiting FSM.
            if (previous == false && !paused && !externalBusyState.get()) onCameraAvailableHint?.invoke()
            if (previous == false || externalBusyState.get()) evaluateExternalBusyTransition()
        }

        override fun onCameraUnavailable(cameraId: String) {
            if (!registered) return
            val changed = availabilityById.put(cameraId, false) != false
            if (isKnownNonFrontCamera(cameraId)) return
            if (changed) evaluateExternalBusyTransition()
        }
    }

    fun start() {
        if (registered) return
        metadataCache = null
        availabilityById.clear()
        externalBusyState.set(false)
        selfCaptureEndedAtMs.set(0L)
        cameraManager.registerAvailabilityCallback(callback, mainHandler)
        registered = true
    }

    fun stop() {
        releaseCheck.cancel()
        settingsProvider = { AppSettings() }
        paused = false
        pendingRefresh = false
        if (!registered) return
        runCatching { cameraManager.unregisterAvailabilityCallback(callback) }
        registered = false
        metadataCache = null
        availabilityById.clear()
        externalBusyState.set(false)
    }

    fun markSelfCaptureStarted() {
        releaseCheck.cancel()
        selfCaptureCount.incrementAndGet()
    }

    fun markSelfCaptureEnded() {
        selfCaptureEndedAtMs.set(SystemClock.elapsedRealtime())
        if (selfCaptureCount.decrementAndGet() != 0) return
        mainHandler.post {
            if (!registered || selfCaptureCount.get() != 0) return@post
            if (paused) {
                pendingRefresh = true
                return@post
            }
            updateReleaseCheck(SELF_CAPTURE_GRACE_MS)
        }
    }

    private fun updateReleaseCheck(remainingMs: Long) {
        // If every reported lens has already returned, there is nothing to poll. A
        // late unavailable event during the grace interval re-arms the same deadline.
        val uncertain = externalBusyState.get() || availabilityById.containsValue(false)
        releaseCheck.update(uncertain, remainingMs + 50L)
    }

    private fun evaluateExternalBusyTransition() {
        if (paused) {
            pendingRefresh = true
            return
        }
        // During our own capture a false -> true transition is suppressed anyway. Avoid
        // enumerating Camera2 on the main thread for every HAL notification in that window.
        // Still process releases immediately when another app was already marked busy.
        if (!externalBusyState.get()) {
            if (selfCaptureCount.get() > 0) return
            val endedAt = selfCaptureEndedAtMs.get()
            if (endedAt != 0L) {
                val remaining = SELF_CAPTURE_GRACE_MS - (SystemClock.elapsedRealtime() - endedAt)
                if (remaining > 0L) {
                    updateReleaseCheck(remaining)
                    return
                }
            }
        }
        releaseCheck.cancel()
        val nowBusy = !isFrontCameraAvailable(settingsProvider())
        val prevBusy = externalBusyState.getAndSet(nowBusy)
        if (nowBusy != prevBusy) {
            onExternalCameraBusyChanged?.invoke(nowBusy)
        }
    }

    /**
     * Dynamically enumerates every openable front-facing camera currently exposed by Camera2.
     */
    fun listFrontCameras(): List<FrontCameraInfo> = listFrontCameras(currentDisplayProfile())

    private fun listFrontCameras(profile: DisplayFoldProfile): List<FrontCameraInfo> {
        val cache = metadataCache?.takeIf { it.profile == profile }
            ?: MetadataCache(profile).also { metadataCache = it }
        return runCatching {
            val ids = cache.cameraIds ?: cameraManager.cameraIdList.also { cache.cameraIds = it }
            ids.mapNotNull { id ->
                val info = runCatching {
                    cache.byId.getOrPut(id) {
                        val chars = cameraManager.getCameraCharacteristics(id)
                        if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT) {
                            return@getOrPut Metadata(null)
                        }
                        val rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                        Metadata(
                            FrontCameraInfo(
                                id = id,
                                sensorOrientationDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270,
                                isAvailable = true,
                                pixelArrayWidth = rect?.width() ?: 0,
                                pixelArrayHeight = rect?.height() ?: 0
                            )
                        )
                    }.front
                }.getOrNull() ?: return@mapNotNull null
                if (availabilityById[id] == false) info.copy(isAvailable = false) else info
            }
        }.getOrDefault(emptyList())
    }

    fun currentDisplayGeometry() = geometryReader.read()

    fun currentDisplayProfile(): DisplayFoldProfile = geometryReader.currentFoldProfile()

    fun isFrontCameraAvailable(settings: AppSettings = AppSettings()): Boolean {
        val profile = currentDisplayProfile()
        return FoldableCameraSelector.hasAvailableCamera(listFrontCameras(profile), pinnedIdFor(settings, profile))
    }

    fun getRankedFrontCameras(
        settings: AppSettings,
        profile: DisplayFoldProfile = currentDisplayProfile()
    ): List<FrontCameraInfo> {
        val fronts = listFrontCameras(profile)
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
