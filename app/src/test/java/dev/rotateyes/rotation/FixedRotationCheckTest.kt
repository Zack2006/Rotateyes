// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.rotation

import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.model.ScreenOrientation.REVERSE_LANDSCAPE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FixedRotationCheckTest {
    private val correct = FixedRotationCheck(
        "com.miHoYo.Yuanshen", REVERSE_LANDSCAPE, DisplayGeometry.fromMetrics(1712, 1168, 2.75f, 3),
        SystemRotationSnapshot(true, 0, 3), canOverlay = true, overlayMatches = true, overlayStatus = ""
    )

    @Test fun storedRightAndAttachedWindowDoNotProveRightLandscape() {
        val left = correct.copy(geometry = DisplayGeometry.fromMetrics(1712, 1168, 2.75f, 1))
        assertTrue(left.needsRepair)
        assertEquals(RuleStatus.WRONG_DIRECTION, left.status)
        assertEquals(RuleStatus.MATCHED, correct.status)
        assertTrue(left.summary().contains("屏幕方向未匹配"))
        assertTrue(left.summary().contains("目标 右横 270° · 实际 左横 90°"))
        assertFalse(correct.needsRepair)
    }

    @Test fun verifyAvailableBackendsIndependently() {
        assertTrue(correct.copy(overlayMatches = false).needsRepair)
        assertTrue(correct.copy(settings = SystemRotationSnapshot(true, 1, 3)).needsRepair)
        assertTrue(correct.copy(settings = SystemRotationSnapshot(true, 0, 1)).needsRepair)
        assertFalse(correct.copy(canOverlay = false, overlayMatches = false).needsRepair)
        assertFalse(correct.copy(settings = SystemRotationSnapshot(false, null, null)).needsRepair)
    }
}
