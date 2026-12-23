package dev.rotateyes.rotation

import dev.rotateyes.core.model.ScreenOrientation

interface RotationController {
    fun hasPermission(): Boolean
    fun attach(initialOrientation: ScreenOrientation)
    fun applyOrientation(orientation: ScreenOrientation)
    fun release()
}
