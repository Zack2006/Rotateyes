// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeImagesTest {
    @Test
    fun onlyRequestedPreviewSurvivesAcrossPassesAndCameras() {
        val loser = byteArrayOf(1)
        val oldPreview = byteArrayOf(2)
        val selected = byteArrayOf(3)
        ProbeImages().use {
            it.track(loser)
            it.track(oldPreview)
            it.discard(loser)
            assertArrayEquals(byteArrayOf(0), loser)
            it.track(selected)
            it.transfer(selected)
        }
        assertArrayEquals(byteArrayOf(0), oldPreview)
        assertArrayEquals(byteArrayOf(3), selected)
    }

    @Test
    fun cancellationWipesPartialPassAndPropagates() {
        val image = byteArrayOf(1, 2, 3)
        val failure = runCatching {
            ProbeImages().use {
                it.track(image)
                throw CancellationException("screen off")
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertArrayEquals(ByteArray(3), image)
    }
}
