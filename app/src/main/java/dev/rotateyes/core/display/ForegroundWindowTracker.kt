// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.model.AppRotationRule

internal enum class WindowSignal { STATE, FOCUS, CONTENT, ANNOUNCEMENT }

/**
 * Filters launcher transitions and transient windows before they reach either rule engine.
 * Only STATE identifies a new top-level window in an already foreground app. Content/focus
 * events can recover a missed package transition but never continuously reapply a rule.
 */
internal class ForegroundWindowTracker(
    private val ownPackage: String,
    private val mainActivityClass: String
) {
    private var lastPackage: String? = null
    private var lastCategory: WindowCategory? = null
    private var lastWindowId = -1
    private var lastActivityClass: String? = null
    private var lastEventTime = 0L

    fun accept(
        signal: WindowSignal,
        eventTime: Long,
        windowId: Int,
        pkg: String,
        className: CharSequence?,
        homePackages: Set<String>,
        rules: Map<String, AppRotationRule>,
        announcement: () -> String
    ): WindowCategory? {
        // Accessibility can batch events of different types independently. A delayed
        // launcher animation must not undo a newer game window.
        if (pkg.isBlank() || (eventTime > 0L && eventTime < lastEventTime)) return null
        val systemWindow = pkg == "com.android.systemui" || pkg in homePackages
        val sameApp = pkg == lastPackage
        if (!systemWindow && signal != WindowSignal.STATE) {
            if (sameApp || signal == WindowSignal.ANNOUNCEMENT) return null
            // On a cold connection settings may still be loading. Keep the first
            // window so the settings collector can resolve its rule when ready.
            // Home/Recents may resume a task with just a content event. Between
            // regular apps, a background update from a configured app (including
            // a visible split-screen pane) must not steal the current lock.
            val previous = lastPackage
            if (previous != null && lastCategory?.isHomeOrRecents() != true) {
                if (signal != WindowSignal.FOCUS || (pkg !in rules && previous !in rules)) return null
            }
        }
        val cls = className?.toString().orEmpty()
        // The invisible 1x1 rotation window and FGS trampoline belong to Rotateyes.
        // Neither should replace a game as foreground when a rule is first attached.
        if (pkg == ownPackage && cls != mainActivityClass) return null
        if (systemWindow && (signal == WindowSignal.CONTENT || signal == WindowSignal.FOCUS)) {
            val lower = cls.lowercase()
            val recents = LauncherGuardPolicy.isRecentsClass(lower)
            val homeFocus = signal == WindowSignal.FOCUS && pkg in homePackages &&
                (lower.endsWith("launcher") || lower.contains("workspace"))
            if (!recents && !homeFocus) return null
        }
        // Only launcher/SystemUI announcements need a text hint. In particular,
        // never inspect the text or description of regular application windows.
        val hint = if (signal == WindowSignal.ANNOUNCEMENT) {
            val text = announcement().lowercase()
            if (!LauncherGuardPolicy.isRecentsHint(text) && !text.contains("主屏幕") &&
                !text.contains("桌面") && !text.contains("home screen")
            ) return null
            text
        } else null
        val category = LauncherGuardPolicy.classifyWindow(pkg, cls, homePackages, hint)
        if (category == WindowCategory.IGNORE) return null

        val transition = !sameApp || category != lastCategory
        val state = signal == WindowSignal.STATE
        val activityClass = cls.takeIf { it.isNotEmpty() && !it.startsWith("android.") }
        val newWindow = windowId >= 0 && lastWindowId != windowId
        val newActivity = activityClass != null && activityClass != lastActivityClass
        val reassert = state && category == WindowCategory.NORMAL_APP &&
            // Either the opening or the in-use rule can own the lock.
            (newWindow || newActivity) && pkg in rules
        if (transition || state) {
            if (transition || windowId >= 0) lastWindowId = windowId
            if (transition || newWindow || activityClass != null) {
                lastActivityClass = if (state) activityClass else null
            }
            lastEventTime = maxOf(lastEventTime, eventTime)
        }
        if (!transition && !reassert) return null
        lastPackage = pkg
        lastCategory = category
        return category
    }
}
