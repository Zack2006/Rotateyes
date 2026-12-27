// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision

import dev.rotateyes.camera.CapturedYuvFrame
import dev.rotateyes.core.fsm.ProbeRequest
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.TriggerReason
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
class OrientationProbeLifecycleTest {
    private class Detector : FaceOrientationDetector {
        override val engineName = "test"
        val closes = mutableListOf<Thread>()
        override fun isInitialized() = closes.isEmpty()
        override suspend fun initialize() = error("Already initialized")
        override fun detectFromYuv(
            frame: CapturedYuvFrame,
            cwRotateDeg: Int,
            maxLongEdge: Int,
            scoreThreshold: Float,
            nmsThreshold: Float,
            enhanceLowLight: Boolean,
            returnBgr: Boolean,
            canvasExpandMode: CanvasExpandMode
        ): DetectorFrameResult = error("Capture should be cancelled")

        override fun close() {
            closes += Thread.currentThread()
        }
    }

    private val detector = Detector()
    private val request = ProbeRequest(TriggerReason.MANUAL_DEBUG, null, ScreenOrientation.PORTRAIT, AppSettings())

    private fun pipeline(io: CoroutineDispatcher = Dispatchers.Unconfined) =
        OrientationProbePipeline.createForTest(
            captureFrame = { _, _ -> awaitCancellation() },
            detector = detector,
            ioDispatcher = io
        )

    @Test
    fun repeatedShutdownReleasesOnceAfterLastCancelledProbe() = runTest {
        val pipeline = pipeline()
        val first = launch { pipeline.execute(request.copy(reason = TriggerReason.POSTURE_SETTLED)) }
        val second = launch { pipeline.execute(request) }
        runCurrent()
        repeat(3) { pipeline.releaseIdleEnginesIfInactive(deferIfBusy = true) }
        first.cancelAndJoin()
        assertTrue(pipeline.isProbing())
        assertTrue(detector.isInitialized())
        second.cancelAndJoin()
        assertFalse(pipeline.isProbing())
        assertEquals(1, detector.closes.size)
        pipeline.releaseIdleEnginesIfInactive(deferIfBusy = true)
        assertEquals(1, detector.closes.size)
    }

    @Test
    fun restartedServiceVetoesPendingReleaseAndTrimDoesNotQueueAnother() = runTest {
        val pipeline = pipeline()
        var running = false
        val probe = launch { pipeline.execute(request) }
        runCurrent()
        pipeline.releaseIdleEnginesIfInactive(deferIfBusy = true) { running }
        running = true
        probe.cancelAndJoin()
        assertTrue(detector.isInitialized())

        running = false
        val next = launch { pipeline.execute(request) }
        runCurrent()
        pipeline.releaseIdleEnginesIfInactive()
        next.cancelAndJoin()
        assertTrue(detector.isInitialized())
        pipeline.releaseIdleEnginesIfInactive(deferIfBusy = true) { running }
        assertEquals(1, detector.closes.size)
    }

    @Test
    fun idleDiagnosticExitClosesOnWorker() = runTest {
        val caller = Thread.currentThread()
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            pipeline(worker).releaseIdleEnginesIfInactive(deferIfBusy = true)
        }
        assertNotSame(caller, detector.closes.single())
    }
}
