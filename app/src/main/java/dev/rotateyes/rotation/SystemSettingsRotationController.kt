package dev.rotateyes.rotation

import android.content.Context
import android.provider.Settings
import dev.rotateyes.core.model.ScreenOrientation

/**
 * Default gentle rotation controller using [Settings.System.USER_ROTATION] with
 * [Settings.System.ACCELEROMETER_ROTATION] = 0 ONLY while actively asserting a face-verified orientation.
 *
 * Non-interference guarantee:
 * - On [attach], stays hands-off until a visual decision actively takes control.
 * - Right before transitioning into active control, snapshots the user's LIVE system
 *   [Settings.System.ACCELEROMETER_ROTATION] preference (auto-rotate ON or locked OFF).
 * - On [yieldToSystem] (e.g. dark bedroom / low confidence), immediately restores the user's
 *   exact system auto-rotate setting so Android's gyroscope or user's own lock takes over untouched.
 */
class SystemSettingsRotationController(
    private val context: Context
) : RotationController {

    private var savedAutoRotate: Int? = null
    private var savedUserRotation: Int? = null
    private var attached = false
    private var controlling = false

    override fun hasPermission(): Boolean = Settings.System.canWrite(context)

    override fun attach(initialOrientation: ScreenOrientation) {
        if (!hasPermission()) return
        attached = true
    }

    override fun applyOrientation(orientation: ScreenOrientation) {
        if (!hasPermission()) return
        val resolver = context.contentResolver
        if (!controlling) {
            savedAutoRotate = runCatching {
                Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION)
            }.getOrNull()
            savedUserRotation = runCatching {
                Settings.System.getInt(resolver, Settings.System.USER_ROTATION)
            }.getOrNull()
            controlling = true
        }
        runCatching {
            Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0)
            Settings.System.putInt(resolver, Settings.System.USER_ROTATION, orientation.surfaceRotation)
        }
    }

    override fun reapplyOrientation(
        actualCurrentOrientation: ScreenOrientation,
        desiredOrientation: ScreenOrientation
    ) {
        if (!hasPermission()) return
        val resolver = context.contentResolver
        if (!controlling) {
            applyOrientation(desiredOrientation)
            return
        }
        runCatching {
            Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0)
            val storedRot = runCatching {
                Settings.System.getInt(resolver, Settings.System.USER_ROTATION)
            }.getOrNull()
            // AOSP SettingsProvider skips ContentObserver notification when old == new.
            // If USER_ROTATION already equals desired while display is stuck at actualCurrentOrientation
            // (e.g. launcher blocked it), briefly write actualCurrentOrientation (0 visual flicker since
            // display is already there) then write desiredOrientation to force WindowManager re-evaluation.
            if (storedRot == desiredOrientation.surfaceRotation && actualCurrentOrientation != desiredOrientation) {
                Settings.System.putInt(resolver, Settings.System.USER_ROTATION, actualCurrentOrientation.surfaceRotation)
            }
            Settings.System.putInt(resolver, Settings.System.USER_ROTATION, desiredOrientation.surfaceRotation)
        }
    }

    override fun yieldToSystem() {
        if (!controlling) return
        controlling = false
        if (!hasPermission()) {
            savedAutoRotate = null
            savedUserRotation = null
            return
        }
        val resolver = context.contentResolver
        runCatching {
            savedAutoRotate?.let {
                Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, it)
            }
        }
        savedAutoRotate = null
        savedUserRotation = null
    }

    override fun release() {
        if (!attached && !controlling) return
        val wasControlling = controlling
        val origAuto = savedAutoRotate
        val origRot = savedUserRotation
        attached = false
        controlling = false
        savedAutoRotate = null
        savedUserRotation = null
        if (!wasControlling || !hasPermission()) return
        val resolver = context.contentResolver
        runCatching {
            origRot?.let {
                Settings.System.putInt(resolver, Settings.System.USER_ROTATION, it)
            }
            origAuto?.let {
                Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, it)
            }
        }
    }
}
