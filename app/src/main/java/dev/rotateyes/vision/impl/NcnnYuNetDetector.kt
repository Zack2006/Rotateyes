// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision.impl

import android.content.Context
import dev.rotateyes.camera.CapturedYuvFrame
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.vision.CanvasExpandMode
import dev.rotateyes.vision.DetectorFrameResult
import dev.rotateyes.vision.FaceOrientationDetector
import dev.rotateyes.vision.FusedDarkFrameResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Adaptive CPU thread budget for one-shot offline inference (2 on quad-core, 3 on hexa-core,
 * 4 on octa-core+ SoCs) to accelerate one-shot vision passes without saturating UI threads.
 */
internal fun defaultInferenceThreads(
    availableProcessors: Int = Runtime.getRuntime().availableProcessors()
): Int = (availableProcessors / 2).coerceIn(2, 4)

/**
 * High-efficiency offline face + 5-point landmark detector powered by Tencent ncnn
 * (C++ ARMv8.2 FP16 + big-core pinning) running OpenCV Zoo YuNet weights.
 */
class NcnnYuNetDetector(
    private val context: Context,
    private val paramAssetPath: String = "models/yunet.ncnn.param",
    private val binAssetPath: String = "models/yunet.ncnn.bin",
    private val numThreads: Int = defaultInferenceThreads()
) : FaceOrientationDetector {

    override val engineName: String = "ncnn FP16 + YuNet"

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
        returnBgr: Boolean,
        canvasExpandMode: CanvasExpandMode
    ): DetectorFrameResult {
        val handle = nativeHandle
        if (handle == 0L) {
            return DetectorFrameResult(
                detections = emptyList(),
                rotatedWidth = 0,
                rotatedHeight = 0,
                meanLuma = 0f,
                bgr = null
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
            returnBgr = returnBgr,
            canvasExpandMode = canvasExpandMode.nativeCode
        ) ?: throw IllegalStateException("前摄图像无效或离线视觉处理失败")

        val flat = raw.detectionsFlat
        return try {
            val detections = decodeFlatDetections(flat)
            DetectorFrameResult(
                detections = detections,
                rotatedWidth = raw.rotatedWidth,
                rotatedHeight = raw.rotatedHeight,
                meanLuma = raw.meanLuma,
                bgr = raw.bgr
            )
        } catch (t: Throwable) {
            raw.bgr?.fill(0)
            throw t
        } finally {
            flat.fill(0f)
        }
    }

    @Synchronized
    override fun detectFromBgrRotated(
        bgr: ByteArray,
        srcWidth: Int,
        srcHeight: Int,
        relCwRotateDeg: Int,
        scoreThreshold: Float,
        nmsThreshold: Float
    ): List<FaceDetection>? {
        val handle = nativeHandle
        if (handle == 0L) return emptyList()
        val flat = NcnnYuNetNative.nativeDetectBgrRotated(
            handle = handle,
            bgr = bgr,
            srcWidth = srcWidth,
            srcHeight = srcHeight,
            relCwRotateDeg = relCwRotateDeg,
            scoreThreshold = scoreThreshold,
            nmsThreshold = nmsThreshold
        ) ?: throw IllegalStateException("离线视觉旋转推理失败")
        return try {
            decodeFlatDetections(flat)
        } finally {
            flat.fill(0f)
        }
    }

    private fun decodeFlatDetections(flat: FloatArray): List<FaceDetection> {
        val count = flat.size / 15
        if (count == 0) return emptyList()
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
        return detections
    }

    override fun fuseAndRestoreDarkBurst(frames: List<CapturedYuvFrame>): FusedDarkFrameResult? {
        if (frames.size !in 1..8) return null
        val first = frames.first()
        if (frames.any {
                it.cameraId != first.cameraId || it.sensorOrientationDeg != first.sensorOrientationDeg ||
                    it.width != first.width || it.height != first.height
            }) return null
        val out = try {
            NcnnYuNetNative.nativeFuseAndRestoreDarkBurst(
                yPlanes = Array(frames.size) { frames[it].yPlane },
                uPlanes = Array(frames.size) { frames[it].uPlane },
                vPlanes = Array(frames.size) { frames[it].vPlane },
                yRowStrides = IntArray(frames.size) { frames[it].yRowStride },
                uvRowStrides = IntArray(frames.size) { frames[it].uvRowStride },
                uvPixelStrides = IntArray(frames.size) { frames[it].uvPixelStride },
                width = first.width,
                height = first.height
            )
        } catch (_: LinkageError) {
            null
        } ?: return null

        return try {
            val uvWidth = (out.width + 1) / 2
            val restored = CapturedYuvFrame(
                cameraId = first.cameraId,
                width = out.width,
                height = out.height,
                sensorOrientationDeg = first.sensorOrientationDeg,
                yPlane = out.yPlane,
                uPlane = out.uPlane,
                vPlane = out.vPlane,
                yRowStride = out.width,
                uvRowStride = uvWidth,
                uvPixelStride = 1,
                captureDurationMs = frames.last().captureDurationMs,
                activePhysicalCameraId = first.activePhysicalCameraId,
                physicalCameraIdSource = first.physicalCameraIdSource,
                halRotateAndCropMode = first.halRotateAndCropMode,
                rawSensorOrientationDeg = first.rawSensorOrientationDeg
            )
            FusedDarkFrameResult(
                frame = restored,
                rawMeanLuma = out.rawMeanLuma,
                alignedFrames = out.alignedFrames,
                droppedFrames = out.droppedFrames
            )
        } catch (t: Throwable) {
            out.yPlane.fill(0)
            out.uPlane.fill(0)
            out.vPlane.fill(0)
            throw t
        }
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
