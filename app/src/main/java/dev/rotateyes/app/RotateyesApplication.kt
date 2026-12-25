// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.app

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.ContextCompat
import dev.rotateyes.camera.CameraAvailabilityTracker
import dev.rotateyes.camera.OneShotCameraCapture
import dev.rotateyes.core.display.DeviceFormFactorDetector
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.display.LauncherGuardPolicy
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.fsm.PreconditionChecker
import dev.rotateyes.core.fsm.RotationStateMachine
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.RuleScreenScope
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.core.recovery.AutoRecoveryPolicy
import dev.rotateyes.core.recovery.RecoveryAction
import dev.rotateyes.data.SettingsRepository
import dev.rotateyes.rotation.DisplayGeometryReader
import dev.rotateyes.rotation.OverlayRotationController
import dev.rotateyes.rotation.RotationController
import dev.rotateyes.rotation.SystemRotationSnapshot
import dev.rotateyes.rotation.SystemSettingsRotationController
import dev.rotateyes.service.ForegroundTrampolineActivity
import dev.rotateyes.service.LauncherGuardAccessibilityService
import dev.rotateyes.service.SmartRotateService
import dev.rotateyes.vision.OrientationProbePipeline
import dev.rotateyes.vision.impl.LiteRtAnatomyVerifier
import dev.rotateyes.vision.impl.NcnnYuNetDetector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

class RotateyesApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

/**
 * Lightweight manual DI container shared between MainActivity, DebugScreen, AppRulesScreen,
 * TileService, LauncherGuardAccessibilityService, and SmartRotateService.
 *
 * Also hosts:
 * - Zero-permission hardware form-factor detection ([currentDeviceFormFactor]) so standard slab
 *   phones automatically hide redundant inner/outer foldable controls;
 * - Zero-camera standalone per-app rule engine (with Scheme A foldable screen scope & semantic
 *   landscape-natural orientation mapping) that works even when the AI service is OFF.
 */
class AppContainer(private val appContext: Context) {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val settingsRepository = SettingsRepository(appContext)
    private val currentSettings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = currentSettings.asStateFlow()
    private val settingsLoaded = CompletableDeferred<Unit>()
    val hasLoadedSettings: Boolean get() = settingsLoaded.isCompleted

    // A tile can cold-start the process. Do not test permissions against default preferences.
    suspend fun awaitSettings(): AppSettings? = withTimeoutOrNull(2_000L) {
        settingsLoaded.await()
        settings.value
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
        anatomyVerifier = anatomyVerifier
    )

    val systemSettingsController = SystemSettingsRotationController(
        context = appContext,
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

    private var lastForegroundPackage: String = ""
    private var lastForegroundCategory: WindowCategory = WindowCategory.NORMAL_APP
    private var controllerProfile: DisplayFoldProfile = displayGeometryReader.currentFoldProfile()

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

    private val _standaloneActiveRule = MutableStateFlow<Pair<String, AppRotationRule>?>(null)
    val standaloneActiveRule: StateFlow<Pair<String, AppRotationRule>?> = _standaloneActiveRule.asStateFlow()

    @Volatile
    var onInteractiveResumeRequest: (() -> Unit)? = null

    @Volatile
    var liveSensorDiagnosticProvider: (() -> String)? = null

    fun currentSensorDiagnosticSummary(): String =
        liveSensorDiagnosticProvider?.invoke() ?: "服务未启动"

    /**
     * Belt-and-suspenders anti-freeze self-heal: whenever the screen is awake & unlocked, verifies
     * that an active SmartRotateService is not stuck in PAUSED_SCREEN_OFF, has live (non-stale)
     * sensor listeners registered, and has no stalled probe or stale camera-busy flag.
     */
    fun ensureInteractiveResumeIfNeeded() {
        if (isServiceActive() &&
            powerManager.isInteractive &&
            !keyguardManager.isKeyguardLocked
        ) {
            onInteractiveResumeRequest?.invoke()
        }
    }

    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val keyguardManager = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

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
                // Explicit user-configured per-app fixed direction (e.g. Left/Right Landscape on
                // games declaring sensorLandscape or portrait-locked apps) MUST pair the 1x1 invisible
                // overlay with USER_ROTATION whenever overlay permission is granted — on BOTH cover
                // and unfolded screens — and is immediately withdrawn upon exit!
                if (overlayController.hasPermission()) {
                    overlayController.applyForceFixedOrientation(orientation)
                    recordRuleTrace("$lastForegroundPackage → 固定${orientation.degrees}°（悬浮窗+系统设置）")
                } else {
                    activeController?.applyForceFixedOrientation(orientation)
                    recordRuleTrace("$lastForegroundPackage → 固定${orientation.degrees}°（无悬浮窗权限，仅写系统设置，部分锁定应用可能忽略）")
                }
            }

            override fun forceSystemAutoRotate() {
                if (activeController != overlayController) {
                    overlayController.withdrawOverlayIfAttached()
                }
                activeController?.forceSystemAutoRotate()
            }

            override fun yieldToSystem() {
                if (activeController != overlayController) {
                    overlayController.withdrawOverlayIfAttached()
                }
                activeController?.yieldToSystem()
            }
        },
        preconditions = object : PreconditionChecker {
            override fun isScreenInteractive(): Boolean = powerManager.isInteractive
            override fun isKeyguardLocked(): Boolean = keyguardManager.isKeyguardLocked
            override fun canEnableSystemAutoRotate(): Boolean = systemSettingsController.hasPermission()
            override fun isFrontCameraAvailable(): Boolean =
                cameraAvailabilityTracker.isFrontCameraAvailable(settings.value)
        },
        displayOrientationProvider = { currentDisplayOrientation() }
    )

    private var pendingDesiredEnabled: Boolean? = null
    private var desiredEditGeneration: Long = 0L
    private var lastTrampolineAttemptAtMs: Long = 0L
    private var lastAttemptUsedAccessibility: Boolean = false
    private var recoveryNotificationPosted: Boolean = false
    private var trampolineVerifyJob: Job? = null
    private var unlockWatchJob: Job? = null
    private var unlockRecoveryReceiver: BroadcastReceiver? = null
    private var foregroundStartWaiter: CompletableDeferred<Boolean>? = null

    @Volatile
    private var trampolineEntered: Boolean = false

    @Volatile
    var lastFgsError: String? = null
        private set

    fun markTrampolineEntered() {
        trampolineEntered = true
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

    private val _ruleTrace = MutableStateFlow("尚无规则触发")
    val ruleTrace: StateFlow<String> = _ruleTrace.asStateFlow()
    private var standaloneReassertJob: Job? = null

    fun recordRuleTrace(message: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        _ruleTrace.value = "$stamp $message"
    }

    fun recordRecoveryTrace(message: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val line = "$stamp $message"
        _recoveryTrace.value = line
        runCatching { diagPrefs.edit().putString(KEY_LAST_RECOVERY_TRACE, line).apply() }
        android.util.Log.i("RotateyesRecovery", line)
    }

    fun prepareForegroundStartWaiter(): CompletableDeferred<Boolean> {
        lastFgsError = null
        val waiter = CompletableDeferred<Boolean>()
        foregroundStartWaiter = waiter
        return waiter
    }

    suspend fun awaitForegroundStartResult(
        waiter: CompletableDeferred<Boolean>,
        timeoutMs: Long
    ): Boolean {
        if (isServiceActive()) return true
        val signaled = withTimeoutOrNull(timeoutMs) { waiter.await() }
        return signaled == true || isServiceActive()
    }

    fun notifyForegroundStartResult(success: Boolean, error: String? = null) {
        if (!success && !error.isNullOrBlank()) {
            lastFgsError = error
        } else if (success) {
            lastFgsError = null
        }
        foregroundStartWaiter?.complete(success)
        foregroundStartWaiter = null
    }

    init {
        appScope.launch {
            settingsRepository.settingsFlow.collect { rawSettings ->
                val newSettings = pendingDesiredEnabled?.let {
                    rawSettings.copy(serviceDesiredEnabled = it)
                } ?: rawSettings
                val previous = settings.value
                currentSettings.value = newSettings
                val engineChanged = previous.outerRotationEngine != newSettings.outerRotationEngine
                if (engineChanged) endDiagnosticSession()
                val active = isServiceActive()
                if (active) syncActiveRotationController(newSettings.outerRotationEngine)
                stateMachine.updateSettings(newSettings, forceReapplyForeground = engineChanged)
                if (!active && lastForegroundPackage.isNotEmpty() &&
                    (engineChanged || previous.perAppRules != newSettings.perAppRules ||
                        previous.perAppRuleScopes != newSettings.perAppRuleScopes)
                ) {
                    applyStandaloneRuleForCurrentApp(lastForegroundPackage, lastForegroundCategory)
                }
                settingsLoaded.complete(Unit)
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
        rule: AppRotationRule,
        scope: RuleScreenScope = RuleScreenScope.BOTH,
        onCommitted: (() -> Unit)? = null
    ) = saveSetting(onCommitted) { setPerAppRule(packageName, rule, scope) }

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
        val gen = ++desiredEditGeneration
        pendingDesiredEnabled = enabled
        if (currentSettings.value.serviceDesiredEnabled != enabled) {
            currentSettings.value = currentSettings.value.copy(serviceDesiredEnabled = enabled)
        }
        appScope.launch {
            try {
                settingsRepository.setServiceDesiredEnabled(enabled)
            } catch (_: IOException) {
                // Keep optimistic in-memory state if storage is temporarily unavailable.
            } finally {
                if (desiredEditGeneration == gen) {
                    pendingDesiredEnabled = null
                }
            }
        }
    }

    fun isServiceActive(): Boolean {
        val st = stateMachine.state.value
        return st != ServiceState.STOPPED && st != ServiceState.DEGRADED
    }

    fun hasPermissionsToStartService(): Boolean {
        val hasCamera = appContext.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val canRotate = settings.value.outerRotationEngine.hasRotationPermission(
            currentDisplayGeometry().isLargeScreen,
            systemSettingsController.hasPermission(),
            overlayController.hasPermission()
        )
        return hasCamera && canRotate
    }

    fun needsAutoRecoveryFastCheck(): Boolean =
        hasLoadedSettings && !isServiceActive() && settings.value.serviceDesiredEnabled

    fun onServiceStartedForeground() {
        setServiceDesiredEnabled(true)
        cancelPendingAutoRecovery()
        lastTrampolineAttemptAtMs = 0L
        lastAttemptUsedAccessibility = false
    }

    fun cancelPendingAutoRecovery() {
        trampolineVerifyJob?.cancel()
        trampolineVerifyJob = null
        unlockWatchJob?.cancel()
        unlockWatchJob = null
        recoveryNotificationPosted = false
        unregisterUnlockRecoveryReceiver()
        SmartRotateService.cancelRecoveryNotification(appContext)
    }

    private fun postRecoveryNotificationOnce() {
        if (!recoveryNotificationPosted) {
            recoveryNotificationPosted = true
            SmartRotateService.postRecoveryNotification(appContext)
        }
        SmartRotateService.requestTileRefresh(appContext)
    }

    /**
     * Multi-path recovery invoked after BOOT_COMPLETED, MY_PACKAGE_REPLACED, AccessibilityService
     * reconnect (e.g. after exiting HyperOS deep power saving), or unlock after reboot.
     */
    fun attemptAutoRecovery(reason: String) {
        if (!hasLoadedSettings) return
        val nowMs = SystemClock.elapsedRealtime()
        val liveAccessibility = LauncherGuardAccessibilityService.activeService()
        val hasAccessibility = liveAccessibility != null
        val action = AutoRecoveryPolicy.decide(
            isServiceActive = isServiceActive(),
            serviceDesiredEnabled = settings.value.serviceDesiredEnabled,
            hasRequiredPermissions = hasPermissionsToStartService(),
            isScreenInteractive = powerManager.isInteractive,
            isKeyguardLocked = keyguardManager.isKeyguardLocked,
            hasAccessibilityPrivilege = hasAccessibility,
            lastAttemptUsedAccessibility = lastAttemptUsedAccessibility,
            nowMs = nowMs,
            lastTrampolineAttemptAtMs = lastTrampolineAttemptAtMs
        )
        if (action == RecoveryAction.NOOP) return

        when (action) {
            RecoveryAction.NOOP -> Unit
            RecoveryAction.WAIT_FOR_UNLOCK -> {
                recordRecoveryTrace("$reason → 屏幕未解锁，等待解锁后自动拉起")
                registerUnlockRecoveryReceiver()
                postRecoveryNotificationOnce()
            }
            RecoveryAction.LAUNCH_SILENT_TRAMPOLINE -> {
                lastTrampolineAttemptAtMs = nowMs
                lastAttemptUsedAccessibility = hasAccessibility
                trampolineEntered = false
                unregisterUnlockRecoveryReceiver()
                unlockWatchJob?.cancel()
                unlockWatchJob = null
                val launchContext: Context = liveAccessibility ?: appContext
                val channelTag = if (hasAccessibility) "无障碍通道" else "常规通道"
                recordRecoveryTrace("$reason → 尝试经$channelTag 弹出无感跳板")
                val launched = runCatching {
                    launchContext.startActivity(ForegroundTrampolineActivity.createAutoRecoveryIntent(launchContext))
                    true
                }.getOrDefault(false)
                if (!launched) {
                    recordRecoveryTrace("$reason → 后台跳板抛出异常，已转为一键恢复通知")
                    postRecoveryNotificationOnce()
                    return
                }
                // OEM ROMs (e.g. HyperOS without "后台弹出界面") can silently drop background
                // startActivity without throwing. Verify after 2.5s if the trampoline never resumed.
                trampolineVerifyJob?.cancel()
                trampolineVerifyJob = appScope.launch {
                    delay(TRAMPOLINE_VERIFY_DELAY_MS)
                    if (!trampolineEntered && !isServiceActive() && settings.value.serviceDesiredEnabled) {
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
            }
            RecoveryAction.POST_RECOVERY_NOTIFICATION -> {
                postRecoveryNotificationOnce()
            }
        }
    }

    private fun registerUnlockRecoveryReceiver() {
        if (unlockRecoveryReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_USER_PRESENT -> {
                        unregisterUnlockRecoveryReceiver()
                        unlockWatchJob?.cancel()
                        unlockWatchJob = null
                        attemptAutoRecovery(reason = "user_present_unlock")
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        if (!keyguardManager.isKeyguardLocked) {
                            unregisterUnlockRecoveryReceiver()
                            unlockWatchJob?.cancel()
                            unlockWatchJob = null
                            attemptAutoRecovery(reason = "screen_on_unlocked")
                        } else {
                            // HyperOS biometric fast-unlock occasionally delays/omits USER_PRESENT.
                            unlockWatchJob?.cancel()
                            unlockWatchJob = appScope.launch {
                                repeat(16) {
                                    delay(300L)
                                    if (!powerManager.isInteractive || isServiceActive()) return@launch
                                    if (!keyguardManager.isKeyguardLocked) {
                                        unregisterUnlockRecoveryReceiver()
                                        attemptAutoRecovery(reason = "biometric_unlock_poll")
                                        return@launch
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatching {
            ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            unlockRecoveryReceiver = receiver
        }
    }

    private fun unregisterUnlockRecoveryReceiver() {
        val receiver = unlockRecoveryReceiver ?: return
        unlockRecoveryReceiver = null
        runCatching { appContext.unregisterReceiver(receiver) }
    }

    companion object {
        private const val TRAMPOLINE_VERIFY_DELAY_MS = 2_500L
        private const val KEY_LAST_RECOVERY_TRACE = "last_recovery_trace"
    }

    private fun getControllerForEngine(engine: OuterRotationEngine): RotationController = when (engine) {
        OuterRotationEngine.SYSTEM_COHERENT -> systemSettingsController
        OuterRotationEngine.OVERLAY_APP_ONLY -> overlayController
    }

    fun currentActiveBackendLabel(): String {
        val controller = activeController
            ?: standaloneController
            ?: getControllerForEngine(settings.value.outerRotationEngine)
        return controller.activeBackendLabel()
    }

    fun attachRotationController(initial: DisplayGeometry) {
        if (initial.foldProfile != controllerProfile) onFoldProfileChanged(initial.foldProfile)
        endDiagnosticSession()
        releaseStandaloneController()
        val desired = getControllerForEngine(settings.value.outerRotationEngine)
        if (activeController != desired) {
            activeController?.release()
            activeController = desired
        }
        desired.attach(initial.currentOrientation)
    }

    fun onFoldProfileChanged(newProfile: DisplayFoldProfile) {
        if (newProfile == controllerProfile) return
        controllerProfile = newProfile
        hasObservedFoldTransition = true
        overlayController.withdrawOverlayIfAttached()
        activeController?.onFoldProfileChanged(newProfile)
        standaloneController?.onFoldProfileChanged(newProfile)
        diagnosticController?.onFoldProfileChanged(newProfile)
        if (!isServiceActive() && lastForegroundPackage.isNotEmpty()) {
            applyStandaloneRuleForCurrentApp(lastForegroundPackage, lastForegroundCategory)
        }
    }

    /**
     * Lightweight display-config hook called by [dev.rotateyes.service.LauncherGuardAccessibilityService]
     * so folding/unfolding immediately re-evaluates Scheme A `OUTER_ONLY` / `INNER_ONLY` per-app rules
     * even when the AI face-rotation service is OFF (standalone tool mode).
     */
    fun onDisplayConfigurationChanged() {
        // SmartRotateService owns both controller and FSM handoff while active.
        if (isServiceActive()) return
        val geo = currentDisplayGeometry()
        if (geo.foldProfile != controllerProfile) {
            onFoldProfileChanged(geo.foldProfile)
        } else if (lastForegroundPackage.isNotEmpty()) {
            applyStandaloneRuleForCurrentApp(lastForegroundPackage, lastForegroundCategory)
        }
    }

    fun releaseRotationController() {
        overlayController.withdrawOverlayIfAttached()
        activeController?.release()
        activeController = null
        // If user stopped AI service while inside an app with a standalone custom rule, preserve it cleanly
        if (lastForegroundPackage.isNotEmpty()) {
            applyStandaloneRuleForCurrentApp(lastForegroundPackage, lastForegroundCategory)
        }
    }

    /**
     * Unified foreground app entrypoint invoked by [dev.rotateyes.service.LauncherGuardAccessibilityService].
     * Routes to [stateMachine] when AI face-rotation is active, or to the zero-camera standalone
     * custom-rule controller when the AI service is OFF.
     */
    fun onForegroundAppChanged(packageName: String, windowCategory: WindowCategory) {
        lastForegroundPackage = packageName
        lastForegroundCategory = windowCategory
        // Only the owner of the standalone controller may remove it. In active mode the FSM
        // can have just attached a forced overlay for the new app, which must remain in place.
        stateMachine.onForegroundAppChanged(packageName, windowCategory)
        if (isServiceActive()) {
            // Wake with the NEW package so a whitelisted app cannot trigger a stale unlock probe.
            ensureInteractiveResumeIfNeeded()
        } else {
            applyStandaloneRuleForCurrentApp(packageName, windowCategory)
        }
    }

    private fun applyStandaloneRuleForCurrentApp(
        packageName: String,
        windowCategory: WindowCategory
    ) {
        val activeSettings = settings.value
        val rule = activeSettings.perAppRules[packageName] ?: AppRotationRule.DEFAULT
        if (packageName.isEmpty() || rule == AppRotationRule.DEFAULT ||
            rule == AppRotationRule.FOLLOW_ROTATEYES || rule == AppRotationRule.SYSTEM_NATIVE
        ) {
            releaseStandaloneController()
            return
        }
        val ruleScope = activeSettings.perAppRuleScopes[packageName] ?: RuleScreenScope.BOTH
        val geometry = currentDisplayGeometry()
        val override = LauncherGuardPolicy.resolveForegroundOverride(
            rule = rule,
            windowCategory = windowCategory,
            outerPolicy = activeSettings.outerLauncherPolicy,
            innerPolicy = activeSettings.innerLauncherPolicy,
            foldProfile = geometry.foldProfile,
            ruleScope = ruleScope,
            isNaturalLandscape = geometry.isNaturalLandscape
        )

        if (!ruleScope.matches(geometry.foldProfile)) {
            releaseStandaloneController()
            return
        }
        endDiagnosticSession()

        // For explicit ForceFixed rules on BOTH outer & inner screens, pair overlayController
        // with USER_ROTATION whenever overlay permission is granted so manifest-locked games &
        // portrait apps obey reliably!
        val controller = if (override is EffectiveForegroundOverride.ForceFixed &&
            overlayController.hasPermission()
        ) {
            overlayController
        } else if (geometry.isLargeScreen) {
            systemSettingsController.takeIf { it.hasPermission() }
        } else {
            pickBestPermittedStandaloneController(activeSettings.outerRotationEngine)
        }
        if (controller == null) {
            recordRuleTrace("$packageName → 独立规则跳过（缺少系统设置/悬浮窗权限）")
            releaseStandaloneController()
            return
        }

        if (standaloneController != controller) {
            standaloneController?.release()
            standaloneController = controller
            controller.attach(currentDisplayOrientation())
        }
        _standaloneActiveRule.value = packageName to rule
        standaloneReassertJob?.cancel()
        standaloneReassertJob = null

        when (override) {
            EffectiveForegroundOverride.ForceSystemAutoRotate -> {
                controller.forceSystemAutoRotate()
                recordRuleTrace("$packageName → 独立规则(听陀螺仪)")
            }
            EffectiveForegroundOverride.LockCurrent -> {
                val cur = currentDisplayOrientation()
                controller.applyOrientation(cur)
                recordRuleTrace("$packageName → 独立规则(纯锁定 ${cur.degrees}°)")
            }
            is EffectiveForegroundOverride.ForceFixed -> {
                val target = override.orientation
                controller.applyForceFixedOrientation(target)
                val via = if (controller === overlayController) "悬浮窗+系统设置" else "仅系统设置(建议授悬浮窗)"
                recordRuleTrace("$packageName → 独立固定${target.degrees}°（$via）")
                standaloneReassertJob = appScope.launch {
                    delay(280L)
                    if (!isServiceActive() &&
                        lastForegroundPackage == packageName &&
                        standaloneController === controller &&
                        currentDisplayOrientation() != target
                    ) {
                        controller.applyForceFixedOrientation(target)
                    }
                }
            }
            else -> releaseStandaloneController()
        }
    }

    private fun pickBestPermittedStandaloneController(preferredEngine: OuterRotationEngine): RotationController? {
        val primary = getControllerForEngine(preferredEngine)
        if (primary.hasPermission()) return primary
        val secondary = when (preferredEngine) {
            OuterRotationEngine.SYSTEM_COHERENT -> overlayController
            OuterRotationEngine.OVERLAY_APP_ONLY -> systemSettingsController
        }
        return if (secondary.hasPermission()) secondary else null
    }

    private fun releaseStandaloneController() {
        standaloneReassertJob?.cancel()
        standaloneReassertJob = null
        val controller = standaloneController ?: return
        controller.release()
        standaloneController = null
        _standaloneActiveRule.value = null
    }

    private fun syncActiveRotationController(engine: OuterRotationEngine) {
        val desired = getControllerForEngine(engine)
        if (activeController != desired) {
            overlayController.withdrawOverlayIfAttached()
            activeController?.release()
            activeController = desired
            desired.attach(stateMachine.currentOrientation.value)
        }
    }

    fun currentDisplayGeometry(): DisplayGeometry = displayGeometryReader.read()

    fun currentDisplayOrientation(): ScreenOrientation = displayGeometryReader.currentOrientation()

    fun readSystemRotationSnapshot(): SystemRotationSnapshot = systemSettingsController.readLiveSnapshot()

    fun applyDiagnosticOrientation(target: ScreenOrientation) {
        val controller = activeController ?: standaloneController ?: diagnosticController
            ?: getControllerForEngine(settings.value.outerRotationEngine).also {
                it.attach(currentDisplayOrientation())
                diagnosticController = it
            }
        controller.applyOrientation(target)
    }

    fun yieldDiagnosticRotation() {
        (activeController ?: standaloneController ?: diagnosticController)?.yieldToSystem()
        endDiagnosticSession()
    }

    /** A direction test while the service is off borrows the controller only for this page. */
    fun endDiagnosticSession() {
        diagnosticController?.release()
        diagnosticController = null
    }

    fun runDebugCapture() {
        stateMachine.triggerManualProbe(
            reason = TriggerReason.MANUAL_DEBUG,
            proposedGravity = null,
            includeDebugImage = true,
            bypassCooldown = true
        )
    }
}
