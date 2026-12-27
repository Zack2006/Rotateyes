// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin abstraction of top-level Android window geometry (from `AccessibilityWindowInfo`)
 * used to distinguish true fullscreen display ownership from freeform small windows, mini-windows,
 * Picture-in-Picture (PiP), and multi-app split-screen without reading any view-tree content.
 */
internal enum class WindowBoxType {
    APPLICATION,
    SPLIT_SCREEN_DIVIDER,
    INPUT_METHOD,
    SYSTEM_OR_OTHER
}

internal data class WindowBox(
    val id: Int,
    val type: WindowBoxType,
    val layer: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isInPip: Boolean = false,
    val isFocused: Boolean = false,
    val isActive: Boolean = false,
    val packageName: String? = null
)

internal sealed class WindowStackResolution {
    /** No usable window snapshot (e.g., OEM returned empty list): trust the event stream directly. */
    data object Unavailable : WindowStackResolution()

    /** A single primary fullscreen application owns the display (zero or more floating/PiP windows on top). */
    data class PrimaryFullscreen(
        val windowId: Int,
        val packageName: String?,
        val hasFloatingOrPipOverlay: Boolean
    ) : WindowStackResolution()

    /** Two or more distinct apps share the display in Split-Screen: suspend per-app fixed locks. */
    data class SplitScreen(
        val panePackages: Set<String>
    ) : WindowStackResolution()

    /** Only floating freeform / PiP windows are visible with no fullscreen app/launcher backdrop. */
    data object FreeformOnlyNoBackdrop : WindowStackResolution()
}

/**
 * Backdrop-first geometric window-stack resolver.
 *
 * Core invariants:
 * 1. A floating freeform window, mini-window (`小窗` / `迷你小窗`), or PiP window sitting above a
 *    fullscreen Home Desktop or another fullscreen App NEVER steals display rotation ownership.
 * 2. Opening a floating chat/tool window above a fullscreen Landscape-locked game preserves the
 *    fullscreen game's rotation rule (and ignores IME resize of the underlying window).
 * 3. Distinct-package Split-Screen (`分屏`) suspends single-app fixed locks so tapping between
 *    split panes never flips the entire display back and forth, while same-package Parallel Windows
 *    (`平行视界` / Activity Embedding) still keep that app's rule intact.
 * 4. Single-app letterbox/pillarbox compatibility mode on foldables or 21:9 screens (no backdrop
 *    behind it) stays classified as [WindowStackResolution.PrimaryFullscreen].
 */
internal object WindowStackPolicy {
    private const val MIN_VISIBLE_PX = 4
    private const val FULLSCREEN_MIN_W_RATIO = 0.85f
    private const val FULLSCREEN_MIN_H_RATIO = 0.78f
    private const val FULLSCREEN_MIN_AREA_RATIO = 0.72f
    private const val IME_MIN_W_RATIO = 0.75f
    private const val IME_MIN_H_RATIO = 0.15f
    private const val IME_BOTTOM_SNAP_RATIO = 0.15f
    private const val IME_TOUCH_TOLERANCE_RATIO = 0.08f
    private const val SPLIT_MAX_OVERLAP_RATIO = 0.08f
    private const val SPLIT_MIN_PANE_AREA_RATIO = 0.20f
    private const val SPLIT_MIN_COMBINED_AREA_RATIO = 0.72f
    private const val LETTERBOX_SOLE_MIN_AREA_RATIO = 0.38f
    private const val LETTERBOX_SOLE_FULL_W_RATIO = 0.94f
    private const val LETTERBOX_SOLE_FULL_H_RATIO = 0.88f

    private data class ClippedAppWindow(
        val box: WindowBox,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val wRatio: Float,
        val effHRatio: Float,
        val areaRatio: Float,
        val effAreaRatio: Float,
        val isFullscreen: Boolean
    )

    fun resolve(
        windows: List<WindowBox>,
        displayWidth: Int,
        displayHeight: Int,
        ownPackage: String = ""
    ): WindowStackResolution {
        if (displayWidth <= 0 || displayHeight <= 0 || windows.isEmpty()) {
            return WindowStackResolution.Unavailable
        }
        val displayArea = displayWidth.toFloat() * displayHeight.toFloat()

        var hasSplitDivider = false
        var imeTop: Int? = null

        for (w in windows) {
            val l = w.left.coerceIn(0, displayWidth)
            val t = w.top.coerceIn(0, displayHeight)
            val r = w.right.coerceIn(0, displayWidth)
            val b = w.bottom.coerceIn(0, displayHeight)
            val cw = (r - l).coerceAtLeast(0)
            val ch = (b - t).coerceAtLeast(0)
            if (cw <= 0 || ch <= 0) continue

            when (w.type) {
                WindowBoxType.SPLIT_SCREEN_DIVIDER -> hasSplitDivider = true
                WindowBoxType.INPUT_METHOD -> {
                    val wRatio = cw / displayWidth.toFloat()
                    val hRatio = ch / displayHeight.toFloat()
                    val nearBottom = b >= displayHeight - (displayHeight * IME_BOTTOM_SNAP_RATIO)
                    if (wRatio >= IME_MIN_W_RATIO && hRatio >= IME_MIN_H_RATIO && nearBottom) {
                        imeTop = imeTop?.let { min(it, t) } ?: t
                    }
                }
                else -> Unit
            }
        }

        val appWindows = ArrayList<ClippedAppWindow>(windows.size)
        for (w in windows) {
            if (w.type != WindowBoxType.APPLICATION) continue
            val l = w.left.coerceIn(0, displayWidth)
            val t = w.top.coerceIn(0, displayHeight)
            val r = w.right.coerceIn(0, displayWidth)
            val b = w.bottom.coerceIn(0, displayHeight)
            val cw = (r - l).coerceAtLeast(0)
            val ch = (b - t).coerceAtLeast(0)
            if (cw <= MIN_VISIBLE_PX || ch <= MIN_VISIBLE_PX) continue
            // Guard against our own 1x1 overlay ever leaking as an APPLICATION window on exotic ROMs.
            if (ownPackage.isNotEmpty() && w.packageName == ownPackage && cw <= 16 && ch <= 16) continue

            val wRatio = cw / displayWidth.toFloat()
            val effH = if (imeTop != null &&
                !w.isInPip &&
                wRatio >= FULLSCREEN_MIN_W_RATIO &&
                b >= imeTop - (displayHeight * IME_TOUCH_TOLERANCE_RATIO)
            ) {
                max(ch, displayHeight - t)
            } else {
                ch
            }
            val effHRatio = effH / displayHeight.toFloat()
            val areaRatio = (cw.toFloat() * ch.toFloat()) / displayArea
            val effAreaRatio = (cw.toFloat() * effH.toFloat()) / displayArea
            val isFullscreen = !w.isInPip &&
                wRatio >= FULLSCREEN_MIN_W_RATIO &&
                effHRatio >= FULLSCREEN_MIN_H_RATIO &&
                effAreaRatio >= FULLSCREEN_MIN_AREA_RATIO

            appWindows += ClippedAppWindow(
                box = w,
                left = l,
                top = t,
                right = r,
                bottom = b,
                wRatio = wRatio,
                effHRatio = effHRatio,
                areaRatio = areaRatio,
                effAreaRatio = effAreaRatio,
                isFullscreen = isFullscreen
            )
        }

        if (appWindows.isEmpty()) return WindowStackResolution.Unavailable

        // 1. Check Split-Screen first (before backdrop fallback, because some OEMs keep a layer-0
        //    launcher/wallpaper host underneath the two active split panes).
        val splitResult = detectSplitScreen(appWindows, hasSplitDivider, displayArea)
        if (splitResult != null) return splitResult

        // 2. Pick highest-layer fullscreen application window as the authoritative display owner.
        val fullscreenWindows = appWindows.filter { it.isFullscreen }
        if (fullscreenWindows.isNotEmpty()) {
            val primary = fullscreenWindows.maxWith(
                compareBy<ClippedAppWindow> { it.box.layer }
                    .thenBy { it.box.isActive }
                    .thenBy { it.box.isFocused }
                    .thenBy { it.box.id }
            )
            val hasFloating = appWindows.any { other ->
                other.box.id != primary.box.id &&
                    other.box.layer >= primary.box.layer &&
                    (other.box.isInPip || !other.isFullscreen) &&
                    (other.box.packageName == null || other.box.packageName != primary.box.packageName)
            }
            return WindowStackResolution.PrimaryFullscreen(
                windowId = primary.box.id,
                packageName = primary.box.packageName,
                hasFloatingOrPipOverlay = hasFloating
            )
        }

        // 3. Single-app letterbox / pillarbox fallback (e.g. foldable inner-screen compatibility
        //    strip or 21:9 letterboxed video/game with NO fullscreen backdrop underneath).
        if (appWindows.size == 1) {
            val sole = appWindows[0]
            if (sole.box.isInPip) return WindowStackResolution.FreeformOnlyNoBackdrop
            val isFullAxisLetterbox = sole.effAreaRatio >= LETTERBOX_SOLE_MIN_AREA_RATIO &&
                (sole.wRatio >= LETTERBOX_SOLE_FULL_W_RATIO || sole.effHRatio >= LETTERBOX_SOLE_FULL_H_RATIO)
            return if (isFullAxisLetterbox) {
                WindowStackResolution.PrimaryFullscreen(
                    windowId = sole.box.id,
                    packageName = sole.box.packageName,
                    hasFloatingOrPipOverlay = false
                )
            } else {
                WindowStackResolution.FreeformOnlyNoBackdrop
            }
        }

        // 4. Parallel Windows / Activity Embedding of ONE single app (multiple panes, identical
        //    packageName, covering >= 72% together without another app in split-screen).
        val nonPip = appWindows.filter { !it.box.isInPip }
        val distinctNonPipPkgs = nonPip.mapNotNull { it.box.packageName?.takeIf(String::isNotBlank) }.toSet()
        if (distinctNonPipPkgs.size == 1 && nonPip.sumOf { it.effAreaRatio.toDouble() } >= SPLIT_MIN_COMBINED_AREA_RATIO) {
            val primary = nonPip.maxWith(
                compareBy<ClippedAppWindow> { it.box.isActive }
                    .thenBy { it.box.isFocused }
                    .thenBy { it.box.layer }
                    .thenBy { it.box.id }
            )
            return WindowStackResolution.PrimaryFullscreen(
                windowId = primary.box.id,
                packageName = distinctNonPipPkgs.first(),
                hasFloatingOrPipOverlay = appWindows.any { it.box.isInPip }
            )
        }

        // 5. Multiple freeform / floating / PiP windows with no fullscreen backdrop (e.g. Tablet
        //    Desktop Windowing or OEM hiding launcher from windows list while mini-window is active).
        return WindowStackResolution.FreeformOnlyNoBackdrop
    }

    private fun detectSplitScreen(
        appWindows: List<ClippedAppWindow>,
        hasSplitDivider: Boolean,
        displayArea: Float
    ): WindowStackResolution.SplitScreen? {
        val panes = appWindows.filter { !it.box.isInPip && !it.isFullscreen && it.effAreaRatio >= SPLIT_MIN_PANE_AREA_RATIO }
        if (panes.size < 2) return null

        // Find the best non-overlapping pair of split panes.
        for (i in 0 until panes.size) {
            for (j in i + 1 until panes.size) {
                val a = panes[i]
                val b = panes[j]
                val pkgA = a.box.packageName?.takeIf(String::isNotBlank)
                val pkgB = b.box.packageName?.takeIf(String::isNotBlank)
                // Parallel Windows / Activity Embedding of one app (same package on both sides)
                // still belongs exclusively to that single app.
                if (pkgA != null && pkgA == pkgB) continue

                val interW = (min(a.right, b.right) - max(a.left, b.left)).coerceAtLeast(0)
                val interH = (min(a.bottom, b.bottom) - max(a.top, b.top)).coerceAtLeast(0)
                val interArea = interW.toFloat() * interH.toFloat()
                val minPaneArea = min(a.areaRatio, b.areaRatio) * displayArea
                if (minPaneArea <= 0f || (interArea / minPaneArea) > SPLIT_MAX_OVERLAP_RATIO) continue

                val combinedEffArea = a.effAreaRatio + b.effAreaRatio
                val topBottomSplit = a.wRatio >= FULLSCREEN_MIN_W_RATIO && b.wRatio >= FULLSCREEN_MIN_W_RATIO
                val leftRightSplit = a.effHRatio >= FULLSCREEN_MIN_H_RATIO && b.effHRatio >= FULLSCREEN_MIN_H_RATIO
                if (hasSplitDivider || (combinedEffArea >= SPLIT_MIN_COMBINED_AREA_RATIO && (topBottomSplit || leftRightSplit))) {
                    val pkgs = buildSet {
                        if (pkgA != null) add(pkgA)
                        if (pkgB != null) add(pkgB)
                    }
                    return WindowStackResolution.SplitScreen(pkgs)
                }
            }
        }
        return null
    }
}
