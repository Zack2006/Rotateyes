package dev.rotateyes.rotation

import dev.rotateyes.core.model.ScreenOrientation

interface RotationController {
    fun hasPermission(): Boolean
    fun attach(initialOrientation: ScreenOrientation)
    fun applyOrientation(orientation: ScreenOrientation)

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
     * Temporarily hands rotation control back to Android's native behavior (respecting the user's
     * own system auto-rotate / orientation-lock toggle) when vision confidence is too low (e.g. dark room).
     */
    fun yieldToSystem()

    fun release()
}
