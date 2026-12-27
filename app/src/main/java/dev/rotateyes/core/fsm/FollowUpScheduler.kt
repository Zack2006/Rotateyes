// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.TriggerReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Owns delayed follow-up rechecks (confirmation, retries, fold/camera recovery) and
 * unlock-deferral timers for [RotationStateMachine].
 */
internal class FollowUpScheduler(
    private val scope: CoroutineScope,
    private val clockMs: () -> Long
) {
    private var followUpJob: Job? = null
    var scheduledFollowUp: FollowUpPlan? = null

    // Keep the request until the camera has actually completed it. An external
    // camera can interrupt either the settling window or the capture itself.
    var pendingUnlockRecheck: Boolean = false
    private var unlockDeferJob: Job? = null
    private var unlockDeferDeadlineMs: Long = 0L
    var unlockDeferProposedGravity: ScreenOrientation? = null
        private set

    val isFollowUpActive: Boolean
        get() = followUpJob?.isActive == true

    val hasActiveUnlockDeferTimer: Boolean
        get() = unlockDeferJob != null

    fun cancelFollowUp() {
        followUpJob?.cancel()
        followUpJob = null
        scheduledFollowUp = null
    }

    fun scheduleFollowUp(
        plan: FollowUpPlan,
        delayMs: Long,
        isObsolete: (FollowUpPlan) -> Boolean,
        onObsolete: () -> Unit,
        onEnterRechecking: () -> Unit,
        isStillRechecking: () -> Boolean,
        onFire: (FollowUpPlan) -> Unit
    ) {
        cancelFollowUp()
        // The app may have changed during the cooldown, before this timer existed.
        if (isObsolete(plan)) {
            onObsolete()
            return
        }
        scheduledFollowUp = plan
        onEnterRechecking()
        followUpJob = scope.launch {
            delay(delayMs)
            scheduledFollowUp = null
            if (!isStillRechecking()) return@launch
            onFire(plan)
        }
    }

    fun scheduleCalibration(
        reason: TriggerReason,
        gravity: ScreenOrientation?,
        delayMs: Long,
        isObsolete: (FollowUpPlan) -> Boolean,
        onObsolete: () -> Unit,
        onEnterRechecking: () -> Unit,
        isStillRechecking: () -> Boolean,
        onFire: (FollowUpPlan) -> Unit
    ) {
        val plan = FollowUpPlan(
            totalDelayMs = delayMs,
            reason = reason,
            nextContext = SettleContext(
                proposedGravity = gravity,
                delta3DDeg = 0f,
                pitchDeltaDeg = 0f,
                isBedPosture = false,
                allowConfirmation = false
            )
        )
        scheduleFollowUp(
            plan = plan,
            delayMs = delayMs,
            isObsolete = isObsolete,
            onObsolete = onObsolete,
            onEnterRechecking = onEnterRechecking,
            isStillRechecking = isStillRechecking,
            onFire = onFire
        )
    }

    fun scheduleCooldownDeferredDrain(
        remainingMs: Long,
        onEnterCooldown: () -> Unit,
        onExpired: () -> Unit
    ) {
        cancelFollowUp()
        onEnterCooldown()
        followUpJob = scope.launch {
            if (remainingMs > 0L) delay(remainingMs)
            onExpired()
        }
    }

    fun scheduleUnlockDeferral(
        proposedGravity: ScreenOrientation?,
        deferIfMovingDelayMs: Long,
        isDeviceMoving: () -> Boolean,
        isExternalCameraBusy: () -> Boolean,
        resolveLastKnownGravity: () -> ScreenOrientation?,
        onReadyToProbe: (targetGravity: ScreenOrientation?) -> Unit
    ) {
        pendingUnlockRecheck = true
        unlockDeferProposedGravity = proposedGravity
        val deadline = clockMs() + UNLOCK_DEFER_FALLBACK_MS
        unlockDeferDeadlineMs = deadline
        unlockDeferJob = scope.launch {
            delay(deferIfMovingDelayMs)
            if (!pendingUnlockRecheck) return@launch
            if (isDeviceMoving()) {
                val remaining = (unlockDeferDeadlineMs - clockMs()).coerceAtLeast(0L)
                if (remaining > 0L) delay(remaining)
            }
            if (!pendingUnlockRecheck) return@launch
            val targetGravity = resolveLastKnownGravity() ?: unlockDeferProposedGravity
            unlockDeferDeadlineMs = 0L
            unlockDeferProposedGravity = null
            unlockDeferJob = null
            if (isExternalCameraBusy()) {
                // Keep pendingUnlockRecheck armed so onExternalCameraBusyChanged(false)
                // runs UNLOCK_RECHECK once the camera is actually free, without clobbering
                // the camera-busy report or spawning retries during an active call/selfie.
                return@launch
            }
            pendingUnlockRecheck = false
            onReadyToProbe(targetGravity)
        }
    }

    fun cancelUnlockDeferral() {
        pendingUnlockRecheck = false
        unlockDeferDeadlineMs = 0L
        unlockDeferProposedGravity = null
        unlockDeferJob?.cancel()
        unlockDeferJob = null
    }

    companion object {
        private const val UNLOCK_DEFER_FALLBACK_MS = 550L
    }
}
