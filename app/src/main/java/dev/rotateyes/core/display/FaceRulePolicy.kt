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
    fun allowsAutomaticCapture(settings: AppSettings, profile: DisplayFoldProfile): Boolean {
        if (pkg.isEmpty() || category != WindowCategory.NORMAL_APP) return settings.serviceDesiredEnabled
        return when (settings.perAppRules[pkg]?.ruleFor(profile) ?: AppRotationRule.DEFAULT) {
            AppRotationRule.DEFAULT -> settings.serviceDesiredEnabled
            AppRotationRule.FOLLOW_ROTATEYES -> confirmed
            else -> false
        }
    }
}
