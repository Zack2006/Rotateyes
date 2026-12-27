// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.motion.MotionEvent

internal data class ExternalCameraReleaseDrift(
    val movedWhileBusy: Boolean,
    val postureChanged: Boolean
)

/**
 * Tracks external front-camera contention (selfie camera, video calls, KYC/face unlock),
 * own-camera handoff grace windows, and post-release recovery deadlines.
 */
internal class ExternalCameraGuard(
    private val clockMs: () -> Long
) {
    var externalCameraBusy: Boolean = false
    var movedDuringExternalCameraBusy: Boolean = false
    var cameraRecoveryAtMs: Long = 0L
    private var gravityBeforeExternalCameraBusy: ScreenOrientation? = null
    private var flatBeforeExternalCameraBusy: Boolean = false
    private var ownHandoffRetryUntilMs: Long = Long.MIN_VALUE

    val hasPendingRecovery: Boolean
        get() = cameraRecoveryAtMs != 0L

    fun resetAll() {
        externalCameraBusy = false
        movedDuringExternalCameraBusy = false
        cameraRecoveryAtMs = 0L
        gravityBeforeExternalCameraBusy = null
        flatBeforeExternalCameraBusy = false
        ownHandoffRetryUntilMs = Long.MIN_VALUE
    }

    fun resetOnScreenOff() {
        externalCameraBusy = false
        movedDuringExternalCameraBusy = false
        gravityBeforeExternalCameraBusy = null
        flatBeforeExternalCameraBusy = false
        ownHandoffRetryUntilMs = Long.MIN_VALUE
    }

    fun markOwnCameraHandoffWindow() {
        ownHandoffRetryUntilMs = clockMs() + OWN_CAMERA_HANDOFF_GRACE_MS
    }

    fun clearOwnCameraHandoffWindow() {
        ownHandoffRetryUntilMs = Long.MIN_VALUE
    }

    fun isInOwnCameraHandoff(): Boolean =
        ownHandoffRetryUntilMs != Long.MIN_VALUE && clockMs() < ownHandoffRetryUntilMs

    fun snapshotOnBusy(posture: LivePostureCache) {
        ownHandoffRetryUntilMs = Long.MIN_VALUE
        movedDuringExternalCameraBusy = false
        gravityBeforeExternalCameraBusy = posture.lastKnownGravity
        flatBeforeExternalCameraBusy = posture.lastKnownIsFlat
    }

    fun consumeReleaseDrift(
        effectiveGravityNow: ScreenOrientation?,
        posture: LivePostureCache
    ): ExternalCameraReleaseDrift {
        val movedWhileBusy = movedDuringExternalCameraBusy
        val gravityBeforeBusy = gravityBeforeExternalCameraBusy
        val flatBeforeBusy = flatBeforeExternalCameraBusy
        movedDuringExternalCameraBusy = false
        gravityBeforeExternalCameraBusy = null
        flatBeforeExternalCameraBusy = false
        val postureChanged = flatBeforeBusy != posture.lastKnownIsFlat || gravityBeforeBusy != effectiveGravityNow
        return ExternalCameraReleaseDrift(
            movedWhileBusy = movedWhileBusy,
            postureChanged = postureChanged
        )
    }

    fun armRecoveryDeadline() {
        cameraRecoveryAtMs = clockMs() + CAMERA_RELEASE_RECHECK_DELAY_MS
    }

    fun remainingRecoveryMs(): Long = (cameraRecoveryAtMs - clockMs()).coerceAtLeast(0L)

    fun clearRecovery() {
        cameraRecoveryAtMs = 0L
    }

    fun recordMotionDuringBusy(event: MotionEvent): Boolean = when (event) {
        is MotionEvent.Moving -> {
            movedDuringExternalCameraBusy = true
            true
        }
        is MotionEvent.Settled -> {
            if (event.delta3DDeg >= 10f || event.gravityBucketChanged) {
                movedDuringExternalCameraBusy = true
            }
            false
        }
        is MotionEvent.PitchNudge -> {
            movedDuringExternalCameraBusy = true
            false
        }
    }

    companion object {
        private const val CAMERA_RELEASE_RECHECK_DELAY_MS = 450L
        private const val OWN_CAMERA_HANDOFF_GRACE_MS = 600L
    }
}
