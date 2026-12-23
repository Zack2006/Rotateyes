package dev.rotateyes.rotation

import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.ScreenOrientation

interface RotationController {
    fun hasPermission(): Boolean
    fun attach(initialOrientation: ScreenOrientation)
    fun applyOrientation(orientation: ScreenOrientation)

    /**
     * Returns true if active rotation control is missing or was externally overridden (e.g.
     * Android 13-17 foldable DeviceStateAutoRotateSettingController flipped ACCELEROMETER_ROTATION
     * back to 1 on unfold, or overlay view was detached), so the state machine must re-assert.
     */
    fun needsReassert(desiredOrientation: ScreenOrientation): Boolean = false

    /**
     * Re-asserts [desiredOrientation] when an earlier [applyOrientation] call was blocked by a
     * portrait-locked foreground window (e.g. foldable cover-screen launcher) and the user has
     * subsequently switched into a rotatable app.
     */
    fun reapplyOrientation(
        actualCurrentOrientation: ScreenOrientation,
        desiredOrientation: ScreenOrientation
    ) = applyOrientation(desiredOrientation)

    /**
     * Temporarily suspends forced orientation while the user is on Home Launcher / Recents
     * multitasking so portrait-only launchers never glitch sideways or upside-down.
     * When [lockNatural] is true, holds the display cleanly upright at ROTATION_0 without losing
     * the pre-control auto-rotate snapshot.
     */
    fun suspendForLauncher(lockNatural: Boolean) {}

    /**
     * Notifies the controller that a foldable device transitioned between folded outer screen
     * and unfolded inner screen so stale per-posture snapshots / display-bound overlays reset cleanly.
     */
    fun onFoldProfileChanged(newProfile: DisplayFoldProfile) {}

    /**
     * Temporarily enables Android's native gyroscope auto-rotate (ACCELEROMETER_ROTATION = 1,
     * removing any overlay) for per-app "Force Gyroscope" rules while preserving the pre-control
     * snapshot so leaving the app restores the previous state cleanly.
     */
    fun forceSystemAutoRotate() {}

    /**
     * Temporarily hands rotation control back to Android's native behavior (respecting the user's
     * own system auto-rotate / orientation-lock toggle) when vision confidence is too low (e.g. dark room).
     */
    fun yieldToSystem()

    fun release()

    /** Human-readable backend status for live diagnostics. */
    fun activeBackendLabel(): String
}
