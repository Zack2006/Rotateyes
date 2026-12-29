// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion.replay

import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.motion.MotionEvent
import dev.rotateyes.core.motion.MotionConfigs
import java.util.zip.CRC32

class MotionReplayTest {
    // The v1.0.2 baseline covers all four grips and all four gyro/quaternion combinations,
    // preserving 100% of settlements (120/124) and pitch-nudge gestures (8) across all 5 tiers
    // while reducing spurious Moving noise via tiered motionEpisodeStartDeg (15°/14°/13°/11°/10°).
    // Check timing and orientation, avoiding dependency on floating point string formatting.
    @org.junit.Test fun allProfilesRetainGestureAndSettlementTiming() {
        val expected = """
            POWER_SAVER false 4096 1048 120 0 1355409492
            POWER_SAVER true 4096 1048 112 8 3436883347
            BALANCED false 4096 1124 124 0 985980172
            BALANCED true 4096 1116 116 8 785723716
            RESPONSIVE false 4096 1204 124 0 1620662031
            RESPONSIVE true 4096 1196 116 8 1803222055
            ULTRA_RESPONSIVE false 4096 1232 124 0 2994871481
            ULTRA_RESPONSIVE true 4096 1224 116 8 3110188945
            EXTREME false 4096 1240 124 0 4077200269
            EXTREME true 4096 1240 116 8 685437924
        """.trimIndent().lines()
        val actual = mutableListOf<String>()
        for (profile in SensitivityProfile.entries) for (enabled in listOf(false, true)) {
            val crc = CRC32()
            var moving = 0
            var settled = 0
            var gestures = 0
            var count = 0
            val config = MotionConfigs.forProfile(profile, enabled, landscapeCoarse = false)
            Replay(profile, enabled, config).run { device, timeMs, event ->
                count++
                crc.update(device)
                crc.update(timeMs.toInt())
                crc.update((timeMs shr 8).toInt())
                val heading = when (event) {
                    null -> { crc.update(0); null }
                    is MotionEvent.Moving -> { moving++; crc.update(1); event.proposedGravity }
                    is MotionEvent.Settled -> { settled++; crc.update(2); event.proposedGravity }
                    is MotionEvent.PitchNudge -> { gestures++; crc.update(3); event.proposedGravity }
                }
                crc.update(heading?.surfaceRotation ?: -1)
            }
            actual += "$profile $enabled $count $moving $settled $gestures ${crc.value}"
        }
        org.junit.Assert.assertEquals(expected, actual)
    }
}
