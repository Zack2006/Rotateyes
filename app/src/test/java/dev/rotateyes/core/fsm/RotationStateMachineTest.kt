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
}
