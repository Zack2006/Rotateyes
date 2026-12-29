// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.ScreenOrientation

internal data class UprightRescueTrigger(
    val target: ScreenOrientation,
    val tiltFromTargetDeg: Float,
    val liveDisplay: ScreenOrientation?
)

/**
 * Tracks zero-camera dark/low-confidence stuck-orientation self-rescue ("暗光低置信度防烂尾兜底").
 * When a dark/low-confidence probe or accidental 180° flip leaves a Rotateyes-owned screen
 * misaligned against unmistakable, stationary upright gravity (including normal reclined reading
 * down to unitZ = -0.68), emits a rescue trigger without opening the front camera — while strictly
 * preserving verified side-lying locks and yielded system settings.
 */
internal class UprightRescueTracker(
    private val clockMs: () -> Long
) {
    var armed: Boolean = false
        private set
    var target: ScreenOrientation? = null
        private set
    private var sinceMs: Long = 0L
    private var sampleCount: Int = 0
    private var lastSampleMs: Long = 0L

    fun arm() {
        armed = true
        resetProgress()
    }

    fun disarm() {
        armed = false
        resetProgress()
    }

    fun resetProgress() {
        target = null
        sinceMs = 0L
        sampleCount = 0
        lastSampleMs = 0L
    }

    fun elapsedMs(now: Long): Long =
        if (armed && sinceMs > 0L && target != null) {
            (now - sinceMs).coerceAtLeast(0L)
        } else {
            0L
        }

    /**
     * Pure in-memory guard mirroring policy vetoes so blocked postures never spin on
     * Binder/Display IPC or pin L2 sensors awake needlessly.
     */
    fun isBlockedByPolicy(
        currentIsNaturalLandscape: Boolean,
        curOrient: ScreenOrientation,
        hasAppliedControl: Boolean,
        isYieldedToSystem: Boolean,
        fallbackPolicy: FallbackPolicy,
        proposedGravity: ScreenOrientation
    ): Boolean {
        // Never hijack control back from Android once Rotateyes has yielded to system settings
        // (e.g. System Rotation Lock AUTO=0 Portrait must remain strictly respected on face miss).
        if (!hasAppliedControl || isYieldedToSystem) {
            return true
        }
        // Physically, gravity 90°/270° (portrait-natural) or 0°/180° (landscape-natural) with
        // unitZ ≈ 0 is indistinguishable between a sitting landscape user and a side-lying portrait
        // reader. Zero-camera upright rescue may ONLY recover a stuck non-upright Rotateyes lock
        // back to the display's semantic upright portrait, never push a screen sideways or upside-down.
        val uprightPortrait = DisplayGeometry.naturalUprightPortrait(currentIsNaturalLandscape)
        if (proposedGravity != uprightPortrait || curOrient == uprightPortrait) {
            return true
        }
        // Under KEEP_CURRENT, any armed non-upright stuck lock rescues to upright portrait.
        // Under YIELD_TO_SYSTEM / FALLBACK_TO_GRAVITY, rescue still operates if Rotateyes holds
        // active control (e.g., stuck at 180° upside-down or held after an inconclusive probe)
        // so the user is never stranded upside-down or sideways while holding the phone upright.
        return false
    }

    // A miss can remain armed for minutes while reading at an angle. Keep the
    // original high-rate vote window and a margin wider than the L1 wake angle.
    // Only the monitor may actually enter cruise, after its own stillness checks.
    fun needsHighRateSampling(
        posture: LivePostureCache,
        currentIsNaturalLandscape: Boolean,
        curOrient: ScreenOrientation,
        hasAppliedControl: Boolean,
        isYieldedToSystem: Boolean,
        settings: AppSettings
    ): Boolean {
        val uprightPortrait = DisplayGeometry.naturalUprightPortrait(currentIsNaturalLandscape)
        if (!armed ||
            !hasAppliedControl ||
            isYieldedToSystem ||
            curOrient == uprightPortrait
        ) {
            return false
        }
        val gravityTarget = posture.lastKnownGravity
        if (gravityTarget != null && isBlockedByPolicy(
                currentIsNaturalLandscape = currentIsNaturalLandscape,
                curOrient = curOrient,
                hasAppliedControl = hasAppliedControl,
                isYieldedToSystem = isYieldedToSystem,
                fallbackPolicy = settings.fallbackPolicy,
                proposedGravity = gravityTarget
            )
        ) {
            return false
        }
        // Only keep L2 high-rate sampling when actively converging toward upright portrait rescue.
        if (target != null || !posture.lastKnownGravityCcwDeg.isFinite()) return true
        if (gravityTarget == null) return false
        return posture.lastKnownUnitZ >= UPRIGHT_RESCUE_MIN_UNIT_Z - 0.08f &&
            posture.lastKnownUnitZ <= UPRIGHT_RESCUE_MAX_UNIT_Z + 0.08f &&
            ScreenOrientation.angularDistance(posture.lastKnownGravityCcwDeg, gravityTarget.degrees.toFloat()) <=
            UPRIGHT_RESCUE_MAX_TILT_DEG + 8f
    }

    /**
     * Evaluates one live gravity sample. Rejects geometry- and policy-ineligible samples BEFORE
     * calling [isScreenUnlocked] or [liveDisplayProvider] to avoid unnecessary Binder/Display IPC.
     */
    fun evaluateSample(
        isActiveIdle: Boolean,
        isDeviceMoving: Boolean,
        externalCameraBusy: Boolean,
        suspendsFaceProbes: Boolean,
        hasActiveFollowUp: Boolean,
        isFlat: Boolean,
        proposedGravity: ScreenOrientation?,
        continuousCcwDeg: Float,
        unitZ: Float,
        isRotation180Allowed: Boolean,
        currentIsNaturalLandscape: Boolean,
        curOrient: ScreenOrientation,
        hasAppliedControl: Boolean,
        isYieldedToSystem: Boolean,
        settings: AppSettings,
        isScreenUnlocked: () -> Boolean,
        liveDisplayProvider: (() -> ScreenOrientation)?
    ): UprightRescueTrigger? {
        if (!armed) return null
        if (!isActiveIdle || isDeviceMoving || externalCameraBusy || suspendsFaceProbes || hasActiveFollowUp) {
            resetProgress()
            return null
        }
        val disallowed = DisplayGeometry.disallowedOrientation(
            allowReversePortraitSetting = isRotation180Allowed && !currentIsNaturalLandscape ||
                (settings.allowReversePortrait),
            isNaturalLandscape = currentIsNaturalLandscape
        )
        if (isFlat ||
            proposedGravity == null ||
            !continuousCcwDeg.isFinite() ||
            unitZ < UPRIGHT_RESCUE_MIN_UNIT_Z ||
            unitZ > UPRIGHT_RESCUE_MAX_UNIT_Z ||
            proposedGravity == disallowed
        ) {
            resetProgress()
            return null
        }
        val tiltFromTarget = ScreenOrientation.angularDistance(continuousCcwDeg, proposedGravity.degrees.toFloat())
        // Reject geometry- and policy-ineligible samples before calling PowerManager, KeyguardManager or Display.
        if (tiltFromTarget > UPRIGHT_RESCUE_MAX_TILT_DEG ||
            isBlockedByPolicy(
                currentIsNaturalLandscape = currentIsNaturalLandscape,
                curOrient = curOrient,
                hasAppliedControl = hasAppliedControl,
                isYieldedToSystem = isYieldedToSystem,
                fallbackPolicy = settings.fallbackPolicy,
                proposedGravity = proposedGravity
            ) ||
            !isScreenUnlocked()
        ) {
            resetProgress()
            return null
        }
        val liveDisplay = liveDisplayProvider?.invoke()
        val needsCorrection = curOrient != proposedGravity || (liveDisplay != null && liveDisplay != proposedGravity)
        if (!needsCorrection) {
            disarm()
            return null
        }

        val now = clockMs()
        val gap = now - lastSampleMs
        lastSampleMs = now
        if (target != proposedGravity || gap !in 0L..UPRIGHT_RESCUE_MAX_GAP_MS) {
            target = proposedGravity
            sinceMs = now
            sampleCount = 1
            return null
        }
        sampleCount++
        val holdMs = settings.sensitivityProfile.uprightRescueHoldMs
        val minSamples = (holdMs / 200L).toInt().coerceAtLeast(4)
        if ((now - sinceMs) < holdMs || sampleCount < minSamples) {
            return null
        }

        disarm()
        return UprightRescueTrigger(
            target = proposedGravity,
            tiltFromTargetDeg = tiltFromTarget,
            liveDisplay = liveDisplay
        )
    }

    companion object {
        private const val UPRIGHT_RESCUE_MAX_TILT_DEG = 20f
        // Covers normal upright & reclined holding in bed (uZ down to -0.68, ~43° pitch)
        // while still excluding overhead lying (uZ < -0.75).
        private const val UPRIGHT_RESCUE_MIN_UNIT_Z = -0.68f
        private const val UPRIGHT_RESCUE_MAX_UNIT_Z = 0.65f
        // Exceeds two FIFO windows even at the slowest profile, but cannot
        // let a stalled stream count a second of silence as upright evidence.
        private const val UPRIGHT_RESCUE_MAX_GAP_MS = 500L
    }
}
