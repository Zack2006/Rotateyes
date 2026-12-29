// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.OrientationScoreCard
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.model.TriggerReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

data class ProbeRequest(
    val reason: TriggerReason,
    val proposedGravityOrientation: ScreenOrientation?,
    val currentOrientation: ScreenOrientation,
    val settings: AppSettings,
    val includeDebugImage: Boolean = false,
    val isFaceUpFlat: Boolean = false,
    val allowDarkRescueBurst: Boolean = true,
    val rescueConsumed: Boolean = false,
    // Checked on the state-machine dispatcher, never from native inference or Camera2.
    val isRescueCurrent: (() -> Boolean)? = null,
    // The optional stage already has a deadline Job. Register only for its lifetime.
    val onRescueJob: ((Job?) -> Unit)? = null,
    // Hint from recent dark-room readings in this awake session to relax initial AE FPS floor
    // (e.g. 10..30 fps) so dark scenes can succeed on the first capture without reopening 4B.
    val preferLowLightExposure: Boolean = false,
    // True only when currentOrientation was actually face-verified under Rotateyes control;
    // false when yielded, in pass-through, or before first lock so 90° conflict guard never
    // protects an accidental OS AUTO=1 flash.
    val currentOrientationVerified: Boolean = true,
    // Camera2 owns the callback. A late open belongs to the originating session.
    val onCameraOpened: ((isBurst: Boolean) -> Unit)? = null,
    // Handed to the caller outside withTimeout right before transfer so timeout/cancellation still scrubs pixels.
    val onDebugPreviewCreated: ((ByteArray) -> Unit)? = null
)

internal class RescueInvalidated : CancellationException("Optional enhancement superseded")

data class ProbeExecutionResult(
    val sensorOrientationDeg: Int,
    val captureMs: Long,
    val inferMs: Long,
    val totalPasses: Int,
    val meanLuma: Float,
    val usedLowLightBoost: Boolean,
    val outcome: ProbeOutcome,
    val cameraId: String = "",
    val displayProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB,
    val isNaturalLandscape: Boolean = false,
    val orientationScores: List<OrientationScoreCard> = emptyList(),
    val debugRgbaBytes: ByteArray? = null,
    val debugWidth: Int = 0,
    val debugHeight: Int = 0,
    val usedPartialFaceExpansion: Boolean = false,
    val usedDarkRescue: Boolean = false,
    val darkRescueFrames: Int = 0,
    val darkBurstAttempted: Boolean = false,
    val darkRescueExposureMs: Float? = null,
    val darkRescueIso: Int? = null,
    val usedTwoModelFastPath: Boolean = totalPasses == 2,
    val rawSensorOrientationDeg: Int = sensorOrientationDeg,
    val activePhysicalCameraId: String? = null,
    val halRotateAndCropMode: Int? = null,
    val captureWidth: Int = 0,
    val captureHeight: Int = 0,
    val debugOrientation: ScreenOrientation? = null,
    val debugCwRotateDeg: Int? = null
)

fun interface ProbeExecutor {
    suspend fun execute(request: ProbeRequest): ProbeExecutionResult
}

interface RotationApplier {
    fun applyOrientation(orientation: ScreenOrientation)
    fun needsReassert(desiredOrientation: ScreenOrientation): Boolean = false
    fun reapplyOrientation(actualCurrent: ScreenOrientation, desired: ScreenOrientation) =
        applyOrientation(desired)
    fun suspendForLauncher(
        lockNatural: Boolean,
        coherentOrientation: ScreenOrientation? = null
    ) {}
    fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) =
        applyOrientation(alignedOrientation)
    fun applyForceFixedOrientation(orientation: ScreenOrientation) =
        applyOrientation(orientation)
    /** Strong-enforcement variant of [applyOrientation] for explicit per-app `FOLLOW_ROTATEYES` rules. */
    fun applyForceFaceOrientation(orientation: ScreenOrientation) =
        applyOrientation(orientation)
    fun needsForceFaceReassert(desiredOrientation: ScreenOrientation): Boolean =
        needsReassert(desiredOrientation)
    fun reapplyForceFaceOrientation(actualCurrent: ScreenOrientation, desired: ScreenOrientation) =
        applyForceFaceOrientation(desired)
    /** Check both the real display and the fixed backend. Null delegates verification to the FSM. */
    fun needsForceFixedReassert(orientation: ScreenOrientation): Boolean? = null
    fun reassertForceFixedOrientation(orientation: ScreenOrientation) =
        applyForceFixedOrientation(orientation)
    fun forceSystemAutoRotate() {}
    /** Enforce Android Control Center's live auto-rotate/lock state via overlay without modifying Settings.System. */
    fun forceSystemControl() = yieldToSystem()
    fun needsForceSystemControlReassert(): Boolean = false
    /** Withdraw any temporary per-app forced overlay without resetting SystemSettings. */
    fun withdrawForcedOverlay() {}
    fun yieldToSystem() {}
}

interface PreconditionChecker {
    fun isScreenInteractive(): Boolean
    fun isKeyguardLocked(): Boolean
    fun hasWindowObserver(): Boolean = false
    fun canUseFaceRule(): Boolean = hasCameraPermission()
    fun hasCameraPermission(): Boolean = true
    fun isFrontCameraAvailable(): Boolean
    suspend fun awaitOwnCameraHandoff() {}
    fun canEnableSystemAutoRotate(): Boolean = true
}

data class LivePostureTelemetry(
    val proposedGravity: ScreenOrientation?,
    val gravityCcwDeg: Float,
    val tiltFromCurrentDeg: Float,
    val unitZ: Float,
    val isFlat: Boolean,
    val isMoving: Boolean,
    val hasAppliedControl: Boolean,
    val inDarkBackoff: Boolean,
    val darkBackoffRemainingMs: Long,
    val lowConfidenceRescueArmed: Boolean,
    val uprightRescueTarget: ScreenOrientation?,
    val uprightRescueElapsedMs: Long,
    val fallbackPolicy: FallbackPolicy,
    val sensitivityProfile: SensitivityProfile,
    val darkEnhancementMode: dev.rotateyes.core.model.DarkEnhancementMode
)

internal data class SettleContext(
    val proposedGravity: ScreenOrientation?,
    val delta3DDeg: Float,
    val pitchDeltaDeg: Float,
    val isBedPosture: Boolean,
    val allowConfirmation: Boolean,
    val attempt: Int = 0,
    val isConfirmation: Boolean = false,
    val isFaceUpFlat: Boolean = false,
    val rescueConsumed: Boolean = false,
    val confirmingRescuedFace: Boolean = false,
    val isHighPitch: Boolean = false,
    val isOverheadBed: Boolean = false,
    val gravityBucketChanged: Boolean = false,
    val alreadyVerifiedSameOrientation: Boolean = false
)

internal data class FollowUpPlan(
    val totalDelayMs: Long,
    val reason: TriggerReason,
    val nextContext: SettleContext,
    val retryVisit: Long? = null,
    val sourceOutcome: ProbeOutcome? = null,
    val meanLuma: Float = 0f
)

internal sealed class DecisionAction {
    abstract val targetOrientation: ScreenOrientation
    abstract val summary: String

    data class Apply(
        override val targetOrientation: ScreenOrientation,
        override val summary: String
    ) : DecisionAction()

    data class KeepOnly(
        override val targetOrientation: ScreenOrientation,
        override val summary: String
    ) : DecisionAction()

    data class YieldToSystem(
        override val targetOrientation: ScreenOrientation,
        override val summary: String
    ) : DecisionAction()
}
