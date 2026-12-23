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
import android.os.Build
import android.os.IBinder
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.rotateyes.R
import dev.rotateyes.app.AppContainer
import dev.rotateyes.app.RotateyesApplication
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.sensor.GravityMonitor
import dev.rotateyes.sensor.ScreenStateMonitor
import dev.rotateyes.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground camera service that stays idle on low-power gravity sensors (0 camera usage, no green dot)
 * and only opens the front camera for ~250-450ms when triggered by a debounced gravity tilt or manual probe.
 */
class SmartRotateService : Service() {

    private lateinit var container: AppContainer
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var gravityMonitor: GravityMonitor? = null
    private var screenStateMonitor: ScreenStateMonitor? = null
    private var startedForeground = false

    override fun onCreate() {
        super.onCreate()
        container = (application as RotateyesApplication).container
        ensureNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdownService()
                return START_NOT_STICKY
            }
            ACTION_PROBE_NOW -> {
                if (startedForeground) {
                    container.stateMachine.triggerManualProbe(
                        reason = TriggerReason.MANUAL_NOTIFICATION,
                        proposedGravity = gravityMonitor?.latestProposedOrientation,
                        bypassCooldown = true
                    )
                }
                return START_NOT_STICKY
            }
        }

        // Start foreground camera service; gracefully degrade if Android 14+ blocks background launch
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
        }

        // Return START_NOT_STICKY so Android 14+ never crashes attempting background restart of camera FGS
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
            val notif = buildServiceNotification(ServiceState.IDLE_MONITORING, "监听中（0 相机占用）")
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
        // Cancel any lingering recovery alert
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID_RECOVERY)

        // Pre-warm offline ncnn YuNet + LiteRT BlazeFace & 478-pt FaceMesh models in IO thread
        serviceScope.launch {
            container.faceDetector.initialize()
            container.anatomyVerifier.initialize()
        }

        val initialOrientation = container.currentDisplayOrientation()
        container.cameraAvailabilityTracker.start()
        container.attachRotationController(initialOrientation)
        container.stateMachine.start(initialOrientation)

        val gMon = GravityMonitor(
            context = this,
            currentOrientationProvider = { container.stateMachine.currentOrientation.value },
            allowReversePortraitProvider = { container.settings.value.allowReversePortrait },
            switchThresholdProvider = { container.settings.value.gravitySwitchThresholdDeg },
            settlementConfigProvider = {
                val s = container.settings.value
                dev.rotateyes.core.motion.SettlementConfig(
                    stillnessWindowMs = s.debounceMs,
                    settleTrigger3DDeg = s.postureShiftTriggerDeg,
                    peakExcursionTriggerDeg = s.postureShiftTriggerDeg + 7f
                )
            },
            onMotionEvent = { motionEvent -> container.stateMachine.onMotionEvent(motionEvent) }
        )
        gravityMonitor = gMon
        container.stateMachine.onAnchorAcknowledged = { gMon.acknowledgeAnchor() }
        gMon.start()

        val sMon = ScreenStateMonitor(
            context = this,
            onScreenOff = {
                gravityMonitor?.stop()
                container.stateMachine.onScreenOff()
            },
            onScreenUnlocked = {
                gravityMonitor?.start()
                container.stateMachine.onScreenUnlocked(gravityMonitor?.latestProposedOrientation)
            }
        )
        screenStateMonitor = sMon
        sMon.start()

        // Keep persistent notification reflecting live state and last decision
        serviceScope.launch {
            container.stateMachine.state.collect { state ->
                val detail = container.stateMachine.lastReport.value?.decisionSummary
                    ?: state.labelZh
                nm.notify(NOTIF_ID_SERVICE, buildServiceNotification(state, detail))
                requestTileRefresh()
            }
        }
        serviceScope.launch {
            container.stateMachine.lastReport.collect { report ->
                if (report != null && startedForeground) {
                    nm.notify(
                        NOTIF_ID_SERVICE,
                        buildServiceNotification(container.stateMachine.state.value, report.decisionSummary)
                    )
                }
            }
        }
        requestTileRefresh()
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
        container.stateMachine.onAnchorAcknowledged = null
        gravityMonitor?.stop()
        gravityMonitor = null
        screenStateMonitor?.stop()
        screenStateMonitor = null
        container.cameraAvailabilityTracker.stop()
    }

    private fun buildServiceNotification(state: ServiceState, detail: String): Notification {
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

        val currentLabel = container.stateMachine.currentOrientation.value.shortLabel
        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_tile_rotateyes)
            .setContentTitle("Rotateyes · $currentLabel · ${state.labelZh}")
            .setContentText(detail)
            .setOngoing(true)
            .setSilent(true)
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
        val serviceChannel = NotificationChannel(
            CHANNEL_SERVICE,
            getString(R.string.notif_channel_service_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_service_desc)
            setShowBadge(false)
        }
        val alertChannel = NotificationChannel(
            CHANNEL_ALERT,
            getString(R.string.notif_channel_alert_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = getString(R.string.notif_channel_alert_desc)
        }
        nm.createNotificationChannel(serviceChannel)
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

        private const val CHANNEL_SERVICE = "rotateyes_service"
        private const val CHANNEL_ALERT = "rotateyes_alert"
        private const val NOTIF_ID_SERVICE = 1001
        private const val NOTIF_ID_RECOVERY = 1002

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
