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
    fun diagnosticPreviewMatchesOriginalRgbaAndWipesBgr() {
        val bgr = kotlin.random.Random(86).nextBytes(89 * 53 * 3)
        val expected = ByteArray(89 * 53 * 4) { i ->
            if (i % 4 == 3) 0xff.toByte() else bgr[i / 4 * 3 + 2 - i % 4]
        }
        val preview = ProbeImages().use {
            it.track(bgr)
            it.renderPreview(bgr, 89, 53).also { pixels -> it.transfer(pixels) }
        }
        assertArrayEquals(ByteArray(bgr.size), bgr)
        assertArrayEquals(expected, preview)
    }

    @Test
    fun unclaimedPreviewIsWipedAndBadDimensionsAreRejected() {
        val bgr = byteArrayOf(5, 6, 7)
        val preview = ProbeImages().use {
            it.track(bgr)
            for (size in listOf(-1, 0, 2, Int.MAX_VALUE)) {
                val failure = runCatching { it.renderPreview(bgr, size, size) }.exceptionOrNull()
                assertTrue(failure is IllegalArgumentException)
            }
            it.renderPreview(bgr, 1, 1)
        }
        assertArrayEquals(ByteArray(4), preview)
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
