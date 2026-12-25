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
import dev.rotateyes.core.camera.FrontCameraInventory
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FrontCameraInfo
import dev.rotateyes.rotation.DisplayGeometryReader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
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
 * Main-thread handoff between the first shot and dark rescue. Only a busy edge observed
 * during our own shot is eligible. Waiting is event driven and never queues multiple probes.
 */
internal class RescueCameraGate {
    private var owner: String? = null
    private var busy = false
    private var waiter: CompletableDeferred<Boolean>? = null

    fun started(cameraId: String) {
        reset()
        owner = cameraId
    }

    fun unavailable(cameraId: String) {
        if (owner == cameraId) busy = true
    }

    fun available(cameraId: String) {
        if (cameraId != owner || !busy) return
        // A subsequent unavailable event belongs to a new owner, even within the grace interval.
        reset(released = true)
    }

    fun reset(released: Boolean = false) {
        owner = null
        busy = false
        val pending = waiter
        waiter = null
        pending?.complete(released)
    }

    suspend fun await(
        cameraId: String,
        elapsedSinceCloseMs: Long,
        ready: () -> Boolean
    ): Boolean {
        currentCoroutineContext().ensureActive()
        if (ready()) return true
        if (owner != cameraId || !busy || waiter != null) return false
        val remaining = MAX_WAIT_MS - elapsedSinceCloseMs.coerceAtLeast(0L)
        if (remaining <= 0L) return false
        val signal = CompletableDeferred<Boolean>()
        waiter = signal
        try {
            return withTimeoutOrNull(remaining) { signal.await() } == true && ready()
        } finally {
            if (waiter === signal) waiter = null
        }
    }

    companion object {
        const val MAX_WAIT_MS = 120L

        fun matches(cameras: List<FrontCameraInfo>, cameraId: String, pinnedId: String): Boolean {
            // A removed pin may have fallen back during ranking. A newly visible pin wins.
            if (pinnedId != cameraId && pinnedId.isNotBlank() && cameras.any { it.id == pinnedId }) return false
            return cameras.any { it.id == cameraId && it.isAvailable }
        }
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

    private val inventory = FrontCameraInventory(
        enumerate = { cameraManager.cameraIdList },
        readFront = ::readFrontCamera
    )
    private val learnedWinnerByProfile = ConcurrentHashMap<DisplayFoldProfile, String>()
    @Volatile
    private var registered = false

    val isTrackingAvailability: Boolean get() = registered
    // Keep the cheap availability map current even while paused, but defer enumeration
    // and fold-aware ranking until the camera is relevant again.
    private var paused = false
    private var pendingRefresh = false
    private val rescueGate = RescueCameraGate()

    fun setPaused(value: Boolean) {
        if (paused == value) return
        paused = value
        if (value) rescueGate.reset()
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

    private val callback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            if (!registered) return
            val changed = inventory.updateAvailability(cameraId, true)
            rescueGate.available(cameraId)
            if (!changed) return
            // A new app may have seen our old capture as busy even though the tracker
            // correctly suppressed the "external" busy transition. Wake only a waiting FSM.
            if (!paused && !externalBusyState.get()) onCameraAvailableHint?.invoke()
            evaluateExternalBusyTransition()
        }

        override fun onCameraUnavailable(cameraId: String) {
            if (!registered || !inventory.updateAvailability(cameraId, false)) return
            rescueGate.unavailable(cameraId)
            evaluateExternalBusyTransition()
        }
    }

    fun start() {
        if (registered) return
        inventory.clear()
        externalBusyState.set(false)
        selfCaptureEndedAtMs.set(0L)
        cameraManager.registerAvailabilityCallback(callback, mainHandler)
        registered = true
    }

    fun stop() {
        rescueGate.reset()
        releaseCheck.cancel()
        settingsProvider = { AppSettings() }
        paused = false
        pendingRefresh = false
        if (!registered) return
        runCatching { cameraManager.unregisterAvailabilityCallback(callback) }
        registered = false
        inventory.clear()
        externalBusyState.set(false)
    }

    fun markSelfCaptureStarted(cameraId: String = "") {
        rescueGate.started(cameraId)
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
        // If every possible front lens has already returned, there is nothing to poll. A
        // late unavailable event during the grace interval re-arms the same deadline.
        val uncertain = externalBusyState.get() || inventory.mayHaveBusyFrontCamera()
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
    fun listFrontCameras(): List<FrontCameraInfo> = inventory.listFrontCameras(currentDisplayProfile())

    private fun readFrontCamera(id: String): FrontCameraInfo? {
        val chars = cameraManager.getCameraCharacteristics(id)
        val facing = checkNotNull(chars.get(CameraCharacteristics.LENS_FACING))
        if (facing != CameraCharacteristics.LENS_FACING_FRONT) return null
        val rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        return FrontCameraInfo(
            id = id,
            sensorOrientationDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270,
            isAvailable = true,
            pixelArrayWidth = rect?.width() ?: 0,
            pixelArrayHeight = rect?.height() ?: 0
        )
    }

    fun currentDisplayGeometry() = geometryReader.readLive()

    fun currentDisplayProfile(): DisplayFoldProfile = geometryReader.currentFoldProfile()

    fun isFrontCameraAvailable(settings: AppSettings = AppSettings()): Boolean {
        val profile = currentDisplayProfile()
        val pinned = pinnedIdFor(settings, profile)
        return FoldableCameraSelector.hasAvailableCamera(inventory.listFrontCameras(profile, pinned), pinned)
    }

    /**
     * Called on the FSM dispatcher (main) before starting another capture. Never substitute a
     * different lens. A delayed Camera2 release callback can consume at most 120 ms of the
     * existing rescue budget, less any time already elapsed since our device close.
     */
    suspend fun awaitRescueCamera(cameraId: String, settings: AppSettings): Boolean {
        if (cameraId.isBlank() || paused || externalBusyState.get()) return false
        val profile = currentDisplayProfile()
        val pinned = pinnedIdFor(settings, profile)
        // Standalone diagnostics without a registered callback cannot wait for a release.
        val elapsed = when {
            !registered -> RescueCameraGate.MAX_WAIT_MS
            selfCaptureCount.get() > 0 -> 0L
            else -> SystemClock.elapsedRealtime() - selfCaptureEndedAtMs.get()
        }
        return rescueGate.await(cameraId, elapsed) {
            !paused && !externalBusyState.get() &&
                RescueCameraGate.matches(inventory.listFrontCameras(profile, pinned), cameraId, pinned)
        }
    }

    fun getRankedFrontCameras(
        settings: AppSettings,
        profile: DisplayFoldProfile = currentDisplayProfile()
    ): List<FrontCameraInfo> {
        val pinned = pinnedIdFor(settings, profile)
        val fronts = inventory.listFrontCameras(profile, pinned)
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
