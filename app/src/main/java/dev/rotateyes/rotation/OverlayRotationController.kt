// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.rotation

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.ScreenOrientation

/**
 * Force-lock rotation controller backed by a 0x0 transparent, non-focusable, non-touchable
 * TYPE_APPLICATION_OVERLAY view whose [WindowManager.LayoutParams.screenOrientation] overrides
 * even portrait-locked apps on phones / cover screens.
 *
 * Critical Android 12L–17 / Foldable (e.g. Xiaomi 18 Fold HyperOS 4.0) & Zero-Flash adaptations:
 * 1. **Large-Screen Auto-Bridge (`sw >= 600dp` / unfolded inner screen)**:
 *    Android 12L–17 enables `ignore-orientation-request` on large displays (`sw >= 600dp`),
 *    causing WindowManager to discard `TYPE_APPLICATION_OVERLAY` orientation requests.
 *    Whenever the active screen is large/unfolded and [systemSettingsFallback] has `WRITE_SETTINGS`
 *    permission, this controller automatically withdraws the overlay and delegates cleanly to
 *    [systemSettingsFallback] (`USER_ROTATION`).
 * 2. On small screens keep USER_ROTATION synchronized when allowed. Drop the window on
 *    Home/Recents or native pass-through without restoring the snapshot prematurely.
 * 3. Use a display-bound window context on API 30+ and map natural-landscape directions.
 */
class OverlayRotationController(
    private val context: Context,
    private val displayGeometryReader: DisplayGeometryReader,
    private val systemSettingsFallback: SystemSettingsRotationController
) : RotationController {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var activeWindowManager: WindowManager? = null
    private var activeWindowContext: Context? = null
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var usingSystemSettings = false

    override fun hasPermission(): Boolean = Settings.canDrawOverlays(context)

    override fun attach(initialOrientation: ScreenOrientation) {
        if (systemSettingsFallback.hasPermission()) {
            systemSettingsFallback.attach(initialOrientation)
        }
    }

    private fun shouldBridgeToSystemSettings(geometry: DisplayGeometry): Boolean {
        return (geometry.isLargeScreen || geometry.foldProfile == DisplayFoldProfile.INNER_UNFOLDED) &&
            systemSettingsFallback.hasPermission()
    }

    override fun needsReassert(desiredOrientation: ScreenOrientation): Boolean {
        val geometry = displayGeometryReader.read()
        if (shouldBridgeToSystemSettings(geometry) ||
            (desiredOrientation == ScreenOrientation.PORTRAIT && systemSettingsFallback.hasPermission())
        ) {
            return !usingSystemSettings || systemSettingsFallback.needsReassert(desiredOrientation)
        }
        if (!hasPermission()) return false
        val expectedActivityOrient = geometry.toActivityOrientation(desiredOrientation)
        return overlayView?.isAttachedToWindow != true || layoutParams?.screenOrientation != expectedActivityOrient ||
            (usingSystemSettings && systemSettingsFallback.needsReassert(desiredOrientation))
    }

    override fun applyOrientation(orientation: ScreenOrientation) =
        applyTarget(orientation, forceFixed = false)

    override fun applyForceFixedOrientation(orientation: ScreenOrientation) =
        applyTarget(orientation, forceFixed = true)

    @Volatile
    var lastOverlayStatus: String = "未挂载"
        private set

    private fun applyTarget(orientation: ScreenOrientation, forceFixed: Boolean) {
        val geometry = displayGeometryReader.read()
        val canWrite = systemSettingsFallback.hasPermission()
        // Explicit per-app ForceFixed rules ALWAYS pair the 1x1 invisible overlay (when permitted)
        // with USER_ROTATION — even on unfolded large screens — so games declaring sensorLandscape
        // and apps declaring portrait obey reliably while still honoring large-screen USER_ROTATION.
        val useOverlay = hasPermission() &&
            (forceFixed || (!geometry.isLargeScreen &&
                (geometry.foldProfile != DisplayFoldProfile.INNER_UNFOLDED || !canWrite) &&
                (orientation != ScreenOrientation.PORTRAIT || !canWrite)))
        if (canWrite) {
            usingSystemSettings = true
            if (forceFixed) {
                systemSettingsFallback.applyForceFixedOrientation(orientation)
            } else {
                systemSettingsFallback.applyOrientation(orientation)
            }
        }
        if (useOverlay) showOverlay(geometry.toActivityOrientation(orientation), reassert = forceFixed)
        else removeOverlayOnly()
    }

    private fun showOverlay(target: Int, reassert: Boolean = false) = runOnMain {
        val view = overlayView
        val params = layoutParams
        val wm = activeWindowManager
        if (view == null || params == null || wm == null || !view.isAttachedToWindow) {
            removeOverlayOnMain()
            attachOverlayOnMain(target)
        } else if (reassert || params.screenOrientation != target) {
            runCatching {
                if (reassert) {
                    params.screenOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    wm.updateViewLayout(view, params)
                }
                params.screenOrientation = target
                wm.updateViewLayout(view, params)
                lastOverlayStatus = "悬浮窗已更新(ori=$target)"
            }.onFailure {
                removeOverlayOnMain()
                attachOverlayOnMain(target)
            }
        }
    }

    override fun reapplyOrientation(
        actualCurrentOrientation: ScreenOrientation,
        desiredOrientation: ScreenOrientation
    ) {
        val geometry = displayGeometryReader.read()
        val canWrite = systemSettingsFallback.hasPermission()
        if (canWrite) {
            usingSystemSettings = true
            systemSettingsFallback.reapplyOrientation(actualCurrentOrientation, desiredOrientation)
        }
        if (!hasPermission() || geometry.isLargeScreen ||
            (canWrite && (geometry.foldProfile == DisplayFoldProfile.INNER_UNFOLDED ||
                desiredOrientation == ScreenOrientation.PORTRAIT))
        ) {
            removeOverlayOnly()
        } else {
            showOverlay(geometry.toActivityOrientation(desiredOrientation), reassert = true)
        }
    }

    override fun suspendForLauncher(
        lockNatural: Boolean,
        coherentOrientation: ScreenOrientation?
    ) {
        // HARD INVARIANT: NEVER keep a Layer-1 TYPE_APPLICATION_OVERLAY on Home Desktop or Recents!
        // Always remove overlay immediately so com.miui.home never gets forced into corrupted Landscape
        // or icon overlap, while SystemSettings preserves either natural 0° or coherent Recents state.
        if (systemSettingsFallback.hasPermission()) {
            usingSystemSettings = true
            systemSettingsFallback.suspendForLauncher(
                lockNatural = lockNatural,
                coherentOrientation = coherentOrientation
            )
        }
        removeOverlayOnly()
    }

    override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
        if (systemSettingsFallback.hasPermission()) {
            usingSystemSettings = true
            removeOverlayOnly()
            systemSettingsFallback.enableGravityAlignedPassThrough(alignedOrientation)
        } else {
            applyOrientation(alignedOrientation)
        }
    }

    /**
     * Safely withdraws any temporary per-app ForceFixed overlay without disturbing
     * [systemSettingsFallback] state owned by [SystemSettingsRotationController].
     */
    fun withdrawOverlayIfAttached() {
        if (overlayView != null) {
            removeOverlayOnly()
        }
    }

    override fun forceSystemAutoRotate() {
        if (systemSettingsFallback.hasPermission()) {
            usingSystemSettings = true
            systemSettingsFallback.forceSystemAutoRotate()
            removeOverlayOnly()
        } else if (hasPermission()) {
            showOverlay(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR)
        }
    }

    override fun onFoldProfileChanged(newProfile: DisplayFoldProfile) {
        removeOverlayOnly()
        usingSystemSettings = false
        systemSettingsFallback.onFoldProfileChanged(newProfile)
    }

    override fun yieldToSystem() {
        removeOverlayOnly()
        if (usingSystemSettings) {
            usingSystemSettings = false
            systemSettingsFallback.yieldToSystem()
        }
    }

    override fun release() {
        removeOverlayOnly()
        usingSystemSettings = false
        systemSettingsFallback.release()
    }

    override fun activeBackendLabel(): String {
        val geometry = displayGeometryReader.read()
        return when {
            shouldBridgeToSystemSettings(geometry) ->
                "大屏自动桥接 USER_ROTATION（绕过 ≥600dp 悬浮窗屏蔽）"
            geometry.isLargeScreen || geometry.foldProfile == DisplayFoldProfile.INNER_UNFOLDED ->
                "透明悬浮窗（大屏建议同时授 WRITE_SETTINGS 避免系统忽略）"
            else ->
                "1×1 透明悬浮窗（强力模式）"
        }
    }

    private fun buildOverlayParams(targetActivityOrientation: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            x = 0
            y = 0
            alpha = 0f
            screenOrientation = targetActivityOrientation
        }

    private fun attachOverlayOnMain(targetActivityOrientation: Int) {
        val (winCtx, wm) = resolveDisplayWindowManager()
        val params = buildOverlayParams(targetActivityOrientation)
        val attached = runCatching {
            val view = View(winCtx)
            wm.addView(view, params)
            activeWindowContext = winCtx
            activeWindowManager = wm
            overlayView = view
            layoutParams = params
            lastOverlayStatus = "悬浮窗已挂载(ori=$targetActivityOrientation)"
            true
        }.getOrElse { firstErr ->
            android.util.Log.w("OverlayRotation", "Display-bound addView failed, trying fallback WM", firstErr)
            false
        }
        if (!attached) {
            val fallbackWm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val fallbackParams = buildOverlayParams(targetActivityOrientation)
            runCatching {
                val view = View(context)
                fallbackWm.addView(view, fallbackParams)
                activeWindowContext = context
                activeWindowManager = fallbackWm
                overlayView = view
                layoutParams = fallbackParams
                lastOverlayStatus = "悬浮窗已回退挂载(ori=$targetActivityOrientation)"
            }.onFailure { err ->
                android.util.Log.e("OverlayRotation", "Fallback addView failed", err)
                lastOverlayStatus = "悬浮窗挂载失败(${err.javaClass.simpleName})"
            }
        }
    }

    private fun resolveDisplayWindowManager(): Pair<Context, WindowManager> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val display = displayGeometryReader.defaultDisplay()
            if (display != null) {
                val winCtx = runCatching {
                    context.createDisplayContext(display).createWindowContext(
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null
                    )
                }.getOrNull()
                if (winCtx != null) {
                    val wm = winCtx.getSystemService(WindowManager::class.java)
                    if (wm != null) {
                        return winCtx to wm
                    }
                }
            }
        }
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return context to wm
    }

    private fun removeOverlayOnly() {
        runOnMain { removeOverlayOnMain() }
    }

    private fun removeOverlayOnMain() {
        val view = overlayView
        val wm = activeWindowManager
        overlayView = null
        layoutParams = null
        activeWindowManager = null
        activeWindowContext = null
        if (view != null && wm != null) {
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
