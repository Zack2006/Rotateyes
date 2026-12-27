// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.app

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.hardware.Sensor
import android.hardware.display.DisplayManager
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.LruCache
import android.view.Display
import android.widget.Toast
import androidx.compose.ui.graphics.ImageBitmap
import androidx.core.content.ContextCompat
import dev.rotateyes.camera.CameraAvailabilityTracker
import dev.rotateyes.camera.OneShotCameraCapture
import dev.rotateyes.core.display.DeviceFormFactorDetector
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.display.FaceServiceMode
import dev.rotateyes.core.display.ForegroundWindow
import dev.rotateyes.core.display.ForegroundRuleSession
import dev.rotateyes.core.display.LauncherGuardPolicy
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.display.needsRulePanelSample
import dev.rotateyes.core.fsm.FixedOrientationGuard
import dev.rotateyes.core.fsm.PreconditionChecker
import dev.rotateyes.core.fsm.RotationStateMachine
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.EffectivePowerSaveState
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.PowerSavePolicyResolver
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.core.recovery.AutoRecoveryPolicy
import dev.rotateyes.core.recovery.ForegroundStartGate
import dev.rotateyes.core.recovery.RecoveryAction
import dev.rotateyes.core.recovery.RecoverySession
import dev.rotateyes.data.DesiredServiceSetting
import dev.rotateyes.data.SettingsRepository
import dev.rotateyes.rotation.DisplayGeometryReader
import dev.rotateyes.rotation.FixedRotationCheck
import dev.rotateyes.rotation.OverlayRotationController
import dev.rotateyes.rotation.RotationController
import dev.rotateyes.rotation.RuleStatus
import dev.rotateyes.rotation.RuleTrace
import dev.rotateyes.rotation.SystemRotationSnapshot
import dev.rotateyes.rotation.SystemSettingsRotationController
import dev.rotateyes.sensor.ScreenStateMonitor
import dev.rotateyes.service.ForegroundTrampolineActivity
import dev.rotateyes.service.LauncherGuardAccessibilityService
import dev.rotateyes.service.SmartRotateService
import dev.rotateyes.ui.RuleApp
import dev.rotateyes.vision.OrientationProbePipeline
import dev.rotateyes.vision.impl.LiteRtAnatomyVerifier
import dev.rotateyes.vision.impl.NcnnYuNetDetector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

class RotateyesApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        SmartRotateService.ensureNotificationChannels(this)
        container = AppContainer(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::container.isInitialized) {
            container.onTrimMemory(level)
        }
    }
}

/**
 * Lightweight manual DI container shared between MainActivity, DebugScreen, AppRulesScreen,
 * TileService, LauncherGuardAccessibilityService, and SmartRotateService.
 *
 * Also hosts:
 * - Zero-permission hardware form-factor detection ([currentDeviceFormFactor]) so standard slab
 *   phones automatically hide redundant inner/outer foldable controls;
 * - Non-destructive system Battery Saver runtime overlay ([effectivePowerSaveState]) so persisted
 *   user settings are never mutated or corrupted across reboots or deep power-saving kills;
 * - Zero-camera standalone per-app rule engine (with independent panel rules and semantic
 *   landscape-natural orientation mapping) that works even when the AI service is OFF.
 */
class AppContainer(private val appContext: Context) {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val keyguardManager = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

    val settingsRepository = SettingsRepository(appContext)
    private val currentSettings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = currentSettings.asStateFlow()
    private val _systemPowerSaveMode = MutableStateFlow(
        runCatching { powerManager.isPowerSaveMode }.getOrDefault(false)
    )
    private val currentEffectivePowerSaveState = MutableStateFlow(
        PowerSavePolicyResolver.resolve(currentSettings.value, _systemPowerSaveMode.value)
    )
    val effectivePowerSaveState: StateFlow<EffectivePowerSaveState> = currentEffectivePowerSaveState.asStateFlow()
    private val currentEffectiveSettings = MutableStateFlow(currentEffectivePowerSaveState.value.effectiveSettings)
    val effectiveSettings: StateFlow<AppSettings> = currentEffectiveSettings.asStateFlow()
    private val settingsLoaded = CompletableDeferred<Unit>()
    val hasLoadedSettings: Boolean get() = settingsLoaded.isCompleted

    // A tile can cold-start the process. Do not test permissions against default preferences.
    suspend fun awaitSettings(): AppSettings? = withTimeoutOrNull(2_000L) {
        settingsLoaded.await()
        settings.value
    }

    /** Called from jobs cancelled on activity pause or accessibility disconnection. */
    internal suspend fun awaitInitialSettings(): AppSettings {
        settingsLoaded.await()
        return settings.value
    }

    val displayGeometryReader = DisplayGeometryReader(appContext)
    val cameraAvailabilityTracker = CameraAvailabilityTracker(appContext)
    val oneShotCameraCapture = OneShotCameraCapture(appContext)
    val faceDetector = NcnnYuNetDetector(appContext)
    val anatomyVerifier = LiteRtAnatomyVerifier(appContext)
    val probePipeline = OrientationProbePipeline(
        cameraCapture = oneShotCameraCapture,
        cameraTracker = cameraAvailabilityTracker,
        detector = faceDetector,
        anatomyVerifier = anatomyVerifier,
        canRunDiagnostic = { powerManager.isInteractive && !keyguardManager.isKeyguardLocked },
        canProbeDisplay = { liveGeo ->
            foreground.allowsAutomaticCapture(effectiveSettings.value, liveGeo.foldProfile) { mode ->
                powerManager.isInteractive && !keyguardManager.isKeyguardLocked &&
                    hasRotationPermission(mode, liveGeo)
            }
        }
    )

    val systemSettingsController = SystemSettingsRotationController(
        context = appContext,
        // A fold or keyguard can precede the display/broadcast callbacks.
        verificationDisplay = {
            if (powerManager.isInteractive && !keyguardManager.isKeyguardLocked) {
                displayGeometryReader.readLive()?.takeUnless(::changedPanel)?.currentOrientation
            } else null
        },
        displayOrientationProvider = { currentDisplayOrientation() }
    )
    val overlayController = OverlayRotationController(
        context = appContext,
        displayGeometryReader = displayGeometryReader,
        systemSettingsFallback = systemSettingsController
    )

    private var activeController: RotationController? = null
    private var standaloneController: RotationController? = null
    private var diagnosticController: RotationController? = null

    @Volatile private var foreground = ForegroundWindow()
    private val lastForegroundPackage get() = foreground.pkg
    private val lastForegroundCategory get() = foreground.category
    @Volatile private var controllerDisplay = displayGeometryReader.read()
    private val controllerProfile get() = controllerDisplay.foldProfile

    private fun changedPanel(geometry: DisplayGeometry): Boolean =
        geometry.foldProfile != controllerProfile ||
            geometry.isNaturalLandscape != controllerDisplay.isNaturalLandscape ||
            kotlin.math.abs(geometry.naturalWidthPx - controllerDisplay.naturalWidthPx) > 150 ||
            kotlin.math.abs(geometry.naturalHeightPx - controllerDisplay.naturalHeightPx) > 150

    @Volatile
    private var hasObservedFoldTransition: Boolean = false

    private val hasHardwareHingeFeature: Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        runCatching {
            appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE)
        }.getOrDefault(false)
    } else {
        false
    }

    private val hasHardwareHingeSensor: Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        runCatching {
            val sm = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            sm?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) != null
        }.getOrDefault(false)
    } else {
        false
    }

    private val standaloneFixed = MutableStateFlow(false)
    private val standaloneSystemControl = MutableStateFlow(false)
    private val standaloneGravity = MutableStateFlow(false)

    /** One binding for the main-thread service lifecycle. Clear before releasing any listeners. */
    internal class MonitoringSession(
        val onResume: (knownAwakeUnlocked: Boolean) -> Unit,
        val checkScreen: () -> Boolean,
        val onPanelChange: (DisplayGeometry, ForegroundWindow) -> Unit,
        val onAppSwitched: () -> Unit = {},
        val shutdown: () -> Unit
    )

    internal var monitoringSession: MonitoringSession? = null

    internal fun stopUnusedFaceService() {
        if (wantsFaceService()) return
        cancelPendingAutoRecovery()
        // A command in transit must still perform Android's foreground handshake.
        // onStartCommand consults the latest effective state before enabling the camera.
        monitoringSession?.shutdown?.invoke()
    }

    data class PowerEfficiencySnapshot(
        val sensorTier: dev.rotateyes.sensor.SensorPowerTier,
        val l1CruisePercent: Int,
        val l1WakeCount: Int,
        val a11yMode: dev.rotateyes.service.A11yPowerMode,
        val sessionCameraOpens: Int,
        val sessionDarkBursts: Int,
        val modelsResident: Boolean
    )

    @Volatile
    var liveSensorDiagnosticProvider: (() -> String)? = null

    @Volatile
    var liveSensorPowerProvider: (() -> dev.rotateyes.sensor.SensorPowerSnapshot?)? = null

    fun currentSensorDiagnosticSummary(): String =
        liveSensorDiagnosticProvider?.invoke() ?: "服务未启动"

    fun currentPowerEfficiencySnapshot(): PowerEfficiencySnapshot {
        val sensorSnap = liveSensorPowerProvider?.invoke()
        return PowerEfficiencySnapshot(
            sensorTier = sensorSnap?.tier ?: dev.rotateyes.sensor.SensorPowerTier.OFF,
            l1CruisePercent = sensorSnap?.l1CruisePercent ?: 0,
            l1WakeCount = sensorSnap?.l1WakeCount ?: 0,
            a11yMode = LauncherGuardAccessibilityService.powerMode.value,
            sessionCameraOpens = stateMachine.sessionCameraOpens,
            sessionDarkBursts = stateMachine.sessionDarkBursts,
            modelsResident = faceDetector.isInitialized() || anatomyVerifier.isInitialized()
        )
    }

    /**
     * Belt-and-suspenders anti-freeze self-heal: whenever the screen is awake & unlocked, verifies
     * that an active SmartRotateService is not stuck in PAUSED_SCREEN_OFF, has live (non-stale)
     * sensor listeners registered, and has no stalled probe or stale camera-busy flag.
     */
    fun ensureInteractiveResumeIfNeeded() {
        // The service checks interactive and keyguard state immediately before resuming.
        monitoringSession?.onResume?.invoke(false)
    }

    val stateMachine = RotationStateMachine(
        scope = appScope,
        probeExecutor = probePipeline,
        rotationApplier = object : dev.rotateyes.core.fsm.RotationApplier {
            override fun applyOrientation(orientation: ScreenOrientation) {
                if (activeController != overlayController) {
                    overlayController.withdrawOverlayIfAttached()
                }
                activeController?.applyOrientation(orientation)
            }

            override fun needsReassert(desiredOrientation: ScreenOrientation): Boolean {
                return activeController?.needsReassert(desiredOrientation) ?: false
            }

            override fun reapplyOrientation(actualCurrent: ScreenOrientation, desired: ScreenOrientation) {
                if (activeController != overlayController) {
                    overlayController.withdrawOverlayIfAttached()
                }
                activeController?.reapplyOrientation(actualCurrent, desired)
            }

            override fun suspendForLauncher(
                lockNatural: Boolean,
                coherentOrientation: ScreenOrientation?
            ) {
                if (activeController != overlayController) {
                    overlayController.withdrawOverlayIfAttached()
                }
                activeController?.suspendForLauncher(lockNatural, coherentOrientation)
            }

            override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                if (activeController != overlayController) {
                    overlayController.withdrawOverlayIfAttached()
                }
                activeController?.enableGravityAlignedPassThrough(alignedOrientation)
            }

            override fun applyForceFixedOrientation(orientation: ScreenOrientation) {
                applyFixedRule(orientation)
            }

            override fun applyForceFaceOrientation(orientation: ScreenOrientation) {
                overlayController.applyForceFixedOrientation(orientation)
            }

            override fun needsForceFaceReassert(desiredOrientation: ScreenOrientation): Boolean =
                overlayController.needsForceFixedReassert(desiredOrientation)

            override fun reapplyForceFaceOrientation(
                actualCurrent: ScreenOrientation,
                desired: ScreenOrientation
            ) {
                overlayController.applyForceFixedOrientation(desired)
            }

            override fun needsForceFixedReassert(orientation: ScreenOrientation) =
                checkFixedRule(orientation)

            override fun reassertForceFixedOrientation(orientation: ScreenOrientation) {
                overlayController.applyForceFixedOrientation(orientation)
            }

            override fun forceSystemAutoRotate() {
                applyGravitySensorRule()
            }

            override fun forceSystemControl() {
                applySystemControlRule()
            }

            override fun needsForceSystemControlReassert(): Boolean =
                overlayController.needsForceSystemControlReassert()

            override fun withdrawForcedOverlay() {
                overlayController.withdrawOverlayIfAttached()
            }

            override fun yieldToSystem() {
                if (activeController != overlayController) {
                    overlayController.withdrawOverlayIfAttached()
                }
                activeController?.yieldToSystem()
            }
        },
        preconditions = object : PreconditionChecker {
            override fun canUseFaceRule() = foreground.confirmed && hasCameraPermission() &&
                hasRotationPermission(FaceServiceMode.RULES)
            override fun hasWindowObserver() = LauncherGuardAccessibilityService.isRunning.value
            override fun hasCameraPermission() =
                appContext.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            override fun isScreenInteractive(): Boolean = powerManager.isInteractive
            override fun isKeyguardLocked(): Boolean = keyguardManager.isKeyguardLocked
            override fun canEnableSystemAutoRotate(): Boolean = systemSettingsController.hasPermission()
            override fun isFrontCameraAvailable(): Boolean =
                cameraAvailabilityTracker.isFrontCameraAvailable(settings.value)
            override suspend fun awaitOwnCameraHandoff() =
                cameraAvailabilityTracker.awaitOwnHandoff(settings.value)
        },
        displayOrientationProvider = { currentDisplayOrientation() }
    )

    private val desiredService = DesiredServiceSetting(appScope, settingsRepository::setServiceDesiredEnabled) {
        Toast.makeText(appContext, "已应用本次开关操作，但未能保存。请检查存储空间。", Toast.LENGTH_LONG).show()
    }
    private val recovery = RecoverySession()
    private var trampolineVerifyJob: Job? = null
    private var unlockRecoveryMonitor: ScreenStateMonitor? = null
    private var pendingRecoveryTapCheck = false
    private var recoveryNoticeUnavailableCycleAtMs: Long = -1L
    private var recoveryNoticePostedCycleAtMs: Long = -1L
    internal val foregroundStart = ForegroundStartGate(SystemClock::elapsedRealtime)

    @Volatile
    var lastFgsError: String? = null
        private set

    internal fun onRecoveryNoticeTapped() {
        // Android auto-cancels the notification before the activity can dispatch.
        // Preserve the attempt cooldown but allow a new notice if the tap is interrupted.
        recovery.clearNotice()
        recoveryNoticeUnavailableCycleAtMs = -1L
        recoveryNoticePostedCycleAtMs = -1L
        if (!hasLoadedSettings) {
            pendingRecoveryTapCheck = true
            return
        }
        if (needsAutoRecoveryFastCheck() && (!powerManager.isInteractive || keyguardManager.isKeyguardLocked)) {
            // noHistory activities can disappear before onResume when the screen turns off.
            watchForRecoveryUnlock()
        }
    }

    internal fun onRecoveryTapInterrupted() {
        if (!hasLoadedSettings) {
            pendingRecoveryTapCheck = true
            return
        }
        if (!isServiceActive() && wantsFaceService() && hasPermissionsToStartService() &&
            (!powerManager.isInteractive || keyguardManager.isKeyguardLocked)
        ) {
            watchForRecoveryUnlock()
        }
    }

    internal fun markTrampolineEntered() {
        trampolineVerifyJob?.cancel()
        trampolineVerifyJob = null
    }

    private val diagPrefs by lazy {
        appContext.getSharedPreferences("rotateyes_diag", Context.MODE_PRIVATE)
    }
    private val _recoveryTrace = MutableStateFlow(
        appContext.getSharedPreferences("rotateyes_diag", Context.MODE_PRIVATE)
            .getString(KEY_LAST_RECOVERY_TRACE, "尚无自启恢复记录")
            .orEmpty()
            .ifBlank { "尚无自启恢复记录" }
    )
    val recoveryTrace: StateFlow<String> = _recoveryTrace.asStateFlow()

    private val _ruleTrace = MutableStateFlow(RuleTrace("", RuleStatus.NONE, "尚无规则触发"))
    internal val ruleTrace: StateFlow<RuleTrace> = _ruleTrace.asStateFlow()
    private val ruleSession = ForegroundRuleSession()

    private fun syncRuleSession() {
        ruleSession.enter(lastForegroundPackage, lastForegroundCategory, settings.value, ::currentDisplayGeometry)
    }

    // A control-center change can rewrite AUTO / USER without changing Display.rotation.
    // Observe these two settings while a fixed rule OR a live ForceSystemControl rule owns the screen.
    private fun observeFixedSettings() {
        val resolver = appContext.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                // Do not reattach an overlay to the keyguard on delayed control-center writes.
                if (isServiceActive()) {
                    if (monitoringSession?.checkScreen?.invoke() != true) return
                } else if (standaloneScreen?.refresh() != true) return
                val activeOv = stateMachine.activeForegroundOverride.value
                when {
                    activeOv == EffectiveForegroundOverride.ForceSystemControl ||
                        standaloneSystemControl.value -> applySystemControlRule()
                    activeOv is EffectiveForegroundOverride.ForceFixed ->
                        stateMachine.onDisplayChangeHint()
                    else -> standaloneGuard.checkNow()
                }
            }
        }
        appScope.launch {
            combine(
                stateMachine.activeForegroundOverride,
                standaloneFixed,
                standaloneSystemControl
            ) { active, fixed, sysCtrl ->
                val needSysControl = active == EffectiveForegroundOverride.ForceSystemControl || sysCtrl
                val needFixed = (active is EffectiveForegroundOverride.ForceFixed || fixed) &&
                    systemSettingsController.hasPermission()
                needSysControl || needFixed
            }.distinctUntilChanged().collect { shouldObserve ->
                if (shouldObserve) {
                    runCatching {
                        for (key in listOf(Settings.System.ACCELEROMETER_ROTATION, Settings.System.USER_ROTATION)) {
                            resolver.registerContentObserver(Settings.System.getUriFor(key), false, observer)
                        }
                    }.onFailure { runCatching { resolver.unregisterContentObserver(observer) } }
                } else runCatching { resolver.unregisterContentObserver(observer) }
            }
        }
    }

    private val standaloneGuard = FixedOrientationGuard(appScope)
    private var lastStandaloneOrientation: ScreenOrientation? = null
    private val displays = appContext.getSystemService(DisplayManager::class.java)
    private var standaloneScreen: ScreenStateMonitor? = null
    private var standaloneDisplayRegistered = false
    private var previousCheck: FixedRotationCheck? = null

    private fun registerStandaloneDisplay() {
        if (standaloneDisplayRegistered) return
        if (runCatching { displays?.registerDisplayListener(standaloneDisplay, null) }.isSuccess && displays != null) {
            standaloneDisplayRegistered = true
        }
    }

    private fun unregisterStandaloneDisplay() {
        if (!standaloneDisplayRegistered) return
        standaloneDisplayRegistered = false
        runCatching { displays?.unregisterDisplayListener(standaloneDisplay) }
    }

    // A 90° -> 270° change is still landscape. Configuration callbacks alone can miss it.
    private val standaloneDisplay = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || isServiceActive() || standaloneScreen?.refresh() != true) return
            val geometry = currentDisplayGeometry()
            if (changedPanel(geometry)) onFoldProfileChanged(geometry)
            else if (geometry.currentOrientation != lastStandaloneOrientation) {
                lastStandaloneOrientation = geometry.currentOrientation
                systemSettingsController.onDisplayObserved(geometry.currentOrientation)
                if (standaloneSystemControl.value) {
                    applySystemControlRule(geometry.isNaturalLandscape)
                } else {
                    standaloneGuard.checkNow()
                }
            }
        }
    }

    private fun watchStandaloneDisplay() {
        if (standaloneScreen != null) return
        val monitor = ScreenStateMonitor(
            appContext,
            onScreenOff = {
                unregisterStandaloneDisplay()
                standaloneGuard.clear()
                standaloneFixed.value = false
                standaloneSystemControl.value = false
                standaloneGravity.value = false
                standaloneController?.yieldToSystem()
            },
            onScreenUnlocked = {
                if (!isServiceActive() && standaloneScreen != null) {
                    registerStandaloneDisplay()
                    onDisplayConfigurationChanged()
                }
            }
        )
        standaloneScreen = monitor
        runCatching { monitor.start() }.onFailure {
            // Do not strand a transferred lock, or prevent retry on the next window.
            releaseStandaloneController()
            return
        }
        if (monitor.refresh()) registerStandaloneDisplay()
    }

    private fun stopWatchingStandaloneDisplay() {
        standaloneGuard.clear()
        val monitor = standaloneScreen ?: return
        standaloneScreen = null
        lastStandaloneOrientation = null
        monitor.stop()
        unregisterStandaloneDisplay()
    }

    private fun applyFixedRule(
        target: ScreenOrientation,
        isNaturalLandscape: Boolean = controllerDisplay.isNaturalLandscape
    ) {
        previousCheck = null
        // The fixed backend also owns the system fallback when overlays are unavailable.
        overlayController.applyForceFixedOrientation(target)
        recordRuleTrace(
            RuleStatus.PENDING,
            "$lastForegroundPackage · 已请求固定 ${target.shortLabelForDisplay(isNaturalLandscape)}，等待屏幕反馈"
        )
    }

    private fun applyGravitySensorRule() {
        overlayController.forceSystemAutoRotate()
        val canOverlay = overlayController.hasPermission()
        val canWrite = systemSettingsController.hasPermission()
        when {
            !canOverlay && !canWrite -> recordRuleTrace(
                RuleStatus.MISSING_PERMISSION,
                "$lastForegroundPackage · 依据重力传感器缺少悬浮窗与系统设置权限"
            )
            !canOverlay -> recordRuleTrace(
                RuleStatus.MISSING_PERMISSION,
                "$lastForegroundPackage · 依据重力传感器缺少悬浮窗权限（仅尝试系统自动旋转）"
            )
            else -> recordRuleTrace(
                RuleStatus.GRAVITY,
                "$lastForegroundPackage · 依据重力传感器（悬浮窗四向强控）"
            )
        }
    }

    private fun applySystemControlRule(
        isNaturalLandscape: Boolean = controllerDisplay.isNaturalLandscape
    ) {
        val live = overlayController.applyForceSystemControl()
        if (!overlayController.hasPermission()) {
            recordRuleTrace(
                RuleStatus.MISSING_PERMISSION,
                "$lastForegroundPackage · 依据系统控制中心缺少悬浮窗权限（仅沿用原生）"
            )
            return
        }
        val modeDetail = when (live.accelerometerRotation) {
            1 -> "自动旋转开 · 悬浮窗四向强控"
            0 -> {
                val locked = ScreenOrientation.fromSurfaceRotation(live.userRotation ?: 0)
                "已锁 ${locked.shortLabelForDisplay(isNaturalLandscape)} · 悬浮窗强控"
            }
            else -> "悬浮窗跟随控制中心"
        }
        recordRuleTrace(RuleStatus.SYSTEM, "$lastForegroundPackage · 依据系统控制中心（$modeDetail）")
    }

    private fun checkFixedRule(target: ScreenOrientation): Boolean {
        val geometry = currentDisplayGeometry()
        // A pending verification can race the fold callback. Its lock belongs to the old panel.
        if (changedPanel(geometry)) return false
        val check = FixedRotationCheck(
            lastForegroundPackage, target, geometry, systemSettingsController.readLiveSnapshot(),
            overlayController.hasPermission(),
            overlayController.matchesFixedRequest(geometry.toActivityOrientation(target)),
            overlayController.lastOverlayStatus
        )
        systemSettingsController.onDisplayObserved(geometry.currentOrientation)
        if (check != previousCheck) {
            previousCheck = check
            recordRuleTrace(check.status, check.summary())
        }
        return check.needsRepair
    }

    private fun recordRuleTrace(status: RuleStatus, message: String) {
        val stamp = java.time.LocalTime.now().format(TRACE_TIME_FORMATTER)
        _ruleTrace.value = RuleTrace(lastForegroundPackage, status, "$stamp $message")
    }

    fun recordRecoveryTrace(message: String) {
        val stamp = java.time.LocalTime.now().format(TRACE_TIME_FORMATTER)
        val line = "$stamp $message"
        _recoveryTrace.value = line
        runCatching { diagPrefs.edit().putString(KEY_LAST_RECOVERY_TRACE, line).apply() }
        android.util.Log.i("RotateyesRecovery", line)
    }

    fun notifyForegroundStartResult(id: Long, success: Boolean, error: String? = null) {
        if (!foregroundStart.owns(id)) return
        if (!success && !error.isNullOrBlank()) {
            lastFgsError = error
        } else if (success) {
            lastFgsError = null
        }
        foregroundStart.complete(id, success)
    }

    private fun registerPowerSaveModeReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) {
                    refreshSystemPowerSaveMode(reason = "power_save_broadcast")
                }
            }
        }
        runCatching {
            // ACTION_POWER_SAVE_MODE_CHANGED is an OS-protected system broadcast.
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED
            )
        }
    }

    /**
     * Re-reads live OS Battery Saver state and reconciles runtime effective settings without ever
     * mutating persisted user preferences. Safe to call across reboots, deep-sleep kills, or rapid toggles.
     */
    fun refreshSystemPowerSaveMode(reason: String, allowBackgroundRecovery: Boolean = true): Boolean {
        val live = runCatching { powerManager.isPowerSaveMode }.getOrDefault(_systemPowerSaveMode.value)
        if (live != _systemPowerSaveMode.value) {
            _systemPowerSaveMode.value = live
            recomputeEffectiveState(
                reason = reason,
                forceReapplyForeground = false,
                allowBackgroundRecovery = allowBackgroundRecovery
            )
        }
        return live
    }

    private fun recomputeEffectiveState(
        reason: String,
        forceReapplyForeground: Boolean,
        allowBackgroundRecovery: Boolean
    ) {
        val prev = currentEffectivePowerSaveState.value
        val next = PowerSavePolicyResolver.resolve(currentSettings.value, _systemPowerSaveMode.value)
        currentEffectivePowerSaveState.value = next
        currentEffectiveSettings.value = next.effectiveSettings
        if (!hasLoadedSettings || forceReapplyForeground || prev.effectiveSettings != next.effectiveSettings) {
            stateMachine.updateSettings(
                next.effectiveSettings,
                forceReapplyForeground = forceReapplyForeground,
                restrictToFaceRules = !next.effectiveSettings.serviceDesiredEnabled
            )
        }
        if (hasLoadedSettings) {
            if (!wantsFaceService()) {
                if (isServiceActive() || foregroundStart.inFlight) stopUnusedFaceService()
                else if (prev.effectiveSettings.serviceDesiredEnabled || prev.effectiveSettings.hasFaceRules) {
                    cancelPendingAutoRecovery()
                }
            } else if (allowBackgroundRecovery &&
                !isServiceActive() &&
                ((!prev.effectiveSettings.serviceDesiredEnabled && next.effectiveSettings.serviceDesiredEnabled) ||
                    (prev.isSystemPowerSaveMode && !next.isSystemPowerSaveMode && next.effectiveSettings.serviceDesiredEnabled))
            ) {
                attemptAutoRecovery(reason = reason)
            }
        }
        if (prev.isSystemPowerSaveMode != next.isSystemPowerSaveMode ||
            prev.isPausedByPowerSave != next.isPausedByPowerSave ||
            prev.isDowngradedToEcoByPowerSave != next.isDowngradedToEcoByPowerSave
        ) {
            SmartRotateService.requestTileRefresh(appContext)
        }
    }

    init {
        stateMachine.foregroundRuleProvider = ruleSession::overrideFor
        observeFixedSettings()
        registerPowerSaveModeReceiver()
        appScope.launch {
            settingsRepository.settingsFlow.collect { rawSettings ->
                val desired = desiredService.resolve(rawSettings.serviceDesiredEnabled)
                val newSettings = if (desired == rawSettings.serviceDesiredEnabled) rawSettings
                    else rawSettings.copy(serviceDesiredEnabled = desired)
                val previous = settings.value
                if (hasLoadedSettings && previous == newSettings) return@collect
                currentSettings.value = newSettings
                val engineChanged = previous.outerRotationEngine != newSettings.outerRotationEngine
                if (engineChanged) endDiagnosticSession()
                val active = isServiceActive()
                if (previous.statusNotificationEnabled != newSettings.statusNotificationEnabled) {
                    recoveryNoticeUnavailableCycleAtMs = -1L
                    recoveryNoticePostedCycleAtMs = -1L
                }
                if (!newSettings.statusNotificationEnabled && (!hasLoadedSettings || previous.statusNotificationEnabled)) {
                    recovery.clearNotice()
                    if (!active) SmartRotateService.cancelVisibleStatusNotifications(appContext)
                }
                val pkg = lastForegroundPackage
                val standaloneGeometry = if (!active && pkg.isNotEmpty()) currentDisplayGeometry() else null
                val panelChanged = standaloneGeometry != null && changedPanel(standaloneGeometry)
                if (panelChanged) onFoldProfileChanged(standaloneGeometry, resumeStandalone = false)
                val foregroundChanged = pkg.isNotEmpty() &&
                    previous.perAppRules[pkg]?.ruleFor(controllerProfile) !=
                    newSettings.perAppRules[pkg]?.ruleFor(controllerProfile)
                if (foregroundChanged) {
                    endDiagnosticSession()
                    syncRuleSession()
                    recordCurrentRule()
                }
                if (active) syncActiveRotationController(newSettings.outerRotationEngine)
                recomputeEffectiveState(
                    reason = "settings_updated",
                    forceReapplyForeground = engineChanged || foregroundChanged,
                    allowBackgroundRecovery = false
                )
                // DataStore can be the first callback to see a panel swap. Reapply that panel's
                // rule here even when neither preference changed, before the display event arrives.
                if (standaloneGeometry != null && (panelChanged || engineChanged || foregroundChanged)) {
                    applyStandaloneRuleForCurrentApp(lastForegroundPackage, lastForegroundCategory, standaloneGeometry)
                }
                settingsLoaded.complete(Unit)
                if (pendingRecoveryTapCheck) {
                    pendingRecoveryTapCheck = false
                    if (!isServiceActive() && wantsFaceService() && hasPermissionsToStartService() &&
                        (!powerManager.isInteractive || keyguardManager.isKeyguardLocked)
                    ) {
                        watchForRecoveryUnlock()
                    }
                }
            }
        }
    }

    /**
     * Classifies this device as [DeviceFormFactor.FOLDABLE], [DeviceFormFactor.TABLET], or
     * [DeviceFormFactor.SLAB_PHONE] from OS hinge feature/sensor hardware + live display geometry.
     */
    fun currentDeviceFormFactor(geometry: DisplayGeometry = currentDisplayGeometry()): DeviceFormFactor {
        // Reading UI state must not consume the controller's next fold transition.
        return DeviceFormFactorDetector.classify(
            hasHingeFeature = hasHardwareHingeFeature,
            hasHingeSensor = hasHardwareHingeSensor,
            hasObservedFoldTransition = hasObservedFoldTransition || geometry.foldProfile != controllerProfile,
            currentGeometry = geometry
        )
    }

    // DataStore serializes the read/modify/write. Its collector above is the sole publisher.
    // Replaying a copy of settings.value after an edit could erase a concurrent package change.
    fun savePerAppRuleAndApply(
        packageName: String,
        rules: AppScreenRules,
        onCommitted: (() -> Unit)? = null
    ) = saveSetting(onCommitted) { setPerAppRule(packageName, rules) }

    fun clearAllPerAppRulesAndApply(onCommitted: (() -> Unit)? = null) =
        saveSetting(onCommitted) { clearAllPerAppRules() }

    fun saveSetting(onCommitted: (() -> Unit)? = null, edit: suspend SettingsRepository.() -> Unit) {
        appScope.launch {
            try {
                settingsRepository.edit()
            } catch (_: IOException) {
                Toast.makeText(appContext, "设置保存失败，请检查存储空间后重试", Toast.LENGTH_LONG).show()
                return@launch
            }
            onCommitted?.invoke()
        }
    }

    /**
     * Persists whether the user wants Smart Rotation enabled across reboots and OEM deep
     * power-saving process kills. Updates in-memory state immediately so rapid tile/UI reads
     * never observe a stale pre-edit value before DataStore flushes.
     */
    fun setServiceDesiredEnabled(enabled: Boolean) {
        desiredService.request(enabled)
        if (currentSettings.value.serviceDesiredEnabled != enabled) {
            endDiagnosticSession()
            currentSettings.value = currentSettings.value.copy(serviceDesiredEnabled = enabled)
            // Update the camera gate synchronously through the Battery Saver resolver.
            recomputeEffectiveState(
                reason = "user_toggle",
                forceReapplyForeground = false,
                allowBackgroundRecovery = false
            )
        } else if (!enabled) {
            stopUnusedFaceService()
        }
    }

    fun isServiceActive(): Boolean {
        val st = stateMachine.state.value
        return st != ServiceState.STOPPED && st != ServiceState.DEGRADED
    }

    private fun hasRotationPermission(mode: FaceServiceMode, live: DisplayGeometry? = null): Boolean =
        mode.canControl(
            global = {
                if (settings.value.outerRotationEngine == OuterRotationEngine.SYSTEM_COHERENT ||
                    (live ?: currentDisplayGeometry()).isLargeScreen
                ) systemSettingsController.hasPermission() else overlayController.hasPermission()
            },
            overlay = { overlayController.hasPermission() },
            write = { systemSettingsController.hasPermission() }
        )

    internal fun hasPermissionsToStartService(
        mode: FaceServiceMode = FaceServiceMode.forSettings(effectiveSettings.value)
    ): Boolean = appContext.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
        hasRotationPermission(mode)

    fun needsAutoRecoveryFastCheck(): Boolean =
        hasLoadedSettings && !isServiceActive() && !foregroundStart.inFlight && wantsFaceService()

    fun wantsFaceService(): Boolean = FaceServiceMode.forSettings(effectiveSettings.value)
        .needsService(LauncherGuardAccessibilityService.isRunning.value)

    fun onServiceStartedForeground() {
        cancelPendingAutoRecovery()
        recordCurrentRule()
    }

    private fun cancelPendingAutoRecovery() {
        trampolineVerifyJob?.cancel()
        trampolineVerifyJob = null
        pendingRecoveryTapCheck = false
        recoveryNoticeUnavailableCycleAtMs = -1L
        recoveryNoticePostedCycleAtMs = -1L
        recovery.reset()
        stopUnlockRecoveryWatch()
        SmartRotateService.cancelRecoveryNotification(appContext)
    }

    internal fun retryAfterInterruptedLaunch() {
        if (!needsAutoRecoveryFastCheck()) return
        cancelPendingAutoRecovery()
        attemptAutoRecovery(reason = "trampoline_locked")
    }

    internal fun postRecoveryNotificationOnce(): Boolean {
        if (trampolineVerifyJob?.isActive == true || !settings.value.statusNotificationEnabled ||
            !needsAutoRecoveryFastCheck()
        ) return false
        val attemptAtMs = recovery.lastAttemptAtMs
        if (attemptAtMs > 0L && recoveryNoticeUnavailableCycleAtMs == attemptAtMs) {
            return false
        }
        if (!powerManager.isInteractive || keyguardManager.isKeyguardLocked) {
            // A lock can also interrupt promotion after dispatch.
            watchForRecoveryUnlock()
            return false
        }
        val posted = recovery.postNoticeOnce {
            runCatching { SmartRotateService.postRecoveryNotification(appContext) }.getOrDefault(false).also { ok ->
                if (ok) SmartRotateService.requestTileRefresh(appContext)
            }
        }
        if (attemptAtMs > 0L) {
            if (posted) {
                recoveryNoticeUnavailableCycleAtMs = -1L
                recoveryNoticePostedCycleAtMs = attemptAtMs
            } else {
                recoveryNoticeUnavailableCycleAtMs = attemptAtMs
            }
        }
        return posted
    }

    /**
     * Multi-path recovery invoked after BOOT_COMPLETED, MY_PACKAGE_REPLACED, AccessibilityService
     * reconnect (e.g. after exiting HyperOS deep power saving), Battery Saver exit, or unlock.
     */
    fun attemptAutoRecovery(reason: String): Boolean {
        // Skip repeated Binder IPC on every Accessibility window switch while inside the active
        // recovery cooldown when notification posting is off, already posted, or unavailable.
        val lastAttemptAtMs = recovery.lastAttemptAtMs
        if (reason == "accessibility_window" && lastAttemptAtMs > 0L) {
            val hasAccessibilityNow = LauncherGuardAccessibilityService.activeService() != null
            val gainedPrivilege = hasAccessibilityNow && !recovery.usedAccessibility
            val inCooldown = (SystemClock.elapsedRealtime() - lastAttemptAtMs) <
                AutoRecoveryPolicy.DEFAULT_TRAMPOLINE_COOLDOWN_MS && !gainedPrivilege
            if (inCooldown &&
                (!settings.value.statusNotificationEnabled ||
                    recoveryNoticeUnavailableCycleAtMs == lastAttemptAtMs ||
                    recoveryNoticePostedCycleAtMs == lastAttemptAtMs)
            ) {
                return false
            }
        }
        // This caller owns recovery. Saver exit must not recursively launch another attempt.
        refreshSystemPowerSaveMode(reason, allowBackgroundRecovery = false)
        if (!needsAutoRecoveryFastCheck()) return false
        val nowMs = SystemClock.elapsedRealtime()
        val liveAccessibility = LauncherGuardAccessibilityService.activeService()
        val hasAccessibility = liveAccessibility != null
        val action = AutoRecoveryPolicy.decide(
            isServiceActive = isServiceActive(),
            serviceDesiredEnabled = wantsFaceService(),
            hasRequiredPermissions = hasPermissionsToStartService(),
            isScreenInteractive = powerManager.isInteractive,
            isKeyguardLocked = keyguardManager.isKeyguardLocked,
            hasAccessibilityPrivilege = hasAccessibility,
            lastAttemptUsedAccessibility = recovery.usedAccessibility,
            nowMs = nowMs,
            lastTrampolineAttemptAtMs = recovery.lastAttemptAtMs
        )
        if (action == RecoveryAction.NOOP) return false

        when (action) {
            RecoveryAction.NOOP -> return false
            RecoveryAction.WAIT_FOR_UNLOCK -> {
                // Do not spam a "service paused" notification on the lockscreen before unlock
                // auto-recovery gets its chance to restore silently.
                recordRecoveryTrace("$reason → 屏幕未解锁，等待解锁后自动拉起")
                watchForRecoveryUnlock()
                return false
            }
            RecoveryAction.LAUNCH_SILENT_TRAMPOLINE -> {
                trampolineVerifyJob?.cancel()
                trampolineVerifyJob = null
                recoveryNoticeUnavailableCycleAtMs = -1L
                recoveryNoticePostedCycleAtMs = -1L
                recovery.begin(nowMs, hasAccessibility)
                stopUnlockRecoveryWatch()
                val launchContext: Context = liveAccessibility ?: appContext
                val channelTag = if (hasAccessibility) "无障碍通道" else "常规通道"
                recordRecoveryTrace("$reason → 尝试经$channelTag 弹出无感跳板")
                val launched = runCatching {
                    launchContext.startActivity(ForegroundTrampolineActivity.createAutoRecoveryIntent(launchContext))
                    true
                }.getOrDefault(false)
                if (!launched) {
                    val notice = if (postRecoveryNotificationOnce()) "，已发送一键恢复通知" else ""
                    recordRecoveryTrace("$reason → 后台跳板抛出异常$notice")
                    return false
                }
                // OEM ROMs (e.g. HyperOS without "后台弹出界面") can silently drop background
                // startActivity without throwing. Verify after 2.5s if the trampoline never resumed.
                trampolineVerifyJob = appScope.launch {
                    delay(TRAMPOLINE_VERIFY_DELAY_MS)
                    trampolineVerifyJob = null
                    if (needsAutoRecoveryFastCheck()) {
                        if (!powerManager.isInteractive || keyguardManager.isKeyguardLocked) {
                            retryAfterInterruptedLaunch()
                            return@launch
                        }
                        val popupAllowed = dev.rotateyes.service.OemBackgroundStartHelper
                            .isHyperOsBackgroundPopupAllowed(appContext)
                        val hint = if (popupAllowed == false) {
                            "澎湃 OS 拦截了后台跳板（未开启「后台弹出界面」）"
                        } else if (!lastFgsError.isNullOrBlank()) {
                            "核心服务启动失败（$lastFgsError）"
                        } else {
                            "系统拦截或延迟了后台跳板，请检查「后台弹出界面」与通知"
                        }
                        recordRecoveryTrace("$reason → $hint")
                        postRecoveryNotificationOnce()
                    }
                }
                return true
            }
            RecoveryAction.POST_RECOVERY_NOTIFICATION -> {
                postRecoveryNotificationOnce()
                return false
            }
        }
    }

    internal fun watchForRecoveryUnlock() {
        if (unlockRecoveryMonitor != null) return
        val monitor = ScreenStateMonitor(
            appContext,
            onScreenOff = {},
            onScreenUnlocked = {
                stopUnlockRecoveryWatch()
                attemptAutoRecovery(reason = "screen_unlocked")
            }
        )
        unlockRecoveryMonitor = monitor
        runCatching { monitor.start(initiallyUnlocked = false) }
            .onFailure { stopUnlockRecoveryWatch() }
    }

    private fun stopUnlockRecoveryWatch() {
        val monitor = unlockRecoveryMonitor ?: return
        unlockRecoveryMonitor = null
        monitor.stop()
    }

    companion object {
        private const val TRAMPOLINE_VERIFY_DELAY_MS = 2_500L
        private const val KEY_LAST_RECOVERY_TRACE = "last_recovery_trace"
        private val TRACE_TIME_FORMATTER: java.time.format.DateTimeFormatter =
            java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss", java.util.Locale.US)
    }

    private fun getControllerForEngine(engine: OuterRotationEngine): RotationController = when (engine) {
        OuterRotationEngine.SYSTEM_COHERENT -> systemSettingsController
        OuterRotationEngine.OVERLAY_APP_ONLY -> overlayController
    }

    fun currentActiveBackendLabel(): String {
        val activeOv = stateMachine.activeForegroundOverride.value
        val fixed = activeOv is EffectiveForegroundOverride.ForceFixed || standaloneGuard.isWatching
        val gravity = activeOv == EffectiveForegroundOverride.ForceSystemAutoRotate || standaloneGravity.value
        val system = activeOv == EffectiveForegroundOverride.ForceSystemControl || standaloneSystemControl.value
        if (!fixed && !gravity && !system && !stateMachine.isExplicitFaceRuleActive) {
            // A global status update does not need both per-app AppOps checks.
            val controller = activeController ?: standaloneController
                ?: getControllerForEngine(settings.value.outerRotationEngine)
            return controller.activeBackendLabel()
        }
        val canOverlay = overlayController.hasPermission()
        if (system && !fixed && !gravity) {
            return if (canOverlay) "应用规则(依据系统控制中心) · 悬浮窗强控"
                else "应用规则(依据系统控制中心) · 仅原生（缺悬浮窗）"
        }
        val canWrite = systemSettingsController.hasPermission()
        return when {
            fixed -> when {
                !canOverlay -> if (canWrite) "系统方向锁" else "缺少方向控制权限"
                canWrite -> "应用固定方向 · 悬浮窗与系统方向锁"
                else -> "应用固定方向 · 悬浮窗强控"
            }
            gravity -> when {
                canOverlay && canWrite -> "应用规则(依据重力传感器) · 悬浮窗四向与系统强控"
                canOverlay -> "应用规则(依据重力传感器) · 悬浮窗四向强控"
                canWrite -> "应用规则(依据重力传感器) · 仅系统自动旋转（缺悬浮窗）"
                else -> "缺少方向控制权限"
            }
            else -> when {
                canOverlay && canWrite -> "应用规则(依据 Rotateyes) · 悬浮窗与系统方向锁"
                canOverlay -> "应用规则(依据 Rotateyes) · 悬浮窗强控"
                canWrite -> "应用规则(依据 Rotateyes) · 系统方向锁（缺悬浮窗）"
                else -> "缺少方向控制权限"
            }
        }
    }

    fun attachRotationController(initial: DisplayGeometry) {
        if (changedPanel(initial)) onFoldProfileChanged(initial, resumeStandalone = false)
        endDiagnosticSession()
        // A running per-app controller and the service share one system snapshot.
        // Restoring the snapshot between owners can flash the exact opposite direction.
        releaseStandaloneController(
            transfer = standaloneController != null && powerManager.isInteractive && !keyguardManager.isKeyguardLocked
        )
        val desired = getControllerForEngine(settings.value.outerRotationEngine)
        if (activeController != desired) {
            activeController?.release()
            activeController = desired
        }
        desired.attach(initial.currentOrientation)
    }

    fun onFoldProfileChanged(geometry: DisplayGeometry, resumeStandalone: Boolean = true) {
        if (!changedPanel(geometry)) return
        val newProfile = geometry.foldProfile
        controllerDisplay = geometry
        ruleSession.enter(lastForegroundPackage, lastForegroundCategory, settings.value) { geometry }
        standaloneGuard.clear()
        hasObservedFoldTransition = true
        recordCurrentRule()
        overlayController.withdrawOverlayIfAttached()
        activeController?.onFoldProfileChanged(newProfile)
        standaloneController?.onFoldProfileChanged(newProfile)
        diagnosticController?.onFoldProfileChanged(newProfile)
        if (resumeStandalone && !isServiceActive() && lastForegroundPackage.isNotEmpty()) {
            applyStandaloneRuleForCurrentApp(lastForegroundPackage, lastForegroundCategory, geometry)
        }
    }

    /**
     * Lightweight display-config hook called by [dev.rotateyes.service.LauncherGuardAccessibilityService]
     * so folding/unfolding re-evaluates the current application on the new screen
     * even when the AI face-rotation service is OFF (standalone tool mode).
     */
    fun onDisplayConfigurationChanged() {
        // SmartRotateService owns both controller and FSM handoff while active.
        if (isServiceActive()) return
        val geo = currentDisplayGeometry()
        if (changedPanel(geo)) {
            onFoldProfileChanged(geo)
        } else if (lastForegroundPackage.isNotEmpty()) {
            applyStandaloneRuleForCurrentApp(lastForegroundPackage, lastForegroundCategory, geo)
        }
    }

    fun releaseRotationController() {
        val geometry = currentDisplayGeometry()
        if (changedPanel(geometry)) onFoldProfileChanged(geometry, resumeStandalone = false)
        endDiagnosticSession()
        val saved = settings.value.perAppRules[lastForegroundPackage]?.ruleFor(controllerProfile)
        if ((saved?.isFixedDirection() == true ||
                saved == AppRotationRule.SYSTEM_AUTO_ROTATE ||
                saved == AppRotationRule.SYSTEM_NATIVE ||
                ruleSession.overrideFor(lastForegroundPackage) != null) &&
            powerManager.isInteractive && !keyguardManager.isKeyguardLocked
        ) {
            standaloneController = overlayController
        } else {
            overlayController.withdrawOverlayIfAttached()
            activeController?.release()
        }
        activeController = null
        if (lastForegroundPackage.isNotEmpty()) {
            applyStandaloneRuleForCurrentApp(lastForegroundPackage, lastForegroundCategory)
        }
    }

    /**
     * Unified foreground app entrypoint invoked by [dev.rotateyes.service.LauncherGuardAccessibilityService].
     * Routes to [stateMachine] when AI face-rotation is active, or to the zero-camera standalone
     * custom-rule controller when the AI service is OFF.
     */
    fun onForegroundAppChanged(
        packageName: String,
        windowCategory: WindowCategory,
        confirmed: Boolean = true,
        manifestOrientation: dev.rotateyes.core.display.ManifestOrientationClass =
            dev.rotateyes.core.display.ManifestOrientationClass.FLEXIBLE
    ) {
        if (windowCategory == WindowCategory.IGNORE) return
        val previous = foreground
        val samePackage = packageName == previous.pkg
        val needsTrace = !samePackage || foreground.confirmed != confirmed
        if (!samePackage) endDiagnosticSession()
        foreground = ForegroundWindow(packageName, windowCategory, confirmed, manifestOrientation)
        if (!samePackage) {
            previousCheck = null
            lastStandaloneOrientation = null
            // Switching from a portrait-locked app (e.g. WeChat) to a rotatable app (e.g. Bilibili)
            // must re-arm USER_ROTATION pulse so a previously blocked direction can immediately take effect.
            overlayController.resetPulseForNewWindow()
        } else if (windowCategory == WindowCategory.NORMAL_APP && packageName.isNotEmpty()) {
            // Re-arm USER_ROTATION pulse when a configured app transitions to a new Activity (Splash -> Game).
            overlayController.resetPulseForNewWindow()
        }
        // An accessibility event can precede both DisplayListener and configuration
        // delivery on foldables. Never restore the old panel's snapshot on the new one.
        val active = isServiceActive()
        val rules = settings.value.perAppRules
        val checkPanel = needsRulePanelSample(previous.pkg, packageName, rules, active, standaloneController != null)
        val geometry = if (checkPanel) currentDisplayGeometry() else null
        val panelChanged = geometry != null && changedPanel(geometry)
        val session = monitoringSession
        // Drop any old panel snapshot before a pause can restore it on the new display.
        if (panelChanged) onFoldProfileChanged(geometry, resumeStandalone = false)
        // If SCREEN_OFF was lost, pause before the incoming rule can write to the lock
        // screen. If already paused, publish the new package before attempting to unlock.
        val wasPaused = stateMachine.state.value == ServiceState.PAUSED_SCREEN_OFF
        val alreadyAwake = !wasPaused && session?.checkScreen?.invoke() == true
        if (panelChanged && active && session != null) {
            session.onPanelChange(geometry, foreground)
        } else {
            if (!panelChanged) ruleSession.enter(packageName, windowCategory, settings.value) { geometry ?: currentDisplayGeometry() }
            stateMachine.onForegroundAppChanged(packageName, windowCategory, manifestOrientation)
        }
        if (needsTrace) recordCurrentRule()
        if (isServiceActive()) {
            if (!samePackage) session?.onAppSwitched?.invoke()
            if (wasPaused || alreadyAwake) session?.onResume?.invoke(alreadyAwake)
        } else {
            applyStandaloneRuleForCurrentApp(packageName, windowCategory, geometry, newWindowReassert = samePackage)
        }
    }

    fun onForegroundActivityOrientationChanged(
        packageName: String,
        manifestOrientation: dev.rotateyes.core.display.ManifestOrientationClass
    ) {
        val current = foreground
        if (current.pkg != packageName || current.category != WindowCategory.NORMAL_APP) return
        if (current.manifestOrientation == manifestOrientation) return
        foreground = current.copy(manifestOrientation = manifestOrientation)
        stateMachine.onForegroundActivityOrientationChanged(packageName, manifestOrientation)
    }

    private fun recordCurrentRule() {
        val pkg = lastForegroundPackage
        val saved = settings.value.perAppRules[pkg] ?: return
        when (saved.ruleFor(controllerProfile)) {
            AppRotationRule.DEFAULT -> recordRuleTrace(RuleStatus.OUT_OF_SCOPE, "$pkg · 当前屏幕无配置")
            AppRotationRule.FOLLOW_ROTATEYES -> {
                if (isServiceActive() && foreground.confirmed && hasPermissionsToStartService(FaceServiceMode.RULES)) {
                    if (overlayController.hasPermission()) {
                        recordRuleTrace(RuleStatus.ROTATEYES, "$pkg · 依据 Rotateyes（悬浮窗强控）")
                    } else {
                        recordRuleTrace(
                            RuleStatus.MISSING_PERMISSION,
                            "$pkg · 依据 Rotateyes 缺少悬浮窗权限（受限应用可能拒绝旋转）"
                        )
                    }
                } else if (isServiceActive() && !foreground.confirmed && hasPermissionsToStartService(FaceServiceMode.RULES)) {
                    recordRuleTrace(RuleStatus.PENDING, "$pkg · 依据 Rotateyes（等待前台窗口确认）")
                } else {
                    recordRuleTrace(RuleStatus.INACTIVE, "$pkg · 按应用识别未就绪，请检查相机、方向控制权限和服务状态")
                }
            }
            AppRotationRule.SYSTEM_NATIVE,
            AppRotationRule.SYSTEM_AUTO_ROTATE -> Unit // Detailed live traces recorded by applySystemControlRule / applyGravitySensorRule.
            else -> Unit // Fixed directions have their own display-based diagnostic.
        }
    }

    private fun applyStandaloneRuleForCurrentApp(
        packageName: String,
        windowCategory: WindowCategory,
        sample: DisplayGeometry? = null,
        newWindowReassert: Boolean = false
    ) {
        val activeSettings = settings.value
        val saved = activeSettings.perAppRules[packageName]
        if (saved == null || packageName.isEmpty() || windowCategory != WindowCategory.NORMAL_APP) {
            releaseStandaloneController()
            return
        }
        val geometry = sample ?: currentDisplayGeometry()
        val rule = saved.ruleFor(geometry.foldProfile)
        if (rule == AppRotationRule.DEFAULT || rule == AppRotationRule.FOLLOW_ROTATEYES) {
            // A covered screen with no lock can unfold onto a configured one without a new window.
            val watchPanel = saved.outer != saved.inner
            releaseStandaloneController(keepPanelWatch = watchPanel)
            if (watchPanel) watchStandaloneDisplay()
            return
        }
        val override = ruleSession.overrideFor(packageName) ?: LauncherGuardPolicy.resolveForegroundOverride(
            rule = rule,
            windowCategory = windowCategory,
            outerPolicy = activeSettings.outerLauncherPolicy,
            innerPolicy = activeSettings.innerLauncherPolicy,
            foldProfile = geometry.foldProfile,
            isNaturalLandscape = geometry.isNaturalLandscape
        )
        endDiagnosticSession()

        val fixed = override as? EffectiveForegroundOverride.ForceFixed
        if (fixed == null) standaloneGuard.clear()
        val controller = overlayController.takeIf {
            it.hasPermission() ||
                (override != EffectiveForegroundOverride.ForceSystemControl && systemSettingsController.hasPermission())
        }
        if (controller == null) {
            val missingMsg = if (override == EffectiveForegroundOverride.ForceSystemControl) {
                "$packageName · 依据系统控制中心缺少悬浮窗权限"
            } else {
                "$packageName · 独立规则跳过（缺少悬浮窗/系统设置权限）"
            }
            recordRuleTrace(RuleStatus.MISSING_PERMISSION, missingMsg)
            releaseStandaloneController()
            return
        }

        if (standaloneController != controller) {
            stopWatchingStandaloneDisplay()
            standaloneController?.release()
            standaloneController = controller
            controller.attach(geometry.currentOrientation)
        }
        watchStandaloneDisplay()
        if (standaloneScreen?.refresh() != true) return
        lastStandaloneOrientation = geometry.currentOrientation
        standaloneFixed.value = fixed != null
        standaloneSystemControl.value = override == EffectiveForegroundOverride.ForceSystemControl
        standaloneGravity.value = override == EffectiveForegroundOverride.ForceSystemAutoRotate

        when (override) {
            EffectiveForegroundOverride.ForceSystemControl -> {
                applySystemControlRule(geometry.isNaturalLandscape)
            }
            EffectiveForegroundOverride.ForceSystemAutoRotate -> {
                applyGravitySensorRule()
            }
            EffectiveForegroundOverride.LockCurrent -> {
                val cur = currentDisplayOrientation()
                controller.applyForceFixedOrientation(cur)
                recordRuleTrace(
                    RuleStatus.KEEP_CURRENT,
                    "$packageName → 独立规则(纯锁定 ${cur.shortLabelForDisplay(geometry.isNaturalLandscape)})"
                )
            }
            is EffectiveForegroundOverride.ForceFixed -> {
                val target = override.orientation
                if (standaloneGuard.owns(packageName, target)) {
                    if (newWindowReassert) standaloneGuard.onNewWindow() else standaloneGuard.checkNow()
                    return
                }
                applyFixedRule(target, geometry.isNaturalLandscape)
                standaloneGuard.start(
                    packageName, target,
                    isEligible = {
                        !isServiceActive() && lastForegroundPackage == packageName &&
                            standaloneController === controller &&
                            powerManager.isInteractive && !keyguardManager.isKeyguardLocked
                    },
                    needsReassert = { checkFixedRule(target) },
                    reassert = { controller.applyForceFixedOrientation(target) }
                )
            }
            else -> releaseStandaloneController()
        }
    }

    private fun releaseStandaloneController(transfer: Boolean = false, keepPanelWatch: Boolean = false) {
        if (keepPanelWatch) standaloneGuard.clear() else stopWatchingStandaloneDisplay()
        val controller = standaloneController ?: return
        if (!transfer) controller.release()
        standaloneController = null
        standaloneFixed.value = false
        standaloneSystemControl.value = false
        standaloneGravity.value = false
    }

    private fun syncActiveRotationController(engine: OuterRotationEngine) {
        val desired = getControllerForEngine(engine)
        if (activeController != desired) {
            val activeOv = stateMachine.activeForegroundOverride.value
            val hasExplicitForcedRule = activeOv is EffectiveForegroundOverride.ForceFixed ||
                activeOv == EffectiveForegroundOverride.ForceSystemControl ||
                activeOv == EffectiveForegroundOverride.ForceSystemAutoRotate ||
                stateMachine.isExplicitFaceRuleActive
            if (!hasExplicitForcedRule) {
                overlayController.withdrawOverlayIfAttached()
                activeController?.release()
            }
            activeController = desired
            desired.attach(stateMachine.currentOrientation.value)
        }
    }

    fun currentDisplayGeometry(): DisplayGeometry = displayGeometryReader.read()

    fun currentDisplayOrientation(): ScreenOrientation = displayGeometryReader.currentOrientation()

    fun readSystemRotationSnapshot(): SystemRotationSnapshot = systemSettingsController.readLiveSnapshot()

    fun applyDiagnosticOrientation(target: ScreenOrientation) {
        val current = currentDisplayOrientation()
        val controller = activeController ?: standaloneController ?: diagnosticController
            ?: getControllerForEngine(settings.value.outerRotationEngine).also { it.attach(current) }
        // In rules-only standby the service exists but owns no direction on this page.
        val standby = !effectiveSettings.value.serviceDesiredEnabled &&
            stateMachine.activeForegroundOverride.value == EffectiveForegroundOverride.SystemNative
        if (standaloneController == null && (activeController == null || standby)) diagnosticController = controller
        overlayController.resetPulseForNewWindow()
        stateMachine.onDiagnosticOrientationApplied(target)
        if (current != target) {
            controller.reapplyOrientation(current, target)
        } else {
            controller.applyOrientation(target)
        }
    }

    fun yieldDiagnosticRotation() {
        (activeController ?: standaloneController ?: diagnosticController)?.yieldToSystem()
        endDiagnosticSession()
    }

    /** Restore a borrowed controller before a new window or rule takes ownership. */
    fun endDiagnosticSession() {
        diagnosticController?.release()
        diagnosticController = null
    }

    data class FrozenDiagnosticSnapshot(
        val frozenAtLabel: String,
        val serviceState: ServiceState,
        val currentOrientation: ScreenOrientation,
        val displayGeometry: DisplayGeometry,
        val formFactor: DeviceFormFactor,
        val sysRotSnapshot: SystemRotationSnapshot,
        val backendLabel: String,
        val passThroughActive: Boolean,
        val activeOverride: EffectiveForegroundOverride,
        val postureTelemetry: dev.rotateyes.core.fsm.LivePostureTelemetry,
        val sensorDiag: String,
        val sceneTag: String?,
        val powerSummary: String,
        val isPowerSaveActive: Boolean,
        val accessibilityLive: Boolean,
        val lastWindowDiag: String,
        val ruleTraceDetails: String,
        val powerEfficiency: PowerEfficiencySnapshot,
        val recoveryTrace: String,
        val frontCameras: List<dev.rotateyes.core.model.FrontCameraInfo>,
        val cameraTracking: Boolean,
        val cameraPermission: Boolean?,
        val overlayGranted: Boolean,
        val overlayNeeded: Boolean,
        val backgroundPopupAllowed: Boolean?,
        val report: dev.rotateyes.core.model.ProbeReport?
    )

    private val _frozenDiagnostic = MutableStateFlow<FrozenDiagnosticSnapshot?>(null)
    val frozenDiagnostic: StateFlow<FrozenDiagnosticSnapshot?> = _frozenDiagnostic.asStateFlow()

    fun freezeDiagnostics(snapshot: FrozenDiagnosticSnapshot) {
        val previous = _frozenDiagnostic.value
        val isolatedReport = snapshot.report?.let { rep ->
            val copiedBytes = rep.debugRgbaBytes?.copyOf()
            rep.copy(debugRgbaBytes = copiedBytes)
        }
        _frozenDiagnostic.value = snapshot.copy(report = isolatedReport)
        previous?.report?.debugRgbaBytes?.fill(0)
    }

    fun unfreezeDiagnostics() {
        val previous = _frozenDiagnostic.value ?: return
        _frozenDiagnostic.value = null
        previous.report?.debugRgbaBytes?.fill(0)
    }

    /** Scrubs only the face preview pixels while keeping the frozen text telemetry & scoreboard visible. */
    fun clearFrozenPreview() {
        val current = _frozenDiagnostic.value ?: return
        val bytes = current.report?.debugRgbaBytes ?: return
        _frozenDiagnostic.value = current.copy(
            report = current.report.copy(debugRgbaBytes = null, debugWidth = 0, debugHeight = 0)
        )
        bytes.fill(0)
    }

    fun leaveDiagnostics(switchingTabs: Boolean = false) {
        unfreezeDiagnostics()
        endDiagnosticSession()
        stateMachine.cancelDebugCapture(resumePendingMotion = switchingTabs)
        releaseIdleVisionEnginesAsync()
    }

    fun runDebugCapture() {
        unfreezeDiagnostics()
        stateMachine.triggerManualProbe(
            reason = TriggerReason.MANUAL_DEBUG,
            proposedGravity = null,
            includeDebugImage = true,
            bypassCooldown = true
        )
    }

    // Keep rows and their icons in the same generation. A late icon load from a removed
    // package may complete in its old cache, but cannot overwrite the new application's icon.
    internal class AppCatalog(val apps: List<RuleApp>, val sequence: Int, val locales: String) {
        val icons = object : LruCache<String, ImageBitmap>(6 * 1024 * 1024) {
            override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
        }
    }

    private val _catalog = MutableStateFlow(AppCatalog(emptyList(), -1, ""))
    internal val catalog = _catalog.asStateFlow()
    private val _launchableAppsLoading = MutableStateFlow(false)
    internal val launchableAppsLoading: StateFlow<Boolean> = _launchableAppsLoading.asStateFlow()
    private val _launchableAppsFailed = MutableStateFlow(false)
    internal val launchableAppsFailed: StateFlow<Boolean> = _launchableAppsFailed.asStateFlow()
    private var launchableAppsJob: Job? = null

    internal fun ensureLaunchableAppsLoaded() {
        if (launchableAppsJob?.isActive != true) reloadLaunchableApps(force = false)
    }

    internal fun reloadLaunchableApps(force: Boolean = true) {
        launchableAppsJob?.cancel()
        val last = _catalog.value
        val locales = appContext.resources.configuration.locales.toLanguageTags()
        _launchableAppsLoading.value = last.apps.isEmpty()
        _launchableAppsFailed.value = false
        launchableAppsJob = appScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                // Check once when the picker becomes visible. No permanent package receiver,
                // and no full scan just for switching tabs or returning from permission settings.
                val sequence = runCatching {
                    appContext.packageManager.getChangedPackages(last.sequence.coerceAtLeast(0))
                        ?.sequenceNumber ?: last.sequence.coerceAtLeast(0)
                }.getOrDefault(-1)
                if (!force && sequence >= 0 && sequence == last.sequence && locales == last.locales) last
                else queryLaunchableApps()?.let { AppCatalog(it, sequence, locales) }
            }
            if (loaded != null) _catalog.value = loaded
            _launchableAppsFailed.value = loaded == null
            _launchableAppsLoading.value = false
        }
    }

    private suspend fun queryLaunchableApps(): List<RuleApp>? {
        val pm = appContext.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
        }.getOrNull() ?: return null

        val seen = HashSet<String>(resolved.size)
        val entries = ArrayList<RuleApp>(resolved.size)
        for (info in resolved) {
            currentCoroutineContext().ensureActive()
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == appContext.packageName || !seen.add(pkg)) continue
            val label = runCatching { info.loadLabel(pm)?.toString().orEmpty() }.getOrDefault(pkg)
                .ifBlank { pkg }
            entries += RuleApp(pkg, label)
        }
        val collator = java.text.Collator.getInstance(java.util.Locale.CHINA).apply {
            strength = java.text.Collator.PRIMARY
        }
        entries.sortWith { a, b ->
            val cmp = collator.compare(a.label, b.label)
            if (cmp != 0) cmp else a.packageName.compareTo(b.packageName)
        }
        return entries
    }

    internal fun hasVisionWorkOrModels(): Boolean = probePipeline.isProbing() ||
        faceDetector.isInitialized() || anatomyVerifier.isInitialized()

    fun releaseIdleVisionEnginesAsync(
        deferIfBusy: Boolean = true,
        allowWhileScreenOff: Boolean = false,
        allowWhileIdleAwake: Boolean = false,
        stillValid: () -> Boolean = { true }
    ) {
        fun canReleaseNow(): Boolean {
            if (!stillValid() || stateMachine.isDebugCaptureRunning.value) return false
            if (!isServiceActive()) return true
            if (allowWhileScreenOff && stateMachine.state.value == ServiceState.PAUSED_SCREEN_OFF) return true
            if (allowWhileIdleAwake && !probePipeline.isProbing()) {
                val st = stateMachine.state.value
                val suspended = stateMachine.activeForegroundOverride.value.suspendsFaceProbes()
                if (suspended || st == ServiceState.IDLE_MONITORING || st == ServiceState.COOLDOWN) {
                    return true
                }
            }
            return false
        }
        if (!canReleaseNow()) return
        if (!hasVisionWorkOrModels()) return
        appScope.launch {
            probePipeline.releaseIdleEnginesIfInactive(deferIfBusy) {
                !canReleaseNow()
            }
        }
    }

    @Suppress("DEPRECATION") // Older Android versions still send the RUNNING_* pressure signals.
    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            unfreezeDiagnostics()
            _catalog.value.icons.evictAll()
        }
        // UI_HIDDEN alone is a normal transition to background, not memory pressure.
        val criticalPressure = level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (criticalPressure || level in ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW..ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            releaseIdleVisionEnginesAsync(
                deferIfBusy = false,
                allowWhileScreenOff = true,
                allowWhileIdleAwake = criticalPressure
            )
        }
    }
}
