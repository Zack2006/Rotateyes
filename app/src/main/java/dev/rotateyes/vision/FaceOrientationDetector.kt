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
    val bgr: ByteArray? = null
)

/**
 * Compact restored YUV_420_888 frame produced by multi-frame dark-rescue fusion + sliding-window
 * denoising + noise-guarded 4x4 Tiled CLAHE. Callers MUST clear [frame] in a finally block.
 */
data class FusedDarkFrameResult(
    val frame: CapturedYuvFrame,
    val rawMeanLuma: Float,
    val alignedFrames: Int,
    val droppedFrames: Int
)

enum class CanvasExpandMode(val nativeCode: Int) {
    NONE(0),
    NEUTRAL_BORDER(1),
    MIRROR_SIDES(2)
}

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
        returnBgr: Boolean = false,
        expandPartialFaceCanvas: Boolean = false
    ): DetectorFrameResult

    fun detectFromYuv(
        frame: CapturedYuvFrame,
        cwRotateDeg: Int,
        maxLongEdge: Int,
        scoreThreshold: Float,
        nmsThreshold: Float,
        enhanceLowLight: Boolean,
        returnBgr: Boolean,
        canvasExpandMode: CanvasExpandMode
    ): DetectorFrameResult = detectFromYuv(
        frame = frame,
        cwRotateDeg = cwRotateDeg,
        maxLongEdge = maxLongEdge,
        scoreThreshold = scoreThreshold,
        nmsThreshold = nmsThreshold,
        enhanceLowLight = enhanceLowLight,
        returnBgr = returnBgr,
        expandPartialFaceCanvas = canvasExpandMode != CanvasExpandMode.NONE
    )

    /**
     * Fuses 1..8 same-size dark YUV_420_888 frames with motion-gated alignment, sliding-window
     * denoising, and 4x4 Tiled CLAHE. Returns null if unavailable or input is invalid.
     */
    fun fuseAndRestoreDarkBurst(frames: List<CapturedYuvFrame>): FusedDarkFrameResult? = null
}
