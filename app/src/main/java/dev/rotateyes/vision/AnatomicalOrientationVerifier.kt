// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision

import dev.rotateyes.core.model.AnatomyLandmarks
import dev.rotateyes.core.model.FaceDetection
import java.io.Closeable

data class BlazeFaceDetection(
    val score: Float,
    val detection: FaceDetection?,
    val detections: List<FaceDetection> = listOfNotNull(detection)
)

data class MeshVerificationResult(
    val faceFlagLogit: Float,
    val faceFlagProb: Float,
    val anatomyOrderValid: Boolean,
    val meshRollDeg: Float?,
    val anatomy: AnatomyLandmarks?
)

/**
 * Independent anatomical uprightness verifier combining:
 * 1. MediaPipe BlazeFace Short-Range (6 keypoints incl. both ears — massive 0° vs 180° selfie margin)
 * 2. MediaPipe FaceMesh 478-pt (forehead, eyebrows, eyes, nose, lips, chin, ears + upright face_flag logit)
 */
interface AnatomicalOrientationVerifier : Closeable {
    suspend fun initialize(): Boolean
    fun isInitialized(): Boolean

    /** Clear app-owned input tensors once all orientations of the current frame are evaluated. */
    fun clearFrameBuffers() {}

    /**
     * Evaluates the full rotated packed BGR frame with BlazeFace Short-Range (square letterboxed to 128x128)
     * and returns the peak upright face probability in [0, 1] plus its decoded bounding box/keypoints.
     */
    fun detectBlazeFace(bgr: ByteArray, width: Int, height: Int): BlazeFaceDetection

    /**
     * Evaluate a 90° view of the original packed BGR frame without allocating a rotated image.
     * Detection coordinates are in the rotated frame (height × width). Null means not evaluated.
     */
    fun detectQuarterTurnBlazeFace(
        bgr: ByteArray,
        width: Int,
        height: Int,
        clockwise: Boolean
    ): BlazeFaceDetection? = null

    /** True when [detectBlazeFaceRotated] and [verifyFaceMeshRotated] support all 4 cardinal angles. */
    val supportsRotatedViews: Boolean get() = false

    /**
     * Evaluates a rotated view (`relCwRotateDeg` in {0, 90, 180, 270}) of [bgr] without allocating
     * an intermediate rotated buffer. Coordinates are in the rotated view's dimensions.
     */
    fun detectBlazeFaceRotated(
        bgr: ByteArray,
        srcWidth: Int,
        srcHeight: Int,
        relCwRotateDeg: Int
    ): BlazeFaceDetection? = when (((relCwRotateDeg % 360) + 360) % 360) {
        0 -> detectBlazeFace(bgr, srcWidth, srcHeight)
        90 -> detectQuarterTurnBlazeFace(bgr, srcWidth, srcHeight, clockwise = true)
        270 -> detectQuarterTurnBlazeFace(bgr, srcWidth, srcHeight, clockwise = false)
        else -> null
    }

    /**
     * Crops a 1.45x padded square around [faceBox] (capturing forehead, hair, ears, and chin),
     * runs 478-pt FaceMesh, and verifies anatomical top-to-bottom polarity (including partial faces).
     */
    fun verifyFaceMesh(
        bgr: ByteArray,
        width: Int,
        height: Int,
        faceBox: FaceDetection
    ): MeshVerificationResult

    /**
     * Runs FaceMesh directly on a rotated view (`relCwRotateDeg` in {0, 90, 180, 270}) of [bgr],
     * where [faceBox] is in the rotated view's coordinate frame. Returns null if unsupported.
     */
    fun verifyFaceMeshRotated(
        bgr: ByteArray,
        srcWidth: Int,
        srcHeight: Int,
        relCwRotateDeg: Int,
        faceBox: FaceDetection
    ): MeshVerificationResult? = if (((relCwRotateDeg % 360) + 360) % 360 == 0) {
        verifyFaceMesh(bgr, srcWidth, srcHeight, faceBox)
    } else {
        null
    }
}
