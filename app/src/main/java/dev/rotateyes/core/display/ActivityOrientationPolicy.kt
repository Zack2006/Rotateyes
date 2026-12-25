// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.ScreenOrientation

/**
 * Pure-Kotlin policy deciding when a foreground Activity on an outer/slab phone is strictly
 * manifest landscape-only so Rotateyes can automatically enter coarse 180°-flip motion mode:
 *
 * - Small handheld grip jitters (20°–60°) and tilts toward portrait while playing landscape games
 *   never trigger pointless camera probes (zero green-dot flashes, zero frame drops, lower power).
 * - Full 180° landscape flips (`90° <-> 270°`) still trigger immediately.
 * - "把手机顶一下" Pitch-Nudge stays 100% responsive anytime.
 * - Video apps (`PORTRAIT` / `UNSPECIFIED`), unfolded inner screens / tablets, custom per-app
 *   rules, and `OVERLAY_APP_ONLY` mode stay 100% unaffected.
 */
object ActivityOrientationPolicy {
    // Values match android.content.pm.ActivityInfo.SCREEN_ORIENTATION_* verbatim so this stays 100% JVM-testable.
    const val SCREEN_ORIENTATION_LANDSCAPE = 0
    const val SCREEN_ORIENTATION_SENSOR_LANDSCAPE = 6
    const val SCREEN_ORIENTATION_REVERSE_LANDSCAPE = 8
    const val SCREEN_ORIENTATION_USER_LANDSCAPE = 11

    /** Sentinel returned when a window class is not a declared Activity (e.g. Dialog / View). */
    const val ACTIVITY_LOOKUP_MISS = Int.MIN_VALUE

    /** Coarse motion thresholds for manifest landscape-only apps (requires near-180° flip). */
    const val LANDSCAPE_COARSE_EPISODE_START_DEG = 35f
    const val LANDSCAPE_COARSE_SHIFT_DEG = 95f
    const val LANDSCAPE_COARSE_PEAK_DEG = 110f

    fun isManifestLandscapeOnly(activityScreenOrientation: Int): Boolean =
        when (activityScreenOrientation) {
            SCREEN_ORIENTATION_LANDSCAPE,
            SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
            SCREEN_ORIENTATION_USER_LANDSCAPE -> true
            else -> false
        }

    /**
     * All 4 safety guards MUST hold simultaneously before activating coarse motion mode:
     * 1. Foreground window is a regular app with NO custom per-app rule (`DEFAULT`) AND global
     *    outer engine is `SYSTEM_COHERENT` (never weakens explicit `FOLLOW_ROTATEYES` or overlay mode).
     * 2. Active screen is an outer cover screen or slab phone (`OUTER_OR_SLAB && !isLargeScreen && !isNaturalLandscape`),
     *    never an unfolded inner screen or tablet (where Android may ignore manifest orientation locks).
     * 3. Active Activity explicitly declares a landscape-only `screenOrientation` in its manifest.
     * 4. Live `Display.rotation` is currently Landscape (`90°` or `270°`) — if a game dynamically
     *    switches to portrait (`0°`), coarse mode exits immediately.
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
}
