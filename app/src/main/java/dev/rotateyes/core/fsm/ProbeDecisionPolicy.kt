// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.core.motion.MotionTriggerPolicy
import kotlin.math.abs

internal data class DecisionEvaluation(
    val action: DecisionAction,
    val isInconclusiveConfirm: Boolean,
    val preserveRescuedReport: Boolean,
    val isVerifiedAxisAmbiguous180: Boolean,
    val isStationarySideLyingMiss: Boolean,
    val willRetryBrightNoFace: Boolean
)

/**
 * Pure stateless decision & follow-up policy extracted from [RotationStateMachine].
 * Preserves side-lying / confirm / retry protection while guaranteeing that a stale,
 * unverified, or contradicting-upright lock (e.g. stuck 180° upside-down or sideways while
 * holding the phone upright) can NEVER trap the user under KeepOnly.
 */
internal object ProbeDecisionPolicy {

    private const val HIGH_CONFIDENCE_DARK_BURST_MAX_ROLL_DEG = 15f
    private const val HIGH_CONFIDENCE_DARK_BURST_MIN_MARGIN = 0.30f

    fun evaluate(
        reason: TriggerReason,
        isDebug: Boolean,
        execResult: ProbeExecutionResult,
        curOrientation: ScreenOrientation,
        proposedGravity: ScreenOrientation?,
        activeSettings: AppSettings,
        contextAtStart: SettleContext?,
        hasAppliedControl: Boolean,
        isYieldedToSystem: Boolean,
        currentIsNaturalLandscape: Boolean,
        isRotation180Allowed: Boolean = true,
        hasFaceVerifiedControl: Boolean = hasAppliedControl
    ): DecisionEvaluation {
        val uprightPortrait = DisplayGeometry.naturalUprightPortrait(currentIsNaturalLandscape)
        val upsideDownPortrait = DisplayGeometry.upsideDownPortrait(currentIsNaturalLandscape)
        val isOppositeOfGravity = proposedGravity != null && proposedGravity == curOrientation.opposite()
        // Contradicting upright gravity covers BOTH 180°-opposite (e.g. stuck upside-down against
        // upright 0°, or wrong landscape against opposite landscape) AND a non-upright screen
        // (90°/180°/270°) while the user is clearly holding the phone upright in portrait!
        // Note: true side-lying has curOrientation == uprightPortrait and proposedGravity == 90°/270°,
        // which is NOT contradicting upright and remains 100% protected!
        val isContradictingUpright = isOppositeOfGravity ||
            (proposedGravity == uprightPortrait && curOrientation != uprightPortrait)
        val mayProtectKeep = hasAppliedControl &&
            hasFaceVerifiedControl &&
            !isYieldedToSystem &&
            !isContradictingUpright

        // An inconclusive POST_SETTLE_CONFIRM (dark OR bright!) has zero affirmative evidence
        // contradicting a genuinely verified orientation from ~1.65s ago — hold it EXCEPT when
        // the current lock contradicts upright gravity or was never face-verified!
        val isInconclusiveConfirm = reason == TriggerReason.POST_SETTLE_CONFIRM &&
            !isContradictingUpright &&
            (contextAtStart?.confirmingRescuedFace == true || mayProtectKeep) &&
            when (execResult.outcome) {
                is ProbeOutcome.NoFaceFound, is ProbeOutcome.Ambiguous180, is ProbeOutcome.Failed -> true
                else -> false
            }
        val preserveRescuedReport = isInconclusiveConfirm && contextAtStart?.confirmingRescuedFace == true

        // When already face-verified and a bright-room NoFaceFound will immediately schedule
        // a POST_SETTLE_RETRY in ~1.25s, hold the current orientation during the retry window
        // instead of slamming AUTO=1 — EXCEPT when contradicting upright gravity or unverified.
        val willRetryBrightNoFace = !isDebug &&
            mayProtectKeep &&
            activeSettings.fallbackPolicy == FallbackPolicy.YIELD_TO_SYSTEM &&
            activeSettings.postSettleRecheckEnabled &&
            execResult.outcome is ProbeOutcome.NoFaceFound &&
            !execResult.outcome.isDark &&
            contextAtStart != null &&
            !contextAtStart.isConfirmation &&
            !contextAtStart.isFaceUpFlat &&
            contextAtStart.attempt < MotionTriggerPolicy.maxRetriesForOutcome(
                profile = activeSettings.sensitivityProfile,
                fallbackPolicy = activeSettings.fallbackPolicy,
                outcome = execResult.outcome,
                meanLuma = execResult.meanLuma,
                isFaceUpFlat = contextAtStart.isFaceUpFlat
            )

        // Protect a face-verified side-lying lock from being violently slammed into Landscape by
        // yieldToSystem() (AUTO=1) when the user barely moved (no gravity bucket change):
        // 1) Ambiguous180 on the verified axis proves the face is NOT 90° sideways —
        //    EXCEPT when contradicting upright gravity or unverified, where gravity/system resolves it!
        // 2) NoFaceFound while holding an ORTHOGONAL (90°) side-lying posture (upright portrait or
        //    non-upside-down bed posture disagreeing 90° with gravity) has zero evidence of a change.
        val isVerifiedAxisAmbiguous180 = !isDebug &&
            mayProtectKeep &&
            execResult.outcome is ProbeOutcome.Ambiguous180 &&
            (curOrientation == execResult.outcome.bestOrientation ||
                curOrientation == execResult.outcome.oppositeOrientation) &&
            contextAtStart?.gravityBucketChanged != true

        val isStationarySideLyingMiss = !isDebug &&
            mayProtectKeep &&
            activeSettings.fallbackPolicy == FallbackPolicy.YIELD_TO_SYSTEM &&
            execResult.outcome is ProbeOutcome.NoFaceFound &&
            contextAtStart != null &&
            !contextAtStart.gravityBucketChanged &&
            !contextAtStart.isFaceUpFlat &&
            proposedGravity != null &&
            proposedGravity != curOrientation &&
            (curOrientation == uprightPortrait ||
                (contextAtStart.isBedPosture && curOrientation != upsideDownPortrait))

        val curLabel = curOrientation.shortLabelForDisplay(currentIsNaturalLandscape)
        val allowReversePortraitEffective = activeSettings.allowReversePortrait ||
            (isRotation180Allowed && !currentIsNaturalLandscape)
        val action = when {
            isInconclusiveConfirm -> DecisionAction.KeepOnly(
                curOrientation,
                if (preserveRescuedReport) {
                    "暗光复核未获有效方向，保持 $curLabel"
                } else {
                    "复核未获更明确方向，保持 $curLabel"
                }
            )
            isVerifiedAxisAmbiguous180 -> DecisionAction.KeepOnly(
                curOrientation,
                "正反置信度接近，保留已验证的 $curLabel 防侧躺误翻"
            )
            isStationarySideLyingMiss -> DecisionAction.KeepOnly(
                curOrientation,
                if ((execResult.outcome as ProbeOutcome.NoFaceFound).isDark) {
                    "暗光未见清晰人脸且握持方向未变，保持侧躺已锁定的 $curLabel"
                } else {
                    "未检测到清晰人脸且握持方向未变，保持侧躺已锁定的 $curLabel"
                }
            )
            willRetryBrightNoFace -> DecisionAction.KeepOnly(
                curOrientation,
                "未检测到清晰人脸，暂保持 $curLabel 并等待复检"
            )
            else -> resolveDecision(
                outcome = execResult.outcome,
                currentOrientation = curOrientation,
                proposedGravity = proposedGravity,
                policy = activeSettings.fallbackPolicy,
                isFaceUpFlat = contextAtStart?.isFaceUpFlat == true,
                usedTwoModelFastPath = execResult.usedTwoModelFastPath,
                isNaturalLandscape = currentIsNaturalLandscape,
                isRotation180Allowed = allowReversePortraitEffective
            )
        }

        return DecisionEvaluation(
            action = action,
            isInconclusiveConfirm = isInconclusiveConfirm,
            preserveRescuedReport = preserveRescuedReport,
            isVerifiedAxisAmbiguous180 = isVerifiedAxisAmbiguous180,
            isStationarySideLyingMiss = isStationarySideLyingMiss,
            willRetryBrightNoFace = willRetryBrightNoFace
        )
    }

    private fun resolveAllowedGravityTarget(
        proposedGravity: ScreenOrientation?,
        currentOrientation: ScreenOrientation,
        isRotation180Allowed: Boolean,
        isNaturalLandscape: Boolean
    ): ScreenOrientation {
        val grav = proposedGravity ?: return currentOrientation
        val disallowed = DisplayGeometry.disallowedOrientation(
            allowReversePortraitSetting = isRotation180Allowed,
            isNaturalLandscape = isNaturalLandscape
        )
        return if (grav == disallowed) {
            currentOrientation
        } else {
            grav
        }
    }

    fun resolveDecision(
        outcome: ProbeOutcome,
        currentOrientation: ScreenOrientation,
        proposedGravity: ScreenOrientation?,
        policy: FallbackPolicy,
        isFaceUpFlat: Boolean = false,
        usedTwoModelFastPath: Boolean = false,
        isNaturalLandscape: Boolean = false,
        isRotation180Allowed: Boolean = true
    ): DecisionAction {
        val curLabel = currentOrientation.shortLabelForDisplay(isNaturalLandscape)
        return when (outcome) {
            is ProbeOutcome.FaceMatched -> {
                val engineLabel = if (usedTwoModelFastPath) "双模型快判" else "三模型"
                val outLabel = outcome.orientation.shortLabelForDisplay(isNaturalLandscape)
                val action = if (outcome.orientation == currentOrientation) {
                    "${engineLabel}确认保持 $outLabel"
                } else {
                    "${engineLabel}匹配切换至 $outLabel"
                }
                val partialTag = if (outcome.usedPartialFaceExpansion) ", 半脸/局部补全" else ""
                val rescueTag = if (outcome.usedDarkRescue) ", 暗光深度增强" else ""
                DecisionAction.Apply(
                    targetOrientation = outcome.orientation,
                    summary = "$action (Roll=${"%.1f".format(outcome.residualRollDeg)}°, 优势=+${"%.2f".format(outcome.marginVsOpposite)}$partialTag$rescueTag)"
                )
            }
            is ProbeOutcome.InRollDeadzone -> {
                DecisionAction.KeepOnly(
                    targetOrientation = currentOrientation,
                    summary = "歪头死区 (Roll=${"%.1f".format(outcome.residualRollDeg)}°)，保持 $curLabel"
                )
            }
            is ProbeOutcome.Ambiguous180 -> {
                val bestLabel = outcome.bestOrientation.shortLabelForDisplay(isNaturalLandscape)
                val oppLabel = outcome.oppositeOrientation.shortLabelForDisplay(isNaturalLandscape)
                val detail = "正反置信度过低 ($bestLabel ${"%.2f".format(outcome.bestFusedScore)} vs $oppLabel ${"%.2f".format(outcome.oppositeFusedScore)})"
                when (policy) {
                    FallbackPolicy.YIELD_TO_SYSTEM -> DecisionAction.YieldToSystem(
                        targetOrientation = currentOrientation,
                        summary = "$detail，已交还系统原生决定"
                    )
                    FallbackPolicy.FALLBACK_TO_GRAVITY -> if (isFaceUpFlat || proposedGravity == null) {
                        DecisionAction.KeepOnly(
                            targetOrientation = currentOrientation,
                            summary = "$detail，防误翻保持 $curLabel"
                        )
                    } else {
                        val grav = resolveAllowedGravityTarget(proposedGravity, currentOrientation, isRotation180Allowed, isNaturalLandscape)
                        DecisionAction.Apply(
                            targetOrientation = grav,
                            summary = "$detail，按兜底策略回退重力方向 ${grav.shortLabelForDisplay(isNaturalLandscape)}"
                        )
                    }
                    FallbackPolicy.KEEP_CURRENT -> DecisionAction.KeepOnly(
                        targetOrientation = currentOrientation,
                        summary = "$detail，防误翻保持 $curLabel"
                    )
                }
            }
            is ProbeOutcome.DisallowedOrientation -> {
                val detLabel = outcome.detectedOrientation.shortLabelForDisplay(isNaturalLandscape)
                DecisionAction.KeepOnly(
                    targetOrientation = currentOrientation,
                    summary = "检测到 $detLabel（已关闭 180° 倒置），保持 $curLabel"
                )
            }
            is ProbeOutcome.NoFaceFound -> {
                if (isFaceUpFlat) {
                    return DecisionAction.KeepOnly(
                        targetOrientation = currentOrientation,
                        summary = "桌面平放未检测到人脸，保持 $curLabel"
                    )
                }
                val prefix = if (outcome.isDark) "黑灯暗光低置信度" else "未检测到清晰人脸"
                when (policy) {
                    FallbackPolicy.YIELD_TO_SYSTEM -> DecisionAction.YieldToSystem(
                        targetOrientation = currentOrientation,
                        summary = "$prefix，不干涉方向，已交还系统原生控制"
                    )
                    FallbackPolicy.KEEP_CURRENT -> DecisionAction.KeepOnly(
                        targetOrientation = currentOrientation,
                        summary = "$prefix，按兜底策略保持 $curLabel"
                    )
                    FallbackPolicy.FALLBACK_TO_GRAVITY -> {
                        val grav = resolveAllowedGravityTarget(proposedGravity, currentOrientation, isRotation180Allowed, isNaturalLandscape)
                        DecisionAction.Apply(
                            targetOrientation = grav,
                            summary = "$prefix，按兜底策略回退重力方向 ${grav.shortLabelForDisplay(isNaturalLandscape)}"
                        )
                    }
                }
            }
            is ProbeOutcome.Skipped -> DecisionAction.KeepOnly(currentOrientation, outcome.reason)
            is ProbeOutcome.Failed -> when (policy) {
                FallbackPolicy.YIELD_TO_SYSTEM -> DecisionAction.YieldToSystem(
                    targetOrientation = currentOrientation,
                    summary = "探测异常（${outcome.error}），已交还系统原生控制"
                )
                FallbackPolicy.FALLBACK_TO_GRAVITY -> if (isFaceUpFlat || proposedGravity == null) {
                    DecisionAction.KeepOnly(
                        targetOrientation = currentOrientation,
                        summary = "探测失败（${outcome.error}），保持 $curLabel"
                    )
                } else {
                    val grav = resolveAllowedGravityTarget(proposedGravity, currentOrientation, isRotation180Allowed, isNaturalLandscape)
                    DecisionAction.Apply(
                        targetOrientation = grav,
                        summary = "探测异常（${outcome.error}），按兜底策略回退重力方向 ${grav.shortLabelForDisplay(isNaturalLandscape)}"
                    )
                }
                FallbackPolicy.KEEP_CURRENT -> DecisionAction.KeepOnly(
                    targetOrientation = currentOrientation,
                    summary = "探测失败（${outcome.error}），保持 $curLabel"
                )
            }
        }
    }

    fun computeFollowUpPlan(
        outcome: ProbeOutcome,
        appliedOrientation: ScreenOrientation,
        meanLuma: Float,
        context: SettleContext,
        settings: AppSettings,
        foregroundVisit: Long,
        fusedMultipleFrames: Boolean = false
    ): FollowUpPlan? {
        val profile = settings.sensitivityProfile
        if (context.isConfirmation || context.attempt >= 2) return null

        // When a tilted face is cleanly detected for the ALREADY-ACTIVE orientation in the roll
        // deadzone (e.g. reading tilted 36°-45° in bed), keeping the current orientation is already
        // the right decision — retrying motionless camera flashes only wastes battery & flashes the green dot.
        if (outcome is ProbeOutcome.InRollDeadzone && outcome.candidateOrientation == appliedOrientation) {
            return null
        }

        val isUncertain = outcome is ProbeOutcome.NoFaceFound ||
            outcome is ProbeOutcome.InRollDeadzone ||
            outcome is ProbeOutcome.Ambiguous180 ||
            outcome is ProbeOutcome.Skipped

        if (isUncertain) {
            val maxRetries = MotionTriggerPolicy.maxRetriesForOutcome(
                profile = profile,
                fallbackPolicy = settings.fallbackPolicy,
                outcome = outcome,
                meanLuma = meanLuma,
                isFaceUpFlat = context.isFaceUpFlat
            )
            if (context.attempt >= maxRetries) return null
            val nextAttempt = context.attempt + 1
            val delayMs = if (nextAttempt == 1) settings.settleRetryDelayMs else settings.settleSecondRetryDelayMs
            return FollowUpPlan(
                totalDelayMs = delayMs,
                reason = TriggerReason.POST_SETTLE_RETRY,
                retryVisit = foregroundVisit,
                sourceOutcome = outcome,
                meanLuma = meanLuma,
                nextContext = context.copy(
                    attempt = nextAttempt,
                    isConfirmation = false
                )
            )
        }

        // Skip redundant 1.65s POST_SETTLE_CONFIRM after a clear, upright 4B multi-frame fusion hit
        // (avoids a pointless dark-room second camera open + green dot), while retaining confirmation
        // for 4A single-frame hits or tilted (>15°) / low-margin (<0.30) detections.
        if (outcome is ProbeOutcome.FaceMatched &&
            outcome.usedDarkRescue &&
            fusedMultipleFrames &&
            abs(outcome.residualRollDeg) <= HIGH_CONFIDENCE_DARK_BURST_MAX_ROLL_DEG &&
            outcome.marginVsOpposite >= HIGH_CONFIDENCE_DARK_BURST_MIN_MARGIN
        ) {
            return null
        }

        if (context.attempt == 0 &&
            context.allowConfirmation &&
            MotionTriggerPolicy.shouldScheduleConfirmation(
                profile = profile,
                outcome = outcome,
                appliedOrientation = appliedOrientation,
                proposedGravity = context.proposedGravity,
                delta3DDeg = context.delta3DDeg,
                pitchDeltaDeg = context.pitchDeltaDeg,
                isBedPosture = context.isBedPosture,
                isFaceUpFlat = context.isFaceUpFlat,
                alreadyVerifiedSameOrientation = context.alreadyVerifiedSameOrientation,
                isHighPitchOrOverhead = context.isHighPitch || context.isOverheadBed
            )
        ) {
            return FollowUpPlan(
                totalDelayMs = settings.settleConfirmDelayMs,
                reason = TriggerReason.POST_SETTLE_CONFIRM,
                sourceOutcome = outcome,
                nextContext = context.copy(
                    attempt = 1,
                    isConfirmation = true,
                    confirmingRescuedFace = context.rescueConsumed && outcome is ProbeOutcome.FaceMatched
                )
            )
        }

        return null
    }

    fun isFollowUpObsolete(
        plan: FollowUpPlan,
        settings: AppSettings,
        foregroundVisit: Long,
        pendingUnlockRecheck: Boolean,
        currentOrientation: ScreenOrientation
    ): Boolean {
        if (plan.retryVisit != null && plan.retryVisit != foregroundVisit) return true
        if (plan.reason == TriggerReason.UNLOCK_RECHECK && !pendingUnlockRecheck) return true
        // Primary calibrations have independent controls. Only reconsider a second shot.
        if (plan.reason != TriggerReason.POST_SETTLE_RETRY && plan.reason != TriggerReason.POST_SETTLE_CONFIRM) {
            return false
        }
        if (!settings.postSettleRecheckEnabled) return true
        val source = plan.sourceOutcome ?: return false
        if (plan.reason == TriggerReason.POST_SETTLE_RETRY) {
            return plan.nextContext.attempt > MotionTriggerPolicy.maxRetriesForOutcome(
                settings.sensitivityProfile,
                settings.fallbackPolicy,
                source,
                plan.meanLuma,
                plan.nextContext.isFaceUpFlat
            )
        }
        return !MotionTriggerPolicy.shouldScheduleConfirmation(
            settings.sensitivityProfile,
            source,
            (source as? ProbeOutcome.FaceMatched)?.orientation ?: currentOrientation,
            plan.nextContext.proposedGravity,
            plan.nextContext.delta3DDeg,
            plan.nextContext.pitchDeltaDeg,
            plan.nextContext.isBedPosture,
            plan.nextContext.isFaceUpFlat,
            plan.nextContext.alreadyVerifiedSameOrientation,
            plan.nextContext.isHighPitch || plan.nextContext.isOverheadBed
        )
    }
}
