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
import dev.rotateyes.core.display.LauncherGuardPolicy
import dev.rotateyes.core.display.WindowCategory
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

    private var lastReportedPkg: String? = null
    private var lastReportedCategory: WindowCategory? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        liveServiceRef = java.lang.ref.WeakReference(this)
        refreshHomePackages()
        lastReportedPkg = null
        lastReportedCategory = null
        _isRunning.value = true
        val app = application as? RotateyesApplication ?: return
        app.container.appScope.launch {
            app.container.awaitSettings()
            app.container.attemptAutoRecovery(reason = "accessibility_connected")
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val app = application as? RotateyesApplication ?: return
        app.container.onDisplayConfigurationChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val type = event.eventType
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty()) return
        if (homePackages.isEmpty()) refreshHomePackages()
        val systemWindow = pkg == "com.android.systemui" || pkg in homePackages
        val app = application as? RotateyesApplication
        val isPackageSwitch = pkg != lastReportedPkg
        val isRuledOrPostLauncherSwitch = isPackageSwitch && !systemWindow && (
            lastReportedCategory?.isHomeOrRecents() == true ||
                app?.container?.settings?.value?.perAppRules?.containsKey(pkg) == true
            )
        // Content/focus changes are high-volume inside an active app. Keep O(1) instant drop for
        // same-app UI updates, while still catching resumed games/apps on HyperOS that omit
        // TYPE_WINDOW_STATE_CHANGED when returning from Home/Recents or switching to a ruled app.
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            !systemWindow &&
            !isRuledOrPostLauncherSwitch
        ) return
        val cls = event.className?.toString()
        // Fast-path filter: for non-window-state events, ONLY inspect explicit Home/Recents
        // transitions OR verified cross-package switches into a ruled/post-launcher app.
        when (type) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> Unit
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                if (!isRuledOrPostLauncherSwitch) {
                    val clsLower = cls.orEmpty().lowercase()
                    val looksLikeRecentsOrHome = pkg in homePackages ||
                        clsLower.contains("recents") ||
                        clsLower.contains("overview") ||
                        clsLower.contains("taskview") ||
                        clsLower.contains("taskstack")
                    if (!looksLikeRecentsOrHome) return
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (!isRuledOrPostLauncherSwitch) {
                    // Only catch QuickStep Recents overlays (e.g. HyperOS RecentsView / TaskStackView)
                    // that don't emit TYPE_WINDOW_STATE_CHANGED; ignore background home clock/widgets.
                    val clsLower = cls.orEmpty().lowercase()
                    val isRecentsView = clsLower.contains("recents") ||
                        clsLower.contains("taskstack") ||
                        clsLower.contains("taskview") ||
                        clsLower.contains("overview")
                    if (!isRecentsView) return
                }
            }
            AccessibilityEvent.TYPE_ANNOUNCEMENT -> Unit
            else -> return
        }

        val hintText = if (systemWindow) {
            buildString {
                event.contentDescription?.let { append(it).append(' ') }
                event.text.forEach { append(it).append(' ') }
            }
        } else null
        if (type == AccessibilityEvent.TYPE_ANNOUNCEMENT) {
            val hint = hintText.orEmpty().lowercase()
            if (HOME_OR_RECENTS_HINTS.none { hint.contains(it) }) return
        }

        val category = LauncherGuardPolicy.classifyWindow(
            packageName = pkg,
            className = cls,
            homePackages = homePackages,
            eventHintText = hintText
        )
        if (category == WindowCategory.IGNORE) return

        if (app != null && app.container.needsAutoRecoveryFastCheck()) {
            app.container.attemptAutoRecovery(reason = "accessibility_window")
        }

        if (lastReportedPkg == pkg && lastReportedCategory == category) return
        lastReportedPkg = pkg
        lastReportedCategory = category

        val shortCls = cls?.substringAfterLast('.')?.takeIf { it.isNotBlank() } ?: "?"
        val catLabel = when (category) {
            WindowCategory.HOME_DESKTOP -> "系统桌面"
            WindowCategory.RECENTS_OVERVIEW -> "系统多任务"
            WindowCategory.NORMAL_APP -> "普通应用"
            WindowCategory.IGNORE -> "忽略"
        }
        _lastWindowDiagnostic.value = "$pkg/$shortCls → $catLabel"

        app?.container?.onForegroundAppChanged(packageName = pkg, windowCategory = category)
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
        liveServiceRef = null
        _isRunning.value = false
        _lastWindowDiagnostic.value = "未运行"
        lastReportedPkg = null
        lastReportedCategory = null
        val app = application as? RotateyesApplication ?: return
        app.container.onForegroundAppChanged(packageName = "", windowCategory = WindowCategory.NORMAL_APP)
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
        homePackages = resolved
    }

    companion object {
        private val HOME_OR_RECENTS_HINTS = listOf("最近任务", "多任务", "recents", "overview", "主屏幕", "桌面")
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
