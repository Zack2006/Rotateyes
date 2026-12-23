package dev.rotateyes.rotation

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import dev.rotateyes.core.model.ScreenOrientation

/**
 * Optional force-lock rotation controller backed by a 0x0 transparent, non-focusable,
 * non-touchable TYPE_APPLICATION_OVERLAY view whose [WindowManager.LayoutParams.screenOrientation]
 * overrides even orientation-locked apps.
 *
 * On [yieldToSystem], removes the overlay immediately so Android's native auto-rotate / user's own
 * orientation lock takes full control with zero interference.
 */
class OverlayRotationController(
    private val context: Context
) : RotationController {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var attached = false

    override fun hasPermission(): Boolean = Settings.canDrawOverlays(context)

    override fun attach(initialOrientation: ScreenOrientation) {
        if (!hasPermission()) return
        attached = true
    }

    override fun applyOrientation(orientation: ScreenOrientation) {
        if (!hasPermission()) return
        runOnMain {
            if (overlayView == null) {
                val view = View(context)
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
                    screenOrientation = toActivityOrientation(orientation)
                }
                runCatching {
                    windowManager.addView(view, params)
                    overlayView = view
                    layoutParams = params
                }
            } else {
                applyOrientationInternal(orientation)
            }
        }
    }

    override fun reapplyOrientation(
        actualCurrentOrientation: ScreenOrientation,
        desiredOrientation: ScreenOrientation
    ) {
        if (!hasPermission()) return
        runOnMain {
            val view = overlayView
            val params = layoutParams
            if (view == null || params == null) {
                applyOrientation(desiredOrientation)
                return@runOnMain
            }
            val target = toActivityOrientation(desiredOrientation)
            runCatching {
                params.screenOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                windowManager.updateViewLayout(view, params)
                params.screenOrientation = target
                windowManager.updateViewLayout(view, params)
            }
        }
    }

    override fun yieldToSystem() {
        runOnMain {
            val view = overlayView
            overlayView = null
            layoutParams = null
            if (view != null) {
                runCatching { windowManager.removeViewImmediate(view) }
            }
        }
    }

    override fun release() {
        attached = false
        yieldToSystem()
    }

    private fun applyOrientationInternal(orientation: ScreenOrientation) {
        val view = overlayView ?: return
        val params = layoutParams ?: return
        val target = toActivityOrientation(orientation)
        if (params.screenOrientation != target) {
            params.screenOrientation = target
            runCatching { windowManager.updateViewLayout(view, params) }
        }
    }

    private fun toActivityOrientation(orientation: ScreenOrientation): Int = when (orientation) {
        ScreenOrientation.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        ScreenOrientation.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        ScreenOrientation.REVERSE_PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
        ScreenOrientation.REVERSE_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
