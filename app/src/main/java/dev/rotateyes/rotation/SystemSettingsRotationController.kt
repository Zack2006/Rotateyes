package dev.rotateyes.rotation

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Surface
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.ScreenOrientation

data class SystemRotationSnapshot(
    val canWrite: Boolean,
    val accelerometerRotation: Int?,
    val userRotation: Int?
)

/**
 * Gentle rotation controller using [Settings.System.USER_ROTATION] with
 * [Settings.System.ACCELEROMETER_ROTATION] = 0 ONLY while actively asserting a face-verified orientation.
 *
 * Foldable & Android 13-17 (HyperOS 4.0) hardening:
 * - Tracks live [Settings.System.ACCELEROMETER_ROTATION] so foldable posture transitions
 *   (DeviceStateAutoRotateSettingController switching auto-rotate back to 1 on unfold) are
 *   detected via [needsReassert] and cleanly re-asserted.
 * - Guards against the AOSP/OEM async `freezeRotation(-1)` race when transitioning
 *   `ACCELEROMETER_ROTATION` from 1 -> 0 by writing USER_ROTATION before & after and performing
 *   a single lightweight 120ms verification write if needed.
 * - Resets per-posture saved snapshots on [onFoldProfileChanged] so folded/unfolded postures
 *   never pollute each other's saved auto-rotate preference.
 */
class SystemSettingsRotationController(
    private val context: Context,
    private val displayOrientationProvider: (() -> ScreenOrientation)? = null
) : RotationController {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var savedAutoRotate: Int? = null
    private var savedUserRotation: Int? = null
    private var desiredOrientation: ScreenOrientation? = null
    private var attached = false
    private var controlling = false
    private var passThroughActive = false
    private var hasPulsedForTarget = false
    private var pendingVerifyRunnable: Runnable? = null

    override fun hasPermission(): Boolean = Settings.System.canWrite(context)

    override fun attach(initialOrientation: ScreenOrientation) {
        if (!hasPermission()) return
        attached = true
    }

    override fun needsReassert(desiredOrientation: ScreenOrientation): Boolean {
        if (!hasPermission()) return false
        if (!controlling) return true
        val resolver = context.contentResolver
        val liveAuto = runCatching {
            Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION)
        }.getOrNull()
        val liveUserRot = runCatching {
            Settings.System.getInt(resolver, Settings.System.USER_ROTATION)
        }.getOrNull()
        if (passThroughActive) {
            return liveAuto != 1
        }
        return liveAuto != 0 || liveUserRot != desiredOrientation.surfaceRotation
    }

    override fun applyOrientation(orientation: ScreenOrientation) {
        if (!hasPermission()) return
        cancelPendingVerify()
        val resolver = context.contentResolver
        val liveAuto = runCatching {
            Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION)
        }.getOrNull()
        val liveUserRot = runCatching {
            Settings.System.getInt(resolver, Settings.System.USER_ROTATION)
        }.getOrNull()

        val wasPassThrough = passThroughActive
        passThroughActive = false
        hasPulsedForTarget = false

        if (controlling &&
            !wasPassThrough &&
            desiredOrientation == orientation &&
            liveAuto == 0 &&
            liveUserRot == orientation.surfaceRotation
        ) {
            // Already cleanly locked at desired orientation; avoid redundant SettingsProvider churn
            return
        }

        if (!controlling || liveAuto == 1) {
            if (savedAutoRotate == null) {
                savedAutoRotate = liveAuto
            }
            if (savedUserRotation == null) {
                savedUserRotation = liveUserRot
            }
            controlling = true
        }
        desiredOrientation = orientation

        runCatching {
            // Write USER_ROTATION both before and after ACCELEROMETER_ROTATION=0 to minimize race
            // against DisplayRotation.SettingsObserver / DeviceStateAutoRotateSettingController.
            Settings.System.putInt(resolver, Settings.System.USER_ROTATION, orientation.surfaceRotation)
            Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0)
            Settings.System.putInt(resolver, Settings.System.USER_ROTATION, orientation.surfaceRotation)
        }

        // When transitioning ACCELEROMETER_ROTATION 1 -> 0 (very common right after unfolding or
        // when pre-locking from pass-through), WindowManager may asynchronously run freezeRotation(-1)
        // and overwrite USER_ROTATION ~20-100ms later. Run ONE lightweight check at +120ms to re-assert.
        if (liveAuto != 0) {
            val verify = Runnable {
                pendingVerifyRunnable = null
                if (!controlling || passThroughActive || desiredOrientation != orientation || !hasPermission()) return@Runnable
                val curAuto = runCatching {
                    Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION)
                }.getOrNull()
                val curUserRot = runCatching {
                    Settings.System.getInt(resolver, Settings.System.USER_ROTATION)
                }.getOrNull()
                val liveDisplay = displayOrientationProvider?.invoke()
                if (curAuto != 0 || curUserRot != orientation.surfaceRotation) {
                    runCatching {
                        Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0)
                        Settings.System.putInt(resolver, Settings.System.USER_ROTATION, orientation.surfaceRotation)
                    }
                } else if (liveDisplay != null && liveDisplay != orientation) {
                    // SettingsProvider deduplicates identical values; toggle through liveDisplay
                    // (0 flicker) then target so WindowManager re-evaluates DisplayRotation.
                    runCatching {
                        Settings.System.putInt(resolver, Settings.System.USER_ROTATION, liveDisplay.surfaceRotation)
                        Settings.System.putInt(resolver, Settings.System.USER_ROTATION, orientation.surfaceRotation)
                    }
                }
            }
            pendingVerifyRunnable = verify
            mainHandler.postDelayed(verify, AUTO_ROTATE_TRANSITION_VERIFY_MS)
        }
    }

    override fun reapplyOrientation(
        actualCurrentOrientation: ScreenOrientation,
        desiredOrientation: ScreenOrientation
    ) {
        if (!hasPermission()) return
        val resolver = context.contentResolver
        passThroughActive = false
        if (!controlling) {
            applyOrientation(desiredOrientation)
            return
        }
        val targetChanged = this.desiredOrientation != desiredOrientation
        if (targetChanged) {
            hasPulsedForTarget = false
        }
        this.desiredOrientation = desiredOrientation
        runCatching {
            val liveAuto = runCatching {
                Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION)
            }.getOrNull()
            val storedRot = runCatching {
                Settings.System.getInt(resolver, Settings.System.USER_ROTATION)
            }.getOrNull()

            if (liveAuto != 0 || storedRot != desiredOrientation.surfaceRotation) {
                // External actor (e.g. freezeRotation(-1) or posture handoff) overwrote system state ->
                // cleanly re-assert without pulsing through actualCurrentOrientation.
                Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0)
                Settings.System.putInt(resolver, Settings.System.USER_ROTATION, desiredOrientation.surfaceRotation)
                hasPulsedForTarget = false
                return@runCatching
            }

            // USER_ROTATION is already cleanly locked at desiredOrientation (AUTO=0).
            // Pulse at most ONCE per target so portrait-locked apps (WeChat/QQ chat, Bilibili
            // portrait feed) never suffer repeated 0->90 churn that could flash a newly tapped photo!
            if (!hasPulsedForTarget && actualCurrentOrientation != desiredOrientation) {
                hasPulsedForTarget = true
                Settings.System.putInt(resolver, Settings.System.USER_ROTATION, actualCurrentOrientation.surfaceRotation)
                Settings.System.putInt(resolver, Settings.System.USER_ROTATION, desiredOrientation.surfaceRotation)
            }
        }
    }

    override fun suspendForLauncher(
        lockNatural: Boolean,
        coherentOrientation: ScreenOrientation?
    ) {
        if (lockNatural) {
            // Delegate to applyOrientation(PORTRAIT) to inherit:
            // 1) early no-op when already cleanly locked at 0° (0 SettingsProvider churn),
            // 2) USER_ROTATION=0 written before & after ACCELEROMETER_ROTATION=0,
            // 3) +120ms anti-freezeRotation(-1) verification & live-display mismatch toggle.
            applyOrientation(ScreenOrientation.PORTRAIT)
        } else if (coherentOrientation != null) {
            // Coherent mode with explicit face-verified orientation (e.g. probe finished while on Home):
            // lock USER_ROTATION cleanly without ever attaching an overlay.
            applyOrientation(coherentOrientation)
        }
        // Otherwise (lockNatural=false, coherentOrientation=null): preserve current USER_ROTATION &
        // AUTO state cleanly so Landscape App -> Recents stays natively Landscape and Portrait App -> Home/App
        // never flashes Landscape!
    }

    override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
        if (!hasPermission()) return
        cancelPendingVerify()
        val resolver = context.contentResolver
        val liveAuto = runCatching {
            Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION)
        }.getOrNull()
        val liveUserRot = runCatching {
            Settings.System.getInt(resolver, Settings.System.USER_ROTATION)
        }.getOrNull()

        if (!controlling) {
            if (savedAutoRotate == null) {
                savedAutoRotate = liveAuto
            }
            if (savedUserRotation == null) {
                savedUserRotation = liveUserRot
            }
            controlling = true
        }

        desiredOrientation = alignedOrientation
        passThroughActive = true
        hasPulsedForTarget = false

        if (liveAuto == 1 && liveUserRot == alignedOrientation.surfaceRotation) {
            return
        }

        runCatching {
            Settings.System.putInt(resolver, Settings.System.USER_ROTATION, alignedOrientation.surfaceRotation)
            Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 1)
        }
    }

    override fun forceSystemAutoRotate() {
        cancelPendingVerify()
        if (!hasPermission()) return
        val resolver = context.contentResolver
        if (!controlling) {
            if (savedAutoRotate == null) {
                savedAutoRotate = runCatching {
                    Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION)
                }.getOrNull()
            }
            if (savedUserRotation == null) {
                savedUserRotation = runCatching {
                    Settings.System.getInt(resolver, Settings.System.USER_ROTATION)
                }.getOrNull()
            }
            controlling = true
        }
        desiredOrientation = null
        passThroughActive = false
        hasPulsedForTarget = false
        runCatching {
            Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 1)
        }
    }

    override fun onFoldProfileChanged(newProfile: DisplayFoldProfile) {
        // Android's DeviceStateAutoRotateSettingController maintains independent auto-rotate state
        // per fold posture. Drop the previous posture's snapshot without writing it onto the new posture.
        cancelPendingVerify()
        controlling = false
        passThroughActive = false
        hasPulsedForTarget = false
        desiredOrientation = null
        savedAutoRotate = null
        savedUserRotation = null
    }

    override fun yieldToSystem() {
        cancelPendingVerify()
        desiredOrientation = null
        passThroughActive = false
        hasPulsedForTarget = false
        if (!controlling) return
        controlling = false
        if (!hasPermission()) {
            savedAutoRotate = null
            savedUserRotation = null
            return
        }
        val resolver = context.contentResolver
        runCatching {
            savedAutoRotate?.let {
                Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, it)
            }
        }
        savedAutoRotate = null
        savedUserRotation = null
    }

    override fun release() {
        cancelPendingVerify()
        if (!attached && !controlling) return
        val wasControlling = controlling
        val origAuto = savedAutoRotate
        val origRot = savedUserRotation
        attached = false
        controlling = false
        passThroughActive = false
        hasPulsedForTarget = false
        desiredOrientation = null
        savedAutoRotate = null
        savedUserRotation = null
        if (!wasControlling || !hasPermission()) return
        val resolver = context.contentResolver
        runCatching {
            origRot?.let {
                Settings.System.putInt(resolver, Settings.System.USER_ROTATION, it)
            }
            origAuto?.let {
                Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, it)
            }
        }
    }

    override fun activeBackendLabel(): String = if (passThroughActive) {
        "系统原生自动旋转（同向放行中 · 视频自动全屏）"
    } else {
        "系统 USER_ROTATION（原生连贯通道）"
    }

    fun readLiveSnapshot(): SystemRotationSnapshot {
        val resolver = context.contentResolver
        return SystemRotationSnapshot(
            canWrite = hasPermission(),
            accelerometerRotation = runCatching {
                Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION)
            }.getOrNull(),
            userRotation = runCatching {
                Settings.System.getInt(resolver, Settings.System.USER_ROTATION)
            }.getOrNull()
        )
    }

    private fun cancelPendingVerify() {
        pendingVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingVerifyRunnable = null
    }

    companion object {
        private const val AUTO_ROTATE_TRANSITION_VERIFY_MS = 120L
    }
}
