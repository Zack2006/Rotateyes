// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.camera

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeoutException

class CameraCaptureTest {
    @Test
    fun individualWatchdogAllowsTheNextCameraToRun() = runTest {
        val failure = runCatching {
            withCameraWatchdog(100) {
                delay(200)
                "late"
            }
        }.exceptionOrNull()
        assertTrue(failure is TimeoutException)
        assertEquals("inner", withCameraWatchdog(100) { "inner" })
    }

    @Test
    fun outerProbeTimeoutStillCancelsTheCapture() = runTest {
        val result = withTimeoutOrNull(50) {
            withCameraWatchdog(100) {
                delay(200)
                "late"
            }
        }
        assertNull(result)
    }

    @Test
    fun clearScrubsEachPlaneIncludingPadding() {
        val frame = CapturedYuvFrame(
            cameraId = "1", width = 2, height = 2, sensorOrientationDeg = 270,
            yPlane = ByteArray(8) { 99 }, uPlane = byteArrayOf(1, 2), vPlane = byteArrayOf(3, 4),
            yRowStride = 4, uvRowStride = 2, uvPixelStride = 2, captureDurationMs = 100
        )
        frame.clear()
        assertTrue(listOf(frame.yPlane, frame.uPlane, frame.vPlane).all { plane ->
            plane.all { it.toInt() == 0 }
        })
    }
}
