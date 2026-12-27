// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision.impl

import android.content.res.AssetManager

/**
 * Flattened JNI return payload from native ncnn YuNet inference.
 * Each detection occupies 15 consecutive floats:
 * [x, y, w, h, rightEyeX, rightEyeY, leftEyeX, leftEyeY, noseX, noseY, rightMouthX, rightMouthY, leftMouthX, leftMouthY, score]
 */
class NativeProbeOutput(
    val detectionsFlat: FloatArray,
    val rotatedWidth: Int,
    val rotatedHeight: Int,
    val meanLuma: Float,
    val bgr: ByteArray?
)

class NativeFusedYuvOutput(
    val yPlane: ByteArray,
    val uPlane: ByteArray,
    val vPlane: ByteArray,
    val width: Int,
    val height: Int,
    val rawMeanLuma: Float,
    val alignedFrames: Int,
    val droppedFrames: Int
)

internal object NcnnYuNetNative {
    init {
        System.loadLibrary("rotateyes_vision")
    }

    external fun nativeInit(
        assetManager: AssetManager,
        paramAssetPath: String,
        binAssetPath: String,
        numThreads: Int
    ): Long

    external fun nativeDetectYuv(
        handle: Long,
        yPlane: ByteArray,
        uPlane: ByteArray,
        vPlane: ByteArray,
        srcWidth: Int,
        srcHeight: Int,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        cwRotateDeg: Int,
        maxLongEdge: Int,
        scoreThreshold: Float,
        nmsThreshold: Float,
        enhanceLowLight: Boolean,
        returnBgr: Boolean,
        canvasExpandMode: Int = 0
    ): NativeProbeOutput?

    external fun nativeDetectBgrRotated(
        handle: Long,
        bgr: ByteArray,
        srcWidth: Int,
        srcHeight: Int,
        relCwRotateDeg: Int,
        scoreThreshold: Float,
        nmsThreshold: Float
    ): FloatArray?

    external fun nativeFuseAndRestoreDarkBurst(
        yPlanes: Array<ByteArray>,
        uPlanes: Array<ByteArray>,
        vPlanes: Array<ByteArray>,
        yRowStrides: IntArray,
        uvRowStrides: IntArray,
        uvPixelStrides: IntArray,
        width: Int,
        height: Int
    ): NativeFusedYuvOutput?

    external fun nativeRelease(handle: Long)
}
