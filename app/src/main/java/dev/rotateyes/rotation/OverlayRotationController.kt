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
 */
class OverlayRotationController(
    private val context: Context
) : RotationController {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    override fun hasPermission(): Boolean = Settings.canDrawOverlays(context)

    override fun attach(initialOrientation: ScreenOrientation) {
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
                    screenOrientation = toActivityOrientation(initialOrientation)
                }
                runCatching {
                    windowManager.addView(view, params)
                    overlayView = view
                    layoutParams = params
                }
            } else {
                applyOrientationInternal(initialOrientation)
            }
        }
    }

    override fun applyOrientation(orientation: ScreenOrientation) {
        if (!hasPermission()) return
        runOnMain {
            if (overlayView == null) {
                attach(orientation)
            } else {
                applyOrientationInternal(orientation)
            }
        }
    }

    override fun release() {
        runOnMain {
            val view = overlayView
            overlayView = null
            layoutParams = null
            if (view != null) {
                runCatching { windowManager.removeViewImmediate(view) }
            }
        }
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
