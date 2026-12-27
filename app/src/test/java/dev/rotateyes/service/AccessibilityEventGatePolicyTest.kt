// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.service

import android.view.accessibility.AccessibilityEvent
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.PowerSaveModePolicy
import dev.rotateyes.core.model.PowerSavePolicyResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityEventGatePolicyTest {

    @Test
    fun screenOffDropsContentFocusAndAnnouncement() {
        val mode = AccessibilityEventGatePolicy.resolveMode(
            isScreenInteractive = false,
            hasLoadedSettings = true,
            hasAcceptedTransition = true,
            currentCategory = WindowCategory.HOME_DESKTOP,
            isOwnPackageForeground = false,
            settings = AppSettings(
                serviceDesiredEnabled = true,
                perAppRules = mapOf("com.miHoYo.Yuanshen" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_LEFT))
            )
        )
        assertEquals(A11yPowerMode.SCREEN_OFF_SILENT, mode)
        assertEquals(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEventGatePolicy.eventTypesFor(mode)
        )
        assertEquals(0, AccessibilityEventGatePolicy.eventTypesFor(mode) and AccessibilityEvent.TYPE_WINDOWS_CHANGED)
    }

    @Test
    fun idleGlobalOffWithNoRulesUsesMinimalStateOnly() {
        val mode = AccessibilityEventGatePolicy.resolveMode(
            isScreenInteractive = true,
            hasLoadedSettings = true,
            hasAcceptedTransition = true,
            currentCategory = WindowCategory.HOME_DESKTOP,
            isOwnPackageForeground = false,
            settings = AppSettings(serviceDesiredEnabled = false, perAppRules = emptyMap())
        )
        assertEquals(A11yPowerMode.IDLE_MINIMAL, mode)
        assertEquals(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEventGatePolicy.eventTypesFor(mode)
        )
        assertEquals(0, AccessibilityEventGatePolicy.eventTypesFor(mode) and AccessibilityEvent.TYPE_WINDOWS_CHANGED)
    }

    @Test
    fun defaultConfigNormalAppDrops25HzContentStream() {
        val defaultActive = AppSettings(
            serviceDesiredEnabled = true,
            perAppRules = emptyMap(),
            outerRotationEngine = OuterRotationEngine.SYSTEM_COHERENT,
            outerLauncherPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
            innerLauncherPolicy = InnerLauncherPolicy.ALLOW_ROTATE
        )
        val mode = AccessibilityEventGatePolicy.resolveMode(
            isScreenInteractive = true,
            hasLoadedSettings = true,
            hasAcceptedTransition = true,
            currentCategory = WindowCategory.NORMAL_APP,
            isOwnPackageForeground = false,
            settings = defaultActive
        )
        assertEquals(A11yPowerMode.NORMAL_APP_GATED, mode)
        val mask = AccessibilityEventGatePolicy.eventTypesFor(mode)
        assertTrue((mask and AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) != 0)
        assertTrue((mask and AccessibilityEvent.TYPE_VIEW_FOCUSED) != 0)
        assertTrue((mask and AccessibilityEvent.TYPE_ANNOUNCEMENT) != 0)
        assertTrue((mask and AccessibilityEvent.TYPE_WINDOWS_CHANGED) != 0)
        assertEquals(0, mask and AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
    }

    @Test
    fun perAppRulesOverlayOrRecentsLockRetainsContentForHyperOsRecents() {
        val withRules = AppSettings(
            serviceDesiredEnabled = true,
            perAppRules = mapOf("com.miHoYo.Yuanshen" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT))
        )
        val withOverlayEngine = AppSettings(
            serviceDesiredEnabled = true,
            outerRotationEngine = OuterRotationEngine.OVERLAY_APP_ONLY
        )
        val withOuterRecentsLock = AppSettings(
            serviceDesiredEnabled = true,
            outerLauncherPolicy = OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS
        )
        val withInnerLock = AppSettings(
            serviceDesiredEnabled = true,
            innerLauncherPolicy = InnerLauncherPolicy.LOCK_NATURAL
        )

        // When the foreground app itself is ruled, keep FULL_WATCH so HyperOS Recents CONTENT works.
        val ruledForegroundMode = AccessibilityEventGatePolicy.resolveMode(
            isScreenInteractive = true,
            hasLoadedSettings = true,
            hasAcceptedTransition = true,
            currentCategory = WindowCategory.NORMAL_APP,
            isOwnPackageForeground = false,
            settings = withRules,
            isCurrentAppRuled = true
        )
        assertEquals(A11yPowerMode.FULL_WATCH, ruledForegroundMode)
        assertTrue(
            (AccessibilityEventGatePolicy.eventTypesFor(ruledForegroundMode) and AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) != 0
        )

        // When another app is ruled but the current foreground app is unruled (default native engine),
        // drop 25 Hz CONTENT Binder IPC while keeping STATE/FOCUS/ANNOUNCEMENT live.
        val unruledForegroundMode = AccessibilityEventGatePolicy.resolveMode(
            isScreenInteractive = true,
            hasLoadedSettings = true,
            hasAcceptedTransition = true,
            currentCategory = WindowCategory.NORMAL_APP,
            isOwnPackageForeground = false,
            settings = withRules,
            isCurrentAppRuled = false
        )
        assertEquals(A11yPowerMode.NORMAL_APP_GATED, unruledForegroundMode)
        assertEquals(0, AccessibilityEventGatePolicy.eventTypesFor(unruledForegroundMode) and AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)

        for (cfg in listOf(withOverlayEngine, withOuterRecentsLock, withInnerLock)) {
            val mode = AccessibilityEventGatePolicy.resolveMode(
                isScreenInteractive = true,
                hasLoadedSettings = true,
                hasAcceptedTransition = true,
                currentCategory = WindowCategory.NORMAL_APP,
                isOwnPackageForeground = false,
                settings = cfg
            )
            assertEquals(A11yPowerMode.FULL_WATCH, mode)
            assertTrue(
                (AccessibilityEventGatePolicy.eventTypesFor(mode) and AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) != 0
            )
        }
    }

    @Test
    fun homeRecentsOwnAppAndColdStartRetainFullWatch() {
        val defaultActive = AppSettings(serviceDesiredEnabled = true)
        assertEquals(
            A11yPowerMode.FULL_WATCH,
            AccessibilityEventGatePolicy.resolveMode(
                isScreenInteractive = true,
                hasLoadedSettings = false,
                hasAcceptedTransition = false,
                currentCategory = null,
                isOwnPackageForeground = false,
                settings = defaultActive
            )
        )
        assertEquals(
            A11yPowerMode.FULL_WATCH,
            AccessibilityEventGatePolicy.resolveMode(
                isScreenInteractive = true,
                hasLoadedSettings = true,
                hasAcceptedTransition = true,
                currentCategory = WindowCategory.HOME_DESKTOP,
                isOwnPackageForeground = false,
                settings = defaultActive
            )
        )
        assertEquals(
            A11yPowerMode.FULL_WATCH,
            AccessibilityEventGatePolicy.resolveMode(
                isScreenInteractive = true,
                hasLoadedSettings = true,
                hasAcceptedTransition = true,
                currentCategory = WindowCategory.NORMAL_APP,
                isOwnPackageForeground = true,
                settings = defaultActive
            )
        )
    }

    @Test fun pauseGlobalInBatterySaverOnlySilencesUnusedSubscriptions() {
        val raw = AppSettings(serviceDesiredEnabled = true, powerSaveModePolicy = PowerSaveModePolicy.PAUSE_GLOBAL)
        fun mode(s: AppSettings, saving: Boolean, ruled: Boolean = false) = AccessibilityEventGatePolicy.resolveMode(
            true, true, true, WindowCategory.NORMAL_APP, false,
            PowerSavePolicyResolver.resolve(s, saving).effectiveSettings,
            isCurrentAppRuled = ruled
        )
        assertEquals(A11yPowerMode.NORMAL_APP_GATED, mode(raw, false))
        assertEquals(A11yPowerMode.IDLE_MINIMAL, mode(raw, true))
        for (rule in listOf(AppRotationRule.FOLLOW_ROTATEYES, AppRotationRule.FORCE_LANDSCAPE_RIGHT)) {
            val configured = raw.copy(perAppRules = mapOf("player" to AppScreenRules(rule)))
            assertEquals(A11yPowerMode.FULL_WATCH, mode(configured, true, ruled = true))
            assertEquals(A11yPowerMode.FULL_WATCH, mode(configured, false, ruled = true))
            assertEquals(A11yPowerMode.NORMAL_APP_GATED, mode(configured, true, ruled = false))
            assertEquals(A11yPowerMode.NORMAL_APP_GATED, mode(configured, false, ruled = false))
        }
    }
}
