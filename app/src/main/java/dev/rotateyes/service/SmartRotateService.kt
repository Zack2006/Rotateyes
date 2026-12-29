// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.rotateyes.R
import dev.rotateyes.app.AppContainer
import dev.rotateyes.app.RotateyesApplication
import dev.rotateyes.core.display.FaceServiceMode
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.display.ForegroundWindow
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.ProbeReport
import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.core.motion.MotionConfigs
import dev.rotateyes.sensor.GravityMonitor
import dev.rotateyes.sensor.HingeAngleMonitor
import dev.rotateyes.sensor.ScreenStateMonitor
import dev.rotateyes.core.model.ResolvedLanguage
import dev.rotateyes.ui.AppLocaleHelper
import dev.rotateyes.ui.MainActivity
import dev.rotateyes.ui.localizedControlLabel
import dev.rotateyes.ui.localizedDecisionSummary
import dev.rotateyes.ui.localizedLabel
import dev.rotateyes.ui.localizedShortLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground camera service that stays idle on low-power 3D posture sensors (0 camera usage, no green dot)
 * and only opens the front camera for ~250-450ms when triggered by a settled posture transition.
 *
 * Notification behavior is controlled by [dev.rotateyes.core.model.AppSettings.statusNotificationEnabled]:
 * - OFF (default): binds the camera FGS to a dedicated low-importance channel using
 *   [NOTIF_ID_SILENT] and cancels [NOTIF_ID_STATUS]. Android can still show a placeholder.
 * - ON (opt-in): live-updates a rich persistent status notification ([NOTIF_ID_STATUS], BigTextStyle)
 *   with service state, active foldable front camera, 4-way score summary, latency, and one-tap recalibration.
 */
class SmartRotateService : Service() {

    private lateinit var container: AppContainer
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var gravityMonitor: GravityMonitor? = null
    private var hingeAngleMonitor: HingeAngleMonitor? = null
    private var screenStateMonitor: ScreenStateMonitor? = null
    private var displayListener: android.hardware.display.DisplayManager.DisplayListener? = null
    private var displayListenerRegistered = false
    private var interactiveWatchdogJob: kotlinx.coroutines.Job? = null
    private val modelRelease = ScreenOffModelRelease(
        scope = serviceScope,
        elapsedMs = android.os.SystemClock::elapsedRealtime,
        lowRam = { getSystemService(android.app.ActivityManager::class.java)?.isLowRamDevice != false },
        hasWorkOrModels = { container.hasVisionWorkOrModels() },
        keepAliveTiming = {
            val profile = container.effectiveSettings.value.sensitivityProfile
            profile.screenOffModelKeepAliveMs to profile.screenOffRapidCycleKeepAliveMs
        },
        release = { valid ->
            if (startedForeground && container.stateMachine.state.value == ServiceState.PAUSED_SCREEN_OFF) {
                container.releaseIdleVisionEnginesAsync(allowWhileScreenOff = true, stillValid = valid)
            }
        }
    )
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var startedForeground = false
    private lateinit var displayGeometry: DisplayGeometry
    private var lastFoldTriggerAtMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        container = (application as RotateyesApplication).container
        ensureNotificationChannels()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (startedForeground && ::displayGeometry.isInitialized) {
            val awakeUnlocked = screenStateMonitor?.refresh() == true
            if (!startedForeground) return
            val previous = displayGeometry.currentOrientation
            if (!checkForFoldTransition(forcedByHinge = false) &&
                awakeUnlocked &&
                displayGeometry.currentOrientation != previous
            ) {
                container.systemSettingsController.onDisplayObserved(displayGeometry.currentOrientation)
                container.stateMachine.onDisplayChangeHint()
            }
            if (awakeUnlocked) ensureActiveAndHealthy(knownAwakeUnlocked = true)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                container.setServiceDesiredEnabled(false)
                if (!startedForeground) stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_PROBE_NOW -> {
                if (startedForeground) {
                    ensureActiveAndHealthy()
                    container.stateMachine.triggerManualProbe(
                        reason = TriggerReason.MANUAL_NOTIFICATION,
                        proposedGravity = gravityMonitor?.latestProposedOrientation,
                        bypassCooldown = true
                    )
                } else {
                    // A stale notification action must not leave a new background service alive.
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
        }

        container.refreshSystemPowerSaveMode(reason = "service_start_command", allowBackgroundRecovery = false)
        val generation = intent?.getLongExtra(EXTRA_GENERATION, 0L) ?: 0L
        // A queued recovery request is never permission to enable the global switch.
        if (intent?.action != ACTION_START || !container.wantsFaceService()) {
            if (intent?.action == ACTION_START) container.foregroundStart.complete(generation, false)
            if (!startedForeground) {
                if (intent?.action == ACTION_START) {
                    // Android 12–15 throws ForegroundServiceDidNotStartInTimeException if a
                    // startForegroundService() call finishes via stopSelf() without startForeground().
                    runCatching {
                        promoteToSilentForegroundForImmediateStop()
                        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    }
                }
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        if (!startedForeground) {
            val fgsError = promoteToCameraForeground()
            if (fgsError != null) {
                container.notifyForegroundStartResult(generation, success = false, error = fgsError)
                container.stateMachine.markDegraded()
                container.postRecoveryNotificationOnce()
                requestTileRefresh(this)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            startedForeground = true
            try {
                startMonitoringPipeline()
                if (!startedForeground) {
                    container.foregroundStart.complete(generation, false)
                    return START_NOT_STICKY
                }
                container.onServiceStartedForeground()
                container.notifyForegroundStartResult(generation, success = true)
                requestTileRefresh(this)
            } catch (error: RuntimeException) {
                android.util.Log.e("SmartRotateService", "Monitoring setup failed", error)
                val msg = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                stopMonitoringPipeline()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                cancelAllServiceNotifications(this, keepRecovery = true)
                container.notifyForegroundStartResult(generation, success = false, error = msg)
                container.stateMachine.markDegraded()
                container.postRecoveryNotificationOnce()
                requestTileRefresh(this)
                stopSelf(startId)
            }
        } else {
            container.notifyForegroundStartResult(generation, success = true)
            ensureActiveAndHealthy()
        }

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopMonitoringPipeline()
        // Keep a just-posted recovery action when foreground promotion failed.
        cancelAllServiceNotifications(this, keepRecovery = container.needsAutoRecoveryFastCheck())
        container.releaseIdleVisionEnginesAsync()
        serviceScope.cancel()
        requestTileRefresh(this)
        super.onDestroy()
    }

    private fun cameraFgsType(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
    } else {
        0
    }

    private fun promoteToSilentForegroundForImmediateStop() {
        ServiceCompat.startForeground(this, NOTIF_ID_SILENT, buildMinimalNotification(), cameraFgsType())
    }

    private fun promoteToCameraForeground(): String? {
        return try {
            val showStatus = container.settings.value.statusNotificationEnabled
            val notifId = if (showStatus) NOTIF_ID_STATUS else NOTIF_ID_SILENT
            val notif = if (showStatus) {
                buildStatusNotification(ServiceState.IDLE_MONITORING, container.stateMachine.lastReport.value)
            } else {
                buildMinimalNotification()
            }
            // The camera foreground-service type is required for background camera access
            // starting on Android 11, including API 30-33.
            ServiceCompat.startForeground(this, notifId, notif, cameraFgsType())
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching {
                nm.cancel(if (showStatus) NOTIF_ID_SILENT else NOTIF_ID_STATUS)
                nm.cancel(LEGACY_NOTIF_ID_SERVICE)
            }
            null
        } catch (error: RuntimeException) {
            android.util.Log.e("SmartRotateService", "promoteToCameraForeground failed", error)
            "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
        }
    }

    private fun startMonitoringPipeline() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // The probe pipeline initializes both models on demand. Avoid an unobserved second
        // initialization job when the current app suspends all probes or the screen is locked.
        val initialGeometry = container.currentDisplayGeometry()
        displayGeometry = initialGeometry
        val initialOrientation = initialGeometry.currentOrientation
        lastFoldTriggerAtMs = 0L
        container.cameraAvailabilityTracker.settingsProvider = { container.settings.value }
        container.cameraAvailabilityTracker.onExternalCameraBusyChanged = { busy ->
            container.stateMachine.onExternalCameraBusyChanged(
                busy = busy,
                proposedGravity = gravityMonitor?.latestProposedOrientation
            )
        }
        container.cameraAvailabilityTracker.onCameraAvailableHint = {
            container.stateMachine.onCameraAvailableHint()
        }
        container.cameraAvailabilityTracker.start()
        container.attachRotationController(initialGeometry)
        container.stateMachine.start(
            initialOrientation = initialOrientation,
            initialFoldProfile = initialGeometry.foldProfile,
            initialIsNaturalLandscape = initialGeometry.isNaturalLandscape,
            initialIsLargeScreen = initialGeometry.isLargeScreen
        )
        // Guard against a standalone overlay or Settings snapshot transferred right as the screen locked.
        if (container.stateMachine.state.value == ServiceState.PAUSED_SCREEN_OFF) {
            container.overlayController.withdrawOverlayIfAttached()
            if (container.systemSettingsController.holdsSnapshot) {
                val liveGeo = container.currentLiveDisplayGeometry()
                if (liveGeo != null && displayGeometry.isPanelSwap(liveGeo)) {
                    displayGeometry = liveGeo
                    container.onFoldProfileChanged(liveGeo, resumeStandalone = false)
                } else {
                    container.systemSettingsController.yieldToSystem()
                }
            }
        }

        val gMon = GravityMonitor(
            context = this,
            currentOrientationProvider = { container.stateMachine.currentOrientation.value },
            allowReversePortraitProvider = {
                displayGeometry.shouldAllowRotation180(container.settings.value.allowReversePortrait)
            },
            switchThresholdProvider = { container.settings.value.gravitySwitchThresholdDeg },
            settlementConfigProvider = {
                val s = container.effectiveSettings.value
                // Display callbacks maintain this snapshot. The settled decision still
                // reads the live display once, outside the sensor sampling loop.
                val coarse = container.stateMachine.useCoarseMotion(displayGeometry.currentOrientation)
                MotionConfigs.forProfile(s.sensitivityProfile, s.pitchNudgeEnabled, coarse)
            },
            lowPowerCadenceProvider = {
                container.effectiveSettings.value.sensitivityProfile.lowPowerSensorCadence
            },
            allowL1SleepProvider = {
                container.effectiveSettings.value.sensitivityProfile.allowL1SensorSleep
            },
            sleepProfileProvider = {
                container.effectiveSettings.value.sensitivityProfile
            },
            keepAwakeProvider = container.stateMachine::shouldKeepHighRateSensorsAwake,
            passThroughActiveProvider = { container.stateMachine.isGravityPassThroughActive.value },
            onLiveGravitySample = { tiltDeg, isFlat, proposedGravity, continuousCcwDeg, unitZ ->
                container.stateMachine.onLiveGravitySample(
                    tiltFromCurrentDeg = tiltDeg,
                    isFlat = isFlat,
                    proposedGravity = proposedGravity,
                    continuousCcwDeg = continuousCcwDeg,
                    unitZ = unitZ
                )
            },
            onRestart = container.stateMachine::onMotionStreamRestarted,
            disallowedOrientationProvider = {
                displayGeometry.disallowedOrientation(container.settings.value.allowReversePortrait)
            },
            onMotionEvent = { motionEvent -> container.stateMachine.onMotionEvent(motionEvent) }
        )
        gravityMonitor = gMon
        container.stateMachine.onAnchorAcknowledged = { gMon.acknowledgeAnchor() }
        container.stateMachine.isFaceUpDesk = gMon::hasFreshFaceUpDesk
        container.monitoringSession = AppContainer.MonitoringSession(
            onResume = ::ensureActiveAndHealthy,
            checkScreen = { screenStateMonitor?.refresh() == true },
            onPanelChange = { geometry, window ->
                checkForFoldTransition(forcedByHinge = false, sample = geometry, incoming = window)
            },
            onAppSwitched = {
                val eff = container.effectiveSettings.value
                val profile = eff.sensitivityProfile
                val ov = container.stateMachine.activeForegroundOverride.value
                // Only Tiers 4-5 pre-warm L2 on routine app switches; Tiers 1-3 preserve L1 gyro sleep
                // while the device stays physically stationary.
                if (shouldMonitorMotion() && eff.pitchNudgeEnabled &&
                    profile.level >= SensitivityProfile.ULTRA_RESPONSIVE.level && !ov.isLauncherGuard()
                ) {
                    gravityMonitor?.wakeToActive(minOf(APP_SWITCH_L2_WARMUP_MS, profile.l2WakeHoldMs))
                }
            },
            shutdown = ::shutdownService
        )
        container.liveSensorPowerProvider = { gravityMonitor?.powerSnapshot() }
        container.liveSensorDiagnosticProvider = { english ->
            if (!shouldMonitorMotion()) {
                if (english) "Per-app rule / standby · Posture sensors paused" else "应用规则/待命接管 · 姿态传感器已暂停"
            } else {
                val base = gravityMonitor?.diagnosticSummary(english)
                    ?: if (english) "Service not running" else "服务未启动"
                val sceneTag = container.stateMachine.currentSceneDiagnosticTag(english)
                if (sceneTag != null) "$base · $sceneTag" else base
            }
        }
        val sMon = ScreenStateMonitor(
            context = this,
            onScreenOff = {
                container.unfreezeDiagnostics()
                pauseMotionMonitoring()
                hingeAngleMonitor?.stop()
                unregisterDisplayWatch()
                // Fold-to-screen-off can swap DisplayManager to the cover screen before SCREEN_OFF fires.
                // Reconcile panel change FIRST so stateMachine.onScreenOff() never pre-locks or yields
                // the departed panel's state onto the newly active cover screen.
                val liveGeo = container.currentLiveDisplayGeometry()
                if (liveGeo != null && displayGeometry.isPanelSwap(liveGeo)) {
                    displayGeometry = liveGeo
                    container.onFoldProfileChanged(liveGeo, resumeStandalone = false)
                    container.stateMachine.onFoldProfileChanged(
                        newProfile = liveGeo.foldProfile,
                        liveOrientation = liveGeo.currentOrientation,
                        proposedGravity = null,
                        isNaturalLandscape = liveGeo.isNaturalLandscape,
                        isLargeScreen = liveGeo.isLargeScreen,
                        incoming = null
                    )
                }
                // Run stateMachine.onScreenOff() BEFORE systemSettingsController.onScreenOff() so any
                // synchronous AUTO 1 -> 0 sleep pre-lock cancels its 120ms delayed verify immediately
                // and never writes onto the Keyguard while asleep.
                container.stateMachine.onScreenOff()
                container.systemSettingsController.onScreenOff()
                modelRelease.screenOff()
            },
            onScreenUnlocked = {
                ensureActiveAndHealthy(knownAwakeUnlocked = true)
            }
        )
        screenStateMonitor = sMon
        val initiallyAwakeUnlocked = container.stateMachine.state.value != ServiceState.PAUSED_SCREEN_OFF

        // Hardware on-change hinge sensor (API 30+ TYPE_HINGE_ANGLE, 0 polling): active only while
        // unlocked so screen-off achieves zero sensor registrations (fold/unfold while asleep is
        // reconciled immediately by checkForFoldTransition on unlock).
        val hMon = HingeAngleMonitor(
            context = this,
            onFoldPostureChanged = { isUnfolded, _ ->
                val awakeUnlocked = screenStateMonitor?.refresh() == true
                if (!startedForeground) return@HingeAngleMonitor
                checkForFoldTransition(forcedByHinge = true, hingeUnfolded = isUnfolded)
                if (awakeUnlocked) ensureActiveAndHealthy(knownAwakeUnlocked = true)
            }
        )
        hingeAngleMonitor = hMon

        val dListener = object : android.hardware.display.DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                val awakeUnlocked = screenStateMonitor?.refresh() == true
                if (startedForeground && awakeUnlocked) checkForFoldTransition(forcedByHinge = false)
            }
            override fun onDisplayRemoved(displayId: Int) {
                val awakeUnlocked = screenStateMonitor?.refresh() == true
                if (startedForeground && awakeUnlocked) checkForFoldTransition(forcedByHinge = false)
            }
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == android.view.Display.DEFAULT_DISPLAY) {
                    // Always reconcile keyguard/screen state before evaluating a fold or rotation change
                    // so folding shut onto a lit lockscreen pauses immediately instead of probing on keyguard.
                    val awakeUnlocked = screenStateMonitor?.refresh() == true
                    if (!startedForeground || !awakeUnlocked) return
                    val previous = displayGeometry.currentOrientation
                    if (!checkForFoldTransition(forcedByHinge = false) &&
                        displayGeometry.currentOrientation != previous
                    ) {
                        container.systemSettingsController.onDisplayObserved(displayGeometry.currentOrientation)
                        container.stateMachine.onDisplayChangeHint()
                    }
                }
            }
        }
        displayListener = dListener

        sMon.start(initiallyUnlocked = initiallyAwakeUnlocked)
        // A synchronous unlock can reconcile Battery Saver and tear down this session.
        if (!startedForeground) return

        if (container.stateMachine.state.value == ServiceState.PAUSED_SCREEN_OFF) {
            modelRelease.screenOff()
        } else {
            hMon.start()
            registerDisplayWatch()
        }

        // Stop the high-rate motion streams together when rules suspend face probes. While awake,
        // hinge and display listeners stay active so an app switch or panel change resumes immediately.
        serviceScope.launch {
            combine(
                container.stateMachine.activeForegroundOverride,
                container.effectiveSettings.map { it.serviceDesiredEnabled }.distinctUntilChanged()
            ) { override, global ->
                !override.suspendsFaceProbes() && (global || !override.isLauncherGuard())
            }
                .distinctUntilChanged()
                .collect { syncMotionMonitoring() }
        }

        // Reuse the same warm-up on cold startup and when enabling global recognition
        // from standby. A quick OFF cancels the delay. The FSM deduplicates explicit rules.
        serviceScope.launch {
            container.effectiveSettings.map { it.serviceDesiredEnabled }.distinctUntilChanged().collectLatest { global ->
                if (!global) return@collectLatest
                kotlinx.coroutines.delay(STARTUP_CALIBRATION_DELAY_MS)
                val fsm = container.stateMachine
                if (!startedForeground || fsm.state.value != ServiceState.IDLE_MONITORING ||
                    fsm.activeForegroundOverride.value.suspendsFaceProbes()
                ) return@collectLatest
                fsm.triggerManualProbe(
                    reason = TriggerReason.SERVICE_STARTED,
                    proposedGravity = gravityMonitor?.latestProposedOrientation,
                    bypassCooldown = true
                )
            }
        }

        // Keep active ongoing notifications synced with both statusNotificationEnabled AND appLanguage
        // while coalescing transient DEBOUNCING flips out of notification Binder IPC.
        val fsm = container.stateMachine
        serviceScope.launch {
            var detailed = container.settings.value.statusNotificationEnabled
            var lastLang = container.settings.value.appLanguage
            container.settings
                .map { it.statusNotificationEnabled to it.appLanguage }
                .distinctUntilChanged()
                .collectLatest { (enabled, appLanguage) ->
                    val langChanged = appLanguage != lastLang
                    lastLang = appLanguage
                    if (langChanged) {
                        val resolved = dev.rotateyes.ui.AppLocaleHelper.resolveLanguage(this@SmartRotateService, appLanguage)
                        ensureNotificationChannels(
                            dev.rotateyes.ui.AppLocaleHelper.localizedContext(this@SmartRotateService, resolved),
                            force = true
                        )
                    }
                    if (!enabled) {
                        // Initial promotion already removed the other channel's notification.
                        // A successful service start clears the recovery notice exactly once.
                        if (startedForeground && detailed &&
                            rebindForegroundNotification(NOTIF_ID_SILENT, buildMinimalNotification())
                        ) {
                            detailed = false
                            runCatching { nm.cancel(NOTIF_ID_STATUS) }
                        } else if (startedForeground && !detailed && langChanged) {
                            runCatching { nm.notify(NOTIF_ID_SILENT, buildMinimalNotification()) }
                        }
                        return@collectLatest
                    }
                    var firstStatusFrame = !detailed
                    // Suppress transient DEBOUNCING flips so micro-motion/walking never spams SystemUI IPC.
                    val stableStateFlow = fsm.state.map { st ->
                        if (st == ServiceState.DEBOUNCING) ServiceState.IDLE_MONITORING else st
                    }.distinctUntilChanged()
                    combine(
                        stableStateFlow, fsm.lastReport, fsm.isYieldedToSystem, fsm.isGravityPassThroughActive,
                        fsm.activeForegroundOverride, fsm.currentOrientation, container.effectivePowerSaveState
                    ) { Unit }.collect {
                        if (startedForeground) {
                            val displayState = fsm.state.value.let {
                                if (it == ServiceState.DEBOUNCING) ServiceState.IDLE_MONITORING else it
                            }
                            val notif = buildStatusNotification(displayState, fsm.lastReport.value)
                            if (firstStatusFrame) {
                                if (rebindForegroundNotification(NOTIF_ID_STATUS, notif)) {
                                    firstStatusFrame = false
                                    detailed = true
                                    runCatching { nm.cancel(NOTIF_ID_SILENT) }
                                }
                            } else {
                                // An optional status update must not kill the camera service.
                                runCatching { nm.notify(NOTIF_ID_STATUS, notif) }
                            }
                        }
                    }
                }
        }

        serviceScope.launch {
            container.effectiveSettings
                .map { it.sensitivityProfile }
                .distinctUntilChanged()
                .collect { profile ->
                    gravityMonitor?.syncPowerProfile(profile)
                    syncInteractiveWatchdogInterval(profile.interactiveWatchdogIntervalMs)
                }
        }
    }

    private var activeWatchdogIntervalMs: Long = 0L
    private var lastHealthCheckAtMs: Long = 0L

    /**
     * Idempotent anti-freeze recovery called by ScreenStateMonitor (SCREEN_ON/USER_PRESENT/unlock
     * watcher), DisplayListener, MainActivity.onResume, LauncherGuardAccessibilityService, and the
     * interactive-only health watchdog.
     *
     * Guarantees Rotateyes NEVER stays dead after screen-off wake, biometric fast-unlock, or long
     * idle HyperOS sensor-listener throttling.
     */
    private fun registerDisplayWatch() {
        val listener = displayListener ?: return
        if (displayListenerRegistered) return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
        if (runCatching {
                dm.registerDisplayListener(listener, mainHandler)
            }.isSuccess
        ) {
            displayListenerRegistered = true
        }
    }

    private fun unregisterDisplayWatch() {
        val listener = displayListener ?: return
        if (!displayListenerRegistered) return
        displayListenerRegistered = false
        val dm = getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
        runCatching { dm.unregisterDisplayListener(listener) }
    }

    private fun ensureActiveAndHealthy(knownAwakeUnlocked: Boolean = false) {
        if (!startedForeground) return
        if (!knownAwakeUnlocked && screenStateMonitor?.refresh() != true) return
        lastHealthCheckAtMs = SystemClock.elapsedRealtime()
        modelRelease.cancel()
        container.refreshSystemPowerSaveMode(reason = "service_health")
        if (!startedForeground) return

        val fsm = container.stateMachine
        if (fsm.state.value == ServiceState.PAUSED_SCREEN_OFF) {
            // Sync live camera availability silently BEFORE onScreenUnlocked() so Face-Unlock HAL
            // teardown or screen-off app exits cannot fire spurious busy/release transitions after unlock.
            container.cameraAvailabilityTracker.setPaused(false, emitTransition = false)
            // Unlock and a panel swap can arrive in the same frame. Resolve the new
            // screen scope before letting the old cover-screen lock write anything.
            checkForFoldTransition(forcedByHinge = false)
            val deferMs = container.effectiveSettings.value.sensitivityProfile.unlockSettleCheckMs
            hingeAngleMonitor?.start()
            registerDisplayWatch()
            // Start GravityMonitor BEFORE onScreenUnlocked() when AI monitoring is expected so
            // live gravity / desk-evidence streams are live immediately (especially on Tier 5
            // EXTREME where deferMs == 0 and UNLOCK_RECHECK launches synchronously).
            if (container.mayMonitorMotionAfterUnlock(displayGeometry)) {
                syncMotionMonitoring(knownAwakeUnlocked = true, allowPreUnlockStart = true)
            }
            fsm.onScreenUnlocked(deferIfMovingDelayMs = deferMs)
            syncMotionMonitoring(knownAwakeUnlocked = true)
        } else {
            fsm.checkHealthSelfHeal()
            hingeAngleMonitor?.start()
            registerDisplayWatch()
            syncMotionMonitoring(knownAwakeUnlocked = true)
        }
    }

    private fun shouldMonitorMotion(): Boolean {
        val override = container.stateMachine.activeForegroundOverride.value
        return !override.suspendsFaceProbes() &&
            (container.effectiveSettings.value.serviceDesiredEnabled || !override.isLauncherGuard())
    }

    private fun pauseMotionMonitoring() {
        stopInteractiveWatchdog()
        container.cameraAvailabilityTracker.setPaused(true)
        gravityMonitor?.stop()
    }

    private fun syncMotionMonitoring(
        knownAwakeUnlocked: Boolean = false,
        allowPreUnlockStart: Boolean = false
    ) {
        val monitor = gravityMonitor ?: return
        val fsm = container.stateMachine
        if (!startedForeground ||
            (!allowPreUnlockStart && fsm.state.value == ServiceState.PAUSED_SCREEN_OFF) ||
            !shouldMonitorMotion()
        ) {
            pauseMotionMonitoring()
            return
        }
        if (!knownAwakeUnlocked && screenStateMonitor?.refresh() != true) return
        container.cameraAvailabilityTracker.setPaused(false)
        if (!monitor.isRegistered) monitor.start()
        else if (monitor.isSensorStreamStale()) monitor.forceRestart()
        startInteractiveWatchdog()
    }

    /**
     * Ultra-lightweight interactive-only heartbeat (0 wakeups while screen is off).
     * Verifies at the active tier's watchdog interval while awake that sensor callbacks remain alive
     * and FSM isn't stalled, without waking L1 stationary sensor cruise.
     */
    private fun startInteractiveWatchdog(initialDelayMs: Long? = null) {
        if (interactiveWatchdogJob?.isActive == true) return
        val intervalMs = container.effectiveSettings.value.sensitivityProfile.interactiveWatchdogIntervalMs
        activeWatchdogIntervalMs = intervalMs
        if (lastHealthCheckAtMs == 0L) lastHealthCheckAtMs = SystemClock.elapsedRealtime()
        interactiveWatchdogJob = serviceScope.launch {
            var nextDelay = initialDelayMs ?: intervalMs
            while (startedForeground) {
                kotlinx.coroutines.delay(nextDelay.coerceAtLeast(1_000L))
                // Pause on both a missed SCREEN_OFF and a lit keyguard. The screen
                // monitor owns the bounded biometric watch and resumes the streams once.
                ensureActiveAndHealthy()
                nextDelay = container.effectiveSettings.value.sensitivityProfile.interactiveWatchdogIntervalMs
                activeWatchdogIntervalMs = nextDelay
            }
        }
    }

    private fun syncInteractiveWatchdogInterval(newIntervalMs: Long) {
        if (interactiveWatchdogJob?.isActive != true || activeWatchdogIntervalMs == newIntervalMs) return
        val elapsed = (SystemClock.elapsedRealtime() - lastHealthCheckAtMs).coerceAtLeast(0L)
        val remaining = (newIntervalMs - elapsed).coerceAtLeast(1_000L)
        stopInteractiveWatchdog()
        startInteractiveWatchdog(initialDelayMs = remaining)
    }

    private fun stopInteractiveWatchdog() {
        interactiveWatchdogJob?.cancel()
        interactiveWatchdogJob = null
        activeWatchdogIntervalMs = 0L
    }

    private fun checkForFoldTransition(
        forcedByHinge: Boolean,
        sample: DisplayGeometry? = null,
        incoming: ForegroundWindow? = null,
        hingeUnfolded: Boolean? = null
    ): Boolean {
        if (!startedForeground) return false
        val liveGeo = sample ?: container.currentLiveDisplayGeometry() ?: return false
        val panelChanged = incoming != null || displayGeometry.isPanelSwap(liveGeo)
        displayGeometry = liveGeo
        if (!panelChanged) {
            container.onSamePanelGeometryRefreshed(liveGeo)
        }
        if (!forcedByHinge && !panelChanged) {
            return false
        }
        if (forcedByHinge && !panelChanged &&
            container.stateMachine.activeForegroundOverride.value.suspendsFaceProbes()
        ) {
            return false
        }

        val nowMs = SystemClock.elapsedRealtime()
        // If DisplayListener already handled this exact fold posture within the last 2s, ignore
        // the trailing hardware hinge-angle settle callback instead of double-resetting the FSM.
        if (forcedByHinge && !panelChanged && hingeUnfolded != null) {
            val displayAlreadyMatchesHinge =
                (liveGeo.foldProfile == DisplayFoldProfile.INNER_UNFOLDED) == hingeUnfolded
            if (displayAlreadyMatchesHinge && lastFoldTriggerAtMs != 0L &&
                (nowMs - lastFoldTriggerAtMs) < HINGE_POST_DISPLAY_DEDUP_MS
            ) {
                return true
            }
        }

        // Deduplicate rapid multi-signal bursts (Hinge sensor + DisplayListener + onConfigurationChanged
        // often fire within ~50-200ms of the same physical fold/unfold action).
        if (lastFoldTriggerAtMs != 0L && (nowMs - lastFoldTriggerAtMs) < FOLD_TRIGGER_DEDUP_MS &&
            !panelChanged
        ) {
            return true
        }
        lastFoldTriggerAtMs = nowMs
        if (panelChanged) {
            gravityMonitor?.onPanelSwapped()
        } else {
            gravityMonitor?.clearDeskEvidence()
        }
        gravityMonitor?.wakeToActive(FOLD_L2_WARMUP_MS)

        if (!panelChanged) {
            // Hardware hinge moved before DisplayManager swapped panels: schedule a clean
            // recalibration WITHOUT clearing controller ownership or leaking AUTO=1 pass-through.
            container.stateMachine.requestFoldRecalibration(gravityMonitor?.latestProposedOrientation)
            return true
        }

        container.onFoldProfileChanged(liveGeo)
        requestTileRefresh()
        container.stateMachine.onFoldProfileChanged(
            newProfile = liveGeo.foldProfile,
            liveOrientation = liveGeo.currentOrientation,
            proposedGravity = gravityMonitor?.latestProposedOrientation,
            isNaturalLandscape = liveGeo.isNaturalLandscape,
            isLargeScreen = liveGeo.isLargeScreen,
            incoming = incoming
        )
        return true
    }

    private fun shutdownService() {
        stopMonitoringPipeline()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        cancelAllServiceNotifications(this)
        container.releaseIdleVisionEnginesAsync()
        requestTileRefresh()
        stopSelf()
    }

    private fun stopMonitoringPipeline() {
        if (!startedForeground) return
        startedForeground = false
        modelRelease.cancel()
        serviceScope.coroutineContext.cancelChildren()
        stopInteractiveWatchdog()
        container.monitoringSession = null
        container.liveSensorDiagnosticProvider = null
        container.liveSensorPowerProvider = null
        container.stateMachine.onAnchorAcknowledged = null
        container.stateMachine.isFaceUpDesk = null
        container.cameraAvailabilityTracker.onExternalCameraBusyChanged = null
        container.cameraAvailabilityTracker.onCameraAvailableHint = null
        unregisterDisplayWatch()
        displayListener = null
        gravityMonitor?.stop()
        gravityMonitor = null
        hingeAngleMonitor?.stop()
        hingeAngleMonitor = null
        screenStateMonitor?.stop()
        screenStateMonitor = null
        container.cameraAvailabilityTracker.stop()
        container.stateMachine.stop()
        container.releaseRotationController()
    }

    private fun rebindForegroundNotification(notifId: Int, notif: Notification): Boolean = runCatching {
        ServiceCompat.startForeground(this, notifId, notif, cameraFgsType())
        true
    }.getOrDefault(false)

    private val openAppIntent by lazy(LazyThreadSafetyMode.NONE) {
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
    private val probeIntent by lazy(LazyThreadSafetyMode.NONE) {
        PendingIntent.getService(
            this,
            1,
            Intent(this, SmartRotateService::class.java).setAction(ACTION_PROBE_NOW),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
    private val stopIntent by lazy(LazyThreadSafetyMode.NONE) {
        PendingIntent.getService(
            this,
            2,
            Intent(this, SmartRotateService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun buildMinimalNotification(): Notification {
        val strings = AppLocaleHelper.stringsFor(this, container.settings.value.appLanguage)
        return NotificationCompat.Builder(this, CHANNEL_SILENT_HIDDEN)
            .setSmallIcon(R.drawable.ic_tile_rotateyes)
            .setContentTitle(strings.notifMinimalTitle)
            .setContentText(strings.notifMinimalText)
            .setOngoing(false)
            .setSilent(true)
            .setShowWhen(false)
            .setLocalOnly(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .setContentIntent(openAppIntent)
            .build()
    }

    private fun buildStatusNotification(state: ServiceState, lastReport: ProbeReport?): Notification {
        val lang = AppLocaleHelper.resolveLanguage(this, container.settings.value.appLanguage)
        val strings = AppLocaleHelper.stringsFor(lang)
        val isZh = lang == ResolvedLanguage.ZH
        val yielded = container.stateMachine.isYieldedToSystem.value
        val passThrough = container.stateMachine.isGravityPassThroughActive.value
        val activeOverride = container.stateMachine.activeForegroundOverride.value
        val powerState = container.effectivePowerSaveState.value
        val liveGeo = if (::displayGeometry.isInitialized) displayGeometry else container.currentDisplayGeometry()
        val modeTag = activeOverride.localizedControlLabel(
            container.stateMachine.currentOrientation.value,
            liveGeo.isNaturalLandscape,
            yielded,
            passThrough,
            lang
        )
        val stateLabel = state.localizedLabel(lang)
        // A report from the previous app can show the exact opposite direction.
        val report = lastReport.takeUnless { activeOverride.suspendsFaceProbes() }
        val summaryLine = if (activeOverride.suspendsFaceProbes()) modeTag
            else report?.localizedDecisionSummary(lang) ?: stateLabel

        val bigText = buildString {
            append(if (isZh) "状态：$stateLabel" else "State: $stateLabel")
            if (activeOverride != EffectiveForegroundOverride.None) {
                val ruleLbl = activeOverride.localizedShortLabel(liveGeo.isNaturalLandscape, lang)
                append(if (isZh) "（当前规则：$ruleLbl）" else " (Rule: $ruleLbl)")
            } else if (yielded) {
                append(if (isZh) "（低置信/暗光，已交还系统原生决定）" else " (Low-light/uncertain, yielded to system)")
            } else if (passThrough) {
                append(if (isZh) "（人脸与重力同向，已放行原生自动旋转 AUTO=1）" else " (Aligned with gravity, native AUTO=1)")
            }
            if (powerState.isDowngradedToEcoByPowerSave) {
                val orig = container.settings.value.sensitivityProfile.localizedLabel(lang)
                append(
                    if (isZh) "\n省电：已临时切至 1档 · 极致能效（原设置：$orig）"
                    else "\nBattery Saver: temporarily Tier 1 Eco (was $orig)"
                )
            }
            append(
                if (isZh) "\n通道：${container.currentActiveBackendLabel(english = false)}"
                else "\nChannel: ${container.currentActiveBackendLabel(english = true)}"
            )
            if (report != null) {
                if (report.cameraId.isNotBlank()) {
                    val profileLbl = report.displayProfile.localizedLabel(lang)
                    append(
                        if (isZh) "\n设备：$profileLbl · 前摄 #${report.cameraId} (${report.sensorOrientationDeg}°)"
                        else "\nDevice: $profileLbl · Cam #${report.cameraId} (${report.sensorOrientationDeg}°)"
                    )
                }
                val trigLbl = report.triggerReason.localizedLabel(lang)
                val decLbl = report.localizedDecisionSummary(lang)
                append(if (isZh) "\n触发：$trigLbl" else "\nTrigger: $trigLbl")
                append(if (isZh) "\n判定：$decLbl" else "\nVerdict: $decLbl")
                if (report.orientationScores.isNotEmpty()) {
                    val scoresStr = report.orientationScores.joinToString(" | ") {
                        "${it.orientation.degrees}°:${"%.2f".format(java.util.Locale.US, it.fusedScore)}"
                    }
                    append(if (isZh) "\n四向：$scoresStr" else "\n4-Way: $scoresStr")
                }
                val darkRescueTag = when {
                    !report.usedDarkRescue -> ""
                    report.darkRescueFrames > 0 -> if (isZh) " · 暗光兜底(${report.darkRescueFrames}帧)" else " · DarkRescue(${report.darkRescueFrames}f)"
                    report.darkBurstAttempted -> if (isZh) " · 暗光补拍(无可用帧)" else " · DarkBurst(0f)"
                    else -> ""
                }
                append(
                    if (isZh) {
                        "\n耗时：抓拍 ${report.captureMs}ms · 推理 ${report.inferMs}ms · 亮度 ${"%.0f".format(java.util.Locale.US, report.meanLuma)}" +
                            (if (report.usedLowLightBoost) " · 暗光增强" else "") +
                            darkRescueTag +
                            (if (report.usedPartialFaceExpansion) " · 半脸/局部补全" else "")
                    } else {
                        "\nTiming: Cap ${report.captureMs}ms · Infer ${report.inferMs}ms · Luma ${"%.0f".format(java.util.Locale.US, report.meanLuma)}" +
                            (if (report.usedLowLightBoost) " · Low-Light" else "") +
                            darkRescueTag +
                            (if (report.usedPartialFaceExpansion) " · Partial-Face" else "")
                    }
                )
            }
        }

        return NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_tile_rotateyes)
            .setContentTitle("Rotateyes · $modeTag · $stateLabel")
            .setContentText(summaryLine)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppIntent)
            .apply {
                if (activeOverride is EffectiveForegroundOverride.ForceFixed) addAction(0, strings.notifActionRecheckFixed, probeIntent)
                else if (!activeOverride.suspendsFaceProbes()) addAction(0, strings.notifActionCalibrate, probeIntent)
            }
            .apply {
                if (powerState.effectiveSettings.serviceDesiredEnabled) addAction(0, strings.notifActionStopGlobal, stopIntent)
                else addAction(0, strings.notifActionManageRules, openAppIntent)
            }
            .build()
    }

    private fun ensureNotificationChannels() {
        val lang = AppLocaleHelper.resolveLanguage(this, container.settings.value.appLanguage)
        ensureNotificationChannels(AppLocaleHelper.localizedContext(this, lang))
    }

    private fun requestTileRefresh() {
        requestTileRefresh(this)
    }

    companion object {
        private const val EXTRA_GENERATION = "dev.rotateyes.extra.START_GENERATION"
        const val ACTION_START = "dev.rotateyes.action.START"
        const val ACTION_STOP = "dev.rotateyes.action.STOP"
        const val ACTION_PROBE_NOW = "dev.rotateyes.action.PROBE_NOW"

        internal const val CHANNEL_SILENT_HIDDEN = "rotateyes_service_silent_hidden"
        private const val LEGACY_CHANNEL_MINIMAL = "rotateyes_service_minimal"
        private const val CHANNEL_STATUS = "rotateyes_service_status"
        private const val CHANNEL_ALERT = "rotateyes_alert"
        private const val LEGACY_NOTIF_ID_SERVICE = 1001
        private const val NOTIF_ID_RECOVERY = 1002
        private const val NOTIF_ID_STATUS = 1003
        private const val NOTIF_ID_SILENT = 1004
        private const val STARTUP_CALIBRATION_DELAY_MS = 180L
        private const val FOLD_TRIGGER_DEDUP_MS = 450L
        private const val HINGE_POST_DISPLAY_DEDUP_MS = 2_000L
        private const val FOLD_L2_WARMUP_MS = 4_000L
        private const val APP_SWITCH_L2_WARMUP_MS = 3_000L

        @Volatile
        private var channelsInitialized = false

        fun ensureNotificationChannels(context: Context, force: Boolean = false) {
            if (channelsInitialized && !force) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // Remove the legacy placeholder channel so upgrades from <= 0.8.6 stay clean.
            runCatching {
                if (nm.getNotificationChannel(LEGACY_CHANNEL_MINIMAL) != null) {
                    nm.deleteNotificationChannel(LEGACY_CHANNEL_MINIMAL)
                }
            }
            val minimalChannel = NotificationChannel(
                CHANNEL_SILENT_HIDDEN,
                context.getString(R.string.notif_channel_minimal_name),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = context.getString(R.string.notif_channel_minimal_desc)
                setShowBadge(false)
                setSound(null, null)
                enableLights(false)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            val statusChannel = NotificationChannel(
                CHANNEL_STATUS,
                context.getString(R.string.notif_channel_status_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.notif_channel_status_desc)
                setShowBadge(false)
                setSound(null, null)
            }
            val alertChannel = NotificationChannel(
                CHANNEL_ALERT,
                context.getString(R.string.notif_channel_alert_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.notif_channel_alert_desc)
            }
            nm.createNotificationChannels(listOf(minimalChannel, statusChannel, alertChannel))
            channelsInitialized = true
        }

        fun isMinimalNotificationChannelHidden(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return true
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.areNotificationsEnabled()) return true
            var ch = nm.getNotificationChannel(CHANNEL_SILENT_HIDDEN)
            if (ch == null || !channelsInitialized) {
                val app = context.applicationContext as? RotateyesApplication
                val channelCtx = if (app != null) {
                    val lang = dev.rotateyes.ui.AppLocaleHelper.resolveLanguage(context, app.container.settings.value.appLanguage)
                    dev.rotateyes.ui.AppLocaleHelper.localizedContext(context, lang)
                } else {
                    context
                }
                ensureNotificationChannels(channelCtx, force = ch == null)
                ch = nm.getNotificationChannel(CHANNEL_SILENT_HIDDEN)
            }
            return ch != null && ch.importance == NotificationManager.IMPORTANCE_NONE
        }

        fun cancelVisibleStatusNotifications(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching {
                nm.cancel(NOTIF_ID_STATUS)
                nm.cancel(NOTIF_ID_RECOVERY)
                nm.cancel(LEGACY_NOTIF_ID_SERVICE)
            }
        }

        fun cancelAllServiceNotifications(context: Context, keepRecovery: Boolean = false) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching {
                nm.cancel(NOTIF_ID_STATUS)
                nm.cancel(NOTIF_ID_SILENT)
                if (!keepRecovery) nm.cancel(NOTIF_ID_RECOVERY)
                nm.cancel(LEGACY_NOTIF_ID_SERVICE)
            }
        }

        // AppContainer.postRecoveryNotificationOnce owns user preference, screen and service checks.
        internal fun postRecoveryNotification(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            val container = (context.applicationContext as RotateyesApplication).container
            val lang = dev.rotateyes.ui.AppLocaleHelper.resolveLanguage(context, container.settings.value.appLanguage)
            val strings = dev.rotateyes.ui.AppLocaleHelper.stringsFor(lang)
            ensureNotificationChannels(dev.rotateyes.ui.AppLocaleHelper.localizedContext(context, lang))
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.areNotificationsEnabled() ||
                nm.getNotificationChannel(CHANNEL_ALERT)?.importance == NotificationManager.IMPORTANCE_NONE
            ) return false
            val resumeIntent = PendingIntent.getActivity(
                context,
                3,
                ForegroundTrampolineActivity.createRecoveryTapIntent(context),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ALERT)
                .setSmallIcon(R.drawable.ic_tile_rotateyes)
                .setContentTitle(strings.notifRecoveryTitle)
                .setContentText(strings.notifRecoveryText)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(resumeIntent)
                .build()
            return runCatching { nm.notify(NOTIF_ID_RECOVERY, notif) }.isSuccess
        }

        fun cancelRecoveryNotification(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching { nm.cancel(NOTIF_ID_RECOVERY) }
        }

        fun requestTileRefresh(context: Context) {
            runCatching {
                TileService.requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, SmartRotateTileService::class.java)
                )
            }
        }

        fun startFromForeground(
            context: Context,
            showToastOnFailure: Boolean = true,
            restoreOnly: Boolean = false
        ): Boolean {
            val container = (context.applicationContext as RotateyesApplication).container
            val strings = dev.rotateyes.ui.AppLocaleHelper.stringsFor(context, container.settings.value.appLanguage)
            if (!container.hasLoadedSettings) {
                if (showToastOnFailure) {
                    Toast.makeText(context, strings.toastServiceSettingsLoading, Toast.LENGTH_SHORT).show()
                }
                return false
            }
            container.refreshSystemPowerSaveMode(reason = "start_from_foreground", allowBackgroundRecovery = false)
            val requestedMode = if (restoreOnly) FaceServiceMode.forSettings(container.effectiveSettings.value)
                else FaceServiceMode.GLOBAL
            if (!container.hasPermissionsToStartService(requestedMode)) {
                if (showToastOnFailure) {
                    Toast.makeText(context, strings.toastServiceMissingPerms, Toast.LENGTH_LONG).show()
                }
                return false
            }
            if (restoreOnly && !container.wantsFaceService()) return false
            if (!restoreOnly && context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true) {
                return false
            }
            if (!restoreOnly) {
                val powerState = container.effectivePowerSaveState.value
                val willBePausedByPowerSave = powerState.isSystemPowerSaveMode &&
                    container.settings.value.powerSaveModePolicy == dev.rotateyes.core.model.PowerSaveModePolicy.PAUSE_GLOBAL
                if (willBePausedByPowerSave) {
                    container.setServiceDesiredEnabled(true)
                    if (showToastOnFailure) {
                        Toast.makeText(context, strings.toastServicePowerSavePaused, Toast.LENGTH_LONG).show()
                    }
                    requestTileRefresh(context)
                    return true
                }
            }
            val intent = Intent(context, SmartRotateService::class.java).setAction(ACTION_START)
            return try {
                if (!container.isServiceActive()) {
                    container.foregroundStart.dispatch { generation ->
                        context.startForegroundService(intent.putExtra(EXTRA_GENERATION, generation))
                    }
                }
                if (!restoreOnly) container.setServiceDesiredEnabled(true)
                true
            } catch (_: RuntimeException) {
                if (showToastOnFailure) {
                    Toast.makeText(context, strings.toastServiceStartBlocked, Toast.LENGTH_LONG).show()
                }
                false
            }
        }

        fun stopByUser(context: Context) {
            val container = (context.applicationContext as RotateyesApplication).container
            container.setServiceDesiredEnabled(false)
            requestTileRefresh(context)
        }
    }
}
