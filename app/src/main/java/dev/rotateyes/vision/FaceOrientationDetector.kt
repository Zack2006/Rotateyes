// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision

import dev.rotateyes.camera.CapturedYuvFrame
import dev.rotateyes.core.model.FaceDetection
import java.io.Closeable

data class DetectorFrameResult(
    val detections: List<FaceDetection>,
    val rotatedWidth: Int,
    val rotatedHeight: Int,
    val meanLuma: Float,
    val previewRgba: ByteArray? = null
)

/**
 * Runtime-agnostic face + 5-point landmark detector abstraction.
 * Primary implementation: [dev.rotateyes.vision.impl.NcnnYuNetDetector] (ncnn C++ ARMv8.2 FP16 + YuNet).
 */
interface FaceOrientationDetector : Closeable {
    val engineName: String
    suspend fun initialize(): Boolean
    fun isInitialized(): Boolean
    fun detectFromYuv(
        frame: CapturedYuvFrame,
        cwRotateDeg: Int,
        maxLongEdge: Int = 256,
        scoreThreshold: Float = 0.62f,
        nmsThreshold: Float = 0.30f,
        enhanceLowLight: Boolean = false,
        returnPreviewRgba: Boolean = false,
        expandPartialFaceCanvas: Boolean = false
    ): DetectorFrameResult
}
