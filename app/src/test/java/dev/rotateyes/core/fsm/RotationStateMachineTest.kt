package dev.rotateyes.core.fsm

import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.ServiceState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RotationStateMachineTest {

    private class FakePreconditions(
        var interactive: Boolean = true,
        var keyguardLocked: Boolean = false,
        var cameraAvailable: Boolean = true
    ) : PreconditionChecker {
        override fun isScreenInteractive(): Boolean = interactive
        override fun isKeyguardLocked(): Boolean = keyguardLocked
        override fun isFrontCameraAvailable(): Boolean = cameraAvailable
    }

    private fun sampleFace(): FaceDetection = FaceDetection(
        x = 60f, y = 40f, width = 80f, height = 90f, score = 0.9f,
        rightEye = Point2D(80f, 70f),
        leftEye = Point2D(120f, 70f),
        nose = Point2D(100f, 90f),
        rightMouth = Point2D(85f, 110f),
        leftMouth = Point2D(115f, 110f)
    )

    @Test
    fun gravityChange_sideLyingFaceMatchesPortrait_suppressesRotation() = runTest {
        var appliedCount = 0
        val preconditions = FakePreconditions()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 280L,
                    inferMs = 12L,
                    totalPasses = 2,
                    meanLuma = 90f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.PORTRAIT,
                        detection = sampleFace(),
                        residualRollDeg = 4.2f,
                        probePassIndex = 1,
                        rotatedWidth = 180,
                        rotatedHeight = 240,
                        cwRotateDeg = 270
                    )
                )
            },
            rotationApplier = { appliedCount++ },
            preconditions = preconditions,
            clockMs = { testScheduler.currentTime }
        )

        fsm.updateSettings(AppSettings(debounceMs = 300L, cooldownMs = 1000L))
        fsm.start(ScreenOrientation.PORTRAIT)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)

        // User lies on side -> gravity proposes LANDSCAPE
        fsm.onGravityCandidate(ScreenOrientation.LANDSCAPE)
        assertEquals(ServiceState.DEBOUNCING, fsm.state.value)

        advanceTimeBy(300L)
        runCurrent()

        assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
        assertEquals(0, appliedCount)
        assertEquals(ServiceState.COOLDOWN, fsm.state.value)

        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
    }

    @Test
    fun gravityChange_uprightUserRotatesPhone_appliesLandscape() = runTest {
        val applied = mutableListOf<ScreenOrientation>()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 260L,
                    inferMs = 8L,
                    totalPasses = 1,
                    meanLuma = 120f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.LANDSCAPE,
                        detection = sampleFace(),
                        residualRollDeg = -2.0f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = { applied += it },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )

        fsm.updateSettings(AppSettings(debounceMs = 250L, cooldownMs = 1000L))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onGravityCandidate(ScreenOrientation.LANDSCAPE)

        advanceTimeBy(250L)
        runCurrent()

        assertEquals(listOf(ScreenOrientation.LANDSCAPE), applied)
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
    }

    @Test
    fun cameraBusy_skipsProbeWithoutOpeningCamera() = runTest {
        var executorCalls = 0
        val preconditions = FakePreconditions(cameraAvailable = false)
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                executorCalls++
                error("Should not invoke camera when unavailable")
            },
            rotationApplier = {},
            preconditions = preconditions,
            clockMs = { testScheduler.currentTime }
        )

        fsm.updateSettings(AppSettings(debounceMs = 200L))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onGravityCandidate(ScreenOrientation.LANDSCAPE)

        advanceTimeBy(200L)
        runCurrent()

        assertEquals(0, executorCalls)
        assertTrue(fsm.lastReport.value?.outcome is ProbeOutcome.Skipped)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
    }

    @Test
    fun darkNoFace_respectsFallbackPolicy() = runTest {
        val applied = mutableListOf<ScreenOrientation>()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 350L,
                    inferMs = 25L,
                    totalPasses = 6,
                    meanLuma = 12f,
                    usedLowLightBoost = true,
                    outcome = ProbeOutcome.NoFaceFound(isDark = true)
                )
            },
            rotationApplier = { applied += it },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )

        // Default KEEP_CURRENT
        fsm.updateSettings(AppSettings(debounceMs = 200L, cooldownMs = 500L, fallbackPolicy = FallbackPolicy.KEEP_CURRENT))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onGravityCandidate(ScreenOrientation.LANDSCAPE)
        advanceTimeBy(200L)
        runCurrent()
        assertTrue(applied.isEmpty())

        // Wait cooldown and test FALLBACK_TO_GRAVITY
        advanceTimeBy(500L)
        runCurrent()
        fsm.updateSettings(AppSettings(debounceMs = 200L, cooldownMs = 500L, fallbackPolicy = FallbackPolicy.FALLBACK_TO_GRAVITY))
        fsm.onGravityCandidate(ScreenOrientation.LANDSCAPE)
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), applied)
    }

    @Test
    fun debounceCancelled_whenPhoneTiltsBackBeforeTimer() = runTest {
        var executorCalls = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                executorCalls++
                error("Should have been cancelled")
            },
            rotationApplier = {},
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )

        fsm.updateSettings(AppSettings(debounceMs = 300L))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onGravityCandidate(ScreenOrientation.LANDSCAPE)
        advanceTimeBy(150L)
        fsm.onGravityCandidate(ScreenOrientation.PORTRAIT)
        advanceTimeBy(500L)
        runCurrent()

        assertEquals(0, executorCalls)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
    }

    @Test
    fun bedLieDown_headSettlesAfterHand_confirmationRecheckAutoCorrectsAndStops() = runTest {
        val applied = mutableListOf<ScreenOrientation>()
        val reasons = mutableListOf<dev.rotateyes.core.model.TriggerReason>()
        var anchorCount = 0
        var probeIndex = 0

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                probeIndex++
                // Probe #1 catches user mid-settle (head still upright -> LANDSCAPE);
                // Probe #2 (+2s confirmation) catches user settled sideways on pillow (-> PORTRAIT)!
                val matched = if (probeIndex == 1) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 200L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 90f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = matched,
                        detection = sampleFace(),
                        residualRollDeg = 5f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = { applied += it },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.onAnchorAcknowledged = { anchorCount++ }
        fsm.updateSettings(
            AppSettings(
                cooldownMs = 1000L,
                postSettleRecheckEnabled = true,
                settleConfirmDelayMs = 2000L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // User lies down: moving then settled with large 3D + pitch change
        fsm.onMotionEvent(
            dev.rotateyes.core.motion.MotionEvent.Moving(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                speedDegPerSec = 50f,
                peakExcursionDeg = 60f
            )
        )
        assertEquals(ServiceState.DEBOUNCING, fsm.state.value)

        fsm.onMotionEvent(
            dev.rotateyes.core.motion.MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 35f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = true
            )
        )
        runCurrent()

        // Probe #1 temporarily rotated to LANDSCAPE
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), applied)
        assertEquals(ServiceState.COOLDOWN, fsm.state.value)

        // After 1000ms cooldown, enters RECHECKING waiting for the remaining 1000ms of 2000ms confirm delay
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(ServiceState.RECHECKING, fsm.state.value)

        // At +2000ms total, confirmation recheck fires and corrects back to PORTRAIT
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(listOf(ScreenOrientation.LANDSCAPE, ScreenOrientation.PORTRAIT), applied)
        assertEquals(
            listOf(
                dev.rotateyes.core.model.TriggerReason.POSTURE_SETTLED,
                dev.rotateyes.core.model.TriggerReason.POST_SETTLE_CONFIRM
            ),
            reasons
        )

        // After final cooldown, stops completely (no infinite looping!)
        advanceTimeBy(10000L)
        runCurrent()
        assertEquals(2, reasons.size)
        assertEquals(2, anchorCount)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
    }

    @Test
    fun uncertainFirstProbe_retriesAtMostTwiceThenStopsCleanly() = runTest {
        val reasons = mutableListOf<dev.rotateyes.core.model.TriggerReason>()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 200L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 10f,
                    usedLowLightBoost = true,
                    outcome = ProbeOutcome.NoFaceFound(isDark = true)
                )
            },
            rotationApplier = {},
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                cooldownMs = 1000L,
                postSettleRecheckEnabled = true,
                settleRetryDelayMs = 1600L,
                settleSecondRetryDelayMs = 2400L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        fsm.onMotionEvent(
            dev.rotateyes.core.motion.MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 50f,
                peakExcursionDeg = 50f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        // Advance far into the future: should run 1 initial + max 2 retries = 3 total, then stop
        advanceTimeBy(30000L)
        runCurrent()

        assertEquals(
            listOf(
                dev.rotateyes.core.model.TriggerReason.POSTURE_SETTLED,
                dev.rotateyes.core.model.TriggerReason.POST_SETTLE_RETRY,
                dev.rotateyes.core.model.TriggerReason.POST_SETTLE_RETRY
            ),
            reasons
        )
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
    }

    @Test
    fun settledDuringCooldown_isDeferredNotDropped_andMotionCancelsStaleFollowUp() = runTest {
        var probeCount = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCount++
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 100L,
                    inferMs = 10L,
                    totalPasses = 4,
                    meanLuma = 100f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.PORTRAIT,
                        detection = sampleFace(),
                        residualRollDeg = 2f,
                        probePassIndex = 0,
                        rotatedWidth = 180,
                        rotatedHeight = 240,
                        cwRotateDeg = 270
                    )
                )
            },
            rotationApplier = {},
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                cooldownMs = 1000L,
                postSettleRecheckEnabled = false
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // Probe #1 fires and enters 1000ms COOLDOWN
        fsm.onMotionEvent(
            dev.rotateyes.core.motion.MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 60f,
                peakExcursionDeg = 60f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals(1, probeCount)
        assertEquals(ServiceState.COOLDOWN, fsm.state.value)

        // At t=400ms (during cooldown), user moves and settles into a new pose -> must be deferred!
        advanceTimeBy(400L)
        fsm.onMotionEvent(
            dev.rotateyes.core.motion.MotionEvent.Moving(ScreenOrientation.REVERSE_LANDSCAPE, 45f, 40f)
        )
        advanceTimeBy(200L)
        fsm.onMotionEvent(
            dev.rotateyes.core.motion.MotionEvent.Settled(
                proposedGravity = ScreenOrientation.REVERSE_LANDSCAPE,
                delta3DDeg = 40f,
                peakExcursionDeg = 40f,
                pitchDeltaDeg = 15f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals(1, probeCount) // Still waiting for cooldown

        // When cooldown finishes at t=1000ms, deferred settled pose fires automatically!
        advanceTimeBy(400L)
        runCurrent()
        assertEquals(2, probeCount)
    }

    @Test
    fun faceUpOnTableSettled_neverOpensCamera() = runTest {
        var probeCount = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCount++
                error("Should never open camera when placed face-up on table")
            },
            rotationApplier = {},
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        fsm.onMotionEvent(
            dev.rotateyes.core.motion.MotionEvent.Moving(null, 40f, 70f)
        )
        assertEquals(ServiceState.DEBOUNCING, fsm.state.value)

        fsm.onMotionEvent(
            dev.rotateyes.core.motion.MotionEvent.Settled(
                proposedGravity = null,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 85f,
                gravityBucketChanged = false,
                isFaceUpFlat = true,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(5000L)
        runCurrent()

        assertEquals(0, probeCount)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
    }
}
