package dev.rotateyes.core.math

import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.core.model.ScreenOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class CoordinateMapperTest {

    @Test
    fun frontCameraCwRotation_standardPhone270_matchesCamera2Spec() {
        assertEquals(270, CoordinateMapper.frontCameraCwRotationDeg(270, ScreenOrientation.PORTRAIT))
        assertEquals(0, CoordinateMapper.frontCameraCwRotationDeg(270, ScreenOrientation.LANDSCAPE))
        assertEquals(90, CoordinateMapper.frontCameraCwRotationDeg(270, ScreenOrientation.REVERSE_PORTRAIT))
        assertEquals(180, CoordinateMapper.frontCameraCwRotationDeg(270, ScreenOrientation.REVERSE_LANDSCAPE))
    }

    @Test
    fun frontCameraCwRotation_tablet90_wrapsProperly() {
        assertEquals(90, CoordinateMapper.frontCameraCwRotationDeg(90, ScreenOrientation.PORTRAIT))
        assertEquals(180, CoordinateMapper.frontCameraCwRotationDeg(90, ScreenOrientation.LANDSCAPE))
        assertEquals(270, CoordinateMapper.frontCameraCwRotationDeg(90, ScreenOrientation.REVERSE_PORTRAIT))
        assertEquals(0, CoordinateMapper.frontCameraCwRotationDeg(90, ScreenOrientation.REVERSE_LANDSCAPE))
    }

    @Test
    fun gravityOrientation_cardinalDirections_alignedWithSurfaceRotation() {
        val g = 9.81f
        // Upright portrait: (0, +g, 0) -> PORTRAIT
        val p = CoordinateMapper.computeGravityOrientation(0f, g, 0f, ScreenOrientation.LANDSCAPE, true)
        assertFalse(p.isFlat)
        assertEquals(ScreenOrientation.PORTRAIT, p.proposedOrientation)

        // 90° CCW (top on left): (+g, 0, 0) -> LANDSCAPE (ROTATION_90)
        val l = CoordinateMapper.computeGravityOrientation(g, 0f, 0f, ScreenOrientation.PORTRAIT, true)
        assertEquals(ScreenOrientation.LANDSCAPE, l.proposedOrientation)

        // Upside down: (0, -g, 0) -> REVERSE_PORTRAIT
        val rp = CoordinateMapper.computeGravityOrientation(0f, -g, 0f, ScreenOrientation.PORTRAIT, true)
        assertEquals(ScreenOrientation.REVERSE_PORTRAIT, rp.proposedOrientation)

        // 90° CW (top on right): (-g, 0, 0) -> REVERSE_LANDSCAPE (ROTATION_270)
        val rl = CoordinateMapper.computeGravityOrientation(-g, 0f, 0f, ScreenOrientation.PORTRAIT, true)
        assertEquals(ScreenOrientation.REVERSE_LANDSCAPE, rl.proposedOrientation)
    }

    @Test
    fun gravityOrientation_hysteresisPreventsJitterUnder55Deg() {
        val g = 9.81f
        val rad50 = Math.toRadians(50.0)
        val reading50 = CoordinateMapper.computeGravityOrientation(
            gx = (g * sin(rad50)).toFloat(),
            gy = (g * cos(rad50)).toFloat(),
            gz = 0f,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false,
            switchThresholdDeg = 55f
        )
        assertEquals(ScreenOrientation.PORTRAIT, reading50.proposedOrientation)

        val rad60 = Math.toRadians(60.0)
        val reading60 = CoordinateMapper.computeGravityOrientation(
            gx = (g * sin(rad60)).toFloat(),
            gy = (g * cos(rad60)).toFloat(),
            gz = 0f,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false,
            switchThresholdDeg = 55f
        )
        assertEquals(ScreenOrientation.LANDSCAPE, reading60.proposedOrientation)
    }

    @Test
    fun gravityOrientation_flatSurfaceGuard_blocksTrigger() {
        val flat = CoordinateMapper.computeGravityOrientation(
            gx = 1.0f,
            gy = 0.5f,
            gz = 9.7f,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false
        )
        assertTrue(flat.isFlat)
        assertNull(flat.proposedOrientation)
    }

    @Test
    fun gravityOrientation_upsideDownWhenReverseDisabled_keepsCurrent() {
        val reading = CoordinateMapper.computeGravityOrientation(
            gx = 0f,
            gy = -9.81f,
            gz = 0f,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false
        )
        assertEquals(ScreenOrientation.PORTRAIT, reading.proposedOrientation)
    }

    @Test
    fun probeOrder_prioritizesProposedThenCurrent_andRespectsReverseSetting() {
        val orderNoRev = CoordinateMapper.buildProbeOrder(
            proposedGravity = ScreenOrientation.LANDSCAPE,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false
        )
        assertEquals(
            listOf(
                ScreenOrientation.LANDSCAPE,
                ScreenOrientation.PORTRAIT,
                ScreenOrientation.REVERSE_LANDSCAPE
            ),
            orderNoRev
        )

        val orderWithRev = CoordinateMapper.buildProbeOrder(
            proposedGravity = ScreenOrientation.REVERSE_LANDSCAPE,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = true
        )
        assertEquals(4, orderWithRev.size)
        assertEquals(ScreenOrientation.REVERSE_LANDSCAPE, orderWithRev[0])
        assertEquals(ScreenOrientation.PORTRAIT, orderWithRev[1])
    }

    @Test
    fun evaluateFaceRoll_uprightFace_confirmedZeroRoll() {
        val face = FaceDetection(
            x = 80f, y = 40f, width = 80f, height = 100f, score = 0.92f,
            rightEye = Point2D(100f, 75f),
            leftEye = Point2D(140f, 75f),
            nose = Point2D(120f, 95f),
            rightMouth = Point2D(105f, 118f),
            leftMouth = Point2D(135f, 118f)
        )
        val eval = CoordinateMapper.evaluateFaceRoll(face)
        assertEquals(RollVerdict.CONFIRMED_UPRIGHT, eval.verdict)
        assertEquals(0f, eval.residualRollDeg, 0.5f)
    }

    @Test
    fun evaluateFaceRoll_tilted42Deg_fallsInDeadzone() {
        // Rotate canonical face landmarks 42° clockwise around (120, 95)
        val angleRad = Math.toRadians(42.0)
        fun rot(x: Float, y: Float): Point2D {
            val dx = x - 120f
            val dy = y - 95f
            val rx = dx * cos(angleRad) - dy * sin(angleRad)
            val ry = dx * sin(angleRad) + dy * cos(angleRad)
            return Point2D((120f + rx).toFloat(), (95f + ry).toFloat())
        }
        val face = FaceDetection(
            x = 70f, y = 40f, width = 100f, height = 110f, score = 0.85f,
            rightEye = rot(100f, 75f),
            leftEye = rot(140f, 75f),
            nose = rot(120f, 95f),
            rightMouth = rot(105f, 118f),
            leftMouth = rot(135f, 118f)
        )
        val eval = CoordinateMapper.evaluateFaceRoll(face)
        assertEquals(RollVerdict.DEADZONE, eval.verdict)
        assertEquals(42f, eval.residualRollDeg, 1.0f)
    }

    @Test
    fun evaluateFaceRoll_upsideDownLandmarks_rejected() {
        val invertedFace = FaceDetection(
            x = 80f, y = 40f, width = 80f, height = 100f, score = 0.7f,
            rightEye = Point2D(100f, 115f),
            leftEye = Point2D(140f, 115f),
            nose = Point2D(120f, 95f),
            rightMouth = Point2D(105f, 75f),
            leftMouth = Point2D(135f, 75f)
        )
        val eval = CoordinateMapper.evaluateFaceRoll(invertedFace)
        assertEquals(RollVerdict.REJECTED_GEOMETRY, eval.verdict)
    }

    @Test
    fun selectPrimaryFace_prefersLargerCenteredFace() {
        val smallCorner = FaceDetection(
            x = 0f, y = 0f, width = 30f, height = 30f, score = 0.95f,
            rightEye = Point2D(10f, 10f), leftEye = Point2D(20f, 10f),
            nose = Point2D(15f, 15f), rightMouth = Point2D(10f, 22f), leftMouth = Point2D(20f, 22f)
        )
        val bigCenter = FaceDetection(
            x = 100f, y = 60f, width = 90f, height = 100f, score = 0.88f,
            rightEye = Point2D(120f, 95f), leftEye = Point2D(170f, 95f),
            nose = Point2D(145f, 115f), rightMouth = Point2D(125f, 140f), leftMouth = Point2D(165f, 140f)
        )
        val picked = CoordinateMapper.selectPrimaryFace(listOf(smallCorner, bigCenter), 320, 240)
        assertEquals(bigCenter, picked)
    }
}
