// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.math

import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.OrientationScoreCard
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.core.model.ScreenOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.atan2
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
    fun liveTiltAndHeadingMatchPrelockAndSwitchBoundariesBitForBit() {
        val out = CoordinateMapper.MutableGravityReading()
        for (current in ScreenOrientation.entries) {
            for (boundary in intArrayOf(0, 16, 26, 55, 90, 180)) {
                for (side in intArrayOf(-1, 1)) {
                    for (offset in doubleArrayOf(-0.0001, 0.0, 0.0001)) {
                        val angle = Math.toRadians(current.degrees + side * (boundary + offset))
                        val x = sin(angle).toFloat()
                        val y = cos(angle).toFloat()
                        CoordinateMapper.computeGravityOrientationInto(x, y, 0f, current, true, out)
                        // Reference the original Float wrap, including rounding near north.
                        val raw = Math.toDegrees(atan2(x.toDouble(), y.toDouble())).toFloat()
                        val heading = ((raw % 360f) + 360f) % 360f
                        val tilt = ScreenOrientation.angularDistance(heading, current.degrees.toFloat())
                        assertEquals(heading.toRawBits(), out.continuousCcwDeg.toRawBits())
                        assertEquals(tilt.toRawBits(), out.tiltFromCurrentDeg.toRawBits())
                    }
                }
            }
        }
    }

    @Test
    fun reusedReadingClearsTiltOnBothFlatFacesAndInvalidGravity() {
        val out = CoordinateMapper.MutableGravityReading()
        for (z in floatArrayOf(9.81f, -9.81f, 0f, Float.NaN, Float.POSITIVE_INFINITY)) {
            CoordinateMapper.computeGravityOrientationInto(9.81f, 0f, 0f, ScreenOrientation.PORTRAIT, false, out)
            assertEquals(90f, out.tiltFromCurrentDeg, 0f)
            CoordinateMapper.computeGravityOrientationInto(0f, 0f, z, ScreenOrientation.PORTRAIT, false, out)
            assertEquals(0f, out.tiltFromCurrentDeg, 0f)
            assertTrue(out.isFlat)
            assertTrue(out.continuousCcwDeg.isNaN())
            assertNull(out.proposedOrientation)
        }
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

    private fun uprightSampleFace(score: Float): FaceDetection = FaceDetection(
        x = 50f, y = 30f, width = 120f, height = 140f, score = score,
        rightEye = Point2D(85f, 80f),
        leftEye = Point2D(135f, 80f),
        nose = Point2D(110f, 110f),
        rightMouth = Point2D(90f, 140f),
        leftMouth = Point2D(130f, 140f)
    )

    private fun makeCandidate(
        orientation: ScreenOrientation,
        yunet: Float,
        blaze: Float,
        meshLogit: Float,
        anatomyValid: Boolean
    ): FourWayCandidate {
        val det = if (yunet > 0f) uprightSampleFace(yunet) else null
        val rollEval = det?.let { CoordinateMapper.evaluateFaceRoll(it) }
        val meshProb = CoordinateMapper.meshLogitToProb(meshLogit)
        val fused = CoordinateMapper.computeFusedUprightScore(
            yunetScore = yunet,
            blazeScore = blaze,
            meshLogit = meshLogit,
            meshProb = meshProb,
            anatomyOrderValid = anatomyValid,
            hasAnatomyVerifier = true
        )
        return FourWayCandidate(
            scoreCard = dev.rotateyes.core.model.OrientationScoreCard(
                orientation = orientation,
                cwRotateDeg = CoordinateMapper.frontCameraCwRotationDeg(270, orientation),
                yunetScore = yunet,
                blazeScore = blaze,
                meshLogit = meshLogit,
                meshProb = meshProb,
                fusedScore = fused,
                rollDeg = rollEval?.residualRollDeg,
                anatomyOrderValid = anatomyValid
            ),
            detection = det,
            rollEvaluation = rollEval,
            anatomy = null,
            rotatedWidth = 256,
            rotatedHeight = 192
        )
    }

    @Test
    fun arbitrateFourWay_upsideDownFalsePositiveListedFirst_trueUprightStillWins() {
        // Reproduces real close-up selfie: 90° (upside-down false positive) listed BEFORE 270° (true upright)
        val candidates = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0f, 0.55f, -50f, false),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0.84f, 0.52f, -14.6f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0f, 0.58f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0.92f, 0.88f, +15.6f, true)
        )

        val (_, outcome) = CoordinateMapper.arbitrateFourWay(
            candidates = candidates,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false,
            isDarkFrame = false,
            hasAnatomyVerifier = true
        )

        assertTrue(outcome is dev.rotateyes.core.model.ProbeOutcome.FaceMatched)
        val matched = outcome as dev.rotateyes.core.model.ProbeOutcome.FaceMatched
        assertEquals(ScreenOrientation.REVERSE_LANDSCAPE, matched.orientation)
        assertTrue(matched.marginVsOpposite > 0.25f)
    }

    @Test
    fun arbitrateFourWay_actual180FaceWhenReverseDisabled_suppressedInsteadOfFalse0() {
        // User holds phone 180° upside-down while allowReversePortrait=false:
        // 0° gets 0.83 false positive, 180° gets true 0.92 + Blaze 0.88 + Mesh +15 -> must NOT falsely match 0°!
        val candidates = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0.83f, 0.53f, -6.0f, false),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0f, 0.50f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0.92f, 0.88f, +14.5f, true),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.50f, -50f, false)
        )

        val (_, outcome) = CoordinateMapper.arbitrateFourWay(
            candidates = candidates,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false,
            isDarkFrame = false,
            hasAnatomyVerifier = true
        )

        assertTrue(outcome is dev.rotateyes.core.model.ProbeOutcome.DisallowedOrientation)
        assertEquals(
            ScreenOrientation.REVERSE_PORTRAIT,
            (outcome as dev.rotateyes.core.model.ProbeOutcome.DisallowedOrientation).detectedOrientation
        )
    }

    @Test
    fun arbitrateFourWay_ambiguous0vs180Margin_triggersAnti180Guard() {
        val candidates = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0.72f, 0.66f, +1.0f, true),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0f, 0.40f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0.70f, 0.64f, +0.5f, true),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.40f, -50f, false)
        )

        val (_, outcome) = CoordinateMapper.arbitrateFourWay(
            candidates = candidates,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = true,
            isDarkFrame = false,
            hasAnatomyVerifier = true
        )

        assertTrue(outcome is dev.rotateyes.core.model.ProbeOutcome.Ambiguous180)
    }

    @Test
    fun rotateFaceBox180_isExactInvolution() {
        val orig = uprightSampleFace(0.9f)
        val rot = CoordinateMapper.rotateFaceBox180(orig, 256, 192)
        val back = CoordinateMapper.rotateFaceBox180(rot, 256, 192)
        assertEquals(orig.x, back.x, 0.01f)
        assertEquals(orig.y, back.y, 0.01f)
        assertEquals(orig.width, back.width, 0.01f)
        assertEquals(orig.height, back.height, 0.01f)
    }

    @Test
    fun arbitrateFourWay_dimBedroomBlazeBlind_redistributesWeightAndMatchesCleanly() {
        // Low screen brightness in dark bedroom: YuNet sees upright face (0.72 vs 0.00),
        // FaceMesh sees moderate upright probability (logit +3.0 -> prob ~0.65),
        // but BlazeFace misses all 4 orientations (0.00 across frame -> blazeActiveAcrossFrame=false).
        val meshProbUp = CoordinateMapper.meshLogitToProb(3.0f)
        val fusedUp = CoordinateMapper.computeFusedUprightScore(
            yunetScore = 0.72f,
            blazeScore = 0f,
            meshLogit = 3.0f,
            meshProb = meshProbUp,
            anatomyOrderValid = true,
            hasAnatomyVerifier = true,
            blazeActiveAcrossFrame = false
        )
        val fusedOpp = CoordinateMapper.computeFusedUprightScore(
            yunetScore = 0f,
            blazeScore = 0f,
            meshLogit = -8.0f,
            meshProb = CoordinateMapper.meshLogitToProb(-8.0f),
            anatomyOrderValid = false,
            hasAnatomyVerifier = true,
            blazeActiveAcrossFrame = false
        )
        val face = uprightSampleFace(0.72f)
        val eval = CoordinateMapper.evaluateFaceRoll(face)
        val candidates = listOf(
            FourWayCandidate(
                scoreCard = OrientationScoreCard(ScreenOrientation.PORTRAIT, 270, 0.72f, 0f, 3.0f, meshProbUp, fusedUp, eval.residualRollDeg, true),
                detection = face,
                rollEvaluation = eval,
                anatomy = null,
                rotatedWidth = 200,
                rotatedHeight = 240
            ),
            FourWayCandidate(
                scoreCard = OrientationScoreCard(ScreenOrientation.LANDSCAPE, 0, 0f, 0f, -50f, 0f, 0f, null, false),
                detection = null, rollEvaluation = null, anatomy = null, rotatedWidth = 240, rotatedHeight = 200
            ),
            FourWayCandidate(
                scoreCard = OrientationScoreCard(ScreenOrientation.REVERSE_PORTRAIT, 90, 0f, 0f, -8.0f, CoordinateMapper.meshLogitToProb(-8.0f), fusedOpp, null, false),
                detection = null, rollEvaluation = null, anatomy = null, rotatedWidth = 200, rotatedHeight = 240
            ),
            FourWayCandidate(
                scoreCard = OrientationScoreCard(ScreenOrientation.REVERSE_LANDSCAPE, 180, 0f, 0f, -50f, 0f, 0f, null, false),
                detection = null, rollEvaluation = null, anatomy = null, rotatedWidth = 240, rotatedHeight = 200
            )
        )

        val (_, outcome) = CoordinateMapper.arbitrateFourWay(
            candidates = candidates,
            currentOrientation = ScreenOrientation.LANDSCAPE,
            allowReversePortrait = false,
            isDarkFrame = true,
            hasAnatomyVerifier = true
        )

        assertTrue("Dim room clear YuNet face should match instead of stalling, got $outcome", outcome is dev.rotateyes.core.model.ProbeOutcome.FaceMatched)
        assertEquals(ScreenOrientation.PORTRAIT, (outcome as dev.rotateyes.core.model.ProbeOutcome.FaceMatched).orientation)
    }

    @Test
    fun evaluateFaceRoll_partialFaceMode_acceptsNarrowReflectedEyesButStillRejectsUpsideDown() {
        // Reflected half-face can have tighter inter-ocular width (~10% of bbox width) than full face (12% floor)
        val narrowHalfFace = FaceDetection(
            x = 80f, y = 40f, width = 100f, height = 110f, score = 0.42f,
            rightEye = Point2D(125f, 75f),
            leftEye = Point2D(135f, 75f),
            nose = Point2D(130f, 92f),
            rightMouth = Point2D(125f, 110f),
            leftMouth = Point2D(135f, 110f)
        )
        assertEquals(
            RollVerdict.REJECTED_GEOMETRY,
            CoordinateMapper.evaluateFaceRoll(narrowHalfFace, partialFaceMode = false).verdict
        )
        assertEquals(
            RollVerdict.CONFIRMED_UPRIGHT,
            CoordinateMapper.evaluateFaceRoll(narrowHalfFace, partialFaceMode = true).verdict
        )

        // Inverted polarity (mouth above eyes) MUST STILL be rejected even in partialFaceMode!
        val invertedNarrow = narrowHalfFace.copy(
            rightEye = Point2D(125f, 110f),
            leftEye = Point2D(135f, 110f),
            rightMouth = Point2D(125f, 75f),
            leftMouth = Point2D(135f, 75f)
        )
        assertEquals(
            RollVerdict.REJECTED_GEOMETRY,
            CoordinateMapper.evaluateFaceRoll(invertedNarrow, partialFaceMode = true).verdict
        )
    }

    @Test
    fun arbitrateFourWay_partialFaceMode_recoversHalfFaceWithStrongMarginAndGuardsWeakMargin() {
        // 1. Half-face recovered via Pass 3 (yunet=0.39, blaze=0.56, mesh=+2.6, anatomyValid=true) vs 0 opposite
        val clearHalfFace = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0.39f, 0.56f, +2.6f, true),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0f, 0.12f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0f, 0.10f, -8.0f, false),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.10f, -50f, false)
        )
        val (_, clearOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = clearHalfFace,
            currentOrientation = ScreenOrientation.LANDSCAPE,
            allowReversePortrait = false,
            isDarkFrame = true,
            hasAnatomyVerifier = true,
            partialFaceMode = true
        )
        assertTrue("Expected partial-face recovery match, got $clearOutcome", clearOutcome is dev.rotateyes.core.model.ProbeOutcome.FaceMatched)
        val matched = clearOutcome as dev.rotateyes.core.model.ProbeOutcome.FaceMatched
        assertEquals(ScreenOrientation.PORTRAIT, matched.orientation)
        assertTrue(matched.usedPartialFaceExpansion)

        // 2. Ambiguous 0° vs 180° in partialFaceMode (margin < 0.10) MUST be rejected as Ambiguous180!
        val ambiguousHalfFace = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0.42f, 0.52f, +1.5f, true),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0f, 0.10f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0.40f, 0.48f, +1.0f, true),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.10f, -50f, false)
        )
        val (_, ambigOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = ambiguousHalfFace,
            currentOrientation = ScreenOrientation.LANDSCAPE,
            allowReversePortrait = true,
            isDarkFrame = true,
            hasAnatomyVerifier = true,
            partialFaceMode = true
        )
        assertTrue("Expected Ambiguous180 guard in partialFaceMode, got $ambigOutcome", ambigOutcome is dev.rotateyes.core.model.ProbeOutcome.Ambiguous180)
    }

    @Test
    fun arbitrateFourWay_anatomyOnlyRollDeadzoneIsRespected() {
        val anatomy = dev.rotateyes.core.model.AnatomyLandmarks(
            forehead = Point2D(100f, 40f),
            rightEyeOuter = Point2D(70f, 80f),
            leftEyeOuter = Point2D(130f, 120f),
            noseTip = Point2D(100f, 115f),
            upperLip = Point2D(100f, 145f),
            lowerLip = Point2D(100f, 155f),
            chin = Point2D(100f, 190f),
            rightEar = Point2D(50f, 110f),
            leftEar = Point2D(150f, 110f)
        )
        val tiltedMeshOnly = FourWayCandidate(
            scoreCard = OrientationScoreCard(
                orientation = ScreenOrientation.PORTRAIT,
                cwRotateDeg = 270,
                yunetScore = 0f,
                blazeScore = 0.85f,
                meshLogit = 12f,
                meshProb = 0.92f,
                fusedScore = 0.56f,
                rollDeg = 44f,
                anatomyOrderValid = true
            ),
            detection = null,
            rollEvaluation = null,
            anatomy = anatomy,
            rotatedWidth = 240,
            rotatedHeight = 320
        )
        val candidates = listOf(
            tiltedMeshOnly,
            makeCandidate(ScreenOrientation.LANDSCAPE, 0f, 0.1f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0f, 0.1f, -15f, false),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.1f, -50f, false)
        )
        val (_, outcome) = CoordinateMapper.arbitrateFourWay(
            candidates = candidates,
            currentOrientation = ScreenOrientation.LANDSCAPE,
            allowReversePortrait = false,
            isDarkFrame = false,
            hasAnatomyVerifier = true,
            confirmMaxRollDeg = 35f,
            deadzoneMaxRollDeg = 55f
        )
        assertTrue("Expected InRollDeadzone for 44° FaceMesh-only candidate, got $outcome", outcome is dev.rotateyes.core.model.ProbeOutcome.InRollDeadzone)

        fun arbitrate(roll: Float?, opposite: Float = 0f) = CoordinateMapper.arbitrateFourWay(
            candidates.mapIndexed { index, c ->
                when (index) {
                    0 -> c.copy(scoreCard = c.scoreCard.copy(rollDeg = roll))
                    2 -> c.copy(scoreCard = c.scoreCard.copy(fusedScore = opposite))
                    else -> c
                }
            },
            ScreenOrientation.LANDSCAPE, false, false, true
        ).second
        for (roll in listOf(55.01f, -56f, 90f, 180f, Float.NaN, null)) {
            assertTrue("roll=$roll", arbitrate(roll) is dev.rotateyes.core.model.ProbeOutcome.NoFaceFound)
        }
        assertTrue(arbitrate(-55f) is dev.rotateyes.core.model.ProbeOutcome.InRollDeadzone)
        assertTrue(arbitrate(35f) is dev.rotateyes.core.model.ProbeOutcome.FaceMatched)
        assertTrue(arbitrate(0f, 0.53f) is dev.rotateyes.core.model.ProbeOutcome.Ambiguous180)
        assertTrue(arbitrate(0f, Float.NaN) is dev.rotateyes.core.model.ProbeOutcome.Failed)
    }

    @Test
    fun computeFusedUprightScore_nonFiniteInputsReturnNaNInsteadOfClampingToOne() {
        for (bad in listOf(Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NaN)) {
            assertTrue(
                "yunet=$bad",
                CoordinateMapper.computeFusedUprightScore(bad, 0.8f, 10f, 0.9f, true, true).isNaN()
            )
            assertTrue(
                "yunet=$bad noVerifier",
                CoordinateMapper.computeFusedUprightScore(bad, 0f, -50f, 0f, false, false).isNaN()
            )
            assertTrue(
                "blaze=$bad",
                CoordinateMapper.computeFusedUprightScore(0.8f, bad, 10f, 0.9f, true, true).isNaN()
            )
            assertTrue(
                "meshLogit=$bad",
                CoordinateMapper.computeFusedUprightScore(0.8f, 0.8f, bad, 0.9f, true, true).isNaN()
            )
            assertTrue(
                "meshProb=$bad",
                CoordinateMapper.computeFusedUprightScore(0.8f, 0.8f, 10f, bad, true, true).isNaN()
            )
        }
    }

    @Test
    fun arbitrateFourWay_nonFiniteYunetScoreReturnsFailed() {
        val base = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0.90f, 0.88f, +14f, true),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0f, 0.1f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0f, 0.1f, -15f, false),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.1f, -50f, false)
        )
        for (bad in listOf(Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NaN)) {
            // Even if fusedScore was clamped or spoofed to a finite 1.0f, non-finite yunetScore MUST fail.
            val corruptedDirect = base.mapIndexed { idx, c ->
                if (idx == 0) c.copy(scoreCard = c.scoreCard.copy(yunetScore = bad, fusedScore = 1.0f)) else c
            }
            val (_, directOutcome) = CoordinateMapper.arbitrateFourWay(
                candidates = corruptedDirect,
                currentOrientation = ScreenOrientation.LANDSCAPE,
                allowReversePortrait = false,
                isDarkFrame = false,
                hasAnatomyVerifier = true
            )
            assertTrue("direct yunet=$bad expected Failed, got $directOutcome",
                directOutcome is dev.rotateyes.core.model.ProbeOutcome.Failed)

            // Also verify non-finite yunetScore flowing through computeFusedUprightScore fails cleanly.
            val corruptedOpposite = base.mapIndexed { idx, c ->
                if (idx == 2) {
                    val fused = CoordinateMapper.computeFusedUprightScore(bad, 0.1f, -15f, 0.05f, false, true)
                    c.copy(scoreCard = c.scoreCard.copy(yunetScore = bad, fusedScore = fused))
                } else c
            }
            val (_, oppOutcome) = CoordinateMapper.arbitrateFourWay(
                candidates = corruptedOpposite,
                currentOrientation = ScreenOrientation.LANDSCAPE,
                allowReversePortrait = false,
                isDarkFrame = false,
                hasAnatomyVerifier = true
            )
            assertTrue("opposite yunet=$bad expected Failed, got $oppOutcome",
                oppOutcome is dev.rotateyes.core.model.ProbeOutcome.Failed)
        }
    }

    @Test
    fun evaluateFaceRoll_bottomClippedMissingChin_passesViaEyesNoseTriangleAndRejectsInverted() {
        // Upright face near the bottom border of a 256x192 frame: chin/mouth clipped off so mouth
        // landmarks compress upward (downDy = 18 < eyeDist * 0.35 = 21), while eyes + nose form
        // an unambiguous downward upright triangle.
        val missingChin = FaceDetection(
            x = 78f, y = 112f, width = 100f, height = 78f, score = 0.88f,
            rightEye = Point2D(98f, 152f),
            leftEye = Point2D(158f, 152f),
            nose = Point2D(128f, 174f),
            rightMouth = Point2D(114f, 170f),
            leftMouth = Point2D(142f, 170f)
        )
        // Without imageHeight (non-clipped), compressed mouth fails the standard ratio
        assertEquals(
            RollVerdict.REJECTED_GEOMETRY,
            CoordinateMapper.evaluateFaceRoll(missingChin).verdict
        )
        // With imageHeight = 192, bottom clipping is detected and rigid eyes+nose triangle confirms upright!
        val confirmed = CoordinateMapper.evaluateFaceRoll(missingChin, imageWidth = 256, imageHeight = 192)
        assertEquals(RollVerdict.CONFIRMED_UPRIGHT, confirmed.verdict)
        assertEquals(0f, confirmed.residualRollDeg, 0.5f)

        // Upside-down face near bottom border (nose or mouth above eyes) MUST STILL be rejected!
        val invertedNearBottom = missingChin.copy(
            nose = Point2D(128f, 136f),
            rightMouth = Point2D(114f, 128f),
            leftMouth = Point2D(142f, 128f)
        )
        assertEquals(
            RollVerdict.REJECTED_GEOMETRY,
            CoordinateMapper.evaluateFaceRoll(invertedNearBottom, imageWidth = 256, imageHeight = 192).verdict
        )
    }

    @Test
    fun arbitrateFourWay_rejectedBlazeRollGeometry_cannotBeOverriddenByCanonicalFaceMesh() {
        val anatomy = dev.rotateyes.core.model.AnatomyLandmarks(
            forehead = Point2D(100f, 40f),
            rightEyeOuter = Point2D(70f, 80f),
            leftEyeOuter = Point2D(130f, 80f),
            noseTip = Point2D(100f, 110f),
            upperLip = Point2D(100f, 140f),
            lowerLip = Point2D(100f, 148f),
            chin = Point2D(100f, 180f),
            rightEar = Point2D(50f, 105f),
            leftEar = Point2D(150f, 105f)
        )
        for (rejected in listOf(
            FaceRollEvaluation(RollVerdict.REJECTED_GEOMETRY, 180f, "mouth_not_below_eyes"),
            FaceRollEvaluation(RollVerdict.REJECTED_GEOMETRY, 0f, "eye_distance_too_small")
        )) {
            val upsideDownBlazeMesh = FourWayCandidate(
                scoreCard = OrientationScoreCard(
                    orientation = ScreenOrientation.REVERSE_PORTRAIT,
                    cwRotateDeg = 90,
                    yunetScore = 0f,
                    blazeScore = 0.82f,
                    meshLogit = 12f,
                    meshProb = 0.92f,
                    fusedScore = 0.55f,
                    rollDeg = 0f, // Even if canonical FaceMesh reported 0°
                    anatomyOrderValid = true
                ),
                detection = uprightSampleFace(0.82f),
                rollEvaluation = rejected,
                anatomy = anatomy,
                rotatedWidth = 240,
                rotatedHeight = 320
            )
            val candidates = listOf(
                makeCandidate(ScreenOrientation.PORTRAIT, 0f, 0.1f, -50f, false),
                makeCandidate(ScreenOrientation.LANDSCAPE, 0f, 0.1f, -50f, false),
                upsideDownBlazeMesh,
                makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.1f, -50f, false)
            )
            val (_, outcome) = CoordinateMapper.arbitrateFourWay(
                candidates = candidates,
                currentOrientation = ScreenOrientation.PORTRAIT,
                allowReversePortrait = true,
                isDarkFrame = false,
                hasAnatomyVerifier = true,
                partialFaceMode = true
            )
            assertTrue(
                "Rejected roll (${rejected.geometryReason}) must never win via anatomyOverrideOk, got $outcome",
                outcome is dev.rotateyes.core.model.ProbeOutcome.NoFaceFound
            )
        }
    }

    @Test
    fun isGroundedInMirroredCanvas_acceptsRealSideCroppedHalfFaceAndRejectsMirroredBorderHallucination() {
        // 176x132 -> MirrorSides expands to 308x210 (real center ~ [66..242] x [39..171])
        val realSideHalfFace = FaceDetection(
            x = 22f, y = 55f, width = 90f, height = 100f, score = 0.45f,
            rightEye = Point2D(46f, 88f),   // mirrored left side
            leftEye = Point2D(86f, 88f),    // real eye strictly inside [66..242]
            nose = Point2D(66f, 108f),      // nose right at real boundary
            rightMouth = Point2D(52f, 130f),
            leftMouth = Point2D(80f, 130f)
        )
        assertTrue(CoordinateMapper.isGroundedInMirroredCanvas(realSideHalfFace, 308, 210))

        // Hallucinated artifact living mostly inside left mirrored border
        val borderHallucination = FaceDetection(
            x = 4f, y = 55f, width = 72f, height = 96f, score = 0.48f,
            rightEye = Point2D(22f, 88f),
            leftEye = Point2D(54f, 88f),
            nose = Point2D(38f, 108f),
            rightMouth = Point2D(26f, 128f),
            leftMouth = Point2D(50f, 128f)
        )
        assertFalse(CoordinateMapper.isGroundedInMirroredCanvas(borderHallucination, 308, 210))

        // Artifact with nose inside top black padding bar
        val topPaddingArtifact = realSideHalfFace.copy(
            y = 2f,
            rightEye = Point2D(80f, 16f),
            leftEye = Point2D(120f, 16f),
            nose = Point2D(100f, 30f)
        )
        assertFalse(CoordinateMapper.isGroundedInMirroredCanvas(topPaddingArtifact, 308, 210))
    }

    @Test
    fun arbitrateFourWay_30to45DegHeadTilt_90DegAdjacentConflictKeepsCurrentInsteadOfFlipping() {
        fun tiltedFace(score: Float, rollDeg: Float): FaceDetection {
            val angleRad = Math.toRadians(rollDeg.toDouble())
            fun rot(x: Float, y: Float): Point2D {
                val dx = x - 110f
                val dy = y - 110f
                return Point2D(
                    (110f + dx * cos(angleRad) - dy * sin(angleRad)).toFloat(),
                    (110f + dx * sin(angleRad) + dy * cos(angleRad)).toFloat()
                )
            }
            return FaceDetection(
                x = 50f, y = 30f, width = 120f, height = 140f, score = score,
                rightEye = rot(85f, 80f),
                leftEye = rot(135f, 80f),
                nose = rot(110f, 110f),
                rightMouth = rot(90f, 140f),
                leftMouth = rot(130f, 140f)
            )
        }

        fun makeTiltedCandidate(
            orientation: ScreenOrientation,
            yunet: Float,
            blaze: Float,
            meshLogit: Float,
            rollDeg: Float
        ): FourWayCandidate {
            val det = tiltedFace(yunet, rollDeg)
            val rollEval = CoordinateMapper.evaluateFaceRoll(det)
            val meshProb = CoordinateMapper.meshLogitToProb(meshLogit)
            val fused = CoordinateMapper.computeFusedUprightScore(
                yunetScore = yunet,
                blazeScore = blaze,
                meshLogit = meshLogit,
                meshProb = meshProb,
                anatomyOrderValid = true,
                hasAnatomyVerifier = true
            )
            return FourWayCandidate(
                scoreCard = OrientationScoreCard(
                    orientation = orientation,
                    cwRotateDeg = CoordinateMapper.frontCameraCwRotationDeg(270, orientation),
                    yunetScore = yunet,
                    blazeScore = blaze,
                    meshLogit = meshLogit,
                    meshProb = meshProb,
                    fusedScore = fused,
                    rollDeg = rollEval.residualRollDeg,
                    anatomyOrderValid = true
                ),
                detection = det,
                rollEvaluation = rollEval,
                anatomy = null,
                rotatedWidth = 256,
                rotatedHeight = 192
            )
        }

        // 1. User lies tilted ~38° in bed: PORTRAIT sees face at +38° (DEADZONE, fused ~0.68),
        //    LANDSCAPE fires simultaneously with landmark noise at -32° (fused ~0.71).
        //    Must NOT flip to LANDSCAPE — must return InRollDeadzone(PORTRAIT)!
        val diagonalConflict = listOf(
            makeTiltedCandidate(ScreenOrientation.PORTRAIT, yunet = 0.72f, blaze = 0.65f, meshLogit = +4.0f, rollDeg = 38f),
            makeTiltedCandidate(ScreenOrientation.LANDSCAPE, yunet = 0.75f, blaze = 0.68f, meshLogit = +5.0f, rollDeg = -32f),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0f, 0.1f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.1f, -50f, false)
        )
        val (_, conflictOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = diagonalConflict,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false,
            isDarkFrame = false,
            hasAnatomyVerifier = true
        )
        assertTrue(
            "30°-45° 90°-adjacent conflict must stay in InRollDeadzone instead of flipping, got $conflictOutcome",
            conflictOutcome is dev.rotateyes.core.model.ProbeOutcome.InRollDeadzone
        )
        assertEquals(
            ScreenOrientation.PORTRAIT,
            (conflictOutcome as dev.rotateyes.core.model.ProbeOutcome.InRollDeadzone).candidateOrientation
        )

        // 2. Strong YuNet tilted face at +40° whose un-derotated Blaze/FaceMesh dipped (fused ~0.46 < 0.50)
        //    must still resolve cleanly to InRollDeadzone instead of false NoFaceFound -> YieldToSystem!
        val dippedDeadzone = listOf(
            makeTiltedCandidate(ScreenOrientation.PORTRAIT, yunet = 0.66f, blaze = 0.36f, meshLogit = -3.0f, rollDeg = 40f),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0f, 0.1f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0f, 0.1f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.1f, -50f, false)
        )
        val (_, dippedOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = dippedDeadzone,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false,
            isDarkFrame = false,
            hasAnatomyVerifier = true
        )
        assertTrue(
            "Strong YuNet 40° deadzone face must not degrade into NoFaceFound, got $dippedOutcome",
            dippedOutcome is dev.rotateyes.core.model.ProbeOutcome.InRollDeadzone
        )
    }

    @Test
    fun v093_evaluateFaceRoll_rejectsOutOfFrameZigzagHallucinationsAndFlippedEars() {
        // 1. Out-of-frame forehead/eye-above-top-edge + 85° zigzag nose hallucination on 256x192 frame
        val edgeClippedZigzag = FaceDetection(
            x = 95f, y = -8f, width = 72f, height = 74f, score = 0.88f,
            rightEye = Point2D(125.0f, -3.5f),
            leftEye = Point2D(156.1f, 5.2f),
            nose = Point2D(109.9f, 19.1f),
            rightMouth = Point2D(111.5f, 45.1f),
            leftMouth = Point2D(139.0f, 54.3f)
        )
        val evalEdge = CoordinateMapper.evaluateFaceRoll(edgeClippedZigzag, imageWidth = 256, imageHeight = 192)
        assertEquals(
            "Out-of-frame & zigzag landmarks must be REJECTED_GEOMETRY",
            RollVerdict.REJECTED_GEOMETRY,
            evalEdge.verdict
        )

        // 2. Pure in-frame zigzag nose (all points inside [0,256]x[0,192], yet nose swings far laterally
        //    creating > 70° kink between eyeMid->nose and nose->mouthMid) must still be rejected!
        val inFrameZigzag = FaceDetection(
            x = 95f, y = 20f, width = 72f, height = 74f, score = 0.86f,
            rightEye = Point2D(125.0f, 30.0f),
            leftEye = Point2D(156.1f, 38.7f),
            nose = Point2D(109.9f, 52.6f),
            rightMouth = Point2D(111.5f, 78.6f),
            leftMouth = Point2D(139.0f, 87.8f)
        )
        assertEquals(
            "In-frame zigzag nose hallucination must be REJECTED_GEOMETRY",
            RollVerdict.REJECTED_GEOMETRY,
            CoordinateMapper.evaluateFaceRoll(inFrameZigzag, imageWidth = 256, imageHeight = 192).verdict
        )

        // 3. Flipped BlazeFace ear polarity (rightEar on left side of leftEar) must be rejected
        val flippedEars = FaceDetection(
            x = 80f, y = 40f, width = 96f, height = 100f, score = 0.85f,
            rightEye = Point2D(106f, 75f),
            leftEye = Point2D(150f, 75f),
            nose = Point2D(128f, 96f),
            rightMouth = Point2D(114f, 118f),
            leftMouth = Point2D(142f, 118f),
            rightEar = Point2D(172f, 88f),
            leftEar = Point2D(84f, 88f)
        )
        assertEquals(
            "Inverted ear polarity must be REJECTED_GEOMETRY",
            RollVerdict.REJECTED_GEOMETRY,
            CoordinateMapper.evaluateFaceRoll(flippedEars, imageWidth = 256, imageHeight = 192).verdict
        )
    }

    @Test
    fun v093_negativeLogitVetoAndThreeModelFusion_crushesInvalidHypothesesAndWinsCleanly() {
        val score0 = CoordinateMapper.computeFusedUprightScore(
            yunetScore = 0.88f, blazeScore = 0.48f, meshLogit = -10.8f,
            meshProb = CoordinateMapper.meshLogitToProb(-10.8f),
            anatomyOrderValid = false, hasAnatomyVerifier = true
        )
        val score90 = CoordinateMapper.computeFusedUprightScore(
            yunetScore = 0.77f, blazeScore = 0.68f, meshLogit = +3.9f,
            meshProb = CoordinateMapper.meshLogitToProb(+3.9f),
            anatomyOrderValid = true, hasAnatomyVerifier = true
        )
        val score180 = CoordinateMapper.computeFusedUprightScore(
            yunetScore = 0.92f, blazeScore = 0.90f, meshLogit = +14.5f,
            meshProb = CoordinateMapper.meshLogitToProb(+14.5f),
            anatomyOrderValid = true, hasAnatomyVerifier = true
        )
        val score270 = CoordinateMapper.computeFusedUprightScore(
            yunetScore = 0.52f, blazeScore = 0.78f, meshLogit = -10.2f,
            meshProb = CoordinateMapper.meshLogitToProb(-10.2f),
            anatomyOrderValid = false, hasAnatomyVerifier = true
        )

        assertTrue("Strong negative logit (-10.8) + invalid anatomy must be crushed < 0.35, got $score0", score0 < 0.35f)
        assertTrue("Strong negative logit (-10.2) + invalid anatomy must be crushed < 0.35, got $score270", score270 < 0.35f)
        assertTrue("True upright face (+14.5) must decisively beat 90° (+3.9) by > 0.15: $score180 vs $score90", score180 - score90 > 0.15f)
        assertTrue("True upright face must decisively beat opposite 0° by > 0.55: $score180 vs $score0", score180 - score0 > 0.55f)
    }

    @Test
    fun v093_rotateFaceBox180_preservesExactCenterOnEdgeClippedBoxesAndMirrorsEars() {
        val edgeBox = FaceDetection(
            x = -20f, y = -15f, width = 80f, height = 100f, score = 0.88f,
            rightEye = Point2D(5f, 20f),
            leftEye = Point2D(35f, 20f),
            nose = Point2D(20f, 40f),
            rightMouth = Point2D(10f, 65f),
            leftMouth = Point2D(30f, 65f),
            rightEar = Point2D(-10f, 35f),
            leftEar = Point2D(50f, 35f)
        )
        val mirrored = CoordinateMapper.rotateFaceBox180(edgeBox, 256, 192)
        val origCx = edgeBox.x + edgeBox.width * 0.5f
        val origCy = edgeBox.y + edgeBox.height * 0.5f
        val mirroredCx = mirrored.x + mirrored.width * 0.5f
        val mirroredCy = mirrored.y + mirrored.height * 0.5f
        assertEquals(256f - origCx, mirroredCx, 1e-4f)
        assertEquals(192f - origCy, mirroredCy, 1e-4f)
        assertEquals(256f - edgeBox.leftEar!!.x, mirrored.rightEar!!.x, 1e-4f)
        assertEquals(192f - edgeBox.leftEar!!.y, mirrored.rightEar!!.y, 1e-4f)
        assertEquals(256f - edgeBox.rightEar!!.x, mirrored.leftEar!!.x, 1e-4f)
        assertEquals(192f - edgeBox.rightEar!!.y, mirrored.leftEar!!.y, 1e-4f)
    }

    @Test
    fun v093_arbitrateFourWay_unverifiedCurrentOrientationAndDecisiveMeshEscapeWrongLandscape() {
        fun makeCand(
            orientation: ScreenOrientation,
            yunet: Float,
            blaze: Float,
            meshLogit: Float,
            rollDeg: Float,
            anatomyValid: Boolean
        ): FourWayCandidate {
            val rad = Math.toRadians(rollDeg.toDouble())
            val c = kotlin.math.cos(rad).toFloat()
            val s = kotlin.math.sin(rad).toFloat()
            fun pt(lx: Float, ly: Float) = Point2D(128f + lx * c - ly * s, 96f + lx * s + ly * c)
            val det = FaceDetection(
                x = 88f, y = 56f, width = 80f, height = 80f, score = yunet,
                rightEye = pt(-20f, -12f), leftEye = pt(20f, -12f),
                nose = pt(0f, 0f), rightMouth = pt(-12f, 20f), leftMouth = pt(12f, 20f)
            )
            val rollEval = CoordinateMapper.evaluateFaceRoll(det, imageWidth = 256, imageHeight = 192)
            val meshProb = CoordinateMapper.meshLogitToProb(meshLogit)
            val fused = CoordinateMapper.computeFusedUprightScore(
                yunetScore = yunet, blazeScore = blaze, meshLogit = meshLogit,
                meshProb = meshProb,
                anatomyOrderValid = anatomyValid, hasAnatomyVerifier = true
            )
            return FourWayCandidate(
                scoreCard = OrientationScoreCard(
                    orientation = orientation,
                    cwRotateDeg = CoordinateMapper.frontCameraCwRotationDeg(270, orientation),
                    yunetScore = yunet,
                    blazeScore = blaze,
                    meshLogit = meshLogit,
                    meshProb = meshProb,
                    fusedScore = fused,
                    rollDeg = rollEval.residualRollDeg,
                    anatomyOrderValid = anatomyValid
                ),
                detection = det,
                rollEvaluation = rollEval,
                anatomy = null,
                rotatedWidth = 256,
                rotatedHeight = 192
            )
        }

        // Case A: Unverified accidental OS LANDSCAPE (90°) while real face is tilted 28° at PORTRAIT (0°)
        // -> must escape to PORTRAIT instead of locking LANDSCAPE via 90°-adjacent guard or 25° ceiling!
        val unverifiedEscape = listOf(
            makeCand(ScreenOrientation.PORTRAIT, yunet = 0.88f, blaze = 0.86f, meshLogit = +12.0f, rollDeg = 28f, anatomyValid = true),
            makeCand(ScreenOrientation.LANDSCAPE, yunet = 0.72f, blaze = 0.62f, meshLogit = +2.5f, rollDeg = -36f, anatomyValid = true),
            makeCand(ScreenOrientation.REVERSE_PORTRAIT, yunet = 0f, blaze = 0.10f, meshLogit = -12.0f, rollDeg = 0f, anatomyValid = false),
            makeCand(ScreenOrientation.REVERSE_LANDSCAPE, yunet = 0f, blaze = 0.10f, meshLogit = -12.0f, rollDeg = 0f, anatomyValid = false)
        )
        val (_, unverifiedOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = unverifiedEscape,
            currentOrientation = ScreenOrientation.LANDSCAPE,
            allowReversePortrait = true,
            isDarkFrame = false,
            hasAnatomyVerifier = true,
            currentOrientationVerified = false
        )
        assertTrue("Unverified LANDSCAPE must escape to PORTRAIT, got $unverifiedOutcome", unverifiedOutcome is dev.rotateyes.core.model.ProbeOutcome.FaceMatched)
        assertEquals(ScreenOrientation.PORTRAIT, (unverifiedOutcome as dev.rotateyes.core.model.ProbeOutcome.FaceMatched).orientation)

        // Case B: Verified LANDSCAPE (90°) when true face at REVERSE_PORTRAIT (180°) has decisive FaceMesh
        // (+14.5 vs +3.9) and crisp upright roll (12°): MUST switch to 180° even when fused score dips slightly!
        val decisive180 = listOf(
            makeCand(ScreenOrientation.PORTRAIT, yunet = 0.88f, blaze = 0.48f, meshLogit = -10.8f, rollDeg = 10f, anatomyValid = false),
            makeCand(ScreenOrientation.LANDSCAPE, yunet = 0.77f, blaze = 0.68f, meshLogit = +3.9f, rollDeg = -34f, anatomyValid = true),
            makeCand(ScreenOrientation.REVERSE_PORTRAIT, yunet = 0.84f, blaze = 0.82f, meshLogit = +14.5f, rollDeg = 12f, anatomyValid = true),
            makeCand(ScreenOrientation.REVERSE_LANDSCAPE, yunet = 0.52f, blaze = 0.78f, meshLogit = -10.2f, rollDeg = 20f, anatomyValid = false)
        )
        val (_, decisiveOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = decisive180,
            currentOrientation = ScreenOrientation.LANDSCAPE,
            allowReversePortrait = true,
            isDarkFrame = false,
            hasAnatomyVerifier = true,
            currentOrientationVerified = true
        )
        assertTrue("Decisive FaceMesh 180° must beat 90° residual, got $decisiveOutcome", decisiveOutcome is dev.rotateyes.core.model.ProbeOutcome.FaceMatched)
        assertEquals(ScreenOrientation.REVERSE_PORTRAIT, (decisiveOutcome as dev.rotateyes.core.model.ProbeOutcome.FaceMatched).orientation)
    }

    @Test
    fun v093_gravityFarSideDeadHole_snapsToNearestAllowedOrientationInsteadOfTeleportingBack() {
        // 216° CCW: 36° from REVERSE_PORTRAIT (180°), 54° from REVERSE_LANDSCAPE (270°), 126° from LANDSCAPE (90°).
        // With currentOrientation = LANDSCAPE and allowReversePortrait = true, must snap to 180° (NOT stay 90°!).
        val rad216 = Math.toRadians(216.0)
        val gx = (9.81 * kotlin.math.sin(rad216)).toFloat()
        val gy = (9.81 * kotlin.math.cos(rad216)).toFloat()
        val readingAllow180 = CoordinateMapper.computeGravityOrientation(
            gx = gx, gy = gy, gz = 0f,
            currentOrientation = ScreenOrientation.LANDSCAPE,
            allowReversePortrait = true,
            switchThresholdDeg = 55f
        )
        assertEquals(ScreenOrientation.REVERSE_PORTRAIT, readingAllow180.proposedOrientation)

        // When allowReversePortrait = false, 216° is 54° from 270° (< 65° nearest allowed),
        // snapping to REVERSE_LANDSCAPE (270°) instead of clinging to 126°-away LANDSCAPE (90°),
        // while pure 180° (90° from both landscapes) still safely preserves LANDSCAPE.
        val readingPure180 = CoordinateMapper.computeGravityOrientation(
            gx = 0f, gy = -9.81f, gz = 0f,
            currentOrientation = ScreenOrientation.LANDSCAPE,
            allowReversePortrait = false,
            switchThresholdDeg = 55f
        )
        assertEquals(ScreenOrientation.LANDSCAPE, readingPure180.proposedOrientation)
    }

    @Test
    fun v094_darkMirroredAndDeepNegMeshGhostsBlocked_whileRealDarkCloseUpAndMirroredFaceStillMatch() {
        fun darkCand(
            ori: ScreenOrientation,
            yunet: Float,
            blaze: Float,
            meshLogit: Float,
            anatomyValid: Boolean
        ): FourWayCandidate {
            val det = if (yunet > 0f) {
                FaceDetection(
                    x = 70f, y = 40f, width = 90f, height = 100f, score = yunet,
                    rightEye = Point2D(95f, 74f), leftEye = Point2D(135f, 74f),
                    nose = Point2D(115f, 94f), rightMouth = Point2D(102f, 118f), leftMouth = Point2D(128f, 118f)
                )
            } else null
            val rollEval = det?.let { CoordinateMapper.evaluateFaceRoll(it, partialFaceMode = true, imageWidth = 256, imageHeight = 256) }
            val meshProb = CoordinateMapper.meshLogitToProb(meshLogit)
            val fused = CoordinateMapper.computeFusedUprightScore(
                yunetScore = yunet,
                blazeScore = blaze,
                meshLogit = meshLogit,
                meshProb = meshProb,
                anatomyOrderValid = anatomyValid,
                hasAnatomyVerifier = true,
                blazeActiveAcrossFrame = true
            )
            return FourWayCandidate(
                scoreCard = OrientationScoreCard(
                    orientation = ori,
                    cwRotateDeg = CoordinateMapper.frontCameraCwRotationDeg(270, ori),
                    yunetScore = yunet,
                    blazeScore = blaze,
                    meshLogit = meshLogit,
                    meshProb = meshProb,
                    fusedScore = fused,
                    rollDeg = rollEval?.residualRollDeg,
                    anatomyOrderValid = anatomyValid
                ),
                detection = det,
                rollEvaluation = rollEval,
                anatomy = null,
                rotatedWidth = 256,
                rotatedHeight = 256
            )
        }

        // Case 1: Dark MIRROR_SIDES canvas where 0° missed and 90° hallucinated (YuNet=0.78, Blaze=0.56, Mesh=-6.4✗)
        // MUST be rejected as NoFaceFound instead of flipping upright portrait phone into sideways landscape!
        val darkMirrorGhost = listOf(
            darkCand(ScreenOrientation.PORTRAIT, 0f, 0.25f, -50f, false),
            darkCand(ScreenOrientation.LANDSCAPE, 0.78f, 0.56f, -6.4f, false),
            darkCand(ScreenOrientation.REVERSE_PORTRAIT, 0f, 0.15f, -50f, false),
            darkCand(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.20f, -50f, false)
        )
        val (_, ghostOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = darkMirrorGhost,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false,
            isDarkFrame = true,
            hasAnatomyVerifier = true,
            partialFaceMode = true,
            isMirroredCanvas = true
        )
        assertTrue("Dark MIRROR_SIDES ghost (-6.4✗) must be rejected, got $ghostOutcome",
            ghostOutcome is dev.rotateyes.core.model.ProbeOutcome.NoFaceFound)

        // Case 2: Real dark MIRROR_SIDES face (YuNet=0.74, Blaze=0.71, Mesh=-1.6✗) still matches cleanly!
        val realDarkMirror = listOf(
            darkCand(ScreenOrientation.PORTRAIT, 0.74f, 0.71f, -1.6f, false),
            darkCand(ScreenOrientation.LANDSCAPE, 0.78f, 0.56f, -6.4f, false),
            darkCand(ScreenOrientation.REVERSE_PORTRAIT, 0f, 0.42f, -12.0f, false),
            darkCand(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.30f, -50f, false)
        )
        val (_, realMirrorOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = realDarkMirror,
            currentOrientation = ScreenOrientation.LANDSCAPE,
            allowReversePortrait = false,
            isDarkFrame = true,
            hasAnatomyVerifier = true,
            partialFaceMode = true,
            isMirroredCanvas = true
        )
        assertTrue("Real dark MIRROR_SIDES face (-1.6✗) must still match, got $realMirrorOutcome",
            realMirrorOutcome is dev.rotateyes.core.model.ProbeOutcome.FaceMatched)
        assertEquals(ScreenOrientation.PORTRAIT, (realMirrorOutcome as dev.rotateyes.core.model.ProbeOutcome.FaceMatched).orientation)

        // Case 3: Dark close-up face (YuNet=0.84, Blaze=0.44, Mesh=-4.3✗, fused ~0.51) vs 180° BlazeFace-only noise
        // (YuNet=0.00, Blaze=0.72, Mesh=+0.1✗): 180° unverified noise MUST be penalized so 0° wins with huge margin > 0.25!
        val darkCloseUp = listOf(
            darkCand(ScreenOrientation.PORTRAIT, 0.84f, 0.44f, -4.3f, false),
            darkCand(ScreenOrientation.LANDSCAPE, 0.65f, 0.43f, -5.3f, false),
            darkCand(ScreenOrientation.REVERSE_PORTRAIT, 0f, 0.72f, +0.1f, false),
            darkCand(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.62f, -16.4f, false)
        )
        val (_, closeUpOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = darkCloseUp,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false,
            isDarkFrame = true,
            hasAnatomyVerifier = true,
            partialFaceMode = true,
            isMirroredCanvas = false
        )
        assertTrue("Real dark close-up (-4.3✗) must win cleanly, got $closeUpOutcome",
            closeUpOutcome is dev.rotateyes.core.model.ProbeOutcome.FaceMatched)
        val matchedCloseUp = closeUpOutcome as dev.rotateyes.core.model.ProbeOutcome.FaceMatched
        assertEquals(ScreenOrientation.PORTRAIT, matchedCloseUp.orientation)
        assertTrue("Margin vs 180° Blaze-only noise must be > 0.25, got ${matchedCloseUp.marginVsOpposite}",
            matchedCloseUp.marginVsOpposite > 0.25f)

        // Case 4: Same sideways ghost (0.65, 0.43, -5.3✗) alone when 0° misses MUST be blocked!
        val darkSidewaysOnly = listOf(
            darkCand(ScreenOrientation.PORTRAIT, 0f, 0.20f, -50f, false),
            darkCand(ScreenOrientation.LANDSCAPE, 0.65f, 0.43f, -5.3f, false),
            darkCand(ScreenOrientation.REVERSE_PORTRAIT, 0f, 0.72f, +0.1f, false),
            darkCand(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.62f, -16.4f, false)
        )
        val (_, sidewaysOnlyOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = darkSidewaysOnly,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false,
            isDarkFrame = true,
            hasAnatomyVerifier = true,
            partialFaceMode = true,
            isMirroredCanvas = false
        )
        assertTrue("Deep negative-mesh sideways ghost (-5.3✗) must be blocked, got $sidewaysOnlyOutcome",
            sidewaysOnlyOutcome is dev.rotateyes.core.model.ProbeOutcome.NoFaceFound)
    }

    @Test
    fun v094_evaluateFaceRoll_bottomClippedFaceInsideNeutralBorderPaddedCanvas_usesNoseTriangleRescue() {
        // On NeutralBorder (padY = 28%), canvasHeight = 348 -> real camera frame bottom is at y ≈ 0.82 * 348 = 285.
        // A close-up chin-cropped face has eyes at y=220, nose at y=250, mouth compressed near real bottom y=274
        // (mouthRoll slightly skewed due to edge crop, yet rigid eye->nose downward triangle is crisp upright).
        val paddedBottomClipped = FaceDetection(
            x = 70f, y = 175f, width = 110f, height = 108f, score = 0.76f,
            rightEye = Point2D(98f, 220f),
            leftEye = Point2D(152f, 222f),
            nose = Point2D(125f, 250f),
            rightMouth = Point2D(108f, 276f),
            leftMouth = Point2D(142f, 258f) // skewed lip regression right against real frame bottom
        )
        val eval = CoordinateMapper.evaluateFaceRoll(
            detection = paddedBottomClipped,
            partialFaceMode = true,
            imageWidth = 256,
            imageHeight = 348
        )
        assertEquals(
            "Bottom-clipped upright face inside NeutralBorder canvas must pass via nose triangle, got $eval",
            RollVerdict.CONFIRMED_UPRIGHT,
            eval.verdict
        )

        // Inverted polarity (nose above eyes) at the same padded bottom location MUST STILL be rejected!
        val invertedAtBottom = paddedBottomClipped.copy(
            nose = Point2D(125f, 198f),
            rightMouth = Point2D(108f, 186f),
            leftMouth = Point2D(142f, 186f)
        )
        assertEquals(
            RollVerdict.REJECTED_GEOMETRY,
            CoordinateMapper.evaluateFaceRoll(
                detection = invertedAtBottom,
                partialFaceMode = true,
                imageWidth = 256,
                imageHeight = 348
            ).verdict
        )
    }

    @Test
    fun v102_computeFusedUprightScore_isStrictlyMonotonicAcrossZeroForUnconfirmedMesh() {
        // Unconfirmed FaceMesh (!anatomyOrderValid) below the contradiction threshold (< 3.2f)
        // must decrease monotonically with meshLogit — zero upward cliff when crossing 0.0 downward!
        val logits = listOf(3.1f, 2.5f, 1.7f, 0.5f, 0.0f, -0.6f, -0.8f, -2.1f, -3.6f, -5.5f, -10.8f)
        var prev = Float.POSITIVE_INFINITY
        for (logit in logits) {
            val score = CoordinateMapper.computeFusedUprightScore(
                yunetScore = 0.86f,
                blazeScore = 0.50f,
                meshLogit = logit,
                meshProb = CoordinateMapper.meshLogitToProb(logit),
                anatomyOrderValid = false,
                hasAnatomyVerifier = true
            )
            assertTrue(
                "Expected monotonic non-increasing score at logit=$logit (got $score > prev $prev)",
                score <= prev + 1e-5f
            )
            prev = score
        }
        // High-logit canonical-prior contradiction (>= 3.2f yet !anatomyOrderValid) is strongly penalized.
        val contradiction = CoordinateMapper.computeFusedUprightScore(
            yunetScore = 0.86f, blazeScore = 0.50f, meshLogit = 6.0f,
            meshProb = CoordinateMapper.meshLogitToProb(6.0f),
            anatomyOrderValid = false, hasAnatomyVerifier = true
        )
        assertTrue("Canonical contradiction must be crushed < 0.35, got $contradiction", contradiction < 0.35f)
    }

    @Test
    fun v102_closeUpMultiDirectionAndInvertedHallucinations_blockedAcrossAllRealFoldableScenarios() {
        // Scenario S3: Dim side-cropped upright face (Gravity=0°, Current=0°).
        // All 4 orientations fire YuNet (0.73..0.88), ALL 4 fail FaceMesh (-0.8..-16.4 ✗).
        // Upside-down 180° (-0.8 ✗) MUST NOT flip an upright phone to REVERSE_PORTRAIT!
        val s3 = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0.85f, 0.30f, -5.5f, false),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0.73f, 0.62f, -15.9f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0.88f, 0.44f, -0.8f, false),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0.81f, 0.60f, -16.4f, false)
        )
        val (_, s3Outcome) = CoordinateMapper.arbitrateFourWay(
            candidates = s3,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = true,
            isDarkFrame = true,
            hasAnatomyVerifier = true,
            proposedGravity = ScreenOrientation.PORTRAIT
        )
        assertTrue(
            "S3 unverified 180° hallucination must resolve to Ambiguous180 (triggering Pass 2/3), got $s3Outcome",
            s3Outcome is dev.rotateyes.core.model.ProbeOutcome.Ambiguous180
        )

        // Scenario S1: Bottom-cropped landscape face (Gravity=270°). All 4 fire YuNet, all 4 fail Mesh.
        // Pass 1 must return Ambiguous180 so Pass 3A NeutralBorder runs, and NEVER flip to 180°!
        val s1 = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0.77f, 0.52f, -16.4f, false),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0.89f, 0.36f, -9.1f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0.84f, 0.46f, +1.6f, false),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0.90f, 0.19f, -2.1f, false)
        )
        val (_, s1Outcome) = CoordinateMapper.arbitrateFourWay(
            candidates = s1,
            currentOrientation = ScreenOrientation.REVERSE_LANDSCAPE,
            allowReversePortrait = true,
            isDarkFrame = false,
            hasAnatomyVerifier = true,
            proposedGravity = ScreenOrientation.REVERSE_LANDSCAPE
        )
        assertFalse(
            "S1 unverified Pass 1 must never flip to REVERSE_PORTRAIT, got $s1Outcome",
            s1Outcome is dev.rotateyes.core.model.ProbeOutcome.FaceMatched &&
                s1Outcome.orientation == ScreenOrientation.REVERSE_PORTRAIT
        )
        assertTrue(
            "S1 all-4-unconfirmed Pass 1 should escalate (NoFaceFound or Ambiguous180) to Pass 3A, got $s1Outcome",
            s1Outcome is dev.rotateyes.core.model.ProbeOutcome.Ambiguous180 ||
                s1Outcome is dev.rotateyes.core.model.ProbeOutcome.NoFaceFound
        )

        // Scenario S4 typing dip: Upright 0° temporarily dips while 90°/180°/270° fire unconfirmed YuNet.
        // MUST NOT twitch upright screen sideways or upside-down!
        val s4TypingDip = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0.62f, 0.25f, -6.0f, false),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0.79f, 0.79f, +2.5f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0.89f, 0.43f, +1.7f, false),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0.83f, 0.63f, -3.0f, false)
        )
        val (_, s4DipOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = s4TypingDip,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = true,
            isDarkFrame = true,
            hasAnatomyVerifier = true,
            proposedGravity = ScreenOrientation.PORTRAIT
        )
        assertFalse(
            "Unverified close-up sideways/180° detections must never flip upright typing screen, got $s4DipOutcome",
            s4DipOutcome is dev.rotateyes.core.model.ProbeOutcome.FaceMatched
        )

        // Scenario S4 full face & S2 full face: True FaceMesh-confirmed orientation (+17.3/+19.2 ✓) wins cleanly!
        val s4Full = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0.94f, 0.90f, +17.3f, true),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0.79f, 0.0f, +2.5f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0.89f, 0.43f, +1.7f, false),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0.83f, 0.63f, -3.0f, false)
        )
        val (_, s4FullOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = s4Full,
            currentOrientation = ScreenOrientation.REVERSE_PORTRAIT,
            allowReversePortrait = true,
            isDarkFrame = true,
            hasAnatomyVerifier = true,
            proposedGravity = ScreenOrientation.PORTRAIT
        )
        assertTrue(s4FullOutcome is dev.rotateyes.core.model.ProbeOutcome.FaceMatched)
        assertEquals(ScreenOrientation.PORTRAIT, (s4FullOutcome as dev.rotateyes.core.model.ProbeOutcome.FaceMatched).orientation)
        assertTrue("Expected huge anti-180 margin > 0.35, got ${s4FullOutcome.marginVsOpposite}", s4FullOutcome.marginVsOpposite > 0.35f)
    }

    @Test
    fun v102_symmetricAntiRatchetAndGravityHysteresis_preventStuck180AndFlatChatter() {
        // 1. Symmetric anti-ratchet Guard A: ALREADY stuck at REVERSE_PORTRAIT (180°) against upright
        //    PORTRAIT gravity (even with allowReversePortrait=true): unconfirmed 180° noise MUST NOT
        //    re-confirm REVERSE_PORTRAIT!
        val stuck180 = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0.80f, 0.40f, -2.0f, false),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0f, 0.10f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0.88f, 0.55f, +2.0f, false),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.10f, -50f, false)
        )
        val (_, stuckOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = stuck180,
            currentOrientation = ScreenOrientation.REVERSE_PORTRAIT,
            allowReversePortrait = true,
            isDarkFrame = true,
            hasAnatomyVerifier = true,
            proposedGravity = ScreenOrientation.PORTRAIT
        )
        assertFalse(
            "Stuck 180° must NEVER re-confirm itself on unconfirmed FaceMesh against upright 0° gravity, got $stuckOutcome",
            stuckOutcome is dev.rotateyes.core.model.ProbeOutcome.FaceMatched
        )

        // 2. Guard B: Bright unconfirmed sideways guess against upright gravity cannot flip screen sideways
        //    even if only 1 direction fired YuNet!
        val brightUnconfirmedSide = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0f, 0.20f, -50f, false),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0.88f, 0.72f, +1.8f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0f, 0.10f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.10f, -50f, false)
        )
        val (_, brightSideOutcome) = CoordinateMapper.arbitrateFourWay(
            candidates = brightUnconfirmedSide,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false,
            isDarkFrame = false,
            hasAnatomyVerifier = true,
            proposedGravity = ScreenOrientation.PORTRAIT
        )
        assertTrue(
            "Bright unconfirmed sideways guess contradicting gravity must not flip upright screen, got $brightSideOutcome",
            brightSideOutcome is dev.rotateyes.core.model.ProbeOutcome.NoFaceFound
        )

        // 3. Semantic landscape-natural upside-down portrait (LANDSCAPE = 90°) is suppressed when allowReversePortrait=false,
        //    while ROTATION_180 (REVERSE_PORTRAIT = reverse-landscape) stays permitted!
        val landscapeNatural180 = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0f, 0.05f, -50f, false),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0f, 0.05f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0.92f, 0.88f, +16f, true),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.05f, -50f, false)
        )
        val (_, nat180Out) = CoordinateMapper.arbitrateFourWay(
            candidates = landscapeNatural180,
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false,
            isDarkFrame = false,
            hasAnatomyVerifier = true,
            isNaturalLandscape = true
        )
        assertTrue("Landscape-natural ROTATION_180 (reverse-landscape) must stay allowed", nat180Out is dev.rotateyes.core.model.ProbeOutcome.FaceMatched)

        val landscapeNaturalUpsideDown = listOf(
            makeCandidate(ScreenOrientation.PORTRAIT, 0f, 0.05f, -50f, false),
            makeCandidate(ScreenOrientation.LANDSCAPE, 0.92f, 0.88f, +16f, true),
            makeCandidate(ScreenOrientation.REVERSE_PORTRAIT, 0f, 0.05f, -50f, false),
            makeCandidate(ScreenOrientation.REVERSE_LANDSCAPE, 0f, 0.05f, -50f, false)
        )
        val (_, natUpsideOut) = CoordinateMapper.arbitrateFourWay(
            candidates = landscapeNaturalUpsideDown,
            currentOrientation = ScreenOrientation.REVERSE_LANDSCAPE,
            allowReversePortrait = false,
            isDarkFrame = false,
            hasAnatomyVerifier = true,
            isNaturalLandscape = true
        )
        assertTrue(
            "Landscape-natural ROTATION_90 (upside-down portrait) must be DisallowedOrientation when allowReversePortrait=false, got $natUpsideOut",
            natUpsideOut is dev.rotateyes.core.model.ProbeOutcome.DisallowedOrientation
        )

        // 4. Flat-boundary hysteresis: entering flat at |uZ|=0.90 stays flat at |uZ|=0.85 (wasFlat=true) and exits cleanly at 0.80.
        val flatStick = CoordinateMapper.computeGravityOrientation(
            gx = 0f, gy = 5.16f, gz = 8.34f, // |uZ| ≈ 0.85
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false,
            wasFlat = true
        )
        assertTrue("wasFlat=true must resist chatter at |uZ|=0.85", flatStick.isFlat)
        val flatExit = CoordinateMapper.computeGravityOrientation(
            gx = 0f, gy = 5.88f, gz = 7.85f, // |uZ| ≈ 0.80
            currentOrientation = ScreenOrientation.PORTRAIT,
            allowReversePortrait = false,
            wasFlat = true
        )
        assertFalse("wasFlat=true must exit cleanly at |uZ|=0.80", flatExit.isFlat)
    }
}


