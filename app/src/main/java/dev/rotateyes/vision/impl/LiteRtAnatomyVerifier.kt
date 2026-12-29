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
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * High-efficiency offline LiteRT (XNNPACK CPU) verifier running two complementary MediaPipe models:
 * - blaze_face_short_range.tflite (225 KB): 128x128 selfie face detector with 6 keypoints incl. ears
 * - face_landmarks_detector.tflite (2.5 MB): 256x256 478-pt 3D FaceMesh (forehead, eyes, nose, lips, chin, ears)
 *
 * Hot-path efficiency design:
 * - Lazily allocated reusable staging arrays, direct FloatBuffers, index LUTs, and flat BlazeFace output buffers.
 * - Precomputed 256-entry normalization LUTs + bulk FloatBuffer.put() instead of 196k per-pixel putFloat().
 * - mmap zero-copy model loading from uncompressed APK assets; full buffer release on [close].
 */
class LiteRtAnatomyVerifier(
    private val context: Context,
    private val blazeAssetPath: String = "models/blaze_face_short_range.tflite",
    private val meshAssetPath: String = "models/face_landmarks_detector.tflite",
    private val numThreads: Int = defaultInferenceThreads()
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

    internal enum class BlazeView {
        DIRECT, CLOCKWISE, UPSIDE_DOWN, COUNTERCLOCKWISE;

        companion object {
            fun fromRelCwDeg(deg: Int): BlazeView = when (((deg % 360) + 360) % 360) {
                90 -> CLOCKWISE
                180 -> UPSIDE_DOWN
                270 -> COUNTERCLOCKWISE
                else -> DIRECT
            }
        }
    }

    override val supportsRotatedViews: Boolean = true

    // Keep ~960 KiB of direct pixel buffers out of the camera-free standalone rules mode and release on close().
    internal class FrameBuffers(private val size: Int) {
        internal val rowBuffer = FloatArray(size * 3)
        private val columns = IntArray(size)
        private val colOff0 = IntArray(size)
        private val colOff1 = IntArray(size)
        private val colWx = FloatArray(size)
        private val bytes = ByteBuffer.allocateDirect(size * size * 3 * 4).order(ByteOrder.nativeOrder())
        private val floats: FloatBuffer = bytes.asFloatBuffer()
        private val inputs = arrayOf<Any>(bytes)
        private var dirty = false

        fun stageBlaze(
            bgr: ByteArray, width: Int, height: Int, scale: Float, padX: Float, padY: Float,
            view: BlazeView = BlazeView.DIRECT
        ): FloatBuffer = stageRotatedView(
            bgr = bgr,
            srcWidth = width,
            srcHeight = height,
            lut = BLAZE_NORM_LUT,
            padding = -1f,
            view = view,
            viewX = { floor((it + 0.5f) * scale - padX).toInt() },
            viewY = { floor((it + 0.5f) * scale - padY).toInt() }
        )

        /**
         * Stages the 256x256 RGB `[0, 1]` FaceMesh crop using zero-allocation bilinear sampling
         * with border-clamping (replicating edge pixels instead of solid black 0f slabs) so
         * close-up and corner-camera edge-cropped faces keep smooth facial structure without cliffs.
         */
        fun stageMesh(
            bgr: ByteArray,
            width: Int,
            height: Int,
            step: Float,
            cropX: Float,
            cropY: Float,
            view: BlazeView = BlazeView.DIRECT
        ): FloatBuffer {
            dirty = true
            val turned = view == BlazeView.CLOCKWISE || view == BlazeView.COUNTERCLOCKWISE
            val viewW = if (turned) height else width
            val viewH = if (turned) width else height
            val maxAxis1 = viewW - 1
            val maxAxis2 = viewH - 1
            val colStride = if (turned) width * 3 else 3
            val rowStride = if (turned) 3 else width * 3
            val reverseAxis1 = view == BlazeView.CLOCKWISE || view == BlazeView.UPSIDE_DOWN
            val reverseAxis2 = view == BlazeView.COUNTERCLOCKWISE || view == BlazeView.UPSIDE_DOWN
            val maxAxis1F = maxAxis1.toFloat()
            val maxAxis2F = maxAxis2.toFloat()

            for (dx in 0 until size) {
                val vx = (cropX + (dx + 0.5f) * step - 0.5f).coerceIn(0f, maxAxis1F)
                val v0 = floor(vx).toInt().coerceIn(0, maxAxis1)
                val v1 = min(v0 + 1, maxAxis1)
                val s0 = if (reverseAxis1) maxAxis1 - v0 else v0
                val s1 = if (reverseAxis1) maxAxis1 - v1 else v1
                colOff0[dx] = s0 * colStride
                colOff1[dx] = s1 * colStride
                colWx[dx] = vx - v0
            }

            val dst = rowBuffer
            floats.clear()
            for (dy in 0 until size) {
                val vy = (cropY + (dy + 0.5f) * step - 0.5f).coerceIn(0f, maxAxis2F)
                val u0 = floor(vy).toInt().coerceIn(0, maxAxis2)
                val u1 = min(u0 + 1, maxAxis2)
                val t0 = if (reverseAxis2) maxAxis2 - u0 else u0
                val t1 = if (reverseAxis2) maxAxis2 - u1 else u1
                val wy = vy - u0
                val oneMinusWy = 1f - wy
                val rowBase0 = t0 * rowStride
                val rowBase1 = t1 * rowStride
                var outIdx = 0
                for (dx in 0 until size) {
                    val o0 = colOff0[dx]
                    val o1 = colOff1[dx]
                    val wx = colWx[dx]
                    val oneMinusWx = 1f - wx
                    val w00 = oneMinusWx * oneMinusWy
                    val w10 = wx * oneMinusWy
                    val w01 = oneMinusWx * wy
                    val w11 = wx * wy

                    val p00 = rowBase0 + o0
                    val p10 = rowBase0 + o1
                    val p01 = rowBase1 + o0
                    val p11 = rowBase1 + o1

                    // Native buffers are packed BGR; FaceMesh consumes RGB normalized to [0, 1].
                    val r = (bgr[p00 + 2].toInt() and 0xFF) * w00 +
                        (bgr[p10 + 2].toInt() and 0xFF) * w10 +
                        (bgr[p01 + 2].toInt() and 0xFF) * w01 +
                        (bgr[p11 + 2].toInt() and 0xFF) * w11
                    val g = (bgr[p00 + 1].toInt() and 0xFF) * w00 +
                        (bgr[p10 + 1].toInt() and 0xFF) * w10 +
                        (bgr[p01 + 1].toInt() and 0xFF) * w01 +
                        (bgr[p11 + 1].toInt() and 0xFF) * w11
                    val b = (bgr[p00].toInt() and 0xFF) * w00 +
                        (bgr[p10].toInt() and 0xFF) * w10 +
                        (bgr[p01].toInt() and 0xFF) * w01 +
                        (bgr[p11].toInt() and 0xFF) * w11

                    dst[outIdx] = r * INV_255
                    dst[outIdx + 1] = g * INV_255
                    dst[outIdx + 2] = b * INV_255
                    outIdx += 3
                }
                floats.put(dst)
            }
            floats.rewind()
            return floats
        }

        private inline fun stageRotatedView(
            bgr: ByteArray,
            srcWidth: Int,
            srcHeight: Int,
            lut: FloatArray,
            padding: Float,
            view: BlazeView,
            viewX: (Int) -> Int,
            viewY: (Int) -> Int
        ): FloatBuffer {
            val turned = view == BlazeView.CLOCKWISE || view == BlazeView.COUNTERCLOCKWISE
            // Quarter turns swap column and row byte strides; 90/180/270 reverse the matching axis.
            return stagePixels(
                bgr = bgr,
                width = if (turned) srcHeight else srcWidth,
                height = if (turned) srcWidth else srcHeight,
                lut = lut,
                padding = padding,
                columnStride = if (turned) srcWidth * 3 else 3,
                rowStride = if (turned) 3 else srcWidth * 3,
                sourceX = {
                    val x = viewX(it)
                    when (view) {
                        BlazeView.CLOCKWISE -> srcHeight - 1 - x
                        BlazeView.UPSIDE_DOWN -> srcWidth - 1 - x
                        BlazeView.DIRECT, BlazeView.COUNTERCLOCKWISE -> x
                    }
                },
                sourceY = {
                    val y = viewY(it)
                    when (view) {
                        BlazeView.COUNTERCLOCKWISE -> srcWidth - 1 - y
                        BlazeView.UPSIDE_DOWN -> srcHeight - 1 - y
                        BlazeView.DIRECT, BlazeView.CLOCKWISE -> y
                    }
                }
            )
        }

        private inline fun stagePixels(
            bgr: ByteArray, width: Int, height: Int, lut: FloatArray, padding: Float,
            columnStride: Int = 3, rowStride: Int = width * 3,
            sourceX: (Int) -> Int, sourceY: (Int) -> Int
        ): FloatBuffer {
            // A partial conversion or interpreter failure still requires clearing this model.
            dirty = true
            for (dx in columns.indices) {
                val sx = sourceX(dx)
                columns[dx] = if (sx in 0 until width) sx * columnStride else -1
            }
            val dst = rowBuffer
            floats.clear()
            var previousY = Int.MIN_VALUE
            var rowFilledWithPadding = false
            for (dy in 0 until size) {
                val sy = sourceY(dy)
                if (sy !in 0 until height) {
                    if (!rowFilledWithPadding) {
                        dst.fill(padding)
                        rowFilledWithPadding = true
                    }
                    floats.put(dst)
                    previousY = Int.MIN_VALUE
                } else {
                    if (sy != previousY) {
                        // Upscaling a small face often samples the same source row several times;
                        // only recompute rowBuffer when sy advances.
                        val rowBase = sy * rowStride
                        var outIdx = 0
                        for (xOff in columns) {
                            if (xOff >= 0) {
                                val idx = rowBase + xOff
                                // The native detector supplies packed BGR. Both LiteRT models consume RGB.
                                dst[outIdx] = lut[bgr[idx + 2].toInt() and 0xFF]
                                dst[outIdx + 1] = lut[bgr[idx + 1].toInt() and 0xFF]
                                dst[outIdx + 2] = lut[bgr[idx].toInt() and 0xFF]
                            } else {
                                dst[outIdx] = padding
                                dst[outIdx + 1] = padding
                                dst[outIdx + 2] = padding
                            }
                            outIdx += 3
                        }
                        rowFilledWithPadding = false
                        previousY = sy
                    }
                    floats.put(dst)
                }
            }
            floats.rewind()
            return floats
        }

        fun run(interpreter: Interpreter, outputs: Map<Int, Any>) {
            bytes.rewind()
            interpreter.runForMultipleInputsOutputs(inputs, outputs)
        }

        private fun clearInput(): Boolean {
            // Skip the entire input and output scrub for models unused since the last frame.
            if (!dirty) return false
            columns.fill(0)
            colOff0.fill(0)
            colOff1.fill(0)
            colWx.fill(0f)
            rowBuffer.fill(0f)
            // Use bulk writes for the direct tensor too, independent of row width.
            zeroFloatBuffer(floats)
            dirty = false
            return true
        }

        fun clearBlaze(scores: FloatBuffer?, regressions: FloatBuffer?) {
            if (!clearInput()) return
            zeroFloatBuffer(scores)
            zeroFloatBuffer(regressions)
        }

        private fun zeroFloatBuffer(buf: FloatBuffer?) {
            if (buf == null) return
            buf.clear()
            var remaining = buf.capacity()
            while (remaining > 0) {
                val n = min(remaining, ZERO_CHUNK.size)
                buf.put(ZERO_CHUNK, 0, n)
                remaining -= n
            }
            buf.rewind()
        }

        fun clearMesh(points: FloatArray, flag: FloatArray, auxiliary: FloatArray) {
            if (!clearInput()) return
            points.fill(0f)
            flag.fill(0f)
            auxiliary.fill(0f)
        }
    }

    private var blazeInput: FrameBuffers? = null
    private var meshInput: FrameBuffers? = null

    // Flat direct ByteBuffers avoid 1,796 nested Java float[][] JNI copies per BlazeFace inference.
    private var blazeScoresBytes: ByteBuffer? = null
    private var blazeScoresFloats: FloatBuffer? = null
    private var blazeRegBytes: ByteBuffer? = null
    private var blazeRegFloats: FloatBuffer? = null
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
            // Energy-delay optimal thread caps: tiny 128x128 BlazeFace (225 KB) incurs unnecessary
            // barrier-sync & multi-core cluster wakeups beyond 2 threads, while 256x256 FaceMesh
            // saturates efficiently at <=3 threads without slamming Prime cores.
            val blazeOpts = Interpreter.Options().apply {
                setNumThreads(numThreads.coerceIn(1, 2))
                setUseXNNPACK(true)
            }
            val meshOpts = Interpreter.Options().apply {
                setNumThreads(numThreads.coerceIn(1, 3))
                setUseXNNPACK(true)
            }
            blaze = Interpreter(loadMappedAsset(blazeAssetPath), blazeOpts)
            mesh = Interpreter(loadMappedAsset(meshAssetPath), meshOpts)

            var regOutputIdx = -1
            for (i in 0 until blaze.outputTensorCount) {
                val shape = blaze.getOutputTensor(i).shape()
                if (shape.size == 3 && shape[2] == 1) {
                    blazeScoreOutputIdx = i
                    blazeNumAnchors = shape[1]
                    val bytes = ByteBuffer.allocateDirect(blazeNumAnchors * 4).order(ByteOrder.nativeOrder())
                    blazeScoresBytes = bytes
                    blazeScoresFloats = bytes.asFloatBuffer()
                } else if (shape.size == 3 && shape[2] == 16) {
                    regOutputIdx = i
                    val bytes = ByteBuffer.allocateDirect(shape[1] * 16 * 4).order(ByteOrder.nativeOrder())
                    blazeRegBytes = bytes
                    blazeRegFloats = bytes.asFloatBuffer()
                }
            }
            val scoreBuf = blazeScoresBytes ?: throw IllegalStateException("Missing BlazeFace score tensor")
            val regBuf = blazeRegBytes ?: throw IllegalStateException("Missing BlazeFace regression tensor")
            blazeOutputsMap.clear()
            blazeOutputsMap[blazeScoreOutputIdx] = scoreBuf
            blazeOutputsMap[regOutputIdx] = regBuf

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
            blazeScoresBytes = null
            blazeScoresFloats = null
            blazeRegBytes = null
            blazeRegFloats = null
            blazeOutputsMap.clear()
            meshOutputsMap.clear()
            if (error !is Exception && error !is LinkageError) throw error
            return false
        }
    }

    override fun isInitialized(): Boolean = blazeInterpreter != null && meshInterpreter != null

    override fun detectBlazeFace(bgr: ByteArray, width: Int, height: Int): BlazeFaceDetection =
        detectBlazeView(bgr, width, height, BlazeView.DIRECT) ?: BlazeFaceDetection(Float.NaN, null)

    override fun detectQuarterTurnBlazeFace(
        bgr: ByteArray,
        width: Int,
        height: Int,
        clockwise: Boolean
    ): BlazeFaceDetection? = detectBlazeView(
        bgr, width, height, if (clockwise) BlazeView.CLOCKWISE else BlazeView.COUNTERCLOCKWISE
    )

    override fun detectBlazeFaceRotated(
        bgr: ByteArray,
        srcWidth: Int,
        srcHeight: Int,
        relCwRotateDeg: Int
    ): BlazeFaceDetection? = detectBlazeView(
        bgr, srcWidth, srcHeight, BlazeView.fromRelCwDeg(relCwRotateDeg)
    )

    private fun detectBlazeView(
        bgr: ByteArray, width: Int, height: Int, view: BlazeView
    ): BlazeFaceDetection? {
        if (width <= 0 || height <= 0 || width.toLong() * height > bgr.size / 3) return null

        synchronized(runLock) {
            val interp = blazeInterpreter ?: return null
            val scoreBytes = blazeScoresBytes ?: return null
            val scoreFloats = blazeScoresFloats ?: return null
            val regBytes = blazeRegBytes ?: return null
            val regFloats = blazeRegFloats ?: return null
            val input = blazeInput ?: FrameBuffers(BLAZE_SIZE).also { blazeInput = it }
            val side = max(width, height)
            val turned = view == BlazeView.CLOCKWISE || view == BlazeView.COUNTERCLOCKWISE
            val viewWidth = if (turned) height else width
            val viewHeight = if (turned) width else height
            val padX = (side - viewWidth) * 0.5f
            val padY = (side - viewHeight) * 0.5f
            val scale = side.toFloat() / BLAZE_SIZE.toFloat()

            scoreBytes.rewind()
            regBytes.rewind()
            input.stageBlaze(bgr, width, height, scale, padX, padY, view)
            input.run(interp, blazeOutputsMap)

            val bestIdx = bestBlazeAnchor(scoreFloats, blazeNumAnchors)
            if (bestIdx < 0) return null
            val topScore = CoordinateMapper.sigmoid(scoreFloats.get(bestIdx).coerceAtLeast(-80f))
            if (topScore < 0.35f || blazeNumAnchors != 896) return BlazeFaceDetection(topScore, null)

            val invSize = 1f / BLAZE_SIZE.toFloat()
            fun toPxX(normX: Float): Float = normX * side - padX
            fun toPxY(normY: Float): Float = normY * side - padY

            var foundCorruptTensor = false
            fun decodeAnchor(idx: Int, score: Float): FaceDetection? {
                val anchorX: Float
                val anchorY: Float
                if (idx < 512) {
                    val cell = idx / 2
                    anchorX = ((cell % 16) + 0.5f) / 16f
                    anchorY = ((cell / 16) + 0.5f) / 16f
                } else {
                    val rel = idx - 512
                    val cell = rel / 6
                    anchorX = ((cell % 8) + 0.5f) / 8f
                    anchorY = ((cell / 8) + 0.5f) / 8f
                }

                val regBase = idx * 16
                // Separate non-finite tensor corruption from finite implausible box dimensions:
                // BlazeFace regresses w/h linearly, so a noise anchor or ultra-close-up face on a
                // non-face angle can legitimately regress <4px or >1.6x without tensor corruption.
                for (i in regBase until regBase + 16) {
                    if (!regFloats.get(i).isFinite()) {
                        foundCorruptTensor = true
                        return null
                    }
                }
                val rawBw = regFloats.get(regBase + 2) * invSize * side
                val rawBh = regFloats.get(regBase + 3) * invSize * side
                if (rawBw < 4f || rawBh < 4f || rawBw > side * 1.6f || rawBh > side * 1.6f) return null
                val cx = toPxX(anchorX + regFloats.get(regBase) * invSize)
                val cy = toPxY(anchorY + regFloats.get(regBase + 1) * invSize)
                val bw = rawBw.coerceAtLeast(12f)
                val bh = rawBh.coerceAtLeast(12f)

                val rEye = Point2D(
                    toPxX(anchorX + regFloats.get(regBase + 4) * invSize),
                    toPxY(anchorY + regFloats.get(regBase + 5) * invSize)
                )
                val lEye = Point2D(
                    toPxX(anchorX + regFloats.get(regBase + 6) * invSize),
                    toPxY(anchorY + regFloats.get(regBase + 7) * invSize)
                )
                val nose = Point2D(
                    toPxX(anchorX + regFloats.get(regBase + 8) * invSize),
                    toPxY(anchorY + regFloats.get(regBase + 9) * invSize)
                )
                val mouthX = toPxX(anchorX + regFloats.get(regBase + 10) * invSize)
                val mouthY = toPxY(anchorY + regFloats.get(regBase + 11) * invSize)
                val rEar = Point2D(
                    toPxX(anchorX + regFloats.get(regBase + 12) * invSize),
                    toPxY(anchorY + regFloats.get(regBase + 13) * invSize)
                )
                val lEar = Point2D(
                    toPxX(anchorX + regFloats.get(regBase + 14) * invSize),
                    toPxY(anchorY + regFloats.get(regBase + 15) * invSize)
                )
                val mouthHalf = bw * 0.14f

                return FaceDetection(
                    x = cx - bw * 0.5f,
                    y = cy - bh * 0.5f,
                    width = bw,
                    height = bh,
                    score = score,
                    rightEye = rEye,
                    leftEye = lEye,
                    nose = nose,
                    rightMouth = Point2D(mouthX - mouthHalf, mouthY),
                    leftMouth = Point2D(mouthX + mouthHalf, mouthY),
                    rightEar = rEar,
                    leftEar = lEar
                )
            }

            // Collect top anchors above 0.35f and run compact IoU NMS so multi-face/poster scenes
            // can spatially match YuNet instead of mixing face A (YuNet) with poster B (BlazeFace).
            val rawCandidates = ArrayList<FaceDetection>(8)
            for (idx in 0 until blazeNumAnchors) {
                val rawLogit = scoreFloats.get(idx)
                if (rawLogit < BLAZE_MIN_CANDIDATE_LOGIT) continue
                val s = CoordinateMapper.sigmoid(rawLogit)
                if (s < 0.35f) continue
                val decoded = decodeAnchor(idx, s)
                if (decoded != null) {
                    rawCandidates.add(decoded)
                }
            }
            if (foundCorruptTensor) return null
            if (rawCandidates.isEmpty()) {
                return BlazeFaceDetection(0f, null, emptyList())
            }
            rawCandidates.sortByDescending { it.score }
            val kept = ArrayList<FaceDetection>(min(rawCandidates.size, BLAZE_NMS_MAX_DETECTIONS))
            for (cand in rawCandidates) {
                if (kept.size >= BLAZE_NMS_MAX_DETECTIONS) break
                if (kept.none { computeBoxIoU(it, cand) > BLAZE_NMS_IOU_THRESHOLD }) {
                    kept.add(cand)
                }
            }
            val primary = kept.firstOrNull()
            return BlazeFaceDetection(primary?.score ?: topScore, primary, kept)
        }
    }

    override fun verifyFaceMesh(
        bgr: ByteArray,
        width: Int,
        height: Int,
        faceBox: FaceDetection
    ): MeshVerificationResult = verifyFaceMeshView(bgr, width, height, BlazeView.DIRECT, faceBox)

    override fun verifyFaceMeshRotated(
        bgr: ByteArray,
        srcWidth: Int,
        srcHeight: Int,
        relCwRotateDeg: Int,
        faceBox: FaceDetection
    ): MeshVerificationResult = verifyFaceMeshView(
        bgr, srcWidth, srcHeight, BlazeView.fromRelCwDeg(relCwRotateDeg), faceBox
    )

    private fun verifyFaceMeshView(
        bgr: ByteArray,
        width: Int,
        height: Int,
        view: BlazeView,
        faceBox: FaceDetection
    ): MeshVerificationResult {
        if (width <= 0 || height <= 0 || width.toLong() * height > bgr.size / 3) {
            return MeshVerificationResult(-50f, 0f, false, null, null)
        }

        synchronized(runLock) {
            val interp = meshInterpreter ?: return MeshVerificationResult(-50f, 0f, false, null, null)
            val input = meshInput ?: FrameBuffers(MESH_SIZE).also { meshInput = it }
            val cx = faceBox.centerX
            val cy = faceBox.centerY
            val isBlazeSquareBox = faceBox.rightEar != null && faceBox.leftEar != null
            val cropSide = if (isBlazeSquareBox) {
                max(faceBox.width, faceBox.height).coerceAtLeast(16f) * 1.48f
            } else {
                // YuNet boxes span hairline-to-chin (h ≈ 1.35–1.50 × w), whereas MediaPipe FaceMesh V2
                // was trained on ~1.5× BlazeFace's compact 1:1 eye-to-mouth box. Avoid inflating tall
                // YuNet boxes by 1.45× height (which overflows close-up/edge frames by 35–55%).
                max(faceBox.width * 1.45f, faceBox.height * 1.16f).coerceAtLeast(16f)
            }
            val cropX1 = cx - cropSide * 0.5f
            val cropY1 = cy - cropSide * 0.5f
            val step = cropSide / MESH_SIZE.toFloat()
            if (!cropX1.isFinite() || !cropY1.isFinite() || !step.isFinite() || step <= 0f) {
                return INVALID_MESH
            }

            input.stageMesh(bgr, width, height, step, cropX1, cropY1, view)
            input.run(interp, meshOutputsMap)

            val logit = meshFlagOut[0][0][0][0]
            if (!logit.isFinite()) return INVALID_MESH
            val prob = CoordinateMapper.meshLogitToProb(logit)
            if (!prob.isFinite()) return INVALID_MESH

            val pts = meshPtsOut[0][0][0]
            for (v in pts) {
                if (!v.isFinite()) return INVALID_MESH
            }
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

            val anatomy = AnatomyLandmarks(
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
            if (!isAnatomyFinite(anatomy)) return INVALID_MESH

            val anatomyValid = evaluateMeshAnatomyValid(faceBox, anatomy, faceFlagLogit = logit)

            val eyeRoll = Math.toDegrees(
                atan2(
                    (leftEyeOuter.y - rightEyeOuter.y).toDouble(),
                    (leftEyeOuter.x - rightEyeOuter.x).toDouble()
                )
            ).toFloat()
            if (!eyeRoll.isFinite()) return INVALID_MESH

            return MeshVerificationResult(
                faceFlagLogit = logit,
                faceFlagProb = prob,
                anatomyOrderValid = anatomyValid,
                meshRollDeg = eyeRoll,
                anatomy = anatomy
            )
        }
    }

    override fun clearFrameBuffers() {
        synchronized(runLock) {
            blazeInput?.clearBlaze(blazeScoresFloats, blazeRegFloats)
            meshInput?.clearMesh(meshPtsOut[0][0][0], meshFlagOut[0][0][0], meshAuxOut[0])
        }
    }

    override fun close() {
        synchronized(runLock) {
            clearFrameBuffers()
            runCatching { blazeInterpreter?.close() }
            runCatching { meshInterpreter?.close() }
            blazeInterpreter = null
            meshInterpreter = null
            blazeInput = null
            meshInput = null
            blazeScoresBytes = null
            blazeScoresFloats = null
            blazeRegBytes = null
            blazeRegFloats = null
            blazeOutputsMap.clear()
            meshOutputsMap.clear()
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
        /** Invalid logits are a failed measurement, never evidence that this view is empty. */
        internal fun bestBlazeAnchor(scores: FloatBuffer, count: Int): Int {
            if (count <= 0 || count > scores.limit()) return -1
            var best = 0
            var max = Float.NEGATIVE_INFINITY
            for (i in 0 until count) {
                val v = scores.get(i)
                if (!v.isFinite()) return -1
                if (v > max) {
                    max = v
                    best = i
                }
            }
            return best
        }

        private fun computeBoxIoU(a: FaceDetection, b: FaceDetection): Float {
            val xx1 = max(a.x, b.x)
            val yy1 = max(a.y, b.y)
            val xx2 = min(a.x + a.width, b.x + b.width)
            val yy2 = min(a.y + a.height, b.y + b.height)
            val inter = max(0f, xx2 - xx1) * max(0f, yy2 - yy1)
            val union = a.width * a.height + b.width * b.height - inter
            return if (union > 1e-6f) inter / union else 0f
        }

        /**
         * Anti-canonical-prior FaceMesh geometry & cross-model consistency check:
         * - Rejects non-positive [faceFlagLogit] immediately (prevents canonical upright templates
         *   emitted on upside-down/sideways crops with `-10.8` logit from receiving a bogus `✓`).
         * - Keeps missing-forehead and missing-chin tolerance (`orderedPairs >= 3`).
         * - Enforces non-inverted horizontal eye order (`leftEyeOuter.x > rightEyeOuter.x`),
         *   minimum eye span, `eyeMidY < noseTip.y`, and spatial grounding inside the face box.
         * - When [faceBox] is a real detector box (`score > 0`), verifies that FaceMesh's eyes,
         *   nose, lips, and roll actually agree with the detector's landmarks in 2D space.
         */
        internal fun evaluateMeshAnatomyValid(
            faceBox: FaceDetection,
            anatomy: AnatomyLandmarks,
            faceFlagLogit: Float = MIN_ANATOMY_VALID_LOGIT
        ): Boolean {
            if (!faceFlagLogit.isFinite() || faceFlagLogit < MIN_ANATOMY_VALID_LOGIT) return false
            if (!isAnatomyFinite(anatomy)) return false
            val minBox = min(faceBox.width, faceBox.height)
            if (!minBox.isFinite() || minBox <= 0f) return false

            val eyeMidX = (anatomy.rightEyeOuter.x + anatomy.leftEyeOuter.x) * 0.5f
            val eyeMidY = (anatomy.rightEyeOuter.y + anatomy.leftEyeOuter.y) * 0.5f
            val lipMidX = (anatomy.upperLip.x + anatomy.lowerLip.x) * 0.5f
            val lipMidY = (anatomy.upperLip.y + anatomy.lowerLip.y) * 0.5f
            val eyeDx = anatomy.leftEyeOuter.x - anatomy.rightEyeOuter.x
            val eyeDy = anatomy.leftEyeOuter.y - anatomy.rightEyeOuter.y
            val eyeSpan = kotlin.math.hypot(eyeDx, eyeDy)

            var orderedPairs = 0
            if (anatomy.forehead.y < eyeMidY) orderedPairs++
            if (eyeMidY < anatomy.noseTip.y) orderedPairs++
            if (anatomy.noseTip.y < lipMidY) orderedPairs++
            if (lipMidY < anatomy.chin.y) orderedPairs++

            val boxMarginX = faceBox.width * 0.45f
            val boxMarginY = faceBox.height * 0.45f
            fun inFaceEnvelope(x: Float, y: Float): Boolean =
                x in (faceBox.x - boxMarginX)..(faceBox.x + faceBox.width + boxMarginX) &&
                    y in (faceBox.y - boxMarginY)..(faceBox.y + faceBox.height + boxMarginY)

            val eyesValid = eyeDx > 0f && eyeSpan >= minBox * 0.14f
            val corePolarityOk = (eyeMidY < anatomy.noseTip.y) &&
                ((anatomy.forehead.y < anatomy.noseTip.y) || (eyeMidY < lipMidY))
            if (orderedPairs < 3 ||
                !eyesValid ||
                !corePolarityOk ||
                !inFaceEnvelope(eyeMidX, eyeMidY) ||
                !inFaceEnvelope(anatomy.noseTip.x, anatomy.noseTip.y) ||
                (anatomy.chin.y - anatomy.forehead.y) < minBox * 0.32f
            ) {
                return false
            }

            // For real detector boxes (not synthetic 180°-rotated probes whose score == 0),
            // verify FaceMesh is describing the SAME upright face as YuNet/BlazeFace rather than
            // hallucinating a canonical upright mesh across a 90°-sideways crop.
            if (faceBox.score > 0f) {
                val detEyeDx = faceBox.leftEye.x - faceBox.rightEye.x
                val detEyeDy = faceBox.leftEye.y - faceBox.rightEye.y
                val detEyeDist = kotlin.math.hypot(detEyeDx, detEyeDy)
                val detEyeMidX = (faceBox.rightEye.x + faceBox.leftEye.x) * 0.5f
                val detEyeMidY = (faceBox.rightEye.y + faceBox.leftEye.y) * 0.5f
                val detMouthMidX = (faceBox.rightMouth.x + faceBox.leftMouth.x) * 0.5f
                val detMouthMidY = (faceBox.rightMouth.y + faceBox.leftMouth.y) * 0.5f
                val refSpan = max(detEyeDist, minBox * 0.35f)
                val eyeErr = kotlin.math.hypot(eyeMidX - detEyeMidX, eyeMidY - detEyeMidY)
                val noseErr = kotlin.math.hypot(anatomy.noseTip.x - faceBox.nose.x, anatomy.noseTip.y - faceBox.nose.y)
                val lipErr = kotlin.math.hypot(lipMidX - detMouthMidX, lipMidY - detMouthMidY)
                if (eyeErr > refSpan * 0.50f || noseErr > refSpan * 0.50f || lipErr > refSpan * 0.62f) {
                    return false
                }
                if (detEyeDist >= 3.5f) {
                    val meshRoll = Math.toDegrees(atan2(eyeDy.toDouble(), eyeDx.toDouble())).toFloat()
                    val detRoll = Math.toDegrees(atan2(detEyeDy.toDouble(), detEyeDx.toDouble())).toFloat()
                    if (dev.rotateyes.core.model.ScreenOrientation.angularDistance(meshRoll, detRoll) > 28f) {
                        return false
                    }
                }
            }
            return true
        }

        private fun isPointFinite(p: Point2D): Boolean = p.x.isFinite() && p.y.isFinite()

        private fun isAnatomyFinite(a: AnatomyLandmarks): Boolean =
            isPointFinite(a.forehead) &&
                isPointFinite(a.rightEyeOuter) &&
                isPointFinite(a.leftEyeOuter) &&
                isPointFinite(a.noseTip) &&
                isPointFinite(a.upperLip) &&
                isPointFinite(a.lowerLip) &&
                isPointFinite(a.chin) &&
                isPointFinite(a.rightEar) &&
                isPointFinite(a.leftEar)

        private val INVALID_MESH = MeshVerificationResult(Float.NaN, Float.NaN, false, null, null)
        private const val MIN_ANATOMY_VALID_LOGIT = 3.2f
        private const val BLAZE_SIZE = 128
        private const val BLAZE_MIN_CANDIDATE_LOGIT = -0.62f // sigmoid(-0.62) ≈ 0.3498
        private const val BLAZE_NMS_IOU_THRESHOLD = 0.35f
        private const val BLAZE_NMS_MAX_DETECTIONS = 5
        private const val MESH_SIZE = 256
        private const val INV_255 = 1f / 255.0f
        private val ZERO_CHUNK = FloatArray(1024)
        private val BLAZE_NORM_LUT = FloatArray(256) { (it - 127.5f) / 127.5f }
    }
}
