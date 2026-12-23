package dev.rotateyes.vision.impl

import android.content.Context
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.model.AnatomyLandmarks
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.vision.AnatomicalOrientationVerifier
import dev.rotateyes.vision.MeshVerificationResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Offline LiteRT (XNNPACK CPU) implementation running two complementary MediaPipe models:
 * - blaze_face_short_range.tflite (225 KB): 128x128 selfie face detector with 6 keypoints incl. ears
 * - face_landmarks_detector.tflite (2.5 MB): 256x256 478-pt 3D FaceMesh (forehead, eyes, nose, lips, chin, ears)
 */
class LiteRtAnatomyVerifier(
    private val context: Context,
    private val blazeAssetPath: String = "models/blaze_face_short_range.tflite",
    private val meshAssetPath: String = "models/face_landmarks_detector.tflite",
    private val numThreads: Int = 2
) : AnatomicalOrientationVerifier {

    private val initMutex = Mutex()
    private val runLock = Any()

    @Volatile
    private var blazeInterpreter: Interpreter? = null

    @Volatile
    private var meshInterpreter: Interpreter? = null

    private var blazeScoreOutputIdx: Int = 1
    private var blazeNumAnchors: Int = 896
    private var meshLandmarksOutputIdx: Int = 0
    private var meshFlagOutputIdx: Int = 1

    // Pre-allocated direct float buffers -> zero GC churn per frame
    private val blazeInputBuf: ByteBuffer =
        ByteBuffer.allocateDirect(BLAZE_SIZE * BLAZE_SIZE * 3 * 4).order(ByteOrder.nativeOrder())
    private val meshInputBuf: ByteBuffer =
        ByteBuffer.allocateDirect(MESH_SIZE * MESH_SIZE * 3 * 4).order(ByteOrder.nativeOrder())

    private var blazeScoresOut: Array<Array<FloatArray>> = Array(1) { Array(896) { FloatArray(1) } }
    private var blazeRegOut: Array<Array<FloatArray>> = Array(1) { Array(896) { FloatArray(16) } }
    private val meshPtsOut: Array<Array<Array<FloatArray>>> = Array(1) { Array(1) { Array(1) { FloatArray(478 * 3) } } }
    private val meshFlagOut: Array<Array<Array<FloatArray>>> = Array(1) { Array(1) { Array(1) { FloatArray(1) } } }
    private val meshAuxOut: Array<FloatArray> = Array(1) { FloatArray(1) }

    override suspend fun initialize(): Boolean = initMutex.withLock {
        if (blazeInterpreter != null && meshInterpreter != null) return true
        withContext(Dispatchers.IO) {
            runCatching {
                val opts = Interpreter.Options().apply {
                    setNumThreads(numThreads)
                    setUseXNNPACK(true)
                }
                val blaze = Interpreter(loadMappedAsset(blazeAssetPath), opts)
                val mesh = Interpreter(loadMappedAsset(meshAssetPath), opts)

                // Dynamically bind output indices by tensor shape so model revisions stay safe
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
                for (i in 0 until mesh.outputTensorCount) {
                    val shape = mesh.getOutputTensor(i).shape()
                    val elems = shape.fold(1) { acc, v -> acc * v }
                    if (elems == 478 * 3) {
                        meshLandmarksOutputIdx = i
                    } else if (elems == 1 && shape.size == 4) {
                        meshFlagOutputIdx = i
                    }
                }

                blazeInterpreter = blaze
                meshInterpreter = mesh
                true
            }.getOrElse {
                close()
                false
            }
        }
    }

    override fun isInitialized(): Boolean = blazeInterpreter != null && meshInterpreter != null

    override fun scoreBlazeFace(rgba: ByteArray, width: Int, height: Int): Float {
        val interp = blazeInterpreter ?: return 0f
        if (width <= 0 || height <= 0 || rgba.size < width * height * 4) return 0f

        synchronized(runLock) {
            // Square letterbox RGBA -> 128x128 RGB normalized to [-1, 1]
            val side = max(width, height)
            val padX = (side - width) * 0.5f
            val padY = (side - height) * 0.5f
            val scale = side.toFloat() / BLAZE_SIZE.toFloat()

            blazeInputBuf.rewind()
            for (dy in 0 until BLAZE_SIZE) {
                val sy = ((dy + 0.5f) * scale - padY).toInt()
                val yInBounds = sy in 0 until height
                for (dx in 0 until BLAZE_SIZE) {
                    val sx = ((dx + 0.5f) * scale - padX).toInt()
                    if (yInBounds && sx in 0 until width) {
                        val idx = (sy * width + sx) * 4
                        val r = (rgba[idx].toInt() and 0xFF)
                        val g = (rgba[idx + 1].toInt() and 0xFF)
                        val b = (rgba[idx + 2].toInt() and 0xFF)
                        blazeInputBuf.putFloat((r - 127.5f) / 127.5f)
                        blazeInputBuf.putFloat((g - 127.5f) / 127.5f)
                        blazeInputBuf.putFloat((b - 127.5f) / 127.5f)
                    } else {
                        blazeInputBuf.putFloat(-1.0f)
                        blazeInputBuf.putFloat(-1.0f)
                        blazeInputBuf.putFloat(-1.0f)
                    }
                }
            }
            blazeInputBuf.rewind()

            val outputs = HashMap<Int, Any>(2).apply {
                put(blazeScoreOutputIdx, blazeScoresOut)
                val otherIdx = if (blazeScoreOutputIdx == 0) 1 else 0
                put(otherIdx, blazeRegOut)
            }
            interp.runForMultipleInputsOutputs(arrayOf(blazeInputBuf), outputs)

            var maxLogit = -80f
            val scores = blazeScoresOut[0]
            for (i in 0 until blazeNumAnchors) {
                val v = scores[i][0]
                if (v > maxLogit) maxLogit = v
            }
            return CoordinateMapper.sigmoid(maxLogit)
        }
    }

    override fun verifyFaceMesh(
        rgba: ByteArray,
        width: Int,
        height: Int,
        faceBox: FaceDetection
    ): MeshVerificationResult {
        val interp = meshInterpreter ?: return MeshVerificationResult(
            faceFlagLogit = -50f,
            faceFlagProb = 0f,
            anatomyOrderValid = false,
            meshRollDeg = null,
            anatomy = null
        )
        if (width <= 0 || height <= 0 || rgba.size < width * height * 4) {
            return MeshVerificationResult(-50f, 0f, false, null, null)
        }

        synchronized(runLock) {
            // Expand face box to 1.45x square centered on the face (captures forehead, hair, ears, chin)
            val cx = faceBox.centerX
            val cy = faceBox.centerY
            val cropSide = max(faceBox.width, faceBox.height).coerceAtLeast(16f) * 1.45f
            val cropX1 = cx - cropSide * 0.5f
            val cropY1 = cy - cropSide * 0.5f
            val step = cropSide / MESH_SIZE.toFloat()

            meshInputBuf.rewind()
            for (dy in 0 until MESH_SIZE) {
                val sy = (cropY1 + (dy + 0.5f) * step).roundToInt()
                val yValid = sy in 0 until height
                for (dx in 0 until MESH_SIZE) {
                    val sx = (cropX1 + (dx + 0.5f) * step).roundToInt()
                    if (yValid && sx in 0 until width) {
                        val idx = (sy * width + sx) * 4
                        meshInputBuf.putFloat((rgba[idx].toInt() and 0xFF) / 255.0f)
                        meshInputBuf.putFloat((rgba[idx + 1].toInt() and 0xFF) / 255.0f)
                        meshInputBuf.putFloat((rgba[idx + 2].toInt() and 0xFF) / 255.0f)
                    } else {
                        meshInputBuf.putFloat(0f)
                        meshInputBuf.putFloat(0f)
                        meshInputBuf.putFloat(0f)
                    }
                }
            }
            meshInputBuf.rewind()

            val outputs = HashMap<Int, Any>(interp.outputTensorCount)
            for (i in 0 until interp.outputTensorCount) {
                when (i) {
                    meshLandmarksOutputIdx -> outputs[i] = meshPtsOut
                    meshFlagOutputIdx -> outputs[i] = meshFlagOut
                    else -> outputs[i] = meshAuxOut
                }
            }
            interp.runForMultipleInputsOutputs(arrayOf(meshInputBuf), outputs)

            val logit = meshFlagOut[0][0][0][0]
            val prob = CoordinateMapper.meshLogitToProb(logit)

            val pts = meshPtsOut[0][0][0]
            fun mapLandmark(landmarkIdx: Int): Point2D {
                val lx = pts[landmarkIdx * 3]     // in [0..256] crop pixels
                val ly = pts[landmarkIdx * 3 + 1]
                return Point2D(
                    x = cropX1 + (lx / MESH_SIZE.toFloat()) * cropSide,
                    y = cropY1 + (ly / MESH_SIZE.toFloat()) * cropSide
                )
            }

            // Verified MediaPipe 478-pt canonical indices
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

            // Strict vertical anatomical order: forehead < eyes < nose < lips < chin
            val anatomyValid = forehead.y < eyeMidY &&
                eyeMidY < noseTip.y &&
                noseTip.y < lipMidY &&
                lipMidY < chin.y &&
                (chin.y - forehead.y) >= min(faceBox.width, faceBox.height) * 0.45f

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

    override fun close() {
        synchronized(runLock) {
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
    }
}
