// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision.impl

import android.content.Context
import dev.rotateyes.camera.CapturedYuvFrame
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.vision.DetectorFrameResult
import dev.rotateyes.vision.FaceOrientationDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * High-efficiency offline face + 5-point landmark detector powered by Tencent ncnn
 * (C++ ARMv8.2 FP16 + big-core pinning) running OpenCV Zoo YuNet weights.
 */
class NcnnYuNetDetector(
    private val context: Context,
    private val paramAssetPath: String = "models/yunet.ncnn.param",
    private val binAssetPath: String = "models/yunet.ncnn.bin",
    private val numThreads: Int = 2
) : FaceOrientationDetector {

    override val engineName: String = "ncnn FP16 (大核) + YuNet"

    @Volatile
    private var nativeHandle: Long = 0L

    override suspend fun initialize(): Boolean {
        if (isInitialized()) return true
        return withContext(Dispatchers.IO) {
            synchronized(this@NcnnYuNetDetector) {
                if (!isInitialized()) {
                    nativeHandle = try {
                        NcnnYuNetNative.nativeInit(
                            assetManager = context.assets,
                            paramAssetPath = paramAssetPath,
                            binAssetPath = binAssetPath,
                            numThreads = numThreads
                        )
                    } catch (_: LinkageError) {
                        0L
                    }
                }
                isInitialized()
            }
        }
    }

    override fun isInitialized(): Boolean = nativeHandle != 0L

    // A volatile pointer alone does not prevent nativeRelease during nativeDetectYuv.
    @Synchronized
    override fun detectFromYuv(
        frame: CapturedYuvFrame,
        cwRotateDeg: Int,
        maxLongEdge: Int,
        scoreThreshold: Float,
        nmsThreshold: Float,
        enhanceLowLight: Boolean,
        returnPreviewRgba: Boolean,
        expandPartialFaceCanvas: Boolean
    ): DetectorFrameResult {
        val handle = nativeHandle
        if (handle == 0L) {
            return DetectorFrameResult(
                detections = emptyList(),
                rotatedWidth = 0,
                rotatedHeight = 0,
                meanLuma = 0f,
                previewRgba = null
            )
        }

        val raw = NcnnYuNetNative.nativeDetectYuv(
            handle = handle,
            yPlane = frame.yPlane,
            uPlane = frame.uPlane,
            vPlane = frame.vPlane,
            srcWidth = frame.width,
            srcHeight = frame.height,
            yRowStride = frame.yRowStride,
            uvRowStride = frame.uvRowStride,
            uvPixelStride = frame.uvPixelStride,
            cwRotateDeg = cwRotateDeg,
            maxLongEdge = maxLongEdge,
            scoreThreshold = scoreThreshold,
            nmsThreshold = nmsThreshold,
            enhanceLowLight = enhanceLowLight,
            returnPreviewRgba = returnPreviewRgba,
            expandPartialFaceCanvas = expandPartialFaceCanvas
        ) ?: throw IllegalStateException("前摄图像无效或预处理失败")

        val flat = raw.detectionsFlat
        val count = flat.size / 15
        val detections = ArrayList<FaceDetection>(count)
        for (i in 0 until count) {
            val o = i * 15
            detections.add(
                FaceDetection(
                    x = flat[o],
                    y = flat[o + 1],
                    width = flat[o + 2],
                    height = flat[o + 3],
                    rightEye = Point2D(flat[o + 4], flat[o + 5]),
                    leftEye = Point2D(flat[o + 6], flat[o + 7]),
                    nose = Point2D(flat[o + 8], flat[o + 9]),
                    rightMouth = Point2D(flat[o + 10], flat[o + 11]),
                    leftMouth = Point2D(flat[o + 12], flat[o + 13]),
                    score = flat[o + 14]
                )
            )
        }

        return DetectorFrameResult(
            detections = detections,
            rotatedWidth = raw.rotatedWidth,
            rotatedHeight = raw.rotatedHeight,
            meanLuma = raw.meanLuma,
            previewRgba = raw.previewRgba
        )
    }

    @Synchronized
    override fun close() {
        val handle = nativeHandle
        nativeHandle = 0L
        if (handle != 0L) {
            NcnnYuNetNative.nativeRelease(handle)
        }
    }
}
