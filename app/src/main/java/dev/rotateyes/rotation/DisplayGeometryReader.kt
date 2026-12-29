// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.rotation

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.ScreenOrientation

/**
 * Reads live logical display geometry, fold profile, natural orientation (portrait vs landscape),
 * and surface rotation directly from [DisplayManager] (avoiding stale Application WindowManager
 * references across foldable fold/unfold transitions).
 */
class DisplayGeometryReader(context: Context) {

    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    @Volatile
    private var lastValidGeometry: DisplayGeometry? = null

    fun read(): DisplayGeometry =
        readLive() ?: lastValidGeometry ?: DisplayGeometry.fromMetrics(1080, 2400, 2.75f, Surface.ROTATION_0)

    /** A synthetic outer display must never authorize camera access during a panel swap. */
    @Suppress("DEPRECATION")
    fun readLive(): DisplayGeometry? {
        val display = defaultDisplay() ?: return null
        val metrics = DisplayMetrics()
        // Guard against torn IPC reads if the display rotates between getRealMetrics() and display.rotation.
        val rotBefore = display.rotation
        display.getRealMetrics(metrics)
        var rotAfter = display.rotation
        if (rotBefore != rotAfter) {
            display.getRealMetrics(metrics)
            rotAfter = display.rotation
        }
        val mode = runCatching { display.mode }.getOrNull()
        val geo = DisplayGeometry.fromMetrics(
            widthPx = metrics.widthPixels,
            heightPx = metrics.heightPixels,
            density = metrics.density,
            surfaceRotation = rotAfter,
            physicalWidthPx = mode?.physicalWidth ?: 0,
            physicalHeightPx = mode?.physicalHeight ?: 0
        )
        lastValidGeometry = geo
        return geo
    }

    fun currentOrientation(): ScreenOrientation {
        val rot = displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        return ScreenOrientation.fromSurfaceRotation(rot)
    }

    fun currentFoldProfile(): DisplayFoldProfile = read().foldProfile

    fun defaultDisplay(): Display? = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
}
