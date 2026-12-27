// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.app

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.app.KeyguardManager
import android.view.Display
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.display.ForegroundRuleSession
import dev.rotateyes.core.display.LauncherGuardPolicy
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.fsm.FixedOrientationGuard
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.rotation.OverlayRotationController
import dev.rotateyes.rotation.RotationController
import dev.rotateyes.rotation.RuleStatus
import dev.rotateyes.rotation.SystemSettingsRotationController
import dev.rotateyes.sensor.ScreenStateMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Zero-camera standalone per-app rule controller active when the AI face-rotation service is OFF.
 * Unifies the former 3 shadow boolean flows into a single authoritative
 * [activeOverride] [StateFlow] and strictly unregisters DisplayListener on screen-off for zero
 * asleep wakeups.
 */
internal class StandaloneRuleController(
    private val appContext: Context,
    appScope: CoroutineScope,
    private val powerManager: PowerManager,
    private val keyguardManager: KeyguardManager,
    private val overlayController: OverlayRotationController,
    private val systemSettingsController: SystemSettingsRotationController,
    private val ruleSession: ForegroundRuleSession,
    private val isServiceActive: () -> Boolean,
    private val currentSettings: () -> AppSettings,
    private val currentForegroundPackage: () -> String,
    private val currentDisplayGeometry: () -> DisplayGeometry,
    private val currentLiveDisplayGeometry: () -> DisplayGeometry?,
    private val currentDisplayOrientation: () -> ScreenOrientation,
    private val isPanelChanged: (DisplayGeometry) -> Boolean,
    private val onFoldProfileChanged: (DisplayGeometry, Boolean) -> Unit,
    private val onSamePanelGeometryRefreshed: (DisplayGeometry) -> Unit,
    private val onDisplayConfigResume: () -> Unit,
    private val endDiagnosticSession: () -> Unit,
    private val applyFixedRule: (ScreenOrientation, Boolean) -> Unit,
    private val applyGravitySensorRule: () -> Unit,
    private val applySystemControlRule: (Boolean) -> Unit,
    private val checkFixedRule: (ScreenOrientation) -> Boolean,
    private val recordRuleTrace: (RuleStatus, String) -> Unit
) {
    private val displays = appContext.getSystemService(DisplayManager::class.java)
    private val guard = FixedOrientationGuard(appScope)

    var controller: RotationController? = null
        private set

    private var screenMonitor: ScreenStateMonitor? = null
    private var displayRegistered = false
    private var lastObservedOrientation: ScreenOrientation? = null
    private var holdingFixedInRecents = false

    private val _activeOverride = MutableStateFlow<EffectiveForegroundOverride>(EffectiveForegroundOverride.None)
    val activeOverride: StateFlow<EffectiveForegroundOverride> = _activeOverride.asStateFlow()

    val isWatchingFixed: Boolean get() = guard.isWatching

    fun isScreenAwakeUnlocked(): Boolean = screenMonitor?.refresh() == true

    fun checkFixedNow() = guard.checkNow()

    fun clearGuard() = guard.clear()

    fun resetObservedOrientation() {
        lastObservedOrientation = null
    }

    fun adoptTransferredController(transferred: RotationController) {
        controller = transferred
    }

    fun onFoldProfileChanged(newProfile: DisplayFoldProfile) {
        holdingFixedInRecents = false
        guard.clear()
        controller?.onFoldProfileChanged(newProfile)
    }

    private fun registerDisplay() {
        if (displayRegistered) return
        if (runCatching { displays?.registerDisplayListener(displayListener, null) }.isSuccess && displays != null) {
            displayRegistered = true
        }
    }

    private fun unregisterDisplay() {
        if (!displayRegistered) return
        displayRegistered = false
        runCatching { displays?.unregisterDisplayListener(displayListener) }
    }

    // A 90° -> 270° change is still landscape. Configuration callbacks alone can miss it.
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || isServiceActive()) return
            // ScreenStateMonitor.refresh() invokes onScreenOff (which reconciles fold-to-sleep
            // panel swaps before touching Settings.System). Proceed only while awake & unlocked.
            if (screenMonitor?.refresh() != true) return
            val geometry = currentLiveDisplayGeometry() ?: return
            if (isPanelChanged(geometry)) {
                onFoldProfileChanged(geometry, true)
            } else {
                onSamePanelGeometryRefreshed(geometry)
                if (geometry.currentOrientation != lastObservedOrientation) {
                    lastObservedOrientation = geometry.currentOrientation
                    systemSettingsController.onDisplayObserved(geometry.currentOrientation)
                    if (_activeOverride.value == EffectiveForegroundOverride.ForceSystemControl) {
                        applySystemControlRule(geometry.isNaturalLandscape)
                    } else {
                        guard.checkNow()
                    }
                }
            }
        }
    }

    private fun watchDisplay() {
        if (screenMonitor != null) return
        val monitor = ScreenStateMonitor(
            appContext,
            onScreenOff = {
                unregisterDisplay()
                guard.clear()
                holdingFixedInRecents = false
                _activeOverride.value = EffectiveForegroundOverride.None
                // Reconcile panel swap BEFORE yieldToSystem() so fold-to-screen-off never restores
                // the departed panel's Settings snapshot onto the newly active cover screen.
                val liveGeo = currentLiveDisplayGeometry()
                if (liveGeo != null && isPanelChanged(liveGeo)) {
                    onFoldProfileChanged(liveGeo, false)
                } else {
                    controller?.yieldToSystem()
                }
            },
            onScreenUnlocked = {
                if (!isServiceActive() && screenMonitor != null) {
                    registerDisplay()
                    onDisplayConfigResume()
                }
            }
        )
        screenMonitor = monitor
        runCatching { monitor.start() }.onFailure {
            // Do not strand a transferred lock, or prevent retry on the next window.
            release()
            return
        }
        if (monitor.refresh()) registerDisplay()
    }

    private fun stopWatchingDisplay() {
        guard.clear()
        val monitor = screenMonitor ?: return
        screenMonitor = null
        lastObservedOrientation = null
        monitor.stop()
        unregisterDisplay()
    }

    fun applyForCurrentApp(
        packageName: String,
        windowCategory: WindowCategory,
        sample: DisplayGeometry? = null,
        newWindowReassert: Boolean = false
    ) {
        val activeSettings = currentSettings()
        if (windowCategory == WindowCategory.RECENTS_OVERVIEW &&
            controller != null &&
            (_activeOverride.value is EffectiveForegroundOverride.ForceFixed || holdingFixedInRecents)
        ) {
            val geometry = sample ?: currentDisplayGeometry()
            val recentsPolicy = LauncherGuardPolicy.resolveForegroundOverride(
                rule = AppRotationRule.DEFAULT,
                windowCategory = WindowCategory.RECENTS_OVERVIEW,
                outerPolicy = activeSettings.outerLauncherPolicy,
                innerPolicy = activeSettings.innerLauncherPolicy,
                foldProfile = geometry.foldProfile,
                isNaturalLandscape = geometry.isNaturalLandscape
            )
            if (recentsPolicy != EffectiveForegroundOverride.LauncherNaturalLock) {
                holdingFixedInRecents = true
                guard.clear()
                overlayController.suspendForLauncher(lockNatural = false, coherentOrientation = null)
                _activeOverride.value = EffectiveForegroundOverride.None
                return
            }
        }
        holdingFixedInRecents = false
        val saved = activeSettings.perAppRules[packageName]
        if (saved == null || packageName.isEmpty() || windowCategory != WindowCategory.NORMAL_APP) {
            release()
            return
        }
        val geometry = sample ?: currentDisplayGeometry()
        val rule = saved.ruleFor(geometry.foldProfile)
        if (rule == AppRotationRule.DEFAULT || rule == AppRotationRule.FOLLOW_ROTATEYES) {
            // A covered screen with no lock can unfold onto a configured one without a new window.
            val watchPanel = saved.outer != saved.inner
            release(keepPanelWatch = watchPanel)
            if (watchPanel) watchDisplay()
            return
        }
        val override = ruleSession.overrideFor(packageName) ?: LauncherGuardPolicy.resolveForegroundOverride(
            rule = rule,
            windowCategory = windowCategory,
            outerPolicy = activeSettings.outerLauncherPolicy,
            innerPolicy = activeSettings.innerLauncherPolicy,
            foldProfile = geometry.foldProfile,
            isNaturalLandscape = geometry.isNaturalLandscape
        )
        endDiagnosticSession()

        val fixed = override as? EffectiveForegroundOverride.ForceFixed
        if (fixed == null) guard.clear()
        val targetController = overlayController.takeIf {
            it.hasPermission() ||
                (override != EffectiveForegroundOverride.ForceSystemControl && systemSettingsController.hasPermission())
        }
        if (targetController == null) {
            val missingMsg = if (override == EffectiveForegroundOverride.ForceSystemControl) {
                "$packageName · 依据系统控制中心缺少悬浮窗权限"
            } else {
                "$packageName · 独立规则跳过（缺少悬浮窗/系统设置权限）"
            }
            recordRuleTrace(RuleStatus.MISSING_PERMISSION, missingMsg)
            release()
            return
        }

        if (controller != targetController) {
            stopWatchingDisplay()
            controller?.release()
            controller = targetController
            targetController.attach(geometry.currentOrientation)
        }
        watchDisplay()
        if (screenMonitor?.refresh() != true) return
        lastObservedOrientation = geometry.currentOrientation
        _activeOverride.value = override

        when (override) {
            EffectiveForegroundOverride.ForceSystemControl -> {
                applySystemControlRule(geometry.isNaturalLandscape)
            }
            EffectiveForegroundOverride.ForceSystemAutoRotate -> {
                applyGravitySensorRule()
            }
            EffectiveForegroundOverride.LockCurrent -> {
                val cur = currentDisplayOrientation()
                targetController.applyForceFixedOrientation(cur)
                recordRuleTrace(
                    RuleStatus.KEEP_CURRENT,
                    "$packageName → 独立规则(纯锁定 ${cur.shortLabelForDisplay(geometry.isNaturalLandscape)})"
                )
            }
            is EffectiveForegroundOverride.ForceFixed -> {
                val target = override.orientation
                if (guard.owns(packageName, target)) {
                    if (newWindowReassert) guard.onNewWindow() else guard.checkNow()
                    return
                }
                applyFixedRule(target, geometry.isNaturalLandscape)
                guard.start(
                    packageName = packageName,
                    target = target,
                    isEligible = {
                        !isServiceActive() && currentForegroundPackage() == packageName &&
                            controller === targetController &&
                            powerManager.isInteractive && !keyguardManager.isKeyguardLocked
                    },
                    needsReassert = { checkFixedRule(target) },
                    reassert = { targetController.applyForceFixedOrientation(target) }
                )
            }
            else -> release()
        }
    }

    fun release(transfer: Boolean = false, keepPanelWatch: Boolean = false) {
        holdingFixedInRecents = false
        if (keepPanelWatch) guard.clear() else stopWatchingDisplay()
        val active = controller ?: return
        if (!transfer) active.release()
        controller = null
        _activeOverride.value = EffectiveForegroundOverride.None
    }
}
