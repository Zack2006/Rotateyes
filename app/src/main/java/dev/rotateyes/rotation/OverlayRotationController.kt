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
 * 2. **Zero-Flash Overlap Handoff (Launcher/Recents <-> App)**:
 *    - On [suspendForLauncher], engages `USER_ROTATION = 0 / AUTO = 0` FIRST before removing the
 *      overlay so Android's gyroscope never sneaks in a landscape frame on Home or during the
 *      first frame of launching an app from Home/Recents.
 *    - On [applyOrientation] returning from [suspendForLauncher] to small-screen overlay mode,
 *      attaches the overlay FIRST and only yields [systemSettingsFallback] after a brief 200ms
 *      overlap window once WindowManager has firmly committed the overlay orientation.
 * 3. **Natural-Landscape Mapping & Display-Bound WindowContext**:
 *    Uses [DisplayGeometry.toActivityOrientation] and API 30+ `createWindowContext(defaultDisplay, ...)`.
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
    private var usingLargeScreenBridge = false
    private var attached = false
    private var pendingBridgeRelease: Runnable? = null

    override fun hasPermission(): Boolean = Settings.canDrawOverlays(context)

    override fun attach(initialOrientation: ScreenOrientation) {
        if (!hasPermission()) return
        attached = true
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
        if (shouldBridgeToSystemSettings(geometry)) {
            return !usingLargeScreenBridge || systemSettingsFallback.needsReassert(desiredOrientation)
        }
        if (!hasPermission()) return false
        val expectedActivityOrient = geometry.toActivityOrientation(desiredOrientation)
        return overlayView == null || layoutParams?.screenOrientation != expectedActivityOrient
    }

    override fun applyOrientation(orientation: ScreenOrientation) {
        cancelPendingBridgeRelease()
        val geometry = displayGeometryReader.read()
        if (shouldBridgeToSystemSettings(geometry)) {
            // Engage USER_ROTATION FIRST, then remove overlay so there is 0 unprotected gap
            usingLargeScreenBridge = true
            systemSettingsFallback.applyOrientation(orientation)
            removeOverlayOnly()
            return
        }

        if (!hasPermission()) {
            if (usingLargeScreenBridge) {
                usingLargeScreenBridge = false
                systemSettingsFallback.yieldToSystem()
            }
            return
        }

        val hadBridge = usingLargeScreenBridge
        val targetActivityOrient = geometry.toActivityOrientation(orientation)
        runOnMain {
            val view = overlayView
            val params = layoutParams
            val wm = activeWindowManager
            if (view == null || params == null || wm == null) {
                attachOverlayOnMain(targetActivityOrient)
            } else if (params.screenOrientation != targetActivityOrient) {
                params.screenOrientation = targetActivityOrient
                runCatching { wm.updateViewLayout(view, params) }
                    .onFailure {
                        removeOverlayOnMain()
                        attachOverlayOnMain(targetActivityOrient)
                    }
            }

            // ZERO-FLASH HANDOFF: If coming out of LauncherNaturalLock or large-screen bridge where
            // SystemSettings held ACCELEROMETER_ROTATION=0, ONLY yield SystemSettings AFTER the
            // overlay is attached & settled (200ms overlap) so Android's gyroscope cannot flash
            // a launching App to landscape during the handoff!
            if (hadBridge) {
                val releaseTask = Runnable {
                    pendingBridgeRelease = null
                    if (usingLargeScreenBridge && overlayView != null) {
                        usingLargeScreenBridge = false
                        systemSettingsFallback.yieldToSystem()
                    }
                }
                pendingBridgeRelease = releaseTask
                mainHandler.postDelayed(releaseTask, BRIDGE_OVERLAP_RELEASE_MS)
            }
        }
    }

    override fun reapplyOrientation(
        actualCurrentOrientation: ScreenOrientation,
        desiredOrientation: ScreenOrientation
    ) {
        cancelPendingBridgeRelease()
        val geometry = displayGeometryReader.read()
        if (shouldBridgeToSystemSettings(geometry)) {
            usingLargeScreenBridge = true
            systemSettingsFallback.reapplyOrientation(actualCurrentOrientation, desiredOrientation)
            removeOverlayOnly()
            return
        }

        if (!hasPermission()) return
        val targetActivityOrient = geometry.toActivityOrientation(desiredOrientation)
        runOnMain {
            val view = overlayView
            val params = layoutParams
            val wm = activeWindowManager
            if (view == null || params == null || wm == null) {
                attachOverlayOnMain(targetActivityOrient)
                return@runOnMain
            }
            runCatching {
                params.screenOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                wm.updateViewLayout(view, params)
                params.screenOrientation = targetActivityOrient
                wm.updateViewLayout(view, params)
            }.onFailure {
                removeOverlayOnMain()
                attachOverlayOnMain(targetActivityOrient)
            }
        }
    }

    override fun suspendForLauncher(lockNatural: Boolean) {
        cancelPendingBridgeRelease()
        if (!lockNatural) {
            removeOverlayOnly()
            if (usingLargeScreenBridge) {
                usingLargeScreenBridge = false
                systemSettingsFallback.yieldToSystem()
            }
            return
        }

        val geometry = displayGeometryReader.read()
        if (shouldBridgeToSystemSettings(geometry)) {
            // Unfolded large screen: lock natural 0° via USER_ROTATION FIRST, then remove overlay
            usingLargeScreenBridge = true
            systemSettingsFallback.suspendForLauncher(lockNatural = true)
            removeOverlayOnly()
            return
        }

        if (hasPermission()) {
            // Outer / slab screen: switch the 0x0 overlay DIRECTLY to natural 0° Portrait!
            // 1) Immediately overrides any Landscape lock on Home/Recents in 1 frame (~16ms),
            // 2) Works even without WRITE_SETTINGS permission,
            // 3) Zero ACCELEROMETER_ROTATION 1->0->1 flapping,
            // 4) Zero-flash launch when opening a Portrait app from Home/Recents while side-lying!
            val hadBridge = usingLargeScreenBridge
            val naturalActivityOrient = geometry.toActivityOrientation(ScreenOrientation.PORTRAIT)
            runOnMain {
                val view = overlayView
                val params = layoutParams
                val wm = activeWindowManager
                if (view == null || params == null || wm == null) {
                    attachOverlayOnMain(naturalActivityOrient)
                } else if (params.screenOrientation != naturalActivityOrient) {
                    params.screenOrientation = naturalActivityOrient
                    runCatching { wm.updateViewLayout(view, params) }
                        .onFailure {
                            removeOverlayOnMain()
                            attachOverlayOnMain(naturalActivityOrient)
                        }
                }
                if (hadBridge) {
                    val releaseTask = Runnable {
                        pendingBridgeRelease = null
                        if (usingLargeScreenBridge && overlayView != null) {
                            usingLargeScreenBridge = false
                            systemSettingsFallback.yieldToSystem()
                        }
                    }
                    pendingBridgeRelease = releaseTask
                    mainHandler.postDelayed(releaseTask, BRIDGE_OVERLAP_RELEASE_MS)
                }
            }
        } else if (systemSettingsFallback.hasPermission()) {
            usingLargeScreenBridge = true
            systemSettingsFallback.suspendForLauncher(lockNatural = true)
            removeOverlayOnly()
        } else {
            removeOverlayOnly()
        }
    }

    override fun forceSystemAutoRotate() {
        cancelPendingBridgeRelease()
        removeOverlayOnly()
        if (systemSettingsFallback.hasPermission()) {
            usingLargeScreenBridge = true
            systemSettingsFallback.forceSystemAutoRotate()
        } else if (hasPermission()) {
            runOnMain {
                attachOverlayOnMain(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR)
            }
        }
    }

    override fun onFoldProfileChanged(newProfile: DisplayFoldProfile) {
        cancelPendingBridgeRelease()
        removeOverlayOnly()
        usingLargeScreenBridge = false
        systemSettingsFallback.onFoldProfileChanged(newProfile)
    }

    override fun yieldToSystem() {
        cancelPendingBridgeRelease()
        removeOverlayOnly()
        if (usingLargeScreenBridge) {
            usingLargeScreenBridge = false
            systemSettingsFallback.yieldToSystem()
        }
    }

    override fun release() {
        cancelPendingBridgeRelease()
        attached = false
        removeOverlayOnly()
        usingLargeScreenBridge = false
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
                "0×0 透明悬浮窗（强力模式）"
        }
    }

    private fun attachOverlayOnMain(targetActivityOrientation: Int) {
        val (winCtx, wm) = resolveDisplayWindowManager()
        val view = View(winCtx)
        val params = WindowManager.LayoutParams(
            0,
            0,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSPARENT
        ).apply {
            screenOrientation = targetActivityOrientation
        }
        runCatching {
            wm.addView(view, params)
            activeWindowContext = winCtx
            activeWindowManager = wm
            overlayView = view
            layoutParams = params
        }
    }

    private fun resolveDisplayWindowManager(): Pair<Context, WindowManager> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val display = displayGeometryReader.defaultDisplay()
            if (display != null) {
                val winCtx = runCatching {
                    context.createWindowContext(
                        display,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        null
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

    private fun cancelPendingBridgeRelease() {
        pendingBridgeRelease?.let { mainHandler.removeCallbacks(it) }
        pendingBridgeRelease = null
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val BRIDGE_OVERLAP_RELEASE_MS = 200L
    }
}
