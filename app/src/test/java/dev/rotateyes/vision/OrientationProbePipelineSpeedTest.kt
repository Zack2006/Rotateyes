// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision

import dev.rotateyes.camera.CapturedYuvFrame
import dev.rotateyes.core.fsm.ProbeRequest
import dev.rotateyes.core.math.CoordinateMapper
import dev.rotateyes.core.math.FaceRollEvaluation
import dev.rotateyes.core.math.RollVerdict
import dev.rotateyes.core.model.AnatomyLandmarks
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.vision.impl.defaultInferenceThreads
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.cos
import kotlin.math.sin

@OptIn(ExperimentalCoroutinesApi::class)
class OrientationProbePipelineSpeedTest {

    private val sensorOrientationDeg = 270

    private fun cwFor(orientation: ScreenOrientation): Int =
        CoordinateMapper.frontCameraCwRotationDeg(sensorOrientationDeg, orientation)

    private fun orientationForCw(cw: Int): ScreenOrientation =
        ScreenOrientation.entries.first { cwFor(it) == cw }

    private fun makeFace(
        score: Float = 0.92f,
        rollDeg: Float = 5f,
        boxWidth: Float = 80f,
        cx: Float = 128f,
        cy: Float = 96f
    ): FaceDetection {
        val rad = Math.toRadians(rollDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        fun pt(lx: Float, ly: Float) = Point2D(cx + lx * c - ly * s, cy + lx * s + ly * c)

        val halfEye = boxWidth * 0.25f
        val eyeY = -boxWidth * 0.15f
        val mouthY = boxWidth * 0.25f
        val halfMouth = boxWidth * 0.14f
        return FaceDetection(
            x = cx - boxWidth * 0.5f,
            y = cy - boxWidth * 0.5f,
            width = boxWidth,
            height = boxWidth,
            score = score,
            rightEye = pt(-halfEye, eyeY),
            leftEye = pt(halfEye, eyeY),
            nose = pt(0f, 0f),
            rightMouth = pt(-halfMouth, mouthY),
            leftMouth = pt(halfMouth, mouthY)
        )
    }

    private fun makeUprightAnatomy(): AnatomyLandmarks = AnatomyLandmarks(
        forehead = Point2D(128f, 56f),
        rightEyeOuter = Point2D(104f, 84f),
        leftEyeOuter = Point2D(152f, 84f),
        noseTip = Point2D(128f, 100f),
        upperLip = Point2D(128f, 118f),
        lowerLip = Point2D(128f, 124f),
        chin = Point2D(128f, 144f),
        rightEar = Point2D(88f, 96f),
        leftEar = Point2D(168f, 96f)
    )

    private fun makeFrame(): CapturedYuvFrame = CapturedYuvFrame(
        cameraId = "1",
        width = 320,
        height = 240,
        sensorOrientationDeg = sensorOrientationDeg,
        yPlane = ByteArray(320 * 240) { 120 },
        uPlane = ByteArray(160 * 120) { 128.toByte() },
        vPlane = ByteArray(160 * 120) { 128.toByte() },
        yRowStride = 320,
        uvRowStride = 160,
        uvPixelStride = 1,
        captureDurationMs = 95L
    )

    private fun makeRequest(
        proposed: ScreenOrientation? = ScreenOrientation.PORTRAIT,
        current: ScreenOrientation = ScreenOrientation.PORTRAIT,
        includeDebugImage: Boolean = false,
        allowReversePortrait: Boolean = false
    ): ProbeRequest = ProbeRequest(
        reason = TriggerReason.POSTURE_SETTLED,
        proposedGravityOrientation = proposed,
        currentOrientation = current,
        settings = AppSettings(allowReversePortrait = allowReversePortrait),
        includeDebugImage = includeDebugImage
    )

    private inner class FakeDetector(
        initiallyInitialized: Boolean = true,
        private val initDelayMs: Long = 0L,
        private val initResult: Boolean = true,
        private val meanLuma: Float = 120f,
        private val changedPixelIn: ScreenOrientation? = null,
        private val detectionsByOrientation: Map<ScreenOrientation, List<FaceDetection>>
    ) : FaceOrientationDetector {
        override val engineName: String = "fake-yunet"
        private var initialized = initiallyInitialized
        val scannedOrientations = mutableListOf<ScreenOrientation>()
        val emittedBgrs = mutableListOf<ByteArray>()

        override suspend fun initialize(): Boolean {
            if (initDelayMs > 0L) delay(initDelayMs)
            initialized = initResult
            return initResult
        }

        override fun isInitialized(): Boolean = initialized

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
            val ori = orientationForCw(cwRotateDeg)
            scannedOrientations.add(ori)
            val landscape = ori.degrees % 180 != 0
            val width = if (landscape) 192 else 256
            val height = if (landscape) 256 else 192
            val bgr = if (returnBgr) {
                ByteArray(width * height * 3) { 42 }.also { bytes ->
                    // The same non-square image at each rotation. Its four corner
                    // tags let FakeVerifier identify orientation from the first pixel.
                    fun tag(offset: Int) = (orientationForCw((cwRotateDeg + offset) % 360).ordinal + 1).toByte()
                    bytes[0] = tag(0)
                    bytes[(height - 1) * width * 3] = tag(90)
                    bytes[bytes.size - 3] = tag(180)
                    bytes[(width - 1) * 3] = tag(270)
                    if (changedPixelIn == ori) bytes[bytes.lastIndex] = 43
                    emittedBgrs.add(bytes)
                }
            } else {
                null
            }
            return DetectorFrameResult(
                detections = detectionsByOrientation[ori].orEmpty(),
                rotatedWidth = width,
                rotatedHeight = height,
                meanLuma = meanLuma,
                bgr = bgr
            )
        }

        override fun close() {
            initialized = false
        }
    }

    private inner class FakeVerifier(
        initiallyInitialized: Boolean = true,
        private val initDelayMs: Long = 0L,
        private val initResult: Boolean = true,
        private val blazeScores: Map<ScreenOrientation, Float>,
        private val uprightOrientation: ScreenOrientation = ScreenOrientation.PORTRAIT,
        private val blazeCenterX: Float? = 128f,
        private val canScreen: Boolean = true,
        private val sideScores: Map<ScreenOrientation, Float> = blazeScores
    ) : AnatomicalOrientationVerifier {
        private var initialized = initiallyInitialized
        val blazeCalls = mutableListOf<ScreenOrientation>()
        val meshCalls = mutableListOf<ScreenOrientation>()

        private fun orientationFromTag(bgr: ByteArray): ScreenOrientation {
            val idx = (bgr[0].toInt() and 0xFF) - 1
            return ScreenOrientation.entries[idx]
        }

        override suspend fun initialize(): Boolean {
            if (initDelayMs > 0L) delay(initDelayMs)
            initialized = initResult
            return initResult
        }

        override fun isInitialized(): Boolean = initialized

        override fun detectBlazeFace(bgr: ByteArray, width: Int, height: Int): BlazeFaceDetection {
            return score(orientationFromTag(bgr))
        }

        override fun detectQuarterTurnBlazeFace(
            bgr: ByteArray, width: Int, height: Int, clockwise: Boolean
        ): BlazeFaceDetection? {
            if (!canScreen) return null
            val angle = cwFor(orientationFromTag(bgr)) + if (clockwise) 90 else 270
            return score(orientationForCw(angle % 360), sideScores)
        }

        private fun score(ori: ScreenOrientation, scores: Map<ScreenOrientation, Float> = blazeScores): BlazeFaceDetection {
            blazeCalls.add(ori)
            val score = scores[ori] ?: 0.05f
            val box = if (score >= 0.35f && blazeCenterX != null) makeFace(score, cx = blazeCenterX) else null
            return BlazeFaceDetection(score = score, detection = box)
        }

        override fun verifyFaceMesh(
            bgr: ByteArray,
            width: Int,
            height: Int,
            faceBox: FaceDetection
        ): MeshVerificationResult {
            val ori = orientationFromTag(bgr)
            meshCalls.add(ori)
            return if (ori == uprightOrientation) {
                MeshVerificationResult(
                    faceFlagLogit = 16f,
                    faceFlagProb = 0.96f,
                    anatomyOrderValid = true,
                    meshRollDeg = 0f,
                    anatomy = makeUprightAnatomy()
                )
            } else {
                MeshVerificationResult(
                    faceFlagLogit = -18f,
                    faceFlagProb = 0.03f,
                    anatomyOrderValid = false,
                    meshRollDeg = 180f,
                    anatomy = null
                )
            }
        }

        override fun close() {
            initialized = false
        }
    }

    @Test
    fun highConfidenceOri0AndCleanOppositeShortCircuitsAtTwoPasses() = runTest {
        val detector = FakeDetector(
            meanLuma = 120f,
            detectionsByOrientation = mapOf(
                ScreenOrientation.PORTRAIT to listOf(makeFace(score = 0.92f, rollDeg = 6f, boxWidth = 84f))
            )
        )
        val verifier = FakeVerifier(
            blazeScores = mapOf(
                ScreenOrientation.PORTRAIT to 0.88f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.06f
            )
        )
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed ->
                onClosed()
                makeFrame()
            },
            detector = detector,
            anatomyVerifier = verifier
        )

        val result = pipeline.execute(makeRequest())

        val matched = result.outcome as ProbeOutcome.FaceMatched
        assertEquals(ScreenOrientation.PORTRAIT, matched.orientation)
        assertEquals(2, result.totalPasses)
        assertEquals(
            listOf(ScreenOrientation.PORTRAIT, ScreenOrientation.REVERSE_PORTRAIT),
            detector.scannedOrientations
        )
        assertEquals(4, verifier.blazeCalls.size)
        assertEquals(ScreenOrientation.entries.toSet(), verifier.blazeCalls.toSet())
        assertTrue("FaceMesh must be skipped on opposite-pair fast-path", verifier.meshCalls.isEmpty())
        assertEquals(
            listOf(
                ScreenOrientation.PORTRAIT,
                ScreenOrientation.LANDSCAPE,
                ScreenOrientation.REVERSE_PORTRAIT,
                ScreenOrientation.REVERSE_LANDSCAPE
            ),
            result.orientationScores.map { it.orientation }
        )
        val skipped90 = result.orientationScores.first { it.orientation == ScreenOrientation.LANDSCAPE }
        val skipped270 = result.orientationScores.first { it.orientation == ScreenOrientation.REVERSE_LANDSCAPE }
        assertEquals(0f, skipped90.fusedScore, 0f)
        assertEquals(0f, skipped270.fusedScore, 0f)
        assertTrue(detector.emittedBgrs.all { bytes -> bytes.all { it == 0.toByte() } })
    }

    @Test
    fun strongerPerpendicularFaceUsesTheSameArbitrationWithAndWithoutPreview() = runTest {
        val portrait = ScreenOrientation.PORTRAIT
        for (side in listOf(ScreenOrientation.LANDSCAPE, ScreenOrientation.REVERSE_LANDSCAPE)) {
            for (debug in listOf(false, true)) {
                val detector = FakeDetector(detectionsByOrientation = mapOf(
                    portrait to listOf(makeFace(0.92f)), side to listOf(makeFace(0.98f))
                ))
                val verifier = FakeVerifier(
                    blazeScores = mapOf(portrait to 0.88f, side to 0.99f),
                    uprightOrientation = side
                )
                val result = OrientationProbePipeline.createForTest(
                    captureFrame = { _, closed -> closed(); makeFrame() },
                    detector = detector, anatomyVerifier = verifier
                ).execute(makeRequest(includeDebugImage = debug))
                assertEquals(side, (result.outcome as ProbeOutcome.FaceMatched).orientation)
                assertEquals(4, result.totalPasses)
                assertTrue(verifier.blazeCalls.size in 4..6)
                assertEquals(ScreenOrientation.entries.toSet(), verifier.blazeCalls.toSet())
                assertTrue(side in verifier.meshCalls)
                assertTrue(detector.emittedBgrs.all { bytes -> bytes.all { it == 0.toByte() } })
            }
        }
    }

    @Test
    fun secondSideConflictRechecksSideBlazeAndPreservesFullArbitration() = runTest {
        for (first in ScreenOrientation.entries) {
            val cw = orientationForCw((cwFor(first) + 90) % 360)
            val ccw = cw.opposite()
            for (changed in listOf(null, cw, ccw)) {
                val detector = FakeDetector(
                    changedPixelIn = changed,
                    detectionsByOrientation = mapOf(first to listOf(makeFace()), ccw to listOf(makeFace(0.98f)))
                )
                val scores = mapOf(first to 0.88f, cw to 0.06f, ccw to 0.99f)
                val sideScores = when (changed) {
                    cw -> scores + (cw to 0.18f)
                    ccw -> scores + (ccw to 0.30f)
                    else -> scores
                }
                val verifier = FakeVerifier(
                    blazeScores = scores, uprightOrientation = ccw,
                    sideScores = sideScores
                )
                val pipeline = OrientationProbePipeline.createForTest(
                    captureFrame = { _, closed -> closed(); makeFrame() },
                    detector = detector, anatomyVerifier = verifier
                )
                val request = makeRequest(proposed = first, allowReversePortrait = true)
                val actual = pipeline.execute(request)
                assertEquals(4, actual.totalPasses)
                // Semantic upside-down portrait (REVERSE_PORTRAIT on portrait-natural display)
                // never enters the 2-pass shortcut and always runs exhaustive 4-way FaceMesh directly.
                val shortcutEligible = first != ScreenOrientation.REVERSE_PORTRAIT
                assertEquals(if (shortcutEligible) 6 else 4, verifier.blazeCalls.size)
                for (orientation in ScreenOrientation.entries) {
                    val expectedCalls = if (shortcutEligible && (orientation == cw || orientation == ccw)) 2 else 1
                    assertEquals(expectedCalls, verifier.blazeCalls.count { it == orientation })
                }
                val reference = pipeline.execute(request.copy(includeDebugImage = true))
                assertEquals(ccw, (actual.outcome as ProbeOutcome.FaceMatched).orientation)
                assertEquals(reference.outcome, actual.outcome)
                assertEquals(reference.orientationScores, actual.orientationScores)
                assertTrue(detector.emittedBgrs.all { bytes -> bytes.all { it == 0.toByte() } })
                reference.debugRgbaBytes?.fill(0)
            }
        }
    }

    @Test
    fun invalidSideScreenIsRecomputedEvenWhenPixelsMatch() = runTest {
        val first = ScreenOrientation.PORTRAIT
        val side = ScreenOrientation.LANDSCAPE
        val verifier = FakeVerifier(
            blazeScores = mapOf(first to 0.88f, side to 0.99f), uprightOrientation = side,
            sideScores = mapOf(side to Float.NaN)
        )
        val result = OrientationProbePipeline.createForTest(
            captureFrame = { _, closed -> closed(); makeFrame() },
            detector = FakeDetector(detectionsByOrientation = mapOf(
                first to listOf(makeFace()), side to listOf(makeFace(0.98f))
            )),
            anatomyVerifier = verifier
        ).execute(makeRequest())
        assertEquals(2, verifier.blazeCalls.count { it == side })
        assertEquals(side, (result.outcome as ProbeOutcome.FaceMatched).orientation)
        assertTrue(side in verifier.meshCalls)
    }

    @Test
    fun invalidOppositeScoreCannotAuthorizeRotation() = runTest {
        for (invalid in listOf(Float.NaN, Float.POSITIVE_INFINITY, -0.1f, 1.1f)) {
            val detector = FakeDetector(detectionsByOrientation = mapOf(ScreenOrientation.PORTRAIT to listOf(makeFace())))
            val result = OrientationProbePipeline.createForTest(
                captureFrame = { _, closed -> closed(); makeFrame() },
                detector = detector, anatomyVerifier = FakeVerifier(blazeScores = mapOf(
                    ScreenOrientation.PORTRAIT to 0.88f, ScreenOrientation.REVERSE_PORTRAIT to invalid
                ))
            ).execute(makeRequest())
            assertTrue(result.outcome is ProbeOutcome.Failed)
            assertTrue(result.orientationScores.isEmpty())
            assertTrue(detector.emittedBgrs.all { bytes -> bytes.all { it == 0.toByte() } })
        }
    }

    @Test
    fun laterWinnerCannotSkipMeshOnUnmeasuredPerpendicularCompetition() = runTest {
        val side = ScreenOrientation.LANDSCAPE
        val verifier = FakeVerifier(
            blazeScores = mapOf(side to 0.90f, ScreenOrientation.PORTRAIT to 0.31f),
            uprightOrientation = side
        )
        val result = OrientationProbePipeline.createForTest(
            captureFrame = { _, closed -> closed(); makeFrame() },
            detector = FakeDetector(detectionsByOrientation = mapOf(side to listOf(makeFace()))),
            anatomyVerifier = verifier
        ).execute(makeRequest())
        assertEquals(4, result.totalPasses)
        assertEquals(4, verifier.blazeCalls.size)
        assertTrue(side in verifier.meshCalls)
    }

    @Test
    fun multipleFacesDisagreeingBoxesAndUnavailableSideScoresRequireVerification() = runTest {
        val portrait = ScreenOrientation.PORTRAIT
        val scores = mapOf(portrait to 0.90f)
        for ((faces, verifier) in listOf(
            listOf(makeFace(), makeFace(cx = 32f)) to FakeVerifier(blazeScores = scores),
            listOf(makeFace()) to FakeVerifier(blazeScores = scores, blazeCenterX = 36f),
            listOf(makeFace()) to FakeVerifier(blazeScores = scores, blazeCenterX = null),
            listOf(makeFace()) to FakeVerifier(blazeScores = scores, canScreen = false),
            listOf(makeFace()) to FakeVerifier(blazeScores = scores + (ScreenOrientation.LANDSCAPE to Float.NaN))
        )) {
            val result = OrientationProbePipeline.createForTest(
                captureFrame = { _, closed -> closed(); makeFrame() },
                detector = FakeDetector(detectionsByOrientation = mapOf(portrait to faces)),
                anatomyVerifier = verifier
            ).execute(makeRequest())
            assertEquals(4, result.totalPasses)
            assertTrue(portrait in verifier.meshCalls)
        }
    }

    @Test
    fun borderlineRollFallsBackToFullFourWayScanAndFaceMesh() = runTest {
        val detector = FakeDetector(
            meanLuma = 120f,
            detectionsByOrientation = mapOf(
                ScreenOrientation.PORTRAIT to listOf(makeFace(score = 0.92f, rollDeg = 22f))
            )
        )
        val verifier = FakeVerifier(
            blazeScores = mapOf(
                ScreenOrientation.PORTRAIT to 0.88f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.05f
            )
        )
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = detector,
            anatomyVerifier = verifier
        )

        val result = pipeline.execute(makeRequest())

        assertTrue(result.outcome is ProbeOutcome.FaceMatched)
        assertEquals(4, result.totalPasses)
        assertEquals(4, detector.scannedOrientations.toSet().size)
        // Full 4-way fallback always screens all 4 orientations with BlazeFace (no orthogonal blind spot)
        // while never duplicating work across already-checked orientations.
        assertEquals(4, verifier.blazeCalls.size)
        assertEquals(ScreenOrientation.entries.toSet(), verifier.blazeCalls.toSet())
        assertEquals(
            setOf(ScreenOrientation.PORTRAIT, ScreenOrientation.REVERSE_PORTRAIT),
            verifier.meshCalls.toSet()
        )
    }

    @Test
    fun lowerYunetScoreFallsBackToFullFourWayScanAndFaceMesh() = runTest {
        val detector = FakeDetector(
            meanLuma = 120f,
            detectionsByOrientation = mapOf(
                ScreenOrientation.PORTRAIT to listOf(makeFace(score = 0.80f, rollDeg = 4f))
            )
        )
        val verifier = FakeVerifier(
            blazeScores = mapOf(
                ScreenOrientation.PORTRAIT to 0.88f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.05f
            )
        )
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = detector,
            anatomyVerifier = verifier
        )

        val result = pipeline.execute(makeRequest())

        assertTrue(result.outcome is ProbeOutcome.FaceMatched)
        assertEquals(4, result.totalPasses)
        assertEquals(4, detector.scannedOrientations.toSet().size)
        assertEquals(4, verifier.blazeCalls.size)
        assertEquals(ScreenOrientation.entries.toSet(), verifier.blazeCalls.toSet())
        assertEquals(2, verifier.meshCalls.size)
    }

    @Test
    fun lowerBlazeFaceFallsBackWithoutDuplicatingOppositePairWork() = runTest {
        val detector = FakeDetector(
            meanLuma = 120f,
            detectionsByOrientation = mapOf(
                ScreenOrientation.PORTRAIT to listOf(makeFace(score = 0.92f, rollDeg = 4f))
            )
        )
        val verifier = FakeVerifier(
            blazeScores = mapOf(
                ScreenOrientation.PORTRAIT to 0.72f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.05f
            )
        )
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = detector,
            anatomyVerifier = verifier
        )

        val result = pipeline.execute(makeRequest())

        assertTrue(result.outcome is ProbeOutcome.FaceMatched)
        assertEquals(4, result.totalPasses)
        assertEquals(4, detector.scannedOrientations.size)
        assertEquals(4, detector.scannedOrientations.toSet().size)
        // BlazeFace runs once on ori0 and opp0 during fast-path check and fills only the remaining 2
        // orthogonal orientations during full 4-way scan — strictly 4 unique calls, zero duplicates.
        assertEquals(4, verifier.blazeCalls.size)
        assertEquals(ScreenOrientation.entries.toSet(), verifier.blazeCalls.toSet())
        assertEquals(2, verifier.meshCalls.size)
    }

    @Test
    fun oppositeBlazeFaceAtOrAboveThresholdFallsBackToFullScanAndFaceMesh() = runTest {
        val detector = FakeDetector(
            meanLuma = 120f,
            detectionsByOrientation = mapOf(
                ScreenOrientation.PORTRAIT to listOf(makeFace(score = 0.92f, rollDeg = 4f))
            )
        )
        val verifier = FakeVerifier(
            blazeScores = mapOf(
                ScreenOrientation.PORTRAIT to 0.88f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.30f
            )
        )
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = detector,
            anatomyVerifier = verifier
        )

        val result = pipeline.execute(makeRequest())

        assertTrue(result.outcome is ProbeOutcome.FaceMatched)
        assertEquals(4, result.totalPasses)
        assertEquals(4, detector.scannedOrientations.size)
        assertEquals(4, verifier.blazeCalls.size)
        assertEquals(ScreenOrientation.entries.toSet(), verifier.blazeCalls.toSet())
        assertEquals(2, verifier.meshCalls.size)
    }

    @Test
    fun includeDebugImageAlwaysRunsAllFourOrientationsAndFaceMesh() = runTest {
        val detector = FakeDetector(
            meanLuma = 120f,
            detectionsByOrientation = mapOf(
                ScreenOrientation.PORTRAIT to listOf(makeFace(score = 0.94f, rollDeg = 2f))
            )
        )
        val verifier = FakeVerifier(
            blazeScores = mapOf(
                ScreenOrientation.PORTRAIT to 0.90f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.04f
            )
        )
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = detector,
            anatomyVerifier = verifier
        )

        val result = pipeline.execute(makeRequest(includeDebugImage = true))

        assertTrue(result.outcome is ProbeOutcome.FaceMatched)
        assertEquals(4, result.totalPasses)
        assertEquals(4, verifier.blazeCalls.size)
        assertEquals(2, verifier.meshCalls.size)
        assertNotNull(result.debugRgbaBytes)
    }

    @Test
    fun darkFrameNeverShortCircuitsAndRunsFullFourWayWithFaceMesh() = runTest {
        val detector = FakeDetector(
            meanLuma = 32f,
            detectionsByOrientation = mapOf(
                ScreenOrientation.PORTRAIT to listOf(makeFace(score = 0.92f, rollDeg = 3f))
            )
        )
        val verifier = FakeVerifier(
            blazeScores = mapOf(
                ScreenOrientation.PORTRAIT to 0.88f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.04f
            )
        )
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = detector,
            anatomyVerifier = verifier
        )

        val result = pipeline.execute(makeRequest())

        assertTrue(result.outcome is ProbeOutcome.FaceMatched)
        assertEquals(4, result.totalPasses)
        assertEquals(4, detector.scannedOrientations.toSet().size)
        assertEquals(2, verifier.meshCalls.size)
    }

    @Test
    fun coldModelInitOverlapsConcurrentlyWithCameraCapture() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val detInitDelayMs = 120L
        val verInitDelayMs = 150L
        val captureDelayMs = 100L

        val detector = FakeDetector(
            initiallyInitialized = false,
            initDelayMs = detInitDelayMs,
            meanLuma = 120f,
            detectionsByOrientation = mapOf(
                ScreenOrientation.PORTRAIT to listOf(makeFace(score = 0.92f, rollDeg = 3f))
            )
        )
        val verifier = FakeVerifier(
            initiallyInitialized = false,
            initDelayMs = verInitDelayMs,
            blazeScores = mapOf(
                ScreenOrientation.PORTRAIT to 0.89f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.04f
            )
        )
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed ->
                delay(captureDelayMs)
                onClosed()
                makeFrame()
            },
            detector = detector,
            anatomyVerifier = verifier,
            ioDispatcher = dispatcher,
            inferDispatcher = dispatcher,
            elapsedRealtimeMs = { testScheduler.currentTime }
        )

        val startMs = currentTime
        val result = pipeline.execute(makeRequest())
        val totalTimeMs = currentTime - startMs

        assertTrue(result.outcome is ProbeOutcome.FaceMatched)
        assertEquals(2, result.totalPasses)
        assertEquals(maxOf(detInitDelayMs, verInitDelayMs, captureDelayMs), totalTimeMs)
        assertTrue(
            "Expected overlapped totalTime ($totalTimeMs) < initDelay + captureDelay",
            totalTimeMs < detInitDelayMs + captureDelayMs && totalTimeMs < verInitDelayMs + captureDelayMs
        )
    }

    @Test
    fun selfCaptureEndedMarksExactlyOnceOnSuccessFailureAndCancellation() = runTest {
        val started = AtomicInteger(0)
        val ended = AtomicInteger(0)
        val detector = FakeDetector(
            detectionsByOrientation = mapOf(
                ScreenOrientation.PORTRAIT to listOf(makeFace(score = 0.92f, rollDeg = 3f))
            )
        )
        val verifier = FakeVerifier(
            blazeScores = mapOf(ScreenOrientation.PORTRAIT to 0.90f)
        )

        // 1. Success path: onCameraClosed fires asynchronously (or on close) exactly once.
        var deferredClose: (() -> Unit)? = null
        val successPipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed ->
                deferredClose = onClosed
                makeFrame()
            },
            detector = detector,
            anatomyVerifier = verifier,
            markSelfCaptureStarted = { started.incrementAndGet() },
            markSelfCaptureEnded = { ended.incrementAndGet() }
        )
        val ok = successPipeline.execute(makeRequest())
        assertTrue(ok.outcome is ProbeOutcome.FaceMatched)
        assertEquals(1, started.get())
        assertEquals(0, ended.get()) // Still waiting for async CameraDevice.close()!
        deferredClose!!.invoke()
        deferredClose!!.invoke() // Idempotent guard
        assertEquals(1, ended.get())

        // 2. Capture error path: finally marks ended once even if capture throws before onClosed.
        val failPipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, _ -> throw IllegalStateException("camera busy") },
            detector = detector,
            anatomyVerifier = verifier,
            markSelfCaptureStarted = { started.incrementAndGet() },
            markSelfCaptureEnded = { ended.incrementAndGet() }
        )
        val failed = failPipeline.execute(makeRequest())
        assertTrue(failed.outcome is ProbeOutcome.Failed)
        assertEquals(2, started.get())
        assertEquals(2, ended.get())

        // 3. Cancellation path: finally marks ended once and propagates CancellationException.
        val cancelPipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, _ -> throw CancellationException("screen off") },
            detector = detector,
            anatomyVerifier = verifier,
            markSelfCaptureStarted = { started.incrementAndGet() },
            markSelfCaptureEnded = { ended.incrementAndGet() }
        )
        val cancelErr = runCatching { cancelPipeline.execute(makeRequest()) }.exceptionOrNull()
        assertTrue(cancelErr is CancellationException)
        assertEquals(3, started.get())
        assertEquals(3, ended.get())
    }

    @Test
    fun shortCircuitPredicateGuardsFaceSizeDisallowed180AndRollVerdict() {
        val goodFace = makeFace(score = 0.90f, rollDeg = 5f, boxWidth = 60f)
        val tinyFace = makeFace(score = 0.90f, rollDeg = 5f, boxWidth = 24f) // 24 / 256 = 9.4% < 14%
        val goodRoll = FaceRollEvaluation(RollVerdict.CONFIRMED_UPRIGHT, 5f)
        val deadzoneRoll = FaceRollEvaluation(RollVerdict.DEADZONE, 15f)

        assertTrue(
            canShortCircuitOppositePair(
                orientation = ScreenOrientation.PORTRAIT,
                primaryFace = goodFace,
                rollEval = goodRoll,
                imageWidth = 256,
                blazeScore = 0.80f,
                oppositeFace = null,
                oppositeBlazeScore = 0.10f,
                isDarkFrame = false,
                allowReversePortrait = false
            )
        )
        assertFalse(
            canShortCircuitOppositePair(
                orientation = ScreenOrientation.PORTRAIT,
                primaryFace = tinyFace,
                rollEval = goodRoll,
                imageWidth = 256,
                blazeScore = 0.80f,
                oppositeFace = null,
                oppositeBlazeScore = 0.10f,
                isDarkFrame = false,
                allowReversePortrait = false
            )
        )
        assertFalse(
            canShortCircuitOppositePair(
                orientation = ScreenOrientation.PORTRAIT,
                primaryFace = goodFace,
                rollEval = deadzoneRoll,
                imageWidth = 256,
                blazeScore = 0.80f,
                oppositeFace = null,
                oppositeBlazeScore = 0.10f,
                isDarkFrame = false,
                allowReversePortrait = false
            )
        )
        assertFalse(
            canShortCircuitOppositePair(
                orientation = ScreenOrientation.REVERSE_PORTRAIT,
                primaryFace = goodFace,
                rollEval = goodRoll,
                imageWidth = 256,
                blazeScore = 0.80f,
                oppositeFace = null,
                oppositeBlazeScore = 0.10f,
                isDarkFrame = false,
                allowReversePortrait = false
            )
        )
        // Semantic upside-down portrait NEVER skips 478-pt FaceMesh even when allowReversePortrait=true.
        assertFalse(
            canShortCircuitOppositePair(
                orientation = ScreenOrientation.REVERSE_PORTRAIT,
                primaryFace = goodFace,
                rollEval = goodRoll,
                imageWidth = 256,
                blazeScore = 0.80f,
                oppositeFace = null,
                oppositeBlazeScore = 0.10f,
                isDarkFrame = false,
                allowReversePortrait = true
            )
        )
        // On a landscape-natural display, ROTATION_180 is normal reverse-landscape (NOT upside-down portrait),
        // so it still qualifies for the fast-path when matching gravity and not close-up!
        assertTrue(
            canShortCircuitOppositePair(
                orientation = ScreenOrientation.REVERSE_PORTRAIT,
                primaryFace = goodFace,
                rollEval = goodRoll,
                imageWidth = 256,
                blazeScore = 0.80f,
                oppositeFace = null,
                oppositeBlazeScore = 0.10f,
                isDarkFrame = false,
                allowReversePortrait = false,
                isNaturalLandscape = true,
                proposedGravity = ScreenOrientation.REVERSE_PORTRAIT
            )
        )
        // Close-up faces (> 44% frame width) or gravity disagreement always require full FaceMesh.
        assertFalse(
            canShortCircuitOppositePair(
                orientation = ScreenOrientation.PORTRAIT,
                primaryFace = goodFace.copy(width = 120f),
                rollEval = goodRoll,
                imageWidth = 256,
                blazeScore = 0.85f,
                oppositeFace = null,
                oppositeBlazeScore = 0.10f,
                isDarkFrame = false,
                allowReversePortrait = false
            )
        )
        assertFalse(
            canShortCircuitOppositePair(
                orientation = ScreenOrientation.LANDSCAPE,
                primaryFace = goodFace,
                rollEval = goodRoll,
                imageWidth = 256,
                blazeScore = 0.85f,
                oppositeFace = null,
                oppositeBlazeScore = 0.10f,
                isDarkFrame = false,
                allowReversePortrait = false,
                proposedGravity = ScreenOrientation.PORTRAIT
            )
        )
    }

    @Test
    fun adaptiveDefaultInferenceThreadsScalesWithinSafeBounds() {
        assertEquals(2, defaultInferenceThreads(availableProcessors = 1))
        assertEquals(2, defaultInferenceThreads(availableProcessors = 2))
        assertEquals(2, defaultInferenceThreads(availableProcessors = 4))
        assertEquals(3, defaultInferenceThreads(availableProcessors = 6))
        assertEquals(4, defaultInferenceThreads(availableProcessors = 8))
        assertEquals(4, defaultInferenceThreads(availableProcessors = 12))
    }

    @Test
    fun unanimousFastPathRunsFaceMeshWhenCompetingPerpendicularFaceExists() = runTest {
        // ori0 = PORTRAIT has no face, so opposite-pair shortcut misses and scans all 4 orientations;
        // LANDSCAPE has a strong face AND PORTRAIT/REVERSE_PORTRAIT or LANDSCAPE/REVERSE_LANDSCAPE
        // has a competing perpendicular detection -> unanimousFastPath must NOT skip FaceMesh!
        val detector = FakeDetector(
            meanLuma = 120f,
            detectionsByOrientation = mapOf(
                ScreenOrientation.LANDSCAPE to listOf(makeFace(score = 0.92f, rollDeg = 4f)),
                ScreenOrientation.REVERSE_PORTRAIT to listOf(makeFace(score = 0.80f, rollDeg = 8f))
            )
        )
        val verifier = FakeVerifier(
            blazeScores = mapOf(
                ScreenOrientation.LANDSCAPE to 0.90f,
                ScreenOrientation.REVERSE_LANDSCAPE to 0.05f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.70f,
                ScreenOrientation.PORTRAIT to 0.05f
            ),
            uprightOrientation = ScreenOrientation.LANDSCAPE
        )
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = detector,
            anatomyVerifier = verifier
        )

        val result = pipeline.execute(makeRequest(proposed = ScreenOrientation.PORTRAIT))

        assertTrue(result.outcome is ProbeOutcome.FaceMatched)
        assertEquals(4, result.totalPasses)
        assertTrue(
            "Competing perpendicular detection must run FaceMesh instead of unanimousFastPath",
            verifier.meshCalls.isNotEmpty()
        )
    }

    @Test
    fun releaseIdleEnginesIfInactiveSkipsWhileProbeIsActiveAndClosesWhenIdle() = runTest {
        val captureStarted = CompletableDeferred<Unit>()
        val allowCaptureFinish = CompletableDeferred<Unit>()
        val detector = FakeDetector(
            meanLuma = 120f,
            detectionsByOrientation = mapOf(
                ScreenOrientation.PORTRAIT to listOf(makeFace(score = 0.92f, rollDeg = 2f))
            )
        )
        val verifier = FakeVerifier(
            blazeScores = mapOf(
                ScreenOrientation.PORTRAIT to 0.90f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.05f
            )
        )
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed ->
                captureStarted.complete(Unit)
                allowCaptureFinish.await()
                onClosed()
                makeFrame()
            },
            detector = detector,
            anatomyVerifier = verifier
        )

        val probeJob = launch { pipeline.execute(makeRequest()) }
        captureStarted.await()

        // Release attempt while probe is active must NOT close initialized engines!
        pipeline.releaseIdleEnginesIfInactive(shouldSkip = { false })
        assertTrue("Detector must remain initialized while probe is active", detector.isInitialized())

        allowCaptureFinish.complete(Unit)
        probeJob.join()

        // Once idle, release cleanly closes both engines.
        pipeline.releaseIdleEnginesIfInactive(shouldSkip = { false })
        assertFalse("Detector must close once idle", detector.isInitialized())
        assertFalse("Verifier must close once idle", verifier.isInitialized())
    }

    @Test
    fun pass3RunsNeutralBorderBeforeMirrorSides_andRejectsUngroundedMirroredDetections() = runTest {
        val observedModes = mutableListOf<Pair<CanvasExpandMode, Int>>()
        // Case 1: Vertical crop recovered by Pass 3A (NEUTRAL_BORDER at 224px) -> Pass 3B (MIRROR_SIDES) never runs!
        val neutralOnlyDetector = object : FaceOrientationDetector {
            override val engineName = "neutral-first"
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun close() = Unit
            override fun detectFromYuv(
                frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
                scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
                returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
            ): DetectorFrameResult {
                observedModes += canvasExpandMode to maxLongEdge
                val dets = if (canvasExpandMode == CanvasExpandMode.NEUTRAL_BORDER && cwRotateDeg == 270) {
                    listOf(makeFace(score = 0.78f, rollDeg = 0f))
                } else {
                    emptyList()
                }
                return DetectorFrameResult(dets, 256, 192, meanLuma = 120f)
            }
        }
        val resNeutral = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = neutralOnlyDetector
        ).execute(makeRequest())
        assertTrue(resNeutral.outcome is ProbeOutcome.FaceMatched)
        assertTrue(resNeutral.usedPartialFaceExpansion)
        assertTrue(observedModes.any { it == (CanvasExpandMode.NEUTRAL_BORDER to 224) })
        assertFalse(observedModes.any { it.first == CanvasExpandMode.MIRROR_SIDES })

        // Case 2: Pass 3A misses; Pass 3B returns an ungrounded hallucination in the left mirrored margin -> rejected!
        val mirrorModes = mutableListOf<Pair<CanvasExpandMode, Int>>()
        val hallucinatedBorderFace = FaceDetection(
            x = 4f, y = 55f, width = 70f, height = 90f, score = 0.65f,
            rightEye = Point2D(20f, 84f),
            leftEye = Point2D(52f, 84f),
            nose = Point2D(36f, 102f),
            rightMouth = Point2D(24f, 122f),
            leftMouth = Point2D(48f, 122f)
        )
        val mirrorRejectDetector = object : FaceOrientationDetector {
            override val engineName = "mirror-guard"
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun close() = Unit
            override fun detectFromYuv(
                frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
                scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
                returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
            ): DetectorFrameResult {
                mirrorModes += canvasExpandMode to maxLongEdge
                val dets = if (canvasExpandMode == CanvasExpandMode.MIRROR_SIDES && cwRotateDeg == 0) {
                    listOf(hallucinatedBorderFace)
                } else {
                    emptyList()
                }
                return DetectorFrameResult(dets, 308, 210, meanLuma = 120f)
            }
        }
        val resRejected = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = mirrorRejectDetector
        ).execute(makeRequest())
        assertTrue("Mirrored border artifact must be rejected, got ${resRejected.outcome}",
            resRejected.outcome is ProbeOutcome.NoFaceFound)
        assertTrue(mirrorModes.any { it == (CanvasExpandMode.MIRROR_SIDES to 176) })
    }

    @Test
    fun noFaceFoundDebugPreview_usesCurrentOrientationAndCarriesCamera2Telemetry() = runTest {
        val detector = FakeDetector(meanLuma = 120f, detectionsByOrientation = emptyMap())
        val verifier = FakeVerifier(
            // Noise BlazeFace score is higher at REVERSE_PORTRAIT (180°) than PORTRAIT (0°),
            // yet NoFaceFound debug preview MUST stay anchored to request.currentOrientation (PORTRAIT)!
            blazeScores = mapOf(
                ScreenOrientation.PORTRAIT to 0.05f,
                ScreenOrientation.LANDSCAPE to 0.08f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.34f,
                ScreenOrientation.REVERSE_LANDSCAPE to 0.12f
            )
        )
        val rawFrame = makeFrame().copy(
            sensorOrientationDeg = 270,
            rawSensorOrientationDeg = 0,
            activePhysicalCameraId = "4",
            halRotateAndCropMode = dev.rotateyes.camera.HAL_ROTATE_AND_CROP_90
        )
        val result = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); rawFrame },
            detector = detector,
            anatomyVerifier = verifier
        ).execute(makeRequest(current = ScreenOrientation.PORTRAIT, includeDebugImage = true))

        assertTrue(result.outcome is ProbeOutcome.NoFaceFound)
        assertEquals(ScreenOrientation.PORTRAIT, result.debugOrientation)
        assertEquals(270, result.debugCwRotateDeg)
        assertEquals(270, result.sensorOrientationDeg)
        assertEquals(0, result.rawSensorOrientationDeg)
        assertEquals("4", result.activePhysicalCameraId)
        assertEquals(dev.rotateyes.camera.HAL_ROTATE_AND_CROP_90, result.halRotateAndCropMode)
        assertEquals(rawFrame.width, result.captureWidth)
        assertEquals(rawFrame.height, result.captureHeight)
    }

    @Test
    fun liteRtEvaluateMeshAnatomyValid_toleratesVerticalCropsAndRejectsGarbledOrSwappedEyes() {
        val box = FaceDetection(
            x = 60f, y = 40f, width = 100f, height = 120f, score = 0.85f,
            rightEye = Point2D(85f, 80f), leftEye = Point2D(135f, 80f),
            nose = Point2D(110f, 105f), rightMouth = Point2D(92f, 130f), leftMouth = Point2D(128f, 130f)
        )
        val upright = AnatomyLandmarks(
            forehead = Point2D(110f, 48f),
            rightEyeOuter = Point2D(82f, 80f),
            leftEyeOuter = Point2D(138f, 80f),
            noseTip = Point2D(110f, 108f),
            upperLip = Point2D(110f, 128f),
            lowerLip = Point2D(110f, 136f),
            chin = Point2D(110f, 158f),
            rightEar = Point2D(62f, 95f),
            leftEar = Point2D(158f, 95f)
        )
        assertTrue(dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(box, upright))
        // Missing forehead (forehead collapsed onto eyes) still passes via eyes < nose < lips < chin
        assertTrue(
            dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(
                box, upright.copy(forehead = Point2D(110f, 82f))
            )
        )
        // Missing chin (chin collapsed onto lips) still passes via forehead < eyes < nose < lips
        assertTrue(
            dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(
                box, upright.copy(chin = Point2D(110f, 130f))
            )
        )
        // Swapped left/right eyes (inverted horizontal polarity) MUST be rejected
        assertFalse(
            dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(
                box, upright.copy(rightEyeOuter = Point2D(138f, 80f), leftEyeOuter = Point2D(82f, 80f))
            )
        )
        // Collapsed eyes (eye span < 14% of box) MUST be rejected
        assertFalse(
            dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(
                box, upright.copy(rightEyeOuter = Point2D(108f, 80f), leftEyeOuter = Point2D(112f, 80f))
            )
        )
        // Nose above eyes MUST be rejected
        assertFalse(
            dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(
                box, upright.copy(noseTip = Point2D(110f, 70f))
            )
        )
        // Landmarks drifted far outside faceBox envelope MUST be rejected
        assertFalse(
            dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(
                box, upright.copy(noseTip = Point2D(250f, 108f))
            )
        )
        // Negative FaceMesh faceFlagLogit (canonical-prior hallucination like -10.8) MUST be rejected
        assertFalse(
            dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(
                box, upright, faceFlagLogit = -10.8f
            )
        )
        assertFalse(
            dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(
                box, upright, faceFlagLogit = 0f
            )
        )
        // 26px FaceMesh-vs-YuNet spatial mismatch on a 72px box (> 32% box size) MUST be rejected
        val shiftedAnatomy = AnatomyLandmarks(
            forehead = Point2D(138f, 48f),
            rightEyeOuter = Point2D(110f, 80f),
            leftEyeOuter = Point2D(166f, 80f),
            noseTip = Point2D(138f, 108f),
            upperLip = Point2D(138f, 128f),
            lowerLip = Point2D(138f, 136f),
            chin = Point2D(138f, 158f),
            rightEar = Point2D(90f, 95f),
            leftEar = Point2D(186f, 95f)
        )
        val tightBox = box.copy(x = 74f, y = 44f, width = 72f, height = 72f)
        assertFalse(
            dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(
                tightBox, shiftedAnatomy, faceFlagLogit = 10f
            )
        )
        // Synthetic fallback crop box (score == 0f) with positive faceFlagLogit still passes
        assertTrue(
            dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(
                box.copy(score = 0f), upright, faceFlagLogit = 8f
            )
        )
    }

    @Test
    fun v093_productionFullScan_recoversOrthogonalBlazeFaceWhenYunetOnlyFiresOnWrongOrientation() = runTest {
        // Production includeDebugImage = false:
        // YuNet ONLY detects a weak/tilted face on PORTRAIT (0°) and misses LANDSCAPE (90°),
        // while BlazeFace + FaceMesh strongly detect the true upright face on LANDSCAPE (90°).
        // Must evaluate BlazeFace on all 4 orientations and recover LANDSCAPE cleanly!
        val detector = FakeDetector(
            meanLuma = 120f,
            detectionsByOrientation = mapOf(
                ScreenOrientation.PORTRAIT to listOf(makeFace(score = 0.72f, rollDeg = 32f))
            )
        )
        val verifier = FakeVerifier(
            blazeScores = mapOf(
                ScreenOrientation.PORTRAIT to 0.45f,
                ScreenOrientation.LANDSCAPE to 0.92f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.05f,
                ScreenOrientation.REVERSE_LANDSCAPE to 0.05f
            ),
            uprightOrientation = ScreenOrientation.LANDSCAPE
        )
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = detector,
            anatomyVerifier = verifier
        )

        val result = pipeline.execute(makeRequest(includeDebugImage = false))

        assertTrue("Expected FaceMatched(LANDSCAPE) in production mode, got ${result.outcome}", result.outcome is ProbeOutcome.FaceMatched)
        assertEquals(ScreenOrientation.LANDSCAPE, (result.outcome as ProbeOutcome.FaceMatched).orientation)
        assertEquals(ScreenOrientation.entries.toSet(), verifier.blazeCalls.toSet())
    }

    @Test
    fun v093_rejectedYunetHallucination_isNotBlindlyResurrectedByWeakBlazeOverTrueFace() = runTest {
        // YuNet detects an invalid/out-of-frame zigzag hallucination at PORTRAIT (0°), while
        // REVERSE_PORTRAIT (180°) has the true upright face. Even if BlazeFace fires mildly at 0°,
        // the rejected YuNet orientation must not override the genuine 180° face!
        val badYunetAt0 = FaceDetection(
            x = 95f, y = -8f, width = 72f, height = 74f, score = 0.88f,
            rightEye = Point2D(125.0f, -3.5f),
            leftEye = Point2D(156.1f, 5.2f),
            nose = Point2D(109.9f, 19.1f),
            rightMouth = Point2D(111.5f, 45.1f),
            leftMouth = Point2D(139.0f, 54.3f)
        )
        val detector = FakeDetector(
            meanLuma = 120f,
            detectionsByOrientation = mapOf(
                ScreenOrientation.PORTRAIT to listOf(badYunetAt0),
                ScreenOrientation.REVERSE_PORTRAIT to listOf(makeFace(score = 0.90f, rollDeg = 4f))
            )
        )
        val verifier = FakeVerifier(
            blazeScores = mapOf(
                ScreenOrientation.PORTRAIT to 0.65f,
                ScreenOrientation.LANDSCAPE to 0.10f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.90f,
                ScreenOrientation.REVERSE_LANDSCAPE to 0.10f
            ),
            uprightOrientation = ScreenOrientation.REVERSE_PORTRAIT
        )
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = detector,
            anatomyVerifier = verifier
        )

        val result = pipeline.execute(
            makeRequest(
                current = ScreenOrientation.PORTRAIT,
                proposed = ScreenOrientation.PORTRAIT,
                allowReversePortrait = true
            )
        )

        assertTrue("Expected FaceMatched(REVERSE_PORTRAIT), got ${result.outcome}", result.outcome is ProbeOutcome.FaceMatched)
        assertEquals(ScreenOrientation.REVERSE_PORTRAIT, (result.outcome as ProbeOutcome.FaceMatched).orientation)
    }

    @Test
    fun v094_liteRtEvaluateMeshAnatomyValid_rejectsNearZeroNoiseLogitAndAcceptsAboveThreshold() {
        val box = FaceDetection(
            x = 60f, y = 40f, width = 100f, height = 120f, score = 0.85f,
            rightEye = Point2D(85f, 80f), leftEye = Point2D(135f, 80f),
            nose = Point2D(110f, 105f), rightMouth = Point2D(92f, 130f), leftMouth = Point2D(128f, 130f)
        )
        val upright = AnatomyLandmarks(
            forehead = Point2D(110f, 48f),
            rightEyeOuter = Point2D(82f, 80f),
            leftEyeOuter = Point2D(138f, 80f),
            noseTip = Point2D(110f, 108f),
            upperLip = Point2D(110f, 128f),
            lowerLip = Point2D(110f, 136f),
            chin = Point2D(110f, 158f),
            rightEar = Point2D(62f, 95f),
            leftEar = Point2D(158f, 95f)
        )
        // Near-zero and borderline noise logits (+0.1, +1.5, +3.19) must NOT be marked valid!
        assertFalse(dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(box, upright, faceFlagLogit = 0.1f))
        assertFalse(dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(box, upright, faceFlagLogit = 2.5f))
        assertFalse(dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(box, upright, faceFlagLogit = 3.19f))
        // Genuine positive confirmation (>= 3.2f) passes cleanly.
        assertTrue(dev.rotateyes.vision.impl.LiteRtAnatomyVerifier.evaluateMeshAnatomyValid(box, upright, faceFlagLogit = 3.2f))
    }

    @Test
    fun v094_rejectedGeometryBlazeOnlyOppositeNoise_isZeroedBeforeAnti180MarginCalculation() = runTest {
        // Real dark close-up face at PORTRAIT (0°); REVERSE_PORTRAIT (180°) has NO YuNet detection,
        // only a geometrically inverted BlazeFace box (mouth above eyes, score = 0.78).
        // Pipeline MUST zero effectiveBlazeScore on 180° so 0° wins with clean margin instead of Ambiguous180!
        val invertedBlazeBox = FaceDetection(
            x = 70f, y = 40f, width = 90f, height = 100f, score = 0.78f,
            rightEye = Point2D(135f, 118f),
            leftEye = Point2D(95f, 118f),
            nose = Point2D(115f, 96f),
            rightMouth = Point2D(128f, 72f),
            leftMouth = Point2D(102f, 72f)
        )
        val detector = FakeDetector(
            meanLuma = 18f,
            detectionsByOrientation = mapOf(
                ScreenOrientation.PORTRAIT to listOf(makeFace(score = 0.84f, rollDeg = 4f))
            )
        )
        val customVerifier = object : AnatomicalOrientationVerifier {
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun close() = Unit
            private fun oriFrom(bgr: ByteArray) = ScreenOrientation.entries[bgr[0].toInt() - 1]
            override fun detectBlazeFace(bgr: ByteArray, width: Int, height: Int): BlazeFaceDetection {
                return when (oriFrom(bgr)) {
                    ScreenOrientation.PORTRAIT -> BlazeFaceDetection(0.46f, makeFace(score = 0.46f, rollDeg = 4f), listOf(makeFace(score = 0.46f, rollDeg = 4f)))
                    ScreenOrientation.REVERSE_PORTRAIT -> BlazeFaceDetection(0.78f, invertedBlazeBox, listOf(invertedBlazeBox))
                    else -> BlazeFaceDetection(0.10f, null, emptyList())
                }
            }
            override fun verifyFaceMesh(bgr: ByteArray, width: Int, height: Int, faceBox: FaceDetection): MeshVerificationResult {
                return if (oriFrom(bgr) == ScreenOrientation.PORTRAIT) {
                    MeshVerificationResult(-4.1f, CoordinateMapper.meshLogitToProb(-4.1f), false, 4f, null)
                } else {
                    MeshVerificationResult(-8.0f, CoordinateMapper.meshLogitToProb(-8.0f), false, 180f, null)
                }
            }
        }
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = detector,
            anatomyVerifier = customVerifier
        )

        val result = pipeline.execute(
            makeRequest(
                current = ScreenOrientation.PORTRAIT,
                proposed = ScreenOrientation.LANDSCAPE,
                includeDebugImage = true
            )
        )
        assertTrue("Expected FaceMatched(PORTRAIT), got ${result.outcome}", result.outcome is ProbeOutcome.FaceMatched)
        val matched = result.outcome as ProbeOutcome.FaceMatched
        assertEquals(ScreenOrientation.PORTRAIT, matched.orientation)
        val revCard = result.orientationScores.first { it.orientation == ScreenOrientation.REVERSE_PORTRAIT }
        assertEquals("Geometrically rejected BlazeFace-only 180° box must be zeroed", 0f, revCard.blazeScore, 1e-4f)
        assertTrue("Anti-180° margin must stay wide (> 0.35), got ${matched.marginVsOpposite}", matched.marginVsOpposite > 0.35f)
    }

    @Test
    fun v097_extremeTierEnablesFullFourWayArbitrationNative320pxPerformanceDispatcherAndFiveFrameBurst() = runTest {
        val observedLongEdges = mutableListOf<Int>()
        val detector = object : FaceOrientationDetector {
            override val engineName = "tier-probe"
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun close() = Unit
            override fun detectFromYuv(
                frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
                scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
                returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
            ): DetectorFrameResult {
                observedLongEdges += maxLongEdge
                val ori = ScreenOrientation.entries.first {
                    CoordinateMapper.frontCameraCwRotationDeg(frame.sensorOrientationDeg, it) == cwRotateDeg
                }
                val bgr = ByteArray(256 * 192 * 3).also { it[0] = (ori.ordinal + 1).toByte() }
                val dets = if (ori == ScreenOrientation.PORTRAIT) listOf(makeFace(score = 0.94f, rollDeg = 3f)) else emptyList()
                return DetectorFrameResult(dets, 256, 192, meanLuma = 120f, bgr = bgr)
            }
        }
        val verifier = FakeVerifier(
            blazeScores = mapOf(
                ScreenOrientation.PORTRAIT to 0.92f,
                ScreenOrientation.LANDSCAPE to 0.05f,
                ScreenOrientation.REVERSE_PORTRAIT to 0.05f,
                ScreenOrientation.REVERSE_LANDSCAPE to 0.05f
            ),
            uprightOrientation = ScreenOrientation.PORTRAIT
        )
        var perfDispatcherUsed = 0
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = detector,
            anatomyVerifier = verifier,
            performanceInferDispatcher = {
                perfDispatcherUsed++
                kotlinx.coroutines.Dispatchers.Unconfined
            }
        )

        // Tier 3 RESPONSIVE uses 256px, opposite-pair 2-pass fast path, and efficiency dispatcher
        val t3Res = pipeline.execute(
            makeRequest(current = ScreenOrientation.PORTRAIT, proposed = ScreenOrientation.PORTRAIT)
                .copy(settings = AppSettings(sensitivityProfile = dev.rotateyes.core.model.SensitivityProfile.RESPONSIVE))
        )
        assertTrue(t3Res.outcome is ProbeOutcome.FaceMatched)
        assertEquals(2, t3Res.totalPasses)
        assertEquals(0, perfDispatcherUsed)
        assertTrue(observedLongEdges.all { it == 256 })

        // Tier 5 EXTREME disables opposite-pair shortcut (runs all 4 passes + FaceMesh), uses 320px & performance dispatcher
        observedLongEdges.clear()
        val t5Res = pipeline.execute(
            makeRequest(current = ScreenOrientation.PORTRAIT, proposed = ScreenOrientation.PORTRAIT)
                .copy(settings = AppSettings(sensitivityProfile = dev.rotateyes.core.model.SensitivityProfile.EXTREME))
        )
        assertTrue(t5Res.outcome is ProbeOutcome.FaceMatched)
        assertEquals(4, t5Res.totalPasses)
        assertEquals(1, perfDispatcherUsed)
        assertTrue("EXTREME full-frame pass must use native 320px, got $observedLongEdges", observedLongEdges.all { it == 320 })

        // Verify tier-driven dark rescue burst frame targets: Tier 1 = 3, Tier 3 = 4, Tier 5 = 5
        fun makeDimFrame(baseLuma: Int) = makeFrame().copy(
            yPlane = ByteArray(320 * 240) { idx -> (baseLuma + (idx and 3)).toByte() }
        )
        val burstPlans = mutableListOf<Pair<Int, Int>>()
        val darkDetector = object : FaceOrientationDetector {
            override val engineName = "dark-miss"
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun close() = Unit
            override fun detectFromYuv(
                frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
                scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
                returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
            ): DetectorFrameResult = DetectorFrameResult(emptyList(), 256, 192, meanLuma = 12f)

            override fun fuseAndRestoreDarkBurst(frames: List<CapturedYuvFrame>): FusedDarkFrameResult =
                FusedDarkFrameResult(frame = makeDimFrame(40), rawMeanLuma = 12f, alignedFrames = frames.size, droppedFrames = 0)
        }
        val darkPipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeDimFrame(12) },
            detector = darkDetector,
            captureDarkRescueBurst = { _, _, _, onClosed ->
                onClosed()
                dev.rotateyes.camera.CapturedYuvBurst(listOf(makeDimFrame(16)), captureDurationMs = 100L)
            },
            onBurstFramePlan = { target, max -> burstPlans += target to max }
        )
        for (tier in listOf(
            dev.rotateyes.core.model.SensitivityProfile.POWER_SAVER,
            dev.rotateyes.core.model.SensitivityProfile.RESPONSIVE,
            dev.rotateyes.core.model.SensitivityProfile.EXTREME
        )) {
            darkPipeline.execute(
                makeRequest(current = ScreenOrientation.PORTRAIT, proposed = ScreenOrientation.PORTRAIT)
                    .copy(settings = AppSettings(sensitivityProfile = tier))
            )
        }
        assertEquals(listOf(3 to 4, 4 to 5, 5 to 6), burstPlans)
    }

    @Test
    fun v100_canReuseRotatedBgr_acceptsSymmetricRatiosAndRejectsPhaseShiftedEvenRatios() {
        // Exact mirror-symmetric ratios: bit-identical across all 4 rotations
        assertTrue(canReuseRotatedBgr(320, 240, 256))
        assertTrue(canReuseRotatedBgr(320, 240, 320))
        assertTrue(canReuseRotatedBgr(640, 480, 256))
        // Even integer 2:1 downsampling ratios have 1px sampling phase asymmetry -> must NOT reuse
        assertFalse(canReuseRotatedBgr(640, 480, 320))
        assertFalse(canReuseRotatedBgr(512, 384, 256))
        assertFalse(canReuseRotatedBgr(0, 240, 256))
    }

    @Test
    fun v100_anti180MeshIsTraversalOrderInvariantWithDisjointOppositeBlazeFaceBox() = runTest {
        // Issue #1 Item #5 counterexample:
        // PORTRAIT (A) has YuNet face F on the left half (center x=64, y=96).
        // REVERSE_PORTRAIT (B) has NO YuNet face, only a valid disjoint BlazeFace box G on the left half
        // (center x=64, y=96 in B, whereas mirrored(F) in B sits at center x=192, y=96 -> disjoint!).
        // Swapping traversal order ([A, B, ...] vs [B, A, ...]) MUST produce identical scoreCards and outcome:
        // G must ONLY receive G's own FaceMesh score, and F's anti-180° check must NEVER be dropped!
        fun makeBoxAt(cx: Float, cy: Float, score: Float): FaceDetection {
            val w = 64f
            val h = 76f
            return FaceDetection(
                x = cx - w / 2f,
                y = cy - h / 2f,
                width = w,
                height = h,
                score = score,
                rightEye = Point2D(cx - 14f, cy - 12f),
                leftEye = Point2D(cx + 14f, cy - 12f),
                nose = Point2D(cx, cy + 2f),
                rightMouth = Point2D(cx - 11f, cy + 18f),
                leftMouth = Point2D(cx + 11f, cy + 18f)
            )
        }

        val faceF = makeBoxAt(cx = 64f, cy = 96f, score = 0.58f)
        val faceG = makeBoxAt(cx = 64f, cy = 96f, score = 0.72f) // primary BlazeFace box in B, disjoint from mirrored(F) at (192, 96)
        val mirroredFBlaze = makeBoxAt(cx = 192f, cy = 96f, score = 0.58f) // secondary BlazeFace box at mirrored(F)

        fun runOrder(proposed: ScreenOrientation, current: ScreenOrientation): dev.rotateyes.core.fsm.ProbeExecutionResult {
            val meshQueries = mutableListOf<Pair<ScreenOrientation, Float>>()
            val detector = FakeDetector(
                meanLuma = 120f,
                detectionsByOrientation = mapOf(ScreenOrientation.PORTRAIT to listOf(faceF))
            )
            val verifier = object : AnatomicalOrientationVerifier {
                override suspend fun initialize() = true
                override fun isInitialized() = true
                override fun close() = Unit
                private fun oriFrom(bgr: ByteArray) = ScreenOrientation.entries[bgr[0].toInt() - 1]
                override fun detectBlazeFace(bgr: ByteArray, width: Int, height: Int): BlazeFaceDetection = when (oriFrom(bgr)) {
                    ScreenOrientation.PORTRAIT -> BlazeFaceDetection(0.52f, faceF.copy(score = 0.52f), listOf(faceF.copy(score = 0.52f)))
                    ScreenOrientation.REVERSE_PORTRAIT -> BlazeFaceDetection(0.72f, faceG, listOf(faceG, mirroredFBlaze))
                    else -> BlazeFaceDetection(0.05f, null, emptyList())
                }
                override fun verifyFaceMesh(bgr: ByteArray, width: Int, height: Int, faceBox: FaceDetection): MeshVerificationResult {
                    val ori = oriFrom(bgr)
                    meshQueries += ori to faceBox.centerX
                    return when {
                        // Direct face F at PORTRAIT: fused ≈ 0.552 (Pass-1 eligible)
                        ori == ScreenOrientation.PORTRAIT && faceBox.centerX < 128f ->
                            MeshVerificationResult(1.0f, CoordinateMapper.meshLogitToProb(1.0f), true, 0f, null)
                        // Direct disjoint face G at REVERSE_PORTRAIT: non-face poster (negative logit)
                        ori == ScreenOrientation.REVERSE_PORTRAIT && faceBox.centerX < 128f ->
                            MeshVerificationResult(-9f, CoordinateMapper.meshLogitToProb(-9f), false, 0f, null)
                        // Mirrored(F) at REVERSE_PORTRAIT (x=192): strong upside-down contradiction (anti-180 fused ≈ 0.482 -> margin ~0.07 < 0.08)!
                        ori == ScreenOrientation.REVERSE_PORTRAIT && faceBox.centerX >= 128f ->
                            MeshVerificationResult(16f, CoordinateMapper.meshLogitToProb(16f), true, 0f, null)
                        else -> MeshVerificationResult(-12f, CoordinateMapper.meshLogitToProb(-12f), false, 0f, null)
                    }
                }
            }
            val pipeline = OrientationProbePipeline.createForTest(
                captureFrame = { _, onClosed -> onClosed(); makeFrame() },
                detector = detector,
                anatomyVerifier = verifier
            )
            var out: dev.rotateyes.core.fsm.ProbeExecutionResult? = null
            kotlinx.coroutines.runBlocking {
                out = pipeline.execute(
                    makeRequest(current = current, proposed = proposed, includeDebugImage = true)
                )
            }
            // Both G direct (x=64) AND mirrored(F) anti-180 (x=192) must be queried on REVERSE_PORTRAIT!
            assertTrue("Expected direct Mesh on G", meshQueries.any { it.first == ScreenOrientation.REVERSE_PORTRAIT && it.second < 128f })
            assertTrue("Expected anti-180 Mesh on mirrored(F)", meshQueries.any { it.first == ScreenOrientation.REVERSE_PORTRAIT && it.second >= 128f })
            return out!!
        }

        val orderAB = runOrder(proposed = ScreenOrientation.PORTRAIT, current = ScreenOrientation.REVERSE_PORTRAIT)
        val orderBA = runOrder(proposed = ScreenOrientation.REVERSE_PORTRAIT, current = ScreenOrientation.PORTRAIT)

        // Outcome MUST be Ambiguous180 in BOTH orders because mirrored(F) returned strong positive Mesh,
        // while REVERSE_PORTRAIT's own scoreCard MUST retain G's negative Mesh (-9f), never overwritten by mirrored(F)!
        assertTrue("Order A->B must catch Ambiguous180, got ${orderAB.outcome}", orderAB.outcome is ProbeOutcome.Ambiguous180)
        assertTrue("Order B->A must catch Ambiguous180, got ${orderBA.outcome}", orderBA.outcome is ProbeOutcome.Ambiguous180)
        val revAB = orderAB.orientationScores.first { it.orientation == ScreenOrientation.REVERSE_PORTRAIT }
        val revBA = orderBA.orientationScores.first { it.orientation == ScreenOrientation.REVERSE_PORTRAIT }
        assertEquals(-9f, revAB.meshLogit, 1e-4f)
        assertEquals(-9f, revBA.meshLogit, 1e-4f)
        assertEquals(
            orderAB.orientationScores.associateBy { it.orientation },
            orderBA.orientationScores.associateBy { it.orientation }
        )
    }

    @Test
    fun v100_singleBgrReuse_runsDetectFromYuvOnceAndReusesSharedBgrAcrossAllFourOrientations() = runTest {
        var yuvCalls = 0
        val rotatedBgrCalls = mutableListOf<Int>()
        val rotatedBlazeCalls = mutableListOf<Int>()
        val rotatedMeshCalls = mutableListOf<Int>()
        val emitted = mutableListOf<ByteArray>()

        val detector = object : FaceOrientationDetector {
            override val engineName = "shared-bgr"
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun close() = Unit
            override fun detectFromYuv(
                frame: CapturedYuvFrame, cwRotateDeg: Int, maxLongEdge: Int,
                scoreThreshold: Float, nmsThreshold: Float, enhanceLowLight: Boolean,
                returnBgr: Boolean, canvasExpandMode: CanvasExpandMode
            ): DetectorFrameResult {
                yuvCalls++
                val bgr = ByteArray(256 * 192 * 3) { 33 }.also { emitted += it }
                return DetectorFrameResult(emptyList(), 256, 192, meanLuma = 120f, bgr = bgr)
            }
            override fun detectFromBgrRotated(
                bgr: ByteArray, srcWidth: Int, srcHeight: Int, relCwRotateDeg: Int,
                scoreThreshold: Float, nmsThreshold: Float
            ): List<FaceDetection> {
                rotatedBgrCalls += relCwRotateDeg
                return if (relCwRotateDeg == 90) listOf(makeFace(score = 0.90f, rollDeg = 0f)) else emptyList()
            }
        }
        val verifier = object : AnatomicalOrientationVerifier {
            override val supportsRotatedViews = true
            override suspend fun initialize() = true
            override fun isInitialized() = true
            override fun close() = Unit
            override fun detectBlazeFace(bgr: ByteArray, width: Int, height: Int): BlazeFaceDetection =
                BlazeFaceDetection(0.05f, null, emptyList())
            override fun detectBlazeFaceRotated(bgr: ByteArray, srcWidth: Int, srcHeight: Int, relCwRotateDeg: Int): BlazeFaceDetection {
                rotatedBlazeCalls += relCwRotateDeg
                return if (relCwRotateDeg == 90) {
                    BlazeFaceDetection(0.91f, makeFace(score = 0.91f, rollDeg = 0f), listOf(makeFace(score = 0.91f, rollDeg = 0f)))
                } else {
                    BlazeFaceDetection(0.05f, null, emptyList())
                }
            }
            override fun verifyFaceMesh(bgr: ByteArray, width: Int, height: Int, faceBox: FaceDetection): MeshVerificationResult =
                MeshVerificationResult(-10f, 0.01f, false, null, null)
            override fun verifyFaceMeshRotated(bgr: ByteArray, srcWidth: Int, srcHeight: Int, relCwRotateDeg: Int, faceBox: FaceDetection): MeshVerificationResult {
                rotatedMeshCalls += relCwRotateDeg
                return if (relCwRotateDeg == 90) {
                    MeshVerificationResult(14f, CoordinateMapper.meshLogitToProb(14f), true, 0f, null)
                } else {
                    MeshVerificationResult(-10f, CoordinateMapper.meshLogitToProb(-10f), false, 180f, null)
                }
            }
        }
        val pipeline = OrientationProbePipeline.createForTest(
            captureFrame = { _, onClosed -> onClosed(); makeFrame() },
            detector = detector,
            anatomyVerifier = verifier
        )
        val result = pipeline.execute(
            makeRequest(current = ScreenOrientation.PORTRAIT, proposed = ScreenOrientation.PORTRAIT, includeDebugImage = true)
        )
        assertEquals(1, yuvCalls)
        assertEquals(3, rotatedBgrCalls.size)
        assertTrue(rotatedBlazeCalls.contains(90))
        assertTrue(rotatedMeshCalls.contains(90))
        assertTrue(rotatedMeshCalls.contains(270))
        assertTrue("Expected FaceMatched, got ${result.outcome}", result.outcome is ProbeOutcome.FaceMatched)
        assertEquals(192, result.debugWidth)
        assertEquals(256, result.debugHeight)
        assertEquals(192 * 256 * 4, result.debugRgbaBytes?.size)
        assertEquals(1, emitted.size)
        assertTrue("Shared base BGR must be scrubbed after preview render", emitted.single().all { it == 0.toByte() })
    }
}


