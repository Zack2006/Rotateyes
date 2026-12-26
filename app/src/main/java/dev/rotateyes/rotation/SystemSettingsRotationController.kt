// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.rotation

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.ScreenOrientation

data class SystemRotationSnapshot(
    val canWrite: Boolean,
    val accelerometerRotation: Int?,
    val userRotation: Int?
)

/** System boundary for the two settings and the one-shot WindowManager race check. */
internal interface RotationSettings {
    fun canWrite(): Boolean
    fun read(): SystemRotationSnapshot
    fun writeAuto(value: Int): Boolean
    fun writeRotation(value: Int): Boolean
    fun schedule(delayMs: Long, task: Runnable)
    fun cancel(task: Runnable)
}

private class AndroidRotationSettings(private val context: Context) : RotationSettings {
    private val handler = Handler(Looper.getMainLooper())
    private val resolver = context.contentResolver

    override fun canWrite() = Settings.System.canWrite(context)

    override fun read() = SystemRotationSnapshot(
        canWrite = canWrite(),
        accelerometerRotation = readSetting(Settings.System.ACCELEROMETER_ROTATION),
        userRotation = readSetting(Settings.System.USER_ROTATION)
    )

    // A fresh profile may have no stored entry. Use Android's locked/natural defaults only
    // in that case. If access itself fails, do not take control without a restorable snapshot.
    private fun readSetting(key: String): Int? = try {
        Settings.System.getInt(resolver, key, 0)
    } catch (_: RuntimeException) {
        null
    }

    override fun writeAuto(value: Int) = write(Settings.System.ACCELEROMETER_ROTATION, value)
    override fun writeRotation(value: Int) = write(Settings.System.USER_ROTATION, value)

    private fun write(key: String, value: Int): Boolean = try {
        Settings.System.putInt(resolver, key, value)
    } catch (_: RuntimeException) {
        false // WRITE_SETTINGS can be revoked between the permission check and the write.
    }

    override fun schedule(delayMs: Long, task: Runnable) {
        handler.postDelayed(task, delayMs)
    }

    override fun cancel(task: Runnable) = handler.removeCallbacks(task)
}

/**
 * Owns one original snapshot per control interval. Fixed directions, launcher protection,
 * auto-rotate and pass-through all share it until the system takes over again.
 */
class SystemSettingsRotationController internal constructor(
    private val settings: RotationSettings,
    private val verificationDisplay: (() -> ScreenOrientation?)? = null,
    private val displayOrientationProvider: (() -> ScreenOrientation)? = null
) : RotationController {
    constructor(
        context: Context,
        verificationDisplay: (() -> ScreenOrientation?)? = null,
        displayOrientationProvider: (() -> ScreenOrientation)? = null
    ) : this(AndroidRotationSettings(context), verificationDisplay, displayOrientationProvider)

    private var original: SystemRotationSnapshot? = null
    internal val holdsSnapshot: Boolean get() = original != null
    private var desiredOrientation: ScreenOrientation? = null
    private var passThroughActive = false
    private var hasPulsedForTarget = false
    private var pendingVerify: Runnable? = null

    override fun hasPermission() = settings.canWrite()

    // Capture lazily on the first write. The user may change settings after service startup.
    override fun attach(initialOrientation: ScreenOrientation) = Unit

    fun readLiveSnapshot() = settings.read()

    override fun needsReassert(desiredOrientation: ScreenOrientation): Boolean {
        val live = settings.read()
        if (!live.canWrite) return false
        if (original == null) return true
        if (passThroughActive) return live.accelerometerRotation != 1
        return live.accelerometerRotation != 0 || live.userRotation != desiredOrientation.surfaceRotation
    }

    private fun acquire(): SystemRotationSnapshot? {
        val live = settings.read()
        if (!live.canWrite || live.accelerometerRotation == null || live.userRotation == null) return null
        if (original == null) original = live
        return live
    }

    override fun applyOrientation(orientation: ScreenOrientation) {
        val live = acquire() ?: return
        lock(orientation, live)
    }

    override fun applyForceFixedOrientation(orientation: ScreenOrientation) {
        val live = acquire() ?: return
        // Repeated verification of a blocked game must not keep toggling USER_ROTATION.
        lock(orientation, live)
        if (live.accelerometerRotation == 0 && live.userRotation == orientation.surfaceRotation) {
            displayOrientationProvider?.invoke()?.let { actual ->
                pulseOnce(actual, orientation)
            }
        }
    }

    /** Re-arm a single pulse only after the display actually reached the requested target. */
    internal fun onDisplayObserved(actual: ScreenOrientation) {
        if (actual == desiredOrientation) hasPulsedForTarget = false
    }

    /** Re-arm pulse when a configured app transitions to a new Activity (e.g. Splash -> Game). */
    internal fun resetPulseForNewWindow() {
        hasPulsedForTarget = false
    }

    private fun lock(orientation: ScreenOrientation, live: SystemRotationSnapshot) {
        val target = orientation.surfaceRotation
        val changed = desiredOrientation != orientation || passThroughActive
        if (changed) hasPulsedForTarget = false
        desiredOrientation = orientation
        passThroughActive = false

        // Do not cancel the pending verification when a duplicate app event arrives, or
        // when another target supersedes the lock during the same AUTO 1 -> 0 transition.
        if (live.accelerometerRotation == 0) {
            if (live.userRotation != target && !settings.writeRotation(target)) yieldToSystem()
            return
        }

        if (!settings.writeRotation(target) || !settings.writeAuto(0) || !settings.writeRotation(target)) {
            yieldToSystem()
            return
        }
        scheduleVerify()
    }

    private fun scheduleVerify() {
        cancelPendingVerify()
        val verify = object : Runnable {
            override fun run() {
                if (pendingVerify !== this) return
                pendingVerify = null
                val target = desiredOrientation ?: return
                if (original == null || passThroughActive) return
                val live = settings.read()
                if (!live.canWrite) return
                // A missing live screen or changed panel revokes only this write, not the snapshot.
                if (verificationDisplay != null && verificationDisplay.invoke() == null) return
                // Android can asynchronously freeze the old rotation after AUTO is disabled.
                // Only rewrite if Settings were overwritten; never pulse at 120ms mid-animation
                // (which flashes rotation animations and prematurely exhausts hasPulsedForTarget).
                if (live.accelerometerRotation != 0 || live.userRotation != target.surfaceRotation) {
                    if (!settings.writeAuto(0) || !settings.writeRotation(target.surfaceRotation)) yieldToSystem()
                }
            }
        }
        pendingVerify = verify
        settings.schedule(AUTO_ROTATE_TRANSITION_VERIFY_MS, verify)
    }

    override fun reapplyOrientation(
        actualCurrentOrientation: ScreenOrientation,
        desiredOrientation: ScreenOrientation
    ) {
        val live = acquire() ?: return
        lock(desiredOrientation, live)
        if (live.accelerometerRotation == 0 && live.userRotation == desiredOrientation.surfaceRotation) {
            pulseOnce(actualCurrentOrientation, desiredOrientation)
        }
    }

    // SettingsProvider deduplicates identical values. Pulse once when a foreground window
    // previously blocked a correctly stored lock, without continually flashing locked apps.
    private fun pulseOnce(actual: ScreenOrientation, desired: ScreenOrientation) {
        if (actual == desired) {
            hasPulsedForTarget = false
            return
        }
        if (hasPulsedForTarget) return
        hasPulsedForTarget = true
        if (settings.writeRotation(actual.surfaceRotation) && !settings.writeRotation(desired.surfaceRotation)) {
            yieldToSystem()
        }
    }

    override fun suspendForLauncher(lockNatural: Boolean, coherentOrientation: ScreenOrientation?) {
        if (lockNatural) applyOrientation(ScreenOrientation.PORTRAIT)
        else coherentOrientation?.let(::applyOrientation)
    }

    override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) =
        enableAuto(alignedOrientation)

    override fun forceSystemAutoRotate() = enableAuto(null)

    private fun enableAuto(aligned: ScreenOrientation?) {
        cancelPendingVerify()
        val live = acquire() ?: return
        desiredOrientation = aligned
        passThroughActive = aligned != null
        hasPulsedForTarget = false
        if (aligned != null && live.userRotation != aligned.surfaceRotation &&
            !settings.writeRotation(aligned.surfaceRotation)
        ) {
            yieldToSystem()
            return
        }
        if (live.accelerometerRotation != 1 && !settings.writeAuto(1)) yieldToSystem()
    }

    override fun onFoldProfileChanged(newProfile: DisplayFoldProfile) {
        // Android maintains independent settings per posture. Never restore an outer snapshot
        // onto the new inner screen or let the old delayed verification write to it.
        clearControl()
    }

    /** A face lock can own its snapshot across sleep, never a delayed write to keyguard. */
    internal fun onScreenOff() {
        cancelPendingVerify()
        hasPulsedForTarget = false
    }

    private fun clearControl() {
        cancelPendingVerify()
        original = null
        desiredOrientation = null
        passThroughActive = false
        hasPulsedForTarget = false
    }

    override fun yieldToSystem() {
        val saved = original
        clearControl()
        if (saved == null || !settings.canWrite()) return
        // Restore both values, including when yielding to a whitelisted app or in dim light.
        // When restoring a locked snapshot (AUTO=0), pre-write USER_ROTATION before disabling AUTO
        // so WindowManager never briefly observes a stale direction, then re-confirm after AUTO=0.
        if (saved.accelerometerRotation == 0) {
            saved.userRotation?.let(settings::writeRotation)
            settings.writeAuto(0)
            saved.userRotation?.let(settings::writeRotation)
        } else {
            saved.accelerometerRotation?.let(settings::writeAuto)
            saved.userRotation?.let(settings::writeRotation)
        }
    }

    override fun release() = yieldToSystem()

    override fun activeBackendLabel(): String = if (passThroughActive) {
        "系统原生自动旋转（同向放行中 · 视频自动全屏）"
    } else {
        "系统 USER_ROTATION（原生连贯通道）"
    }

    private fun cancelPendingVerify() {
        pendingVerify?.let(settings::cancel)
        pendingVerify = null
    }

    companion object {
        private const val AUTO_ROTATE_TRANSITION_VERIFY_MS = 120L
    }
}
