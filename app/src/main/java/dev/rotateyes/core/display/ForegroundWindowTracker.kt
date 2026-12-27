// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules

internal enum class WindowSignal { STATE, FOCUS, CONTENT, ANNOUNCEMENT }

/** A configured Activity can be recreated on a different panel before DisplayListener runs. */
internal fun needsRulePanelSample(
    previousPackage: String,
    packageName: String,
    rules: Map<String, AppScreenRules>,
    serviceActive: Boolean,
    standaloneControl: Boolean
): Boolean = packageName in rules || if (serviceActive) {
    previousPackage != packageName && previousPackage in rules
} else standaloneControl

/**
 * Filters launcher transitions and transient windows before they reach either rule engine.
 * Only STATE identifies a new top-level window in an already foreground app. Content/focus
 * events can recover a missed package transition but never continuously reapply a rule.
 */
internal class ForegroundWindowTracker(
    private val ownPackage: String,
    private val overlayViewClass: String = "",
    private val onActivityChanged: (String, String) -> Unit = { _, _ -> }
) {
    private var lastPackage: String? = null
    private var lastCategory: WindowCategory? = null
    private var lastWindowId = -1
    private var lastActivityClass: String? = null
    private var lastEventTime = 0L
    private var needsConfirmation = false

    /**
     * Synchronizes tracker state when `TYPE_WINDOWS_CHANGED` detects a fullscreen owner transition
     * (e.g. a fullscreen game shrinking into a floating mini-window over Home Desktop, or a
     * mini-window expanding back to fullscreen) without a paired Activity STATE event.
     */
    fun adoptResolvedWindow(
        eventTime: Long,
        windowId: Int,
        pkg: String,
        category: WindowCategory
    ) {
        if (eventTime > 0L && (lastEventTime == 0L || eventTime >= lastEventTime)) {
            lastEventTime = eventTime
        }
        lastPackage = pkg
        lastCategory = category
        lastWindowId = windowId
        lastActivityClass = null
        needsConfirmation = false
    }

    /** Clears single-app ownership while Split-Screen or Freeform-only mode suspends per-app locks. */
    fun clearForMultiWindow(eventTime: Long) {
        if (eventTime > 0L && (lastEventTime == 0L || eventTime >= lastEventTime)) {
            lastEventTime = eventTime
        }
        lastPackage = ""
        lastCategory = WindowCategory.NORMAL_APP
        lastWindowId = -1
        lastActivityClass = null
        needsConfirmation = false
    }

    /**
     * Fast path before reading event text, class, window ID or a rules snapshot.
     * A launcher CONTENT hint is meaningful even while the current app has no rule.
     */
    fun canSkip(signal: WindowSignal, rawPkg: CharSequence, homePackages: Set<String>): Boolean {
        if (signal == WindowSignal.STATE || lastCategory != WindowCategory.NORMAL_APP) return false
        val previous = lastPackage ?: return false
        if (rawPkg.contentEquals(previous)) return signal != WindowSignal.FOCUS || !needsConfirmation
        if (signal == WindowSignal.FOCUS || previous == ownPackage || rawPkg !is String) return false
        if (rawPkg.isEmpty() || rawPkg.first().isWhitespace() || rawPkg.last().isWhitespace()) return false
        return rawPkg != "com.android.systemui" && rawPkg !in homePackages
    }

    inline fun accept(
        signal: WindowSignal,
        eventTime: Long,
        windowId: Int,
        pkg: String,
        className: CharSequence?,
        homePackages: Set<String>,
        rules: Map<String, AppScreenRules>,
        announcement: () -> String
    ): WindowCategory? {
        // Accessibility can batch events of different types independently. A delayed
        // launcher animation must not undo a newer game window, while bounding the
        // lag window prevents a mixed clock domain from permanently wedging the tracker.
        if (pkg.isBlank() || (eventTime > 0L && lastEventTime > 0L && eventTime < lastEventTime &&
                (lastEventTime - eventTime) < 10_000L)
        ) return null
        val systemWindow = pkg == "com.android.systemui" || pkg in homePackages
        val sameApp = pkg == lastPackage
        val confirming = sameApp && needsConfirmation &&
            (signal == WindowSignal.STATE || signal == WindowSignal.FOCUS)
        if (!systemWindow && signal != WindowSignal.STATE) {
            if ((sameApp && !confirming) || signal == WindowSignal.ANNOUNCEMENT) return null
            // A background pane can refresh without becoming the active app. Never use
            // a content-only hint to open a camera, including after a later panel swap.
            if (signal == WindowSignal.CONTENT) {
                val entry = rules[pkg]
                if (entry?.outer == AppRotationRule.FOLLOW_ROTATEYES &&
                    entry.inner == AppRotationRule.FOLLOW_ROTATEYES
                ) return null
            }
            // On a cold connection settings may still be loading. Keep the first
            // window so the settings collector can resolve its rule when ready.
            // Home/Recents (or leaving Rotateyes itself) may resume a task with just a content event.
            // Between other regular apps, a background update from a configured app (including
            // a visible split-screen pane) must not steal the current lock.
            val previous = lastPackage
            if (previous != null && lastCategory?.isHomeOrRecents() != true) {
                val leavingOwnApp = previous == ownPackage && signal == WindowSignal.CONTENT
                if (!leavingOwnApp && (signal != WindowSignal.FOCUS || (pkg !in rules && previous !in rules))) {
                    return null
                }
            }
        }
        val cls = className?.toString().orEmpty()
        // Only ignore Rotateyes's invisible 1x1 overlay and FGS trampoline so neither replaces a game,
        // while still recognizing MainActivity, Compose views, and dialogs when Rotateyes is foreground.
        if (pkg == ownPackage) {
            val ownSimple = cls.substringAfterLast('.').substringAfterLast('$').lowercase()
            if (cls == "android.view.View" ||
                (overlayViewClass.isNotEmpty() && cls == overlayViewClass) ||
                ownSimple == "orientationoverlayview" ||
                ownSimple == "foregroundtrampolineactivity" ||
                (cls.isEmpty() && signal != WindowSignal.STATE)
            ) return null
        }
        if (systemWindow && (signal == WindowSignal.CONTENT || signal == WindowSignal.FOCUS)) {
            val lower = cls.lowercase()
            val recents = LauncherGuardPolicy.isRecentsClass(lower)
            val homeFocus = signal == WindowSignal.FOCUS && pkg in homePackages && (
                lower.endsWith("launcher") || lower.contains("workspace") ||
                    lower.contains("celllayout") || lower.contains("screenview") ||
                    lower.contains("hotseat") || lower.contains("draglayer") ||
                    lower.contains("shortcuticon") || lower.contains("miui.home.")
                )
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
            (newWindow || newActivity) && pkg in rules
        if (transition || state || confirming) {
            if (transition || windowId >= 0) lastWindowId = windowId
            if (transition || newWindow || activityClass != null) {
                lastActivityClass = if (state) activityClass else null
            }
            if (eventTime > 0L) lastEventTime = eventTime
        }
        if (!transition && !reassert && !confirming) {
            // Refresh only an accepted Activity change. A null result alone could also
            // mean a stale event or an ignored popup, neither of which owns this scene.
            if (state && newActivity && category == WindowCategory.NORMAL_APP && pkg != ownPackage) {
                onActivityChanged(pkg, cls)
            }
            return null
        }
        // Confirmation describes the window, independent of the rule that happened
        // to exist when CONTENT arrived. A rule can be enabled before the next FOCUS.
        needsConfirmation = signal == WindowSignal.CONTENT && !systemWindow
        lastPackage = pkg
        lastCategory = category
        return category
    }
}
