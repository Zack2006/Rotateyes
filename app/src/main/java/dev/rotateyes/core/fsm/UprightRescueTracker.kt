// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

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
 * When a dark or low-confidence probe leaves the screen misaligned and continuous sensors confirm
 * an unmistakable, stationary, non-bed, non-flat upright posture for the active tier's hold window,
 * emits a rescue trigger without opening the front camera — while strictly preserving verified
 * side-lying locks.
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
        // Only rescue stuck Rotateyes locks under KEEP_CURRENT; YIELD_TO_SYSTEM already hands
        // rotation back to Android and FALLBACK_TO_GRAVITY applies gravity directly.
        if (fallbackPolicy != FallbackPolicy.KEEP_CURRENT) {
            return true
        }
        // Physically, gravity 90°/270° with unitZ ≈ 0 is indistinguishable between a sitting
        // landscape user and a side-lying portrait reader. Zero-camera upright rescue may ONLY
        // recover a stuck non-portrait Rotateyes lock back to strictly upright PORTRAIT (0°) on
        // portrait-natural screens, never push a screen sideways or upside-down.
        if (currentIsNaturalLandscape || proposedGravity != ScreenOrientation.PORTRAIT) {
            return true
        }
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
        if (!armed ||
            !hasAppliedControl ||
            isYieldedToSystem ||
            currentIsNaturalLandscape ||
            settings.fallbackPolicy != FallbackPolicy.KEEP_CURRENT ||
            curOrient == ScreenOrientation.PORTRAIT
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
        // Tiers 3-5 preserve high-rate gyro continuity during armed recovery only when gravity
        // actually conflicts with curOrient; aligned postures release gyro to L1 sleep cleanly.
        val hasGravityConflict = gravityTarget != null && gravityTarget != curOrient
        val preserveNudge = hasGravityConflict && settings.pitchNudgeEnabled && settings.sensitivityProfile.preserveConflictGyro
        if (preserveNudge || target != null || !posture.lastKnownGravityCcwDeg.isFinite()) return true
        if (gravityTarget == null) return true
        return posture.lastKnownUnitZ >= UPRIGHT_RESCUE_MIN_UNIT_Z - 0.10f &&
            posture.lastKnownUnitZ <= UPRIGHT_RESCUE_MAX_UNIT_Z + 0.10f &&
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
        if (isFlat ||
            proposedGravity == null ||
            !continuousCcwDeg.isFinite() ||
            unitZ < UPRIGHT_RESCUE_MIN_UNIT_Z ||
            unitZ > UPRIGHT_RESCUE_MAX_UNIT_Z ||
            (proposedGravity == ScreenOrientation.REVERSE_PORTRAIT && !isRotation180Allowed)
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
        private const val UPRIGHT_RESCUE_MAX_TILT_DEG = 18f
        private const val UPRIGHT_RESCUE_MIN_UNIT_Z = -0.22f
        private const val UPRIGHT_RESCUE_MAX_UNIT_Z = 0.62f
        // Exceeds two FIFO windows even at the slowest profile, but cannot
        // let a stalled stream count a second of silence as upright evidence.
        private const val UPRIGHT_RESCUE_MAX_GAP_MS = 500L
    }
}
