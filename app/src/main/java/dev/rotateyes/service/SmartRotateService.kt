package dev.rotateyes.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.rotateyes.R
import dev.rotateyes.app.AppContainer
import dev.rotateyes.app.RotateyesApplication
import dev.rotateyes.core.model.DisplayFoldProfile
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Foreground camera service that stays idle on low-power 3D posture sensors (0 camera usage, no green dot)
 * and only opens the front camera for ~250-450ms when triggered by a settled posture transition.
 *
 * Notification behavior is controlled by [dev.rotateyes.core.model.AppSettings.statusNotificationEnabled]:
 * - OFF (default): uses an IMPORTANCE_MIN silent minimal placeholder required by Android 14+ camera FGS
 *   with ZERO live status pushes.
 * - ON (opt-in): live-updates a rich persistent status notification (BigTextStyle) with service state,
 *   active foldable front camera, 4-way score summary, latency, and one-tap recalibration.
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
        if (startedForeground) {
            ensureActiveAndHealthy()
            checkForFoldTransition(forcedByHinge = false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdownService()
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
                }
                return START_NOT_STICKY
            }
        }

        if (!startedForeground) {
            val promoted = promoteToCameraForeground()
            if (!promoted) {
                container.stateMachine.markDegraded()
                postRecoveryNotification()
                stopSelf()
                return START_NOT_STICKY
            }
            startedForeground = true
            startMonitoringPipeline()
        } else {
            ensureActiveAndHealthy()
        }

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        cleanupMonitors()
        serviceScope.cancel()
        if (startedForeground) {
            container.releaseRotationController()
            container.stateMachine.stop()
            startedForeground = false
        }
        requestTileRefresh()
        super.onDestroy()
    }

    private fun promoteToCameraForeground(): Boolean {
        return try {
            val notif = buildCurrentNotification(
                state = ServiceState.IDLE_MONITORING,
                report = container.stateMachine.lastReport.value
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                } else {
                    0
                }
                ServiceCompat.startForeground(this, NOTIF_ID_SERVICE, notif, fgsType)
            } else {
                startForeground(NOTIF_ID_SERVICE, notif)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun startMonitoringPipeline() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID_RECOVERY)

        serviceScope.launch {
            container.faceDetector.initialize()
            container.anatomyVerifier.initialize()
        }

        val initialGeometry = container.currentDisplayGeometry()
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
        container.cameraAvailabilityTracker.start()
        container.attachRotationController(initialOrientation)
        container.stateMachine.start(
            initialOrientation = initialOrientation,
            initialFoldProfile = initialGeometry.foldProfile,
            initialIsNaturalLandscape = initialGeometry.isNaturalLandscape
        )

        val gMon = GravityMonitor(
            context = this,
            currentOrientationProvider = { container.stateMachine.currentOrientation.value },
            allowReversePortraitProvider = {
                container.currentDisplayGeometry()
                    .shouldAllowRotation180(container.settings.value.allowReversePortrait)
            },
            switchThresholdProvider = { container.settings.value.gravitySwitchThresholdDeg },
            settlementConfigProvider = {
                val p = container.settings.value.sensitivityProfile
                SettlementConfig(
                    stillnessWindowMs = p.stillnessWindowMs,
                    movingSpeedThresholdDegPerSec = p.movingSpeedThresholdDegPerSec,
                    quietDriftThresholdDeg = p.quietDriftThresholdDeg,
                    maxMotionHoldMs = p.maxMotionHoldMs,
                    settleTrigger3DDeg = p.postureShiftTriggerDeg,
                    peakExcursionTriggerDeg = p.peakExcursionTriggerDeg
                )
            },
            onLiveGravitySample = { tiltDeg, isFlat, proposedGravity ->
                container.stateMachine.onLiveGravitySample(
                    tiltFromCurrentDeg = tiltDeg,
                    isFlat = isFlat,
                    proposedGravity = proposedGravity
                )
            },
            onMotionEvent = { motionEvent -> container.stateMachine.onMotionEvent(motionEvent) }
        )
        gravityMonitor = gMon
        container.stateMachine.onAnchorAcknowledged = { gMon.acknowledgeAnchor() }
        container.onInteractiveResumeRequest = { ensureActiveAndHealthy() }
        container.liveSensorDiagnosticProvider = { gravityMonitor?.diagnosticSummary() ?: "服务未启动" }
        gMon.start()

        // Hardware on-change hinge sensor (API 30+ TYPE_HINGE_ANGLE, 0 polling): guarantees fold/unfold
        // recalibration even if user's wrist posture doesn't rotate or DisplayListener lags behind.
        val hMon = HingeAngleMonitor(
            context = this,
            onFoldPostureChanged = { _, _ ->
                ensureActiveAndHealthy()
                checkForFoldTransition(forcedByHinge = true)
            }
        )
        hingeAngleMonitor = hMon
        hMon.start()

        // Run ONE quick startup calibration probe so lying sideways immediately locks the verified
        // orientation (preventing first App launch from flashing to Landscape via ACCELEROMETER_ROTATION=1).
        serviceScope.launch {
            kotlinx.coroutines.delay(STARTUP_CALIBRATION_DELAY_MS)
            if (!startedForeground) return@launch
            if (container.stateMachine.activeForegroundOverride.value.suspendsFaceProbes()) return@launch
            container.stateMachine.triggerManualProbe(
                reason = TriggerReason.SERVICE_STARTED,
                proposedGravity = gravityMonitor?.latestProposedOrientation,
                bypassCooldown = true
            )
        }

        val sMon = ScreenStateMonitor(
            context = this,
            onScreenOff = {
                stopInteractiveWatchdog()
                gravityMonitor?.stop()
                container.stateMachine.onScreenOff()
            },
            onScreenUnlocked = {
                ensureActiveAndHealthy()
            }
        )
        screenStateMonitor = sMon
        sMon.start()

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
                    if (powerManager.isInteractive) {
                        screenStateMonitor?.nudgeUnlockWatch()
                        ensureActiveAndHealthy()
                    }
                    val triggeredFold = checkForFoldTransition(forcedByHinge = false)
                    if (!triggeredFold) {
                        container.stateMachine.onDisplayChangeHint()
                    }
                }
            }
        }
        displayListener = dListener
        dm.registerDisplayListener(dListener, android.os.Handler(android.os.Looper.getMainLooper()))

        if (powerManager.isInteractive) {
            startInteractiveWatchdog()
        }

        // Immediately switch between minimal silent placeholder and detailed live status when user toggles setting
        serviceScope.launch {
            container.settings
                .map { it.statusNotificationEnabled }
                .distinctUntilChanged()
                .collect {
                    if (startedForeground) {
                        val notif = buildCurrentNotification(
                            state = container.stateMachine.state.value,
                            report = container.stateMachine.lastReport.value
                        )
                        nm.notify(NOTIF_ID_SERVICE, notif)
                    }
                }
        }

        // Update Quick Settings tile always; only push live status notification when opted in
        serviceScope.launch {
            container.stateMachine.state.collect { state ->
                if (startedForeground && container.settings.value.statusNotificationEnabled) {
                    nm.notify(
                        NOTIF_ID_SERVICE,
                        buildStatusNotification(state, container.stateMachine.lastReport.value)
                    )
                }
                requestTileRefresh()
            }
        }
        serviceScope.launch {
            container.stateMachine.isYieldedToSystem.collect {
                if (startedForeground && container.settings.value.statusNotificationEnabled) {
                    nm.notify(
                        NOTIF_ID_SERVICE,
                        buildStatusNotification(
                            container.stateMachine.state.value,
                            container.stateMachine.lastReport.value
                        )
                    )
                }
                requestTileRefresh()
            }
        }
        serviceScope.launch {
            container.stateMachine.lastReport.collect { report ->
                if (report != null && startedForeground && container.settings.value.statusNotificationEnabled) {
                    nm.notify(
                        NOTIF_ID_SERVICE,
                        buildStatusNotification(container.stateMachine.state.value, report)
                    )
                }
            }
        }
        requestTileRefresh()
    }

    /**
     * Idempotent anti-freeze recovery called by ScreenStateMonitor (SCREEN_ON/USER_PRESENT/unlock
     * watcher), DisplayListener, MainActivity.onResume, LauncherGuardAccessibilityService, and the
     * interactive-only health watchdog.
     *
     * Guarantees Rotateyes NEVER stays dead after screen-off wake, biometric fast-unlock, or long
     * idle HyperOS sensor-listener throttling.
     */
    private fun ensureActiveAndHealthy() {
        if (!startedForeground) return
        if (!powerManager.isInteractive || keyguardManager.isKeyguardLocked) return

        val fsmState = container.stateMachine.state.value
        val gMon = gravityMonitor
        if (fsmState == ServiceState.PAUSED_SCREEN_OFF) {
            gMon?.forceRestart()
            container.stateMachine.onScreenUnlocked(gMon?.latestProposedOrientation)
        } else {
            if (gMon != null) {
                if (!gMon.isRegistered) {
                    gMon.start()
                } else if (gMon.isSensorStreamStale()) {
                    // HyperOS deep-idle / Doze occasionally silences a registered SensorEventListener
                    // without delivering onDestroy(); force a clean unregister+register cycle!
                    gMon.forceRestart()
                }
            }
            container.stateMachine.checkHealthSelfHeal()
        }
        startInteractiveWatchdog()
    }

    /**
     * Ultra-lightweight interactive-only heartbeat (0 wakeups while screen is off).
     * Verifies every 3.5s while awake that sensor callbacks remain alive and FSM isn't stalled.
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
                    ensureActiveAndHealthy()
                }
            }
        }
    }

    private fun stopInteractiveWatchdog() {
        interactiveWatchdogJob?.cancel()
        interactiveWatchdogJob = null
    }

    private fun checkForFoldTransition(forcedByHinge: Boolean): Boolean {
        if (!startedForeground) return false
        val liveGeo = container.currentDisplayGeometry()
        val profileChanged = liveGeo.foldProfile != lastFoldProfile
        val naturalPanelSwapped = lastNaturalWidthPx > 0 && lastNaturalHeightPx > 0 && (
            abs(liveGeo.naturalWidthPx - lastNaturalWidthPx) > PANEL_SWAP_DELTA_PX ||
                abs(liveGeo.naturalHeightPx - lastNaturalHeightPx) > PANEL_SWAP_DELTA_PX
            )
        if (!forcedByHinge && !profileChanged && !naturalPanelSwapped) {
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

        container.onFoldProfileChanged(liveGeo.foldProfile)
        container.stateMachine.onFoldProfileChanged(
            newProfile = liveGeo.foldProfile,
            liveOrientation = liveGeo.currentOrientation,
            proposedGravity = gravityMonitor?.latestProposedOrientation,
            isNaturalLandscape = liveGeo.isNaturalLandscape
        )
        return true
    }

    private fun shutdownService() {
        cleanupMonitors()
        container.releaseRotationController()
        container.stateMachine.stop()
        startedForeground = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        requestTileRefresh()
        stopSelf()
    }

    private fun cleanupMonitors() {
        stopInteractiveWatchdog()
        container.onInteractiveResumeRequest = null
        container.liveSensorDiagnosticProvider = null
        container.stateMachine.onAnchorAcknowledged = null
        container.cameraAvailabilityTracker.onExternalCameraBusyChanged = null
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
    }

    private fun buildCurrentNotification(state: ServiceState, report: ProbeReport?): Notification {
        return if (container.settings.value.statusNotificationEnabled) {
            buildStatusNotification(state, report)
        } else {
            buildMinimalNotification()
        }
    }

    private fun buildMinimalNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_MINIMAL)
            .setSmallIcon(R.drawable.ic_tile_rotateyes)
            .setContentTitle("Rotateyes 运行中")
            .setContentText("静默监听中 · 可在应用内按需开启实时状态通知")
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(openAppIntent)
            .build()
    }

    private fun buildStatusNotification(state: ServiceState, report: ProbeReport?): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val probeIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SmartRotateService::class.java).setAction(ACTION_PROBE_NOW),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, SmartRotateService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val yielded = container.stateMachine.isYieldedToSystem.value
        val passThrough = container.stateMachine.isGravityPassThroughActive.value
        val activeOverride = container.stateMachine.activeForegroundOverride.value
        val liveGeo = container.currentDisplayGeometry()
        val orientShort = container.stateMachine.currentOrientation.value.shortLabelForDisplay(liveGeo.isNaturalLandscape)
        val modeTag = when {
            activeOverride != dev.rotateyes.core.display.EffectiveForegroundOverride.None ->
                activeOverride.shortLabelZh()
            yielded -> "系统接管"
            passThrough -> "$orientShort·同向放行"
            else -> orientShort
        }
        val summaryLine = report?.decisionSummary ?: state.labelZh

        val bigText = buildString {
            append("状态：${state.labelZh}")
            if (activeOverride != dev.rotateyes.core.display.EffectiveForegroundOverride.None) {
                append("（当前规则：${activeOverride.shortLabelZh()}）")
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
                        "${it.orientation.degrees}°:${"%.2f".format(it.fusedScore)}"
                    }
                    append("\n四向：$scoresStr")
                }
                append(
                    "\n耗时：抓拍 ${report.captureMs}ms · 推理 ${report.inferMs}ms · 亮度 ${"%.0f".format(report.meanLuma)}" +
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
            .addAction(0, "立即校准", probeIntent)
            .addAction(0, "停止", stopIntent)
            .build()
    }

    private fun postRecoveryNotification() {
        val resumeIntent = PendingIntent.getActivity(
            this,
            3,
            ForegroundTrampolineActivity.createStartIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_tile_rotateyes)
            .setContentTitle("Rotateyes 服务已暂停")
            .setContentText("Android 后台限制已暂停监听，点击此处一键恢复")
            .setAutoCancel(true)
            .setContentIntent(resumeIntent)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID_RECOVERY, notif)
    }

    private fun ensureNotificationChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val minimalChannel = NotificationChannel(
            CHANNEL_MINIMAL,
            getString(R.string.notif_channel_minimal_name),
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = getString(R.string.notif_channel_minimal_desc)
            setShowBadge(false)
            setSound(null, null)
        }
        val statusChannel = NotificationChannel(
            CHANNEL_STATUS,
            getString(R.string.notif_channel_status_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_status_desc)
            setShowBadge(false)
            setSound(null, null)
        }
        val alertChannel = NotificationChannel(
            CHANNEL_ALERT,
            getString(R.string.notif_channel_alert_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = getString(R.string.notif_channel_alert_desc)
        }
        nm.createNotificationChannel(minimalChannel)
        nm.createNotificationChannel(statusChannel)
        nm.createNotificationChannel(alertChannel)
    }

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, SmartRotateTileService::class.java)
            )
        }
    }

    companion object {
        const val ACTION_START = "dev.rotateyes.action.START"
        const val ACTION_STOP = "dev.rotateyes.action.STOP"
        const val ACTION_PROBE_NOW = "dev.rotateyes.action.PROBE_NOW"

        private const val CHANNEL_MINIMAL = "rotateyes_service_minimal"
        private const val CHANNEL_STATUS = "rotateyes_service_status"
        private const val CHANNEL_ALERT = "rotateyes_alert"
        private const val NOTIF_ID_SERVICE = 1001
        private const val NOTIF_ID_RECOVERY = 1002
        private const val STARTUP_CALIBRATION_DELAY_MS = 180L
        private const val PANEL_SWAP_DELTA_PX = 150
        private const val FOLD_TRIGGER_DEDUP_MS = 450L
        private const val INTERACTIVE_WATCHDOG_INTERVAL_MS = 3_500L

        fun startFromForeground(context: Context) {
            val intent = Intent(context, SmartRotateService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, SmartRotateService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
