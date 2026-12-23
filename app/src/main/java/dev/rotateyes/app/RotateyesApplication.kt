package dev.rotateyes.app

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.view.Surface
import android.view.WindowManager
import dev.rotateyes.camera.CameraAvailabilityTracker
import dev.rotateyes.camera.OneShotCameraCapture
import dev.rotateyes.core.fsm.PreconditionChecker
import dev.rotateyes.core.fsm.RotationStateMachine
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.RotationMode
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.data.SettingsRepository
import dev.rotateyes.rotation.OverlayRotationController
import dev.rotateyes.rotation.RotationController
import dev.rotateyes.rotation.SystemSettingsRotationController
import dev.rotateyes.vision.OrientationProbePipeline
import dev.rotateyes.vision.impl.LiteRtAnatomyVerifier
import dev.rotateyes.vision.impl.NcnnYuNetDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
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
 * Lightweight manual DI container shared between MainActivity, DebugScreen, TileService, and SmartRotateService.
 */
class AppContainer(private val appContext: Context) {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val settingsRepository = SettingsRepository(appContext)
    val settings: StateFlow<AppSettings> = settingsRepository.settingsFlow.stateIn(
        scope = appScope,
        started = SharingStarted.Eagerly,
        initialValue = AppSettings()
    )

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

    val systemSettingsController = SystemSettingsRotationController(appContext)
    val overlayController = OverlayRotationController(appContext)

    private var activeController: RotationController? = null

    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val keyguardManager = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

    val stateMachine = RotationStateMachine(
        scope = appScope,
        probeExecutor = probePipeline,
        rotationApplier = object : dev.rotateyes.core.fsm.RotationApplier {
            override fun applyOrientation(orientation: ScreenOrientation) {
                activeController?.applyOrientation(orientation)
            }

            override fun reapplyOrientation(actualCurrent: ScreenOrientation, desired: ScreenOrientation) {
                activeController?.reapplyOrientation(actualCurrent, desired)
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
                    syncActiveRotationController(newSettings.rotationMode)
                }
            }
        }
    }

    fun isServiceActive(): Boolean {
        val st = stateMachine.state.value
        return st != ServiceState.STOPPED && st != ServiceState.DEGRADED
    }

    fun getControllerForMode(mode: RotationMode): RotationController = when (mode) {
        RotationMode.SYSTEM_SETTINGS -> systemSettingsController
        RotationMode.OVERLAY_FORCE -> overlayController
    }

    fun attachRotationController(initialOrientation: ScreenOrientation) {
        val desired = getControllerForMode(settings.value.rotationMode)
        if (activeController != desired) {
            activeController?.release()
            activeController = desired
        }
        desired.attach(initialOrientation)
    }

    fun releaseRotationController() {
        activeController?.release()
        activeController = null
    }

    private fun syncActiveRotationController(mode: RotationMode) {
        val desired = getControllerForMode(mode)
        if (activeController != desired) {
            activeController?.release()
            activeController = desired
            desired.attach(stateMachine.currentOrientation.value)
        }
    }

    @Suppress("DEPRECATION")
    fun currentDisplayOrientation(): ScreenOrientation {
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val rot = runCatching { wm.defaultDisplay?.rotation ?: Surface.ROTATION_0 }.getOrDefault(Surface.ROTATION_0)
        return ScreenOrientation.fromSurfaceRotation(rot)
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
