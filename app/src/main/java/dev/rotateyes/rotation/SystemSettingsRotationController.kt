package dev.rotateyes.rotation

import android.content.Context
import android.provider.Settings
import dev.rotateyes.core.model.ScreenOrientation

/**
 * Default gentle rotation controller using [Settings.System.USER_ROTATION] with
 * [Settings.System.ACCELEROMETER_ROTATION] = 0.
 *
 * Advantages:
 * - Respects fullscreen video players (Bilibili, YouTube) and landscape games.
 * - Does not require SYSTEM_ALERT_WINDOW overlay permission.
 * - Cleanly restores the user's original auto-rotate & user-rotation settings on release().
 */
class SystemSettingsRotationController(
    private val context: Context
) : RotationController {

    private var savedAutoRotate: Int? = null
    private var savedUserRotation: Int? = null
    private var attached = false

    override fun hasPermission(): Boolean = Settings.System.canWrite(context)

    override fun attach(initialOrientation: ScreenOrientation) {
        if (!hasPermission()) return
        val resolver = context.contentResolver
        if (!attached) {
            savedAutoRotate = runCatching {
                Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION)
            }.getOrNull()
            savedUserRotation = runCatching {
                Settings.System.getInt(resolver, Settings.System.USER_ROTATION)
            }.getOrNull()
            attached = true
        }
        applyOrientation(initialOrientation)
    }

    override fun applyOrientation(orientation: ScreenOrientation) {
        if (!hasPermission()) return
        val resolver = context.contentResolver
        runCatching {
            Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0)
            Settings.System.putInt(resolver, Settings.System.USER_ROTATION, orientation.surfaceRotation)
        }
    }

    override fun release() {
        if (!attached) return
        attached = false
        if (!hasPermission()) return
        val resolver = context.contentResolver
        runCatching {
            savedUserRotation?.let {
                Settings.System.putInt(resolver, Settings.System.USER_ROTATION, it)
            }
            savedAutoRotate?.let {
                Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, it)
            }
        }
        savedAutoRotate = null
        savedUserRotation = null
    }
}
