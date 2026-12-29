// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision.impl

import dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.BlazeView
import dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.FrameBuffers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.floor
import kotlin.random.Random

class LiteRtFrameBuffersTest {
    private fun FloatBuffer.toFloatArray(): FloatArray = FloatArray(capacity()) { get(it) }
    private fun FloatBuffer.allZero(): Boolean = (0 until capacity()).all { get(it) == 0f }

    @Test
    fun anchorSelectionRejectsCorruptOutputsAndPreservesFirstTie() {
        val scores = java.nio.FloatBuffer.allocate(896)
        scores.put(2, 7f)
        scores.put(895, 7f)
        assertEquals(2, LiteRtAnatomyVerifier.bestBlazeAnchor(scores, 896))
        assertEquals(-1, LiteRtAnatomyVerifier.bestBlazeAnchor(scores, 897))
        assertEquals(-1, LiteRtAnatomyVerifier.bestBlazeAnchor(scores, 0))
        for (bad in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)) {
            for (index in listOf(0, 101, 894)) {
                scores.put(index, bad)
                assertEquals(-1, LiteRtAnatomyVerifier.bestBlazeAnchor(scores, 896))
                scores.put(index, 0f)
            }
        }
        assertEquals(0, scores.position())
    }

    @Test
    fun quarterTurnsMatchPhysicalRotationWithOddPaddingAndReuseTheSameTensor() {
        val input = FrameBuffers(128)
        val reference = FrameBuffers(128)
        val random = Random(810)
        var previous: FloatBuffer? = null
        for ((width, height) in listOf(
            256 to 192, 192 to 256, 321 to 238, 81 to 59, 47 to 68,
            256 to 256, 1 to 9, 8 to 1, 1 to 1
        )) {
            val source = random.nextBytes(width * height * 3)
            val original = source.copyOf()
            val side = maxOf(width, height)
            val scale = side / 128f
            val padX = (side - height) * 0.5f
            val padY = (side - width) * 0.5f
            for (view in listOf(BlazeView.CLOCKWISE, BlazeView.UPSIDE_DOWN, BlazeView.COUNTERCLOCKWISE)) {
                val turned = view == BlazeView.CLOCKWISE || view == BlazeView.COUNTERCLOCKWISE
                val outW = if (turned) height else width
                val outH = if (turned) width else height
                val vPadX = (side - outW) * 0.5f
                val vPadY = (side - outH) * 0.5f
                // Forward-map every source pixel into a real rotated frame as the reference.
                val rotated = ByteArray(source.size)
                for (y in 0 until height) for (x in 0 until width) {
                    val dx = when (view) {
                        BlazeView.CLOCKWISE -> height - 1 - y
                        BlazeView.UPSIDE_DOWN -> width - 1 - x
                        BlazeView.COUNTERCLOCKWISE -> y
                        BlazeView.DIRECT -> x
                    }
                    val dy = when (view) {
                        BlazeView.CLOCKWISE -> x
                        BlazeView.UPSIDE_DOWN -> height - 1 - y
                        BlazeView.COUNTERCLOCKWISE -> width - 1 - x
                        BlazeView.DIRECT -> y
                    }
                    val start = (y * width + x) * 3
                    source.copyInto(rotated, (dy * outW + dx) * 3, start, start + 3)
                }
                val expected = reference.stageBlaze(rotated, outW, outH, scale, vPadX, vPadY)
                val actual = input.stageBlaze(source, width, height, scale, vPadX, vPadY, view)
                assertEquals(0, actual.position())
                assertArrayEquals("$view ${width}x$height", expected.toFloatArray(), actual.toFloatArray(), 0f)
                previous?.let { assertSame(it, actual) }
                previous = actual
                input.clearBlaze(null, null)
                assertTrue(actual.allZero())
                assertTrue(input.rowBuffer.all { it == 0f })

                // Also verify stageMesh on the exact same rotated view (including clipped crop borders).
                val meshCropX = -3.25f
                val meshCropY = 1.75f
                val meshStep = maxOf(outW, outH) / 96f
                val expectedMesh = reference.stageMesh(rotated, outW, outH, meshStep, meshCropX, meshCropY)
                val actualMesh = input.stageMesh(source, width, height, meshStep, meshCropX, meshCropY, view)
                assertEquals(0, actualMesh.position())
                assertArrayEquals("mesh-$view ${width}x$height", expectedMesh.toFloatArray(), actualMesh.toFloatArray(), 0f)
                input.clearBlaze(null, null)
            }
            assertArrayEquals(original, source)
        }
    }

    @Test
    fun blazeClearsEveryAnchorOncePerDirtyFrame() {
        val buffers = FrameBuffers(2)
        val scores = ByteBuffer.allocateDirect(896 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val regressions = ByteBuffer.allocateDirect(896 * 16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in 0 until 896) scores.put(i, 1f)
        for (i in 0 until 896 * 16) regressions.put(i, Float.NaN)
        val input = buffers.stageBlaze(ByteArray(12), 2, 2, 1f, 0f, 0f)
        buffers.clearBlaze(scores, regressions)
        assertTrue(input.allZero())
        assertTrue(buffers.rowBuffer.all { it == 0f })
        assertEquals(0, input.position())
        assertTrue((0 until 896).all { scores.get(it) == 0f })
        assertTrue((0 until 896 * 16).all { regressions.get(it) == 0f })

        val lastRegIdx = 896 * 16 - 1
        regressions.put(lastRegIdx, 1f)
        buffers.clearBlaze(scores, regressions)
        assertEquals(1f, regressions.get(lastRegIdx), 0f)
        buffers.stageBlaze(ByteArray(12), 2, 2, 1f, 0f, 0f)
        buffers.clearBlaze(scores, regressions)
        assertEquals(0f, regressions.get(lastRegIdx), 0f)
    }

    @Test
    fun meshScrubsAllXyzAndAuxiliaryOutputsEvenAfterPartialConversion() {
        val buffers = FrameBuffers(2)
        val points = FloatArray(478 * 3) { it + 1f }
        val flag = floatArrayOf(10f)
        val auxiliary = floatArrayOf(5f)
        val input = buffers.stageMesh(ByteArray(12) { 1 }, 2, 2, 1f, -0.5f, -0.5f)
        buffers.clearMesh(points, flag, auxiliary)
        assertTrue(input.allZero())
        assertTrue(buffers.rowBuffer.all { it == 0f })
        assertTrue(points.all { it == 0f })
        assertEquals(0f, flag.single(), 0f)
        assertEquals(0f, auxiliary.single(), 0f)

        points[2] = 3f
        buffers.clearMesh(points, flag, auxiliary)
        assertEquals(3f, points[2], 0f)
        val failure = runCatching { buffers.stageMesh(ByteArray(3) { 1 }, 2, 2, 1f, 0f, 0f) }
        assertTrue(failure.exceptionOrNull() is IndexOutOfBoundsException)
        buffers.clearMesh(points, flag, auxiliary)
        assertTrue(input.allZero())
        assertTrue(buffers.rowBuffer.all { it == 0f })
        assertEquals(0, input.position())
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
                val x = floor((i / 3 % 128 + 0.5f) * scale - padX).toInt()
                val y = floor((i / 3 / 128 + 0.5f) * scale - padY).toInt()
                val value = if (x in 0 until w && y in 0 until h) {
                    rgba[(y * w + x) * 4 + i % 3].toInt() and 255
                } else 0
                (value - 127.5f) / 127.5f
            }
            assertArrayEquals(expected, blaze.stageBlaze(bgr, w, h, scale, padX, padY).toFloatArray(), 0f)

            for (step in listOf(0.05f, 0.492f, 1f, 1.72f)) {
                val left = w * 0.35f - 128f * step
                val top = h * 0.55f - 128f * step
                val crop = FloatArray(256 * 256 * 3) { i ->
                    val dx = i / 3 % 256
                    val dy = i / 3 / 256
                    val ch = i % 3
                    val vx = (left + (dx + 0.5f) * step - 0.5f).coerceIn(0f, (w - 1).toFloat())
                    val vy = (top + (dy + 0.5f) * step - 0.5f).coerceIn(0f, (h - 1).toFloat())
                    val x0 = floor(vx).toInt().coerceIn(0, w - 1)
                    val x1 = minOf(x0 + 1, w - 1)
                    val y0 = floor(vy).toInt().coerceIn(0, h - 1)
                    val y1 = minOf(y0 + 1, h - 1)
                    val wx = vx - x0
                    val wy = vy - y0
                    val c00 = rgba[(y0 * w + x0) * 4 + ch].toInt() and 255
                    val c10 = rgba[(y0 * w + x1) * 4 + ch].toInt() and 255
                    val c01 = rgba[(y1 * w + x0) * 4 + ch].toInt() and 255
                    val c11 = rgba[(y1 * w + x1) * 4 + ch].toInt() and 255
                    val blended = c00 * ((1f - wx) * (1f - wy)) +
                        c10 * (wx * (1f - wy)) +
                        c01 * ((1f - wx) * wy) +
                        c11 * (wx * wy)
                    blended / 255f
                }
                assertArrayEquals(crop, mesh.stageMesh(bgr, w, h, step, left, top).toFloatArray(), 1e-6f)
            }
        }
    }
}
