// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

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
     * Temporarily suspends Layer-1 overlay orientation while the user is on Home Desktop / Recents.
     * - When [lockNatural] is true: removes any overlay AND forces system `USER_ROTATION = 0 / AUTO = 0`.
     * - When [lockNatural] is false (coherent mode): removes any overlay immediately while keeping
     *   system `USER_ROTATION` coherent with [coherentOrientation] (or unchanged if null) so
     *   native Recents and "Landscape App -> Portrait Home" animations never glitch or tear.
     */
    fun suspendForLauncher(
        lockNatural: Boolean,
        coherentOrientation: ScreenOrientation? = null
    ) {}

    /**
     * Notifies the controller that a foldable device transitioned between folded outer screen
     * and unfolded inner screen so stale per-posture snapshots / display-bound overlays reset cleanly.
     */
    fun onFoldProfileChanged(newProfile: DisplayFoldProfile) {}

    /**
     * Enables Gravity-Aligned Native Auto-Rotate Pass-Through: writes [alignedOrientation] to
     * USER_ROTATION, withdraws any overlay, and sets ACCELEROMETER_ROTATION = 1 so video players
     * using in-process OrientationEventListener (Bilibili, YouTube, etc.) auto-enter and auto-exit
     * fullscreen naturally while Face == Gravity. Preserves pre-service snapshot for restoration.
     */
    fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) =
        applyOrientation(alignedOrientation)

    /**
     * Applies an explicit user-configured per-app fixed orientation (e.g. Force Left/Right Landscape
     * on games declaring `sensorLandscape`). Unlike general rotation, this escalates to an overlay on
     * outer/slab screens when overlay permission is granted so manifest-locked games always obey.
     */
    fun applyForceFixedOrientation(orientation: ScreenOrientation) =
        applyOrientation(orientation)

    /**
     * Enforces gravity-sensor 4-way auto-rotation (`SCREEN_ORIENTATION_FULL_SENSOR` overlay +
     * `ACCELEROMETER_ROTATION = 1`) for per-app "依据重力传感器" rules while preserving the pre-control
     * snapshot so leaving the app restores the previous state cleanly.
     */
    fun forceSystemAutoRotate() {}

    /**
     * Enforces Android's live Control Center rotation state via overlay without modifying
     * `Settings.System` (restores any prior Rotateyes write first, then mirrors `AUTO=1` as
     * `FULL_SENSOR` or `AUTO=0` as the exact locked `USER_ROTATION`).
     */
    fun forceSystemControl() {
        yieldToSystem()
    }

    /**
     * Temporarily hands rotation control back to Android's native behavior (respecting the user's
     * own system auto-rotate / orientation-lock toggle) when vision confidence is too low (e.g. dark room).
     */
    fun yieldToSystem()

    fun release()

    /** Human-readable backend status for live diagnostics. */
    fun activeBackendLabel(): String

    /** Localized backend status for live diagnostics & notifications. */
    fun activeBackendLabel(english: Boolean): String = activeBackendLabel()
}
