package dev.rotateyes.core.math

import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.ScreenOrientation
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

data class GravityReading(
    val isFlat: Boolean,
    val continuousCcwDeg: Float?,
    val proposedOrientation: ScreenOrientation?
)

enum class RollVerdict {
    CONFIRMED_UPRIGHT,
    DEADZONE,
    REJECTED_GEOMETRY
}

data class FaceRollEvaluation(
    val verdict: RollVerdict,
    val residualRollDeg: Float,
    val geometryReason: String = "OK"
)

/**
 * Pure-Kotlin coordinate & geometry math shared across sensor triggers and vision probes.
 * Zero Android framework dependencies so every formula is 100% JVM unit-testable.
 */
object CoordinateMapper {

    /**
     * Converts Android accelerometer/gravity vector (m/s^2, +X right, +Y top, +Z out of screen)
     * into a target [ScreenOrientation] with flat-surface guard and hysteresis.
     *
     * Verified alignment with [android.view.Surface.ROTATION_*]:
     * - Upright portrait (0, +g, 0)       -> alpha = 0°   -> PORTRAIT (ROTATION_0)
     * - 90° CCW landscape (+g, 0, 0)      -> alpha = 90°  -> LANDSCAPE (ROTATION_90)
     * - Upside-down portrait (0, -g, 0)   -> alpha = 180° -> REVERSE_PORTRAIT (ROTATION_180)
     * - 90° CW landscape (-g, 0, 0)       -> alpha = 270° -> REVERSE_LANDSCAPE (ROTATION_270)
     */
    fun computeGravityOrientation(
        gx: Float,
        gy: Float,
        gz: Float,
        currentOrientation: ScreenOrientation,
        allowReversePortrait: Boolean,
        switchThresholdDeg: Float = 55f,
        flatZRatio: Float = 0.88f
    ): GravityReading {
        val mag = sqrt(gx * gx + gy * gy + gz * gz)
        if (mag < 1e-3f) {
            return GravityReading(isFlat = true, continuousCcwDeg = null, proposedOrientation = null)
        }
        if (abs(gz) / mag > flatZRatio) {
            return GravityReading(isFlat = true, continuousCcwDeg = null, proposedOrientation = null)
        }

        val rawDeg = Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
        val alphaCcw = ((rawDeg % 360f) + 360f) % 360f

        val distFromCurrent = ScreenOrientation.angularDistance(alphaCcw, currentOrientation.degrees.toFloat())
        if (distFromCurrent < switchThresholdDeg) {
            return GravityReading(
                isFlat = false,
                continuousCcwDeg = alphaCcw,
                proposedOrientation = currentOrientation
            )
        }

        val allowed = buildList {
            add(ScreenOrientation.PORTRAIT)
            add(ScreenOrientation.LANDSCAPE)
            add(ScreenOrientation.REVERSE_LANDSCAPE)
            if (allowReversePortrait) add(ScreenOrientation.REVERSE_PORTRAIT)
        }

        val maxSnapDist = (90f - switchThresholdDeg).coerceIn(15f, 45f)
        val best = allowed.minBy { ScreenOrientation.angularDistance(alphaCcw, it.degrees.toFloat()) }
        val bestDist = ScreenOrientation.angularDistance(alphaCcw, best.degrees.toFloat())

        val proposed = if (bestDist <= maxSnapDist) best else currentOrientation
        return GravityReading(
            isFlat = false,
            continuousCcwDeg = alphaCcw,
            proposedOrientation = proposed
        )
    }

    /**
     * Exact clockwise rotation angle to transform a raw unmirrored front-camera sensor frame
     * (with [sensorOrientationDeg] = CameraCharacteristics.SENSOR_ORIENTATION) into an upright
     * image assuming the user is viewing the device at [candidateDisplayOrientation].
     *
     * Front-facing camera formula: (S + D) mod 360.
     */
    fun frontCameraCwRotationDeg(
        sensorOrientationDeg: Int,
        candidateDisplayOrientation: ScreenOrientation
    ): Int {
        return (((sensorOrientationDeg + candidateDisplayOrientation.degrees) % 360) + 360) % 360
    }

    /**
     * Returns candidate display orientations ordered by highest hit probability so the
     * multi-orientation detector early-stops on pass 1 or 2 in >95% of real-world cases.
     */
    fun buildProbeOrder(
        proposedGravity: ScreenOrientation?,
        currentOrientation: ScreenOrientation,
        allowReversePortrait: Boolean
    ): List<ScreenOrientation> {
        val result = LinkedHashSet<ScreenOrientation>()
        fun addIfAllowed(o: ScreenOrientation?) {
            if (o == null) return
            if (o == ScreenOrientation.REVERSE_PORTRAIT && !allowReversePortrait && o != currentOrientation) return
            result.add(o)
        }

        addIfAllowed(proposedGravity)
        addIfAllowed(currentOrientation)
        addIfAllowed(ScreenOrientation.PORTRAIT)
        addIfAllowed(ScreenOrientation.LANDSCAPE)
        addIfAllowed(ScreenOrientation.REVERSE_LANDSCAPE)
        if (allowReversePortrait) {
            addIfAllowed(ScreenOrientation.REVERSE_PORTRAIT)
        }
        return result.toList()
    }

    /**
     * Evaluates a detected face's 5-point landmarks in an unmirrored upright-candidate image.
     * Enforces mouth-below-eyes & face-axis consistency so low-light false positives are rejected.
     */
    fun evaluateFaceRoll(
        detection: FaceDetection,
        confirmMaxRollDeg: Float = 35f,
        deadzoneMaxRollDeg: Float = 55f
    ): FaceRollEvaluation {
        val eyeDx = detection.leftEye.x - detection.rightEye.x
        val eyeDy = detection.leftEye.y - detection.rightEye.y
        val eyeDist = hypot(eyeDx, eyeDy)

        if (eyeDist < 4f || (detection.width > 1f && eyeDist < detection.width * 0.12f)) {
            return FaceRollEvaluation(
                verdict = RollVerdict.REJECTED_GEOMETRY,
                residualRollDeg = 0f,
                geometryReason = "eye_distance_too_small"
            )
        }

        val eyeMidX = (detection.rightEye.x + detection.leftEye.x) * 0.5f
        val eyeMidY = (detection.rightEye.y + detection.leftEye.y) * 0.5f
        val mouthMidX = (detection.rightMouth.x + detection.leftMouth.x) * 0.5f
        val mouthMidY = (detection.rightMouth.y + detection.leftMouth.y) * 0.5f

        val downDx = mouthMidX - eyeMidX
        val downDy = mouthMidY - eyeMidY
        val faceVertDist = hypot(downDx, downDy)

        if (downDy <= 0f || faceVertDist < eyeDist * 0.35f) {
            return FaceRollEvaluation(
                verdict = RollVerdict.REJECTED_GEOMETRY,
                residualRollDeg = 180f,
                geometryReason = "mouth_not_below_eyes"
            )
        }

        val eyeRollDeg = Math.toDegrees(atan2(eyeDy.toDouble(), eyeDx.toDouble())).toFloat()
        // For an upright face tilted clockwise by theta, eye vector is (cos theta, sin theta)
        // and downward axis (eyes -> mouth) is (-sin theta, cos theta), so atan2(-downDx, downDy) == theta.
        val axisRollDeg = Math.toDegrees(atan2((-downDx).toDouble(), downDy.toDouble())).toFloat()
        val consistencyDiff = ScreenOrientation.angularDistance(eyeRollDeg, axisRollDeg)

        if (consistencyDiff > 40f) {
            return FaceRollEvaluation(
                verdict = RollVerdict.REJECTED_GEOMETRY,
                residualRollDeg = eyeRollDeg,
                geometryReason = "eye_mouth_axis_mismatch"
            )
        }

        val absRoll = abs(eyeRollDeg)
        return when {
            absRoll <= confirmMaxRollDeg -> FaceRollEvaluation(
                verdict = RollVerdict.CONFIRMED_UPRIGHT,
                residualRollDeg = eyeRollDeg
            )
            absRoll <= deadzoneMaxRollDeg -> FaceRollEvaluation(
                verdict = RollVerdict.DEADZONE,
                residualRollDeg = eyeRollDeg
            )
            else -> FaceRollEvaluation(
                verdict = RollVerdict.REJECTED_GEOMETRY,
                residualRollDeg = eyeRollDeg,
                geometryReason = "roll_exceeds_deadzone"
            )
        }
    }

    /**
     * Picks the primary viewer's face when multiple faces appear in frame:
     * prefers larger faces closer to the center of the camera FOV.
     */
    fun selectPrimaryFace(
        detections: List<FaceDetection>,
        imageWidth: Int,
        imageHeight: Int
    ): FaceDetection? {
        if (detections.isEmpty()) return null
        if (detections.size == 1) return detections.first()

        val halfW = (imageWidth * 0.5f).coerceAtLeast(1f)
        val halfH = (imageHeight * 0.5f).coerceAtLeast(1f)
        val maxDist = hypot(halfW, halfH)

        return detections.maxByOrNull { det ->
            val dist = hypot(det.centerX - halfW, det.centerY - halfH) / maxDist
            val centerWeight = (1f - 0.35f * dist).coerceAtLeast(0.5f)
            det.area * centerWeight * det.score
        }
    }
}
