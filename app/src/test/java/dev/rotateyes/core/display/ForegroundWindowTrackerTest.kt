// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.RuleScreenScope
import dev.rotateyes.core.model.ScreenOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundWindowTrackerTest {
    private val game = "com.miHoYo.Yuanshen"
    private val home = "com.miui.home"
    private val own = "dev.rotateyes.debug"
    private val main = "dev.rotateyes.ui.MainActivity"
    private val activityChanges = mutableListOf<Pair<String, String>>()
    private val tracker = ForegroundWindowTracker(own, onActivityChanged = { pkg, cls ->
        activityChanges += pkg to cls
    })
    private val rules = mapOf(game to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT))
    private var clock = 100L

    private fun report(
        pkg: String,
        cls: String,
        id: Int = 1,
        signal: WindowSignal = WindowSignal.STATE,
        time: Long = ++clock,
        hint: () -> String = { error("Unexpected access to application text") }
    ) = tracker.accept(signal, time, id, pkg, cls, setOf(home), rules, hint)

    @Test
    fun firstContentBeforeSettingsArriveStillRecordsTheGame() {
        val category = tracker.accept(
            WindowSignal.CONTENT, 100, 10, game, "SurfaceView", setOf(home), emptyMap()
        ) { error("Unexpected access to application text") }
        assertEquals(WindowCategory.NORMAL_APP, category)
        assertEquals(WindowCategory.NORMAL_APP, report(game, "UnityPlayerActivity", 10))
        assertNull(report(game, "android.view.View", 10))
        assertNull(report(game, "UnityPlayerActivity", 10))
    }

    @Test
    fun outerScreenGameResumesByExactPackageAndOverridesFace() {
        assertEquals(WindowCategory.HOME_DESKTOP, report(home, "Launcher"))
        val category = report(game, "android.view.SurfaceView", 2, WindowSignal.CONTENT)
        assertEquals(WindowCategory.NORMAL_APP, category)
        val override = LauncherGuardPolicy.resolveForegroundOverride(
            rule = rules.getValue(game).outer,
            windowCategory = requireNotNull(category),
            outerPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
            innerPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
            foldProfile = DisplayFoldProfile.OUTER_OR_SLAB,
            ruleScope = RuleScreenScope.OUTER_ONLY
        )
        assertEquals(EffectiveForegroundOverride.ForceFixed(ScreenOrientation.REVERSE_LANDSCAPE), override)
        assertTrue(override.suspendsFaceProbes())
        assertEquals(WindowCategory.NORMAL_APP, report(game, "GameActivity", 2))
        assertNull(report(game, "GameActivity", 2))
    }

    @Test
    fun splashToGameAndWindowRecreationReassertOnceEachWithoutContentLoops() {
        assertEquals(WindowCategory.NORMAL_APP, report(game, "SplashActivity", 10))
        assertEquals(WindowCategory.NORMAL_APP, report(game, "UnityPlayerActivity", 10))
        assertNull(report(game, "UnityPlayerActivity", 10))
        repeat(100) {
            assertNull(report(game, "View$it", 11, WindowSignal.CONTENT))
            assertNull(report(game, "View$it", 11, WindowSignal.FOCUS))
        }
        assertEquals(WindowCategory.NORMAL_APP, report(game, "UnityPlayerActivity", 11))
        assertNull(report(game, "UnityPlayerActivity", 11))
        assertEquals(WindowCategory.NORMAL_APP, report("org.reader", "MainActivity"))
        assertNull(report("org.reader", "AnotherActivity", 12))
    }

    @Test
    fun anyConfiguredPackageCanSignalANewActivityEvenWithDefaultEntry() {
        val entries = mapOf(game to AppScreenRules(inner = AppRotationRule.FORCE_PORTRAIT))
        fun state(cls: String) = tracker.accept(
            WindowSignal.STATE, ++clock, 2, game, cls, setOf(home), entries
        ) { error("Unexpected access to application text") }
        assertEquals(WindowCategory.NORMAL_APP, state("SplashActivity"))
        assertEquals(WindowCategory.NORMAL_APP, state("GameActivity"))
        assertNull(state("GameActivity"))
    }

    @Test
    fun gameTurboKeyboardPermissionPromptsAndOwnOverlayNeverDisplaceGame() {
        report(game, "GameActivity", 10)
        for ((pkg, cls) in listOf(
            "com.miui.securitycenter" to "com.miui.gamebooster.service.GameBoxService",
            "com.miui.securitycenter" to "android.widget.FrameLayout",
            "com.miui.gamebooster" to "com.miui.gamebooster.ui.GameOverlayActivity",
            "com.lbe.security.miui" to "com.miui.permission.PermissionDialog",
            "com.google.android.permissioncontroller" to "permission.ui.GrantPermissionsActivity",
            "com.android.systemui" to "com.android.systemui.shade.NotificationShadeWindowView",
            "com.sohu.inputmethod.sogou" to "android.inputmethodservice.SoftInputWindow",
            own to "android.view.View",
            own to "dev.rotateyes.service.ForegroundTrampolineActivity"
        )) {
            assertNull("$pkg/$cls", report(pkg, cls, 11))
            assertNull("$pkg/$cls", report(pkg, cls, 11, WindowSignal.FOCUS))
        }
        assertNull(report(game, "GameActivity", 10))
        assertEquals(WindowCategory.NORMAL_APP, report("com.miui.securitycenter", "MainActivity"))
        assertEquals(WindowCategory.NORMAL_APP, report("com.miui.gamebooster", "GameBoosterMainActivity"))
        assertEquals(WindowCategory.NORMAL_APP, report(own, main))
    }

    @Test
    fun delayedLauncherEventsDoNotDisplaceNewerGameOrReadHints() {
        report(home, "Launcher", 1, time = 100)
        report(game, "UnityPlayerActivity", 2, time = 200)
        assertNull(report(home, "Launcher", 1, time = 150))
        assertNull(report(home, "RecentsView", 1, WindowSignal.CONTENT, 199))
        assertNull(report(home, "android.widget.ImageView", 1, WindowSignal.FOCUS, 201))
        assertNull(report(game, "UnityPlayerActivity", 2, time = 203))
        assertEquals(WindowCategory.RECENTS_OVERVIEW, report(home, "RecentsView", 1, WindowSignal.CONTENT, 204))
        assertEquals(WindowCategory.NORMAL_APP, report(game, "SurfaceView", 2, WindowSignal.FOCUS, 205))
    }

    @Test
    fun onlyAnAcceptedNewActivityCanRefreshTheSamePackageScene() {
        val reader = "org.reader"
        assertEquals(WindowCategory.NORMAL_APP, report(reader, "PortraitActivity", 1, time = 100))
        assertNull(report(reader, "GalleryActivity", 2, time = 200))
        // A delayed portrait event, ignored popups and duplicate STATEs must not
        // change the gallery's orientation class or cause new manifest lookups.
        assertNull(report(reader, "PortraitActivity", 1, time = 150))
        assertNull(report(reader, "ReaderPopupWindow", 3, time = 205))
        repeat(100) { assertNull(report(reader, "GalleryActivity", 2, time = 210L + it)) }
        assertEquals(listOf(reader to "GalleryActivity"), activityChanges)
        assertNull(report(reader, "PortraitActivity", 4, time = 310))
        assertEquals(listOf(reader to "GalleryActivity", reader to "PortraitActivity"), activityChanges)
    }

    @Test
    fun samePackageRecreationSamplesThePanelOnceBeforeReassertingOverlay() {
        val split = mapOf(game to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT, AppRotationRule.DEFAULT))
        var panel = DisplayFoldProfile.OUTER_OR_SLAB
        val applied = mutableListOf<AppRotationRule>()
        fun dispatch(id: Int, signal: WindowSignal = WindowSignal.STATE) {
            tracker.accept(signal, ++clock, id, game, "GameActivity", setOf(home), split) { error("unexpected") }
                ?: return
            if (needsRulePanelSample(game, game, split, serviceActive = true, standaloneControl = false)) {
                applied += split.getValue(game).ruleFor(panel)
            }
        }
        dispatch(1)
        panel = DisplayFoldProfile.INNER_UNFOLDED
        dispatch(2)
        repeat(100) {
            dispatch(2)
            dispatch(2, WindowSignal.CONTENT)
            dispatch(2, WindowSignal.FOCUS)
        }
        assertEquals(listOf(AppRotationRule.FORCE_LANDSCAPE_RIGHT, AppRotationRule.DEFAULT), applied)
        assertTrue(activityChanges.isEmpty())
        assertTrue(needsRulePanelSample(game, home, split, serviceActive = true, standaloneControl = false))
        assertTrue(needsRulePanelSample(game, home, split, serviceActive = false, standaloneControl = true))
        assertTrue(!needsRulePanelSample(home, "org.reader", split, serviceActive = true, standaloneControl = false))
    }

    @Test
    fun onlySystemAnnouncementsReadTextAndOnlyRealTransitionsAreReported() {
        assertNull(report(game, "Announcement", signal = WindowSignal.ANNOUNCEMENT))
        assertNull(report("org.reader", "Announcement", signal = WindowSignal.ANNOUNCEMENT))
        assertNull(report("com.android.systemui", "NotificationShadeWindowView", signal = WindowSignal.ANNOUNCEMENT) { "overview" })
        assertEquals(
            WindowCategory.RECENTS_OVERVIEW,
            report("com.android.systemui", "FrameLayout", signal = WindowSignal.ANNOUNCEMENT) { "最近任务" }
        )
        assertEquals(WindowCategory.HOME_DESKTOP, report(home, "Launcher", signal = WindowSignal.ANNOUNCEMENT) { "桌面" })
        assertNull(report(home, "Launcher"))
    }

    @Test
    fun backgroundUpdatesFromConfiguredGameCannotStealAnotherAppsForeground() {
        assertEquals(WindowCategory.NORMAL_APP, report(game, "GameActivity", 1))
        assertEquals(WindowCategory.NORMAL_APP, report("org.reader", "BookActivity", 2))
        repeat(20) {
            assertNull(report(game, "SurfaceView", 1, WindowSignal.CONTENT))
        }
        assertNull(report("org.reader", "BookActivity", 2))
        assertEquals(WindowCategory.NORMAL_APP, report(game, "SurfaceView", 1, WindowSignal.FOCUS))
        assertEquals(WindowCategory.HOME_DESKTOP, report(home, "Launcher", 3))
        assertEquals(WindowCategory.NORMAL_APP, report(game, "SurfaceView", 1, WindowSignal.CONTENT))
    }

    @Test
    fun differentChannelAndSimilarPackageNamesDoNotBorrowFixedGameRule() {
        report("org.reader", "BookActivity")
        assertNull(report(game.lowercase(), "SurfaceView", signal = WindowSignal.FOCUS))
        assertNull(report("$game.channel", "SurfaceView", signal = WindowSignal.FOCUS))
        assertEquals(WindowCategory.NORMAL_APP, report(game, "SurfaceView", signal = WindowSignal.FOCUS))
        assertNull(report("org.reader", "TextView", signal = WindowSignal.CONTENT))
        assertEquals(WindowCategory.NORMAL_APP, report("org.reader", "TextView", signal = WindowSignal.FOCUS))
        assertEquals(WindowCategory.NORMAL_APP, report("games.imechanic", "games.imechanic.OverviewActivity"))
        assertEquals(WindowCategory.NORMAL_APP, report("org.volume.reader", "org.volume.reader.VolumeActivity"))
    }

    @Test fun backgroundContentIsNotPermissionToOpenEitherCamera() {
        val face = AppRotationRule.FOLLOW_ROTATEYES
        for (entry in listOf(AppScreenRules(face), AppScreenRules(inner = face),
            AppScreenRules(face, AppRotationRule.FORCE_LANDSCAPE_RIGHT))) {
            report(home, "Launcher")
            fun emit(signal: WindowSignal) = tracker.accept(
                signal, ++clock, 2, game, "GameActivity", setOf(home), mapOf(game to entry)
            ) { error("No application text needed") }
            val content = emit(WindowSignal.CONTENT)
            if (entry.outer == entry.inner) assertNull(content)
            else assertEquals(WindowCategory.NORMAL_APP, content)
            val hint = ForegroundWindow(game, confirmed = false)
            val settings = AppSettings(perAppRules = mapOf(game to entry))
            for (panel in DisplayFoldProfile.entries) assertTrue(!hint.allowsAutomaticCapture(settings, panel))
            assertEquals(WindowCategory.NORMAL_APP, emit(WindowSignal.FOCUS))
            assertNull(emit(WindowSignal.FOCUS))
            assertTrue(ForegroundWindow(game).allowsAutomaticCapture(settings, DisplayFoldProfile.INNER_UNFOLDED) ||
                ForegroundWindow(game).allowsAutomaticCapture(settings, DisplayFoldProfile.OUTER_OR_SLAB))
        }
    }

    @Test fun contentAndFocusBurstsDoNotRepublishAnActiveGame() {
        assertEquals(WindowCategory.NORMAL_APP, report(game, "GameActivity"))
        repeat(10_000) {
            assertNull(report(game, "View", signal = WindowSignal.CONTENT))
            assertNull(report(game, "View", signal = WindowSignal.FOCUS))
        }
        assertEquals(WindowCategory.NORMAL_APP, report(game, "NewActivity", 2))
    }

    @Test
    fun ownAppComposeViewsAcceptedOwnOverlayIgnoredAndDirectGameContentAllowed() {
        assertEquals(WindowCategory.NORMAL_APP, report(game, "GameActivity", 10))
        // Overlay view and trampoline must never displace the active game.
        assertNull(report(own, "dev.rotateyes.rotation.OrientationOverlayView", 11))
        assertNull(report(own, "android.view.View", 11))
        assertNull(report(own, "dev.rotateyes.service.ForegroundTrampolineActivity", 11))
        // Returning to Rotateyes Compose root (FrameLayout) MUST release the fixed game!
        assertEquals(WindowCategory.NORMAL_APP, report(own, "android.widget.FrameLayout", 12))
        // Direct jump from Rotateyes to a configured game via CONTENT must be accepted.
        assertEquals(WindowCategory.NORMAL_APP, report(game, "SurfaceView", 13, WindowSignal.CONTENT))
    }

    @Test
    fun hyperOsHomeFocusViewsAndClockDomainJumpsNeverWedgeTracker() {
        assertEquals(WindowCategory.NORMAL_APP, report(game, "GameActivity", 10, time = 1_700_000_000_000L))
        // Normal ImageView focus on launcher is still ignored.
        assertNull(report(home, "android.widget.ImageView", 1, WindowSignal.FOCUS, time = 1_700_000_000_100L))
        // HyperOS CellLayout focus restores HOME_DESKTOP, even after a wall-clock -> uptime clock-domain jump.
        assertEquals(
            WindowCategory.HOME_DESKTOP,
            report(home, "com.miui.home.launcher.CellLayout", 1, WindowSignal.FOCUS, time = 50_000L)
        )
        assertEquals(
            WindowCategory.NORMAL_APP,
            report(game, "GameActivity", 10, WindowSignal.STATE, time = 50_100L)
        )
    }

    @Test
    fun obfuscatedOverlayViewClassNameNeverDisplacesConfiguredGame() {
        val minifiedTracker = ForegroundWindowTracker(own, overlayViewClass = "p0.a")
        assertEquals(
            WindowCategory.NORMAL_APP,
            minifiedTracker.accept(WindowSignal.STATE, 100L, 10, game, "GameActivity", setOf(home), rules) { "" }
        )
        assertNull(
            minifiedTracker.accept(WindowSignal.STATE, 101L, 11, own, "p0.a", setOf(home), rules) { "" }
        )
        assertEquals(
            WindowCategory.NORMAL_APP,
            minifiedTracker.accept(WindowSignal.STATE, 102L, 12, own, "android.widget.FrameLayout", setOf(home), rules) { "" }
        )
    }

    @Test fun fastPathKeepsLauncherContentTransitionsAndFaceConfirmation() {
        val homes = setOf(home)
        report("reader", "Article")
        repeat(10_000) {
            assertTrue(tracker.canSkip(WindowSignal.CONTENT, "reader", homes))
            assertTrue(tracker.canSkip(WindowSignal.CONTENT, game, homes))
            assertTrue(tracker.canSkip(WindowSignal.FOCUS, "reader", homes))
        }
        assertTrue(!tracker.canSkip(WindowSignal.FOCUS, game, homes))
        for (owner in listOf(home, "com.android.systemui")) {
            assertTrue(!tracker.canSkip(WindowSignal.CONTENT, owner, homes))
        }
        assertEquals(WindowCategory.RECENTS_OVERVIEW, report(home, "RecentsView", 3, WindowSignal.CONTENT))
        assertTrue(!tracker.canSkip(WindowSignal.CONTENT, game, homes))
        assertEquals(WindowCategory.NORMAL_APP, report(game, "SurfaceView", 4, WindowSignal.CONTENT))
        // A rule added on a second screen MUST NOT treat a mere content update as confirmation.
        val face = mapOf(game to AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES))
        fun signal(s: WindowSignal) = tracker.accept(s, ++clock, 4, game, "SurfaceView", homes, face) {
            error("Application text must remain private")
        }
        assertNull(signal(WindowSignal.CONTENT))
        assertTrue(!tracker.canSkip(WindowSignal.FOCUS, game, homes))
        assertEquals(WindowCategory.NORMAL_APP, signal(WindowSignal.FOCUS))
        assertTrue(tracker.canSkip(WindowSignal.FOCUS, game, homes))
        assertNull(signal(WindowSignal.FOCUS))
        assertTrue(!tracker.canSkip(WindowSignal.STATE, game, homes))
    }

    @Test
    fun adoptResolvedWindowAndClearForMultiWindowKeepTrackerConsistent() {
        assertEquals(WindowCategory.NORMAL_APP, report(game, "GameActivity", 10, time = 100L))
        // Game shrinks into a floating mini-window over Home Desktop -> tracker adopts Home backdrop.
        tracker.adoptResolvedWindow(eventTime = 200L, windowId = 1, pkg = home, category = WindowCategory.HOME_DESKTOP)
        assertTrue(!tracker.canSkip(WindowSignal.CONTENT, game, setOf(home)))
        assertNull("Already on Home Desktop: duplicate Home STATE is ignored", report(home, "Launcher", 1, time = 210L))

        // Entering Split-Screen clears single-app ownership so returning to game later re-triggers transition.
        tracker.clearForMultiWindow(eventTime = 300L)
        assertEquals(WindowCategory.NORMAL_APP, report(game, "GameActivity", 10, time = 400L))
    }

    @Test
    fun oemFreeformAndPipShellChromeClassifiedAsIgnore() {
        val chromeClasses = listOf(
            "com.miui.freeform.MiuiFreeformCaptionView",
            "com.android.wm.shell.pip.phone.PipMenuActivity",
            "com.android.wm.shell.bubbles.BubbleBarView",
            "com.miui.securitycenter.SidebarDockView",
            "com.oem.FloatBallOverlay"
        )
        for (cls in chromeClasses) {
            assertEquals(
                "Expected $cls to be ignored as shell chrome",
                WindowCategory.IGNORE,
                LauncherGuardPolicy.classifyWindow("com.android.systemui", cls, setOf(home))
            )
            assertEquals(
                "Expected $cls under OEM helper package to be ignored",
                WindowCategory.IGNORE,
                LauncherGuardPolicy.classifyWindow("com.miui.freeform", cls, setOf(home))
            )
        }
    }

    @Test fun skipOnlyEventsThatCannotChangeTheTrackedWindow() {
        val homes = setOf(home)
        for ((source, cls) in listOf(game to "GameActivity", own to main, home to "Launcher",
            home to "RecentsView", "reader" to "Article")
        ) for (target in listOf(game, own, "other", home, "com.android.systemui", " $home ")) {
            for (signal in WindowSignal.entries) {
                val windows = ForegroundWindowTracker(own)
                windows.accept(WindowSignal.STATE, 1, 1, source, cls, homes, rules) { "" }
                if (!windows.canSkip(signal, target, homes)) continue
                assertNull("$source -> $target $signal", windows.accept(
                    signal, 2, 2, target.trim(), "RecentsView", homes, rules
                ) { error("No hint needed for ignored events") })
            }
        }
    }
}
