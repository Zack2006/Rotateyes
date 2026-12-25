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
        val byId = ConcurrentHashMap<String, Metadata>()
    }

    private class Metadata(val front: FrontCameraInfo?)

    @Volatile
    private var metadataCache: MetadataCache? = null

    private val availabilityById = ConcurrentHashMap<String, Boolean>()
    private val learnedWinnerByProfile = ConcurrentHashMap<DisplayFoldProfile, String>()
    private var registered = false

    // Isolate Rotateyes's own capture window so AvailabilityCallback never misclassifies it as external usage
    private val selfCaptureCount = AtomicInteger(0)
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
            if (!registered) return
            availabilityById[cameraId] = true
            evaluateExternalBusyTransition()
        }

        override fun onCameraUnavailable(cameraId: String) {
            if (!registered) return
            availabilityById[cameraId] = false
            evaluateExternalBusyTransition()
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
        pendingPostCaptureRecheck?.let { mainHandler.removeCallbacks(it) }
        pendingPostCaptureRecheck = null
        settingsProvider = { AppSettings() }
        if (!registered) return
        runCatching { cameraManager.unregisterAvailabilityCallback(callback) }
        registered = false
        metadataCache = null
        availabilityById.clear()
        externalBusyState.set(false)
    }

    fun markSelfCaptureStarted() {
        pendingPostCaptureRecheck?.let { mainHandler.removeCallbacks(it) }
        pendingPostCaptureRecheck = null
        selfCaptureCount.incrementAndGet()
    }

    fun markSelfCaptureEnded() {
        selfCaptureEndedAtMs.set(SystemClock.elapsedRealtime())
        if (selfCaptureCount.decrementAndGet() != 0 || !registered) return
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
        if (selfCaptureCount.get() > 0) return true
        val endedAt = selfCaptureEndedAtMs.get()
        if (endedAt == 0L) return false
        return (SystemClock.elapsedRealtime() - endedAt) < SELF_CAPTURE_GRACE_MS
    }

    private fun evaluateExternalBusyTransition() {
        // During our own capture a false -> true transition is suppressed anyway. Avoid
        // enumerating Camera2 on the main thread for every HAL notification in that window.
        // Still process releases immediately when another app was already marked busy.
        if (!externalBusyState.get() && isWithinSelfCaptureGraceWindow()) return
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
            cameraManager.cameraIdList.mapNotNull { id ->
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
