// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion.replay

import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.motion.MotionEvent
import dev.rotateyes.core.motion.MotionConfigs
import java.util.zip.CRC32

class MotionReplayTest {
    // The v0.9.5 baseline covers all four grips and all four gyro/quaternion combinations.
    // Check timing and orientation, avoiding dependency on floating point string formatting.
    @org.junit.Test fun allProfilesRetainGestureAndSettlementTiming() {
        val expected = """
            POWER_SAVER false 4096 1156 120 0 1266770700
            POWER_SAVER true 4096 1156 112 8 3616679627
            BALANCED false 4096 1264 124 0 987031773
            BALANCED true 4096 1256 116 8 784663701
            RESPONSIVE false 4096 1264 124 0 2423163489
            RESPONSIVE true 4096 1256 116 8 2609717577
            ULTRA_RESPONSIVE false 4096 1256 124 0 1755859306
            ULTRA_RESPONSIVE true 4096 1248 116 8 1665917506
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
