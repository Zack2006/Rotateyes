// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.ScreenOrientation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * Authoritative 4-state model for Gravity-Aligned Native Auto-Rotate Pass-Through.
 * Collapsing the former 3 separate booleans guarantees illegal combinations (such as leaving
 * flat-withheld state stale after unlock, launcher lock, or camera busy) are unrepresentable.
 */
internal enum class PassThroughMode {
    INACTIVE,
    ACTIVE,
    PRE_LOCKED,
    WITHHELD_FLAT
}

/**
 * Encapsulates live gravity/posture readings from 20 Hz sensor samples and motion settlements
 * with explicit lifecycle reset transitions across screen-off, fold, and suspended rules.
 */
internal class LivePostureCache {
    var lastKnownGravity: ScreenOrientation? = null
    var lastKnownIsFlat: Boolean = false
    var lastKnownTiltFromCurrentDeg: Float = Float.NaN
    var lastKnownGravityCcwDeg: Float = Float.NaN
    var lastKnownUnitZ: Float = 0f
    var awaitingFreshGravityHeading: Boolean = false

    fun resetAll() {
        lastKnownGravity = null
        lastKnownIsFlat = false
        lastKnownTiltFromCurrentDeg = Float.NaN
        lastKnownGravityCcwDeg = Float.NaN
        lastKnownUnitZ = 0f
        awaitingFreshGravityHeading = false
    }

    fun resetOnScreenOff() {
        lastKnownIsFlat = false
        lastKnownTiltFromCurrentDeg = Float.NaN
        lastKnownGravityCcwDeg = Float.NaN
        lastKnownUnitZ = 0f
        awaitingFreshGravityHeading = false
    }

    fun resetOnFold(proposedGravity: ScreenOrientation?, clearGravityAndFlat: Boolean) {
        if (clearGravityAndFlat) {
            lastKnownGravity = proposedGravity
            lastKnownIsFlat = false
        }
        lastKnownTiltFromCurrentDeg = Float.NaN
        lastKnownGravityCcwDeg = Float.NaN
        lastKnownUnitZ = 0f
        awaitingFreshGravityHeading = false
    }

    fun clearSuspendedMotion() {
        lastKnownGravity = null
        lastKnownIsFlat = false
        lastKnownTiltFromCurrentDeg = Float.NaN
        lastKnownGravityCcwDeg = Float.NaN
        lastKnownUnitZ = 0f
        awaitingFreshGravityHeading = false
    }

    fun updateLiveSample(
        tiltFromCurrentDeg: Float,
        isFlat: Boolean,
        proposedGravity: ScreenOrientation?,
        continuousCcwDeg: Float,
        unitZ: Float
    ) {
        lastKnownIsFlat = isFlat
        lastKnownUnitZ = if (unitZ.isFinite()) unitZ.coerceIn(-1f, 1f) else 0f
        if (isFlat) {
            // Clear stale pre-desk gravity so flat-desk probes or transitions never inherit an old bucket.
            lastKnownGravity = null
            lastKnownTiltFromCurrentDeg = Float.NaN
            lastKnownGravityCcwDeg = Float.NaN
            awaitingFreshGravityHeading = true
        } else {
            lastKnownTiltFromCurrentDeg = tiltFromCurrentDeg
            lastKnownGravityCcwDeg = continuousCcwDeg
            if (continuousCcwDeg.isFinite() || tiltFromCurrentDeg.isFinite()) {
                awaitingFreshGravityHeading = false
            }
            if (proposedGravity != null) {
                lastKnownGravity = proposedGravity
            }
        }
    }

    fun updateSettledOrNudge(isFlat: Boolean, proposedGravity: ScreenOrientation?) {
        lastKnownIsFlat = isFlat
        if (isFlat) {
            lastKnownGravity = null
            lastKnownTiltFromCurrentDeg = Float.NaN
            lastKnownGravityCcwDeg = Float.NaN
            awaitingFreshGravityHeading = true
        } else if (proposedGravity != null) {
            lastKnownGravity = proposedGravity
            if (lastKnownGravityCcwDeg.isNaN()) {
                lastKnownTiltFromCurrentDeg = Float.NaN
            }
        }
    }
}

/**
 * Owns Gravity-Aligned Native Auto-Rotate Pass-Through eligibility, live tilt pre-lock checks,
 * and synchronized StateFlow publication.
 */
internal class PassThroughGuard {
    private val _isActive = MutableStateFlow(false)
    val isActiveFlow: StateFlow<Boolean> = _isActive.asStateFlow()

    var mode: PassThroughMode = PassThroughMode.INACTIVE
        private set

    val isActive: Boolean get() = mode == PassThroughMode.ACTIVE
    val isPreLocked: Boolean get() = mode == PassThroughMode.PRE_LOCKED
    val canResumeOnSettle: Boolean
        get() = mode == PassThroughMode.PRE_LOCKED || mode == PassThroughMode.WITHHELD_FLAT

    fun setMode(newMode: PassThroughMode) {
        mode = newMode
        _isActive.value = newMode == PassThroughMode.ACTIVE
    }

    fun clear() = setMode(PassThroughMode.INACTIVE)

    /**
     * Returns true only when pass-through is allowed by user policy, foreground rule, display
     * natural orientation, engine mode, and WRITE_SETTINGS permission (independent of momentary
     * tilt/flatness). Used so policy-prohibited modes (e.g. explicit `FOLLOW_ROTATEYES` or compact
     * `OVERLAY_APP_ONLY`) never enter [PassThroughMode.PRE_LOCKED] or tear down forced overlays.
     */
    fun isPolicyPermitted(
        targetOrientation: ScreenOrientation,
        activeSettings: AppSettings,
        isExplicitFaceRuleActive: Boolean,
        activeOverride: EffectiveForegroundOverride,
        currentIsNaturalLandscape: Boolean,
        canEnableSystemAutoRotate: Boolean,
        currentIsLargeScreen: Boolean = false,
        isHomeDesktop: Boolean = false
    ): Boolean {
        if (!activeSettings.gravityAlignedPassThroughEnabled) return false
        // Explicit per-app FOLLOW_ROTATEYES rules must strictly enforce via overlay so locked apps
        // (WeChat, Bilibili, Genshin, etc.) never snap back when releasing to native AUTO=1.
        if (isExplicitFaceRuleActive) return false
        // OVERLAY_APP_ONLY on compact displays explicitly requests 1x1 overlay enforcement over
        // locked apps; enabling native AUTO=1 would remove the overlay and snap apps back.
        if (activeSettings.outerRotationEngine == dev.rotateyes.core.model.OuterRotationEngine.OVERLAY_APP_ONLY &&
            !currentIsLargeScreen
        ) {
            return false
        }
        // Never enable AUTO=1 on Home Desktop.
        if (isHomeDesktop) return false
        if (activeOverride != EffectiveForegroundOverride.None &&
            activeOverride != EffectiveForegroundOverride.LauncherWithdrawOverlayOnly
        ) {
            return false
        }
        // Android WindowOrientationListener rejects mUpsideDownRotation under native AUTO=1
        // (ROTATION_180 on portrait-natural screens, ROTATION_90 on landscape-natural screens).
        val isUpsideDown = if (currentIsNaturalLandscape) {
            targetOrientation == ScreenOrientation.LANDSCAPE
        } else {
            targetOrientation == ScreenOrientation.REVERSE_PORTRAIT
        }
        if (isUpsideDown) {
            return false
        }
        // Overlay-only access cannot enable native auto-rotate. Do not report a
        // pass-through or reattach a fallback overlay on Home in that case.
        return canEnableSystemAutoRotate
    }

    fun canUse(
        targetOrientation: ScreenOrientation,
        currentOrientation: ScreenOrientation,
        proposedGravity: ScreenOrientation?,
        isFlatPosture: Boolean,
        activeSettings: AppSettings,
        posture: LivePostureCache,
        isExplicitFaceRuleActive: Boolean,
        activeOverride: EffectiveForegroundOverride,
        currentIsNaturalLandscape: Boolean,
        canEnableSystemAutoRotate: Boolean,
        isBedOrHighPitch: Boolean = false,
        currentIsLargeScreen: Boolean = false,
        isHomeDesktop: Boolean = false
    ): Boolean {
        if (!isPolicyPermitted(
                targetOrientation = targetOrientation,
                activeSettings = activeSettings,
                isExplicitFaceRuleActive = isExplicitFaceRuleActive,
                activeOverride = activeOverride,
                currentIsNaturalLandscape = currentIsNaturalLandscape,
                canEnableSystemAutoRotate = canEnableSystemAutoRotate,
                currentIsLargeScreen = currentIsLargeScreen,
                isHomeDesktop = isHomeDesktop
            )
        ) {
            return false
        }
        if (isFlatPosture || isBedOrHighPitch || posture.awaitingFreshGravityHeading) return false
        if (abs(posture.lastKnownUnitZ) >= PASS_THROUGH_MAX_ABS_UNIT_Z ||
            posture.lastKnownUnitZ <= PASS_THROUGH_BED_UNIT_Z
        ) {
            return false
        }
        if (proposedGravity == null || proposedGravity != targetOrientation) return false
        // Never enable native AUTO=1 when the phone is tilted sideways or when only a tilt
        // reading from a DIFFERENT orientation exists without a continuous CCW heading.
        val tiltFromTargetDeg = when {
            posture.lastKnownGravityCcwDeg.isFinite() ->
                ScreenOrientation.angularDistance(posture.lastKnownGravityCcwDeg, targetOrientation.degrees.toFloat())
            targetOrientation == currentOrientation && posture.lastKnownTiltFromCurrentDeg.isFinite() ->
                posture.lastKnownTiltFromCurrentDeg
            posture.lastKnownTiltFromCurrentDeg.isFinite() ->
                Float.POSITIVE_INFINITY
            else -> 0f
        }
        return tiltFromTargetDeg < PASS_THROUGH_RESUME_MAX_TILT_DEG
    }

    fun shouldPreLock(
        isFlat: Boolean,
        unitZ: Float,
        tiltFromCurrentDeg: Float,
        isDeviceMoving: Boolean
    ): Boolean = isFlat ||
        abs(unitZ) >= PASS_THROUGH_PRELOCK_ABS_UNIT_Z ||
        unitZ <= PASS_THROUGH_PRELOCK_BED_UNIT_Z ||
        tiltFromCurrentDeg >= PASS_THROUGH_PRELOCK_TILT_DEG ||
        (isDeviceMoving && tiltFromCurrentDeg >= PASS_THROUGH_FAST_PRELOCK_TILT_DEG)

    companion object {
        internal const val PASS_THROUGH_PRELOCK_TILT_DEG = 26f
        internal const val PASS_THROUGH_RESUME_MAX_TILT_DEG = 20f
        internal const val PASS_THROUGH_FAST_PRELOCK_TILT_DEG = 16f
        internal const val PASS_THROUGH_MAX_ABS_UNIT_Z = 0.68f
        internal const val PASS_THROUGH_PRELOCK_ABS_UNIT_Z = 0.72f
        internal const val PASS_THROUGH_BED_UNIT_Z = -0.65f
        internal const val PASS_THROUGH_PRELOCK_BED_UNIT_Z = -0.72f
    }
}
