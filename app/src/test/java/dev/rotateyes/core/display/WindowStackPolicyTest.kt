// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowStackPolicyTest {

    private val phoneW = 1080
    private val phoneH = 2400
    private val home = "com.miui.home"
    private val game = "com.miHoYo.Yuanshen"
    private val wechat = "com.tencent.mm"

    @Test
    fun miniWindowGameOverHomeDesktop_keepsHomeDesktopAsPrimaryOwner() {
        val result = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 1, type = WindowBoxType.APPLICATION, layer = 1, left = 0, top = 0, right = phoneW, bottom = phoneH, packageName = home),
                WindowBox(id = 2, type = WindowBoxType.APPLICATION, layer = 5, left = 560, top = 120, right = 1040, bottom = 390, isFocused = true, isActive = true, packageName = game)
            ),
            displayWidth = phoneW,
            displayHeight = phoneH
        )
        assertEquals(WindowStackResolution.PrimaryFullscreen(windowId = 1, packageName = home, hasFloatingOrPipOverlay = true), result)
    }

    @Test
    fun wideLandscapeGameSmallWindowOverPortraitHome_keepsHomeDesktopAsPrimaryOwner() {
        // 16:9 landscape game in a HyperOS small window on a 9:20 portrait phone (~88% width x ~23% height).
        val result = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 1, type = WindowBoxType.APPLICATION, layer = 1, left = 0, top = 0, right = phoneW, bottom = phoneH, packageName = home),
                WindowBox(id = 2, type = WindowBoxType.APPLICATION, layer = 5, left = 65, top = 200, right = 1015, bottom = 735, isFocused = true, isActive = true, packageName = game)
            ),
            displayWidth = phoneW,
            displayHeight = phoneH
        )
        assertEquals(WindowStackResolution.PrimaryFullscreen(windowId = 1, packageName = home, hasFloatingOrPipOverlay = true), result)
    }

    @Test
    fun floatingGameOverFullscreenWeChat_keepsWeChatAsPrimaryOwner() {
        val result = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 10, type = WindowBoxType.APPLICATION, layer = 1, left = 0, top = 0, right = phoneW, bottom = phoneH, packageName = wechat),
                WindowBox(id = 11, type = WindowBoxType.APPLICATION, layer = 4, left = 120, top = 160, right = 960, bottom = 640, isFocused = true, isActive = true, packageName = game)
            ),
            displayWidth = phoneW,
            displayHeight = phoneH
        )
        assertEquals(WindowStackResolution.PrimaryFullscreen(windowId = 10, packageName = wechat, hasFloatingOrPipOverlay = true), result)
    }

    @Test
    fun floatingWeChatWithSoftKeyboardOverFullscreenLandscapeGame_keepsGameAsPrimaryOwner() {
        val landW = 2400
        val landH = 1080
        val result = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 20, type = WindowBoxType.APPLICATION, layer = 1, left = 0, top = 0, right = landW, bottom = landH, packageName = game),
                WindowBox(id = 21, type = WindowBoxType.APPLICATION, layer = 4, left = 1350, top = 60, right = 2300, bottom = 900, isFocused = true, isActive = true, packageName = wechat),
                WindowBox(id = 22, type = WindowBoxType.INPUT_METHOD, layer = 6, left = 1350, top = 560, right = 2300, bottom = 1080)
            ),
            displayWidth = landW,
            displayHeight = landH
        )
        assertEquals(WindowStackResolution.PrimaryFullscreen(windowId = 20, packageName = game, hasFloatingOrPipOverlay = true), result)
    }

    @Test
    fun fullscreenWeChatResizedBySoftKeyboard_remainsPrimaryFullscreen() {
        val result = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 30, type = WindowBoxType.APPLICATION, layer = 1, left = 0, top = 0, right = phoneW, bottom = 1420, isFocused = true, isActive = true, packageName = wechat),
                WindowBox(id = 31, type = WindowBoxType.INPUT_METHOD, layer = 3, left = 0, top = 1420, right = phoneW, bottom = phoneH)
            ),
            displayWidth = phoneW,
            displayHeight = phoneH
        )
        assertEquals(WindowStackResolution.PrimaryFullscreen(windowId = 30, packageName = wechat, hasFloatingOrPipOverlay = false), result)
    }

    @Test
    fun pictureInPictureOverHomeOrApp_neverStealsOwnership() {
        val result = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 1, type = WindowBoxType.APPLICATION, layer = 1, left = 0, top = 0, right = phoneW, bottom = phoneH, packageName = home),
                WindowBox(id = 2, type = WindowBoxType.APPLICATION, layer = 5, left = 600, top = 1700, right = 1050, bottom = 2000, isInPip = true, isFocused = true, packageName = "tv.danmaku.bili")
            ),
            displayWidth = phoneW,
            displayHeight = phoneH
        )
        assertEquals(WindowStackResolution.PrimaryFullscreen(windowId = 1, packageName = home, hasFloatingOrPipOverlay = true), result)
    }

    @Test
    fun topBottomAndLeftRightSplitScreen_returnsSplitScreenToSuspendPerAppLocks() {
        val topBottom = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 1, type = WindowBoxType.APPLICATION, layer = 1, left = 0, top = 0, right = phoneW, bottom = 1180, packageName = game),
                WindowBox(id = 2, type = WindowBoxType.SPLIT_SCREEN_DIVIDER, layer = 2, left = 0, top = 1180, right = phoneW, bottom = 1220),
                WindowBox(id = 3, type = WindowBoxType.APPLICATION, layer = 1, left = 0, top = 1220, right = phoneW, bottom = phoneH, isFocused = true, packageName = wechat)
            ),
            displayWidth = phoneW,
            displayHeight = phoneH
        )
        assertEquals(WindowStackResolution.SplitScreen(setOf(game, wechat)), topBottom)

        // Foldable inner screen left/right split even without explicit SPLIT_SCREEN_DIVIDER window.
        val innerW = 2160
        val innerH = 1916
        val leftRight = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 4, type = WindowBoxType.APPLICATION, layer = 1, left = 0, top = 0, right = 1070, bottom = innerH, packageName = game),
                WindowBox(id = 5, type = WindowBoxType.APPLICATION, layer = 1, left = 1090, top = 0, right = innerW, bottom = innerH, isFocused = true, packageName = wechat)
            ),
            displayWidth = innerW,
            displayHeight = innerH
        )
        assertEquals(WindowStackResolution.SplitScreen(setOf(game, wechat)), leftRight)
    }

    @Test
    fun samePackageParallelWindows_staysPrimaryFullscreenForThatApp() {
        val innerW = 2160
        val innerH = 1916
        val result = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 1, type = WindowBoxType.APPLICATION, layer = 1, left = 0, top = 0, right = 1070, bottom = innerH, packageName = wechat),
                WindowBox(id = 2, type = WindowBoxType.APPLICATION, layer = 2, left = 1090, top = 0, right = innerW, bottom = innerH, isActive = true, isFocused = true, packageName = wechat)
            ),
            displayWidth = innerW,
            displayHeight = innerH
        )
        assertEquals(WindowStackResolution.PrimaryFullscreen(windowId = 2, packageName = wechat, hasFloatingOrPipOverlay = false), result)
    }

    @Test
    fun foldablePillarboxedSingleApp_remainsPrimaryFullscreen() {
        val innerW = 2160
        val innerH = 1916
        val result = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 7, type = WindowBoxType.APPLICATION, layer = 1, left = 540, top = 0, right = 1620, bottom = innerH, isActive = true, packageName = wechat)
            ),
            displayWidth = innerW,
            displayHeight = innerH
        )
        assertEquals(WindowStackResolution.PrimaryFullscreen(windowId = 7, packageName = wechat, hasFloatingOrPipOverlay = false), result)
    }

    @Test
    fun floatingGameAloneWithHiddenBackdrop_returnsFreeformOnlyNoBackdrop() {
        val miniOnly = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 2, type = WindowBoxType.APPLICATION, layer = 5, left = 560, top = 120, right = 1040, bottom = 390, isFocused = true, packageName = game)
            ),
            displayWidth = phoneW,
            displayHeight = phoneH
        )
        assertEquals(WindowStackResolution.FreeformOnlyNoBackdrop, miniOnly)

        val wideSmallWindowOnly = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 3, type = WindowBoxType.APPLICATION, layer = 5, left = 65, top = 200, right = 1015, bottom = 735, isFocused = true, packageName = game)
            ),
            displayWidth = phoneW,
            displayHeight = phoneH
        )
        assertEquals(WindowStackResolution.FreeformOnlyNoBackdrop, wideSmallWindowOnly)
    }

    @Test
    fun multipleFloatingWindowsOverHomeDesktop_keepsHomeDesktop() {
        val result = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 1, type = WindowBoxType.APPLICATION, layer = 1, left = 0, top = 0, right = phoneW, bottom = phoneH, packageName = home),
                WindowBox(id = 2, type = WindowBoxType.APPLICATION, layer = 4, left = 80, top = 180, right = 980, bottom = 680, packageName = game),
                WindowBox(id = 3, type = WindowBoxType.APPLICATION, layer = 6, left = 200, top = 900, right = 1000, bottom = 1900, isFocused = true, packageName = wechat)
            ),
            displayWidth = phoneW,
            displayHeight = phoneH
        )
        assertEquals(WindowStackResolution.PrimaryFullscreen(windowId = 1, packageName = home, hasFloatingOrPipOverlay = true), result)
    }

    @Test
    fun samePackageInAppDialog_keepsFullscreenAppWithoutFalseFloatingFlag() {
        val result = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 1, type = WindowBoxType.APPLICATION, layer = 1, left = 0, top = 0, right = phoneW, bottom = phoneH, packageName = game),
                WindowBox(id = 2, type = WindowBoxType.APPLICATION, layer = 2, left = 140, top = 800, right = 940, bottom = 1600, isFocused = true, packageName = game)
            ),
            displayWidth = phoneW,
            displayHeight = phoneH
        )
        assertEquals(WindowStackResolution.PrimaryFullscreen(windowId = 1, packageName = game, hasFloatingOrPipOverlay = false), result)
    }

    @Test
    fun fullscreenPaymentActivityOverFullscreenGame_transfersOwnershipToHigherLayerFullscreen() {
        val alipay = "com.eg.android.AlipayGphone"
        val result = WindowStackPolicy.resolve(
            windows = listOf(
                WindowBox(id = 1, type = WindowBoxType.APPLICATION, layer = 1, left = 0, top = 0, right = phoneW, bottom = phoneH, packageName = game),
                WindowBox(id = 2, type = WindowBoxType.APPLICATION, layer = 3, left = 0, top = 0, right = phoneW, bottom = phoneH, isFocused = true, isActive = true, packageName = alipay)
            ),
            displayWidth = phoneW,
            displayHeight = phoneH
        )
        assertEquals(WindowStackResolution.PrimaryFullscreen(windowId = 2, packageName = alipay, hasFloatingOrPipOverlay = false), result)
    }

    @Test
    fun emptyOrSystemOnlyWindows_returnsUnavailableForGracefulFallback() {
        assertEquals(WindowStackResolution.Unavailable, WindowStackPolicy.resolve(emptyList(), phoneW, phoneH))
        assertEquals(
            WindowStackResolution.Unavailable,
            WindowStackPolicy.resolve(
                listOf(WindowBox(id = 1, type = WindowBoxType.SYSTEM_OR_OTHER, layer = 10, left = 0, top = 0, right = phoneW, bottom = 120)),
                phoneW,
                phoneH
            )
        )
    }

    @Test
    fun launcherGuardPolicyIgnoresFreeformAndPipShellChromeClasses() {
        for (cls in listOf(
            "com.android.wm.shell.freeform.FreeformCaptionView",
            "com.miui.freeform.MiuiFreeformWindow",
            "com.android.wm.shell.pip.phone.PipMenuActivity",
            "com.miui.home.FloatBallView",
            "com.coloros.sidebar.SidebarDockView"
        )) {
            assertEquals(
                "Expected IGNORE for $cls",
                WindowCategory.IGNORE,
                LauncherGuardPolicy.classifyWindow("com.vendor.shell", cls, setOf(home))
            )
        }
        assertFalse(
            LauncherGuardPolicy.classifyWindow(game, "UnityPlayerActivity", setOf(home)) == WindowCategory.IGNORE
        )
        assertTrue(
            LauncherGuardPolicy.classifyWindow(home, "Launcher", setOf(home)) == WindowCategory.HOME_DESKTOP
        )
    }
}
