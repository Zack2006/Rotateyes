// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.ScreenOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayGeometryTest {

    @Test
    fun xiaomi18Fold_outerCoverScreen_classifiedAsOuterPortraitNatural() {
        // Xiaomi 18 Fold 5.38" outer screen: 1168x1712 @ 440dpi (density 2.75)
        val geoDefaultDpi = DisplayGeometry.fromMetrics(1168, 1712, 2.75f, surfaceRotation = 0)
        assertEquals(DisplayFoldProfile.OUTER_OR_SLAB, geoDefaultDpi.foldProfile)
        assertFalse(geoDefaultDpi.isNaturalLandscape)
        assertFalse(geoDefaultDpi.isLargeScreen)
        assertFalse(geoDefaultDpi.shouldAllowRotation180(false))

        // Even under smaller user display scaling (e.g. 380dpi -> density 2.375, sw ~491dp, aspect 1.466)
        val geoCustomDpi = DisplayGeometry.fromMetrics(1168, 1712, 2.375f, surfaceRotation = 0)
        assertEquals(DisplayFoldProfile.OUTER_OR_SLAB, geoCustomDpi.foldProfile)
        assertFalse(geoCustomDpi.isLargeScreen)
    }

    @Test
    fun xiaomi18Fold_unfoldedInnerScreen_landscapeNaturalAndLargeScreenAcrossRotations() {
        // Xiaomi 18 Fold 7.58" unfolded inner screen: 2364x1672 @ 440dpi (860x608dp)
        val atRot0 = DisplayGeometry.fromMetrics(2364, 1672, 2.75f, surfaceRotation = 0)
        assertEquals(DisplayFoldProfile.INNER_UNFOLDED, atRot0.foldProfile)
        assertTrue(atRot0.isNaturalLandscape)
        assertTrue(atRot0.isLargeScreen)
        assertTrue("Landscape-natural unfolded inner screen must permit ROTATION_180 (reverse landscape)", atRot0.shouldAllowRotation180(false))

        // When rotated 90° CCW (vertical 1672x2364), natural geometry must STILL resolve to 2364x1672 landscape-natural!
        val atRot90 = DisplayGeometry.fromMetrics(1672, 2364, 2.75f, surfaceRotation = 1)
        assertEquals(2364, atRot90.naturalWidthPx)
        assertEquals(1672, atRot90.naturalHeightPx)
        assertTrue(atRot90.isNaturalLandscape)
        assertTrue(atRot90.isLargeScreen)
        assertEquals(DisplayFoldProfile.INNER_UNFOLDED, atRot90.foldProfile)

        // Exact AOSP DisplayRotation mapping for landscape-natural display
        assertEquals(DisplayGeometry.ACTIVITY_ORIENTATION_LANDSCAPE, atRot0.toActivityOrientation(ScreenOrientation.PORTRAIT))
        assertEquals(DisplayGeometry.ACTIVITY_ORIENTATION_REVERSE_PORTRAIT, atRot0.toActivityOrientation(ScreenOrientation.LANDSCAPE))
        assertEquals(DisplayGeometry.ACTIVITY_ORIENTATION_REVERSE_LANDSCAPE, atRot0.toActivityOrientation(ScreenOrientation.REVERSE_PORTRAIT))
        assertEquals(DisplayGeometry.ACTIVITY_ORIENTATION_PORTRAIT, atRot0.toActivityOrientation(ScreenOrientation.REVERSE_LANDSCAPE))
    }

    @Test
    fun portraitNaturalDisplay_activityOrientationMappingMatchesStandardAosp() {
        val phone = DisplayGeometry.fromMetrics(1080, 2400, 2.75f, surfaceRotation = 0)
        assertFalse(phone.isNaturalLandscape)
        assertEquals(DisplayGeometry.ACTIVITY_ORIENTATION_PORTRAIT, phone.toActivityOrientation(ScreenOrientation.PORTRAIT))
        assertEquals(DisplayGeometry.ACTIVITY_ORIENTATION_LANDSCAPE, phone.toActivityOrientation(ScreenOrientation.LANDSCAPE))
        assertEquals(DisplayGeometry.ACTIVITY_ORIENTATION_REVERSE_PORTRAIT, phone.toActivityOrientation(ScreenOrientation.REVERSE_PORTRAIT))
        assertEquals(DisplayGeometry.ACTIVITY_ORIENTATION_REVERSE_LANDSCAPE, phone.toActivityOrientation(ScreenOrientation.REVERSE_LANDSCAPE))
    }

    @Test
    fun classifyWindow_hyperOsDistinguishesHomeDesktopVsRecentsOverviewImeSystemUiAndApps() {
        val homes = setOf("com.miui.home", "com.google.android.apps.nexuslauncher")
        assertEquals(
            WindowCategory.HOME_DESKTOP,
            LauncherGuardPolicy.classifyWindow("com.miui.home", "com.miui.home.launcher.Launcher", homes)
        )
        assertEquals(
            WindowCategory.RECENTS_OVERVIEW,
            LauncherGuardPolicy.classifyWindow("com.miui.home", "com.miui.home.recents.views.RecentsView", homes)
        )
        assertEquals(
            WindowCategory.RECENTS_OVERVIEW,
            LauncherGuardPolicy.classifyWindow("com.android.systemui", "com.android.systemui.recents.RecentsActivity", homes)
        )
        assertEquals(
            WindowCategory.IGNORE,
            LauncherGuardPolicy.classifyWindow("com.android.systemui", "com.android.systemui.shade.NotificationShadeWindowView", homes)
        )
        assertEquals(
            WindowCategory.IGNORE,
            LauncherGuardPolicy.classifyWindow("com.sohu.inputmethod.sogou", "android.inputmethodservice.SoftInputWindow", homes)
        )
        assertEquals(
            WindowCategory.NORMAL_APP,
            LauncherGuardPolicy.classifyWindow("com.tencent.mm", "com.tencent.mm.ui.LauncherUI", homes)
        )
    }

    @Test
    fun resolveForegroundOverride_separatesInnerVsOuterAndDesktopVsRecents() {
        // 1. Unfolded inner screen: ALLOW_ROTATE permits free rotation on both Desktop and Recents
        assertEquals(
            EffectiveForegroundOverride.None,
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.DEFAULT,
                windowCategory = WindowCategory.HOME_DESKTOP,
                outerPolicy = OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS,
                innerPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
                foldProfile = DisplayFoldProfile.INNER_UNFOLDED
            )
        )
        assertEquals(
            EffectiveForegroundOverride.None,
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.DEFAULT,
                windowCategory = WindowCategory.RECENTS_OVERVIEW,
                outerPolicy = OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS,
                innerPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
                foldProfile = DisplayFoldProfile.INNER_UNFOLDED
            )
        )
        // Unfolded inner screen: LOCK_NATURAL locks both Desktop and Recents
        assertEquals(
            EffectiveForegroundOverride.LauncherNaturalLock,
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.DEFAULT,
                windowCategory = WindowCategory.HOME_DESKTOP,
                outerPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
                innerPolicy = InnerLauncherPolicy.LOCK_NATURAL,
                foldProfile = DisplayFoldProfile.INNER_UNFOLDED
            )
        )

        // 2. Outer screen COHERENT_NATIVE -> withdraws overlay only on both Desktop and Recents
        assertEquals(
            EffectiveForegroundOverride.LauncherWithdrawOverlayOnly,
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.DEFAULT,
                windowCategory = WindowCategory.HOME_DESKTOP,
                outerPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
                innerPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
                foldProfile = DisplayFoldProfile.OUTER_OR_SLAB
            )
        )
        assertEquals(
            EffectiveForegroundOverride.LauncherWithdrawOverlayOnly,
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.DEFAULT,
                windowCategory = WindowCategory.RECENTS_OVERVIEW,
                outerPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
                innerPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
                foldProfile = DisplayFoldProfile.OUTER_OR_SLAB
            )
        )

        // 3. Outer screen LOCK_DESKTOP_ONLY -> locks Desktop 0° while keeping Recents coherent!
        assertEquals(
            EffectiveForegroundOverride.LauncherNaturalLock,
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.DEFAULT,
                windowCategory = WindowCategory.HOME_DESKTOP,
                outerPolicy = OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY,
                innerPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
                foldProfile = DisplayFoldProfile.OUTER_OR_SLAB
            )
        )
        assertEquals(
            EffectiveForegroundOverride.LauncherWithdrawOverlayOnly,
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.DEFAULT,
                windowCategory = WindowCategory.RECENTS_OVERVIEW,
                outerPolicy = OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY,
                innerPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
                foldProfile = DisplayFoldProfile.OUTER_OR_SLAB
            )
        )

        // 4. Outer screen LOCK_DESKTOP_AND_RECENTS -> locks both Desktop and Recents
        assertEquals(
            EffectiveForegroundOverride.LauncherNaturalLock,
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.DEFAULT,
                windowCategory = WindowCategory.RECENTS_OVERVIEW,
                outerPolicy = OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS,
                innerPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
                foldProfile = DisplayFoldProfile.OUTER_OR_SLAB
            )
        )

        // 5. Explicit per-app rule always overrides default launcher policy
        assertEquals(
            EffectiveForegroundOverride.ForceFixed(ScreenOrientation.LANDSCAPE),
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.FORCE_LANDSCAPE_LEFT,
                windowCategory = WindowCategory.NORMAL_APP,
                outerPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
                innerPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
                foldProfile = DisplayFoldProfile.OUTER_OR_SLAB
            )
        )
        assertEquals(
            EffectiveForegroundOverride.None,
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.FOLLOW_ROTATEYES,
                windowCategory = WindowCategory.HOME_DESKTOP,
                outerPolicy = OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS,
                innerPolicy = InnerLauncherPolicy.LOCK_NATURAL,
                foldProfile = DisplayFoldProfile.OUTER_OR_SLAB
            )
        )
    }

    @Test
    fun perAppRuleCodec_roundTripsAndDropsDefaults() {
        val original = mapOf(
            "com.miHoYo.Yuanshen" to AppRotationRule.FORCE_LANDSCAPE_LEFT,
            "com.tencent.mm" to AppRotationRule.SYSTEM_NATIVE,
            "com.example.default" to AppRotationRule.DEFAULT,
            "tv.danmaku.bili" to AppRotationRule.SYSTEM_AUTO_ROTATE
        )
        val encoded = PerAppRuleCodec.encode(original)
        val decoded = PerAppRuleCodec.decode(encoded)
        assertEquals(3, decoded.size)
        assertEquals(AppRotationRule.FORCE_LANDSCAPE_LEFT, decoded["com.miHoYo.Yuanshen"])
        assertEquals(AppRotationRule.SYSTEM_NATIVE, decoded["com.tencent.mm"])
        assertEquals(AppRotationRule.SYSTEM_AUTO_ROTATE, decoded["tv.danmaku.bili"])
        assertFalse(decoded.containsKey("com.example.default"))
    }

    @Test
    fun classifyWindow_catchesHyperOsRecentsPopupWindowAndSystemUiAnnouncement() {
        val homes = setOf("com.miui.home")
        assertEquals(
            WindowCategory.HOME_DESKTOP,
            LauncherGuardPolicy.classifyWindow("com.miui.home", "android.widget.PopupWindow\$PopupDecorView", homes)
        )
        assertEquals(
            WindowCategory.RECENTS_OVERVIEW,
            LauncherGuardPolicy.classifyWindow(
                packageName = "com.android.systemui",
                className = "android.widget.FrameLayout",
                homePackages = homes,
                eventHintText = "最近任务"
            )
        )
        assertEquals(
            WindowCategory.IGNORE,
            LauncherGuardPolicy.classifyWindow("com.tencent.mm", "android.widget.PopupWindow", homes)
        )
    }

    @Test
    fun adaptiveNavigationPolicy_respectsAspectRatioForWideFoldablesAndSquareFoldables() {
        // 1. Xiaomi 18 Fold unfolded inner screen HORIZONTAL (860x608dp, w/h=1.41) -> Left NavigationRail
        assertTrue(AdaptiveNavigationPolicy.shouldUseNavigationRail(860f, 608f))
        // 2. Xiaomi 18 Fold unfolded inner screen VERTICAL (608x860dp, w/h=0.71) -> Bottom NavigationBar!
        assertFalse(AdaptiveNavigationPolicy.shouldUseNavigationRail(608f, 860f))
        // 3. Xiaomi 18 Fold outer screen PORTRAIT (425x622dp) -> Bottom NavigationBar
        assertFalse(AdaptiveNavigationPolicy.shouldUseNavigationRail(425f, 622f))
        // 4. Xiaomi 18 Fold outer screen LANDSCAPE (622x425dp) -> Left NavigationRail
        assertTrue(AdaptiveNavigationPolicy.shouldUseNavigationRail(622f, 425f))
        // 5. Nearly-square big foldable (e.g. 720x760dp, w/h=0.95) -> Left NavigationRail
        assertTrue(AdaptiveNavigationPolicy.shouldUseNavigationRail(720f, 760f))
        // 6. Standard slab phone portrait vs landscape
        assertFalse(AdaptiveNavigationPolicy.shouldUseNavigationRail(393f, 873f))
        assertTrue(AdaptiveNavigationPolicy.shouldUseNavigationRail(873f, 393f))
        // 7. Portrait tablet (750x1200dp) -> Bottom NavigationBar; Landscape tablet (1200x750dp) -> Left Rail
        assertFalse(AdaptiveNavigationPolicy.shouldUseNavigationRail(750f, 1200f))
        assertTrue(AdaptiveNavigationPolicy.shouldUseNavigationRail(1200f, 750f))
        // 8. Narrow split screen half on unfolded foldable (430x608dp) -> Bottom NavigationBar
        assertFalse(AdaptiveNavigationPolicy.shouldUseNavigationRail(430f, 608f))
        // 9. Compact outer cover landscape under large display scale (540x368dp, w/h=1.47) -> Left NavigationRail!
        assertTrue(AdaptiveNavigationPolicy.shouldUseNavigationRail(540f, 368f))
        assertTrue(AdaptiveNavigationPolicy.isCompactHeightLandscape(540f, 368f))
        assertTrue(AdaptiveNavigationPolicy.shouldUseNavigationRail(580f, 396f))
        assertTrue(AdaptiveNavigationPolicy.isCompactHeightLandscape(580f, 396f))
        // 10. Unfolded inner landscape (860x608dp) uses full-height TopAppBar, NOT compact landscape bar
        assertFalse(AdaptiveNavigationPolicy.isCompactHeightLandscape(860f, 608f))
        // 11. Tiny narrow horizontal split pane (< 480dp wide) stays on Bottom NavigationBar
        assertFalse(AdaptiveNavigationPolicy.shouldUseNavigationRail(440f, 340f))
    }

    @Test
    fun portraitWindowHintResolvesNearSquareWindowsWithoutMovingLandscapeNavigation() {
        val nav = AdaptiveNavigationPolicy
        for (w in listOf(700f, 720f)) {
            assertFalse(nav.shouldUseNavigationRail(w, 760f, portraitWindow = true))
            assertTrue(nav.shouldUseNavigationRail(760f, w, portraitWindow = false))
        }
        assertTrue(nav.shouldUseNavigationRail(720f, 760f, portraitWindow = false))
        assertTrue(nav.shouldUseNavigationRail(540f, 368f, portraitWindow = true))
        assertFalse(nav.shouldUseNavigationRail(440f, 340f, portraitWindow = false))
        assertFalse(nav.shouldUseNavigationRail(Float.POSITIVE_INFINITY, 760f))
        assertFalse(nav.shouldUseNavigationRail(760f, 0f))
    }

    @Test
    fun adaptiveGridKeepsNormalDensityAndMakesRoomForLargeType() {
        val layout = AdaptiveContentPolicy
        assertEquals(1, layout.ruleColumns(519f, 1f))
        assertEquals(2, layout.ruleColumns(520f, 1f))
        assertEquals(3, layout.ruleColumns(960f, 1f))
        assertEquals(1, layout.ruleColumns(520f, 1.3f))
        assertEquals(2, layout.ruleColumns(960f, 2f))
        assertTrue(layout.useWideRuleToolbar(600f, 1f))
        assertFalse(layout.useWideRuleToolbar(600f, 1.3f))
        assertEquals(3, layout.diagnosticColumns(272f, 1f))
        assertEquals(2, layout.diagnosticColumns(272f, 1.3f))
        assertEquals(1, layout.diagnosticColumns(272f, 2f))
        for (width in 240..1200 step 16) {
            var previousRules = 3
            var previousHud = 3
            for (scale in listOf(0.85f, 1f, 1.15f, 1.3f, 1.5f, 2f)) {
                val rules = layout.ruleColumns(width.toFloat(), scale)
                val hud = layout.diagnosticColumns(width.toFloat(), scale)
                assertTrue(rules in 1..previousRules)
                assertTrue(hud in 1..previousHud)
                previousRules = rules
                previousHud = hud
            }
        }
    }

    @Test
    fun deviceFormFactorDetector_separatesSlabFoldableAndTabletAccurately() {
        val slabGeo = DisplayGeometry.fromMetrics(1080, 2400, 2.75f, 0)
        val foldOuterGeo = DisplayGeometry.fromMetrics(1168, 1712, 2.75f, 0)
        val foldInnerGeo = DisplayGeometry.fromMetrics(2364, 1672, 2.75f, 0)
        val tabletGeo = DisplayGeometry.fromMetrics(2560, 1600, 2.0f, 0)

        // Regular bar smartphone (even dual selfie cam!) -> SLAB_PHONE (hides all foldable menus)
        assertEquals(
            dev.rotateyes.core.model.DeviceFormFactor.SLAB_PHONE,
            DeviceFormFactorDetector.classify(
                hasHingeFeature = false,
                hasHingeSensor = false,
                hasObservedFoldTransition = false,
                currentGeometry = slabGeo
            )
        )
        // Xiaomi 18 Fold folded on cover screen -> FOLDABLE immediately via hinge sensor/feature!
        assertEquals(
            dev.rotateyes.core.model.DeviceFormFactor.FOLDABLE,
            DeviceFormFactorDetector.classify(
                hasHingeFeature = true,
                hasHingeSensor = true,
                hasObservedFoldTransition = false,
                currentGeometry = foldOuterGeo
            )
        )
        // Older foldable missing hinge sensor -> FOLDABLE once fold transition is observed
        assertEquals(
            dev.rotateyes.core.model.DeviceFormFactor.FOLDABLE,
            DeviceFormFactorDetector.classify(
                hasHingeFeature = false,
                hasHingeSensor = false,
                hasObservedFoldTransition = true,
                currentGeometry = foldInnerGeo
            )
        )
        // Regular non-foldable Android tablet -> TABLET (no outer cover screen clutter)
        assertEquals(
            dev.rotateyes.core.model.DeviceFormFactor.TABLET,
            DeviceFormFactorDetector.classify(
                hasHingeFeature = false,
                hasHingeSensor = false,
                hasObservedFoldTransition = false,
                currentGeometry = tabletGeo
            )
        )
    }

    @Test
    fun semanticFixedOrientation_isExactInverseOfActivityOrientationOnWideNaturalLandscapeFoldable() {
        val portraitNatural = DisplayGeometry.fromMetrics(1168, 1712, 2.75f, 0)
        val wideNaturalLandscape = DisplayGeometry.fromMetrics(2364, 1672, 2.75f, 0)

        // Outer portrait-natural screen: 1:1 direct mapping
        assertEquals(ScreenOrientation.PORTRAIT, DisplayGeometry.resolveSemanticFixedOrientation(AppRotationRule.FORCE_PORTRAIT, portraitNatural.isNaturalLandscape))
        assertEquals(ScreenOrientation.LANDSCAPE, DisplayGeometry.resolveSemanticFixedOrientation(AppRotationRule.FORCE_LANDSCAPE_LEFT, portraitNatural.isNaturalLandscape))
        assertEquals(ScreenOrientation.REVERSE_PORTRAIT, DisplayGeometry.resolveSemanticFixedOrientation(AppRotationRule.FORCE_REVERSE_PORTRAIT, portraitNatural.isNaturalLandscape))
        assertEquals(ScreenOrientation.REVERSE_LANDSCAPE, DisplayGeometry.resolveSemanticFixedOrientation(AppRotationRule.FORCE_LANDSCAPE_RIGHT, portraitNatural.isNaturalLandscape))

        // Xiaomi 18 Fold unfolded wide natural-landscape screen (2364x1672):
        // "固定左横屏" MUST map to ROTATION_0 (natural wide 2364x1672), NEVER vertical ROTATION_90!
        val innerLeftLand = DisplayGeometry.resolveSemanticFixedOrientation(AppRotationRule.FORCE_LANDSCAPE_LEFT, wideNaturalLandscape.isNaturalLandscape)!!
        val innerRightLand = DisplayGeometry.resolveSemanticFixedOrientation(AppRotationRule.FORCE_LANDSCAPE_RIGHT, wideNaturalLandscape.isNaturalLandscape)!!
        val innerPortrait = DisplayGeometry.resolveSemanticFixedOrientation(AppRotationRule.FORCE_PORTRAIT, wideNaturalLandscape.isNaturalLandscape)!!
        val innerRevPortrait = DisplayGeometry.resolveSemanticFixedOrientation(AppRotationRule.FORCE_REVERSE_PORTRAIT, wideNaturalLandscape.isNaturalLandscape)!!

        assertEquals(ScreenOrientation.PORTRAIT, innerLeftLand)
        assertEquals(ScreenOrientation.REVERSE_PORTRAIT, innerRightLand)
        assertEquals(ScreenOrientation.REVERSE_LANDSCAPE, innerPortrait)
        assertEquals(ScreenOrientation.LANDSCAPE, innerRevPortrait)

        // Exact mathematical inverse proof against AOSP DisplayRotation
        assertEquals(DisplayGeometry.ACTIVITY_ORIENTATION_LANDSCAPE, wideNaturalLandscape.toActivityOrientation(innerLeftLand))
        assertEquals(DisplayGeometry.ACTIVITY_ORIENTATION_REVERSE_LANDSCAPE, wideNaturalLandscape.toActivityOrientation(innerRightLand))
        assertEquals(DisplayGeometry.ACTIVITY_ORIENTATION_PORTRAIT, wideNaturalLandscape.toActivityOrientation(innerPortrait))
        assertEquals(DisplayGeometry.ACTIVITY_ORIENTATION_REVERSE_PORTRAIT, wideNaturalLandscape.toActivityOrientation(innerRevPortrait))
    }

    @Test
    fun perAppRuleCodecWithScopes_roundTripsAndPreservesLegacyV060Format() {
        val rules = mapOf(
            "com.miHoYo.Yuanshen" to AppRotationRule.FORCE_LANDSCAPE_LEFT,
            "com.tencent.mm" to AppRotationRule.SYSTEM_NATIVE,
            "tv.danmaku.bili" to AppRotationRule.FORCE_PORTRAIT
        )
        val scopes = mapOf(
            "com.miHoYo.Yuanshen" to dev.rotateyes.core.model.RuleScreenScope.OUTER_ONLY,
            "tv.danmaku.bili" to dev.rotateyes.core.model.RuleScreenScope.INNER_ONLY
        )
        val encoded = PerAppRuleCodec.encodeWithScopes(rules, scopes)
        assertTrue(encoded.contains("com.miHoYo.Yuanshen=FORCE_LANDSCAPE_LEFT@OUTER_ONLY"))
        assertTrue(encoded.contains("com.tencent.mm=SYSTEM_NATIVE"))
        assertFalse(encoded.contains("com.tencent.mm=SYSTEM_NATIVE@"))
        assertTrue(encoded.contains("tv.danmaku.bili=FORCE_PORTRAIT@INNER_ONLY"))

        val (decRules, decScopes) = PerAppRuleCodec.decodeWithScopes(encoded)
        assertEquals(rules, decRules)
        assertEquals(scopes, decScopes)

        // Legacy V0.4-V0.6.1 format without '@' decodes cleanly as BOTH
        val (legacyRules, legacyScopes) = PerAppRuleCodec.decodeWithScopes("com.miHoYo.Yuanshen=FORCE_LANDSCAPE_LEFT")
        assertEquals(AppRotationRule.FORCE_LANDSCAPE_LEFT, legacyRules["com.miHoYo.Yuanshen"])
        assertTrue(legacyScopes.isEmpty())
    }

    @Test
    fun perAppRuleCodec_doesNotWidenInvalidScopesOrCarryStaleScopesAcrossDuplicates() {
        val (rules, scopes) = PerAppRuleCodec.decodeWithScopes(
            """
                a=FORCE_PORTRAIT@OUTER_ONLY
                a=SYSTEM_NATIVE
                b=FORCE_PORTRAIT@INNER_ONLY
                b=LOCK_CURRENT@BOTH
                c=LOCK_CURRENT@UNKNOWN
                d=LOCK_CURRENT@
                e=FORCE_LANDSCAPE_LEFT@INNER_ONLY@OUTER_ONLY
            """.trimIndent()
        )
        assertEquals(mapOf("a" to AppRotationRule.SYSTEM_NATIVE, "b" to AppRotationRule.LOCK_CURRENT), rules)
        assertTrue(scopes.isEmpty())
    }

    @Test
    fun launcherGuardPolicy_respectsSchemeARuleScreenScope() {
        // OUTER_ONLY rule applies on outer screen, falls back to DEFAULT (None) on unfolded inner screen
        assertEquals(
            EffectiveForegroundOverride.ForceFixed(ScreenOrientation.LANDSCAPE),
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.FORCE_LANDSCAPE_LEFT,
                windowCategory = WindowCategory.NORMAL_APP,
                outerPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
                innerPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
                foldProfile = DisplayFoldProfile.OUTER_OR_SLAB,
                ruleScope = dev.rotateyes.core.model.RuleScreenScope.OUTER_ONLY,
                isNaturalLandscape = false
            )
        )
        assertEquals(
            EffectiveForegroundOverride.None,
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.FORCE_LANDSCAPE_LEFT,
                windowCategory = WindowCategory.NORMAL_APP,
                outerPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
                innerPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
                foldProfile = DisplayFoldProfile.INNER_UNFOLDED,
                ruleScope = dev.rotateyes.core.model.RuleScreenScope.OUTER_ONLY,
                isNaturalLandscape = true
            )
        )
        // BOTH scope on wide natural-landscape inner screen maps FORCE_LANDSCAPE_LEFT semantically to ROTATION_0!
        assertEquals(
            EffectiveForegroundOverride.ForceFixed(ScreenOrientation.PORTRAIT),
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.FORCE_LANDSCAPE_LEFT,
                windowCategory = WindowCategory.NORMAL_APP,
                outerPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
                innerPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
                foldProfile = DisplayFoldProfile.INNER_UNFOLDED,
                ruleScope = dev.rotateyes.core.model.RuleScreenScope.BOTH,
                isNaturalLandscape = true
            )
        )
    }

    @Test
    fun fixedRuleStatusUsesPanelOrientationAndWinsOverStaleFaceStatus() {
        val fixed = EffectiveForegroundOverride.ForceFixed(ScreenOrientation.PORTRAIT)
        assertEquals("应用规则(横屏 0°)", fixed.controlLabel(ScreenOrientation.LANDSCAPE, true, true, true))
        assertEquals("应用规则(竖屏 0°)", fixed.controlLabel(ScreenOrientation.LANDSCAPE, false, false, false))
        assertEquals("系统接管", EffectiveForegroundOverride.None.controlLabel(ScreenOrientation.PORTRAIT, false, true, false))
        assertEquals("依据系统控制中心", EffectiveForegroundOverride.ForceSystemControl.shortLabelZh())
        assertEquals("依据重力传感器", EffectiveForegroundOverride.ForceSystemAutoRotate.shortLabelZh())
    }

    @Test
    fun resolveSystemControlOrientation_mapsAutoAndLockedOnPortraitAndLandscapeNaturalDisplays() {
        val portraitOuter = DisplayGeometry.fromMetrics(1080, 2400, 3f, 0)
        assertEquals(
            DisplayGeometry.ACTIVITY_ORIENTATION_FULL_SENSOR,
            portraitOuter.resolveSystemControlOrientation(accelerometerRotation = 1, userRotation = 0)
        )
        assertEquals(
            DisplayGeometry.ACTIVITY_ORIENTATION_PORTRAIT,
            portraitOuter.resolveSystemControlOrientation(accelerometerRotation = 0, userRotation = 0)
        )
        assertEquals(
            DisplayGeometry.ACTIVITY_ORIENTATION_LANDSCAPE,
            portraitOuter.resolveSystemControlOrientation(accelerometerRotation = 0, userRotation = 1)
        )
        assertEquals(
            DisplayGeometry.ACTIVITY_ORIENTATION_REVERSE_PORTRAIT,
            portraitOuter.resolveSystemControlOrientation(accelerometerRotation = 0, userRotation = 2)
        )
        assertEquals(
            DisplayGeometry.ACTIVITY_ORIENTATION_REVERSE_LANDSCAPE,
            portraitOuter.resolveSystemControlOrientation(accelerometerRotation = 0, userRotation = 3)
        )
        assertEquals(
            DisplayGeometry.ACTIVITY_ORIENTATION_FULL_USER,
            portraitOuter.resolveSystemControlOrientation(accelerometerRotation = null, userRotation = null)
        )

        // Landscape-natural unfolded foldable inner screen (2364x1672): ROTATION_0 is natural landscape.
        val landscapeInner = DisplayGeometry.fromMetrics(2364, 1672, 2.75f, 0)
        assertEquals(
            DisplayGeometry.ACTIVITY_ORIENTATION_FULL_SENSOR,
            landscapeInner.resolveSystemControlOrientation(accelerometerRotation = 1, userRotation = 0)
        )
        assertEquals(
            DisplayGeometry.ACTIVITY_ORIENTATION_LANDSCAPE,
            landscapeInner.resolveSystemControlOrientation(accelerometerRotation = 0, userRotation = 0)
        )
        assertEquals(
            DisplayGeometry.ACTIVITY_ORIENTATION_PORTRAIT,
            landscapeInner.resolveSystemControlOrientation(accelerometerRotation = 0, userRotation = 3)
        )

        // Explicit SYSTEM_NATIVE per-app rule resolves to ForceSystemControl (distinct from standby SystemNative).
        assertEquals(
            EffectiveForegroundOverride.ForceSystemControl,
            LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.SYSTEM_NATIVE,
                windowCategory = WindowCategory.NORMAL_APP,
                outerPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
                innerPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
                foldProfile = DisplayFoldProfile.OUTER_OR_SLAB
            )
        )
    }

    @Test
    fun v100_isPanelSwap_ignoresResolutionAndDensityChangesButDetectsFoldableSwap() {
        // Same physical phone switching between WQHD+ (1440x3200 @ 4.0) and FHD+ (1080x2400 @ 3.0)
        // keeps identical physical dp (360x800 dp) -> NOT a panel swap!
        val wqhd = DisplayGeometry.fromMetrics(1440, 3200, 4.0f, surfaceRotation = 0)
        val fhd = DisplayGeometry.fromMetrics(1080, 2400, 3.0f, surfaceRotation = 0)
        assertFalse("WQHD+ <-> FHD+ must not be classified as panel swap", wqhd.isPanelSwap(fhd))
        assertFalse("FHD+ <-> WQHD+ must not be classified as panel swap", fhd.isPanelSwap(wqhd))

        // Pure Display Size / DPI scaling on the exact same physical panel (same raw pixels) -> NOT a panel swap!
        val defaultDpi = DisplayGeometry.fromMetrics(1080, 2400, 2.75f, surfaceRotation = 0)
        val smallerDpi = DisplayGeometry.fromMetrics(1080, 2400, 2.125f, surfaceRotation = 0)
        assertFalse("Pure Display Size DPI change must not trigger panel swap", defaultDpi.isPanelSwap(smallerDpi))
        assertFalse("Pure Display Size DPI change must not trigger panel swap", smallerDpi.isPanelSwap(defaultDpi))

        // Genuine foldable cover -> inner screen swap -> MUST trigger panel swap!
        val outer = DisplayGeometry.fromMetrics(1168, 1712, 2.75f, surfaceRotation = 0)
        val inner = DisplayGeometry.fromMetrics(2364, 1672, 2.75f, surfaceRotation = 0)
        assertTrue("Outer -> Inner must trigger panel swap", outer.isPanelSwap(inner))
        assertTrue("Inner -> Outer must trigger panel swap", inner.isPanelSwap(outer))
    }

    @Test
    fun v102_semanticUpsideDownPortrait_tornPhysicalModeAndImeIgnore() {
        // 1. Portrait-natural unfolded inner screen (1672x2364, isNaturalLandscape = false):
        //    ROTATION_180 IS upside-down portrait and MUST honor allowReversePortrait=false!
        val portraitInner = DisplayGeometry.fromMetrics(1672, 2364, 2.75f, surfaceRotation = 0)
        assertEquals(DisplayFoldProfile.INNER_UNFOLDED, portraitInner.foldProfile)
        assertFalse(portraitInner.isNaturalLandscape)
        assertEquals(ScreenOrientation.PORTRAIT, portraitInner.naturalUprightPortrait)
        assertEquals(ScreenOrientation.REVERSE_PORTRAIT, portraitInner.upsideDownPortrait)
        assertFalse(portraitInner.shouldAllowRotation180(allowReversePortraitSetting = false))
        assertTrue(portraitInner.shouldAllowRotation180(allowReversePortraitSetting = true))
        assertEquals(ScreenOrientation.REVERSE_PORTRAIT, portraitInner.disallowedOrientation(false))
        assertFalse(portraitInner.isOrientationAllowed(ScreenOrientation.REVERSE_PORTRAIT, false))
        assertTrue(portraitInner.isOrientationAllowed(ScreenOrientation.LANDSCAPE, false))

        // 2. Landscape-natural unfolded inner screen (2364x1672, isNaturalLandscape = true):
        //    ROTATION_180 is normal reverse-landscape (ALWAYS allowed), while ROTATION_90 (LANDSCAPE)
        //    is semantic upside-down portrait and honors allowReversePortrait=false!
        val landscapeInner = DisplayGeometry.fromMetrics(2364, 1672, 2.75f, surfaceRotation = 0)
        assertTrue(landscapeInner.isNaturalLandscape)
        assertEquals(ScreenOrientation.REVERSE_LANDSCAPE, landscapeInner.naturalUprightPortrait)
        assertEquals(ScreenOrientation.LANDSCAPE, landscapeInner.upsideDownPortrait)
        assertTrue(landscapeInner.shouldAllowRotation180(allowReversePortraitSetting = false))
        assertEquals(ScreenOrientation.LANDSCAPE, landscapeInner.disallowedOrientation(false))
        assertFalse(landscapeInner.isOrientationAllowed(ScreenOrientation.LANDSCAPE, false))
        assertTrue(landscapeInner.isOrientationAllowed(ScreenOrientation.REVERSE_PORTRAIT, false))

        // 3. Torn IPC read during rotation (metrics still 1672x2364 while rotation just flipped to 90°):
        //    physicalWidthPx/physicalHeightPx preserves true natural 1672x2364 without fabricating a panel swap!
        val torn = DisplayGeometry.fromMetrics(
            widthPx = 1672,
            heightPx = 2364,
            density = 2.75f,
            surfaceRotation = 1,
            physicalWidthPx = 1672,
            physicalHeightPx = 2364
        )
        assertFalse("Torn rotation IPC with physical mode dimensions must not swap natural orientation", torn.isNaturalLandscape)
        assertFalse("Torn rotation IPC must not trigger fake panel swap", portraitInner.isPanelSwap(torn))

        // 4. Common third-party & OEM IMEs must stay classified as WindowCategory.IGNORE
        for (ime in listOf("com.tencent.wetype", "com.samsung.android.honeyboard", "com.touchtype.swiftkey")) {
            assertEquals(WindowCategory.IGNORE, LauncherGuardPolicy.classifyWindow(ime, "android.inputmethodservice.SoftInputWindow", emptySet()))
        }
    }
}
