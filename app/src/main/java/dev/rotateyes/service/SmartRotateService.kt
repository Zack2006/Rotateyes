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
import dev.rotateyes.core.display.ActivityOrientationPolicy
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.display.ForegroundWindow
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.model.ProbeReport
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.core.motion.SettlementConfig
import dev.rotateyes.sensor.GravityMonitor
import dev.rotateyes.sensor.HingeAngleMonitor
import dev.rotateyes.sensor.ScreenStateMonitor
import dev.rotateyes.ui.MainActivity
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
import kotlin.math.abs

/**
 * Foreground camera service that stays idle on low-power 3D posture sensors (0 camera usage, no green dot)
 * and only opens the front camera for ~250-450ms when triggered by a settled posture transition.
 *
 * Notification behavior is controlled by [dev.rotateyes.core.model.AppSettings.statusNotificationEnabled]:
 * - OFF (default): binds the camera FGS to a dedicated IMPORTANCE_NONE silent channel using
 *   [NOTIF_ID_SILENT] and cancels [NOTIF_ID_STATUS], keeping Notification Center clean without asking
 *   the user to revoke notification permissions.
 * - ON (opt-in): live-updates a rich persistent status notification ([NOTIF_ID_STATUS], BigTextStyle)
 *   with service state, active foldable front camera, 4-way score summary, latency, and one-tap recalibration.
 */
class SmartRotateService : Service() {

    private lateinit var container: AppContainer
    private lateinit var powerManager: android.os.PowerManager
    private lateinit var keyguardManager: android.app.KeyguardManager
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var gravityMonitor: GravityMonitor? = null
    private var hingeAngleMonitor: HingeAngleMonitor? = null
    private var screenStateMonitor: ScreenStateMonitor? = null
    private var displayListener: android.hardware.display.DisplayManager.DisplayListener? = null
    private var interactiveWatchdogJob: kotlinx.coroutines.Job? = null
    private var startedForeground = false
    private lateinit var displayGeometry: DisplayGeometry
    private var lastFoldProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB
    private var lastNaturalWidthPx: Int = 0
    private var lastNaturalHeightPx: Int = 0
    private var lastFoldTriggerAtMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        container = (application as RotateyesApplication).container
        powerManager = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        ensureNotificationChannels()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (startedForeground && ::displayGeometry.isInitialized) {
            val previous = displayGeometry.currentOrientation
            if (!checkForFoldTransition(forcedByHinge = false) &&
                displayGeometry.currentOrientation != previous
            ) container.stateMachine.onDisplayChangeHint()
            ensureActiveAndHealthy()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                container.setServiceDesiredEnabled(false)
                container.cancelPendingAutoRecovery()
                if (!startedForeground || !container.wantsFaceService()) shutdownService()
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

        // A queued recovery request is never permission to enable the global switch.
        if (intent?.action != ACTION_START || !container.wantsFaceService()) {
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
                container.notifyForegroundStartResult(success = false, error = fgsError)
                container.stateMachine.markDegraded()
                postRecoveryNotification(this)
                requestTileRefresh(this)
                stopSelf()
                return START_NOT_STICKY
            }
            startedForeground = true
            try {
                startMonitoringPipeline()
                container.onServiceStartedForeground()
                container.notifyForegroundStartResult(success = true)
                requestTileRefresh(this)
            } catch (error: RuntimeException) {
                android.util.Log.e("SmartRotateService", "Monitoring setup failed", error)
                val msg = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                stopMonitoringPipeline()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                cancelAllServiceNotifications(this)
                container.notifyForegroundStartResult(success = false, error = msg)
                container.stateMachine.markDegraded()
                postRecoveryNotification(this)
                requestTileRefresh(this)
                stopSelf()
            }
        } else {
            container.notifyForegroundStartResult(success = true)
            ensureActiveAndHealthy()
        }

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopMonitoringPipeline()
        cancelAllServiceNotifications(this)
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
            nm.cancel(if (showStatus) NOTIF_ID_SILENT else NOTIF_ID_STATUS)
            nm.cancel(LEGACY_NOTIF_ID_SERVICE)
            null
        } catch (error: RuntimeException) {
            android.util.Log.e("SmartRotateService", "promoteToCameraForeground failed", error)
            "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
        }
    }

    private fun startMonitoringPipeline() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID_RECOVERY)

        // The probe pipeline initializes both models on demand. Avoid an unobserved second
        // initialization job when the current app suspends all probes or the screen is locked.
        val initialGeometry = container.currentDisplayGeometry()
        displayGeometry = initialGeometry
        val initialOrientation = initialGeometry.currentOrientation
        lastFoldProfile = initialGeometry.foldProfile
        lastNaturalWidthPx = initialGeometry.naturalWidthPx
        lastNaturalHeightPx = initialGeometry.naturalHeightPx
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

        val gMon = GravityMonitor(
            context = this,
            currentOrientationProvider = { container.stateMachine.currentOrientation.value },
            allowReversePortraitProvider = {
                displayGeometry.shouldAllowRotation180(container.settings.value.allowReversePortrait)
            },
            switchThresholdProvider = { container.settings.value.gravitySwitchThresholdDeg },
            settlementConfigProvider = {
                val s = container.settings.value
                val coarse = container.stateMachine.isLandscapeCoarseMotionActive
                val table = when {
                    coarse && s.pitchNudgeEnabled -> SETTLEMENT_CONFIGS_COARSE_NUDGE_ON
                    coarse -> SETTLEMENT_CONFIGS_COARSE_NUDGE_OFF
                    s.pitchNudgeEnabled -> SETTLEMENT_CONFIGS_NUDGE_ON
                    else -> SETTLEMENT_CONFIGS_NUDGE_OFF
                }
                table.getValue(s.sensitivityProfile)
            },
            lowPowerCadenceProvider = {
                container.settings.value.sensitivityProfile.lowPowerSensorCadence
            },
            onLiveGravitySample = { tiltDeg, isFlat, proposedGravity ->
                container.stateMachine.onLiveGravitySample(
                    tiltFromCurrentDeg = tiltDeg,
                    isFlat = isFlat,
                    proposedGravity = proposedGravity
                )
            },
            onRestart = container.stateMachine::onMotionStreamRestarted,
            onMotionEvent = { motionEvent -> container.stateMachine.onMotionEvent(motionEvent) }
        )
        gravityMonitor = gMon
        container.stateMachine.onAnchorAcknowledged = { gMon.acknowledgeAnchor() }
        container.monitoringSession = AppContainer.MonitoringSession(
            onResume = ::ensureActiveAndHealthy,
            onPanelChange = { geometry, window ->
                checkForFoldTransition(forcedByHinge = false, sample = geometry, incoming = window)
            },
            shutdown = ::shutdownService
        )
        container.liveSensorDiagnosticProvider = {
            if (!shouldMonitorMotion()) {
                "应用规则/待命接管 · 姿态传感器已暂停"
            } else {
                val base = gravityMonitor?.diagnosticSummary() ?: "服务未启动"
                val sceneTag = container.stateMachine.currentSceneDiagnosticTag()
                if (sceneTag != null) "$base · $sceneTag" else base
            }
        }
        // Stop the three high-rate streams together. The hinge and display listeners stay
        // active so an app switch or a panel change can immediately resume normal sampling.
        serviceScope.launch {
            combine(
                container.stateMachine.activeForegroundOverride,
                container.settings.map { it.serviceDesiredEnabled }.distinctUntilChanged()
            ) { override, global ->
                !override.suspendsFaceProbes() && (global || !override.isLauncherGuard())
            }
                .distinctUntilChanged()
                .collect { syncMotionMonitoring() }
        }

        // Hardware on-change hinge sensor (API 30+ TYPE_HINGE_ANGLE, 0 polling): guarantees fold/unfold
        // recalibration even if user's wrist posture doesn't rotate or DisplayListener lags behind.
        val hMon = HingeAngleMonitor(
            context = this,
            onFoldPostureChanged = { _, _ ->
                checkForFoldTransition(forcedByHinge = true)
                ensureActiveAndHealthy()
            }
        )
        hingeAngleMonitor = hMon
        hMon.start()

        // Reuse the same warm-up on cold startup and when enabling global recognition
        // from standby. A quick OFF cancels the delay. The FSM deduplicates explicit rules.
        serviceScope.launch {
            container.settings.map { it.serviceDesiredEnabled }.distinctUntilChanged().collectLatest { global ->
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

        val sMon = ScreenStateMonitor(
            context = this,
            onScreenOff = {
                stopInteractiveWatchdog()
                container.cameraAvailabilityTracker.setPaused(true)
                gravityMonitor?.stop()
                container.stateMachine.onScreenOff()
            },
            onScreenUnlocked = {
                ensureActiveAndHealthy()
            }
        )
        screenStateMonitor = sMon
        sMon.start()
        if (container.stateMachine.state.value == ServiceState.PAUSED_SCREEN_OFF) sMon.nudgeUnlockWatch()

        val dm = getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
        val dListener = object : android.hardware.display.DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                checkForFoldTransition(forcedByHinge = false)
            }
            override fun onDisplayRemoved(displayId: Int) {
                checkForFoldTransition(forcedByHinge = false)
            }
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == android.view.Display.DEFAULT_DISPLAY) {
                    // Refresh-rate switches (notably inside games) are not wake events.
                    if (container.stateMachine.state.value == ServiceState.PAUSED_SCREEN_OFF &&
                        powerManager.isInteractive
                    ) screenStateMonitor?.nudgeUnlockWatch()
                    val previous = displayGeometry.currentOrientation
                    if (!checkForFoldTransition(forcedByHinge = false) &&
                        displayGeometry.currentOrientation != previous
                    ) container.stateMachine.onDisplayChangeHint()
                }
            }
        }
        displayListener = dListener
        dm.registerDisplayListener(dListener, android.os.Handler(android.os.Looper.getMainLooper()))

        // The passive tile subscribes while visible. No per-rotation SystemUI IPC here.
        val fsm = container.stateMachine
        serviceScope.launch {
            var detailed = container.settings.value.statusNotificationEnabled
            container.settings
                .map { it.statusNotificationEnabled }
                .distinctUntilChanged()
                .collectLatest { enabled ->
                    if (!enabled) {
                        if (startedForeground) {
                            if (detailed) {
                                // Switch FGS binding back to the IMPORTANCE_NONE hidden channel ID
                                // so Android immediately removes NOTIF_ID_STATUS from Notification Center.
                                val rebound = rebindForegroundNotification(NOTIF_ID_SILENT, buildMinimalNotification())
                                if (rebound) {
                                    nm.cancel(NOTIF_ID_STATUS)
                                    nm.cancel(LEGACY_NOTIF_ID_SERVICE)
                                    detailed = false
                                }
                            } else {
                                // Already bound to NOTIF_ID_SILENT: never touch Notification Center.
                                nm.cancel(NOTIF_ID_STATUS)
                                nm.cancel(LEGACY_NOTIF_ID_SERVICE)
                            }
                        } else {
                            nm.cancel(NOTIF_ID_STATUS)
                            nm.cancel(LEGACY_NOTIF_ID_SERVICE)
                            detailed = false
                        }
                        return@collectLatest
                    }
                    var firstStatusFrame = !detailed
                    // Coalesce simultaneous FSM changes. Only observe reports while opted in.
                    combine(
                        fsm.state, fsm.lastReport, fsm.isYieldedToSystem, fsm.isGravityPassThroughActive,
                        fsm.activeForegroundOverride, fsm.currentOrientation
                    ) { Unit }.collect {
                        if (startedForeground) {
                            val notif = buildStatusNotification(fsm.state.value, fsm.lastReport.value)
                            if (firstStatusFrame) {
                                if (rebindForegroundNotification(NOTIF_ID_STATUS, notif)) {
                                    firstStatusFrame = false
                                    detailed = true
                                    nm.cancel(NOTIF_ID_SILENT)
                                    nm.cancel(LEGACY_NOTIF_ID_SERVICE)
                                }
                            } else {
                                nm.notify(NOTIF_ID_STATUS, notif)
                            }
                        }
                    }
                }
        }

        serviceScope.launch {
            container.settings
                .map { it.sensitivityProfile.lowPowerSensorCadence }
                .distinctUntilChanged()
                .collect { lowPower ->
                    gravityMonitor?.syncSensorCadence(lowPower)
                }
        }
    }

    /**
     * Idempotent anti-freeze recovery called by ScreenStateMonitor (SCREEN_ON/USER_PRESENT/unlock
     * watcher), DisplayListener, MainActivity.onResume, LauncherGuardAccessibilityService, and the
     * interactive-only health watchdog.
     *
     * Guarantees Rotateyes NEVER stays dead after screen-off wake, biometric fast-unlock, or long
     * idle HyperOS sensor-listener throttling.
     */
    private fun ensureActiveAndHealthy(knownAwakeUnlocked: Boolean = false) {
        if (!startedForeground) return
        if (!knownAwakeUnlocked && (!powerManager.isInteractive || keyguardManager.isKeyguardLocked)) return

        val fsm = container.stateMachine
        if (fsm.state.value == ServiceState.PAUSED_SCREEN_OFF) {
            // Unlock and a panel swap can arrive in the same frame. Resolve the new
            // screen scope before letting the old cover-screen lock write anything.
            checkForFoldTransition(forcedByHinge = false)
            val deferMs = if (container.settings.value.sensitivityProfile.lowPowerSensorCadence) {
                UNLOCK_SETTLE_CHECK_LOW_POWER_MS
            } else {
                UNLOCK_SETTLE_CHECK_MS
            }
            fsm.onScreenUnlocked(deferIfMovingDelayMs = deferMs)
        } else {
            fsm.checkHealthSelfHeal()
        }
        syncMotionMonitoring(knownAwakeUnlocked = true)
    }

    private fun shouldMonitorMotion(): Boolean {
        val override = container.stateMachine.activeForegroundOverride.value
        return !override.suspendsFaceProbes() &&
            (container.settings.value.serviceDesiredEnabled || !override.isLauncherGuard())
    }

    private fun syncMotionMonitoring(knownAwakeUnlocked: Boolean = false) {
        val monitor = gravityMonitor ?: return
        val fsm = container.stateMachine
        if (!startedForeground || fsm.state.value == ServiceState.PAUSED_SCREEN_OFF ||
            !shouldMonitorMotion() ||
            (!knownAwakeUnlocked && (!powerManager.isInteractive || keyguardManager.isKeyguardLocked))
        ) {
            container.cameraAvailabilityTracker.setPaused(true)
            monitor.stop()
            stopInteractiveWatchdog()
            return
        }
        container.cameraAvailabilityTracker.setPaused(false)
        if (!monitor.isRegistered) monitor.start()
        else if (monitor.isSensorStreamStale()) monitor.forceRestart()
        startInteractiveWatchdog()
    }

    /**
     * Ultra-lightweight interactive-only heartbeat (0 wakeups while screen is off).
     * Verifies every 5s while awake that sensor callbacks remain alive and FSM isn't stalled.
     */
    private fun startInteractiveWatchdog() {
        if (interactiveWatchdogJob?.isActive == true) return
        interactiveWatchdogJob = serviceScope.launch {
            while (startedForeground) {
                kotlinx.coroutines.delay(INTERACTIVE_WATCHDOG_INTERVAL_MS)
                if (!startedForeground) break
                if (!powerManager.isInteractive) {
                    // Screen went off — stop watchdog completely (0 battery wakeups while asleep)
                    break
                }
                if (!keyguardManager.isKeyguardLocked) {
                    ensureActiveAndHealthy(knownAwakeUnlocked = true)
                }
            }
        }
    }

    private fun stopInteractiveWatchdog() {
        interactiveWatchdogJob?.cancel()
        interactiveWatchdogJob = null
    }

    private fun checkForFoldTransition(
        forcedByHinge: Boolean,
        sample: DisplayGeometry? = null,
        incoming: ForegroundWindow? = null
    ): Boolean {
        if (!startedForeground) return false
        val liveGeo = sample ?: container.currentDisplayGeometry()
        val profileChanged = incoming != null || liveGeo.foldProfile != lastFoldProfile ||
            liveGeo.isNaturalLandscape != displayGeometry.isNaturalLandscape
        displayGeometry = liveGeo
        val naturalPanelSwapped = lastNaturalWidthPx > 0 && lastNaturalHeightPx > 0 && (
            abs(liveGeo.naturalWidthPx - lastNaturalWidthPx) > PANEL_SWAP_DELTA_PX ||
                abs(liveGeo.naturalHeightPx - lastNaturalHeightPx) > PANEL_SWAP_DELTA_PX
            )
        if (!forcedByHinge && !profileChanged && !naturalPanelSwapped) {
            return false
        }
        if (forcedByHinge && !profileChanged && !naturalPanelSwapped &&
            container.stateMachine.activeForegroundOverride.value.suspendsFaceProbes()
        ) {
            return false
        }

        val nowMs = SystemClock.elapsedRealtime()
        lastFoldProfile = liveGeo.foldProfile
        lastNaturalWidthPx = liveGeo.naturalWidthPx
        lastNaturalHeightPx = liveGeo.naturalHeightPx

        // Deduplicate rapid multi-signal bursts (Hinge sensor + DisplayListener + onConfigurationChanged
        // often fire within ~50-200ms of the same physical fold/unfold action).
        if (lastFoldTriggerAtMs != 0L && (nowMs - lastFoldTriggerAtMs) < FOLD_TRIGGER_DEDUP_MS && !profileChanged) {
            return true
        }
        lastFoldTriggerAtMs = nowMs

        // A hinge-only hint can arrive before the actual panel swap. Keep the original
        // rotation snapshot until a different profile is truly active.
        if (profileChanged) {
            container.onFoldProfileChanged(liveGeo)
            requestTileRefresh()
        }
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
        serviceScope.coroutineContext.cancelChildren()
        stopInteractiveWatchdog()
        container.monitoringSession = null
        container.liveSensorDiagnosticProvider = null
        container.stateMachine.onAnchorAcknowledged = null
        container.cameraAvailabilityTracker.onExternalCameraBusyChanged = null
        container.cameraAvailabilityTracker.onCameraAvailableHint = null
        displayListener?.let { listener ->
            val dm = getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            runCatching { dm.unregisterDisplayListener(listener) }
        }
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
        return NotificationCompat.Builder(this, CHANNEL_SILENT_HIDDEN)
            .setSmallIcon(R.drawable.ic_tile_rotateyes)
            .setContentTitle(if (container.settings.value.serviceDesiredEnabled) "Rotateyes 运行中" else "Rotateyes · 按应用运行")
            .setContentText(if (container.settings.value.serviceDesiredEnabled) "智能旋转已开启" else "仅在设为「听 Rotateyes」的应用和屏幕上识别人脸")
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
        val yielded = container.stateMachine.isYieldedToSystem.value
        val passThrough = container.stateMachine.isGravityPassThroughActive.value
        val activeOverride = container.stateMachine.activeForegroundOverride.value
        val liveGeo = if (::displayGeometry.isInitialized) displayGeometry else container.currentDisplayGeometry()
        val modeTag = activeOverride.controlLabel(
            container.stateMachine.currentOrientation.value, liveGeo.isNaturalLandscape, yielded, passThrough
        )
        // A report from the previous app can show the exact opposite direction.
        val report = lastReport.takeUnless { activeOverride.suspendsFaceProbes() }
        val summaryLine = if (activeOverride.suspendsFaceProbes()) modeTag
            else report?.decisionSummary ?: state.labelZh

        val bigText = buildString {
            append("状态：${state.labelZh}")
            if (activeOverride != EffectiveForegroundOverride.None) {
                append("（当前规则：${activeOverride.shortLabelZh(liveGeo.isNaturalLandscape)}）")
            } else if (yielded) {
                append("（低置信/暗光，已交还系统原生决定）")
            } else if (passThrough) {
                append("（人脸与重力同向，已放行原生自动旋转 AUTO=1）")
            }
            append("\n通道：${container.currentActiveBackendLabel()}")
            if (report != null) {
                if (report.cameraId.isNotBlank()) {
                    append("\n设备：${report.displayProfile.labelZh} · 前摄 #${report.cameraId} (${report.sensorOrientationDeg}°)")
                }
                append("\n触发：${report.triggerReason.labelZh}")
                append("\n判定：${report.decisionSummary}")
                if (report.orientationScores.isNotEmpty()) {
                    val scoresStr = report.orientationScores.joinToString(" | ") {
                        "${it.orientation.degrees}°:${"%.2f".format(java.util.Locale.US, it.fusedScore)}"
                    }
                    append("\n四向：$scoresStr")
                }
                append(
                    "\n耗时：抓拍 ${report.captureMs}ms · 推理 ${report.inferMs}ms · 亮度 ${"%.0f".format(java.util.Locale.US, report.meanLuma)}" +
                        (if (report.usedLowLightBoost) " · 暗光增强" else "") +
                        (if (report.usedPartialFaceExpansion) " · 半脸/局部补全" else "")
                )
            }
        }

        return NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_tile_rotateyes)
            .setContentTitle("Rotateyes · $modeTag · ${state.labelZh}")
            .setContentText(summaryLine)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppIntent)
            .apply {
                if (activeOverride is EffectiveForegroundOverride.ForceFixed) addAction(0, "复核固定方向", probeIntent)
                else if (!activeOverride.suspendsFaceProbes()) addAction(0, "立即校准", probeIntent)
            }
            .apply {
                if (container.settings.value.serviceDesiredEnabled) addAction(0, "关闭全局旋转", stopIntent)
                else addAction(0, "管理应用规则", openAppIntent)
            }
            .build()
    }

    private fun ensureNotificationChannels() {
        ensureNotificationChannels(this)
    }

    private fun requestTileRefresh() {
        requestTileRefresh(this)
    }

    companion object {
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
        private const val UNLOCK_SETTLE_CHECK_MS = 220L
        private const val UNLOCK_SETTLE_CHECK_LOW_POWER_MS = 280L
        private const val PANEL_SWAP_DELTA_PX = 150
        private const val FOLD_TRIGGER_DEDUP_MS = 450L
        private const val INTERACTIVE_WATCHDOG_INTERVAL_MS = 5_000L

        @Volatile
        private var channelsInitialized = false

        private fun buildSettlementConfigs(
            pitchNudgeEnabled: Boolean,
            landscapeCoarse: Boolean = false
        ) = SensitivityProfile.entries.associateWith { profile ->
            SettlementConfig(
                stillnessWindowMs = profile.stillnessWindowMs,
                movingSpeedThresholdDegPerSec = profile.movingSpeedThresholdDegPerSec,
                quietDriftThresholdDeg = profile.quietDriftThresholdDeg,
                motionEpisodeStartDeg = if (landscapeCoarse) {
                    ActivityOrientationPolicy.LANDSCAPE_COARSE_EPISODE_START_DEG
                } else {
                    10f
                },
                maxMotionHoldMs = profile.maxMotionHoldMs,
                settleTrigger3DDeg = if (landscapeCoarse) {
                    maxOf(profile.postureShiftTriggerDeg, ActivityOrientationPolicy.LANDSCAPE_COARSE_SHIFT_DEG)
                } else {
                    profile.postureShiftTriggerDeg
                },
                peakExcursionTriggerDeg = if (landscapeCoarse) {
                    maxOf(profile.peakExcursionTriggerDeg, ActivityOrientationPolicy.LANDSCAPE_COARSE_PEAK_DEG)
                } else {
                    profile.peakExcursionTriggerDeg
                },
                flatYawTriggerDeg = profile.flatYawTriggerDeg,
                pitchNudge = dev.rotateyes.core.motion.PitchNudgeConfig(
                    enabled = pitchNudgeEnabled,
                    minPeakSpeedDegPerSec = profile.nudgeMinPeakSpeedDegPerSec,
                    minAngleDeg = profile.nudgeMinAngleDeg,
                    maxAngleDeg = profile.nudgeMaxAngleDeg,
                    minAxisPurity = profile.nudgeMinAxisPurity,
                    maxOffAxisDeg = profile.nudgeMaxOffAxisDeg,
                    maxRollZDeg = profile.nudgeMaxRollZDeg,
                    maxImpulseMs = profile.nudgeMaxImpulseMs,
                    cooldownMs = profile.nudgeCooldownMs
                )
            )
        }

        private val SETTLEMENT_CONFIGS_NUDGE_ON = buildSettlementConfigs(pitchNudgeEnabled = true)
        private val SETTLEMENT_CONFIGS_NUDGE_OFF = buildSettlementConfigs(pitchNudgeEnabled = false)
        private val SETTLEMENT_CONFIGS_COARSE_NUDGE_ON =
            buildSettlementConfigs(pitchNudgeEnabled = true, landscapeCoarse = true)
        private val SETTLEMENT_CONFIGS_COARSE_NUDGE_OFF =
            buildSettlementConfigs(pitchNudgeEnabled = false, landscapeCoarse = true)

        fun ensureNotificationChannels(context: Context, force: Boolean = false) {
            if (channelsInitialized && !force) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // Remove the legacy IMPORTANCE_MIN placeholder channel so upgrades from <= 0.8.6
            // stop showing a stuck placeholder card when status notifications are disabled.
            runCatching {
                if (nm.getNotificationChannel(LEGACY_CHANNEL_MINIMAL) != null) {
                    nm.deleteNotificationChannel(LEGACY_CHANNEL_MINIMAL)
                }
            }
            val silentCreated = runCatching {
                val silentChannel = NotificationChannel(
                    CHANNEL_SILENT_HIDDEN,
                    context.getString(R.string.notif_channel_minimal_name),
                    NotificationManager.IMPORTANCE_NONE
                ).apply {
                    description = context.getString(R.string.notif_channel_minimal_desc)
                    setShowBadge(false)
                    setSound(null, null)
                    enableLights(false)
                    enableVibration(false)
                    lockscreenVisibility = Notification.VISIBILITY_SECRET
                }
                nm.createNotificationChannel(silentChannel)
                true
            }.getOrDefault(false)
            if (!silentCreated) {
                val fallbackChannel = NotificationChannel(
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
                nm.createNotificationChannel(fallbackChannel)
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
            nm.createNotificationChannel(statusChannel)
            nm.createNotificationChannel(alertChannel)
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
                ensureNotificationChannels(context, force = ch == null)
                ch = nm.getNotificationChannel(CHANNEL_SILENT_HIDDEN)
            }
            return ch != null && ch.importance == NotificationManager.IMPORTANCE_NONE
        }

        fun cancelVisibleStatusNotifications(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching {
                nm.cancel(NOTIF_ID_STATUS)
                nm.cancel(LEGACY_NOTIF_ID_SERVICE)
            }
        }

        fun cancelAllServiceNotifications(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching {
                nm.cancel(NOTIF_ID_STATUS)
                nm.cancel(NOTIF_ID_SILENT)
                nm.cancel(LEGACY_NOTIF_ID_SERVICE)
            }
        }

        fun postRecoveryNotification(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            ensureNotificationChannels(context)
            val resumeIntent = PendingIntent.getActivity(
                context,
                3,
                ForegroundTrampolineActivity.createRecoveryTapIntent(context),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ALERT)
                .setSmallIcon(R.drawable.ic_tile_rotateyes)
                .setContentTitle("Rotateyes 服务已暂停")
                .setContentText("重启或省电清理后等待恢复，轻点此处一键重启监听")
                .setAutoCancel(true)
                .setContentIntent(resumeIntent)
                .build()
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching { nm.notify(NOTIF_ID_RECOVERY, notif) }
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
            if (!container.hasLoadedSettings) {
                if (showToastOnFailure) {
                    Toast.makeText(context, "设置尚未读取完成，请稍后重试", Toast.LENGTH_SHORT).show()
                }
                return false
            }
            if (!container.hasPermissionsToStartService()) {
                if (showToastOnFailure) {
                    Toast.makeText(context, "请先授予相机和当前模式所需的方向控制权限", Toast.LENGTH_LONG).show()
                }
                return false
            }
            if (restoreOnly && !container.wantsFaceService()) return false
            if (!restoreOnly && context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true) {
                return false
            }
            val intent = Intent(context, SmartRotateService::class.java).setAction(ACTION_START)
            return try {
                // Both user entry points and service commands run on main. Publish intent
                // once after acceptance. A delayed command only reads the latest setting.
                if (!container.isServiceActive()) context.startForegroundService(intent)
                if (!restoreOnly) container.setServiceDesiredEnabled(true)
                true
            } catch (_: RuntimeException) {
                if (showToastOnFailure) {
                    Toast.makeText(context, "系统限制了服务启动，请在前台重新开启", Toast.LENGTH_LONG).show()
                }
                false
            }
        }

        fun stopByUser(context: Context) {
            val container = (context.applicationContext as RotateyesApplication).container
            container.setServiceDesiredEnabled(false)
            container.stopUnusedFaceService()
            requestTileRefresh(context)
        }
    }
}
