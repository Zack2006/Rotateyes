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
 * Use a touch-through transparent window for explicit app rules, including on a foldable.
 * Also maintain USER_ROTATION when permitted. Some devices ignore window orientation
 * requests, so the caller verifies Display.rotation independently of the layout params.
 */
class OverlayRotationController(
    private val context: Context,
    private val displayGeometryReader: DisplayGeometryReader,
    private val systemSettingsFallback: SystemSettingsRotationController
) : RotationController {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var activeWindowManager: WindowManager? = null
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var usingSystemSettings = false
    private var lastAttachedAtMs = 0L

    private class OrientationOverlayView(context: Context) : View(context)

    companion object {
        internal val OVERLAY_VIEW_CLASS_NAME: String = OrientationOverlayView::class.java.name
        private const val PENDING_ATTACH_GRACE_MS = 80L
        private const val REASSERT_ANIMATION_GRACE_MS = 450L
    }

    internal fun resetPulseForNewWindow() {
        systemSettingsFallback.resetPulseForNewWindow()
    }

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

    private fun isAttachedOrPending(view: View?): Boolean {
        if (view == null || activeWindowManager == null) return false
        if (view.isAttachedToWindow) return true
        return (android.os.SystemClock.elapsedRealtime() - lastAttachedAtMs) < PENDING_ATTACH_GRACE_MS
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
        return !isAttachedOrPending(overlayView) || layoutParams?.screenOrientation != expectedActivityOrient ||
            (usingSystemSettings && systemSettingsFallback.needsReassert(desiredOrientation))
    }

    override fun applyOrientation(orientation: ScreenOrientation) =
        applyTarget(orientation, forceFixed = false)

    override fun applyForceFixedOrientation(orientation: ScreenOrientation) =
        applyTarget(orientation, forceFixed = true)

    fun matchesFixedRequest(activityOrientation: Int): Boolean =
        isAttachedOrPending(overlayView) && layoutParams?.screenOrientation == activityOrientation

    @Volatile
    var lastOverlayStatus: String = "未挂载"
        private set

    private fun applyTarget(orientation: ScreenOrientation, forceFixed: Boolean) {
        val geometry = displayGeometryReader.read()
        val canWrite = systemSettingsFallback.hasPermission()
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
        if (useOverlay) {
            showOverlay(
                geometry.toActivityOrientation(orientation),
                reassert = forceFixed && geometry.currentOrientation != orientation
            )
        } else {
            removeOverlayOnly()
        }
    }

    private fun showOverlay(target: Int, reassert: Boolean = false) = runOnMain {
        val view = overlayView
        val params = layoutParams
        val wm = activeWindowManager
        // Give a freshly attached overlay >= 450 ms to finish the Android rotation animation
        // before tearing down its window token (which momentarily hands control back to the game).
        val recentlyAttached = (android.os.SystemClock.elapsedRealtime() - lastAttachedAtMs) < REASSERT_ANIMATION_GRACE_MS
        if (view == null || params == null || wm == null || !isAttachedOrPending(view) ||
            (reassert && params.screenOrientation == target && !recentlyAttached)
        ) {
            removeOverlayOnMain()
            attachOverlayOnMain(target)
        } else if (params.screenOrientation != target) {
            runCatching {
                params.screenOrientation = target
                wm.updateViewLayout(view, params)
                lastAttachedAtMs = android.os.SystemClock.elapsedRealtime()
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
            showOverlay(geometry.toActivityOrientation(desiredOrientation))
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
     * Checks whether the forced 1x1 overlay (and optional system lock) still matches [desiredOrientation]
     * for an explicit per-app rule (`ForceFixed` or `FOLLOW_ROTATEYES`).
     */
    fun needsForceFixedReassert(desiredOrientation: ScreenOrientation): Boolean {
        val geometry = displayGeometryReader.read()
        val overlayMismatch = hasPermission() &&
            !matchesFixedRequest(geometry.toActivityOrientation(desiredOrientation))
        val systemMismatch = systemSettingsFallback.hasPermission() &&
            systemSettingsFallback.needsReassert(desiredOrientation)
        return overlayMismatch || systemMismatch || geometry.currentOrientation != desiredOrientation
    }

    /**
     * Safely withdraws any temporary per-app forced overlay without disturbing
     * [systemSettingsFallback] state owned by [SystemSettingsRotationController].
     */
    fun withdrawOverlayIfAttached() {
        usingSystemSettings = false
        if (overlayView != null) {
            removeOverlayOnly()
        }
    }

    override fun forceSystemAutoRotate() {
        if (systemSettingsFallback.hasPermission()) {
            usingSystemSettings = true
            systemSettingsFallback.forceSystemAutoRotate()
        }
        // Always mount the 1x1 FULL_SENSOR overlay when permitted so portrait/landscape-locked apps
        // (WeChat, Bilibili, Genshin, etc.) unconditionally obey the gravity sensor in all 4 directions.
        if (hasPermission()) {
            showOverlay(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR)
        } else {
            removeOverlayOnly()
        }
    }

    override fun forceSystemControl() {
        applyForceSystemControl()
    }

    /**
     * Enforces Android's live Control Center rotation state via 1x1 overlay without overwriting
     * `Settings.System`. Restores any prior Rotateyes snapshot first so we read the user's real setting.
     */
    fun applyForceSystemControl(): SystemRotationSnapshot {
        usingSystemSettings = false
        systemSettingsFallback.yieldToSystem()
        val geometry = displayGeometryReader.read()
        val live = systemSettingsFallback.readLiveSnapshot()
        if (hasPermission()) {
            val target = geometry.resolveSystemControlOrientation(
                accelerometerRotation = live.accelerometerRotation,
                userRotation = live.userRotation
            )
            val reassert = live.accelerometerRotation == 0 &&
                geometry.currentOrientation != ScreenOrientation.fromSurfaceRotation(live.userRotation ?: 0)
            showOverlay(target, reassert = reassert)
        } else {
            removeOverlayOnly()
        }
        return live
    }

    fun needsForceSystemControlReassert(): Boolean {
        if (!hasPermission()) return false
        val geometry = displayGeometryReader.read()
        val live = systemSettingsFallback.readLiveSnapshot()
        val expected = geometry.resolveSystemControlOrientation(
            accelerometerRotation = live.accelerometerRotation,
            userRotation = live.userRotation
        )
        if (!matchesFixedRequest(expected)) return true
        return live.accelerometerRotation == 0 &&
            geometry.currentOrientation != ScreenOrientation.fromSurfaceRotation(live.userRotation ?: 0)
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
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            // Keep pixels transparent via the empty translucent View. Avoid an alpha-zero
            // surface being culled as hidden by vendor compositors.
            alpha = 0.01f
            screenOrientation = targetActivityOrientation
        }

    private fun attachOverlayOnMain(targetActivityOrientation: Int) {
        val (windowContext, manager) = resolveDisplayWindowManager()
        fun attach(owner: Context, wm: WindowManager) {
            val params = buildOverlayParams(targetActivityOrientation)
            val view = OrientationOverlayView(owner).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
            }
            wm.addView(view, params)
            activeWindowManager = wm
            overlayView = view
            layoutParams = params
            lastAttachedAtMs = android.os.SystemClock.elapsedRealtime()
            lastOverlayStatus = "悬浮窗已请求 (ori=$targetActivityOrientation)"
        }
        try {
            attach(windowContext, manager)
        } catch (first: RuntimeException) {
            // A failing default WindowManager cannot be its own fallback.
            try {
                if (windowContext === context) throw first
                attach(context, context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            } catch (failure: RuntimeException) {
                lastOverlayStatus = "悬浮窗挂载失败 (${failure.javaClass.simpleName})"
                android.util.Log.w("OverlayRotation", lastOverlayStatus, failure)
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
        if (view != null && wm != null) {
            lastOverlayStatus = "未挂载"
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
