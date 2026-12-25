// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.ScreenOrientation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityOrientationPolicyTest {

    @Test
    fun isManifestLandscapeOnly_matchesOnlyExplicitLandscapeConstants() {
        val landscapeConstants = setOf(
            ActivityOrientationPolicy.SCREEN_ORIENTATION_LANDSCAPE,          // 0
            ActivityOrientationPolicy.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,   // 6
            ActivityOrientationPolicy.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,  // 8
            ActivityOrientationPolicy.SCREEN_ORIENTATION_USER_LANDSCAPE      // 11
        )
        for (value in -2..14) {
            if (value in landscapeConstants) {
                assertTrue("Expected landscape-only for constant $value", ActivityOrientationPolicy.isManifestLandscapeOnly(value))
            } else {
                assertFalse("Expected NOT landscape-only for constant $value", ActivityOrientationPolicy.isManifestLandscapeOnly(value))
            }
        }
        assertFalse(ActivityOrientationPolicy.isManifestLandscapeOnly(ActivityOrientationPolicy.ACTIVITY_LOOKUP_MISS))
    }

    @Test
    fun shouldUseLandscapeCoarseMotion_requiresAllFourSafetyGuards() {
        fun evaluate(
            manifestLandscapeOnly: Boolean = true,
            foregroundRule: AppRotationRule = AppRotationRule.DEFAULT,
            windowCategory: WindowCategory = WindowCategory.NORMAL_APP,
            outerRotationEngine: OuterRotationEngine = OuterRotationEngine.SYSTEM_COHERENT,
            foldProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB,
            isLargeScreen: Boolean = false,
            liveDisplayOrientation: ScreenOrientation = ScreenOrientation.LANDSCAPE,
            isNaturalLandscape: Boolean = false
        ): Boolean = ActivityOrientationPolicy.shouldUseLandscapeCoarseMotion(
            manifestLandscapeOnly = manifestLandscapeOnly,
            foregroundRule = foregroundRule,
            windowCategory = windowCategory,
            outerRotationEngine = outerRotationEngine,
            foldProfile = foldProfile,
            isLargeScreen = isLargeScreen,
            liveDisplayOrientation = liveDisplayOrientation,
            isNaturalLandscape = isNaturalLandscape
        )

        // All 4 guards satisfied on 90° and 270° landscape
        assertTrue(evaluate(liveDisplayOrientation = ScreenOrientation.LANDSCAPE))
        assertTrue(evaluate(liveDisplayOrientation = ScreenOrientation.REVERSE_LANDSCAPE))

        // Guard 1: custom per-app rule, non-normal window, or OVERLAY_APP_ONLY engine disables coarse mode
        assertFalse(evaluate(foregroundRule = AppRotationRule.FOLLOW_ROTATEYES))
        assertFalse(evaluate(foregroundRule = AppRotationRule.SYSTEM_AUTO_ROTATE))
        assertFalse(evaluate(foregroundRule = AppRotationRule.SYSTEM_NATIVE))
        assertFalse(evaluate(foregroundRule = AppRotationRule.FORCE_LANDSCAPE_LEFT))
        assertFalse(evaluate(windowCategory = WindowCategory.HOME_DESKTOP))
        assertFalse(evaluate(windowCategory = WindowCategory.RECENTS_OVERVIEW))
        assertFalse(evaluate(windowCategory = WindowCategory.IGNORE))
        assertFalse(evaluate(outerRotationEngine = OuterRotationEngine.OVERLAY_APP_ONLY))

        // Guard 2: unfolded inner screen, large screen (>=600dp), or landscape-natural screen disables coarse mode
        assertFalse(evaluate(foldProfile = DisplayFoldProfile.INNER_UNFOLDED))
        assertFalse(evaluate(isLargeScreen = true))
        assertFalse(evaluate(isNaturalLandscape = true))

        // Guard 3: portrait/unspecified/unknown manifest orientation (e.g. video apps) disables coarse mode
        assertFalse(evaluate(manifestLandscapeOnly = false))

        // Guard 4: live portrait / reverse-portrait display immediately exits coarse mode
        assertFalse(evaluate(liveDisplayOrientation = ScreenOrientation.PORTRAIT))
        assertFalse(evaluate(liveDisplayOrientation = ScreenOrientation.REVERSE_PORTRAIT))
    }
}
