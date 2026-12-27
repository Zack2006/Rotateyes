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

    @Volatile private var activeWindowManager: WindowManager? = null
    @Volatile private var overlayView: View? = null
    @Volatile private var layoutParams: WindowManager.LayoutParams? = null
    @Volatile private var lastAttachedAtMs = 0L
    private var lastReassertAtMs = 0L
    private var lastReassertTarget: Int = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var cachedWindowContextDisplayId: Int = android.view.Display.INVALID_DISPLAY
    private var cachedWindowContext: Context? = null
    private var cachedWindowManager: WindowManager? = null

    private class OrientationOverlayView(context: Context) : View(context)

    companion object {
        internal val OVERLAY_VIEW_CLASS_NAME: String = OrientationOverlayView::class.java.name
        private const val PENDING_ATTACH_GRACE_MS = 80L
        private const val REASSERT_ANIMATION_GRACE_MS = 450L
        private const val FORCE_SYSTEM_CONTROL_REASSERT_COOLDOWN_MS = 1_500L
    }

    internal fun resetPulseForNewWindow() {
        systemSettingsFallback.resetPulseForNewWindow()
        runOnMain { resetReassertCooldownOnMain() }
    }

    override fun hasPermission(): Boolean = Settings.canDrawOverlays(context)

    override fun attach(initialOrientation: ScreenOrientation) {
        if (systemSettingsFallback.hasPermission()) {
            systemSettingsFallback.attach(initialOrientation)
        }
    }

    /**
     * Single source of truth deciding whether [OverlayRotationController] mounts a 1x1 overlay
     * window for [target] on [geometry]. Shared by [applyTarget], [reapplyOrientation],
     * [needsReassert], and [activeBackendLabel] so large-screen (>=600dp) behavior never drifts.
     */
    private fun shouldUseOverlay(
        geometry: DisplayGeometry,
        target: ScreenOrientation,
        forceFixed: Boolean,
        canWrite: Boolean
    ): Boolean {
        if (!hasPermission()) return false
        if (forceFixed) return true
        if (geometry.isLargeScreen) return false
        if (canWrite && (geometry.foldProfile == DisplayFoldProfile.INNER_UNFOLDED ||
                target == ScreenOrientation.PORTRAIT)
        ) {
            return false
        }
        return true
    }

    private fun isAttachedOrPending(view: View?): Boolean {
        if (view == null || activeWindowManager == null) return false
        if (view.isAttachedToWindow) return true
        return (android.os.SystemClock.elapsedRealtime() - lastAttachedAtMs) < PENDING_ATTACH_GRACE_MS
    }

    override fun needsReassert(desiredOrientation: ScreenOrientation): Boolean {
        val geometry = displayGeometryReader.read()
        val canWrite = systemSettingsFallback.hasPermission()
        if (!shouldUseOverlay(geometry, desiredOrientation, forceFixed = false, canWrite = canWrite)) {
            return if (canWrite) systemSettingsFallback.needsReassert(desiredOrientation) else false
        }
        val expectedActivityOrient = geometry.toActivityOrientation(desiredOrientation)
        return !isAttachedOrPending(overlayView) || layoutParams?.screenOrientation != expectedActivityOrient ||
            (systemSettingsFallback.holdsSnapshot && systemSettingsFallback.needsReassert(desiredOrientation))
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
        val useOverlay = shouldUseOverlay(geometry, orientation, forceFixed, canWrite)
        if (canWrite) {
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

    private fun showOverlay(
        target: Int,
        reassert: Boolean = false,
        reassertCooldownMs: Long = REASSERT_ANIMATION_GRACE_MS
    ) = runOnMain {
        val view = overlayView
        val params = layoutParams
        val wm = activeWindowManager
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (view == null || params == null || wm == null || !isAttachedOrPending(view)) {
            removeOverlayOnMain()
            attachOverlayOnMain(target)
            return@runOnMain
        }
        if (params.screenOrientation != target) {
            resetReassertCooldownOnMain()
            runCatching {
                params.screenOrientation = target
                wm.updateViewLayout(view, params)
                lastAttachedAtMs = nowMs
                lastOverlayStatus = "悬浮窗已更新(ori=$target)"
            }.onFailure {
                invalidateWindowContextCacheOnMain()
                removeOverlayOnMain()
                attachOverlayOnMain(target)
            }
            return@runOnMain
        }
        if (reassert) {
            // Give a freshly attached overlay >= 450 ms to finish the Android rotation animation,
            // and enforce caller-requested backoff (e.g. 1500 ms for ForceSystemControl) so a
            // hard-locked app never triggers rapid removeViewImmediate + addView flickering.
            val minWaitMs = maxOf(REASSERT_ANIMATION_GRACE_MS, reassertCooldownMs)
            val recentlyAttached = (nowMs - lastAttachedAtMs) < minWaitMs
            val recentlyReassertedSameTarget = lastReassertTarget == target &&
                (nowMs - lastReassertAtMs) < reassertCooldownMs
            if (!recentlyAttached && !recentlyReassertedSameTarget) {
                lastReassertAtMs = nowMs
                lastReassertTarget = target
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
            systemSettingsFallback.reapplyOrientation(actualCurrentOrientation, desiredOrientation)
        }
        if (shouldUseOverlay(geometry, desiredOrientation, forceFixed = false, canWrite = canWrite)) {
            showOverlay(geometry.toActivityOrientation(desiredOrientation))
        } else {
            removeOverlayOnly()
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
            systemSettingsFallback.suspendForLauncher(
                lockNatural = lockNatural,
                coherentOrientation = coherentOrientation
            )
        }
        removeOverlayOnly()
    }

    override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
        if (systemSettingsFallback.hasPermission()) {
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
        if (Looper.myLooper() != Looper.getMainLooper() || overlayView != null) {
            removeOverlayOnly()
        }
    }

    override fun forceSystemAutoRotate() {
        if (systemSettingsFallback.hasPermission()) {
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
            showOverlay(
                target = target,
                reassert = reassert,
                reassertCooldownMs = FORCE_SYSTEM_CONTROL_REASSERT_COOLDOWN_MS
            )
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
        runOnMain {
            removeOverlayOnMain()
            invalidateWindowContextCacheOnMain()
            resetReassertCooldownOnMain()
        }
        systemSettingsFallback.onFoldProfileChanged(newProfile)
    }

    override fun yieldToSystem() {
        runOnMain {
            removeOverlayOnMain()
            resetReassertCooldownOnMain()
        }
        // Withdrawing the view on lock does not end the underlying system lock.
        // Only the snapshot owner knows whether there is anything left to restore.
        systemSettingsFallback.yieldToSystem()
    }

    override fun release() {
        runOnMain {
            removeOverlayOnMain()
            invalidateWindowContextCacheOnMain()
            resetReassertCooldownOnMain()
        }
        systemSettingsFallback.release()
    }

    override fun activeBackendLabel(): String = activeBackendLabel(english = false)

    override fun activeBackendLabel(english: Boolean): String {
        val geometry = displayGeometryReader.read()
        val canWrite = systemSettingsFallback.hasPermission()
        val usesOverlay = shouldUseOverlay(
            geometry = geometry,
            target = ScreenOrientation.LANDSCAPE,
            forceFixed = false,
            canWrite = canWrite
        )
        return if (english) {
            when {
                usesOverlay -> if (geometry.foldProfile == DisplayFoldProfile.INNER_UNFOLDED) {
                    "Transparent Overlay (grant WRITE_SETTINGS on inner screen too)"
                } else {
                    "1×1 Transparent Overlay (Force Mode)"
                }
                canWrite && (geometry.isLargeScreen || geometry.foldProfile == DisplayFoldProfile.INNER_UNFOLDED) ->
                    "Large-Screen USER_ROTATION Bridge (bypasses ≥600dp overlay block)"
                geometry.isLargeScreen ->
                    "Large Screen Needs WRITE_SETTINGS (≥600dp blocks global overlay)"
                canWrite ->
                    "System USER_ROTATION (overlay missing, native fallback)"
                else ->
                    "Missing Overlay & Modify System Settings Permissions"
            }
        } else {
            when {
                usesOverlay -> if (geometry.foldProfile == DisplayFoldProfile.INNER_UNFOLDED) {
                    "透明悬浮窗（内屏建议同时授 WRITE_SETTINGS 避免系统忽略）"
                } else {
                    "1×1 透明悬浮窗（强力模式）"
                }
                canWrite && (geometry.isLargeScreen || geometry.foldProfile == DisplayFoldProfile.INNER_UNFOLDED) ->
                    "大屏自动桥接 USER_ROTATION（绕过 ≥600dp 悬浮窗屏蔽）"
                geometry.isLargeScreen ->
                    "大屏需授 WRITE_SETTINGS（≥600dp 系统屏蔽全局悬浮窗方向）"
                canWrite ->
                    "系统 USER_ROTATION（缺少悬浮窗权限，已回退系统通道）"
                else ->
                    "缺少悬浮窗与修改系统设置权限"
            }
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
        val usedCached = cachedWindowContext != null
        val (windowContext, manager) = resolveDisplayWindowManager(forceRebuild = false)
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
            return
        } catch (first: RuntimeException) {
            invalidateWindowContextCacheOnMain()
            var lastAttemptedCtx = windowContext
            if (usedCached) {
                val (rebuiltCtx, rebuiltWm) = resolveDisplayWindowManager(forceRebuild = true)
                lastAttemptedCtx = rebuiltCtx
                try {
                    attach(rebuiltCtx, rebuiltWm)
                    return
                } catch (_: RuntimeException) {
                    invalidateWindowContextCacheOnMain()
                }
            }
            // A failing default WindowManager cannot be its own fallback.
            try {
                if (lastAttemptedCtx === context) throw first
                attach(context, context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            } catch (failure: RuntimeException) {
                lastOverlayStatus = "悬浮窗挂载失败 (${failure.javaClass.simpleName})"
                android.util.Log.w("OverlayRotation", lastOverlayStatus, failure)
            }
        }
    }

    private fun resolveDisplayWindowManager(forceRebuild: Boolean = false): Pair<Context, WindowManager> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val display = displayGeometryReader.defaultDisplay()
            if (display != null) {
                val displayId = display.displayId
                val cachedCtx = cachedWindowContext
                val cachedWm = cachedWindowManager
                if (!forceRebuild && cachedCtx != null && cachedWm != null &&
                    cachedWindowContextDisplayId == displayId
                ) {
                    return cachedCtx to cachedWm
                }
                val winCtx = runCatching {
                    context.createDisplayContext(display).createWindowContext(
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null
                    )
                }.getOrNull()
                val wm = winCtx?.getSystemService(WindowManager::class.java)
                if (winCtx != null && wm != null) {
                    cachedWindowContextDisplayId = displayId
                    cachedWindowContext = winCtx
                    cachedWindowManager = wm
                    return winCtx to wm
                }
                invalidateWindowContextCacheOnMain()
            } else {
                invalidateWindowContextCacheOnMain()
            }
        }
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return context to wm
    }

    private fun invalidateWindowContextCacheOnMain() {
        cachedWindowContextDisplayId = android.view.Display.INVALID_DISPLAY
        cachedWindowContext = null
        cachedWindowManager = null
    }

    private fun resetReassertCooldownOnMain() {
        lastReassertAtMs = 0L
        lastReassertTarget = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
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
