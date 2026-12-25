// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeskEvidenceTest {
    @Test
    fun requiresSeparateRecentDeliveriesAndStartsOverAfterGapsOrResets() {
        val desk = DeskEvidence()
        assertFalse(desk.isFresh(0))
        repeat(3) { desk.accept(0, true, 9.81f) }
        assertFalse(desk.isFresh(50))
        desk.accept(50, true, 9.81f)
        assertTrue(desk.isFresh(50))
        assertFalse(desk.isFresh(49))
        assertFalse(desk.isFresh(220))
        desk.accept(230, true, 9.81f)
        assertFalse(desk.isFresh(230))
        desk.accept(310, true, 9.81f)
        assertTrue(desk.isFresh(390))
        desk.reset()
        assertFalse(desk.isFresh(390))
        desk.accept(390, true, 9.81f)
        assertFalse(desk.isFresh(390))
    }

    @Test
    fun overheadUprightAndInvalidReadingsBreakTheFaceUpSequence() {
        for ((flat, z) in listOf(true to -9.81f, false to 3f, true to 0f,
            true to Float.NaN, true to Float.POSITIVE_INFINITY)) {
            val desk = DeskEvidence()
            desk.accept(0, true, 9.81f)
            desk.accept(50, true, 9.81f)
            desk.accept(100, flat, z)
            assertFalse(desk.isFresh(100))
            desk.accept(150, true, 9.81f)
            assertFalse(desk.isFresh(150))
        }
    }
}
