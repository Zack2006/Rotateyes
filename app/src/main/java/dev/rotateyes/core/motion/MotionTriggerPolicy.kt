// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion

import dev.rotateyes.core.display.ActivityOrientationPolicy
import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.display.ManifestOrientationClass
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.ConfirmMode
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.SensitivityProfile
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Unified foreground scene classification combining per-app rules, window category,
 * display form-factor, manifest orientation class, and live display rotation.
 */
enum class ForegroundScene {
    /** Non-Rotateyes custom rule owns rotation: sensors & camera stay completely paused. */
    SUSPENDED_BY_RULE,

    /** Outer/slab Home desktop or Recents under native coherent control. */
    OUTER_LAUNCHER,

    /** Outer/slab manifest landscape-only app (e.g. games) currently in 90°/270° landscape. */
    LANDSCAPE_ONLY_GAME,

    /** Outer/slab manifest portrait-only app (e.g. feeds/chat UI) currently in 0° portrait. */
    PORTRAIT_DECLARED_APP,

    /** Freely rotatable app, mixed landscape page, unfolded inner screen, tablet, or overlay engine. */
    FREE_ROTATE,

    /** Explicit per-app FOLLOW_ROTATEYES strong enforcement: bypasses all manifest filters. */
    EXPLICIT_FACE_RULE
}

enum class MotionFilterOutcome {
    TRIGGER,
    SKIP_BELOW_THRESHOLD,
    SKIP_LANDSCAPE_COARSE,
    SKIP_PORTRAIT_SAME_BUCKET,
    SKIP_BOUNCE_BACK,
    SKIP_UPRIGHT_SAME_GRAVITY,
    SKIP_PURE_UPRIGHT_PITCH,
    SKIP_DARK_BACKOFF
}

data class SettledDecision(
    val shouldTrigger: Boolean,
    val shouldAcknowledgeAnchor: Boolean,
    val allowConfirmation: Boolean,
    val outcome: MotionFilterOutcome
)

/**
 * Pure-Kotlin 4-layer trigger & follow-up policy unifying:
 * - Spatial posture & screen form-factor
 * - Foreground scene (S0–S5)
 * - Temporal FSM stages (T1 settled intent filter, T2 tiered confirmation & split retries, T3 dark backoff)
 * - 5-tier SensitivityProfile budgets
 */
object MotionTriggerPolicy {

    const val BOUNCE_MAX_NET_DELTA_DEG = 15f
    const val BED_BOUNCE_MAX_NET_DELTA_DEG = 8f
    const val BED_BOUNCE_MAX_PEAK_DEG = 34f
    const val MIN_STRUCTURAL_TRANSITION_DEG = 8f
    const val MIN_STRUCTURAL_PITCH_DEG = 7f
    const val PURE_PITCH_MAX_3D_DEG = 45f
    const val PURE_PITCH_MAX_NON_PITCH_DEG = 16f
    const val DARK_BACKOFF_FLAT_BREAKOUT_DEG = 60f
    const val BORDERLINE_CONFIRM_ROLL_DEG = 18f
    const val HIGH_RISK_CONFIRM_ROLL_DEG = 15f
    const val PITCH_BLACK_RETRY_LUMA_THRESHOLD = 1.2f

    fun resolveScene(
        override: EffectiveForegroundOverride,
        isExplicitFaceRuleActive: Boolean,
        foregroundRule: AppRotationRule,
        windowCategory: WindowCategory,
        manifestOrientation: ManifestOrientationClass,
        outerRotationEngine: OuterRotationEngine,
        foldProfile: DisplayFoldProfile,
        isLargeScreen: Boolean,
        isNaturalLandscape: Boolean,
        liveDisplayOrientation: ScreenOrientation
    ): ForegroundScene {
        if (override.suspendsFaceProbes()) return ForegroundScene.SUSPENDED_BY_RULE
        if (isExplicitFaceRuleActive || foregroundRule == AppRotationRule.FOLLOW_ROTATEYES) {
            return ForegroundScene.EXPLICIT_FACE_RULE
        }
        val isOuterNative = foregroundRule == AppRotationRule.DEFAULT &&
            outerRotationEngine == OuterRotationEngine.SYSTEM_COHERENT &&
            foldProfile == DisplayFoldProfile.OUTER_OR_SLAB &&
            !isLargeScreen &&
            !isNaturalLandscape
        if (!isOuterNative) return ForegroundScene.FREE_ROTATE
        if (windowCategory.isHomeOrRecents()) return ForegroundScene.OUTER_LAUNCHER
        if (windowCategory != WindowCategory.NORMAL_APP) return ForegroundScene.FREE_ROTATE
        if (ActivityOrientationPolicy.shouldUseLandscapeCoarseMotion(
                manifestLandscapeOnly = manifestOrientation == ManifestOrientationClass.LANDSCAPE_ONLY,
                foregroundRule = foregroundRule,
                windowCategory = windowCategory,
                outerRotationEngine = outerRotationEngine,
                foldProfile = foldProfile,
                isLargeScreen = isLargeScreen,
                liveDisplayOrientation = liveDisplayOrientation,
                isNaturalLandscape = isNaturalLandscape
            )
        ) {
            return ForegroundScene.LANDSCAPE_ONLY_GAME
        }
        if (ActivityOrientationPolicy.shouldUsePortraitSameBucketFilter(
                manifestOrientation = manifestOrientation,
                foregroundRule = foregroundRule,
                windowCategory = windowCategory,
                outerRotationEngine = outerRotationEngine,
                foldProfile = foldProfile,
                isLargeScreen = isLargeScreen,
                liveDisplayOrientation = liveDisplayOrientation,
                isNaturalLandscape = isNaturalLandscape
            )
        ) {
            return ForegroundScene.PORTRAIT_DECLARED_APP
        }
        return ForegroundScene.FREE_ROTATE
    }

    fun evaluateSettled(
        event: MotionEvent.Settled,
        scene: ForegroundScene,
        settings: AppSettings,
        currentOrientation: ScreenOrientation,
        liveDisplayOrientation: ScreenOrientation,
        hasAppliedControl: Boolean,
        isYieldedToSystem: Boolean,
        inDarkBackoff: Boolean
    ): SettledDecision {
        if (scene == ForegroundScene.SUSPENDED_BY_RULE) {
            return SettledDecision(false, false, false, MotionFilterOutcome.SKIP_BELOW_THRESHOLD)
        }

        val profile = settings.sensitivityProfile
        val absYawDeg = abs(event.yawDeltaDeg)
        val effectiveShiftDeg = max(event.delta3DDeg, absYawDeg)

        // S2: Outer manifest landscape-only app (applies across all 5 tiers).
        if (scene == ForegroundScene.LANDSCAPE_ONLY_GAME) {
            val oppositeBucket = event.gravityBucketChanged &&
                event.proposedGravity != null &&
                event.proposedGravity == liveDisplayOrientation.opposite()
            val coarseShift = max(settings.postureShiftTriggerDeg, ActivityOrientationPolicy.LANDSCAPE_COARSE_SHIFT_DEG)
            val coarsePeak = max(profile.peakExcursionTriggerDeg, ActivityOrientationPolicy.LANDSCAPE_COARSE_PEAK_DEG)
            val trigger = effectiveShiftDeg >= coarseShift ||
                event.peakExcursionDeg >= coarsePeak ||
                oppositeBucket
            return if (trigger) {
                SettledDecision(true, false, allowConfirmation = false, MotionFilterOutcome.TRIGGER)
            } else {
                SettledDecision(false, false, false, MotionFilterOutcome.SKIP_LANDSCAPE_COARSE)
            }
        }

        // Crossing a settled gravity bucket (including sitting up from side-lying back to
        // currentOrientation) is actionable, EXCEPT lifting gently off a flat desk directly into
        // the already-active display orientation (where anchorGravityBucket was null while flat).
        val enteredFlatDesk = !event.wasFaceUpFlat && event.isFaceUpFlat
        val leftFlatDesk = event.wasFaceUpFlat && !event.isFaceUpFlat
        val leftFlatToMatchingLive = leftFlatDesk &&
            event.proposedGravity != null &&
            event.proposedGravity == currentOrientation &&
            event.proposedGravity == liveDisplayOrientation &&
            hasAppliedControl &&
            !inDarkBackoff &&
            !isYieldedToSystem
        val bucketActionable = event.gravityBucketChanged &&
            event.proposedGravity != null &&
            !leftFlatToMatchingLive
        val leftFlatToDifferentGravity = leftFlatDesk &&
            event.proposedGravity != null &&
            (event.proposedGravity != currentOrientation || event.proposedGravity != liveDisplayOrientation)
        val hasStructuralShift = effectiveShiftDeg >= MIN_STRUCTURAL_TRANSITION_DEG ||
            event.pitchDeltaDeg >= MIN_STRUCTURAL_PITCH_DEG
        // In bright normal control, gentle pickup into matching gravity allows 0-camera AUTO=1 resume;
        // after a dark miss / yield, picking up the phone always breaks out to re-evaluate lighting.
        val flatTransition = hasStructuralShift &&
            (enteredFlatDesk || leftFlatToDifferentGravity ||
                (leftFlatDesk && (inDarkBackoff || isYieldedToSystem)))
        val bedTransition = hasStructuralShift && (event.isBedPosture != event.wasBedPosture)
        val isMustTriggerChannel = bucketActionable || flatTransition || bedTransition
        val breaksDarkBackoff = (event.gravityBucketChanged && !leftFlatToMatchingLive) ||
            (hasStructuralShift && (event.isFaceUpFlat != event.wasFaceUpFlat)) ||
            bedTransition

        // Flat-desk horizontal spin uses dedicated anti-bump yaw threshold.
        if (event.isFaceUpFlat && !enteredFlatDesk) {
            val flatThreshold = profile.flatYawTriggerDeg
            val trigger = effectiveShiftDeg >= flatThreshold || event.peakExcursionDeg >= flatThreshold + 8f
            if (!trigger) {
                return SettledDecision(false, false, false, MotionFilterOutcome.SKIP_BELOW_THRESHOLD)
            }
            if (inDarkBackoff && effectiveShiftDeg < DARK_BACKOFF_FLAT_BREAKOUT_DEG) {
                return SettledDecision(false, false, false, MotionFilterOutcome.SKIP_DARK_BACKOFF)
            }
            return SettledDecision(true, false, allowConfirmation = profile.allowConfirmRecheck, MotionFilterOutcome.TRIGGER)
        }

        // S1 & S3: Outer launcher or portrait-declared app (live 0°): suppress same-bucket
        // fidgeting (including side-lying scrolling) while keeping cross-bucket/flat/bed instant.
        if ((scene == ForegroundScene.PORTRAIT_DECLARED_APP || scene == ForegroundScene.OUTER_LAUNCHER) &&
            profile.portraitSameBucketMaxDeg > 0f &&
            hasAppliedControl &&
            !isYieldedToSystem &&
            !event.gravityBucketChanged &&
            !flatTransition &&
            !bedTransition &&
            !event.isFaceUpFlat &&
            !event.isBedPosture &&
            effectiveShiftDeg < profile.portraitSameBucketMaxDeg &&
            event.peakExcursionDeg < profile.portraitSameBucketMaxDeg + 12f
        ) {
            return SettledDecision(false, false, false, MotionFilterOutcome.SKIP_PORTRAIT_SAME_BUCKET)
        }

        // Round-trip bounce filter: phone swung briefly and returned to the same pose.
        // Also absorbs brief zero-net-displacement hand wobbles (< 8° net, < 34° peak) while lying in bed.
        val isStandardBounce = !event.isBedPosture &&
            effectiveShiftDeg < BOUNCE_MAX_NET_DELTA_DEG &&
            event.peakExcursionDeg < profile.bounceIgnoreMaxPeakDeg
        val isBedMicroWobble = event.isBedPosture &&
            hasAppliedControl &&
            effectiveShiftDeg < BED_BOUNCE_MAX_NET_DELTA_DEG &&
            event.peakExcursionDeg < minOf(profile.bounceIgnoreMaxPeakDeg, BED_BOUNCE_MAX_PEAK_DEG)
        if (profile.bounceIgnoreMaxPeakDeg > 0f &&
            !isMustTriggerChannel &&
            !isYieldedToSystem &&
            !event.isFaceUpFlat &&
            (isStandardBounce || isBedMicroWobble)
        ) {
            return SettledDecision(false, false, false, MotionFilterOutcome.SKIP_BOUNCE_BACK)
        }

        val uprightSameGravity = hasAppliedControl &&
            liveDisplayOrientation == currentOrientation &&
            (!event.gravityBucketChanged || leftFlatToMatchingLive) &&
            !event.isFaceUpFlat &&
            !event.isFaceDownFlat &&
            !event.isBedPosture &&
            !event.isHighPitch &&
            !flatTransition &&
            !bedTransition &&
            !isYieldedToSystem &&
            event.proposedGravity != null &&
            event.proposedGravity == currentOrientation

        // Tiers 1-2: skip upright same-gravity adjustments (follow anchor quietly).
        if (uprightSameGravity && profile.skipSameGravityUprightProbes) {
            return SettledDecision(
                shouldTrigger = false,
                shouldAcknowledgeAnchor = true,
                allowConfirmation = false,
                outcome = MotionFilterOutcome.SKIP_UPRIGHT_SAME_GRAVITY
            )
        }

        // Tier 3: filter pure upright viewing elevation pitch changes while preserving sideways roll/yaw.
        if (uprightSameGravity && profile.filterPureUprightPitch) {
            val d3 = event.delta3DDeg
            val dp = event.pitchDeltaDeg
            val nonPitchDeg = sqrt(max(0f, d3 * d3 - dp * dp))
            if (d3 < PURE_PITCH_MAX_3D_DEG && max(nonPitchDeg, absYawDeg) < PURE_PITCH_MAX_NON_PITCH_DEG) {
                return SettledDecision(
                    shouldTrigger = false,
                    shouldAcknowledgeAnchor = true,
                    allowConfirmation = false,
                    outcome = MotionFilterOutcome.SKIP_PURE_UPRIGHT_PITCH
                )
            }
        }

        // Dark-room closed-loop backoff suppresses non-structural fidgeting after a dark miss.
        if (inDarkBackoff && !breaksDarkBackoff) {
            return SettledDecision(false, false, false, MotionFilterOutcome.SKIP_DARK_BACKOFF)
        }

        val shiftThreshold = settings.postureShiftTriggerDeg
        val peakThreshold = profile.peakExcursionTriggerDeg.coerceAtLeast(shiftThreshold + 6f)
        val shouldTrigger = isMustTriggerChannel ||
            effectiveShiftDeg >= shiftThreshold ||
            event.peakExcursionDeg >= peakThreshold

        if (!shouldTrigger) {
            return SettledDecision(false, false, false, MotionFilterOutcome.SKIP_BELOW_THRESHOLD)
        }

        return SettledDecision(
            shouldTrigger = true,
            shouldAcknowledgeAnchor = false,
            allowConfirmation = profile.allowConfirmRecheck,
            outcome = MotionFilterOutcome.TRIGGER
        )
    }

    fun shouldScheduleConfirmation(
        profile: SensitivityProfile,
        outcome: ProbeOutcome,
        appliedOrientation: ScreenOrientation,
        proposedGravity: ScreenOrientation?,
        delta3DDeg: Float,
        pitchDeltaDeg: Float,
        isBedPosture: Boolean,
        isFaceUpFlat: Boolean,
        alreadyVerifiedSameOrientation: Boolean = false
    ): Boolean {
        if (outcome !is ProbeOutcome.FaceMatched && outcome !is ProbeOutcome.DisallowedOrientation) {
            return false
        }
        val absRoll = if (outcome is ProbeOutcome.FaceMatched) abs(outcome.residualRollDeg) else 0f
        val gravityDisagrees = proposedGravity != null && proposedGravity != appliedOrientation
        val isDisallowed = outcome is ProbeOutcome.DisallowedOrientation

        return when (profile.confirmMode) {
            ConfirmMode.NONE -> false
            ConfirmMode.BORDERLINE_ONLY ->
                isDisallowed || absRoll >= BORDERLINE_CONFIRM_ROLL_DEG
            ConfirmMode.HIGH_RISK_ONLY -> {
                if (isFaceUpFlat) {
                    isDisallowed || absRoll >= HIGH_RISK_CONFIRM_ROLL_DEG
                } else {
                    val clearSameOrientationKeep = alreadyVerifiedSameOrientation &&
                        outcome is ProbeOutcome.FaceMatched &&
                        !outcome.usedPartialFaceExpansion &&
                        !outcome.usedDarkRescue &&
                        profile.clearSameOrientConfirmSkipMaxRollDeg > 0f &&
                        absRoll <= profile.clearSameOrientConfirmSkipMaxRollDeg &&
                        outcome.marginVsOpposite >= profile.clearSameOrientConfirmSkipMinMargin
                    if (clearSameOrientationKeep) {
                        false
                    } else {
                        isDisallowed ||
                            isBedPosture ||
                            gravityDisagrees ||
                            absRoll >= HIGH_RISK_CONFIRM_ROLL_DEG
                    }
                }
            }
            ConfirmMode.FULL -> {
                if (isFaceUpFlat) {
                    isDisallowed || absRoll >= HIGH_RISK_CONFIRM_ROLL_DEG
                } else {
                    isDisallowed ||
                        isBedPosture ||
                        gravityDisagrees ||
                        absRoll >= HIGH_RISK_CONFIRM_ROLL_DEG ||
                        delta3DDeg >= 45f ||
                        pitchDeltaDeg >= 20f
                }
            }
        }
    }

    fun maxRetriesForOutcome(
        profile: SensitivityProfile,
        fallbackPolicy: FallbackPolicy,
        outcome: ProbeOutcome,
        meanLuma: Float,
        isFaceUpFlat: Boolean
    ): Int {
        // Never spam retries staring at a ceiling or a completely covered pitch-black lens.
        if (isFaceUpFlat && outcome is ProbeOutcome.NoFaceFound) return 0
        if (outcome is ProbeOutcome.NoFaceFound && outcome.isDark && meanLuma < PITCH_BLACK_RETRY_LUMA_THRESHOLD) {
            return 0
        }
        if (fallbackPolicy == FallbackPolicy.YIELD_TO_SYSTEM) {
            if (outcome is ProbeOutcome.NoFaceFound && outcome.isDark) return 0
            if (outcome is ProbeOutcome.Ambiguous180) return 0
        }
        return when (outcome) {
            is ProbeOutcome.NoFaceFound -> {
                val baseCap = if (fallbackPolicy == FallbackPolicy.YIELD_TO_SYSTEM) 1 else 2
                minOf(baseCap, profile.maxNoFaceRetries)
            }
            is ProbeOutcome.InRollDeadzone,
            is ProbeOutcome.Ambiguous180,
            is ProbeOutcome.Skipped -> profile.maxAmbiguousRetries
            else -> 0
        }
    }

    fun sceneDiagnosticTag(
        scene: ForegroundScene,
        profile: SensitivityProfile,
        inDarkBackoff: Boolean,
        english: Boolean = false
    ): String? = if (english) {
        when {
            scene == ForegroundScene.LANDSCAPE_ONLY_GAME -> "Landscape Coarse"
            (scene == ForegroundScene.PORTRAIT_DECLARED_APP || scene == ForegroundScene.OUTER_LAUNCHER) &&
                profile.portraitSameBucketMaxDeg > 0f ->
                if (inDarkBackoff) "Portrait Filter · Dark Backoff" else "Portrait Filter"
            inDarkBackoff -> "Dark Backoff"
            else -> null
        }
    } else {
        when {
            scene == ForegroundScene.LANDSCAPE_ONLY_GAME -> "横屏降敏"
            (scene == ForegroundScene.PORTRAIT_DECLARED_APP || scene == ForegroundScene.OUTER_LAUNCHER) &&
                profile.portraitSameBucketMaxDeg > 0f ->
                if (inDarkBackoff) "竖屏降噪 · 暗光退避" else "竖屏降噪"
            inDarkBackoff -> "暗光退避"
            else -> null
        }
    }
}
