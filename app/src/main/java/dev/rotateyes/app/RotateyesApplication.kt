// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.app

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import dev.rotateyes.camera.CameraAvailabilityTracker
import dev.rotateyes.camera.OneShotCameraCapture
import dev.rotateyes.core.display.DeviceFormFactorDetector
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.display.FaceServiceMode
import dev.rotateyes.core.display.ForegroundRuleSession
import dev.rotateyes.core.display.ForegroundWindow
import dev.rotateyes.core.display.LauncherGuardPolicy
import dev.rotateyes.core.display.ManifestOrientationClass
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.display.needsRulePanelSample
import dev.rotateyes.core.fsm.PreconditionChecker
import dev.rotateyes.core.fsm.RotationApplier
import dev.rotateyes.core.fsm.RotationStateMachine
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.EffectivePowerSaveState
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.core.recovery.ForegroundStartGate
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
import dev.rotateyes.service.LauncherGuardAccessibilityService
import dev.rotateyes.service.SmartRotateService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalTime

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
 * Delegates focused subsystems to cohesive coordinators in [dev.rotateyes.app]:
 * - [PowerSaveCoordinator]: non-destructive system Battery Saver runtime overlay;
 * - [StandaloneRuleController]: zero-camera per-app rules when AI service is OFF;
 * - [AutoRecoveryCoordinator]: reboot / OEM deep-sleep trampoline & recovery notices;
 * - [DiagnosticSessionStore]: RAM-only frozen diagnostic snapshots & async trace hydration;
 * - [LaunchableAppCatalog]: incremental app list & bounded icon LRU cache.
 */
class AppContainer(private val appContext: Context) {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val keyguardManager = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

    val settingsRepository = SettingsRepository(appContext)
    private val currentSettings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = currentSettings.asStateFlow()

    private val powerSaveCoordinator = PowerSaveCoordinator(appContext, powerManager, currentSettings.value)
    val effectivePowerSaveState: StateFlow<EffectivePowerSaveState> = powerSaveCoordinator.effectiveState
    val effectiveSettings: StateFlow<AppSettings> = powerSaveCoordinator.effectiveSettings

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
    val cameraAvailabilityTracker = CameraAvailabilityTracker(appContext, displayGeometryReader)
    val oneShotCameraCapture = OneShotCameraCapture(appContext)
    val faceDetector = dev.rotateyes.vision.impl.NcnnYuNetDetector(appContext)
    val anatomyVerifier = dev.rotateyes.vision.impl.LiteRtAnatomyVerifier(appContext)
    val probePipeline = dev.rotateyes.vision.OrientationProbePipeline(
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
    private var diagnosticController: RotationController? = null
    private var diagnosticAppliedViaActiveController: Boolean = false

    @Volatile private var foreground = ForegroundWindow()
    private val lastForegroundPackage get() = foreground.pkg
    private val lastForegroundCategory get() = foreground.category
    @Volatile private var controllerDisplay = displayGeometryReader.read()
    private val controllerProfile get() = controllerDisplay.foldProfile

    private fun changedPanel(geometry: DisplayGeometry): Boolean = geometry.isPanelSwap(controllerDisplay)

    @Volatile
    private var hasObservedFoldTransition: Boolean = false

    // Lazy hardware hinge probes avoid unnecessary PackageManager/SensorManager IPC on headless
    // cold starts (BootRecoveryReceiver, TileService, AccessibilityService).
    private val hasHardwareHingeFeature: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE)
            }.getOrDefault(false)
        } else {
            false
        }
    }

    private val hasHardwareHingeSensor: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val sm = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
                sm?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) != null
            }.getOrDefault(false)
        } else {
            false
        }
    }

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
        autoRecovery.cancelPending()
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
    var liveSensorDiagnosticProvider: ((Boolean) -> String)? = null

    @Volatile
    var liveSensorPowerProvider: (() -> dev.rotateyes.sensor.SensorPowerSnapshot?)? = null

    fun currentSensorDiagnosticSummary(english: Boolean = false): String =
        liveSensorDiagnosticProvider?.invoke(english)
            ?: if (english) "Service not running" else "服务未启动"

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

    private fun withdrawForcedOverlayIfExternalBackend() {
        if (activeController != overlayController) {
            overlayController.withdrawOverlayIfAttached()
        }
    }

    val stateMachine = RotationStateMachine(
        scope = appScope,
        probeExecutor = probePipeline,
        rotationApplier = object : RotationApplier {
            override fun applyOrientation(orientation: ScreenOrientation) {
                withdrawForcedOverlayIfExternalBackend()
                activeController?.applyOrientation(orientation)
            }

            override fun needsReassert(desiredOrientation: ScreenOrientation): Boolean =
                activeController?.needsReassert(desiredOrientation) ?: false

            override fun reapplyOrientation(actualCurrent: ScreenOrientation, desired: ScreenOrientation) {
                withdrawForcedOverlayIfExternalBackend()
                activeController?.reapplyOrientation(actualCurrent, desired)
            }

            override fun suspendForLauncher(
                lockNatural: Boolean,
                coherentOrientation: ScreenOrientation?
            ) {
                withdrawForcedOverlayIfExternalBackend()
                activeController?.suspendForLauncher(lockNatural, coherentOrientation)
            }

            override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                withdrawForcedOverlayIfExternalBackend()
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
                withdrawForcedOverlayIfExternalBackend()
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
        val msg = dev.rotateyes.ui.AppLocaleHelper.stringsFor(appContext, settings.value.appLanguage).toastDesiredSaveFailed
        Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show()
    }
    internal val foregroundStart = ForegroundStartGate(SystemClock::elapsedRealtime)

    @Volatile
    var lastFgsError: String? = null
        private set

    private val diagnosticStore = DiagnosticSessionStore(appContext, appScope)
    val recoveryTrace: StateFlow<String> = diagnosticStore.recoveryTrace
    val frozenDiagnostic: StateFlow<FrozenDiagnosticSnapshot?> = diagnosticStore.frozenDiagnostic

    private val _ruleTrace = MutableStateFlow(RuleTrace("", RuleStatus.NONE, "尚无规则触发"))
    internal val ruleTrace: StateFlow<RuleTrace> = _ruleTrace.asStateFlow()
    private val ruleSession = ForegroundRuleSession()
    private var previousCheck: FixedRotationCheck? = null

    private val standaloneRules = StandaloneRuleController(
        appContext = appContext,
        appScope = appScope,
        powerManager = powerManager,
        keyguardManager = keyguardManager,
        overlayController = overlayController,
        systemSettingsController = systemSettingsController,
        ruleSession = ruleSession,
        isServiceActive = ::isServiceActive,
        currentSettings = { settings.value },
        currentForegroundPackage = { lastForegroundPackage },
        currentDisplayGeometry = ::currentDisplayGeometry,
        currentLiveDisplayGeometry = ::currentLiveDisplayGeometry,
        currentDisplayOrientation = ::currentDisplayOrientation,
        isPanelChanged = ::changedPanel,
        onFoldProfileChanged = { geometry, resume -> onFoldProfileChanged(geometry, resumeStandalone = resume) },
        onSamePanelGeometryRefreshed = ::onSamePanelGeometryRefreshed,
        onDisplayConfigResume = ::onDisplayConfigurationChanged,
        endDiagnosticSession = ::endDiagnosticSession,
        applyFixedRule = ::applyFixedRule,
        applyGravitySensorRule = ::applyGravitySensorRule,
        applySystemControlRule = ::applySystemControlRule,
        checkFixedRule = ::checkFixedRule,
        recordRuleTrace = ::recordRuleTrace
    )

    private val autoRecovery = AutoRecoveryCoordinator(
        appContext = appContext,
        appScope = appScope,
        powerManager = powerManager,
        keyguardManager = keyguardManager,
        hasLoadedSettings = { hasLoadedSettings },
        isStatusNotificationEnabled = { settings.value.statusNotificationEnabled },
        isServiceActive = ::isServiceActive,
        wantsFaceService = ::wantsFaceService,
        hasPermissionsToStartService = { hasPermissionsToStartService() },
        needsAutoRecoveryFastCheck = ::needsAutoRecoveryFastCheck,
        lastFgsError = { lastFgsError },
        refreshSystemPowerSaveMode = ::refreshSystemPowerSaveMode,
        recordRecoveryTrace = ::recordRecoveryTrace
    )

    private val appCatalog = LaunchableAppCatalog(appContext, appScope)
    internal val catalog = appCatalog.catalog
    internal val launchableAppsLoading: StateFlow<Boolean> = appCatalog.loading
    internal val launchableAppsFailed: StateFlow<Boolean> = appCatalog.failed

    internal fun onRecoveryNoticeTapped() = autoRecovery.onRecoveryNoticeTapped()
    internal fun onRecoveryTapInterrupted() = autoRecovery.onRecoveryTapInterrupted()
    internal fun markTrampolineEntered() = autoRecovery.markTrampolineEntered()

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
                } else if (!standaloneRules.isScreenAwakeUnlocked()) return
                val activeOv = stateMachine.activeForegroundOverride.value
                val standaloneOv = standaloneRules.activeOverride.value
                when {
                    activeOv == EffectiveForegroundOverride.ForceSystemControl ||
                        standaloneOv == EffectiveForegroundOverride.ForceSystemControl -> applySystemControlRule()
                    activeOv is EffectiveForegroundOverride.ForceFixed ->
                        stateMachine.onDisplayChangeHint()
                    else -> standaloneRules.checkFixedNow()
                }
            }
        }
        appScope.launch {
            combine(
                stateMachine.activeForegroundOverride,
                standaloneRules.activeOverride
            ) { active, standalone ->
                val needSysControl = active == EffectiveForegroundOverride.ForceSystemControl ||
                    standalone == EffectiveForegroundOverride.ForceSystemControl
                val needFixed = (active is EffectiveForegroundOverride.ForceFixed ||
                    standalone is EffectiveForegroundOverride.ForceFixed) &&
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
        val stamp = LocalTime.now().format(DiagnosticSessionStore.TRACE_TIME_FORMATTER)
        _ruleTrace.value = RuleTrace(lastForegroundPackage, status, "$stamp $message")
    }

    fun recordRecoveryTrace(message: String) = diagnosticStore.recordRecoveryTrace(message)

    fun notifyForegroundStartResult(id: Long, success: Boolean, error: String? = null) {
        if (!foregroundStart.owns(id)) return
        if (!success && !error.isNullOrBlank()) {
            lastFgsError = error
        } else if (success) {
            lastFgsError = null
        }
        foregroundStart.complete(id, success)
    }

    /**
     * Re-reads live OS Battery Saver state and reconciles runtime effective settings without ever
     * mutating persisted user preferences. Safe to call across reboots, deep-sleep kills, or rapid toggles.
     */
    fun refreshSystemPowerSaveMode(reason: String, allowBackgroundRecovery: Boolean = true): Boolean {
        val (live, changed) = powerSaveCoordinator.pollSystemMode()
        if (changed) {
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
        val (prev, next) = powerSaveCoordinator.recompute(currentSettings.value)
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
                    autoRecovery.cancelPending()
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
        systemSettingsController.syncCurrentProfile(controllerDisplay.foldProfile)
        stateMachine.foregroundRuleProvider = ruleSession::overrideFor
        observeFixedSettings()
        powerSaveCoordinator.registerBroadcastReceiver { reason ->
            refreshSystemPowerSaveMode(reason = reason)
        }
        appScope.launch {
            settingsRepository.settingsFlow.collect { rawSettings ->
                val desired = desiredService.resolve(rawSettings.serviceDesiredEnabled)
                val newSettings = if (desired == rawSettings.serviceDesiredEnabled) rawSettings
                else rawSettings.copy(serviceDesiredEnabled = desired)
                val previous = settings.value
                if (hasLoadedSettings && previous == newSettings) return@collect
                currentSettings.value = newSettings
                val engineChanged = previous.outerRotationEngine != newSettings.outerRotationEngine
                val langChanged = !hasLoadedSettings || previous.appLanguage != newSettings.appLanguage
                if (langChanged) {
                    val resolved = dev.rotateyes.ui.AppLocaleHelper.resolveLanguage(appContext, newSettings.appLanguage)
                    SmartRotateService.ensureNotificationChannels(
                        dev.rotateyes.ui.AppLocaleHelper.localizedContext(appContext, resolved),
                        force = true
                    )
                }
                if (engineChanged) endDiagnosticSession()
                val active = isServiceActive()
                if (previous.statusNotificationEnabled != newSettings.statusNotificationEnabled) {
                    autoRecovery.onStatusNotificationPreferenceChanged()
                }
                if (!newSettings.statusNotificationEnabled && (!hasLoadedSettings || previous.statusNotificationEnabled)) {
                    autoRecovery.clearNoticeOnly()
                    if (!active) SmartRotateService.cancelVisibleStatusNotifications(appContext)
                }
                val pkg = lastForegroundPackage
                val standaloneGeometry = if (!active && pkg.isNotEmpty()) currentLiveDisplayGeometry() else null
                val panelChanged = standaloneGeometry != null && changedPanel(standaloneGeometry)
                if (panelChanged) {
                    onFoldProfileChanged(standaloneGeometry, resumeStandalone = false)
                } else if (standaloneGeometry != null) {
                    onSamePanelGeometryRefreshed(standaloneGeometry)
                }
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
                    standaloneRules.applyForCurrentApp(lastForegroundPackage, lastForegroundCategory, standaloneGeometry)
                }
                settingsLoaded.complete(Unit)
                autoRecovery.onSettingsInitiallyLoaded()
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

    fun patchPerAppRuleAndApply(
        packageName: String,
        outer: AppRotationRule? = null,
        inner: AppRotationRule? = null,
        onCommitted: (() -> Unit)? = null,
        onFailure: (() -> Unit)? = null
    ) = saveSetting(onCommitted, onFailure) { patchPerAppRule(packageName, outer = outer, inner = inner) }

    fun savePerAppScreenRuleAndApply(
        packageName: String,
        profile: dev.rotateyes.core.model.DisplayFoldProfile,
        rule: AppRotationRule,
        onCommitted: (() -> Unit)? = null,
        onFailure: (() -> Unit)? = null
    ) = saveSetting(onCommitted, onFailure) { setPerAppScreenRule(packageName, profile, rule) }

    fun saveAppLanguage(
        language: dev.rotateyes.core.model.AppLanguage,
        onCommitted: (() -> Unit)? = null
    ) = saveSetting(onCommitted) { setAppLanguage(language) }

    fun clearAllPerAppRulesAndApply(onCommitted: (() -> Unit)? = null) =
        saveSetting(onCommitted) { clearAllPerAppRules() }

    fun saveSetting(
        onCommitted: (() -> Unit)? = null,
        onFailure: (() -> Unit)? = null,
        edit: suspend SettingsRepository.() -> Unit
    ) {
        appScope.launch {
            try {
                settingsRepository.edit()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w("RotateyesSettings", "Failed to save settings", e)
                val msg = dev.rotateyes.ui.AppLocaleHelper.stringsFor(appContext, settings.value.appLanguage).toastSettingsSaveFailed
                Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show()
                onFailure?.invoke()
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
        autoRecovery.cancelPending()
        recordCurrentRule()
    }

    internal fun retryAfterInterruptedLaunch() = autoRecovery.retryAfterInterruptedLaunch()

    internal fun postRecoveryNotificationOnce(): Boolean = autoRecovery.postRecoveryNotificationOnce()

    fun attemptAutoRecovery(reason: String): Boolean = autoRecovery.attemptAutoRecovery(reason)

    internal fun watchForRecoveryUnlock() = autoRecovery.watchForRecoveryUnlock()

    private fun getControllerForEngine(engine: OuterRotationEngine): RotationController = when (engine) {
        OuterRotationEngine.SYSTEM_COHERENT -> systemSettingsController
        OuterRotationEngine.OVERLAY_APP_ONLY -> overlayController
    }

    fun currentActiveBackendLabel(english: Boolean = false): String {
        val activeOv = stateMachine.activeForegroundOverride.value
        val standaloneOv = standaloneRules.activeOverride.value
        val fixed = activeOv is EffectiveForegroundOverride.ForceFixed || standaloneRules.isWatchingFixed
        val gravity = activeOv == EffectiveForegroundOverride.ForceSystemAutoRotate ||
            standaloneOv == EffectiveForegroundOverride.ForceSystemAutoRotate
        val system = activeOv == EffectiveForegroundOverride.ForceSystemControl ||
            standaloneOv == EffectiveForegroundOverride.ForceSystemControl
        if (!fixed && !gravity && !system && !stateMachine.isExplicitFaceRuleActive) {
            // A global status update does not need both per-app AppOps checks.
            val controller = activeController ?: standaloneRules.controller
                ?: getControllerForEngine(settings.value.outerRotationEngine)
            return controller.activeBackendLabel(english)
        }
        val canOverlay = overlayController.hasPermission()
        if (system && !fixed && !gravity) {
            return if (english) {
                if (canOverlay) "App Rule (System Control) · Overlay Lock"
                else "App Rule (System Control) · Native Only (no overlay)"
            } else {
                if (canOverlay) "应用规则(依据系统控制中心) · 悬浮窗强控"
                else "应用规则(依据系统控制中心) · 仅原生（缺悬浮窗）"
            }
        }
        val canWrite = systemSettingsController.hasPermission()
        return if (english) {
            when {
                fixed -> when {
                    !canOverlay -> if (canWrite) "System Orientation Lock" else "Missing Rotation Permission"
                    canWrite -> "Per-App Fixed · Overlay + System Lock"
                    else -> "Per-App Fixed · Overlay Lock"
                }
                gravity -> when {
                    canOverlay && canWrite -> "App Rule (Gravity Sensor) · 4-Way Overlay + System"
                    canOverlay -> "App Rule (Gravity Sensor) · 4-Way Overlay"
                    canWrite -> "App Rule (Gravity Sensor) · System Auto-Rotate (no overlay)"
                    else -> "Missing Rotation Permission"
                }
                else -> when {
                    canOverlay && canWrite -> "App Rule (Rotateyes) · Overlay + System Lock"
                    canOverlay -> "App Rule (Rotateyes) · Overlay Lock"
                    canWrite -> "App Rule (Rotateyes) · System Lock (no overlay)"
                    else -> "Missing Rotation Permission"
                }
            }
        } else {
            when {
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
    }

    internal fun mayMonitorMotionAfterUnlock(geometry: DisplayGeometry): Boolean {
        val eff = effectiveSettings.value
        val pkgRule = eff.perAppRules[lastForegroundPackage]?.ruleFor(geometry.foldProfile)
        return when {
            pkgRule == AppRotationRule.FOLLOW_ROTATEYES -> true
            pkgRule != null && pkgRule != AppRotationRule.DEFAULT -> false
            !eff.serviceDesiredEnabled -> false
            lastForegroundCategory.isHomeOrRecents() -> {
                !LauncherGuardPolicy.resolveForegroundOverride(
                    rule = AppRotationRule.DEFAULT,
                    windowCategory = lastForegroundCategory,
                    outerPolicy = eff.outerLauncherPolicy,
                    innerPolicy = eff.innerLauncherPolicy,
                    foldProfile = geometry.foldProfile,
                    isNaturalLandscape = geometry.isNaturalLandscape
                ).suspendsFaceProbes()
            }
            else -> true
        }
    }

    fun attachRotationController(initial: DisplayGeometry) {
        systemSettingsController.syncCurrentProfile(initial.foldProfile)
        if (changedPanel(initial)) onFoldProfileChanged(initial, resumeStandalone = false)
        else onSamePanelGeometryRefreshed(initial)
        endDiagnosticSession()
        // A running per-app controller and the service share one system snapshot.
        // Restoring the snapshot between owners can flash the exact opposite direction.
        standaloneRules.release(
            transfer = standaloneRules.controller != null && powerManager.isInteractive && !keyguardManager.isKeyguardLocked
        )
        val desired = getControllerForEngine(settings.value.outerRotationEngine)
        if (activeController != desired) {
            activeController?.release()
            activeController = desired
        }
        desired.attach(initial.currentOrientation)
    }

    /**
     * Handles same-panel resolution or density changes (e.g. 1440×3200 <-> 1080×2400) without
     * treating them as a foldable panel swap: refreshes [controllerDisplay] and cancels any stale
     * delayed verification write while preserving the user's pre-control Settings snapshot.
     */
    fun onSamePanelGeometryRefreshed(geometry: DisplayGeometry) {
        if (changedPanel(geometry)) return
        val prev = controllerDisplay
        if (geometry.naturalWidthPx != prev.naturalWidthPx ||
            geometry.naturalHeightPx != prev.naturalHeightPx ||
            geometry.smallestWidthDp != prev.smallestWidthDp
        ) {
            controllerDisplay = geometry
            systemSettingsController.cancelPendingVerify()
        }
    }

    fun onFoldProfileChanged(geometry: DisplayGeometry, resumeStandalone: Boolean = true) {
        if (!changedPanel(geometry)) return
        val newProfile = geometry.foldProfile
        controllerDisplay = geometry
        ruleSession.enter(lastForegroundPackage, lastForegroundCategory, settings.value) { geometry }
        hasObservedFoldTransition = true
        recordCurrentRule()
        // Always notify overlayController (not just withdrawOverlayIfAttached) so its API 30+
        // cachedWindowContext and reassert cooldown invalidate on fold even in SYSTEM_COHERENT mode.
        overlayController.onFoldProfileChanged(newProfile)
        if (activeController != overlayController) activeController?.onFoldProfileChanged(newProfile)
        standaloneRules.onFoldProfileChanged(newProfile)
        if (diagnosticController != overlayController) diagnosticController?.onFoldProfileChanged(newProfile)
        if (resumeStandalone && !isServiceActive() && lastForegroundPackage.isNotEmpty()) {
            standaloneRules.applyForCurrentApp(lastForegroundPackage, lastForegroundCategory, geometry)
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
        val geo = currentLiveDisplayGeometry() ?: return
        if (changedPanel(geo)) {
            onFoldProfileChanged(geo)
        } else {
            onSamePanelGeometryRefreshed(geo)
            if (lastForegroundPackage.isNotEmpty()) {
                standaloneRules.applyForCurrentApp(lastForegroundPackage, lastForegroundCategory, geo)
            }
        }
    }

    fun releaseRotationController() {
        val geometry = currentLiveDisplayGeometry()
        if (geometry != null) {
            if (changedPanel(geometry)) onFoldProfileChanged(geometry, resumeStandalone = false)
            else onSamePanelGeometryRefreshed(geometry)
        }
        endDiagnosticSession()
        val saved = settings.value.perAppRules[lastForegroundPackage]?.ruleFor(controllerProfile)
        if ((saved?.isFixedDirection() == true ||
                saved == AppRotationRule.SYSTEM_AUTO_ROTATE ||
                saved == AppRotationRule.SYSTEM_NATIVE ||
                ruleSession.overrideFor(lastForegroundPackage) != null) &&
            powerManager.isInteractive && !keyguardManager.isKeyguardLocked
        ) {
            standaloneRules.adoptTransferredController(overlayController)
        } else {
            overlayController.withdrawOverlayIfAttached()
            activeController?.release()
        }
        activeController = null
        if (lastForegroundPackage.isNotEmpty()) {
            standaloneRules.applyForCurrentApp(lastForegroundPackage, lastForegroundCategory, geometry)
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
        manifestOrientation: ManifestOrientationClass = ManifestOrientationClass.FLEXIBLE
    ) {
        if (windowCategory == WindowCategory.IGNORE) return
        val previous = foreground
        val samePackage = packageName == previous.pkg
        val needsTrace = !samePackage || foreground.confirmed != confirmed
        if (!samePackage) endDiagnosticSession()
        foreground = ForegroundWindow(packageName, windowCategory, confirmed, manifestOrientation)
        if (!samePackage) {
            previousCheck = null
            standaloneRules.resetObservedOrientation()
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
        val mayFold = hasHardwareHingeFeature || hasHardwareHingeSensor || hasObservedFoldTransition
        val checkPanel = needsRulePanelSample(previous.pkg, packageName, rules, active, standaloneRules.controller != null) ||
            (mayFold && active && (stateMachine.activeForegroundOverride.value.isLauncherGuard() || windowCategory.isHomeOrRecents()))
        val geometry = if (checkPanel) currentLiveDisplayGeometry() else null
        val panelChanged = geometry != null && changedPanel(geometry)
        val session = monitoringSession
        // Drop any old panel snapshot before a pause can restore it on the new display.
        if (panelChanged) {
            onFoldProfileChanged(geometry, resumeStandalone = false)
        } else if (geometry != null) {
            onSamePanelGeometryRefreshed(geometry)
        }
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
            standaloneRules.applyForCurrentApp(packageName, windowCategory, geometry, newWindowReassert = samePackage)
        }
    }

    fun onForegroundActivityOrientationChanged(
        packageName: String,
        manifestOrientation: ManifestOrientationClass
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

    private fun syncActiveRotationController(engine: OuterRotationEngine) {
        val desired = getControllerForEngine(engine)
        if (activeController != desired) {
            val activeOv = stateMachine.activeForegroundOverride.value
            val hasExplicitForcedRule = activeOv is EffectiveForegroundOverride.ForceFixed ||
                activeOv == EffectiveForegroundOverride.LockCurrent ||
                activeOv == EffectiveForegroundOverride.ForceSystemControl ||
                activeOv == EffectiveForegroundOverride.ForceSystemAutoRotate ||
                stateMachine.isExplicitFaceRuleActive
            if (!hasExplicitForcedRule && desired !== overlayController) {
                // Both SYSTEM_COHERENT and OVERLAY_APP_ONLY share systemSettingsController's
                // underlying snapshot. Only withdraw the 1x1 overlay when leaving overlayController
                // so switching engines mid-session never drops the snapshot or flashes AUTO=1.
                overlayController.withdrawOverlayIfAttached()
            }
            activeController = desired
            desired.attach(stateMachine.currentOrientation.value)
        }
    }

    fun currentDisplayGeometry(): DisplayGeometry = displayGeometryReader.read()

    fun currentLiveDisplayGeometry(): DisplayGeometry? = displayGeometryReader.readLive()

    fun currentDisplayOrientation(): ScreenOrientation = displayGeometryReader.currentOrientation()

    fun readSystemRotationSnapshot(): SystemRotationSnapshot = systemSettingsController.readLiveSnapshot()

    fun applyDiagnosticOrientation(target: ScreenOrientation) {
        val current = currentDisplayOrientation()
        val controller = activeController ?: standaloneRules.controller ?: diagnosticController
            ?: getControllerForEngine(settings.value.outerRotationEngine).also { it.attach(current) }
        // In rules-only standby the service exists but owns no direction on this page.
        val standby = !effectiveSettings.value.serviceDesiredEnabled &&
            stateMachine.activeForegroundOverride.value == EffectiveForegroundOverride.SystemNative
        if (standaloneRules.controller == null && (activeController == null || standby)) {
            diagnosticController = controller
            diagnosticAppliedViaActiveController = false
        } else {
            diagnosticAppliedViaActiveController =
                diagnosticController == null && activeController != null && standaloneRules.controller == null
        }
        overlayController.resetPulseForNewWindow()
        stateMachine.onDiagnosticOrientationApplied(target)
        if (current != target) {
            controller.reapplyOrientation(current, target)
        } else {
            controller.applyOrientation(target)
        }
    }

    fun yieldDiagnosticRotation() {
        diagnosticAppliedViaActiveController = false
        stateMachine.onDiagnosticYieldedToSystem()
        overlayController.withdrawOverlayIfAttached()
        (activeController ?: standaloneRules.controller ?: diagnosticController)?.yieldToSystem()
        endDiagnosticSession()
    }

    /** Restore a borrowed controller (or unowned diagnostic test write) before a new window or rule takes ownership. */
    fun endDiagnosticSession() {
        diagnosticController?.release()
        diagnosticController = null
        if (diagnosticAppliedViaActiveController) {
            diagnosticAppliedViaActiveController = false
            if (isServiceActive() &&
                !stateMachine.hasActiveManagedControl() &&
                standaloneRules.controller == null &&
                !stateMachine.activeForegroundOverride.value.suspendsFaceProbes()
            ) {
                overlayController.withdrawOverlayIfAttached()
                activeController?.yieldToSystem()
            }
        }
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

    fun freezeDiagnostics(snapshot: FrozenDiagnosticSnapshot) = diagnosticStore.freeze(snapshot)
    fun unfreezeDiagnostics() = diagnosticStore.unfreeze()
    fun clearFrozenPreview() = diagnosticStore.clearFrozenPreview()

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

    internal fun ensureLaunchableAppsLoaded() = appCatalog.ensureLoaded()
    internal fun reloadLaunchableApps(force: Boolean = true) = appCatalog.reload(force)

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
            appCatalog.evictIcons()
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
