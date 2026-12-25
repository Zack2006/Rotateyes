// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.TriggerReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PendingReapplyTest {
    /** The first window refuses a valid face rotation until a rotatable window replaces it. */
    private class BlockedWindow(private val scope: TestScope, private val observed: Boolean) :
        RotationApplier, PreconditionChecker {
        val target = ScreenOrientation.LANDSCAPE
        var display = ScreenOrientation.PORTRAIT
        var acceptsRotation = false
        var displayReads = 0
        val retriesAt = mutableListOf<Long>()
        val initialWrites = mutableListOf<ScreenOrientation>()
        val captures = mutableListOf<TriggerReason>()

        val fsm = RotationStateMachine(
            scope = scope,
            probeExecutor = {
                captures += it.reason
                ProbeExecutionResult(
                    sensorOrientationDeg = 270, captureMs = 100L, inferMs = 10L,
                    totalPasses = 1, meanLuma = 100f, usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = target,
                        detection = FaceDetection(
                            x = 60f, y = 40f, width = 80f, height = 90f, score = 0.95f,
                            rightEye = Point2D(80f, 70f), leftEye = Point2D(120f, 70f),
                            nose = Point2D(100f, 90f), rightMouth = Point2D(85f, 110f),
                            leftMouth = Point2D(115f, 110f)
                        ),
                        residualRollDeg = 1f, probePassIndex = 0,
                        rotatedWidth = 240, rotatedHeight = 180, cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = this,
            preconditions = this,
            clockMs = { scope.testScheduler.currentTime },
            displayOrientationProvider = { displayReads++; display }
        )

        override fun hasWindowObserver() = observed
        override fun isScreenInteractive() = true
        override fun isKeyguardLocked() = false
        override fun isFrontCameraAvailable() = true

        override fun applyOrientation(orientation: ScreenOrientation) {
            initialWrites += orientation
        }

        override fun reapplyOrientation(actualCurrent: ScreenOrientation, desired: ScreenOrientation) {
            assertEquals(display, actualCurrent)
            assertEquals(target, desired)
            retriesAt += scope.testScheduler.currentTime
            if (acceptsRotation) display = desired
        }

        override fun applyForceFixedOrientation(orientation: ScreenOrientation) {
            display = orientation
        }

        // The fixed controller verifies its own lock separately from the AI display reader.
        override fun needsForceFixedReassert(orientation: ScreenOrientation) = display != orientation

        fun assertSingleDecision() {
            assertEquals(listOf(TriggerReason.SERVICE_STARTED), captures)
            assertEquals(listOf(target), initialWrites)
        }
    }

    private fun TestScope.startBlocked(observed: Boolean): BlockedWindow {
        val window = BlockedWindow(this, observed)
        window.fsm.updateSettings(AppSettings(
            perAppRules = mapOf("game" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT))
        ))
        window.fsm.onForegroundAppChanged("blocked", false)
        window.fsm.start(window.display)
        window.fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        assertEquals(window.target, window.fsm.currentOrientation.value)
        assertEquals(ScreenOrientation.PORTRAIT, window.display)
        window.assertSingleDecision()
        return window
    }

    @Test
    fun observedWindow_stopsPollingAfterThreeRetriesAndReusesFaceImmediatelyOnAppChange() = runTest {
        val window = startBlocked(observed = true)
        val initialReads = window.displayReads
        advanceTimeBy(3_100L)
        assertEquals(listOf(350L, 1_250L, 2_150L), window.retriesAt)
        assertEquals(initialReads + 4, window.displayReads) // Includes final verification.
        advanceTimeBy(300_000L)
        assertEquals(initialReads + 4, window.displayReads)
        assertEquals(3, window.retriesAt.size)

        window.acceptsRotation = true
        window.fsm.onForegroundAppChanged("video", false)
        assertEquals(4, window.retriesAt.size)
        assertEquals(testScheduler.currentTime, window.retriesAt.last())
        assertEquals(window.target, window.display)
        window.fsm.onDisplayChangeHint()
        val confirmedReads = window.displayReads
        window.display = ScreenOrientation.PORTRAIT
        window.fsm.onForegroundAppChanged("reader", false)
        window.fsm.onDisplayChangeHint()
        advanceTimeBy(300_000L)
        assertEquals(confirmedReads, window.displayReads)
        assertEquals(4, window.retriesAt.size)
        window.assertSingleDecision()
    }

    @Test
    fun unobservedWindow_retainsTwentyFiveRetriesAndThenStopsReadingTheDisplay() = runTest {
        val window = startBlocked(observed = false)
        val initialReads = window.displayReads
        advanceTimeBy(23_000L)
        assertEquals(List(25) { 350L + it * 900L }, window.retriesAt)
        assertEquals(initialReads + 26, window.displayReads)
        advanceTimeBy(300_000L)
        assertEquals(initialReads + 26, window.displayReads)
        assertEquals(25, window.retriesAt.size)
        window.assertSingleDecision()
    }

    @Test
    fun firstSuccessfulRetry_clearsBothTheTimerAndPendingWindowHints() = runTest {
        val window = startBlocked(observed = false)
        window.acceptsRotation = true
        advanceTimeBy(1_300L)
        assertEquals(window.target, window.display)
        val confirmedReads = window.displayReads
        window.display = ScreenOrientation.PORTRAIT
        window.fsm.onDisplayChangeHint()
        window.fsm.onForegroundAppChanged("reader", false)
        advanceTimeBy(300_000L)
        assertEquals(confirmedReads, window.displayReads)
        assertEquals(listOf(350L), window.retriesAt)
        window.assertSingleDecision()
    }

    @Test
    fun screenOff_cancelsPendingRetriesEvenBeforeThePowerStateCallbackCatchesUp() = runTest {
        val window = startBlocked(observed = true)
        advanceTimeBy(400L)
        val reads = window.displayReads
        window.fsm.onScreenOff()
        window.fsm.onForegroundAppChanged("video", false)
        window.fsm.onDisplayChangeHint()
        advanceTimeBy(300_000L)
        assertEquals(reads, window.displayReads)
        assertEquals(listOf(350L), window.retriesAt)
        window.assertSingleDecision()
    }

    @Test
    fun fixedRule_cancelsTheOldFaceRetryAndKeepsTheOppositeLandscapeLock() = runTest {
        val window = startBlocked(observed = true)
        advanceTimeBy(400L)
        val reads = window.displayReads
        window.fsm.onForegroundAppChanged("game", false)
        window.fsm.onDisplayChangeHint()
        advanceTimeBy(300_000L)
        assertEquals(ScreenOrientation.REVERSE_LANDSCAPE, window.display)
        assertEquals(reads, window.displayReads)
        assertEquals(listOf(350L), window.retriesAt)
        window.assertSingleDecision()
    }
}
