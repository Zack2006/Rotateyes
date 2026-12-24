package dev.rotateyes.app

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.PowerManager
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
import dev.rotateyes.core.model.RotationMode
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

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
    val settings: StateFlow<AppSettings> = settingsRepository.settingsFlow.stateIn(
        scope = appScope,
        started = SharingStarted.Eagerly,
        initialValue = AppSettings()
    )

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

    private var lastForegroundPackage: String = ""
    private var lastForegroundCategory: WindowCategory = WindowCategory.NORMAL_APP
    private var lastObservedFoldProfile: DisplayFoldProfile = displayGeometryReader.currentFoldProfile()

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
            override fun isFrontCameraAvailable(): Boolean =
                cameraAvailabilityTracker.isFrontCameraAvailable(settings.value)
        },
        displayOrientationProvider = { currentDisplayOrientation() }
    )

    init {
        appScope.launch {
            settings.collect { newSettings ->
                stateMachine.updateSettings(newSettings)
                if (isServiceActive()) {
                    syncActiveRotationController(newSettings.outerRotationEngine)
                } else if (lastForegroundPackage.isNotEmpty()) {
                    applyStandaloneRuleForCurrentApp(lastForegroundPackage, lastForegroundCategory, newSettings)
                }
            }
        }
    }

    /**
     * Classifies this device as [DeviceFormFactor.FOLDABLE], [DeviceFormFactor.TABLET], or
     * [DeviceFormFactor.SLAB_PHONE] from OS hinge feature/sensor hardware + live display geometry.
     */
    fun currentDeviceFormFactor(geometry: DisplayGeometry = currentDisplayGeometry()): DeviceFormFactor {
        if (geometry.foldProfile != lastObservedFoldProfile) {
            lastObservedFoldProfile = geometry.foldProfile
            hasObservedFoldTransition = true
        }
        return DeviceFormFactorDetector.classify(
            hasHingeFeature = hasHardwareHingeFeature,
            hasHingeSensor = hasHardwareHingeSensor,
            hasObservedFoldTransition = hasObservedFoldTransition,
            currentGeometry = geometry
        )
    }

    /**
     * Atomically saves a per-app rule + Scheme A screen scope on [appScope] (never cancelled if the
     * user closes the dialog or immediately switches into the target game/app!), awaits DataStore
     * persistence, and commits the full updated rule maps straight into [stateMachine] and standalone
     * rule controller.
     */
    fun savePerAppRuleAndApply(
        packageName: String,
        rule: AppRotationRule,
        scope: RuleScreenScope = RuleScreenScope.BOTH,
        onCommitted: (() -> Unit)? = null
    ) {
        appScope.launch {
            val updatedRules = settings.value.perAppRules.toMutableMap().apply {
                if (rule == AppRotationRule.DEFAULT) remove(packageName) else put(packageName, rule)
            }
            val updatedScopes = settings.value.perAppRuleScopes.toMutableMap().apply {
                if (rule == AppRotationRule.DEFAULT || scope == RuleScreenScope.BOTH) {
                    remove(packageName)
                } else {
                    put(packageName, scope)
                }
            }
            val immediateSettings = settings.value.copy(
                perAppRules = updatedRules,
                perAppRuleScopes = updatedScopes
            )
            // Apply live immediately so switching to the target app within 10ms already sees the new rule
            stateMachine.updateSettings(immediateSettings, forceReapplyForeground = true)
            if (!isServiceActive() && lastForegroundPackage.isNotEmpty()) {
                applyStandaloneRuleForCurrentApp(lastForegroundPackage, lastForegroundCategory, immediateSettings)
            }
            // Persist durably to DataStore (never cancelled by dialog/screen disposal)
            settingsRepository.setPerAppRule(packageName, rule, scope)
            // Re-commit full persisted state after disk flush
            val persisted = settings.value.copy(
                perAppRules = updatedRules,
                perAppRuleScopes = updatedScopes
            )
            stateMachine.updateSettings(persisted, forceReapplyForeground = true)
            if (!isServiceActive() && lastForegroundPackage.isNotEmpty()) {
                applyStandaloneRuleForCurrentApp(lastForegroundPackage, lastForegroundCategory, persisted)
            }
            onCommitted?.invoke()
        }
    }

    fun clearAllPerAppRulesAndApply(onCommitted: (() -> Unit)? = null) {
        appScope.launch {
            val cleared = settings.value.copy(
                perAppRules = emptyMap(),
                perAppRuleScopes = emptyMap()
            )
            stateMachine.updateSettings(cleared, forceReapplyForeground = true)
            if (!isServiceActive()) {
                releaseStandaloneController()
            }
            settingsRepository.clearAllPerAppRules()
            onCommitted?.invoke()
        }
    }

    fun isServiceActive(): Boolean {
        val st = stateMachine.state.value
        return st != ServiceState.STOPPED && st != ServiceState.DEGRADED
    }

    fun getControllerForEngine(engine: OuterRotationEngine): RotationController = when (engine) {
        OuterRotationEngine.SYSTEM_COHERENT -> systemSettingsController
        OuterRotationEngine.OVERLAY_APP_ONLY -> overlayController
    }

    fun getControllerForMode(mode: RotationMode): RotationController = when (mode) {
        RotationMode.SYSTEM_SETTINGS -> systemSettingsController
        RotationMode.OVERLAY_FORCE -> overlayController
    }

    fun currentActiveBackendLabel(): String {
        val controller = activeController
            ?: standaloneController
            ?: getControllerForEngine(settings.value.outerRotationEngine)
        return controller.activeBackendLabel()
    }

    fun attachRotationController(initialOrientation: ScreenOrientation) {
        releaseStandaloneController()
        val desired = getControllerForEngine(settings.value.outerRotationEngine)
        if (activeController != desired) {
            activeController?.release()
            activeController = desired
        }
        desired.attach(initialOrientation)
    }

    fun onFoldProfileChanged(newProfile: DisplayFoldProfile) {
        if (newProfile != lastObservedFoldProfile) {
            lastObservedFoldProfile = newProfile
            hasObservedFoldTransition = true
        }
        activeController?.onFoldProfileChanged(newProfile)
        standaloneController?.onFoldProfileChanged(newProfile)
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
        val geo = currentDisplayGeometry()
        if (geo.foldProfile != lastObservedFoldProfile) {
            onFoldProfileChanged(geo.foldProfile)
        } else if (!isServiceActive() && lastForegroundPackage.isNotEmpty()) {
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
        ensureInteractiveResumeIfNeeded()
        lastForegroundPackage = packageName
        lastForegroundCategory = windowCategory
        stateMachine.onForegroundAppChanged(packageName, windowCategory)

        if (isServiceActive()) {
            releaseStandaloneController()
        } else {
            applyStandaloneRuleForCurrentApp(packageName, windowCategory)
        }
    }

    private fun applyStandaloneRuleForCurrentApp(
        packageName: String,
        windowCategory: WindowCategory,
        settingsOverride: AppSettings? = null
    ) {
        val activeSettings = settingsOverride ?: settings.value
        val rule = activeSettings.perAppRules[packageName] ?: AppRotationRule.DEFAULT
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

        // When AI service is OFF, only explicit per-app custom overrides that match the active
        // screen scope engage; DEFAULT / FOLLOW_ROTATEYES / SYSTEM_NATIVE / out-of-scope rules
        // leave the system completely untouched.
        val isStandaloneActionable = rule != AppRotationRule.DEFAULT &&
            rule != AppRotationRule.FOLLOW_ROTATEYES &&
            rule != AppRotationRule.SYSTEM_NATIVE &&
            ruleScope.matches(geometry.foldProfile)

        if (!isStandaloneActionable || packageName.isEmpty()) {
            releaseStandaloneController()
            return
        }

        // For explicit ForceFixed rules on outer/slab screen (<600dp), prefer overlayController so
        // games declaring `sensorLandscape` (e.g. Genshin Impact) obey exact Left vs Right direction!
        val controller = if (override is EffectiveForegroundOverride.ForceFixed &&
            !geometry.isLargeScreen &&
            overlayController.hasPermission()
        ) {
            overlayController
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
        overlayController.withdrawOverlayIfAttached()
        standaloneController?.release()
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
        val controller = activeController ?: getControllerForMode(settings.value.rotationMode).also {
            it.attach(currentDisplayOrientation())
        }
        controller.applyOrientation(target)
    }

    fun yieldDiagnosticRotation() {
        val controller = activeController ?: getControllerForMode(settings.value.rotationMode)
        controller.yieldToSystem()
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
