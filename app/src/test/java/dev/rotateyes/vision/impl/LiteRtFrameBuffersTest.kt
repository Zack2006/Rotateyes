// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision.impl

import dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.FrameBuffers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LiteRtFrameBuffersTest {
    @Test
    fun blazeClearsEveryAnchorOncePerDirtyFrame() {
        val buffers = FrameBuffers(2)
        val scores = Array(896) { floatArrayOf(1f) }
        val regressions = Array(896) { FloatArray(16) { Float.NaN } }
        val input = buffers.stageBlaze(ByteArray(12), 2, 2, 1f, 0f, 0f)
        buffers.clearBlaze(scores, regressions)
        assertTrue(input.all { it == 0f })
        assertTrue(scores.all { it.single() == 0f })
        assertTrue(regressions.all { row -> row.all { it == 0f } })

        regressions.last()[15] = 1f
        buffers.clearBlaze(scores, regressions)
        assertEquals(1f, regressions.last()[15], 0f)
        buffers.stageBlaze(ByteArray(12), 2, 2, 1f, 0f, 0f)
        buffers.clearBlaze(scores, regressions)
        assertEquals(0f, regressions.last()[15], 0f)
    }

    @Test
    fun meshScrubsAllXyzAndAuxiliaryOutputsEvenAfterPartialConversion() {
        val buffers = FrameBuffers(2)
        val points = FloatArray(478 * 3) { it + 1f }
        val flag = floatArrayOf(10f)
        val auxiliary = floatArrayOf(5f)
        val input = buffers.stageMesh(ByteArray(12) { 1 }, 2, 2, 1f, -0.5f, -0.5f)
        buffers.clearMesh(points, flag, auxiliary)
        assertTrue(input.all { it == 0f })
        assertTrue(points.all { it == 0f })
        assertEquals(0f, flag.single(), 0f)
        assertEquals(0f, auxiliary.single(), 0f)

        points[2] = 3f
        buffers.clearMesh(points, flag, auxiliary)
        assertEquals(3f, points[2], 0f)
        val failure = runCatching { buffers.stageMesh(ByteArray(3) { 1 }, 2, 2, 1f, -0.5f, -0.5f) }
        assertTrue(failure.exceptionOrNull() is IndexOutOfBoundsException)
        buffers.clearMesh(points, flag, auxiliary)
        assertTrue(input.all { it == 0f })
        assertTrue(points.all { it == 0f })
    }

    @Test
    fun packedBgrMatchesLegacyRgbaAcrossPaddingUpscalingAndClippedCrops() {
        val blaze = FrameBuffers(128)
        val mesh = FrameBuffers(256)
        val random = Random(42)
        for ((w, h) in listOf(1 to 1, 65 to 49, 240 to 320, 321 to 237, 256 to 256)) {
            // Keep the legacy four-channel reference independent of the packed model input.
            val rgba = random.nextBytes(w * h * 4)
            val bgr = ByteArray(w * h * 3)
            for (pixel in 0 until w * h) {
                bgr[pixel * 3] = rgba[pixel * 4 + 2]
                bgr[pixel * 3 + 1] = rgba[pixel * 4 + 1]
                bgr[pixel * 3 + 2] = rgba[pixel * 4]
            }
            val side = maxOf(w, h)
            val padX = (side - w) * 0.5f
            val padY = (side - h) * 0.5f
            val scale = side / 128f
            val expected = FloatArray(128 * 128 * 3) { i ->
                val x = ((i / 3 % 128 + 0.5f) * scale - padX).toInt()
                val y = ((i / 3 / 128 + 0.5f) * scale - padY).toInt()
                val value = if (x in 0 until w && y in 0 until h) {
                    rgba[(y * w + x) * 4 + i % 3].toInt() and 255
                } else 0
                (value - 127.5f) / 127.5f
            }
            assertArrayEquals(expected, blaze.stageBlaze(bgr, w, h, scale, padX, padY), 0f)

            for (step in listOf(0.05f, 0.492f, 1f, 1.72f)) {
                val left = w * 0.35f - 128f * step
                val top = h * 0.55f - 128f * step
                val crop = FloatArray(256 * 256 * 3) { i ->
                    val x = (left + (i / 3 % 256 + 0.5f) * step + 0.5f).toInt()
                    val y = (top + (i / 3 / 256 + 0.5f) * step + 0.5f).toInt()
                    if (x in 0 until w && y in 0 until h) {
                        (rgba[(y * w + x) * 4 + i % 3].toInt() and 255) / 255f
                    } else 0f
                }
                assertArrayEquals(crop, mesh.stageMesh(bgr, w, h, step, left, top), 0f)
            }
        }
    }
}
