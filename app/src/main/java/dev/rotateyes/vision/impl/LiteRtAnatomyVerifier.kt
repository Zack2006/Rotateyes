// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision.impl

import android.content.Context
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.model.AnatomyLandmarks
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.vision.AnatomicalOrientationVerifier
import dev.rotateyes.vision.BlazeFaceDetection
import dev.rotateyes.vision.MeshVerificationResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min

/**
 * High-efficiency offline LiteRT (XNNPACK CPU) verifier running two complementary MediaPipe models:
 * - blaze_face_short_range.tflite (225 KB): 128x128 selfie face detector with 6 keypoints incl. ears
 * - face_landmarks_detector.tflite (2.5 MB): 256x256 478-pt 3D FaceMesh (forehead, eyes, nose, lips, chin, ears)
 *
 * Hot-path efficiency design:
 * - Lazily allocated reusable staging arrays, FloatBuffers, index LUTs, and output maps.
 * - Precomputed 256-entry normalization LUTs + bulk FloatBuffer.put() instead of 196k per-pixel putFloat().
 * - mmap zero-copy model loading from uncompressed APK assets.
 */
class LiteRtAnatomyVerifier(
    private val context: Context,
    private val blazeAssetPath: String = "models/blaze_face_short_range.tflite",
    private val meshAssetPath: String = "models/face_landmarks_detector.tflite",
    private val numThreads: Int = 2
) : AnatomicalOrientationVerifier {

    private val runLock = Any()

    @Volatile
    private var blazeInterpreter: Interpreter? = null

    @Volatile
    private var meshInterpreter: Interpreter? = null

    private var blazeScoreOutputIdx: Int = 1
    private var blazeNumAnchors: Int = 896
    private var meshLandmarksOutputIdx: Int = 0
    private var meshFlagOutputIdx: Int = 1

    // Keep ~1.9 MiB of pixel buffers out of the camera-free standalone rules mode.
    private class ImageInput(size: Int) {
        private val staging = FloatArray(size * size * 3)
        private var dirty = false

        fun beginWrite(): FloatArray {
            // Mark before conversion so an exception halfway through still scrubs this frame.
            dirty = true
            return staging
        }

        val columns = IntArray(size)
        private val bytes = ByteBuffer.allocateDirect(staging.size * 4).order(ByteOrder.nativeOrder())
        private val floats: FloatBuffer = bytes.asFloatBuffer()
        private val inputs = arrayOf<Any>(bytes)

        fun run(interpreter: Interpreter, outputs: Map<Int, Any>) {
            floats.rewind()
            floats.put(staging)
            bytes.rewind()
            interpreter.runForMultipleInputsOutputs(inputs, outputs)
        }

        fun clear() {
            // A unanimous fast path skips FaceMesh. Its buffers may exist from an earlier
            // probe, but have already been zeroed and need no further memory traffic.
            if (!dirty) return
            staging.fill(0f)
            floats.rewind()
            floats.put(staging)
            dirty = false
        }
    }

    private val blazeInput = lazy { ImageInput(BLAZE_SIZE) }
    private val meshInput = lazy { ImageInput(MESH_SIZE) }
    private lateinit var blazeScoresOut: Array<Array<FloatArray>>
    private lateinit var blazeRegOut: Array<Array<FloatArray>>
    private val blazeOutputsMap = HashMap<Int, Any>(2)

    private val meshPtsOut: Array<Array<Array<FloatArray>>> = Array(1) { Array(1) { Array(1) { FloatArray(478 * 3) } } }
    private val meshFlagOut: Array<Array<Array<FloatArray>>> = Array(1) { Array(1) { Array(1) { FloatArray(1) } } }
    private val meshAuxOut: Array<FloatArray> = Array(1) { FloatArray(1) }
    private val meshOutputsMap = HashMap<Int, Any>(4)

    override suspend fun initialize(): Boolean {
        if (isInitialized()) return true
        return withContext(Dispatchers.IO) {
            synchronized(runLock) { isInitialized() || loadModels() }
        }
    }

    private fun loadModels(): Boolean {
        var blaze: Interpreter? = null
        var mesh: Interpreter? = null
        try {
            val opts = Interpreter.Options().apply {
                setNumThreads(numThreads)
                setUseXNNPACK(true)
            }
            blaze = Interpreter(loadMappedAsset(blazeAssetPath), opts)
            mesh = Interpreter(loadMappedAsset(meshAssetPath), opts)

            for (i in 0 until blaze.outputTensorCount) {
                val shape = blaze.getOutputTensor(i).shape()
                if (shape.size == 3 && shape[2] == 1) {
                    blazeScoreOutputIdx = i
                    blazeNumAnchors = shape[1]
                    blazeScoresOut = Array(1) { Array(blazeNumAnchors) { FloatArray(1) } }
                } else if (shape.size == 3 && shape[2] == 16) {
                    blazeRegOut = Array(1) { Array(shape[1]) { FloatArray(16) } }
                }
            }
            blazeOutputsMap.clear()
            blazeOutputsMap[blazeScoreOutputIdx] = blazeScoresOut
            blazeOutputsMap[if (blazeScoreOutputIdx == 0) 1 else 0] = blazeRegOut

            for (i in 0 until mesh.outputTensorCount) {
                val shape = mesh.getOutputTensor(i).shape()
                val elems = shape.fold(1) { acc, v -> acc * v }
                if (elems == 478 * 3) {
                    meshLandmarksOutputIdx = i
                } else if (elems == 1 && shape.size == 4) {
                    meshFlagOutputIdx = i
                }
            }
            meshOutputsMap.clear()
            for (i in 0 until mesh.outputTensorCount) {
                meshOutputsMap[i] = when (i) {
                    meshLandmarksOutputIdx -> meshPtsOut
                    meshFlagOutputIdx -> meshFlagOut
                    else -> meshAuxOut
                }
            }

            blazeInterpreter = blaze
            meshInterpreter = mesh
            return true
        } catch (error: Throwable) {
            runCatching { blaze?.close() }
            runCatching { mesh?.close() }
            if (error !is Exception && error !is LinkageError) throw error
            return false
        }
    }

    override fun isInitialized(): Boolean = blazeInterpreter != null && meshInterpreter != null

    override fun detectBlazeFace(rgba: ByteArray, width: Int, height: Int): BlazeFaceDetection {
        if (width <= 0 || height <= 0 || width.toLong() * height > rgba.size / 4) return BlazeFaceDetection(0f, null)

        synchronized(runLock) {
            val interp = blazeInterpreter ?: return BlazeFaceDetection(0f, null)
            val input = blazeInput.value
            val blazeSxLut = input.columns
            val side = max(width, height)
            val padX = (side - width) * 0.5f
            val padY = (side - height) * 0.5f
            val scale = side.toFloat() / BLAZE_SIZE.toFloat()

            // Precompute column source indices once outside inner loop
            for (dx in 0 until BLAZE_SIZE) {
                val sx = ((dx + 0.5f) * scale - padX).toInt()
                blazeSxLut[dx] = if (sx in 0 until width) sx * 4 else -1
            }

            val dst = input.beginWrite()
            val lut = BLAZE_NORM_LUT
            var outIdx = 0
            for (dy in 0 until BLAZE_SIZE) {
                val sy = ((dy + 0.5f) * scale - padY).toInt()
                if (sy in 0 until height) {
                    val rowBase = sy * width * 4
                    for (dx in 0 until BLAZE_SIZE) {
                        val xOff = blazeSxLut[dx]
                        if (xOff >= 0) {
                            val idx = rowBase + xOff
                            dst[outIdx] = lut[rgba[idx].toInt() and 0xFF]
                            dst[outIdx + 1] = lut[rgba[idx + 1].toInt() and 0xFF]
                            dst[outIdx + 2] = lut[rgba[idx + 2].toInt() and 0xFF]
                        } else {
                            dst[outIdx] = -1.0f
                            dst[outIdx + 1] = -1.0f
                            dst[outIdx + 2] = -1.0f
                        }
                        outIdx += 3
                    }
                } else {
                    val rowEnd = outIdx + BLAZE_SIZE * 3
                    dst.fill(-1.0f, outIdx, rowEnd)
                    outIdx = rowEnd
                }
            }

            input.run(interp, blazeOutputsMap)

            var maxLogit = -80f
            var bestIdx = -1
            val scores = blazeScoresOut[0]
            for (i in 0 until blazeNumAnchors) {
                val v = scores[i][0]
                if (v > maxLogit) {
                    maxLogit = v
                    bestIdx = i
                }
            }
            val score = CoordinateMapper.sigmoid(maxLogit)
            if (bestIdx < 0 || score < 0.35f || blazeNumAnchors != 896) {
                return BlazeFaceDetection(score, null)
            }

            // Decode MediaPipe BlazeFace Short-Range 896 SSD anchor (512 stride-8 + 384 stride-16)
            val anchorX: Float
            val anchorY: Float
            if (bestIdx < 512) {
                val cell = bestIdx / 2
                anchorX = ((cell % 16) + 0.5f) / 16f
                anchorY = ((cell / 16) + 0.5f) / 16f
            } else {
                val rel = bestIdx - 512
                val cell = rel / 6
                anchorX = ((cell % 8) + 0.5f) / 8f
                anchorY = ((cell / 8) + 0.5f) / 8f
            }

            val reg = blazeRegOut[0][bestIdx]
            val invSize = 1f / BLAZE_SIZE.toFloat()
            fun toPxX(normX: Float): Float = normX * side - padX
            fun toPxY(normY: Float): Float = normY * side - padY

            val cx = toPxX(anchorX + reg[0] * invSize)
            val cy = toPxY(anchorY + reg[1] * invSize)
            val bw = (reg[2] * invSize * side).coerceIn(12f, side * 1.4f)
            val bh = (reg[3] * invSize * side).coerceIn(12f, side * 1.4f)

            val rEye = Point2D(toPxX(anchorX + reg[4] * invSize), toPxY(anchorY + reg[5] * invSize))
            val lEye = Point2D(toPxX(anchorX + reg[6] * invSize), toPxY(anchorY + reg[7] * invSize))
            val nose = Point2D(toPxX(anchorX + reg[8] * invSize), toPxY(anchorY + reg[9] * invSize))
            val mouthX = toPxX(anchorX + reg[10] * invSize)
            val mouthY = toPxY(anchorY + reg[11] * invSize)
            val mouthHalf = bw * 0.14f

            val det = FaceDetection(
                x = cx - bw * 0.5f,
                y = cy - bh * 0.5f,
                width = bw,
                height = bh,
                score = score,
                rightEye = rEye,
                leftEye = lEye,
                nose = nose,
                rightMouth = Point2D(mouthX - mouthHalf, mouthY),
                leftMouth = Point2D(mouthX + mouthHalf, mouthY)
            )
            return BlazeFaceDetection(score, det)
        }
    }

    override fun verifyFaceMesh(
        rgba: ByteArray,
        width: Int,
        height: Int,
        faceBox: FaceDetection
    ): MeshVerificationResult {
        if (width <= 0 || height <= 0 || width.toLong() * height > rgba.size / 4) {
            return MeshVerificationResult(-50f, 0f, false, null, null)
        }

        synchronized(runLock) {
            val interp = meshInterpreter ?: return MeshVerificationResult(-50f, 0f, false, null, null)
            val input = meshInput.value
            val meshSxLut = input.columns
            val cx = faceBox.centerX
            val cy = faceBox.centerY
            val cropSide = max(faceBox.width, faceBox.height).coerceAtLeast(16f) * 1.45f
            val cropX1 = cx - cropSide * 0.5f
            val cropY1 = cy - cropSide * 0.5f
            val step = cropSide / MESH_SIZE.toFloat()

            for (dx in 0 until MESH_SIZE) {
                val sx = (cropX1 + (dx + 0.5f) * step + 0.5f).toInt()
                meshSxLut[dx] = if (sx in 0 until width) sx * 4 else -1
            }

            val dst = input.beginWrite()
            val lut = UNIT_NORM_LUT
            var outIdx = 0
            for (dy in 0 until MESH_SIZE) {
                val sy = (cropY1 + (dy + 0.5f) * step + 0.5f).toInt()
                if (sy in 0 until height) {
                    val rowBase = sy * width * 4
                    for (dx in 0 until MESH_SIZE) {
                        val xOff = meshSxLut[dx]
                        if (xOff >= 0) {
                            val idx = rowBase + xOff
                            dst[outIdx] = lut[rgba[idx].toInt() and 0xFF]
                            dst[outIdx + 1] = lut[rgba[idx + 1].toInt() and 0xFF]
                            dst[outIdx + 2] = lut[rgba[idx + 2].toInt() and 0xFF]
                        } else {
                            dst[outIdx] = 0f
                            dst[outIdx + 1] = 0f
                            dst[outIdx + 2] = 0f
                        }
                        outIdx += 3
                    }
                } else {
                    val rowEnd = outIdx + MESH_SIZE * 3
                    dst.fill(0f, outIdx, rowEnd)
                    outIdx = rowEnd
                }
            }

            input.run(interp, meshOutputsMap)

            val logit = meshFlagOut[0][0][0][0]
            val prob = CoordinateMapper.meshLogitToProb(logit)

            val pts = meshPtsOut[0][0][0]
            val invMeshSize = 1f / MESH_SIZE.toFloat()
            fun mapLandmark(landmarkIdx: Int): Point2D {
                val base = landmarkIdx * 3
                return Point2D(
                    x = cropX1 + pts[base] * invMeshSize * cropSide,
                    y = cropY1 + pts[base + 1] * invMeshSize * cropSide
                )
            }

            val forehead = mapLandmark(10)
            val rightEyeOuter = mapLandmark(33)
            val leftEyeOuter = mapLandmark(263)
            val noseTip = mapLandmark(1)
            val upperLip = mapLandmark(13)
            val lowerLip = mapLandmark(14)
            val chin = mapLandmark(152)
            val rightEar = mapLandmark(234)
            val leftEar = mapLandmark(454)

            val eyeMidY = (rightEyeOuter.y + leftEyeOuter.y) * 0.5f
            val lipMidY = (upperLip.y + lowerLip.y) * 0.5f

            // Partial-face friendly monotonic vertical polarity check:
            // At least 3 of 4 vertical anatomical intervals (forehead<eyes, eyes<nose, nose<lips,
            // lips<chin) must hold AND overall top-to-bottom polarity must never be inverted.
            // Works cleanly even when chin/mouth OR forehead is cropped off-frame!
            var orderedPairs = 0
            if (forehead.y < eyeMidY) orderedPairs++
            if (eyeMidY < noseTip.y) orderedPairs++
            if (noseTip.y < lipMidY) orderedPairs++
            if (lipMidY < chin.y) orderedPairs++

            val corePolarityOk = (forehead.y < noseTip.y) || (eyeMidY < lipMidY)
            val anatomyValid = orderedPairs >= 3 &&
                corePolarityOk &&
                (chin.y - forehead.y) >= min(faceBox.width, faceBox.height) * 0.35f

            val eyeRoll = Math.toDegrees(
                atan2(
                    (leftEyeOuter.y - rightEyeOuter.y).toDouble(),
                    (leftEyeOuter.x - rightEyeOuter.x).toDouble()
                )
            ).toFloat()

            return MeshVerificationResult(
                faceFlagLogit = logit,
                faceFlagProb = prob,
                anatomyOrderValid = anatomyValid,
                meshRollDeg = eyeRoll,
                anatomy = AnatomyLandmarks(
                    forehead = forehead,
                    rightEyeOuter = rightEyeOuter,
                    leftEyeOuter = leftEyeOuter,
                    noseTip = noseTip,
                    upperLip = upperLip,
                    lowerLip = lowerLip,
                    chin = chin,
                    rightEar = rightEar,
                    leftEar = leftEar
                )
            )
        }
    }

    override fun clearFrameBuffers() {
        synchronized(runLock) {
            if (blazeInput.isInitialized()) blazeInput.value.clear()
            if (meshInput.isInitialized()) meshInput.value.clear()
        }
    }

    override fun close() {
        synchronized(runLock) {
            clearFrameBuffers()
            runCatching { blazeInterpreter?.close() }
            runCatching { meshInterpreter?.close() }
            blazeInterpreter = null
            meshInterpreter = null
        }
    }

    private fun loadMappedAsset(assetPath: String): MappedByteBuffer {
        context.assets.openFd(assetPath).use { afd ->
            FileInputStream(afd.fileDescriptor).use { fis ->
                return fis.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    afd.startOffset,
                    afd.declaredLength
                )
            }
        }
    }

    companion object {
        private const val BLAZE_SIZE = 128
        private const val MESH_SIZE = 256
        private val BLAZE_NORM_LUT = FloatArray(256) { (it - 127.5f) / 127.5f }
        private val UNIT_NORM_LUT = FloatArray(256) { it / 255.0f }
    }
}
