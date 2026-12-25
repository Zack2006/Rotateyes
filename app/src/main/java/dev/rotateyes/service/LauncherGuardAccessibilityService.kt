// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import dev.rotateyes.app.RotateyesApplication
import dev.rotateyes.core.display.ForegroundWindowTracker
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.display.WindowSignal
import dev.rotateyes.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Optional ultra-lightweight foreground App & Launcher/Recents detector.
 *
 * Does not request the view tree. Reads package and class names, and uses event hints
 * only from the launcher and system UI to distinguish Recents. Never stores hint text.
 */
class LauncherGuardAccessibilityService : AccessibilityService() {

    @Volatile
    private var homePackages: Set<String> = emptySet()

    private var tracker: ForegroundWindowTracker? = null
    private var connectionJob: Job? = null
    private var delayedContent: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        liveServiceRef = java.lang.ref.WeakReference(this)
        refreshHomePackages()
        tracker = ForegroundWindowTracker(packageName, MainActivity::class.java.name)
        _isRunning.value = true
        val app = application as? RotateyesApplication ?: return
        connectionJob?.cancel()
        connectionJob = app.container.appScope.launch {
            app.container.awaitInitialSettings()
            if (liveServiceRef?.get() === this@LauncherGuardAccessibilityService) {
                app.container.attemptAutoRecovery(reason = "accessibility_connected")
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (liveServiceRef?.get() !== this) return
        val app = application as? RotateyesApplication ?: return
        app.container.onDisplayConfigurationChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || liveServiceRef?.get() !== this) return
        val signal = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> WindowSignal.STATE
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> WindowSignal.FOCUS
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> WindowSignal.CONTENT
            AccessibilityEvent.TYPE_ANNOUNCEMENT -> WindowSignal.ANNOUNCEMENT
            else -> return
        }
        val app = application as? RotateyesApplication ?: return
        val pkg = event.packageName?.toString()?.trim() ?: return
        if (signal == WindowSignal.CONTENT && !app.container.hasLoadedSettings) {
            // Copy metadata only, never retain a recycled AccessibilityEvent. The tracker
            // discards delayed hints if a newer window arrived during settings load.
            val time = event.eventTime
            val id = event.windowId
            val cls = event.className?.toString()
            delayedContent?.cancel()
            delayedContent = app.container.appScope.launch {
                app.container.awaitInitialSettings()
                if (liveServiceRef?.get() !== this@LauncherGuardAccessibilityService) return@launch
                dispatchWindow(app, signal, time, id, pkg, cls, null)
            }
            return
        }
        dispatchWindow(app, signal, event.eventTime, event.windowId, pkg, event.className, event)
    }

    private fun dispatchWindow(
        app: RotateyesApplication, signal: WindowSignal, time: Long, id: Int, pkg: String,
        cls: CharSequence?, event: AccessibilityEvent?
    ) {
        val category = tracker?.accept(
            signal = signal,
            eventTime = time,
            windowId = id,
            pkg = pkg,
            className = cls,
            homePackages = homePackages,
            rules = app.container.settings.value.perAppRules
        ) {
            buildString {
                event?.contentDescription?.let { append(it).append(' ') }
                event?.text?.forEach { append(it).append(' ') }
            }
        } ?: return

        val shortCls = cls?.toString()?.substringAfterLast('.')?.takeIf { it.isNotBlank() } ?: "?"
        val catLabel = when (category) {
            WindowCategory.HOME_DESKTOP -> "系统桌面"
            WindowCategory.RECENTS_OVERVIEW -> "系统多任务"
            WindowCategory.NORMAL_APP -> "普通应用"
            WindowCategory.IGNORE -> "忽略"
        }
        _lastWindowDiagnostic.value = "$pkg/$shortCls → $catLabel"

        // Publish the target package before recovery can start any face probes.
        app.container.onForegroundAppChanged(
            packageName = pkg, windowCategory = category, confirmed = signal != WindowSignal.CONTENT
        )
        if (app.container.needsAutoRecoveryFastCheck()) {
            app.container.attemptAutoRecovery(reason = "accessibility_window")
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        clearState()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearState()
        super.onDestroy()
    }

    private fun clearState() {
        connectionJob?.cancel()
        connectionJob = null
        delayedContent?.cancel()
        delayedContent = null
        tracker = null
        // onDestroy may follow onUnbind, or arrive after a replacement has connected.
        if (liveServiceRef?.get() !== this) return
        liveServiceRef = null
        _isRunning.value = false
        _lastWindowDiagnostic.value = "未运行"
        val app = application as? RotateyesApplication ?: return
        app.container.onForegroundAppChanged(packageName = "", windowCategory = WindowCategory.NORMAL_APP)
        if (!app.container.settings.value.serviceDesiredEnabled && app.container.settings.value.hasFaceRules) {
            app.container.stopUnusedFaceService()
        }
    }

    private fun refreshHomePackages() {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = runCatching {
            packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                .mapNotNull { it.activityInfo?.packageName }
                .toMutableSet()
        }.getOrDefault(mutableSetOf())

        runCatching {
            packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
                ?.let { resolved += it }
        }
        // Always include well-known Xiaomi HyperOS / MIUI launcher packages as safety net
        resolved += "com.miui.home"
        resolved += "com.mi.android.globallauncher"
        // The chooser returned when there is no default launcher is not a home.
        resolved.remove("android")
        resolved.remove("com.android.systemui")
        homePackages = resolved
    }

    companion object {
        @Volatile
        private var liveServiceRef: java.lang.ref.WeakReference<LauncherGuardAccessibilityService>? = null

        fun activeService(): LauncherGuardAccessibilityService? = liveServiceRef?.get()

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _lastWindowDiagnostic = MutableStateFlow("尚未感知到窗口切换")
        val lastWindowDiagnostic: StateFlow<String> = _lastWindowDiagnostic.asStateFlow()

        fun isEnabledInSettings(context: Context): Boolean {
            if (_isRunning.value) return true
            val enabledServices = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull() ?: return false
            val expected = ComponentName(context, LauncherGuardAccessibilityService::class.java)
            val flat = expected.flattenToString()
            val shortFlat = expected.flattenToShortString()
            return enabledServices.split(':').any { entry ->
                entry.equals(flat, ignoreCase = true) || entry.equals(shortFlat, ignoreCase = true)
            }
        }
    }
}
