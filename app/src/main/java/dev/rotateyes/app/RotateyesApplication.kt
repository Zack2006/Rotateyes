// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.app

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.PowerManager
import android.widget.Toast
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
import dev.rotateyes.data.SettingsRepository
import dev.rotateyes.rotation.DisplayGeometryReader
import dev.rotateyes.rotation.OverlayRotationController
import dev.rotateyes.rotation.RotationController
import dev.rotateyes.rotation.SystemRotationSnapshot
import dev.rotateyes.rotation.SystemSettingsRotationController
import dev.rotateyes.vision.OrientationProbePipeline
import dev.rotateyes.vision.impl.LiteRtAnatomyVerifier
import dev.rotateyes.vision.impl.NcnnYuNetDetector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
                // Explicit user-configured per-app fixed direction (e.g. Genshin Impact Left/Right
                // Landscape) must override Android games declaring `sensorLandscape` / `portrait`.
                // Escalate to overlayController ONLY inside that explicit app on outer/slab screens
                // (<600dp) when overlay permission is granted; immediately withdrawn upon exit!
                if (overlayController.hasPermission() && !currentDisplayGeometry().isLargeScreen) {
                    overlayController.applyForceFixedOrientation(orientation)
                } else {
                    activeController?.applyOrientation(orientation)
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

    init {
        appScope.launch {
            settingsRepository.settingsFlow.collect { newSettings ->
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

    fun isServiceActive(): Boolean {
        val st = stateMachine.state.value
        return st != ServiceState.STOPPED && st != ServiceState.DEGRADED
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

        // For explicit ForceFixed rules on outer/slab screen (<600dp), prefer overlayController so
        // games declaring `sensorLandscape` (e.g. Genshin Impact) obey exact Left vs Right direction!
        val controller = if (override is EffectiveForegroundOverride.ForceFixed &&
            !geometry.isLargeScreen &&
            overlayController.hasPermission()
        ) {
            overlayController
        } else if (geometry.isLargeScreen) {
            systemSettingsController.takeIf { it.hasPermission() }
        } else {
            pickBestPermittedStandaloneController(activeSettings.outerRotationEngine)
        }
        if (controller == null) {
            releaseStandaloneController()
            return
        }

        if (standaloneController != controller) {
            standaloneController?.release()
            standaloneController = controller
            controller.attach(currentDisplayOrientation())
        }
        _standaloneActiveRule.value = packageName to rule

        when (override) {
            EffectiveForegroundOverride.ForceSystemAutoRotate -> controller.forceSystemAutoRotate()
            EffectiveForegroundOverride.LockCurrent -> controller.applyOrientation(currentDisplayOrientation())
            is EffectiveForegroundOverride.ForceFixed -> controller.applyForceFixedOrientation(override.orientation)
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
