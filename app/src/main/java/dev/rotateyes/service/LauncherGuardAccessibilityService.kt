package dev.rotateyes.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
    private var lastReportedHome: Boolean? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        refreshHomePackages()
        lastReportedPkg = null
        lastReportedHome = null
        _isRunning.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty()) return
        val cls = event.className?.toString()

        if (homePackages.isEmpty()) {
            refreshHomePackages()
        }

        val category = LauncherGuardPolicy.classifyWindow(
            packageName = pkg,
            className = cls,
            homePackages = homePackages
        )
        if (category == WindowCategory.IGNORE) return

        val isHome = (category == WindowCategory.HOME_OR_RECENTS)
        if (lastReportedPkg == pkg && lastReportedHome == isHome) return
        lastReportedPkg = pkg
        lastReportedHome = isHome

        val app = application as? RotateyesApplication ?: return
        app.container.onForegroundAppChanged(packageName = pkg, isHomeOrRecents = isHome)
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
        lastReportedPkg = null
        lastReportedHome = null
        val app = application as? RotateyesApplication ?: return
        app.container.onForegroundAppChanged(packageName = "", isHomeOrRecents = false)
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
