// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.ScreenOrientation

/**
 * Coarse manifest orientation declaration class for an Android Activity's
 * [android.content.pm.ActivityInfo.screenOrientation].
 */
enum class ManifestOrientationClass {
    /** Explicitly locked to landscape variants (0 / 6 / 8 / 11). */
    LANDSCAPE_ONLY,

    /** Explicitly locked to portrait variants (1 / 7 / 9 / 12). */
    PORTRAIT_ONLY,

    /** Unspecified, sensor-driven, user-driven, behind, locked, or lookup miss. */
    FLEXIBLE
}

/**
 * Pure-Kotlin policy classifying Activity manifest orientation declarations and gating
 * outer/slab phone scene optimizations without requiring any extra Android permissions.
 */
object ActivityOrientationPolicy {
    // Values match android.content.pm.ActivityInfo.SCREEN_ORIENTATION_* verbatim (100% JVM-testable).
    const val SCREEN_ORIENTATION_LANDSCAPE = 0
    const val SCREEN_ORIENTATION_PORTRAIT = 1
    const val SCREEN_ORIENTATION_SENSOR_LANDSCAPE = 6
    const val SCREEN_ORIENTATION_SENSOR_PORTRAIT = 7
    const val SCREEN_ORIENTATION_REVERSE_LANDSCAPE = 8
    const val SCREEN_ORIENTATION_REVERSE_PORTRAIT = 9
    const val SCREEN_ORIENTATION_USER_LANDSCAPE = 11
    const val SCREEN_ORIENTATION_USER_PORTRAIT = 12

    /** Sentinel returned when a window class is not a declared Activity (e.g. Dialog / View). */
    const val ACTIVITY_LOOKUP_MISS = Int.MIN_VALUE

    /** Coarse motion thresholds for manifest landscape-only apps (requires near-180° flip). */
    const val LANDSCAPE_COARSE_EPISODE_START_DEG = 35f
    const val LANDSCAPE_COARSE_SHIFT_DEG = 95f
    const val LANDSCAPE_COARSE_PEAK_DEG = 110f

    fun classifyManifestOrientation(activityScreenOrientation: Int): ManifestOrientationClass =
        when (activityScreenOrientation) {
            SCREEN_ORIENTATION_LANDSCAPE,
            SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
            SCREEN_ORIENTATION_USER_LANDSCAPE -> ManifestOrientationClass.LANDSCAPE_ONLY

            SCREEN_ORIENTATION_PORTRAIT,
            SCREEN_ORIENTATION_SENSOR_PORTRAIT,
            SCREEN_ORIENTATION_REVERSE_PORTRAIT,
            SCREEN_ORIENTATION_USER_PORTRAIT -> ManifestOrientationClass.PORTRAIT_ONLY

            else -> ManifestOrientationClass.FLEXIBLE
        }

    fun isManifestLandscapeOnly(activityScreenOrientation: Int): Boolean =
        classifyManifestOrientation(activityScreenOrientation) == ManifestOrientationClass.LANDSCAPE_ONLY

    fun isManifestPortraitOnly(activityScreenOrientation: Int): Boolean =
        classifyManifestOrientation(activityScreenOrientation) == ManifestOrientationClass.PORTRAIT_ONLY

    /**
     * All 4 safety guards MUST hold simultaneously before activating landscape coarse mode:
     * 1. Foreground window is a regular app with NO custom per-app rule (`DEFAULT`) AND global
     *    outer engine is `SYSTEM_COHERENT`.
     * 2. Active screen is an outer cover screen or slab phone (`OUTER_OR_SLAB && !isLargeScreen && !isNaturalLandscape`).
     * 3. Active Activity explicitly declares a landscape-only `screenOrientation` in its manifest.
     * 4. Live `Display.rotation` is currently Landscape (`90°` or `270°`).
     */
    fun shouldUseLandscapeCoarseMotion(
        manifestLandscapeOnly: Boolean,
        foregroundRule: AppRotationRule,
        windowCategory: WindowCategory,
        outerRotationEngine: OuterRotationEngine,
        foldProfile: DisplayFoldProfile,
        isLargeScreen: Boolean,
        liveDisplayOrientation: ScreenOrientation,
        isNaturalLandscape: Boolean = false
    ): Boolean {
        if (!manifestLandscapeOnly) return false
        if (windowCategory != WindowCategory.NORMAL_APP) return false
        if (foregroundRule != AppRotationRule.DEFAULT) return false
        if (outerRotationEngine != OuterRotationEngine.SYSTEM_COHERENT) return false
        if (foldProfile != DisplayFoldProfile.OUTER_OR_SLAB || isLargeScreen || isNaturalLandscape) return false
        return liveDisplayOrientation == ScreenOrientation.LANDSCAPE ||
            liveDisplayOrientation == ScreenOrientation.REVERSE_LANDSCAPE
    }

    /**
     * Safety guard for portrait-declared apps (e.g. messaging feeds, portrait video feeds) on
     * outer/slab phones: exits immediately if the live display rotates to landscape (e.g.
     * fullscreen video or in-app landscape gallery), on unfolded inner screens, or on custom rules.
     */
    fun shouldUsePortraitSameBucketFilter(
        manifestOrientation: ManifestOrientationClass,
        foregroundRule: AppRotationRule,
        windowCategory: WindowCategory,
        outerRotationEngine: OuterRotationEngine,
        foldProfile: DisplayFoldProfile,
        isLargeScreen: Boolean,
        liveDisplayOrientation: ScreenOrientation,
        isNaturalLandscape: Boolean = false
    ): Boolean {
        if (manifestOrientation != ManifestOrientationClass.PORTRAIT_ONLY) return false
        if (windowCategory != WindowCategory.NORMAL_APP) return false
        if (foregroundRule != AppRotationRule.DEFAULT) return false
        if (outerRotationEngine != OuterRotationEngine.SYSTEM_COHERENT) return false
        if (foldProfile != DisplayFoldProfile.OUTER_OR_SLAB || isLargeScreen || isNaturalLandscape) return false
        return liveDisplayOrientation == ScreenOrientation.PORTRAIT
    }
}
