package dev.rotateyes.core.display

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.LauncherRotationPolicy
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
    fun launcherGuardPolicy_respectsSystemAutoDistinguishesOuterVsUnfolded() {
        assertTrue(
            LauncherGuardPolicy.shouldGuardLauncher(
                LauncherRotationPolicy.RESPECT_SYSTEM_AUTO,
                DisplayFoldProfile.OUTER_OR_SLAB
            )
        )
        assertFalse(
            LauncherGuardPolicy.shouldGuardLauncher(
                LauncherRotationPolicy.RESPECT_SYSTEM_AUTO,
                DisplayFoldProfile.INNER_UNFOLDED
            )
        )
        assertTrue(
            LauncherGuardPolicy.shouldGuardLauncher(
                LauncherRotationPolicy.ALWAYS_LOCK_NATURAL,
                DisplayFoldProfile.INNER_UNFOLDED
            )
        )
        assertFalse(
            LauncherGuardPolicy.shouldGuardLauncher(
                LauncherRotationPolicy.ALLOW_FOLLOW_FACE,
                DisplayFoldProfile.OUTER_OR_SLAB
            )
        )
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
    }
}
