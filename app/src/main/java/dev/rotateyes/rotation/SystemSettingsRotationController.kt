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

    private data class StashedPostureSnapshot(
        val original: SystemRotationSnapshot,
        val lastWrittenAuto: Int?,
        val lastWrittenRotation: Int?,
        val autoLockSettled: Boolean
    )

    private var original: SystemRotationSnapshot? = null
    internal val holdsSnapshot: Boolean get() = original != null
    private var desiredOrientation: ScreenOrientation? = null
    private var passThroughActive = false
    private var hasPulsedForTarget = false
    private var pendingVerify: Runnable? = null
    private var pendingRestore: Runnable? = null
    private var controlGeneration: Long = 0L
    private var lastWrittenAuto: Int? = null
    private var lastWrittenRotation: Int? = null
    private var autoLockSettled = true
    private var activeProfile: DisplayFoldProfile? = null
    private val stashedByProfile = mutableMapOf<DisplayFoldProfile, StashedPostureSnapshot>()

    override fun hasPermission() = settings.canWrite()

    // Capture lazily on the first write. The user may change settings after service startup.
    override fun attach(initialOrientation: ScreenOrientation) = Unit

    internal fun syncCurrentProfile(profile: DisplayFoldProfile) {
        if (activeProfile == null) activeProfile = profile
    }

    fun readLiveSnapshot() = settings.read()

    override fun needsReassert(desiredOrientation: ScreenOrientation): Boolean {
        val live = settings.read()
        if (!live.canWrite) return false
        if (original == null) return true
        if (passThroughActive) return live.accelerometerRotation != 1
        return live.accelerometerRotation != 0 || live.userRotation != desiredOrientation.surfaceRotation
    }

    private fun hasExternalUserEdit(
        live: SystemRotationSnapshot,
        expectedAuto: Int?,
        expectedRotation: Int?,
        lockSettled: Boolean
    ): Boolean {
        if (!lockSettled) return false
        val liveAuto = live.accelerometerRotation ?: return false
        if (expectedAuto != null && liveAuto != expectedAuto) return true
        val liveRot = live.userRotation ?: return false
        return expectedAuto == 0 && liveAuto == 0 &&
            expectedRotation != null && liveRot != expectedRotation
    }

    private fun acquire(): SystemRotationSnapshot? {
        val live = settings.read()
        if (!live.canWrite || live.accelerometerRotation == null || live.userRotation == null) return null
        if (original == null) {
            cancelPendingRestore()
            controlGeneration++
            original = live
            lastWrittenAuto = live.accelerometerRotation
            lastWrittenRotation = live.userRotation
            autoLockSettled = true
        } else if (hasExternalUserEdit(live, lastWrittenAuto, lastWrittenRotation, autoLockSettled)) {
            // The user toggled Android's Control Center Auto-Rotate / Rotation Lock tile or
            // tapped the navbar Rotation Suggestion button while Rotateyes held a settled control
            // interval. Refresh original so future yieldToSystem() respects their latest choice.
            original = live
            lastWrittenAuto = live.accelerometerRotation
            lastWrittenRotation = live.userRotation
            autoLockSettled = true
        }
        return live
    }

    private fun writeAutoTracked(value: Int): Boolean {
        val ok = settings.writeAuto(value)
        if (ok) lastWrittenAuto = value
        return ok
    }

    private fun writeRotationTracked(value: Int): Boolean {
        val ok = settings.writeRotation(value)
        if (ok) lastWrittenRotation = value
        return ok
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
            if (live.userRotation != target && !writeRotationTracked(target)) yieldToSystem()
            return
        }

        autoLockSettled = false
        if (!writeRotationTracked(target) || !writeAutoTracked(0) || !writeRotationTracked(target)) {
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
                    if (!writeRotationTracked(target.surfaceRotation) ||
                        !writeAutoTracked(0) ||
                        !writeRotationTracked(target.surfaceRotation)
                    ) {
                        yieldToSystem()
                        return
                    }
                }
                autoLockSettled = true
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
        if (!writeRotationTracked(actual.surfaceRotation)) {
            yieldToSystem()
            return
        }
        hasPulsedForTarget = true
        if (!writeRotationTracked(desired.surfaceRotation)) {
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
        autoLockSettled = true
        if (aligned != null && live.userRotation != aligned.surfaceRotation &&
            !writeRotationTracked(aligned.surfaceRotation)
        ) {
            yieldToSystem()
            return
        }
        if (live.accelerometerRotation != 1 && !writeAutoTracked(1)) yieldToSystem()
    }

    override fun onFoldProfileChanged(newProfile: DisplayFoldProfile) {
        // Deduplicate fan-out notifications (overlayController / activeController / standaloneRules)
        // for the same panel transition so a returning restore retry is never cancelled prematurely.
        if (activeProfile == newProfile && original == null && pendingVerify == null) {
            return
        }
        val departingProfile = activeProfile ?: if (newProfile == DisplayFoldProfile.INNER_UNFOLDED) {
            DisplayFoldProfile.OUTER_OR_SLAB
        } else {
            DisplayFoldProfile.INNER_UNFOLDED
        }
        val departingOriginal = original
        val departingWrittenAuto = lastWrittenAuto
        val departingWrittenRot = lastWrittenRotation
        val departingSettled = autoLockSettled
        if (departingOriginal != null && departingProfile != newProfile) {
            stashedByProfile[departingProfile] = StashedPostureSnapshot(
                original = departingOriginal,
                lastWrittenAuto = departingWrittenAuto,
                lastWrittenRotation = departingWrittenRot,
                autoLockSettled = departingSettled
            )
        }
        activeProfile = newProfile
        // Android stores ACCELEROMETER_ROTATION per fold posture via DEVICE_STATE_ROTATION_LOCK,
        // while USER_ROTATION is a single global integer shared across both panels. Never write the
        // departing panel's ACCELEROMETER_ROTATION onto the new panel, BUT do unwind a Rotateyes-
        // written global USER_ROTATION (e.g. U=2) back to the departing original when it has not
        // been edited externally so folding never leaks U=2 into a locked cover screen's snapshot!
        val restoreGen = ++controlGeneration
        cancelPendingRestore()
        clearControl()
        if (departingOriginal != null &&
            departingProfile != newProfile &&
            settings.canWrite() &&
            departingWrittenRot != null &&
            departingOriginal.userRotation != null &&
            departingWrittenRot != departingOriginal.userRotation
        ) {
            val liveAfterFold = settings.read()
            if (liveAfterFold.userRotation == departingWrittenRot) {
                settings.writeRotation(departingOriginal.userRotation)
            }
        }

        // When returning to a posture whose Settings still hold Rotateyes's pre-fold override,
        // restore THAT posture's stashed original cleanly so Android 13–17 per-posture rotation
        // locks are never permanently poisoned across fold/unfold cycles.
        val returning = stashedByProfile.remove(newProfile) ?: return
        if (!settings.canWrite()) return
        val live = settings.read()
        if (live.accelerometerRotation == returning.original.accelerometerRotation &&
            live.userRotation == returning.original.userRotation
        ) {
            return
        }
        val autoMatchesWritten = returning.lastWrittenAuto == null ||
            live.accelerometerRotation == returning.lastWrittenAuto
        val rotMatchesWritten = !returning.autoLockSettled ||
            returning.lastWrittenAuto != 0 ||
            returning.lastWrittenRotation == null ||
            live.userRotation == returning.lastWrittenRotation ||
            live.userRotation == returning.original.userRotation
        if (!autoMatchesWritten || !rotMatchesWritten) {
            return
        }
        if (!attemptRestoreWrites(returning.original)) {
            scheduleRestoreRetry(
                saved = returning.original,
                restoreGen = restoreGen,
                expectedAuto = returning.lastWrittenAuto,
                expectedRotation = returning.lastWrittenRotation,
                attempt = 1
            )
        }
    }

    /** A face lock can own its snapshot across sleep, never a delayed write to keyguard. */
    internal fun onScreenOff() {
        controlGeneration++
        cancelPendingRestore()
        cancelPendingVerify()
        hasPulsedForTarget = false
    }

    /** Cancels stale delayed verify on same-panel geometry changes while keeping [original]. */
    internal fun cancelPendingVerify() {
        pendingVerify?.let(settings::cancel)
        pendingVerify = null
    }

    private fun cancelPendingRestore() {
        pendingRestore?.let(settings::cancel)
        pendingRestore = null
    }

    private fun clearControl() {
        cancelPendingVerify()
        original = null
        desiredOrientation = null
        passThroughActive = false
        hasPulsedForTarget = false
        lastWrittenAuto = null
        lastWrittenRotation = null
        autoLockSettled = true
    }

    private fun attemptRestoreWrites(saved: SystemRotationSnapshot): Boolean {
        // Restore both values, including when yielding to a whitelisted app or in dim light.
        // - When restoring a locked snapshot (AUTO=0), pre-write USER_ROTATION before disabling AUTO
        //   so WindowManager never briefly observes a stale direction, then re-confirm after AUTO=0.
        // - When restoring AUTO=1, write USER_ROTATION BEFORE enabling AUTO=1 so DisplayRotation
        //   immediately exits any stale Rotateyes lock (e.g. U=2) even if WindowOrientationListener
        //   is momentarily in a bed/flat deadzone and emits no immediate sensor proposal.
        return if (saved.accelerometerRotation == 0) {
            val preRot = saved.userRotation?.let(settings::writeRotation) ?: true
            val autoOk = settings.writeAuto(0)
            val postRot = saved.userRotation?.let(settings::writeRotation) ?: true
            preRot && autoOk && postRot
        } else {
            val rotOk = saved.userRotation?.let(settings::writeRotation) ?: true
            val autoOk = saved.accelerometerRotation?.let(settings::writeAuto) ?: true
            rotOk && autoOk
        }
    }

    private fun scheduleRestoreRetry(
        saved: SystemRotationSnapshot,
        restoreGen: Long,
        expectedAuto: Int?,
        expectedRotation: Int?,
        attempt: Int
    ) {
        if (attempt > MAX_RESTORE_RETRIES) return
        cancelPendingRestore()
        val delayMs = RESTORE_RETRY_BASE_MS * attempt
        val task = object : Runnable {
            override fun run() {
                if (pendingRestore !== this) return
                pendingRestore = null
                if (controlGeneration != restoreGen || original != null) return
                if (verificationDisplay != null && verificationDisplay.invoke() == null) return
                val live = settings.read()
                if (!live.canWrite) return
                // Only retry if live Settings are still attributable to our last write (never
                // overwrite an explicit manual user toggle made after we released control).
                val autoAttributable = expectedAuto == null ||
                    live.accelerometerRotation == expectedAuto ||
                    live.accelerometerRotation == saved.accelerometerRotation
                val rotAttributable = expectedRotation == null ||
                    live.userRotation == expectedRotation ||
                    live.userRotation == saved.userRotation
                if (!autoAttributable || !rotAttributable) return
                if (live.accelerometerRotation == saved.accelerometerRotation &&
                    live.userRotation == saved.userRotation
                ) {
                    return
                }
                if (!attemptRestoreWrites(saved)) {
                    scheduleRestoreRetry(saved, restoreGen, expectedAuto, expectedRotation, attempt + 1)
                }
            }
        }
        pendingRestore = task
        settings.schedule(delayMs, task)
    }

    override fun yieldToSystem() {
        val saved = original
        val expectedAuto = lastWrittenAuto
        val expectedRotation = lastWrittenRotation
        val wasSettled = autoLockSettled
        val restoreGen = ++controlGeneration
        cancelPendingRestore()
        clearControl()
        if (saved == null || !settings.canWrite()) return
        val live = settings.read()
        // If the user explicitly toggled Control Center Auto-Rotate / Rotation Lock or tapped
        // the navbar Rotation Suggestion button after our write settled, preserve their choice.
        if (hasExternalUserEdit(live, expectedAuto, expectedRotation, wasSettled)) {
            return
        }
        if (!attemptRestoreWrites(saved)) {
            scheduleRestoreRetry(saved, restoreGen, expectedAuto, expectedRotation, attempt = 1)
        }
    }

    override fun release() {
        stashedByProfile.clear()
        yieldToSystem()
    }

    override fun activeBackendLabel(): String = activeBackendLabel(english = false)

    override fun activeBackendLabel(english: Boolean): String = if (english) {
        if (passThroughActive) {
            "Native Auto-Rotate (aligned pass-through · video fullscreen)"
        } else {
            "System USER_ROTATION (native coherent channel)"
        }
    } else {
        if (passThroughActive) {
            "系统原生自动旋转（同向放行中 · 视频自动全屏）"
        } else {
            "系统 USER_ROTATION（原生连贯通道）"
        }
    }

    companion object {
        private const val AUTO_ROTATE_TRANSITION_VERIFY_MS = 120L
        private const val RESTORE_RETRY_BASE_MS = 120L
        private const val MAX_RESTORE_RETRIES = 2
    }
}
