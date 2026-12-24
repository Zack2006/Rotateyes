package dev.rotateyes.app

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import dev.rotateyes.camera.CameraAvailabilityTracker
import dev.rotateyes.camera.OneShotCameraCapture
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.display.LauncherGuardPolicy
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.fsm.PreconditionChecker
import dev.rotateyes.core.fsm.RotationStateMachine
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.RotationMode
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
 * Also hosts the zero-camera standalone per-app rule engine so custom app orientation rules
 * (e.g. force a game into Left Landscape, lock current orientation, or force gyroscope) work
 * seamlessly even when the AI face-rotation service is turned OFF.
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

    private val _standaloneActiveRule = MutableStateFlow<Pair<String, AppRotationRule>?>(null)
    val standaloneActiveRule: StateFlow<Pair<String, AppRotationRule>?> = _standaloneActiveRule.asStateFlow()

    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val keyguardManager = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

    val stateMachine = RotationStateMachine(
        scope = appScope,
        probeExecutor = probePipeline,
        rotationApplier = object : dev.rotateyes.core.fsm.RotationApplier {
            override fun applyOrientation(orientation: ScreenOrientation) {
                activeController?.applyOrientation(orientation)
            }

            override fun needsReassert(desiredOrientation: ScreenOrientation): Boolean {
                return activeController?.needsReassert(desiredOrientation) ?: false
            }

            override fun reapplyOrientation(actualCurrent: ScreenOrientation, desired: ScreenOrientation) {
                activeController?.reapplyOrientation(actualCurrent, desired)
            }

            override fun suspendForLauncher(
                lockNatural: Boolean,
                coherentOrientation: ScreenOrientation?
            ) {
                activeController?.suspendForLauncher(lockNatural, coherentOrientation)
            }

            override fun forceSystemAutoRotate() {
                activeController?.forceSystemAutoRotate()
            }

            override fun yieldToSystem() {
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
                    applyStandaloneRuleForCurrentApp(lastForegroundPackage, lastForegroundCategory)
                }
            }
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
        activeController?.onFoldProfileChanged(newProfile)
        standaloneController?.onFoldProfileChanged(newProfile)
    }

    fun releaseRotationController() {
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
        stateMachine.onForegroundAppChanged(packageName, windowCategory)

        if (isServiceActive()) {
            releaseStandaloneController()
        } else {
            applyStandaloneRuleForCurrentApp(packageName, windowCategory)
        }
    }

    private fun applyStandaloneRuleForCurrentApp(packageName: String, windowCategory: WindowCategory) {
        val activeSettings = settings.value
        val rule = activeSettings.perAppRules[packageName] ?: AppRotationRule.DEFAULT
        val override = LauncherGuardPolicy.resolveForegroundOverride(
            rule = rule,
            windowCategory = windowCategory,
            outerPolicy = activeSettings.outerLauncherPolicy,
            innerPolicy = activeSettings.innerLauncherPolicy,
            foldProfile = currentDisplayGeometry().foldProfile
        )

        // When AI service is OFF, only explicit per-app custom overrides engage; DEFAULT / FOLLOW_ROTATEYES /
        // SYSTEM_NATIVE / Launcher guards leave the system completely untouched.
        val isStandaloneActionable = rule != AppRotationRule.DEFAULT &&
            rule != AppRotationRule.FOLLOW_ROTATEYES &&
            rule != AppRotationRule.SYSTEM_NATIVE

        if (!isStandaloneActionable || packageName.isEmpty()) {
            releaseStandaloneController()
            return
        }

        val controller = pickBestPermittedStandaloneController(activeSettings.outerRotationEngine)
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
            is EffectiveForegroundOverride.ForceFixed -> controller.applyOrientation(override.orientation)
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
        standaloneController?.release()
        standaloneController = null
        _standaloneActiveRule.value = null
    }

    private fun syncActiveRotationController(engine: OuterRotationEngine) {
        val desired = getControllerForEngine(engine)
        if (activeController != desired) {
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
