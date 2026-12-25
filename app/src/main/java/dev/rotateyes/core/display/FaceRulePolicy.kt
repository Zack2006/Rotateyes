// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile

/** The service can be ready without enabling global detection. */
internal enum class FaceServiceMode {
    OFF, RULES, GLOBAL;

    fun needsService(windowObserverConnected: Boolean): Boolean =
        this == GLOBAL || (this == RULES && windowObserverConnected)

    /** Per-app face results use the force-fixed controller. Never grant a
     * global start on a rule's behalf or query unused AppOps. */
    inline fun canControl(
        global: () -> Boolean,
        overlay: () -> Boolean,
        write: () -> Boolean
    ): Boolean = when (this) {
        GLOBAL -> global()
        RULES -> overlay() || write()
        OFF -> false
    }

    companion object {
        fun forSettings(settings: AppSettings): FaceServiceMode = when {
            settings.serviceDesiredEnabled -> GLOBAL
            settings.hasFaceRules -> RULES
            else -> OFF
        }
    }
}

/** Immutable snapshot also read off-main by the camera pipeline immediately before capture. */
internal data class ForegroundWindow(
    val pkg: String = "",
    val category: WindowCategory = WindowCategory.NORMAL_APP,
    val confirmed: Boolean = true,
    val manifestOrientation: ManifestOrientationClass = ManifestOrientationClass.FLEXIBLE
) {
    inline fun allowsAutomaticCapture(
        settings: AppSettings,
        profile: DisplayFoldProfile,
        permitted: (FaceServiceMode) -> Boolean = { true }
    ): Boolean {
        val rule = if (pkg.isEmpty() || category != WindowCategory.NORMAL_APP) null
            else settings.perAppRules[pkg]?.ruleFor(profile)
        return when (rule) {
            null, AppRotationRule.DEFAULT -> settings.serviceDesiredEnabled && permitted(FaceServiceMode.GLOBAL)
            AppRotationRule.FOLLOW_ROTATEYES -> confirmed && permitted(FaceServiceMode.RULES)
            else -> false
        }
    }
}
