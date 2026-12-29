// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion

import dev.rotateyes.core.display.ActivityOrientationPolicy
import dev.rotateyes.core.model.SensitivityProfile

/** Immutable sensor profiles shared by the live listener and motion replays. */
internal object MotionConfigs {
    fun forProfile(
        profile: SensitivityProfile,
        pitchNudgeEnabled: Boolean,
        landscapeCoarse: Boolean
    ): SettlementConfig {
        val table = when {
            landscapeCoarse && pitchNudgeEnabled -> SETTLEMENT_CONFIGS_COARSE_NUDGE_ON
            landscapeCoarse -> SETTLEMENT_CONFIGS_COARSE_NUDGE_OFF
            pitchNudgeEnabled -> SETTLEMENT_CONFIGS_NUDGE_ON
            else -> SETTLEMENT_CONFIGS_NUDGE_OFF
        }
        return table[profile.ordinal]
    }

    private fun buildSettlementConfigs(
        pitchNudgeEnabled: Boolean,
        landscapeCoarse: Boolean = false
    ) = Array(SensitivityProfile.entries.size) { index ->
        val profile = SensitivityProfile.entries[index]
        SettlementConfig(
            stillnessWindowMs = profile.stillnessWindowMs,
            movingSpeedThresholdDegPerSec = profile.movingSpeedThresholdDegPerSec,
            quietDriftThresholdDeg = profile.quietDriftThresholdDeg,
            motionEpisodeStartDeg = if (landscapeCoarse) {
                ActivityOrientationPolicy.LANDSCAPE_COARSE_EPISODE_START_DEG
            } else {
                when (profile) {
                    SensitivityProfile.POWER_SAVER -> 15f
                    SensitivityProfile.BALANCED -> 14f
                    SensitivityProfile.RESPONSIVE -> 13f
                    SensitivityProfile.ULTRA_RESPONSIVE -> 11f
                    SensitivityProfile.EXTREME -> 10f
                }
            },
            maxMotionHoldMs = profile.maxMotionHoldMs,
            settleTrigger3DDeg = if (landscapeCoarse) {
                maxOf(profile.postureShiftTriggerDeg, ActivityOrientationPolicy.LANDSCAPE_COARSE_SHIFT_DEG)
            } else {
                profile.postureShiftTriggerDeg
            },
            peakExcursionTriggerDeg = if (landscapeCoarse) {
                maxOf(profile.peakExcursionTriggerDeg, ActivityOrientationPolicy.LANDSCAPE_COARSE_PEAK_DEG)
            } else {
                profile.peakExcursionTriggerDeg
            },
            pitchNudge = PitchNudgeConfig(
                enabled = pitchNudgeEnabled,
                minPeakSpeedDegPerSec = profile.nudgeMinPeakSpeedDegPerSec,
                minAngleDeg = profile.nudgeMinAngleDeg,
                maxAngleDeg = profile.nudgeMaxAngleDeg,
                minAxisPurity = profile.nudgeMinAxisPurity,
                maxOffAxisDeg = profile.nudgeMaxOffAxisDeg,
                maxRollZDeg = profile.nudgeMaxRollZDeg,
                maxImpulseMs = profile.nudgeMaxImpulseMs,
                cooldownMs = profile.nudgeCooldownMs
            )
        )
    }

    private val SETTLEMENT_CONFIGS_NUDGE_ON = buildSettlementConfigs(pitchNudgeEnabled = true)
    private val SETTLEMENT_CONFIGS_NUDGE_OFF = buildSettlementConfigs(pitchNudgeEnabled = false)
    private val SETTLEMENT_CONFIGS_COARSE_NUDGE_ON =
        buildSettlementConfigs(pitchNudgeEnabled = true, landscapeCoarse = true)
    private val SETTLEMENT_CONFIGS_COARSE_NUDGE_OFF =
        buildSettlementConfigs(pitchNudgeEnabled = false, landscapeCoarse = true)
}
