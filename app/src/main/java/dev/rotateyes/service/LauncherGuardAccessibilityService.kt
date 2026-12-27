// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.LruCache
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat
import dev.rotateyes.app.RotateyesApplication
import dev.rotateyes.core.display.ActivityOrientationPolicy
import dev.rotateyes.core.display.ForegroundWindowTracker
import dev.rotateyes.core.display.ManifestOrientationClass
import dev.rotateyes.core.display.WindowBox
import dev.rotateyes.core.display.WindowBoxType
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.display.WindowSignal
import dev.rotateyes.core.display.WindowStackPolicy
import dev.rotateyes.core.display.WindowStackResolution
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runtime Binder IPC power tier for [LauncherGuardAccessibilityService].
 */
enum class A11yPowerMode(val labelZh: String, val shortLabelZh: String) {
    OFF("未运行", "未开启"),
    SCREEN_OFF_SILENT("息屏静默（零内容事件）", "息屏静默"),
    IDLE_MINIMAL("待机省电（仅窗口切换）", "待机极省"),
    NORMAL_APP_GATED("常规应用省电（已屏蔽25Hz内容流）", "省电门控"),
    FULL_WATCH("全量监听（桌面/多任务/强控保活）", "全量监听")
}

/**
 * Pure-Kotlin event-mask gate policy that slashes cross-process Binder IPC without ever regressing
 * HyperOS QuickStep Recents (`RecentsView` CONTENT), freeform/mini-window geometry changes, or
 * per-app rule game resumes:
 * - Screen off: drops CONTENT, VIEW_FOCUSED, ANNOUNCEMENT, and WINDOWS_CHANGED (0 screen-off IPC).
 * - Idle (global OFF & no per-app rules): drops CONTENT, VIEW_FOCUSED, ANNOUNCEMENT, and WINDOWS_CHANGED.
 * - Settled in a normal third-party app under default zero-overlay config: drops 25 Hz CONTENT while
 *   keeping low-frequency WINDOWS_CHANGED for freeform/split-screen/PiP awareness.
 * - Otherwise (cold start, Home/Recents, own app, or active per-app rules / overlay / Recents lock):
 *   keeps full event watch, backed by zero-allocation same-app CONTENT rejection in-process.
 */
internal object AccessibilityEventGatePolicy {
    fun resolveMode(
        isScreenInteractive: Boolean,
        hasLoadedSettings: Boolean,
        hasAcceptedTransition: Boolean,
        currentCategory: WindowCategory?,
        isOwnPackageForeground: Boolean,
        settings: AppSettings,
        isCurrentAppRuled: Boolean = false
    ): A11yPowerMode {
        if (!isScreenInteractive) return A11yPowerMode.SCREEN_OFF_SILENT
        if (!hasLoadedSettings) return A11yPowerMode.FULL_WATCH
        val hasAnyRules = settings.perAppRules.isNotEmpty()
        if (!settings.serviceDesiredEnabled && !hasAnyRules) return A11yPowerMode.IDLE_MINIMAL
        val needsRecentsContentWatch = isCurrentAppRuled ||
            settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY ||
            settings.outerLauncherPolicy == OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS ||
            settings.innerLauncherPolicy == InnerLauncherPolicy.LOCK_NATURAL
        if (!needsRecentsContentWatch &&
            hasAcceptedTransition &&
            currentCategory == WindowCategory.NORMAL_APP &&
            !isOwnPackageForeground
        ) {
            return A11yPowerMode.NORMAL_APP_GATED
        }
        return A11yPowerMode.FULL_WATCH
    }

    fun eventTypesFor(mode: A11yPowerMode): Int = when (mode) {
        A11yPowerMode.OFF,
        A11yPowerMode.SCREEN_OFF_SILENT,
        A11yPowerMode.IDLE_MINIMAL -> AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        A11yPowerMode.NORMAL_APP_GATED -> AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_VIEW_FOCUSED or
            AccessibilityEvent.TYPE_ANNOUNCEMENT or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED
        A11yPowerMode.FULL_WATCH -> AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_VIEW_FOCUSED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            AccessibilityEvent.TYPE_ANNOUNCEMENT or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED
    }
}

/**
 * Optional lightweight foreground App, Multi-Window & Launcher/Recents observer.
 *
 * Inspects package/class names and top-level window bounds (`AccessibilityWindowInfo`) to separate
 * true fullscreen apps from floating freeform/mini-windows, PiP, and split-screen. Never traverses
 * child view trees, never reads UI text/passwords, and uses launcher/SystemUI hints only for Recents.
 */
class LauncherGuardAccessibilityService : AccessibilityService() {

    @Volatile
    private var homePackages: Set<String> = DEFAULT_HOME_PACKAGES

    private val activityOrientationCache = LruCache<String, Int>(ACTIVITY_ORIENTATION_CACHE_SIZE)
    private val windowPackageCache = object : LinkedHashMap<Int, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, String>?): Boolean =
            size > WINDOW_PACKAGE_CACHE_SIZE
    }
    private val windowBoundsScratch = Rect()
    private val displayPointScratch = Point()
    private var activeNormalAppPkg: String = ""
    private var activeActivityManifestOrientation: ManifestOrientationClass = ManifestOrientationClass.FLEXIBLE
    private var currentWindowCategory: WindowCategory? = null
    private var currentForegroundPkg: String = ""
    private var multiWindowSuspended: Boolean = false

    private var tracker: ForegroundWindowTracker? = null
    private var connectionJob: Job? = null
    private var delayedContent: Job? = null
    private var homeRefreshJob: Job? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var lastAppliedEventTypes: Int = -1
    private var isScreenInteractive: Boolean = true
    private var rawEventCount: Long = 0L
    private var lastRawPkg: String = ""
    private var hasAcceptedTransition: Boolean = false
    private var connectionGen: Long = 0L

    private fun isCurrentConnection(gen: Long = connectionGen): Boolean =
        gen > 0L && gen == activeConnectionGen && liveServiceRef?.get() === this

    private fun cacheWindowPackage(windowId: Int, pkg: String) {
        if (windowId >= 0 && pkg.isNotEmpty()) {
            windowPackageCache[windowId] = pkg
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        delayedContent?.cancel()
        delayedContent = null
        homeRefreshJob?.cancel()
        homeRefreshJob = null
        val gen = ++activeConnectionGen
        connectionGen = gen
        liveServiceRef = java.lang.ref.WeakReference(this)
        isScreenInteractive = queryScreenInteractive()
        lastAppliedEventTypes = -1
        refreshHomePackages()
        activityOrientationCache.evictAll()
        windowPackageCache.clear()
        activeNormalAppPkg = ""
        activeActivityManifestOrientation = ManifestOrientationClass.FLEXIBLE
        currentWindowCategory = null
        currentForegroundPkg = ""
        multiWindowSuspended = false
        tracker = ForegroundWindowTracker(
            ownPackage = packageName,
            overlayViewClass = dev.rotateyes.rotation.OverlayRotationController.OVERLAY_VIEW_CLASS_NAME,
            onActivityChanged = ::refreshActivityOrientation
        )
        rawEventCount = 0L
        lastRawPkg = ""
        hasAcceptedTransition = false
        _lastWindowDiagnostic.value = "尚未感知到窗口切换"
        _isRunning.value = true
        registerScreenStateReceiver(gen)
        syncEventSubscription()
        val app = application as? RotateyesApplication ?: return
        // Invalidate any stale confirmed foreground window from a superseded connection before
        // re-evaluating display config or auto-recovery (Issue #1 #10b).
        app.container.onForegroundAppChanged(
            packageName = "",
            windowCategory = WindowCategory.NORMAL_APP,
            confirmed = false,
            manifestOrientation = ManifestOrientationClass.FLEXIBLE
        )
        app.container.onDisplayConfigurationChanged()
        connectionJob?.cancel()
        connectionJob = app.container.appScope.launch {
            app.container.awaitInitialSettings()
            if (!isCurrentConnection(gen)) return@launch
            syncEventSubscription()
            app.container.attemptAutoRecovery(reason = "accessibility_connected")
            app.container.effectiveSettings.collect {
                if (isCurrentConnection(gen)) {
                    syncEventSubscription()
                }
            }
        }
    }

    private fun queryScreenInteractive(): Boolean = runCatching {
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
    }.getOrDefault(true)

    private fun registerScreenStateReceiver(gen: Long) {
        unregisterScreenStateReceiver()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!isCurrentConnection(gen)) return
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        isScreenInteractive = false
                        syncEventSubscription()
                    }
                    Intent.ACTION_SCREEN_ON,
                    Intent.ACTION_USER_PRESENT -> {
                        isScreenInteractive = queryScreenInteractive()
                        syncEventSubscription()
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            screenReceiver = receiver
        }
    }

    private fun unregisterScreenStateReceiver() {
        val receiver = screenReceiver ?: return
        screenReceiver = null
        runCatching { unregisterReceiver(receiver) }
    }

    /**
     * Re-applies non-default event subscription and dynamic power gating so:
     * 1) In-place APK upgrades on HyperOS/Android never retain a stale XML `flagDefault` while
     *    keeping `FLAG_RETRIEVE_INTERACTIVE_WINDOWS` enabled for multi-window bounds detection.
     * 2) Screen-off, idle, and default-config settled normal apps drop unnecessary IPC events.
     */
    private fun syncEventSubscription() {
        val app = application as? RotateyesApplication
        val hasLoaded = app?.container?.hasLoadedSettings == true
        val activeSettings = app?.container?.effectiveSettings?.value ?: AppSettings()
        val mode = AccessibilityEventGatePolicy.resolveMode(
            isScreenInteractive = isScreenInteractive,
            hasLoadedSettings = hasLoaded,
            hasAcceptedTransition = hasAcceptedTransition,
            currentCategory = currentWindowCategory,
            isOwnPackageForeground = currentForegroundPkg == packageName,
            settings = activeSettings,
            isCurrentAppRuled = currentForegroundPkg.isNotEmpty() && currentForegroundPkg in activeSettings.perAppRules
        )
        val desiredEvents = AccessibilityEventGatePolicy.eventTypesFor(mode)
        if (lastAppliedEventTypes == desiredEvents) {
            _powerMode.value = mode
            return
        }
        // Do not report a failed Binder update as active. Retry on a later state
        // transition, never in response to a high-rate stream of content changes.
        val retry = lastAppliedEventTypes == -1
        lastAppliedEventTypes = -1
        runCatching {
            val info = serviceInfo ?: return
            val desiredFlags = (info.flags and AccessibilityServiceInfo.DEFAULT.inv()) or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            if (retry || info.eventTypes != desiredEvents ||
                info.flags != desiredFlags ||
                info.feedbackType != AccessibilityServiceInfo.FEEDBACK_GENERIC ||
                info.notificationTimeout != 40L ||
                info.packageNames != null
            ) {
                info.eventTypes = desiredEvents
                info.flags = desiredFlags
                info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                info.notificationTimeout = 40L
                info.packageNames = null
                serviceInfo = info
            }
            lastAppliedEventTypes = desiredEvents
            _powerMode.value = mode
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val gen = connectionGen
        if (!isCurrentConnection(gen)) return
        val app = application as? RotateyesApplication ?: return
        app.container.onDisplayConfigurationChanged()
        homeRefreshJob?.cancel()
        homeRefreshJob = app.container.appScope.launch {
            val queried = withContext(Dispatchers.IO) { queryHomePackages() }
            if (isCurrentConnection(gen)) homePackages = queried
        }
    }

    private fun currentDisplayBoundsPx(): Pair<Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.currentWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                return bounds.width() to bounds.height()
            }
        }
        @Suppress("DEPRECATION")
        val display = wm?.defaultDisplay
        if (display != null) {
            @Suppress("DEPRECATION")
            display.getRealSize(displayPointScratch)
            if (displayPointScratch.x > 0 && displayPointScratch.y > 0) {
                return displayPointScratch.x to displayPointScratch.y
            }
        }
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    /**
     * Reads ONLY the root node's `packageName` when `windowId` has not yet been observed in an
     * `AccessibilityEvent`. Never traverses child nodes or reads any text/passwords/input values.
     */
    private fun readWindowRootPackageName(win: AccessibilityWindowInfo): String? = runCatching {
        val root = win.root ?: return null
        try {
            root.packageName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                root.recycle()
            }
        }
    }.getOrNull()

    private fun inspectWindowStack(): WindowStackResolution {
        val (displayW, displayH) = currentDisplayBoundsPx()
        if (displayW <= 0 || displayH <= 0) return WindowStackResolution.Unavailable
        val rawWindows = runCatching { windows }.getOrNull() ?: return WindowStackResolution.Unavailable
        if (rawWindows.isEmpty()) return WindowStackResolution.Unavailable

        val boxes = ArrayList<WindowBox>(rawWindows.size)
        for (win in rawWindows) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                win.displayId != Display.DEFAULT_DISPLAY
            ) {
                continue
            }
            val boxType = when (win.type) {
                AccessibilityWindowInfo.TYPE_APPLICATION -> WindowBoxType.APPLICATION
                AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> WindowBoxType.SPLIT_SCREEN_DIVIDER
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> WindowBoxType.INPUT_METHOD
                else -> WindowBoxType.SYSTEM_OR_OTHER
            }
            win.getBoundsInScreen(windowBoundsScratch)
            val id = win.id
            val pkg = if (boxType == WindowBoxType.APPLICATION) {
                windowPackageCache[id] ?: readWindowRootPackageName(win)?.also { resolved ->
                    cacheWindowPackage(id, resolved)
                }
            } else {
                null
            }
            boxes += WindowBox(
                id = id,
                type = boxType,
                layer = win.layer,
                left = windowBoundsScratch.left,
                top = windowBoundsScratch.top,
                right = windowBoundsScratch.right,
                bottom = windowBoundsScratch.bottom,
                isInPip = win.isInPictureInPictureMode,
                isFocused = win.isFocused,
                isActive = win.isActive,
                packageName = pkg
            )
        }
        return WindowStackPolicy.resolve(boxes, displayW, displayH, ownPackage = packageName)
    }

    private fun applyMultiWindowSuspended(
        app: RotateyesApplication,
        eventTime: Long,
        reasonLabel: String
    ) {
        if (multiWindowSuspended && currentForegroundPkg.isEmpty() && currentWindowCategory == WindowCategory.NORMAL_APP) {
            return
        }
        multiWindowSuspended = true
        activeNormalAppPkg = ""
        activeActivityManifestOrientation = ManifestOrientationClass.FLEXIBLE
        hasAcceptedTransition = true
        currentWindowCategory = WindowCategory.NORMAL_APP
        currentForegroundPkg = ""
        tracker?.clearForMultiWindow(eventTime)
        syncEventSubscription()
        _lastWindowDiagnostic.value = reasonLabel
        app.container.onForegroundAppChanged(
            packageName = "",
            windowCategory = WindowCategory.NORMAL_APP,
            confirmed = true,
            manifestOrientation = ManifestOrientationClass.FLEXIBLE
        )
    }

    private fun adoptFullscreenBackdrop(
        app: RotateyesApplication,
        eventTime: Long,
        windowId: Int,
        backdropPkg: String,
        note: String
    ) {
        val category = if (backdropPkg in homePackages) WindowCategory.HOME_DESKTOP else WindowCategory.NORMAL_APP
        if (!multiWindowSuspended && currentForegroundPkg == backdropPkg) {
            // Never downgrade RECENTS_OVERVIEW hosted by Launcher back to HOME_DESKTOP via TYPE_WINDOWS_CHANGED.
            if (category == WindowCategory.HOME_DESKTOP && currentWindowCategory == WindowCategory.RECENTS_OVERVIEW) {
                return
            }
            if (currentWindowCategory == category) return
        }
        multiWindowSuspended = false
        if (category != WindowCategory.NORMAL_APP) {
            activeNormalAppPkg = ""
            activeActivityManifestOrientation = ManifestOrientationClass.FLEXIBLE
        } else if (backdropPkg != activeNormalAppPkg) {
            activeNormalAppPkg = backdropPkg
            activeActivityManifestOrientation = ManifestOrientationClass.FLEXIBLE
        }
        hasAcceptedTransition = true
        currentWindowCategory = category
        currentForegroundPkg = backdropPkg
        tracker?.adoptResolvedWindow(eventTime, windowId, backdropPkg, category)
        syncEventSubscription()
        val catLabel = if (category == WindowCategory.HOME_DESKTOP) "系统桌面" else "普通应用"
        _lastWindowDiagnostic.value = "$backdropPkg → $catLabel（$note）"
        app.container.onForegroundAppChanged(
            packageName = backdropPkg,
            windowCategory = category,
            confirmed = true,
            manifestOrientation = activeActivityManifestOrientation
        )
        if (app.container.needsAutoRecoveryFastCheck()) {
            app.container.attemptAutoRecovery(reason = "accessibility_window")
        }
    }

    private fun handleWindowsChanged(app: RotateyesApplication, event: AccessibilityEvent) {
        if (!isScreenInteractive) return
        // During Recents swipe-up animations (or on ROMs where SystemUI Recents is TYPE_SYSTEM),
        // the previous app can remain the sole fullscreen APPLICATION window; never let a layout
        // animation snap RECENTS_OVERVIEW back to the previous app before a real exit event arrives.
        if (currentWindowCategory == WindowCategory.RECENTS_OVERVIEW) return
        val changes = event.windowChanges
        if (changes != 0 && (changes and RELEVANT_WINDOW_CHANGES) == 0) return
        val stack = inspectWindowStack()
        val time = event.eventTime
        when (stack) {
            WindowStackResolution.Unavailable -> return
            is WindowStackResolution.SplitScreen -> {
                applyMultiWindowSuspended(app, time, "分屏模式 → 暂停单应用锁定")
            }
            WindowStackResolution.FreeformOnlyNoBackdrop -> {
                if (currentWindowCategory?.isHomeOrRecents() == true) return
                applyMultiWindowSuspended(app, time, "自由小窗模式 → 暂停单应用锁定")
            }
            is WindowStackResolution.PrimaryFullscreen -> {
                val backdropPkg = stack.packageName ?: return
                if (backdropPkg == "android" || backdropPkg == "com.android.systemui") return
                val note = if (stack.hasFloatingOrPipOverlay) "全屏底层·已忽略小窗" else "窗口栈切回全屏"
                adoptFullscreenBackdrop(app, time, stack.windowId, backdropPkg, note)
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val gen = connectionGen
        if (event == null || !isCurrentConnection(gen)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val displayId = event.displayId
            if (displayId != Display.DEFAULT_DISPLAY && displayId != Display.INVALID_DISPLAY) return
        }
        val app = application as? RotateyesApplication ?: return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            handleWindowsChanged(app, event)
            return
        }
        val signal = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> WindowSignal.STATE
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> WindowSignal.FOCUS
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> WindowSignal.CONTENT
            AccessibilityEvent.TYPE_ANNOUNCEMENT -> WindowSignal.ANNOUNCEMENT
            else -> return
        }
        if (signal == WindowSignal.STATE || signal == WindowSignal.FOCUS) {
            delayedContent?.cancel()
            delayedContent = null
        }
        // Self-heal if ACTION_SCREEN_ON was missed before the first awake window transition.
        if (!isScreenInteractive && signal == WindowSignal.STATE && queryScreenInteractive()) {
            isScreenInteractive = true
            syncEventSubscription()
        } else if (lastAppliedEventTypes == -1 && signal == WindowSignal.STATE) {
            syncEventSubscription()
        }
        val rawPkg = event.packageName ?: return
        if (!multiWindowSuspended && tracker?.canSkip(signal, rawPkg, homePackages) == true) return
        val pkg = rawPkg.toString().trim()
        if (pkg.isEmpty()) return
        cacheWindowPackage(event.windowId, pkg)
        rawEventCount++
        if (!hasAcceptedTransition && (rawEventCount <= 5L || pkg != lastRawPkg)) {
            lastRawPkg = pkg
            val shortCls = event.className?.toString()?.substringAfterLast('.')?.takeIf { it.isNotBlank() } ?: "?"
            _lastWindowDiagnostic.value = "已收 ${rawEventCount} 条事件，待切换（最近: $pkg/$shortCls）"
        }

        val isSystemOrHome = pkg == "android" || pkg == "com.android.systemui" || pkg in homePackages
        if (!isSystemOrHome && (signal == WindowSignal.STATE || signal == WindowSignal.FOCUS ||
                (signal == WindowSignal.CONTENT && (currentWindowCategory?.isHomeOrRecents() == true ||
                    multiWindowSuspended || currentForegroundPkg == packageName || currentForegroundPkg.isEmpty())))
        ) {
            when (val stack = inspectWindowStack()) {
                is WindowStackResolution.SplitScreen -> {
                    applyMultiWindowSuspended(app, event.eventTime, "分屏模式 → 暂停单应用锁定")
                    return
                }
                WindowStackResolution.FreeformOnlyNoBackdrop -> {
                    if (currentWindowCategory?.isHomeOrRecents() != true) {
                        applyMultiWindowSuspended(app, event.eventTime, "自由小窗模式 → 暂停单应用锁定")
                    }
                    return
                }
                is WindowStackResolution.PrimaryFullscreen -> {
                    val backdropPkg = stack.packageName
                    if (backdropPkg != null && backdropPkg != pkg && event.windowId != stack.windowId) {
                        // Event originated from a floating freeform / mini-window / PiP overlay
                        // sitting over a DIFFERENT fullscreen backdrop — never let it hijack the screen!
                        if (backdropPkg != "android" && backdropPkg != "com.android.systemui") {
                            adoptFullscreenBackdrop(
                                app = app,
                                eventTime = event.eventTime,
                                windowId = stack.windowId,
                                backdropPkg = backdropPkg,
                                note = "全屏底层·已忽略小窗 $pkg"
                            )
                        }
                        return
                    }
                }
                WindowStackResolution.Unavailable -> Unit
            }
        }

        if (signal == WindowSignal.CONTENT && !app.container.hasLoadedSettings) {
            // Do not let background SystemUI/clock ticks clobber a real foreground app's delayed hint.
            if (pkg == "android" || pkg == "com.android.systemui") return
            // Copy metadata only, never retain a recycled AccessibilityEvent. The tracker
            // discards delayed hints if a newer window arrived during settings load.
            val time = event.eventTime
            val id = event.windowId
            val cls = event.className?.toString()
            delayedContent?.cancel()
            delayedContent = app.container.appScope.launch {
                app.container.awaitInitialSettings()
                if (!isCurrentConnection(gen)) return@launch
                dispatchWindow(app, signal, time, id, pkg, cls, null)
            }
            return
        }
        dispatchWindow(app, signal, event.eventTime, event.windowId, pkg, event.className, event)
    }

    private fun manifestDiagSuffix(orientation: ManifestOrientationClass): String = when (orientation) {
        ManifestOrientationClass.LANDSCAPE_ONLY -> "（纯横屏）"
        ManifestOrientationClass.PORTRAIT_ONLY -> "（声明竖屏）"
        ManifestOrientationClass.FLEXIBLE -> ""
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

        multiWindowSuspended = false
        if (category != WindowCategory.NORMAL_APP) {
            activeNormalAppPkg = ""
            activeActivityManifestOrientation = ManifestOrientationClass.FLEXIBLE
        } else {
            if (pkg != activeNormalAppPkg) {
                activeNormalAppPkg = pkg
                activeActivityManifestOrientation = ManifestOrientationClass.FLEXIBLE
            }
            if (signal == WindowSignal.STATE && pkg != packageName) {
                val rawOrient = resolveActivityScreenOrientation(pkg, cls)
                if (rawOrient != ActivityOrientationPolicy.ACTIVITY_LOOKUP_MISS) {
                    activeActivityManifestOrientation = ActivityOrientationPolicy.classifyManifestOrientation(rawOrient)
                }
            }
        }

        hasAcceptedTransition = true
        currentWindowCategory = category
        currentForegroundPkg = pkg
        syncEventSubscription()
        val shortCls = cls?.toString()?.substringAfterLast('.')?.takeIf { it.isNotBlank() } ?: "?"
        val catLabel = when (category) {
            WindowCategory.HOME_DESKTOP -> "系统桌面"
            WindowCategory.RECENTS_OVERVIEW -> "系统多任务"
            WindowCategory.NORMAL_APP -> "普通应用${manifestDiagSuffix(activeActivityManifestOrientation)}"
            WindowCategory.IGNORE -> "忽略"
        }
        _lastWindowDiagnostic.value = "$pkg/$shortCls → $catLabel"

        // Publish the target package before recovery can start any face probes.
        app.container.onForegroundAppChanged(
            packageName = pkg,
            windowCategory = category,
            confirmed = signal != WindowSignal.CONTENT,
            manifestOrientation = activeActivityManifestOrientation
        )
        if (app.container.needsAutoRecoveryFastCheck()) {
            app.container.attemptAutoRecovery(reason = "accessibility_window")
        }
    }

    private fun refreshActivityOrientation(pkg: String, cls: String) {
        if (pkg != activeNormalAppPkg) return
        val raw = resolveActivityScreenOrientation(pkg, cls)
        if (raw == ActivityOrientationPolicy.ACTIVITY_LOOKUP_MISS) return
        val next = ActivityOrientationPolicy.classifyManifestOrientation(raw)
        if (next == activeActivityManifestOrientation) return
        activeActivityManifestOrientation = next
        val shortCls = cls.substringAfterLast('.')
        _lastWindowDiagnostic.value = "$pkg/$shortCls → 普通应用${manifestDiagSuffix(next)}"
        (application as? RotateyesApplication)?.container?.onForegroundActivityOrientationChanged(pkg, next)
    }

    private fun resolveActivityScreenOrientation(pkg: String, cls: CharSequence?): Int {
        val clsName = cls?.toString()?.trim().orEmpty()
        if (clsName.isEmpty() ||
            clsName.startsWith("android.") ||
            clsName.startsWith("androidx.") ||
            clsName.startsWith("com.android.internal.")
        ) {
            return ActivityOrientationPolicy.ACTIVITY_LOOKUP_MISS
        }
        val cacheKey = "$pkg/$clsName"
        activityOrientationCache.get(cacheKey)?.let { return it }
        return try {
            val component = ComponentName.createRelative(pkg, clsName)
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getActivityInfo(component, PackageManager.ComponentInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getActivityInfo(component, 0)
            }
            info.screenOrientation.also { activityOrientationCache.put(cacheKey, it) }
        } catch (_: PackageManager.NameNotFoundException) {
            ActivityOrientationPolicy.ACTIVITY_LOOKUP_MISS.also { activityOrientationCache.put(cacheKey, it) }
        } catch (_: Exception) {
            // Do not permanently cache transient IPC / Binder errors.
            ActivityOrientationPolicy.ACTIVITY_LOOKUP_MISS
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
        val gen = connectionGen
        connectionGen = 0L
        unregisterScreenStateReceiver()
        connectionJob?.cancel()
        connectionJob = null
        delayedContent?.cancel()
        delayedContent = null
        homeRefreshJob?.cancel()
        homeRefreshJob = null
        tracker = null
        windowPackageCache.clear()
        activeNormalAppPkg = ""
        activeActivityManifestOrientation = ManifestOrientationClass.FLEXIBLE
        currentWindowCategory = null
        currentForegroundPkg = ""
        multiWindowSuspended = false
        lastAppliedEventTypes = -1
        activityOrientationCache.evictAll()
        // onDestroy may follow onUnbind, or arrive after a replacement has connected.
        if (gen == 0L || gen != activeConnectionGen || liveServiceRef?.get() !== this) return
        liveServiceRef = null
        _isRunning.value = false
        _powerMode.value = A11yPowerMode.OFF
        _lastWindowDiagnostic.value = "未运行"
        val app = application as? RotateyesApplication ?: return
        app.container.onForegroundAppChanged(
            packageName = "",
            windowCategory = WindowCategory.NORMAL_APP,
            manifestOrientation = ManifestOrientationClass.FLEXIBLE
        )
        // A global preference can be ON while Battery Saver leaves only per-app recognition.
        if (app.container.effectiveSettings.value.hasFaceRules) app.container.stopUnusedFaceService()
    }

    private fun refreshHomePackages() {
        homePackages = queryHomePackages()
    }

    private fun queryHomePackages(): Set<String> {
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
        resolved += DEFAULT_HOME_PACKAGES
        // The chooser returned when there is no default launcher is not a home.
        resolved.remove("android")
        resolved.remove("com.android.systemui")
        return resolved
    }

    companion object {
        private const val ACTIVITY_ORIENTATION_CACHE_SIZE = 64
        private const val WINDOW_PACKAGE_CACHE_SIZE = 64
        private const val RELEVANT_WINDOW_CHANGES =
            AccessibilityEvent.WINDOWS_CHANGE_ADDED or
                AccessibilityEvent.WINDOWS_CHANGE_REMOVED or
                AccessibilityEvent.WINDOWS_CHANGE_BOUNDS or
                AccessibilityEvent.WINDOWS_CHANGE_LAYER or
                AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or
                AccessibilityEvent.WINDOWS_CHANGE_FOCUSED or
                AccessibilityEvent.WINDOWS_CHANGE_PIP
        private val DEFAULT_HOME_PACKAGES = setOf("com.miui.home", "com.mi.android.globallauncher")

        @Volatile
        private var activeConnectionGen: Long = 0L

        @Volatile
        private var liveServiceRef: java.lang.ref.WeakReference<LauncherGuardAccessibilityService>? = null

        fun activeService(): LauncherGuardAccessibilityService? = liveServiceRef?.get()

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _powerMode = MutableStateFlow(A11yPowerMode.OFF)
        val powerMode: StateFlow<A11yPowerMode> = _powerMode.asStateFlow()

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
