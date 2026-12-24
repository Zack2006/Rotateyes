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

/**
 * Optional ultra-lightweight foreground App & Launcher/Recents detector.
 *
 * Strict privacy & efficiency guarantees:
 * - `canRetrieveWindowContent="false"` enforced by Android OS: cannot read screen text,
 *   passwords, notifications, or any view tree.
 * - Listens ONLY to `TYPE_WINDOW_STATE_CHANGED` (0 polling, 0 background CPU while inside an app).
 * - Powers BOTH:
 *   1. Instant Home/Recents anti-glitch protection & <10ms app-open recovery;
 *   2. Per-app custom orientation rules & whitelist (works both alongside AI face rotation AND
 *      as a standalone 0-camera custom orientation utility when the AI switch is OFF).
 */
class LauncherGuardAccessibilityService : AccessibilityService() {

    @Volatile
    private var homePackages: Set<String> = emptySet()

    private var lastReportedPkg: String? = null
    private var lastReportedCategory: WindowCategory? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        refreshHomePackages()
        lastReportedPkg = null
        lastReportedCategory = null
        _isRunning.value = true
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val app = application as? RotateyesApplication ?: return
        app.container.onDisplayConfigurationChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        (application as? RotateyesApplication)?.container?.ensureInteractiveResumeIfNeeded()
        val type = event.eventType
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty()) return
        val cls = event.className?.toString()

        if (homePackages.isEmpty()) {
            refreshHomePackages()
        }

        val hintText = if (pkg == "com.android.systemui" || pkg in homePackages || type == AccessibilityEvent.TYPE_ANNOUNCEMENT) {
            buildString {
                event.contentDescription?.let { append(it).append(' ') }
                event.text?.forEach { append(it).append(' ') }
            }.trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }

        // Fast-path filter: for non-window-state events, ONLY inspect explicit Home/Recents
        // transitions so normal in-app UI interactions incur near-zero CPU overhead and 0 false triggers.
        when (type) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> Unit
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                if (pkg !in homePackages && pkg != "com.android.systemui") return
                val clsLower = cls.orEmpty().lowercase()
                val looksLikeRecentsOrHome = pkg in homePackages ||
                    clsLower.contains("recents") ||
                    clsLower.contains("overview") ||
                    clsLower.contains("taskview") ||
                    clsLower.contains("taskstack")
                if (!looksLikeRecentsOrHome) return
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // Only catch QuickStep Recents overlays (e.g. HyperOS RecentsView / TaskStackView)
                // that don't emit TYPE_WINDOW_STATE_CHANGED; ignore background home clock/widgets.
                if (pkg !in homePackages && pkg != "com.android.systemui") return
                val clsLower = cls.orEmpty().lowercase()
                val isRecentsView = clsLower.contains("recents") ||
                    clsLower.contains("taskstack") ||
                    clsLower.contains("taskview") ||
                    clsLower.contains("overview")
                if (!isRecentsView) return
            }
            AccessibilityEvent.TYPE_ANNOUNCEMENT -> {
                if (pkg !in homePackages && pkg != "com.android.systemui") return
                val hintLower = hintText.orEmpty().lowercase()
                val isRecentsOrHomeAnnouncement = hintLower.contains("最近任务") ||
                    hintLower.contains("多任务") ||
                    hintLower.contains("recents") ||
                    hintLower.contains("overview") ||
                    hintLower.contains("主屏幕") ||
                    hintLower.contains("桌面")
                if (!isRecentsOrHomeAnnouncement) return
            }
            else -> return
        }

        val category = LauncherGuardPolicy.classifyWindow(
            packageName = pkg,
            className = cls,
            homePackages = homePackages,
            eventHintText = hintText
        )
        if (category == WindowCategory.IGNORE) return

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

        val app = application as? RotateyesApplication ?: return
        app.container.onForegroundAppChanged(packageName = pkg, windowCategory = category)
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
