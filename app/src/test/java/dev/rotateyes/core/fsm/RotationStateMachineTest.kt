// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.display.ForegroundWindow
import dev.rotateyes.core.display.ManifestOrientationClass
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.CameraBusyPolicy
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.core.model.PowerSaveModePolicy
import dev.rotateyes.core.model.PowerSavePolicyResolver
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.core.motion.DeskEvidence
import dev.rotateyes.core.motion.MotionEvent
import dev.rotateyes.core.motion.PitchNudgeAxis
import dev.rotateyes.core.motion.PitchNudgeDetection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RotationStateMachineTest {

    private class FakePreconditions(
        var interactive: Boolean = true,
        var keyguardLocked: Boolean = false,
        var cameraAvailable: Boolean = true,
        var canWrite: Boolean = true,
        var cameraPermission: Boolean = true
    ) : PreconditionChecker {
        override fun hasCameraPermission() = cameraPermission
        override fun canEnableSystemAutoRotate() = canWrite
        override fun isScreenInteractive(): Boolean = interactive
        override fun isKeyguardLocked(): Boolean = keyguardLocked
        override fun isFrontCameraAvailable(): Boolean = cameraAvailable
    }

    private fun applier(
        onApply: (ScreenOrientation) -> Unit = {},
        onYield: () -> Unit = {}
    ): RotationApplier = object : RotationApplier {
        override fun applyOrientation(orientation: ScreenOrientation) = onApply(orientation)
        override fun yieldToSystem() = onYield()
    }

    private class RecentsApplier : RotationApplier {
        val actions = mutableListOf<String>()
        override fun applyOrientation(orientation: ScreenOrientation) { actions += "ai-${orientation.degrees}" }
        override fun applyForceFixedOrientation(orientation: ScreenOrientation) {
            actions += "fixed-${orientation.degrees}"
        }
        override fun needsForceFixedReassert(orientation: ScreenOrientation) = true
        override fun suspendForLauncher(lockNatural: Boolean, coherentOrientation: ScreenOrientation?) {
            actions += when {
                lockNatural -> "natural"
                coherentOrientation == null -> "withdraw"
                else -> "coherent-${coherentOrientation.degrees}"
            }
        }
        override fun yieldToSystem() { actions += "release" }
    }

    private fun sampleFace(): FaceDetection = FaceDetection(
        x = 60f, y = 40f, width = 80f, height = 90f, score = 0.9f,
        rightEye = Point2D(80f, 70f),
        leftEye = Point2D(120f, 70f),
        nose = Point2D(100f, 90f),
        rightMouth = Point2D(85f, 110f),
        leftMouth = Point2D(115f, 110f)
    )

    private fun matched(orientation: ScreenOrientation = ScreenOrientation.LANDSCAPE) =
        ProbeExecutionResult(
            sensorOrientationDeg = 270, captureMs = 100L, inferMs = 10L,
            totalPasses = 4, meanLuma = 100f, usedLowLightBoost = false,
            outcome = ProbeOutcome.FaceMatched(
                orientation = orientation, detection = sampleFace(), residualRollDeg = 1f,
                probePassIndex = 0, rotatedWidth = 240, rotatedHeight = 180, cwRotateDeg = 0
            )
        )

    @Test
    fun automaticCountsUseRealOpensAndIgnoreLateCallbacksFromOldSessions() = runTest {
        val callbacks = mutableListOf<((Boolean) -> Unit)?>()
        val fsm = RotationStateMachine(this, { request ->
            callbacks += request.onCameraOpened
            // A timeout may spend the entire budget waiting, without opening a device.
            matched().copy(captureMs = 1_200L, darkBurstAttempted = true)
        }, applier(), FakePreconditions(), { testScheduler.currentTime })
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        assertEquals(0, fsm.sessionCameraOpens)
        assertEquals(0, fsm.sessionDarkBursts)
        val opened = requireNotNull(callbacks.single())
        opened(false)
        opened(false)
        opened(true)
        assertEquals(3, fsm.sessionCameraOpens)
        assertEquals(1, fsm.sessionDarkBursts)
        fsm.stop()
        fsm.start(ScreenOrientation.PORTRAIT)
        opened(true)
        fsm.triggerManualProbe(TriggerReason.MANUAL_DEBUG)
        runCurrent()
        assertEquals(2, callbacks.size)
        assertNull(callbacks.last())
        assertEquals(0, fsm.sessionCameraOpens)
        assertEquals(0, fsm.sessionDarkBursts)
        fsm.stop()
    }

    @Test
    fun armedRescueRejectsIneligibleSamplesLocallyAndRequiresContinuousFreshVotes() = runTest {
        for (restart in listOf(false, true)) for (gestures in listOf(false, true)) {
            var queries = 0
            val pre = object : PreconditionChecker {
                override fun isScreenInteractive(): Boolean { queries++; return true }
                override fun isKeyguardLocked(): Boolean { queries++; return false }
                override fun isFrontCameraAvailable() = true
            }
            var probeCall = 0
            val fsm = RotationStateMachine(this, {
                if (probeCall++ == 0) {
                    matched(ScreenOrientation.LANDSCAPE)
                } else {
                    matched().copy(outcome = ProbeOutcome.NoFaceFound(isDark = true), meanLuma = 4f)
                }
            }, applier(), pre, { testScheduler.currentTime }, { ScreenOrientation.LANDSCAPE })
            fsm.updateSettings(
                AppSettings(
                    fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                    postSettleRecheckEnabled = false,
                    cooldownMs = 500L,
                    pitchNudgeEnabled = gestures
                )
            )
            fsm.start(ScreenOrientation.LANDSCAPE)
            // First establish a Rotateyes-owned LANDSCAPE lock, then miss in pitch dark under KEEP_CURRENT.
            fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, bypassCooldown = true)
            runCurrent()
            advanceTimeBy(1_000L)
            fsm.onMotionEvent(MotionEvent.Settled(
                ScreenOrientation.PORTRAIT, 40f, 40f, 10f, true, false, false, false
            ))
            runCurrent()
            advanceTimeBy(2000)
            assertTrue(fsm.currentLivePostureTelemetry().lowConfidenceRescueArmed)
            queries = 0
            repeat(1200) {
                advanceTimeBy(50)
                fsm.onLiveGravitySample(58f, false, ScreenOrientation.PORTRAIT, 32f, 0.25f)
            }
            assertEquals(0, queries)
            // At 32° tilt (outside the 20°+8° rescue convergence window), upright rescue releases
            // L2 high-rate sampling cleanly even when Pitch-Nudge is enabled so L1 sleep isn't starved.
            assertFalse(fsm.shouldKeepHighRateSensorsAwake())
            fun sample(ccw: Float) = fsm.onLiveGravitySample(90f - ccw, false, ScreenOrientation.PORTRAIT, ccw, 0.25f)
            sample(22f) // Inside 20°+8° high-rate wake margin, outside 20° active vote window
            assertTrue(fsm.shouldKeepHighRateSensorsAwake())
            repeat(6) { advanceTimeBy(200); sample(5f) }
            if (restart) fsm.onMotionStreamRestarted()
            advanceTimeBy(if (restart) 200L else 1300L)
            sample(5f)
            assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
            repeat(6) { advanceTimeBy(200); sample(5f) }
            assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
            assertFalse(fsm.isGravityPassThroughActive.value)
            assertFalse(fsm.currentLivePostureTelemetry().lowConfidenceRescueArmed)
            fsm.stop()
        }
    }

    @Test
    fun policyBlockedUprightRescueSkipsIpcAndAllowsSensorSleep() = runTest {
        var ipcQueries = 0
        var displayQueries = 0
        val pre = object : PreconditionChecker {
            override fun isScreenInteractive(): Boolean { ipcQueries++; return true }
            override fun isKeyguardLocked(): Boolean { ipcQueries++; return false }
            override fun isFrontCameraAvailable() = true
        }
        var probeCall = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                if (probeCall++ == 0) {
                    // First probe locks Portrait with high confidence (side-lying Portrait user).
                    matched(ScreenOrientation.PORTRAIT)
                } else {
                    // Subsequent dark miss arms lowConfidenceRescueArmed while still locked in Portrait.
                    matched().copy(outcome = ProbeOutcome.NoFaceFound(isDark = true), meanLuma = 4f)
                }
            },
            rotationApplier = applier(),
            preconditions = pre,
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { displayQueries++; ScreenOrientation.PORTRAIT }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.POWER_SAVER,
                fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                gravityAlignedPassThroughEnabled = false,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L,
                pitchNudgeEnabled = true
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, bypassCooldown = true)
        runCurrent()
        advanceTimeBy(1_000L)

        // Side-lying movement triggers dark miss -> rescue is armed, but Portrait lock vetoes gravity Landscape rescue.
        fsm.onMotionEvent(
            MotionEvent.Settled(ScreenOrientation.LANDSCAPE, 85f, 85f, 10f, true, false, false, false)
        )
        runCurrent()
        advanceTimeBy(1_000L)
        assertTrue(fsm.currentLivePostureTelemetry().lowConfidenceRescueArmed)

        ipcQueries = 0
        displayQueries = 0
        repeat(60) {
            advanceTimeBy(50L)
            // Steady Landscape gravity within upright band (tilt=5° <= 18°, unitZ=0.10):
            // Policy vetoes pushing face-locked Portrait into Landscape, so ZERO Binder/Display IPC may fire!
            fsm.onLiveGravitySample(85f, false, ScreenOrientation.LANDSCAPE, 95f, 0.10f)
        }
        assertEquals(0, ipcQueries)
        assertEquals(0, displayQueries)
        assertFalse(
            "Policy-blocked upright rescue must not keep L2 6-DoF sensors pinned awake",
            fsm.shouldKeepHighRateSensorsAwake()
        )
        assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
        fsm.stop()
    }

    @Test
    fun tabSwitchReevaluatesPendingMotionButBackgroundExitDoesNot() = runTest {
        for (switchingTabs in listOf(true, false)) {
            val requests = mutableListOf<TriggerReason>()
            val fsm = RotationStateMachine(this, {
                requests += it.reason
                delay(300L)
                matched()
            }, applier(), FakePreconditions(), { testScheduler.currentTime })
            fsm.start(ScreenOrientation.PORTRAIT)
            fsm.triggerManualProbe(TriggerReason.MANUAL_DEBUG, includeDebugImage = true)
            advanceTimeBy(100L)
            fsm.onMotionEvent(MotionEvent.Settled(
                ScreenOrientation.LANDSCAPE, 90f, 90f, 0f, true, false, false, false
            ))
            fsm.cancelDebugCapture(resumePendingMotion = switchingTabs)
            advanceTimeBy(1_000L)
            val expected = mutableListOf(TriggerReason.MANUAL_DEBUG)
            if (switchingTabs) expected += TriggerReason.POSTURE_SETTLED
            assertEquals(expected, requests)
            assertFalse(fsm.isDebugCaptureRunning.value)
            assertNull(fsm.lastReport.value?.debugRgbaBytes)
            fsm.stop()
        }
    }

    @Test
    fun screenOffInterruptsStandaloneDiagnosticEvenWhenServiceIsStopped() = runTest {
        val fsm = RotationStateMachine(this, {
            delay(300L)
            matched().copy(debugRgbaBytes = ByteArray(16))
        }, applier(), FakePreconditions(), { testScheduler.currentTime })
        fsm.triggerManualProbe(TriggerReason.MANUAL_DEBUG, includeDebugImage = true)
        advanceTimeBy(100L)
        assertTrue(fsm.isDebugCaptureRunning.value)
        fsm.onScreenOff()
        assertFalse(fsm.isDebugCaptureRunning.value)
        advanceTimeBy(500L)
        assertNull(fsm.lastReport.value)
        assertEquals(ServiceState.STOPPED, fsm.state.value)
    }

    @Test
    fun requestToDecisionIncludesTimeOutsideCaptureAndInference() = runTest {
        val fsm = RotationStateMachine(this, {
            delay(160L)
            matched()
        }, applier(), FakePreconditions(), { testScheduler.currentTime })
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        advanceTimeBy(161L)
        val report = checkNotNull(fsm.lastReport.value)
        assertEquals(100L, report.captureMs)
        assertEquals(10L, report.inferMs)
        assertEquals(160L, report.probeElapsedMs)
        fsm.stop()
    }

    @Test
    fun coarseSamplingUsesDisplaySnapshotAndReadsLiveStateOnceWhenSettled() = runTest {
        var reads = 0
        val landscape = ScreenOrientation.LANDSCAPE
        val fsm = RotationStateMachine(this, { matched() }, applier(), FakePreconditions(),
            { testScheduler.currentTime }, { reads++; landscape })
        fsm.updateSettings(AppSettings(outerRotationEngine = OuterRotationEngine.SYSTEM_COHERENT))
        fsm.start(landscape)
        fsm.onForegroundAppChanged("game", windowCategory = WindowCategory.NORMAL_APP, manifestLandscapeOnly = true)
        reads = 0
        repeat(1200) { assertTrue(fsm.useCoarseMotion(landscape)) }
        assertFalse(fsm.useCoarseMotion(ScreenOrientation.PORTRAIT))
        assertEquals(0, reads)
        fsm.onMotionEvent(MotionEvent.Settled(
            proposedGravity = landscape, delta3DDeg = 45f, peakExcursionDeg = 55f,
            pitchDeltaDeg = 15f, gravityBucketChanged = false, isFaceUpFlat = false,
            isFaceDownFlat = false, isBedPosture = false
        ))
        assertEquals(1, reads)
        fsm.stop()
    }

    @Test
    fun explicitRules_areIndependentOfTheMasterSwitchInBothDirections() = runTest {
        val portrait = ScreenOrientation.PORTRAIT
        for (restricted in listOf(true, false)) {
            for (rule in AppRotationRule.entries.filterNot { it == AppRotationRule.DEFAULT }) {
                val label = "restricted=$restricted, rule=$rule"
                val requests = mutableListOf<TriggerReason>()
                val actions = mutableListOf<String>()
                var display = portrait
                val fsm = RotationStateMachine(this, { requests += it.reason; matched(portrait) }, object : RotationApplier {
                    override fun applyOrientation(orientation: ScreenOrientation) {
                        actions += "lock-${orientation.degrees}"
                        display = orientation
                    }
                    override fun forceSystemAutoRotate() { actions += "auto" }
                    override fun yieldToSystem() { actions += "system" }
                }, FakePreconditions(), { testScheduler.currentTime }, { display })
                val config = AppSettings(perAppRules = mapOf("reader" to AppScreenRules(rule)))
                fsm.onForegroundAppChanged("reader", false)
                fsm.updateSettings(config, restrictToFaceRules = restricted)
                fsm.start(display)
                runCurrent()
                fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
                fsm.onForegroundAppChanged("reader", false)
                fsm.updateSettings(config, restrictToFaceRules = !restricted)
                advanceTimeBy(6_000)
                fsm.updateSettings(config, restrictToFaceRules = restricted)
                advanceTimeBy(6_000)
                val action = when (rule) {
                    AppRotationRule.SYSTEM_NATIVE -> "system"
                    AppRotationRule.SYSTEM_AUTO_ROTATE -> "auto"
                    AppRotationRule.FORCE_LANDSCAPE_LEFT -> "lock-90"
                    AppRotationRule.FORCE_REVERSE_PORTRAIT -> "lock-180"
                    AppRotationRule.FORCE_LANDSCAPE_RIGHT -> "lock-270"
                    else -> "lock-0"
                }
                assertEquals(label, listOf(action), actions)
                val explicitFace = rule == AppRotationRule.FOLLOW_ROTATEYES
                assertEquals(label, if (explicitFace) listOf(TriggerReason.APP_RULE) else emptyList(), requests)
                assertEquals(label, !explicitFace, fsm.activeForegroundOverride.value.suspendsFaceProbes())
                fsm.stop()
            }
        }
    }

    @Test
    fun standby_blocksAutomaticCameraUseOutsideOrdinaryConfiguredAppsButAllowsManualDiagnostics() = runTest {
        val requests = mutableListOf<TriggerReason>()
        val applied = mutableListOf<ScreenOrientation>()
        var cameraReads = 0
        val pre = object : PreconditionChecker {
            override fun isScreenInteractive() = true
            override fun isKeyguardLocked() = false
            override fun isFrontCameraAvailable(): Boolean { cameraReads++; return true }
        }
        val fsm = RotationStateMachine(this, { requests += it.reason; matched() },
            applier(onApply = { applied += it }), pre, { testScheduler.currentTime })
        val rule = AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES)
        fsm.updateSettings(AppSettings(perAppRules = mapOf("" to rule, "home" to rule, "reader" to rule)),
            restrictToFaceRules = true)
        fsm.start(ScreenOrientation.PORTRAIT)
        for ((pkg, category) in listOf(
            "other" to WindowCategory.NORMAL_APP,
            "home" to WindowCategory.HOME_DESKTOP,
            "home" to WindowCategory.RECENTS_OVERVIEW,
            "" to WindowCategory.NORMAL_APP
        )) {
            fsm.onForegroundAppChanged(pkg, category)
            assertEquals(EffectiveForegroundOverride.SystemNative, fsm.activeForegroundOverride.value)
            fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
            fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
            fsm.triggerManualProbe(TriggerReason.MANUAL_TILE)
            fsm.onExternalCameraBusyChanged(true)
            fsm.onExternalCameraBusyChanged(false)
            fsm.onGravityCandidate(ScreenOrientation.LANDSCAPE)
            fsm.onMotionEvent(MotionEvent.Settled(ScreenOrientation.LANDSCAPE, 90f, 90f, 0f, true, false, false, false))
            fsm.onFoldProfileChanged(DisplayFoldProfile.INNER_UNFOLDED, ScreenOrientation.PORTRAIT)
            fsm.onScreenOff()
            fsm.onScreenUnlocked()
            fsm.checkHealthSelfHeal()
            advanceTimeBy(8_000)
        }
        assertTrue(requests.isEmpty())
        assertEquals(0, cameraReads)
        fsm.triggerManualProbe(TriggerReason.MANUAL_DEBUG)
        advanceTimeBy(8_000)
        assertEquals(listOf(TriggerReason.MANUAL_DEBUG), requests)
        assertTrue(applied.isEmpty())
        assertEquals(EffectiveForegroundOverride.SystemNative, fsm.activeForegroundOverride.value)
    }

    @Test
    fun explicitFaceVisits_cancelEachOthersCapture_andDisconnectOrRevocationRestoresSystem() = runTest {
        val requests = mutableListOf<TriggerReason>()
        val actions = mutableListOf<String>()
        val config = AppSettings(perAppRules = listOf("first", "second").associateWith {
            AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES)
        })
        var cancelled = 0
        val fsm = RotationStateMachine(this, {
            requests += it.reason
            val face = if (requests.size == 1) ScreenOrientation.LANDSCAPE else ScreenOrientation.REVERSE_LANDSCAPE
            try {
                delay(150)
                matched(face)
            } catch (cancel: CancellationException) {
                cancelled++
                throw cancel
            }
        }, applier({ actions += "ai-${it.degrees}" }, { actions += "system" }), FakePreconditions(),
            { testScheduler.currentTime })
        fsm.updateSettings(config, restrictToFaceRules = true)
        fsm.start(ScreenOrientation.PORTRAIT)
        actions.clear()
        fsm.onForegroundAppChanged("first", false)
        runCurrent()
        fsm.onForegroundAppChanged("second", false)
        fsm.onForegroundAppChanged("second", false)
        fsm.updateSettings(config, restrictToFaceRules = false)
        fsm.updateSettings(config, restrictToFaceRules = true)
        advanceTimeBy(200)
        assertEquals(1, cancelled)
        assertEquals(listOf("ai-270"), actions)
        fsm.onForegroundAppChanged("", false)
        assertEquals("system", actions.last())
        assertEquals(EffectiveForegroundOverride.SystemNative, fsm.activeForegroundOverride.value)
        fsm.onForegroundAppChanged("second", false)
        runCurrent()
        fsm.updateSettings(AppSettings(), restrictToFaceRules = true)
        advanceTimeBy(8_000)
        assertEquals(2, cancelled)
        assertEquals(List(3) { TriggerReason.APP_RULE }, requests)
        assertEquals(listOf("ai-270", "system", "system"), actions)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
        assertEquals(EffectiveForegroundOverride.SystemNative, fsm.activeForegroundOverride.value)
    }

    @Test
    fun explicitFaceHandoff_busyDuringSelfCaptureRecoversWithoutMotionOrAvailabilityCallback() = runTest {
        val portrait = ScreenOrientation.PORTRAIT
        for (restricted in listOf(true, false)) {
            val pre = FakePreconditions()
            val requests = mutableListOf<TriggerReason>()
            val applied = mutableListOf<ScreenOrientation>()
            val fsm = RotationStateMachine(this, {
                requests += it.reason
                if (requests.size == 1) delay(5_000)
                matched(portrait)
            }, applier(onApply = { applied += it }), pre, { testScheduler.currentTime })
            fsm.updateSettings(AppSettings(
                perAppRules = listOf("first", "second").associateWith {
                    AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES)
                },
                cameraBusyPolicy = CameraBusyPolicy.KEEP_LAST_ORIENTATION,
                postSettleRecheckEnabled = false
            ), restrictToFaceRules = restricted)
            fsm.onForegroundAppChanged("first", false)
            fsm.start(portrait)
            runCurrent()
            pre.cameraAvailable = false
            fsm.onForegroundAppChanged("second", false)
            assertTrue(fsm.lastReport.value?.outcome is ProbeOutcome.Skipped)
            advanceTimeBy(3_500)
            assertFalse(fsm.checkHealthSelfHeal())
            assertTrue(applied.isEmpty())

            // Camera2 reports available briefly, then busy again before the recovery fires.
            pre.cameraAvailable = true
            assertTrue(fsm.checkHealthSelfHeal())
            pre.cameraAvailable = false
            advanceTimeBy(3_500)
            assertEquals(listOf(TriggerReason.APP_RULE), requests)
            pre.cameraAvailable = true
            assertTrue(fsm.checkHealthSelfHeal())
            advanceTimeBy(8_000)
            assertEquals(listOf(TriggerReason.APP_RULE, TriggerReason.CAMERA_RELEASED_RECHECK), requests)
            assertEquals(listOf(portrait), applied)
            assertFalse(fsm.checkHealthSelfHeal())
            fsm.stop()
        }
    }

    @Test
    fun standby_busyEntryUsesOneReleaseCallbackAndCancelsRecoveryOnExit() = runTest {
        val pre = FakePreconditions(cameraAvailable = false)
        val requests = mutableListOf<TriggerReason>()
        val fsm = RotationStateMachine(this, { requests += it.reason; matched() }, applier(), pre,
            { testScheduler.currentTime })
        fsm.updateSettings(AppSettings(
            perAppRules = mapOf("reader" to AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES))
        ), restrictToFaceRules = true)
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onForegroundAppChanged("reader", false)
        pre.cameraAvailable = true
        fsm.onExternalCameraBusyChanged(false)
        fsm.onForegroundAppChanged("unconfigured", false)
        advanceTimeBy(8_000)
        assertFalse(fsm.checkHealthSelfHeal())
        assertTrue(requests.isEmpty())

        pre.cameraAvailable = false
        fsm.onForegroundAppChanged("reader", false)
        pre.cameraAvailable = true
        assertTrue(fsm.onCameraAvailableHint())
        assertFalse(fsm.onCameraAvailableHint())
        assertFalse(fsm.checkHealthSelfHeal())
        advanceTimeBy(8_000)
        assertEquals(listOf(TriggerReason.CAMERA_RELEASED_RECHECK), requests)
        assertFalse(fsm.checkHealthSelfHeal())
    }

    @Test
    fun foregroundArrivingBeforeDisplayCallbackResolvesOnlyNewPackageAndNewPanel() = runTest {
        for (paused in listOf(false, true)) {
            val pre = FakePreconditions()
            val actions = mutableListOf<ScreenOrientation>()
            val fsm = RotationStateMachine(this, { error("no calibration for fixed rules") },
                applier(onApply = { actions += it }), pre, { testScheduler.currentTime })
            fsm.updateSettings(AppSettings(perAppRules = mapOf(
                "first" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT, AppRotationRule.FOLLOW_ROTATEYES),
                "second" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_LEFT, AppRotationRule.FORCE_LANDSCAPE_RIGHT)
            )), restrictToFaceRules = true)
            fsm.onForegroundAppChanged("first", false)
            fsm.start(ScreenOrientation.PORTRAIT)
            assertEquals(listOf(ScreenOrientation.REVERSE_LANDSCAPE), actions)
            if (paused) {
                pre.interactive = false
                fsm.onScreenOff()
            }
            actions.clear()
            fsm.onFoldProfileChanged(DisplayFoldProfile.INNER_UNFOLDED, ScreenOrientation.PORTRAIT,
                isNaturalLandscape = true, incoming = ForegroundWindow("second"))
            if (paused) {
                assertTrue(actions.isEmpty())
                pre.interactive = true
                fsm.onScreenUnlocked()
            }
            advanceTimeBy(6_000)
            assertEquals(listOf(ScreenOrientation.REVERSE_PORTRAIT), actions)
            fsm.stop()
        }
    }

    @Test
    fun standby_foldingAndUnlockingCalibrateOnlyOnceOnTheAuthorizedDisplay() = runTest {
        val pre = FakePreconditions()
        val requests = mutableListOf<TriggerReason>()
        val fsm = RotationStateMachine(this, { requests += it.reason; matched() }, applier(), pre,
            { testScheduler.currentTime })
        val config = AppSettings(
            perAppRules = mapOf("reader" to AppScreenRules(inner = AppRotationRule.FOLLOW_ROTATEYES)),
            postSettleRecheckEnabled = false
        )
        fsm.updateSettings(config, restrictToFaceRules = true)
        fsm.onForegroundAppChanged("reader", false)
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onFoldProfileChanged(DisplayFoldProfile.INNER_UNFOLDED, ScreenOrientation.PORTRAIT)
        advanceTimeBy(6_000)
        assertEquals(listOf(TriggerReason.FOLD_STATE_CHANGED), requests)
        pre.interactive = false
        fsm.onScreenOff()
        pre.interactive = true
        fsm.onScreenUnlocked()
        advanceTimeBy(6_000)
        assertEquals(listOf(TriggerReason.FOLD_STATE_CHANGED, TriggerReason.UNLOCK_RECHECK), requests)
        fsm.onFoldProfileChanged(DisplayFoldProfile.OUTER_OR_SLAB, ScreenOrientation.PORTRAIT)
        assertEquals(EffectiveForegroundOverride.SystemNative, fsm.activeForegroundOverride.value)
        fsm.onFoldProfileChanged(DisplayFoldProfile.INNER_UNFOLDED, ScreenOrientation.PORTRAIT)
        advanceTimeBy(100)
        fsm.onFoldProfileChanged(DisplayFoldProfile.OUTER_OR_SLAB, ScreenOrientation.PORTRAIT)
        advanceTimeBy(6_000)
        assertEquals(2, requests.size)
    }

    @Test
    fun lockedStartup_waitsForRealUnlockAndUsesOneCalibrationForTheFirstExplicitFaceRule() = runTest {
        val portrait = ScreenOrientation.PORTRAIT
        for (restricted in listOf(true, false)) {
            val pre = FakePreconditions(keyguardLocked = true)
            val requests = mutableListOf<TriggerReason>()
            val applied = mutableListOf<ScreenOrientation>()
            val fsm = RotationStateMachine(this, { requests += it.reason; matched(portrait) },
                applier(onApply = { applied += it }), pre, { testScheduler.currentTime })
            fsm.updateSettings(AppSettings(
                perAppRules = mapOf("reader" to AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES)),
                recheckOnUnlock = true,
                postSettleRecheckEnabled = false
            ), restrictToFaceRules = restricted)
            fsm.onForegroundAppChanged("reader", false)
            fsm.start(portrait)
            fsm.onScreenUnlocked()
            fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
            advanceTimeBy(2_000)
            assertEquals(ServiceState.PAUSED_SCREEN_OFF, fsm.state.value)
            assertTrue(requests.isEmpty())
            pre.keyguardLocked = false
            fsm.onScreenUnlocked()
            advanceTimeBy(2_000)
            fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
            advanceTimeBy(2_000)
            assertEquals(listOf(TriggerReason.UNLOCK_RECHECK), requests)
            assertEquals(listOf(portrait), applied)
            fsm.stop()
        }
    }

    @Test
    fun standby_waitsForPermissionAndRejectsAuthorizationLostDuringCapture() = runTest {
        val pre = FakePreconditions(cameraPermission = false)
        val requests = mutableListOf<TriggerReason>()
        val applied = mutableListOf<ScreenOrientation>()
        val fsm = RotationStateMachine(this, {
            requests += it.reason
            delay(100)
            matched()
        }, applier(onApply = { applied += it }), pre, { testScheduler.currentTime })
        val rules = AppSettings(perAppRules = mapOf("reader" to AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES)))
        fsm.updateSettings(rules, restrictToFaceRules = true)
        fsm.onForegroundAppChanged("reader", false)
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.MANUAL_DEBUG)
        advanceTimeBy(10_000)
        assertTrue(requests.isEmpty())
        assertTrue(fsm.lastReport.value?.outcome is ProbeOutcome.Skipped)
        assertEquals(EffectiveForegroundOverride.SystemNative, fsm.activeForegroundOverride.value)
        pre.cameraPermission = true
        fsm.checkHealthSelfHeal()
        runCurrent()
        pre.cameraPermission = false
        advanceTimeBy(200)
        assertTrue(applied.isEmpty())
        assertEquals(EffectiveForegroundOverride.SystemNative, fsm.activeForegroundOverride.value)
        pre.cameraPermission = true
        fsm.onForegroundAppChanged("reader", false)
        advanceTimeBy(200)
        assertEquals(listOf(TriggerReason.APP_RULE, TriggerReason.APP_RULE), requests)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), applied)
    }

    @Test
    fun standby_switchingOffCancelsGlobalCaptureAndSwitchingOnResumesNormalProbes() = runTest {
        val requests = mutableListOf<TriggerReason>()
        val applied = mutableListOf<ScreenOrientation>()
        val fsm = RotationStateMachine(this, { requests += it.reason; delay(100); matched() },
            applier(onApply = { applied += it }), FakePreconditions(), { testScheduler.currentTime })
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onForegroundAppChanged("other", false)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        fsm.updateSettings(AppSettings(), restrictToFaceRules = true)
        advanceTimeBy(1_000)
        assertTrue(applied.isEmpty())
        assertEquals(EffectiveForegroundOverride.SystemNative, fsm.activeForegroundOverride.value)
        fsm.updateSettings(AppSettings(), restrictToFaceRules = false)
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
        advanceTimeBy(1_000)
        assertEquals(listOf(TriggerReason.SERVICE_STARTED, TriggerReason.MANUAL_NOTIFICATION), requests)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), applied)
    }

    @Test
    fun captureCancelledByDisplayPolicy_returnsToIdleWithoutRetryOrRotation() = runTest {
        var captures = 0
        val actions = mutableListOf<String>()
        val fsm = RotationStateMachine(this, {
            captures++
            throw CancellationException("New display has no face rule")
        }, applier({ actions += "apply" }, { actions += "yield" }), FakePreconditions(), { testScheduler.currentTime })
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        advanceTimeBy(10_000)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
        assertEquals(1, captures)
        assertTrue(actions.isEmpty())
    }

    @Test
    fun cancelDebugCapture_scrubsPreviewAndCancelsOnlyTheDiagnosticJob() = runTest {
        val requests = mutableListOf<TriggerReason>()
        val applied = mutableListOf<ScreenOrientation>()
        val pixels = ByteArray(16) { 42 }
        val fsm = RotationStateMachine(this, {
            requests += it.reason
            delay(100)
            if (it.includeDebugImage) matched().copy(debugRgbaBytes = pixels, debugWidth = 2, debugHeight = 2)
            else matched()
        }, applier(onApply = { applied += it }), FakePreconditions(), { testScheduler.currentTime })
        // A navigation event may precede the first scheduled camera frame.
        fsm.triggerManualProbe(TriggerReason.MANUAL_DEBUG, includeDebugImage = true)
        fsm.cancelDebugCapture()
        runCurrent()
        assertEquals(ServiceState.STOPPED, fsm.state.value)
        assertTrue(requests.isEmpty())
        fsm.triggerManualProbe(TriggerReason.MANUAL_DEBUG, includeDebugImage = true)
        advanceTimeBy(101)
        assertTrue(fsm.lastReport.value?.debugRgbaBytes === pixels)
        fsm.cancelDebugCapture()
        assertTrue(pixels.all { it == 0.toByte() })
        assertNull(fsm.lastReport.value?.debugRgbaBytes)

        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.MANUAL_DEBUG, includeDebugImage = true)
        runCurrent()
        assertTrue(fsm.isDebugCaptureRunning.value)
        fsm.cancelDebugCapture()
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
        assertFalse(fsm.isDebugCaptureRunning.value)
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
        runCurrent()
        fsm.cancelDebugCapture()
        assertEquals(ServiceState.CAPTURING, fsm.state.value)
        advanceTimeBy(101)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), applied)
        assertEquals(TriggerReason.MANUAL_NOTIFICATION, fsm.lastReport.value?.triggerReason)
        assertNull(fsm.lastReport.value?.debugRgbaBytes)

        // Navigation before dispatch must not orphan the previous probe's cooldown.
        assertEquals(ServiceState.COOLDOWN, fsm.state.value)
        fsm.triggerManualProbe(TriggerReason.MANUAL_DEBUG)
        fsm.cancelDebugCapture()
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
        fsm.onMotionEvent(MotionEvent.Settled(ScreenOrientation.PORTRAIT, 90f, 90f, 0f, true, false, false, false))
        assertEquals(ServiceState.COOLDOWN, fsm.state.value)
        fsm.onMotionStreamRestarted()
        advanceTimeBy(8_000)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
        assertEquals(TriggerReason.MANUAL_NOTIFICATION, requests.last())
    }

    @Test
    fun motionStreamRestart_clearsOldPostureAndDeferredEventsButKeepsCaptureAndDebounceJobs() = runTest {
        val left = ScreenOrientation.LANDSCAPE
        val right = ScreenOrientation.REVERSE_LANDSCAPE
        val requests = mutableListOf<TriggerReason>()
        val fsm = RotationStateMachine(this, {
            requests += it.reason
            delay(100)
            matched(left)
        }, applier(), FakePreconditions(), { testScheduler.currentTime })
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onLiveGravitySample(90f, false, left)
        fsm.onMotionEvent(MotionEvent.Moving(left, 90f, 90f))
        assertEquals(ServiceState.DEBOUNCING, fsm.state.value)
        fsm.onMotionStreamRestarted()
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        fsm.onMotionEvent(MotionEvent.Settled(left, 90f, 90f, 0f, true, false, false, false))
        fsm.onMotionStreamRestarted()
        assertEquals(ServiceState.CAPTURING, fsm.state.value)
        advanceTimeBy(8_000)
        assertEquals(listOf(TriggerReason.SERVICE_STARTED), requests)
        assertFalse(fsm.isGravityPassThroughActive.value)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)

        fsm.onGravityCandidate(right)
        fsm.onMotionStreamRestarted()
        assertEquals(ServiceState.DEBOUNCING, fsm.state.value)
        advanceTimeBy(8_000)
        assertEquals(listOf(TriggerReason.SERVICE_STARTED, TriggerReason.GRAVITY_CHANGE), requests)
    }

    @Test
    fun unlockWithoutCalibration_preservesAutoAndTemporaryPrelockWithoutExtraWritesOrCaptures() = runTest {
        val portrait = ScreenOrientation.PORTRAIT
        for (explicit in listOf(false, true)) {
            val pre = FakePreconditions()
            val actions = mutableListOf<String>()
            var probes = 0
            val fsm = RotationStateMachine(this, { probes++; matched(portrait) }, object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) { actions += "lock" }
                override fun applyForceFaceOrientation(orientation: ScreenOrientation) { actions += "force-face" }
                override fun withdrawForcedOverlay() { actions += "withdraw" }
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) { actions += "auto" }
                override fun yieldToSystem() { actions += "release" }
            }, pre, { testScheduler.currentTime })
            fsm.updateSettings(AppSettings(
                recheckOnUnlock = false,
                perAppRules = if (explicit) mapOf("reader" to AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES))
                    else emptyMap()
            ), restrictToFaceRules = explicit)
            fsm.onForegroundAppChanged("reader", false)
            fsm.start(portrait)
            advanceTimeBy(2_000)
            actions.clear()
            fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION, portrait)
            runCurrent()
            val initialProbes = probes
            fun sleepAndWake() {
                pre.interactive = false
                fsm.onScreenOff()
                pre.interactive = true
                fsm.onScreenUnlocked()
            }
            sleepAndWake()
            if (!explicit) {
                // Sleep pre-locks active AUTO=1 pass-through to AUTO=0 so waking sideways in bed
                // or folding while asleep never flashes Landscape or leaks AUTO=1 to the posture.
                assertFalse(fsm.isGravityPassThroughActive.value)
                assertEquals(listOf("auto", "lock", "withdraw"), actions)
                // Settling upright resumes native pass-through cleanly with 0 camera probes!
                fsm.onMotionEvent(MotionEvent.Settled(portrait, 4f, 12f, 2f, false, false, false, false))
                advanceTimeBy(8_000)
                assertTrue(fsm.isGravityPassThroughActive.value)
                assertEquals(listOf("auto", "lock", "withdraw", "auto"), actions)
                fsm.onLiveGravitySample(28f, false, portrait)
                assertFalse(fsm.isGravityPassThroughActive.value)
                sleepAndWake()
                assertEquals(listOf("auto", "lock", "withdraw", "auto", "lock", "withdraw"), actions)
                fsm.onLiveGravitySample(4f, false, portrait, continuousCcwDeg = 4f)
                fsm.onMotionEvent(MotionEvent.Settled(portrait, 4f, 12f, 2f, false, false, false, false))
                advanceTimeBy(8_000)
                assertTrue(fsm.isGravityPassThroughActive.value)
                assertEquals(listOf("auto", "lock", "withdraw", "auto", "lock", "withdraw", "auto"), actions)
            } else {
                // Explicit FOLLOW_ROTATEYES never drops to gravity pass-through, withdraws overlay
                // on screen off, and re-applies forced overlay cleanly on unlock.
                assertFalse(fsm.isGravityPassThroughActive.value)
                assertTrue("Expected withdraw on screen off: $actions", "withdraw" in actions)
                assertEquals("force-face", actions.last())
            }
            assertEquals(initialProbes, probes)
            fsm.stop()
        }
    }

    @Test
    fun screenOff_cancelsInFlightCaptureAndDoesNotReviveMonitoring() = runTest {
        var cancelled = false
        val applied = mutableListOf<ScreenOrientation>()
        val pre = FakePreconditions()
        val fsm = RotationStateMachine(this, {
            try {
                delay(1_000L)
                matched()
            } finally {
                cancelled = true
            }
        }, applier(onApply = { applied += it }), pre)
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        assertEquals(ServiceState.CAPTURING, fsm.state.value)

        pre.interactive = false
        fsm.onScreenOff()
        runCurrent()
        assertTrue(cancelled)
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
        advanceTimeBy(5_000L)
        assertEquals(ServiceState.PAUSED_SCREEN_OFF, fsm.state.value)
        assertTrue(applied.isEmpty())
        assertNull(fsm.lastReport.value)

        pre.interactive = true
        fsm.onScreenUnlocked()
        advanceTimeBy(1_001L)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), applied)
    }

    @Test
    fun debugCaptureWhileInactive_preservesStateAndScrubsPreviewClearedMidCapture() = runTest {
        val pixels = ByteArray(16) { 42 }
        val fsm = RotationStateMachine(this, {
            delay(100L)
            matched().copy(debugRgbaBytes = pixels, debugWidth = 2, debugHeight = 2)
        }, applier(), FakePreconditions())
        fsm.markDegraded()
        fsm.triggerManualProbe(TriggerReason.MANUAL_DEBUG, includeDebugImage = true)
        runCurrent()
        assertTrue(fsm.isDebugCaptureRunning.value)
        assertEquals(ServiceState.DEGRADED, fsm.state.value)
        fsm.clearDebugPreview()
        advanceTimeBy(101L)
        assertFalse(fsm.isDebugCaptureRunning.value)
        assertEquals(ServiceState.DEGRADED, fsm.state.value)
        assertEquals(TriggerReason.MANUAL_DEBUG, fsm.lastReport.value?.triggerReason)
        assertNull(fsm.lastReport.value?.debugRgbaBytes)
        assertEquals(0, fsm.lastReport.value?.debugWidth)
        assertTrue(pixels.all { it == 0.toByte() })
    }

    @Test
    fun xiaomi18FoldCover_genshinRightLockSurvivesLeftFaceLateGameLaunchAndPitchNudge() = runTest {
        val game = "com.miHoYo.Yuanshen"
        val left = ScreenOrientation.LANDSCAPE
        val right = ScreenOrientation.REVERSE_LANDSCAPE
        var display = left
        val actions = mutableListOf<String>()
        val requests = mutableListOf<TriggerReason>()
        val fsm = RotationStateMachine(
            this, { requests += it.reason; matched(left) },
            object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    actions += "ai-${orientation.degrees}"
                    display = orientation
                }
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    actions += "auto-${alignedOrientation.degrees}"
                }
                override fun applyForceFixedOrientation(orientation: ScreenOrientation) {
                    actions += "fixed-${orientation.degrees}"
                    display = orientation
                }
                override fun reassertForceFixedOrientation(orientation: ScreenOrientation) {
                    actions += "reassert-${orientation.degrees}"
                    display = orientation
                }
            }, FakePreconditions(), { testScheduler.currentTime }, { display }
        )
        fsm.updateSettings(AppSettings(
            perAppRules = mapOf(game to AppScreenRules(
                outer = AppRotationRule.FORCE_LANDSCAPE_RIGHT, inner = AppRotationRule.DEFAULT
            ))
        ))
        fsm.start(left, DisplayFoldProfile.OUTER_OR_SLAB, initialIsNaturalLandscape = false)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, left)
        runCurrent()
        assertTrue(fsm.isGravityPassThroughActive.value)
        fsm.onForegroundAppChanged(game, false)
        assertEquals(right, fsm.currentOrientation.value)
        assertFalse(fsm.isGravityPassThroughActive.value)
        // The splash screen accepts 270°. The main Activity then asks for sensorLandscape.
        advanceTimeBy(900)
        display = left
        advanceTimeBy(400)
        assertEquals(right, display)
        advanceTimeBy(6_000)
        display = left
        fsm.onLiveGravitySample(180f, false, left)
        fsm.onMotionEvent(MotionEvent.PitchNudge(
            left, PitchNudgeDetection(PitchNudgeAxis.X_POS, 16f, 120f, 2f, 0.89f),
            isFaceUpFlat = false, isFaceDownFlat = false, isBedPosture = false
        ))
        assertEquals(right, display)
        fsm.onMotionEvent(MotionEvent.Moving(left, 90f, 90f))
        fsm.onMotionEvent(MotionEvent.Settled(left, 90f, 90f, 0f, true, false, false, false))
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION, left)
        fsm.triggerManualProbe(TriggerReason.MANUAL_TILE, left)
        advanceTimeBy(6_000)
        assertEquals(listOf("auto-90", "fixed-270", "reassert-270", "reassert-270"), actions)
        assertEquals(listOf(TriggerReason.SERVICE_STARTED), requests)
        fsm.onForegroundAppChanged("reader", false)
        assertEquals(left, fsm.currentOrientation.value)
        assertEquals("ai-90", actions.last())
    }

    @Test
    fun fixedGameToRecents_withdrawsWithoutFlippingAndRestoresOnlyTheLatestAiOrientation() = runTest {
        val game = "com.miHoYo.Yuanshen"
        var face = ScreenOrientation.LANDSCAPE
        val calls = RecentsApplier()
        val fsm = RotationStateMachine(this, { matched(face) }, calls, FakePreconditions(), { testScheduler.currentTime })
        fsm.updateSettings(AppSettings(
            perAppRules = mapOf(game to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT)),
            gravityAlignedPassThroughEnabled = false
        ))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        fsm.onForegroundAppChanged(game, false)
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.RECENTS_OVERVIEW)
        fsm.onDisplayChangeHint()
        advanceTimeBy(6_000)
        assertEquals(listOf("ai-90", "fixed-270", "withdraw"), calls.actions)
        assertEquals(ScreenOrientation.REVERSE_LANDSCAPE, fsm.currentOrientation.value)
        assertTrue(fsm.isLauncherGuarded.value)
        fsm.onForegroundAppChanged("reader", false)
        assertEquals("ai-90", calls.actions.last())
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)

        // A new result while the overview is visible supersedes the pre-game face.
        fsm.onForegroundAppChanged(game, false)
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.RECENTS_OVERVIEW)
        face = ScreenOrientation.PORTRAIT
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
        runCurrent()
        fsm.onForegroundAppChanged("reader", false)
        assertEquals(listOf("fixed-270", "withdraw", "coherent-0", "ai-0"), calls.actions.takeLast(4))
    }

    @Test
    fun fixedGameToRecents_beforeFirstFace_releasesOnlyAfterOverviewClosesOrScreenTurnsOff() = runTest {
        val calls = RecentsApplier()
        val fsm = RotationStateMachine(this, { error("No probe expected") }, calls, FakePreconditions())
        fsm.updateSettings(AppSettings(
            perAppRules = mapOf("game" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT))
        ))
        fsm.start(ScreenOrientation.PORTRAIT)
        fun showOverview() {
            calls.actions.clear()
            fsm.onForegroundAppChanged("game", false)
            fsm.onForegroundAppChanged("com.miui.home", WindowCategory.RECENTS_OVERVIEW)
            assertEquals(listOf("fixed-270", "withdraw"), calls.actions)
        }
        showOverview()
        fsm.onForegroundAppChanged("reader", false)
        assertEquals("release", calls.actions.last())
        showOverview()
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.HOME_DESKTOP)
        assertEquals("release", calls.actions.last())
        showOverview()
        fsm.onScreenOff()
        assertEquals("release", calls.actions.last())
        assertEquals(ServiceState.PAUSED_SCREEN_OFF, fsm.state.value)
    }

    @Test
    fun fixedGameToRecents_honorsDesktopOnlyAndDesktopAndRecentsLocks() = runTest {
        val calls = RecentsApplier()
        val fsm = RotationStateMachine(this, { error("No probe expected") }, calls, FakePreconditions())
        val settings = AppSettings(
            perAppRules = mapOf("game" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT)),
            outerLauncherPolicy = OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY
        )
        fsm.updateSettings(settings)
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onForegroundAppChanged("game", false)
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.RECENTS_OVERVIEW)
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.HOME_DESKTOP)
        assertEquals(listOf("fixed-270", "withdraw", "natural"), calls.actions)
        fsm.updateSettings(settings.copy(outerLauncherPolicy = OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS))
        fsm.onForegroundAppChanged("game", false)
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.RECENTS_OVERVIEW)
        assertEquals(listOf("fixed-270", "natural"), calls.actions.takeLast(2))
    }

    @Test
    fun fixedOnColdStartAndUnlock_checksBackendEvenWhenDisplayMatchesAndRecoversLateDrift() = runTest {
        val right = ScreenOrientation.REVERSE_LANDSCAPE
        val pre = FakePreconditions()
        var display = right
        var lostLock = false
        var checks = 0
        var opens = 0
        var writes = 0
        val fsm = RotationStateMachine(
            this, { opens++; matched() }, object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) = error("AI must not own this app")
                override fun applyForceFixedOrientation(orientation: ScreenOrientation) {
                    assertEquals(right, orientation)
                    writes++
                    display = orientation
                    lostLock = false
                }
                override fun needsForceFixedReassert(orientation: ScreenOrientation): Boolean {
                    checks++
                    return lostLock || display != orientation
                }
            }, pre, { testScheduler.currentTime }, { display }
        )
        fsm.onForegroundAppChanged("fixed", false)
        fsm.updateSettings(AppSettings(
            perAppRules = mapOf("fixed" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT))
        ))
        fsm.start(ScreenOrientation.LANDSCAPE)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        assertEquals(1, writes)
        lostLock = true
        advanceTimeBy(200)
        assertEquals(2, writes)
        pre.interactive = false
        fsm.onScreenOff()
        display = ScreenOrientation.LANDSCAPE
        advanceTimeBy(8_000)
        assertEquals(2, writes)
        pre.interactive = true
        fsm.onScreenUnlocked(display)
        assertEquals(3, writes)
        advanceTimeBy(8_000)
        val previousChecks = checks
        display = ScreenOrientation.LANDSCAPE
        repeat(50) { fsm.onDisplayChangeHint() }
        assertEquals(right, display)
        assertEquals(4, writes)
        assertEquals(previousChecks + 1, checks)
        advanceTimeBy(500)
        display = ScreenOrientation.LANDSCAPE
        fsm.onForegroundAppChanged("fixed", false)
        assertEquals(5, writes)
        assertEquals(0, opens)
        fsm.stop()
        display = ScreenOrientation.LANDSCAPE
        advanceTimeBy(8_000)
        assertEquals(5, writes)
    }

    @Test
    fun fixedRight_staysInEffectForTheWholeVisitWithoutPollingOrTrustingAStoredLock() = runTest {
        val game = "com.miHoYo.Yuanshen"
        val right = ScreenOrientation.REVERSE_LANDSCAPE
        var display = ScreenOrientation.LANDSCAPE
        var blocked = true
        var reads = 0
        var writes = 0
        var probes = 0
        val fsm = RotationStateMachine(this, { probes++; matched() }, object : RotationApplier {
            override fun applyOrientation(orientation: ScreenOrientation) = error("Unexpected AI lock")
            override fun applyForceFixedOrientation(orientation: ScreenOrientation) {
                assertEquals(right, orientation)
                writes++
                if (!blocked) display = orientation
            }
            // Settings already say 270°. The game window is actually still at 90°.
            override fun needsReassert(desiredOrientation: ScreenOrientation) = false
        }, FakePreconditions(), { testScheduler.currentTime }, { reads++; display })
        fsm.updateSettings(AppSettings(perAppRules = mapOf(
            game to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT)
        )))
        fsm.start(display)
        fsm.onForegroundAppChanged(game, false)
        advanceTimeBy(10_000)
        assertEquals(6, writes) // initial request plus five bounded retries
        assertEquals(6, reads) // includes the final read after the last write
        advanceTimeBy(3_600_000)
        assertEquals(6, reads)
        assertEquals(6, writes)
        assertEquals(EffectiveForegroundOverride.ForceFixed(right), fsm.activeForegroundOverride.value)

        blocked = false
        fsm.onForegroundAppChanged(game, false)
        assertEquals(right, display)
        assertEquals(7, writes)
        advanceTimeBy(10_000)
        val settledReads = reads
        advanceTimeBy(3_600_000)
        assertEquals(settledReads, reads)
        display = ScreenOrientation.LANDSCAPE
        repeat(100) { fsm.onDisplayChangeHint() }
        fsm.triggerManualProbe(TriggerReason.MANUAL_TILE)
        advanceTimeBy(10_000)
        assertEquals(right, display)
        assertEquals(8, writes)
        assertEquals(0, probes)
    }

    @Test
    fun independentDisplayRules_cancelOldRetriesAndUseTheNewPanelOnUnlock() = runTest {
        val game = "com.miHoYo.Yuanshen"
        val pre = FakePreconditions()
        var display = ScreenOrientation.LANDSCAPE
        val writes = mutableListOf<Int>()
        val rules = AppScreenRules(
            outer = AppRotationRule.FORCE_LANDSCAPE_RIGHT,
            inner = AppRotationRule.FORCE_LANDSCAPE_LEFT
        )
        val fsm = RotationStateMachine(this, { error("Both screens have fixed rules") }, object : RotationApplier {
            override fun applyOrientation(orientation: ScreenOrientation) = error("Unexpected AI lock")
            override fun applyForceFixedOrientation(orientation: ScreenOrientation) {
                writes += orientation.degrees
            }
            override fun reassertForceFixedOrientation(orientation: ScreenOrientation) {
                writes += orientation.degrees
                display = orientation
            }
        }, pre, { testScheduler.currentTime }, { display })
        fsm.updateSettings(AppSettings(perAppRules = mapOf(game to rules)))
        fsm.start(display)
        fsm.onForegroundAppChanged(game, false)
        advanceTimeBy(100)
        // Unfold before the cover's first verification. Left landscape is 0° on the wide panel.
        display = ScreenOrientation.REVERSE_PORTRAIT
        fsm.onFoldProfileChanged(DisplayFoldProfile.INNER_UNFOLDED, display, isNaturalLandscape = true)
        advanceTimeBy(10_000)
        assertEquals(listOf(270, 0, 0), writes)
        assertEquals(ScreenOrientation.PORTRAIT, display)
        fsm.updateSettings(AppSettings(perAppRules = mapOf(
            game to rules.copy(outer = AppRotationRule.FORCE_LANDSCAPE_LEFT)
        )))
        assertEquals(3, writes.size)

        pre.interactive = false
        fsm.onScreenOff()
        display = ScreenOrientation.REVERSE_LANDSCAPE
        fsm.onFoldProfileChanged(DisplayFoldProfile.OUTER_OR_SLAB, display)
        advanceTimeBy(10_000)
        assertEquals(3, writes.size)
        pre.interactive = true
        fsm.onScreenUnlocked()
        advanceTimeBy(10_000)
        assertEquals(listOf(270, 0, 0, 90, 90), writes)
        assertEquals(ScreenOrientation.LANDSCAPE, display)
    }

    @Test
    fun foldWhileAsleep_doesNotTreatTheNewLockScreenAngleAsAVerifiedFaceOnRuleExit() = runTest {
        val pre = FakePreconditions()
        val calls = RecentsApplier()
        val fsm = RotationStateMachine(this, { matched() }, calls, pre, { testScheduler.currentTime })
        fsm.updateSettings(AppSettings(perAppRules = mapOf(
            "game" to AppScreenRules(
                outer = AppRotationRule.FORCE_LANDSCAPE_RIGHT,
                inner = AppRotationRule.FORCE_LANDSCAPE_LEFT
            )
        )))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        fsm.onForegroundAppChanged("game", false)
        pre.interactive = false
        fsm.onScreenOff()
        fsm.onFoldProfileChanged(
            DisplayFoldProfile.INNER_UNFOLDED, ScreenOrientation.REVERSE_PORTRAIT, isNaturalLandscape = true
        )
        pre.interactive = true
        fsm.onScreenUnlocked()
        fsm.onForegroundAppChanged("reader", false)
        assertEquals(listOf("ai-90", "fixed-270", "release", "fixed-0", "release"), calls.actions)
    }

    @Test
    fun legacyCurrentLock_sampleIsUsedOnlyOnTheConfiguredPanel() = runTest {
        val right = ScreenOrientation.REVERSE_LANDSCAPE
        val actions = mutableListOf<String>()
        val fsm = RotationStateMachine(this, { error("No face probe expected") }, object : RotationApplier {
            override fun applyOrientation(orientation: ScreenOrientation) { actions += "lock-${orientation.degrees}" }
            override fun forceSystemAutoRotate() { actions += "auto" }
            override fun yieldToSystem() { actions += "native" }
        }, FakePreconditions(), { testScheduler.currentTime })
        fsm.foregroundRuleProvider = {
            actions += "sample"
            EffectiveForegroundOverride.ForceFixed(right)
        }
        val rules = AppScreenRules(outer = AppRotationRule.LOCK_CURRENT, inner = AppRotationRule.SYSTEM_AUTO_ROTATE)
        fsm.updateSettings(AppSettings(perAppRules = mapOf("game" to rules)))
        fsm.start(ScreenOrientation.LANDSCAPE)
        fsm.onForegroundAppChanged("game", false)
        fsm.onForegroundAppChanged("game", false)
        assertEquals(EffectiveForegroundOverride.ForceFixed(right), fsm.activeForegroundOverride.value)
        fsm.onFoldProfileChanged(DisplayFoldProfile.INNER_UNFOLDED, ScreenOrientation.PORTRAIT, isNaturalLandscape = true)
        advanceTimeBy(3_600_000)
        assertEquals(EffectiveForegroundOverride.ForceSystemAutoRotate, fsm.activeForegroundOverride.value)
        fsm.updateSettings(AppSettings(perAppRules = mapOf(
            "game" to rules.copy(inner = AppRotationRule.SYSTEM_NATIVE)
        )))
        advanceTimeBy(3_600_000)
        assertEquals(EffectiveForegroundOverride.ForceSystemControl, fsm.activeForegroundOverride.value)
        assertEquals(listOf("sample", "lock-270", "auto", "native"), actions)
    }

    @Test
    fun everySuspendedRule_discardsQueuedGravityInsteadOfResumingOldPassThrough() = runTest {
        val left = ScreenOrientation.LANDSCAPE
        val auto = mutableListOf<ScreenOrientation>()
        val fsm = RotationStateMachine(this, { matched(left) }, object : RotationApplier {
            override fun applyOrientation(orientation: ScreenOrientation) = Unit
            override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                auto += alignedOrientation
            }
        }, FakePreconditions(), { testScheduler.currentTime })
        val rules = listOf(
            AppRotationRule.SYSTEM_NATIVE, AppRotationRule.SYSTEM_AUTO_ROTATE,
            AppRotationRule.LOCK_CURRENT, AppRotationRule.FORCE_LANDSCAPE_RIGHT
        )
        fsm.updateSettings(AppSettings(perAppRules = rules.associate { it.name to AppScreenRules(it) }))
        fsm.start(left)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, left)
        runCurrent()
        assertEquals(listOf(left), auto)
        for (rule in rules) {
            fsm.onLiveGravitySample(0f, false, left)
            fsm.onForegroundAppChanged(rule.name, false)
            fsm.onLiveGravitySample(0f, false, left)
            fsm.onForegroundAppChanged("reader", false)
            assertFalse(rule.name, fsm.isGravityPassThroughActive.value)
        }
        assertEquals(listOf(left), auto)
    }

    @Test
    fun fixedRule_retriesAreBoundedAndCancelledOnOwnerChange() = runTest {
        var checks = 0
        var writes = 0
        val guard = FixedOrientationGuard(this) { testScheduler.currentTime }
        fun begin(pkg: String) = guard.start(
            pkg, ScreenOrientation.REVERSE_LANDSCAPE, { true },
            { checks++; true }, { writes++ }
        )
        begin("game")
        advanceTimeBy(30_000)
        assertEquals(5, writes)
        assertEquals(6, checks)
        begin("reader")
        assertFalse(guard.owns("game", ScreenOrientation.REVERSE_LANDSCAPE))
        assertTrue(guard.owns("reader", ScreenOrientation.REVERSE_LANDSCAPE))
        guard.checkNow()
        guard.clear()
        advanceTimeBy(30_000)
        assertEquals(5, writes)
        assertEquals(6, checks)
    }

    @Test
    fun fixedRule_cancelsOldProbeAndSuppressesReleaseNotificationAndRetryProbes() = runTest {
        val reasons = mutableListOf<TriggerReason>()
        val applied = mutableListOf<ScreenOrientation>()
        var yields = 0
        val fsm = RotationStateMachine(this, {
            reasons += it.reason
            delay(100L)
            matched()
        }, applier({ applied += it }, { yields++ }), FakePreconditions())
        fsm.updateSettings(AppSettings(
            perAppRules = mapOf("fixed" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT))
        ))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        fsm.onForegroundAppChanged("fixed", false)
        fsm.onExternalCameraBusyChanged(true)
        fsm.onExternalCameraBusyChanged(false)
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
        advanceTimeBy(5_000L)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
        assertEquals(listOf(TriggerReason.SERVICE_STARTED), reasons)
        assertEquals(listOf(ScreenOrientation.REVERSE_LANDSCAPE), applied)
        assertEquals(0, yields)
        assertNull(fsm.lastReport.value)
        fsm.onForegroundAppChanged("normal", false)
        assertEquals(1, yields)
    }

    @Test
    fun externalCameraTakeover_discardsInFlightResultAndReleasesSubsequentRuleOnExit() = runTest {
        val applied = mutableListOf<ScreenOrientation>()
        var yields = 0
        val pre = FakePreconditions()
        val fsm = RotationStateMachine(this, {
            delay(100L)
            matched()
        }, applier({ applied += it }, { yields++ }), pre)
        fsm.updateSettings(AppSettings(
            perAppRules = mapOf("fixed" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT))
        ))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        pre.cameraAvailable = false
        fsm.onExternalCameraBusyChanged(true)
        advanceTimeBy(1_000L)
        assertTrue(applied.isEmpty())
        assertTrue(fsm.isYieldedToSystem.value)
        assertEquals(1, yields)
        assertTrue(fsm.lastReport.value?.outcome is ProbeOutcome.Skipped)
        fsm.onForegroundAppChanged("fixed", false)
        assertEquals(listOf(ScreenOrientation.REVERSE_LANDSCAPE), applied)
        fsm.onForegroundAppChanged("normal", false)
        assertEquals(2, yields)
    }

    @Test
    fun overlayOnlyNeverClaimsNativePassThroughOrForcesAnOverlayOnHome() = runTest {
        val locks = mutableListOf<ScreenOrientation>()
        val fsm = RotationStateMachine(this, { matched() }, object : RotationApplier {
            override fun applyOrientation(orientation: ScreenOrientation) { locks += orientation }
            override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) =
                error("WRITE_SETTINGS is not granted")
        }, FakePreconditions(canWrite = false))
        fsm.updateSettings(AppSettings(outerRotationEngine = OuterRotationEngine.OVERLAY_APP_ONLY))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onForegroundAppChanged("home", true)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, ScreenOrientation.LANDSCAPE)
        runCurrent()
        assertFalse(fsm.isGravityPassThroughActive.value)
        assertTrue(locks.isEmpty())
        fsm.onForegroundAppChanged("app", false)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), locks)
    }

    @Test
    fun changingEngine_replaysPassThrough_andKeepLastPolicyActuallyLocksIt() = runTest {
        val locks = mutableListOf<ScreenOrientation>()
        var passThrough = 0
        val fsm = RotationStateMachine(this, { matched() }, object : RotationApplier {
            override fun applyOrientation(orientation: ScreenOrientation) { locks += orientation }
            override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) { passThrough++ }
        }, FakePreconditions())
        // On a compact screen, switching to OVERLAY_APP_ONLY must exit native AUTO=1 pass-through
        // and lock via overlay instead of tearing down overlay enforcement.
        fsm.start(ScreenOrientation.PORTRAIT, DisplayFoldProfile.OUTER_OR_SLAB, initialIsLargeScreen = false)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, ScreenOrientation.LANDSCAPE)
        runCurrent()
        assertEquals(1, passThrough)
        fsm.updateSettings(AppSettings(
            outerRotationEngine = OuterRotationEngine.OVERLAY_APP_ONLY,
            cameraBusyPolicy = CameraBusyPolicy.KEEP_LAST_ORIENTATION
        ))
        assertEquals(1, passThrough)
        assertFalse(fsm.isGravityPassThroughActive.value)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), locks)

        // Switching back to SYSTEM_COHERENT replays the locked orientation; next probe re-enters pass-through,
        // and KEEP_LAST_ORIENTATION seals AUTO=1 on camera busy.
        locks.clear()
        fsm.updateSettings(AppSettings(
            outerRotationEngine = OuterRotationEngine.SYSTEM_COHERENT,
            cameraBusyPolicy = CameraBusyPolicy.KEEP_LAST_ORIENTATION
        ))
        assertEquals(1, passThrough)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), locks)
        locks.clear()
        advanceTimeBy(1_000L)
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION, ScreenOrientation.LANDSCAPE)
        runCurrent()
        assertEquals(2, passThrough)
        assertTrue(fsm.isGravityPassThroughActive.value)
        fsm.onExternalCameraBusyChanged(true)
        assertFalse(fsm.isGravityPassThroughActive.value)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), locks)
    }

    @Test
    fun passThroughDisabledDuringCapture_doesNotReenableAndChecksCameraOnlyOnce() = runTest {
        var availabilityChecks = 0
        val fsm = RotationStateMachine(this, {
            delay(100L)
            matched()
        }, applier(), object : PreconditionChecker {
            override fun isScreenInteractive() = true
            override fun isKeyguardLocked() = false
            override fun isFrontCameraAvailable(): Boolean {
                availabilityChecks++
                return true
            }
        })
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, ScreenOrientation.LANDSCAPE)
        runCurrent()
        fsm.updateSettings(AppSettings(gravityAlignedPassThroughEnabled = false))
        advanceTimeBy(101L)
        assertFalse(fsm.isGravityPassThroughActive.value)
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
        assertEquals(1, availabilityChecks)
    }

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
            rotationApplier = applier(onApply = { appliedCount++ }),
            preconditions = preconditions,
            clockMs = { testScheduler.currentTime }
        )

        fsm.updateSettings(AppSettings(debounceMs = 300L, cooldownMs = 1000L))
        fsm.start(ScreenOrientation.PORTRAIT)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)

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
            rotationApplier = applier(onApply = { applied += it }),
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
            rotationApplier = applier(),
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
            rotationApplier = applier(onApply = { applied += it }),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )

        fsm.updateSettings(AppSettings(debounceMs = 200L, cooldownMs = 500L, fallbackPolicy = FallbackPolicy.KEEP_CURRENT))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onGravityCandidate(ScreenOrientation.LANDSCAPE)
        advanceTimeBy(200L)
        runCurrent()
        // KEEP_CURRENT must actively hold PORTRAIT (even before the first face lock) rather than letting AUTO=1 flip to LANDSCAPE.
        assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
        assertEquals(listOf(ScreenOrientation.PORTRAIT), applied)

        advanceTimeBy(500L)
        runCurrent()
        applied.clear()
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
            rotationApplier = applier(),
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
        val reasons = mutableListOf<TriggerReason>()
        var anchorCount = 0
        var probeIndex = 0

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                probeIndex++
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
            rotationApplier = applier(onApply = { applied += it }),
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

        fsm.onMotionEvent(MotionEvent.Moving(ScreenOrientation.LANDSCAPE, 50f, 60f))
        assertEquals(ServiceState.DEBOUNCING, fsm.state.value)

        fsm.onMotionEvent(
            MotionEvent.Settled(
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

        assertEquals(listOf(ScreenOrientation.LANDSCAPE), applied)
        assertEquals(ServiceState.COOLDOWN, fsm.state.value)

        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(ServiceState.RECHECKING, fsm.state.value)

        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(listOf(ScreenOrientation.LANDSCAPE, ScreenOrientation.PORTRAIT), applied)
        assertEquals(listOf(TriggerReason.POSTURE_SETTLED, TriggerReason.POST_SETTLE_CONFIRM), reasons)

        advanceTimeBy(10000L)
        runCurrent()
        assertEquals(2, reasons.size)
        assertEquals(2, anchorCount)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
    }

    @Test
    fun uncertainFirstProbe_underKeepCurrent_retriesAtMostTwiceThenStopsCleanly() = runTest {
        val reasons = mutableListOf<TriggerReason>()
        var outcomeToReturn: ProbeOutcome = ProbeOutcome.InRollDeadzone(
            candidateOrientation = ScreenOrientation.LANDSCAPE,
            detection = sampleFace(),
            residualRollDeg = 32f,
            rotatedWidth = 240,
            rotatedHeight = 180,
            cwRotateDeg = 0
        )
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
                    outcome = outcomeToReturn
                )
            },
            rotationApplier = applier(),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                cooldownMs = 1000L,
                postSettleRecheckEnabled = true,
                settleRetryDelayMs = 1600L,
                settleSecondRetryDelayMs = 2400L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        val move = MotionEvent.Settled(
            proposedGravity = ScreenOrientation.LANDSCAPE,
            delta3DDeg = 50f,
            peakExcursionDeg = 50f,
            pitchDeltaDeg = 10f,
            gravityBucketChanged = true,
            isFaceUpFlat = false,
            isFaceDownFlat = false,
            isBedPosture = false
        )

        // Under Tier 3 RESPONSIVE, InRollDeadzone (ambiguous face) retries at most twice.
        fsm.onMotionEvent(move)
        advanceTimeBy(30000L)
        runCurrent()

        assertEquals(
            listOf(
                TriggerReason.POSTURE_SETTLED,
                TriggerReason.POST_SETTLE_RETRY,
                TriggerReason.POST_SETTLE_RETRY
            ),
            reasons
        )
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)

        // Under Tier 3 RESPONSIVE, NoFaceFound caps retries at 1 (maxNoFaceRetries = 1).
        reasons.clear()
        outcomeToReturn = ProbeOutcome.NoFaceFound(isDark = true)
        fsm.onMotionEvent(move)
        advanceTimeBy(30000L)
        runCurrent()
        assertEquals(
            listOf(
                TriggerReason.POSTURE_SETTLED,
                TriggerReason.POST_SETTLE_RETRY
            ),
            reasons
        )

        // Under Tier 5 EXTREME, NoFaceFound under KEEP_CURRENT retries up to twice (maxNoFaceRetries = 2).
        reasons.clear()
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.EXTREME,
                fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                cooldownMs = 1000L,
                postSettleRecheckEnabled = true,
                settleRetryDelayMs = 1600L,
                settleSecondRetryDelayMs = 2400L
            )
        )
        fsm.onMotionEvent(move)
        advanceTimeBy(30000L)
        runCurrent()
        assertEquals(
            listOf(
                TriggerReason.POSTURE_SETTLED,
                TriggerReason.POST_SETTLE_RETRY,
                TriggerReason.POST_SETTLE_RETRY
            ),
            reasons
        )
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
    }

    @Test
    fun darkLowConfidence_yieldToSystem_restoresNativeControlAndReengagesWhenLit() = runTest {
        val applied = mutableListOf<ScreenOrientation>()
        var yieldCount = 0
        var probeCount = 0
        var roomIsDark = true

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCount++
                if (roomIsDark) {
                    ProbeExecutionResult(
                        sensorOrientationDeg = 270,
                        captureMs = 250L,
                        inferMs = 30L,
                        totalPasses = 8,
                        meanLuma = 6f,
                        usedLowLightBoost = true,
                        outcome = ProbeOutcome.NoFaceFound(isDark = true)
                    )
                } else {
                    ProbeExecutionResult(
                        sensorOrientationDeg = 270,
                        captureMs = 200L,
                        inferMs = 25L,
                        totalPasses = 4,
                        meanLuma = 110f,
                        usedLowLightBoost = false,
                        outcome = ProbeOutcome.FaceMatched(
                            orientation = ScreenOrientation.PORTRAIT,
                            detection = sampleFace(),
                            residualRollDeg = 3f,
                            probePassIndex = 0,
                            rotatedWidth = 180,
                            rotatedHeight = 240,
                            cwRotateDeg = 270
                        )
                    )
                }
            },
            rotationApplier = applier(
                onApply = { applied += it },
                onYield = { yieldCount++ }
            ),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )

        fsm.updateSettings(
            AppSettings(
                fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM,
                cooldownMs = 800L,
                postSettleRecheckEnabled = true
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // Pitch-black room -> yields immediately, zero extra retry camera flashes
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 70f,
                peakExcursionDeg = 70f,
                pitchDeltaDeg = 20f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = true
            )
        )
        advanceTimeBy(10000L)
        runCurrent()

        assertEquals(1, probeCount)
        assertEquals(1, yieldCount)
        assertTrue(fsm.isYieldedToSystem.value)
        assertTrue(applied.isEmpty())

        // Lights turn on & user sits up out of bed (wasBedPosture -> !isBedPosture breaks dark backoff) ->
        // even though face matches PORTRAIT (same as stored currentOrientation),
        // FSM MUST re-engage applyOrientation(PORTRAIT) because it was previously yielded!
        roomIsDark = false
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 35f,
                peakExcursionDeg = 35f,
                pitchDeltaDeg = 5f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false,
                wasBedPosture = true
            )
        )
        runCurrent()

        assertFalse(fsm.isYieldedToSystem.value)
        assertEquals(listOf(ScreenOrientation.PORTRAIT), applied)
    }

    @Test
    fun ambiguous180_yieldToSystem_handsBackWithoutForcing() = runTest {
        var yieldCount = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 200L,
                    inferMs = 25L,
                    totalPasses = 4,
                    meanLuma = 35f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.Ambiguous180(
                        bestOrientation = ScreenOrientation.PORTRAIT,
                        oppositeOrientation = ScreenOrientation.REVERSE_PORTRAIT,
                        bestFusedScore = 0.62f,
                        oppositeFusedScore = 0.59f
                    )
                )
            },
            rotationApplier = applier(onYield = { yieldCount++ }),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(AppSettings(fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM, cooldownMs = 800L))
        fsm.start(ScreenOrientation.PORTRAIT)

        fsm.onMotionEvent(
            MotionEvent.Settled(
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
        advanceTimeBy(5000L)
        runCurrent()

        assertEquals(1, yieldCount)
        assertTrue(fsm.isYieldedToSystem.value)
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
            rotationApplier = applier(),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(AppSettings(cooldownMs = 1000L, postSettleRecheckEnabled = false))
        fsm.start(ScreenOrientation.PORTRAIT)

        fsm.onMotionEvent(
            MotionEvent.Settled(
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

        advanceTimeBy(400L)
        fsm.onMotionEvent(MotionEvent.Moving(ScreenOrientation.REVERSE_LANDSCAPE, 45f, 40f))
        advanceTimeBy(200L)
        fsm.onMotionEvent(
            MotionEvent.Settled(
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
        assertEquals(1, probeCount)

        advanceTimeBy(400L)
        runCurrent()
        assertEquals(2, probeCount)
    }

    @Test
    fun faceUpFlatOnDeskSpin_triggersProbeAndRotatesViaLockedUserRotation() = runTest {
        var probeCount = 0
        val lockedApplies = mutableListOf<ScreenOrientation>()
        val passThroughApplies = mutableListOf<ScreenOrientation>()

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCount++
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 140L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 100f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.LANDSCAPE,
                        detection = sampleFace(),
                        residualRollDeg = 2f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    lockedApplies += orientation
                }

                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    passThroughApplies += alignedOrientation
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = true,
                cooldownMs = 500L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // Spin phone 90° flat on a desk (gravity = null, isFaceUpFlat = true, delta3DDeg = 90°)
        fsm.onMotionEvent(MotionEvent.Moving(null, 80f, 90f))
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = null,
                delta3DDeg = 90f,
                peakExcursionDeg = 90f,
                pitchDeltaDeg = 2f,
                gravityBucketChanged = false,
                isFaceUpFlat = true,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(5000L)
        runCurrent()

        assertEquals("Clean tabletop spin should run 1 probe without redundant confirm probe", 1, probeCount)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), lockedApplies)
        assertTrue("Flat desk must stay locked USER_ROTATION (never AUTO=1 pass-through)", passThroughApplies.isEmpty())
        assertFalse(fsm.isGravityPassThroughActive.value)
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
    }

    @Test
    fun faceUpFlatOnDeskNoFace_keepsOrientationCalmlyWithZeroRetries() = runTest {
        var probeCount = 0
        var yieldCount = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCount++
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 140L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 120f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.NoFaceFound(isDark = false)
                )
            },
            rotationApplier = applier(onYield = { yieldCount++ }),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM,
                postSettleRecheckEnabled = true,
                cooldownMs = 500L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // User puts phone face-up on desk and walks away (ceiling only -> NoFaceFound)
        fsm.onMotionEvent(
            MotionEvent.Settled(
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
        advanceTimeBy(10000L)
        runCurrent()

        assertEquals("Ceiling-only desk placement must NOT spam follow-up retries", 1, probeCount)
        assertEquals("Flat desk NoFaceFound should calmly KeepOnly instead of yielding", 0, yieldCount)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
    }

    @Test
    fun clearDebugPreview_zeroesRamBufferAndDropsReference() = runTest {
        val rawPixels = ByteArray(16) { 0x7F.toByte() }
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 150L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 90f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.NoFaceFound(isDark = false),
                    debugRgbaBytes = rawPixels,
                    debugWidth = 2,
                    debugHeight = 2
                )
            },
            rotationApplier = applier(),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )

        fsm.triggerManualProbe(
            reason = TriggerReason.MANUAL_DEBUG,
            includeDebugImage = true,
            bypassCooldown = true
        )
        runCurrent()
        assertEquals(16, fsm.lastReport.value?.debugRgbaBytes?.size)

        fsm.clearDebugPreview()
        assertNull(fsm.lastReport.value?.debugRgbaBytes)
        assertTrue("RAM buffer must be explicitly overwritten with zeros", rawPixels.all { it == 0.toByte() })
    }

    @Test
    fun externalCameraBusy_yieldToSystem_avoidsCameraAndAutoRecoversOnRelease() = runTest {
        val applied = mutableListOf<ScreenOrientation>()
        val reasons = mutableListOf<TriggerReason>()
        var yieldCount = 0
        val preconditions = FakePreconditions(cameraAvailable = true)

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 150L,
                    inferMs = 20L,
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
            rotationApplier = applier(
                onApply = { applied += it },
                onYield = { yieldCount++ }
            ),
            preconditions = preconditions,
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                cameraBusyPolicy = dev.rotateyes.core.model.CameraBusyPolicy.YIELD_TO_SYSTEM,
                cooldownMs = 800L
            )
        )
        fsm.start(ScreenOrientation.LANDSCAPE)

        // Another app (Alipay face pay / selfie camera / WeChat video) opens front camera!
        preconditions.cameraAvailable = false
        fsm.onExternalCameraBusyChanged(busy = true)
        assertEquals(1, yieldCount)
        assertTrue(fsm.isYieldedToSystem.value)

        // Motion while external app owns camera must NOT attempt to open camera
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 80f,
                peakExcursionDeg = 80f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(3000L)
        runCurrent()
        assertTrue("Must not open camera while external app occupies it", reasons.isEmpty())

        // External app closes camera -> after 450ms recovery delay, Rotateyes rechecks and resumes control!
        preconditions.cameraAvailable = true
        fsm.onExternalCameraBusyChanged(busy = false)
        assertEquals(ServiceState.RECHECKING, fsm.state.value)

        advanceTimeBy(450L)
        runCurrent()
        assertEquals(listOf(TriggerReason.CAMERA_RELEASED_RECHECK), reasons)
        assertEquals(listOf(ScreenOrientation.PORTRAIT), applied)
        assertFalse(fsm.isYieldedToSystem.value)
    }

    @Test
    fun externalCameraBusy_keepLastOrientation_doesNotYieldOrOpenCamera() = runTest {
        var yieldCount = 0
        var probeCount = 0
        val preconditions = FakePreconditions(cameraAvailable = false)
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCount++
                error("Should not open camera while occupied")
            },
            rotationApplier = applier(onYield = { yieldCount++ }),
            preconditions = preconditions,
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(cameraBusyPolicy = dev.rotateyes.core.model.CameraBusyPolicy.KEEP_LAST_ORIENTATION)
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        fsm.onExternalCameraBusyChanged(busy = true)
        advanceTimeBy(5000L)
        runCurrent()

        assertEquals(0, yieldCount)
        assertEquals(0, probeCount)
        assertFalse(fsm.isYieldedToSystem.value)
        assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
    }

    @Test
    fun sensitivityTier1UltraSaver_disablesFollowUpConfirmAndRetries() = runTest {
        val reasons = mutableListOf<TriggerReason>()
        var rollDeg = 5f
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 150L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 90f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.LANDSCAPE,
                        detection = sampleFace(),
                        residualRollDeg = rollDeg,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = applier(),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.POWER_SAVER,
                postSettleRecheckEnabled = true
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        val bedTurn = MotionEvent.Settled(
            proposedGravity = ScreenOrientation.LANDSCAPE,
            delta3DDeg = 85f,
            peakExcursionDeg = 85f,
            pitchDeltaDeg = 35f,
            gravityBucketChanged = true,
            isFaceUpFlat = false,
            isFaceDownFlat = false,
            isBedPosture = true
        )

        // Crisp bed frame (|roll| = 5°) under Tier 1 POWER_SAVER opens camera strictly ONCE
        fsm.onMotionEvent(bedTurn)
        advanceTimeBy(15000L)
        runCurrent()
        assertEquals(listOf(TriggerReason.POSTURE_SETTLED), reasons)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)

        // Extreme borderline tilt (|roll| = 18°) triggers 1 lifesaver confirmation under BORDERLINE_ONLY
        reasons.clear()
        rollDeg = 18f
        fsm.onMotionEvent(bedTurn)
        advanceTimeBy(15000L)
        runCurrent()
        assertEquals(listOf(TriggerReason.POSTURE_SETTLED, TriggerReason.POST_SETTLE_CONFIRM), reasons)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
    }

    @Test
    fun tier1PowerSaver_skipsRedundantUprightPitchShifts_butTriggersRealRotationsAndFlatSpins() = runTest {
        var probes = 0
        var anchorAcks = 0
        var faceOut = ScreenOrientation.PORTRAIT
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probes++
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 60L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 120f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = faceOut,
                        detection = sampleFace(),
                        residualRollDeg = 3f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = applier(),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.onAnchorAcknowledged = { anchorAcks++ }
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = dev.rotateyes.core.model.SensitivityProfile.POWER_SAVER,
                cooldownMs = 500L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        // Complete initial face calibration first so Rotateyes has verified control before
        // POWER_SAVER skips redundant upright pitch shifts (uncalibrated sessions always probe).
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT)
        advanceTimeBy(600L)
        runCurrent()
        probes = 0
        anchorAcks = 0

        // 1. Upright vertical pitch shift (still Portrait, gravity already matches Portrait) -> 0 camera wakes!
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 42f,
                peakExcursionDeg = 42f,
                pitchDeltaDeg = 42f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals("Upright same-orientation pitch shift must skip camera under POWER_SAVER", 0, probes)
        assertEquals("Skipped upright shift must cleanly re-anchor", 1, anchorAcks)

        // 2. Real 90° rotation to Landscape -> triggers crisply!
        faceOut = ScreenOrientation.LANDSCAPE
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 5f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(1, probes)
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)

        // 3. Flat-desk horizontal spin -> MUST still trigger!
        faceOut = ScreenOrientation.PORTRAIT
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = null,
                delta3DDeg = 90f,
                peakExcursionDeg = 90f,
                pitchDeltaDeg = 2f,
                gravityBucketChanged = false,
                isFaceUpFlat = true,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(2, probes)
        assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)

        // 4. Lying on side: phone turned into Earth-Portrait bucket (gravityBucketChanged=true) -> MUST trigger!
        faceOut = ScreenOrientation.LANDSCAPE
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 88f,
                peakExcursionDeg = 88f,
                pitchDeltaDeg = 5f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(3, probes)
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)

        // 5. Overhead bed posture shift -> MUST trigger!
        faceOut = ScreenOrientation.PORTRAIT
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 40f,
                peakExcursionDeg = 40f,
                pitchDeltaDeg = 18f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = true,
                isOverheadBed = true
            )
        )
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(4, probes)
        assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
    }

    @Test
    fun tier1PowerSaver_pitchNudgeTriggersImmediatelyEvenDuringCooldownAndSameOrientation() = runTest {
        val reasons = mutableListOf<TriggerReason>()
        var faceOut = ScreenOrientation.LANDSCAPE
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 50L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 120f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = faceOut,
                        detection = sampleFace(),
                        residualRollDeg = 2f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = applier(),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = dev.rotateyes.core.model.SensitivityProfile.POWER_SAVER,
                cooldownMs = 5_000L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // Suppose an earlier probe just finished and entered a long 5s cooldown with wrong orientation
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT, bypassCooldown = true)
        runCurrent()
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)

        // User immediately performs "把手机顶一下" while still inside cooldown & upright same-bucket!
        faceOut = ScreenOrientation.PORTRAIT
        fsm.onMotionEvent(
            MotionEvent.PitchNudge(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                detection = dev.rotateyes.core.motion.PitchNudgeDetection(
                    axis = dev.rotateyes.core.motion.PitchNudgeAxis.X_POS,
                    pitchAngleDeg = 16f,
                    peakSpeedDegPerSec = 120f,
                    offAxisDeg = 2f,
                    axisPurity = 0.89f
                ),
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()

        assertEquals(listOf(TriggerReason.SERVICE_STARTED, TriggerReason.PITCH_NUDGE), reasons)
        assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
    }

    @Test
    fun launcherBlocksRotation_pendingReapplyWatchdog_flipsImmediatelyWhenAppOpens() = runTest {
        var liveDisplayOrientation = ScreenOrientation.PORTRAIT
        var inRotatableApp = false
        var reapplyCalls = 0
        var probeCalls = 0

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCalls++
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 150L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 90f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.LANDSCAPE,
                        detection = sampleFace(),
                        residualRollDeg = 2f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    if (inRotatableApp) liveDisplayOrientation = orientation
                }

                override fun reapplyOrientation(actualCurrent: ScreenOrientation, desired: ScreenOrientation) {
                    reapplyCalls++
                    if (inRotatableApp) liveDisplayOrientation = desired
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { liveDisplayOrientation }
        )
        fsm.updateSettings(
            AppSettings(
                gravityAlignedPassThroughEnabled = false,
                postSettleRecheckEnabled = false,
                cooldownMs = 600L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // Lying on foldable cover launcher (blocks landscape!) -> probe succeeds with LANDSCAPE
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals(ScreenOrientation.PORTRAIT, liveDisplayOrientation) // Launcher blocked it

        // 1.3s later, user taps a rotatable app (e.g. Chrome/Bilibili) WITHOUT moving the phone!
        advanceTimeBy(1300L)
        runCurrent()
        assertTrue("Watchdog should be attempting silent reapply while blocked", reapplyCalls >= 1)
        assertEquals(ScreenOrientation.PORTRAIT, liveDisplayOrientation)

        inRotatableApp = true
        advanceTimeBy(1000L)
        runCurrent()

        // Newly opened app immediately rotates to LANDSCAPE with ZERO extra camera probes!
        assertEquals(ScreenOrientation.LANDSCAPE, liveDisplayOrientation)
        assertEquals(1, probeCalls)

        // Watchdog stops cleanly once display matches desired orientation
        val callsAfterSuccess = reapplyCalls
        advanceTimeBy(10000L)
        runCurrent()
        assertEquals(callsAfterSuccess, reapplyCalls)
    }

    @Test
    fun normalRotationSucceedsImmediately_neverTriggersReapplyNudge() = runTest {
        var liveDisplayOrientation = ScreenOrientation.PORTRAIT
        var reapplyCalls = 0

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 150L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 90f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.LANDSCAPE,
                        detection = sampleFace(),
                        residualRollDeg = 2f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    // Normal rotatable app applies immediately
                    liveDisplayOrientation = orientation
                }

                override fun reapplyOrientation(actualCurrent: ScreenOrientation, desired: ScreenOrientation) {
                    reapplyCalls++
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { liveDisplayOrientation }
        )
        fsm.updateSettings(AppSettings(postSettleRecheckEnabled = false, cooldownMs = 600L))
        fsm.start(ScreenOrientation.PORTRAIT)

        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(5000L)
        runCurrent()

        assertEquals(ScreenOrientation.LANDSCAPE, liveDisplayOrientation)
        assertEquals("Normal successful rotation must NEVER trigger reapply nudges", 0, reapplyCalls)
    }

    @Test
    fun foldableUnfoldTransition_recalibratesAndReassertsWhenControllerLostLock() = runTest {
        val applied = mutableListOf<ScreenOrientation>()
        val reasons = mutableListOf<TriggerReason>()
        var controllerNeedsReassert = true

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                ProbeExecutionResult(
                    sensorOrientationDeg = 90,
                    captureMs = 180L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 95f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.PORTRAIT, // Same ROTATION_0 as current live display!
                        detection = sampleFace(),
                        residualRollDeg = 2f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 90
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    applied += orientation
                    controllerNeedsReassert = false
                }

                override fun needsReassert(desiredOrientation: ScreenOrientation): Boolean =
                    controllerNeedsReassert
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { ScreenOrientation.PORTRAIT }
        )
        fsm.updateSettings(AppSettings(postSettleRecheckEnabled = false, cooldownMs = 600L))
        fsm.start(ScreenOrientation.PORTRAIT, dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB)

        // User unfolds Xiaomi 18 Fold -> OS flips ACCELEROMETER_ROTATION back to 1 (needsReassert=true)
        controllerNeedsReassert = true
        fsm.onFoldProfileChanged(
            newProfile = dev.rotateyes.core.model.DisplayFoldProfile.INNER_UNFOLDED,
            liveOrientation = ScreenOrientation.PORTRAIT
        )
        advanceTimeBy(600L)
        runCurrent()

        assertEquals(listOf(TriggerReason.FOLD_STATE_CHANGED), reasons)
        assertEquals(
            "Must re-assert rotation control on unfolded inner screen even when target == current",
            listOf(ScreenOrientation.PORTRAIT),
            applied
        )
    }

    @Test
    fun outerScreenLauncherGuard_suspendsSidewaysRecentsAndRestoresOnAppOpenZeroCamera() = runTest {
        val applied = mutableListOf<ScreenOrientation>()
        var launcherSuspends = 0
        var probeCount = 0

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCount++
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 140L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 100f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.LANDSCAPE,
                        detection = sampleFace(),
                        residualRollDeg = 1.5f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    applied += orientation
                }

                override fun suspendForLauncher(
                    lockNatural: Boolean,
                    coherentOrientation: ScreenOrientation?
                ) {
                    if (lockNatural) launcherSuspends++
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                outerLauncherPolicy = dev.rotateyes.core.model.OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT, dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB)

        // Side-lying inside Chrome -> rotates to LANDSCAPE
        fsm.onForegroundAppChanged("com.android.chrome", isHomeOrRecents = false)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 80f,
                peakExcursionDeg = 80f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), applied)
        assertEquals(1, probeCount)

        // Swipe up to HyperOS Recents/Home -> immediately suspends sideways landscape & locks 0°
        fsm.onForegroundAppChanged("com.miui.home", isHomeOrRecents = true)
        assertTrue(fsm.isLauncherGuarded.value)
        assertEquals(1, launcherSuspends)

        // Tap WeChat from Recents -> immediately restores LANDSCAPE with ZERO extra camera opens!
        fsm.onForegroundAppChanged("com.tencent.mm", isHomeOrRecents = false)
        assertFalse(fsm.isLauncherGuarded.value)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE, ScreenOrientation.LANDSCAPE), applied)
        assertEquals("Restoring orientation after leaving Home must open 0 cameras", 1, probeCount)
    }

    @Test
    fun perAppRules_whitelistGyroAndFixedDirectionSuspendProbesAndRestoreOnExit() = runTest {
        val applied = mutableListOf<ScreenOrientation>()
        var yieldCount = 0
        var forceGyroCount = 0
        var probeCount = 0
        var liveDisplay = ScreenOrientation.REVERSE_LANDSCAPE

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCount++
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 150L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 90f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.REVERSE_LANDSCAPE,
                        detection = sampleFace(),
                        residualRollDeg = 2f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 180
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    applied += orientation
                    liveDisplay = orientation
                }

                override fun forceSystemAutoRotate() {
                    forceGyroCount++
                }

                override fun yieldToSystem() {
                    yieldCount++
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { liveDisplay }
        )

        fsm.updateSettings(
            AppSettings(
                perAppRules = mapOf(
                    "com.game.left" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_LEFT),
                    "com.bank.native" to AppScreenRules(AppRotationRule.SYSTEM_NATIVE),
                    "com.video.gyro" to AppScreenRules(AppRotationRule.SYSTEM_AUTO_ROTATE),
                    "com.reader.lock" to AppScreenRules(AppRotationRule.LOCK_CURRENT)
                ),
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT, dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB)

        // Establish AI orientation = REVERSE_LANDSCAPE in a normal app
        fsm.onForegroundAppChanged("com.normal.app", isHomeOrRecents = false)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.REVERSE_LANDSCAPE,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(1, probeCount)
        assertEquals(listOf(ScreenOrientation.REVERSE_LANDSCAPE), applied)

        // 1. Open game with FORCE_LANDSCAPE_LEFT -> immediately forces LANDSCAPE (90°), 0 camera probes!
        fsm.onForegroundAppChanged("com.game.left", isHomeOrRecents = false)
        assertEquals(ScreenOrientation.LANDSCAPE, applied.last())
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 90f,
                peakExcursionDeg = 90f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals("Motion inside fixed-direction game must not wake camera", 1, probeCount)

        // 2. Open whitelisted banking app (SYSTEM_NATIVE) -> yields to OS
        fsm.onForegroundAppChanged("com.bank.native", isHomeOrRecents = false)
        assertEquals(1, yieldCount)

        // 3. Open video app (SYSTEM_AUTO_ROTATE) -> forces gyroscope
        fsm.onForegroundAppChanged("com.video.gyro", isHomeOrRecents = false)
        assertEquals(1, forceGyroCount)

        // 4. Open reader (LOCK_CURRENT) -> locks liveDisplay (currently LANDSCAPE)
        fsm.onForegroundAppChanged("com.reader.lock", isHomeOrRecents = false)
        assertEquals(ScreenOrientation.LANDSCAPE, applied.last())

        // 5. Return to normal DEFAULT app -> seamlessly restores AI orientation (REVERSE_LANDSCAPE)
        fsm.onForegroundAppChanged("com.normal.app", isHomeOrRecents = false)
        assertEquals(ScreenOrientation.REVERSE_LANDSCAPE, applied.last())
        assertEquals(1, probeCount)
    }

    @Test
    fun leavingLauncherNaturalLock_beforeFirstProbe_holdsPortraitWithoutYieldingToSystem() = runTest {
        val applied = mutableListOf<ScreenOrientation>()
        var yieldCount = 0
        var launcherSuspends = 0

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { error("No probe triggered yet") },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    applied += orientation
                }

                override fun suspendForLauncher(
                    lockNatural: Boolean,
                    coherentOrientation: ScreenOrientation?
                ) {
                    if (lockNatural) launcherSuspends++
                }

                override fun yieldToSystem() {
                    yieldCount++
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )

        fsm.updateSettings(
            AppSettings(outerLauncherPolicy = dev.rotateyes.core.model.OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY)
        )
        fsm.start(ScreenOrientation.PORTRAIT, dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB)

        // User starts on Home before any face probe has completed (hasAppliedControl == false)
        fsm.onForegroundAppChanged("com.miui.home", isHomeOrRecents = true)
        assertEquals(1, launcherSuspends)

        // User launches an App while lying sideways with system Auto-Rotate unlocked:
        // FSM MUST hold PORTRAIT directly and NEVER yieldToSystem() (which would flash Landscape!).
        fsm.onForegroundAppChanged("com.microsoft.emmx", isHomeOrRecents = false)
        assertEquals(0, yieldCount)
        assertEquals(listOf(ScreenOrientation.PORTRAIT), applied)
    }

    @Test
    fun lockscreenFaceUnlock_andUnlockRecheckCameraTeardown_doNotYieldToSystem() = runTest {
        var yieldCount = 0
        val preconditions = FakePreconditions(
            interactive = true,
            keyguardLocked = true,
            cameraAvailable = false
        )
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 120L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 90f,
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
            rotationApplier = applier(onYield = { yieldCount++ }),
            preconditions = preconditions,
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                cameraBusyPolicy = dev.rotateyes.core.model.CameraBusyPolicy.YIELD_TO_SYSTEM,
                recheckOnUnlock = true,
                postSettleRecheckEnabled = true,
                settleRetryDelayMs = 800L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // 1. Face Unlock opens front camera while keyguard is still locked -> MUST NOT yield!
        fsm.onExternalCameraBusyChanged(busy = true)
        assertEquals(0, yieldCount)
        assertFalse(fsm.isYieldedToSystem.value)

        // 2. Keyguard dismisses while Face Unlock HAL is still releasing camera for ~150ms ->
        // UNLOCK_RECHECK skips gently WITHOUT yielding to ACCELEROMETER_ROTATION=1!
        preconditions.keyguardLocked = false
        preconditions.cameraAvailable = false
        fsm.onScreenUnlocked(ScreenOrientation.LANDSCAPE)
        runCurrent()
        assertEquals(0, yieldCount)
        assertFalse(fsm.isYieldedToSystem.value)

        // 3. Camera finishes releasing -> retry succeeds cleanly with 0 yield flashes!
        preconditions.cameraAvailable = true
        advanceTimeBy(900L)
        runCurrent()
        assertEquals(0, yieldCount)
        assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
    }

    @Test
    fun foldTransition_duringHandMotionAndZeroAngleDelta_stillForcesRecalibration() = runTest {
        val applied = mutableListOf<ScreenOrientation>()
        val reasons = mutableListOf<TriggerReason>()

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 150L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 95f,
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
            rotationApplier = applier(onApply = { applied += it }),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(AppSettings(postSettleRecheckEnabled = false, cooldownMs = 600L))
        fsm.start(ScreenOrientation.LANDSCAPE, dev.rotateyes.core.model.DisplayFoldProfile.INNER_UNFOLDED)

        // User folds phone shut in place -> outer screen is stuck in LANDSCAPE while hands are moving!
        fsm.onFoldProfileChanged(
            newProfile = dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB,
            liveOrientation = ScreenOrientation.LANDSCAPE
        )
        // Hands still closing hinge cancel the immediate followUp timer
        advanceTimeBy(100L)
        fsm.onMotionEvent(MotionEvent.Moving(ScreenOrientation.LANDSCAPE, 20f, 35f))

        // Hands settle with almost ZERO wrist rotation (3° delta, gravity bucket unchanged!)
        advanceTimeBy(250L)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 3f,
                peakExcursionDeg = 4f,
                pitchDeltaDeg = 1f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()

        assertEquals(listOf(TriggerReason.FOLD_STATE_CHANGED), reasons)
        assertEquals(listOf(ScreenOrientation.PORTRAIT), applied)
        assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
    }

    @Test
    fun foldTransition_duringInFlightProbe_immediatelyDispatchesFreshFoldRecheck() = runTest {
        val reasons = mutableListOf<TriggerReason>()
        val applied = mutableListOf<ScreenOrientation>()
        var callIndex = 0

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                callIndex++
                if (callIndex == 1) {
                    // Simulate slow in-flight probe on inner screen during which user folds shut
                    kotlinx.coroutines.delay(300L)
                }
                val matched = if (callIndex == 1) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 150L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 95f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = matched,
                        detection = sampleFace(),
                        residualRollDeg = 2f,
                        probePassIndex = 0,
                        rotatedWidth = 180,
                        rotatedHeight = 240,
                        cwRotateDeg = 270
                    )
                )
            },
            rotationApplier = applier(onApply = { applied += it }),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(AppSettings(postSettleRecheckEnabled = false, cooldownMs = 2000L))
        fsm.start(ScreenOrientation.LANDSCAPE, dev.rotateyes.core.model.DisplayFoldProfile.INNER_UNFOLDED)

        // Start a normal probe on inner screen
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, bypassCooldown = true)
        advanceTimeBy(100L)
        assertEquals(ServiceState.CAPTURING, fsm.state.value)

        // User folds shut mid-probe!
        fsm.onFoldProfileChanged(
            newProfile = dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB,
            liveOrientation = ScreenOrientation.LANDSCAPE
        )

        // Finish first probe + 550ms fold settle delay (well before 2000ms normal cooldown!)
        advanceTimeBy(900L)
        runCurrent()

        assertEquals(listOf(TriggerReason.SERVICE_STARTED, TriggerReason.FOLD_STATE_CHANGED), reasons)
        assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
        assertEquals("No stale inner-screen action on the cover", listOf(ScreenOrientation.PORTRAIT), applied)
    }

    @Test
    fun outerCoherentNative_vsInnerUnfolded_separatesDesktopRecentsAndFreeInnerRotation() = runTest {
        val applied = mutableListOf<ScreenOrientation>()
        val suspendCalls = mutableListOf<Pair<Boolean, ScreenOrientation?>>()
        var yieldCount = 0

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 130L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 90f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.LANDSCAPE,
                        detection = sampleFace(),
                        residualRollDeg = 1.5f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    applied += orientation
                }

                override fun suspendForLauncher(
                    lockNatural: Boolean,
                    coherentOrientation: ScreenOrientation?
                ) {
                    suspendCalls += (lockNatural to coherentOrientation)
                }

                override fun yieldToSystem() {
                    yieldCount++
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )

        // Default V0.5.0 settings: OUTER=COHERENT_NATIVE, INNER=ALLOW_ROTATE
        fsm.updateSettings(
            AppSettings(
                outerLauncherPolicy = dev.rotateyes.core.model.OuterLauncherRecentsPolicy.COHERENT_NATIVE,
                innerLauncherPolicy = dev.rotateyes.core.model.InnerLauncherPolicy.ALLOW_ROTATE,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT, dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB)

        // 1. Inside normal app on outer screen -> rotates to LANDSCAPE
        fsm.onForegroundAppChanged("com.android.chrome", dev.rotateyes.core.display.WindowCategory.NORMAL_APP)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), applied)

        // 2. Swipe up to Recents on outer screen -> withdraws overlay ONLY (lockNatural=false, 0 yieldToSystem!)
        fsm.onForegroundAppChanged("com.miui.home", dev.rotateyes.core.display.WindowCategory.RECENTS_OVERVIEW)
        assertEquals(
            dev.rotateyes.core.display.EffectiveForegroundOverride.LauncherWithdrawOverlayOnly,
            fsm.activeForegroundOverride.value
        )
        assertEquals(listOf(false to null), suspendCalls)
        assertEquals(0, yieldCount)

        // 3. Switch outer policy to LOCK_DESKTOP_ONLY -> entering HOME_DESKTOP locks 0°, RECENTS stays coherent!
        fsm.updateSettings(
            AppSettings(
                outerLauncherPolicy = dev.rotateyes.core.model.OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY,
                innerLauncherPolicy = dev.rotateyes.core.model.InnerLauncherPolicy.ALLOW_ROTATE,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        fsm.onForegroundAppChanged("com.miui.home", dev.rotateyes.core.display.WindowCategory.HOME_DESKTOP)
        assertEquals(
            dev.rotateyes.core.display.EffectiveForegroundOverride.LauncherNaturalLock,
            fsm.activeForegroundOverride.value
        )
        assertEquals(true to ScreenOrientation.PORTRAIT, suspendCalls.last())

        // 4. Unfold to INNER_UNFOLDED on Desktop -> ALLOW_ROTATE lifts launcher guard so inner desktop rotates freely!
        val suspendsBeforeUnfold = suspendCalls.size
        fsm.onFoldProfileChanged(
            newProfile = dev.rotateyes.core.model.DisplayFoldProfile.INNER_UNFOLDED,
            liveOrientation = ScreenOrientation.PORTRAIT
        )
        assertEquals(
            dev.rotateyes.core.display.EffectiveForegroundOverride.None,
            fsm.activeForegroundOverride.value
        )
        assertFalse(fsm.isLauncherGuarded.value)
        assertEquals("Inner unfolded desktop with ALLOW_ROTATE must not invoke suspendForLauncher", suspendsBeforeUnfold, suspendCalls.size)
    }

    @Test
    fun gravityAlignedPassThrough_enablesAutoRotateWhenFaceMatchesGravityAndPreLocksOnEarlyTilt() = runTest {
        val lockedApplies = mutableListOf<ScreenOrientation>()
        val passThroughApplies = mutableListOf<ScreenOrientation>()
        var faceResult = ScreenOrientation.LANDSCAPE

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 120L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 95f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = faceResult,
                        detection = sampleFace(),
                        residualRollDeg = 1.5f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    lockedApplies += orientation
                }

                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    passThroughApplies += alignedOrientation
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )

        fsm.updateSettings(
            AppSettings(
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = false,
                cooldownMs = 400L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT, dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB)

        // 1. Sitting upright & turning phone sideways: Face == LANDSCAPE == Gravity -> enables pass-through!
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 5f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertTrue(fsm.isGravityPassThroughActive.value)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), passThroughApplies)
        assertTrue(lockedApplies.isEmpty())

        // 2. Small normal sway (14° < 26°): stays cleanly in pass-through with 0 pre-locks
        fsm.onLiveGravitySample(tiltFromCurrentDeg = 14f, isFlat = false, proposedGravity = ScreenOrientation.LANDSCAPE)
        assertTrue(fsm.isGravityPassThroughActive.value)
        assertTrue(lockedApplies.isEmpty())

        // 3. User starts rolling sideways onto bed (tilt hits 28° >= 26°, long before OS 55° switch!):
        //    IMMEDIATELY pre-locks AUTO=0 at current LANDSCAPE!
        fsm.onLiveGravitySample(tiltFromCurrentDeg = 28f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT)
        assertFalse(fsm.isGravityPassThroughActive.value)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), lockedApplies)

        // 4. User finishes lying down sideways: Gravity=PORTRAIT, Face=LANDSCAPE (Face != Gravity!) -> stays locked AUTO=0
        advanceTimeBy(500L)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 80f,
                peakExcursionDeg = 80f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertFalse(fsm.isGravityPassThroughActive.value)
        assertEquals(1, passThroughApplies.size)

        // 5. User turns phone upright while sitting (Face == PORTRAIT == Gravity) -> re-enters pass-through!
        advanceTimeBy(500L)
        faceResult = ScreenOrientation.PORTRAIT
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 70f,
                peakExcursionDeg = 70f,
                pitchDeltaDeg = 5f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertTrue(fsm.isGravityPassThroughActive.value)
        assertEquals(ScreenOrientation.PORTRAIT, passThroughApplies.last())

        // 6. Toggling pass-through OFF immediately drops back to V0.5.0 locked AUTO=0 mode!
        fsm.updateSettings(
            AppSettings(
                gravityAlignedPassThroughEnabled = false,
                postSettleRecheckEnabled = false,
                cooldownMs = 400L
            )
        )
        assertFalse(fsm.isGravityPassThroughActive.value)
        assertEquals(ScreenOrientation.PORTRAIT, lockedApplies.last())
    }

    @Test
    fun gravityAlignedPassThrough_briefTiltReturnToSamePosture_restoresPassThroughZeroCamera() = runTest {
        var probeCount = 0
        val lockedApplies = mutableListOf<ScreenOrientation>()
        val passThroughApplies = mutableListOf<ScreenOrientation>()

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCount++
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 120L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 95f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.PORTRAIT,
                        detection = sampleFace(),
                        residualRollDeg = 1f,
                        probePassIndex = 0,
                        rotatedWidth = 180,
                        rotatedHeight = 240,
                        cwRotateDeg = 270
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    lockedApplies += orientation
                }

                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    passThroughApplies += alignedOrientation
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )

        fsm.updateSettings(
            AppSettings(
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = false,
                cooldownMs = 400L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT, dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB)

        // Establish Face == Gravity == PORTRAIT pass-through
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT)
        runCurrent()
        assertEquals(1, probeCount)
        assertTrue(fsm.isGravityPassThroughActive.value)

        // Brief 28° tilt triggers instant pre-lock (AUTO=0), then user returns upright (4°) and settles at PORTRAIT
        fsm.onLiveGravitySample(tiltFromCurrentDeg = 28f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 28f)
        assertFalse(fsm.isGravityPassThroughActive.value)
        assertEquals(listOf(ScreenOrientation.PORTRAIT), lockedApplies)
        fsm.onLiveGravitySample(tiltFromCurrentDeg = 4f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 4f)

        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 4f,
                peakExcursionDeg = 12f,
                pitchDeltaDeg = 2f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertTrue("Returning to same upright posture must restore pass-through without extra probe", fsm.isGravityPassThroughActive.value)
        assertEquals(1, probeCount)
        assertEquals(2, passThroughApplies.size)
    }

    @Test
    fun perAppForceFixedRule_invokesForceFixedEscalationAndReactsImmediatelyOnAtomicUpdate() = runTest {
        val forceFixedCalls = mutableListOf<ScreenOrientation>()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { error("Per-app ForceFixed must never open camera") },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) = Unit
                override fun applyForceFixedOrientation(orientation: ScreenOrientation) {
                    forceFixedCalls += orientation
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )

        fsm.updateSettings(
            AppSettings(
                perAppRules = mapOf(
                    "com.miHoYo.Yuanshen" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_LEFT)
                )
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT, dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB)

        // Open Genshin Impact -> immediately invokes applyForceFixedOrientation(LANDSCAPE)
        fsm.onForegroundAppChanged("com.miHoYo.Yuanshen", dev.rotateyes.core.display.WindowCategory.NORMAL_APP)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), forceFixedCalls)

        // Atomic rule save switching Left -> Right Landscape with forceReapplyForeground=true applies immediately!
        fsm.updateSettings(
            AppSettings(
                perAppRules = mapOf(
                    "com.miHoYo.Yuanshen" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT)
                )
            ),
            forceReapplyForeground = true
        )
        assertEquals(listOf(ScreenOrientation.LANDSCAPE, ScreenOrientation.REVERSE_LANDSCAPE), forceFixedCalls)
    }

    @Test
    fun flatDeskFullLifecycle_preLocksOnSetDown_clearsStaleGravity_andResumesPassThroughOnGentlePickup() = runTest {
        var probeCount = 0
        var faceResult = ScreenOrientation.PORTRAIT
        val lockedApplies = mutableListOf<ScreenOrientation>()
        val passThroughApplies = mutableListOf<ScreenOrientation>()

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCount++
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 120L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 100f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = faceResult,
                        detection = sampleFace(),
                        residualRollDeg = 2f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    lockedApplies += orientation
                }

                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    passThroughApplies += alignedOrientation
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        // Use Tier 1 POWER_SAVER (skipSameGravityUprightProbes = true) to verify gentle 30° pickup resumes pass-through with 0 extra camera wakes!
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = dev.rotateyes.core.model.SensitivityProfile.POWER_SAVER,
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = true,
                cooldownMs = 400L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT, dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB)

        // 1. Sitting upright in Portrait -> Pass-Through active (Bilibili auto-rotate works!)
        fsm.onLiveGravitySample(tiltFromCurrentDeg = 2f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT)
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(fsm.isGravityPassThroughActive.value)
        assertEquals(listOf(ScreenOrientation.PORTRAIT), passThroughApplies)

        // 2. Put phone flat on desk -> 20Hz monitor immediately pre-locks AUTO=0 & clears stale gravity!
        fsm.onLiveGravitySample(tiltFromCurrentDeg = 0f, isFlat = true, proposedGravity = null)
        assertFalse(fsm.isGravityPassThroughActive.value)
        assertEquals(listOf(ScreenOrientation.PORTRAIT), lockedApplies)

        // 3. Spin phone 90° flat on desk (e.g. to view WeChat photo in Landscape) -> probes once, locks USER_ROTATION=LANDSCAPE
        faceResult = ScreenOrientation.LANDSCAPE
        fsm.onMotionEvent(MotionEvent.Moving(null, 85f, 90f))
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = null,
                delta3DDeg = 90f,
                peakExcursionDeg = 90f,
                pitchDeltaDeg = 2f,
                gravityBucketChanged = false,
                isFaceUpFlat = true,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(3000L)
        runCurrent()
        assertEquals(2, probeCount)
        assertFalse("Flat desk must stay locked USER_ROTATION (never AUTO=1)", fsm.isGravityPassThroughActive.value)
        assertEquals(ScreenOrientation.LANDSCAPE, lockedApplies.last())
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)

        // 4. Gently lift/prop phone 30° off desk (< 38° Tier-2 threshold) still in LANDSCAPE ->
        //    gravity now matches verified Face (LANDSCAPE), so Pass-Through resumes with ZERO extra camera wakes!
        fsm.onLiveGravitySample(tiltFromCurrentDeg = 3f, isFlat = false, proposedGravity = ScreenOrientation.LANDSCAPE)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 30f,
                peakExcursionDeg = 30f,
                pitchDeltaDeg = 30f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals("Gentle pickup matching verified orientation must open 0 extra cameras", 2, probeCount)
        assertTrue("Pass-Through must resume on pickup so Bilibili auto-fullscreen works again", fsm.isGravityPassThroughActive.value)
        assertEquals(ScreenOrientation.LANDSCAPE, passThroughApplies.last())
    }

    @Test
    fun flatDeskOnOuterLauncher_keepsCoherentNativeProtectionAndAppliesOnAppOpen() = runTest {
        val applied = mutableListOf<ScreenOrientation>()
        val suspendCalls = mutableListOf<Pair<Boolean, ScreenOrientation?>>()
        var probeCount = 0

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCount++
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 120L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 100f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.LANDSCAPE,
                        detection = sampleFace(),
                        residualRollDeg = 1.5f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    applied += orientation
                }

                override fun suspendForLauncher(
                    lockNatural: Boolean,
                    coherentOrientation: ScreenOrientation?
                ) {
                    suspendCalls += (lockNatural to coherentOrientation)
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                outerLauncherPolicy = dev.rotateyes.core.model.OuterLauncherRecentsPolicy.COHERENT_NATIVE,
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = false,
                cooldownMs = 400L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT, dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB)

        // Phone flat on desk while sitting on outer Home Desktop -> spin 90° flat to Landscape
        fsm.onForegroundAppChanged("com.miui.home", dev.rotateyes.core.display.WindowCategory.HOME_DESKTOP)
        fsm.onLiveGravitySample(tiltFromCurrentDeg = 0f, isFlat = true, proposedGravity = null)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = null,
                delta3DDeg = 90f,
                peakExcursionDeg = 90f,
                pitchDeltaDeg = 1f,
                gravityBucketChanged = false,
                isFaceUpFlat = true,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()

        assertEquals(1, probeCount)
        assertEquals(false to ScreenOrientation.LANDSCAPE, suspendCalls.last())
        assertTrue("Must not attach overlay or force Home on outer desktop", applied.isEmpty())

        // Tap WeChat / Browser from Home -> immediately opens in flat-desk LANDSCAPE with 0 extra probes!
        fsm.onForegroundAppChanged("com.tencent.mm", dev.rotateyes.core.display.WindowCategory.NORMAL_APP)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), applied)
        assertEquals(1, probeCount)
        assertFalse(fsm.isGravityPassThroughActive.value)
    }

    @Test
    fun outerOnlyRule_locksCoverScreenAndResumesAiOnUnfold() = runTest {
        val forceFixedCalls = mutableListOf<ScreenOrientation>()
        val probeReasons = mutableListOf<TriggerReason>()

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                probeReasons += req.reason
                ProbeExecutionResult(
                    sensorOrientationDeg = 90,
                    captureMs = 120L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 95f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.PORTRAIT,
                        detection = sampleFace(),
                        residualRollDeg = 2f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 90
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) = Unit
                override fun applyForceFixedOrientation(orientation: ScreenOrientation) {
                    forceFixedCalls += orientation
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                perAppRules = mapOf(
                    "com.miHoYo.Yuanshen" to AppScreenRules(
                        outer = AppRotationRule.FORCE_LANDSCAPE_LEFT, inner = AppRotationRule.DEFAULT
                    )
                ),
                postSettleRecheckEnabled = false,
                cooldownMs = 400L
            )
        )
        fsm.start(
            initialOrientation = ScreenOrientation.PORTRAIT,
            initialFoldProfile = dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB,
            initialIsNaturalLandscape = false
        )

        // 1. Open Genshin Impact on outer cover screen -> the cover rule locks LANDSCAPE (90°), 0 probes
        fsm.onForegroundAppChanged("com.miHoYo.Yuanshen", dev.rotateyes.core.display.WindowCategory.NORMAL_APP)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), forceFixedCalls)
        assertTrue(fsm.activeForegroundOverride.value is dev.rotateyes.core.display.EffectiveForegroundOverride.ForceFixed)
        assertTrue(probeReasons.isEmpty())

        // 2. Unfold Xiaomi 18 Fold while inside Genshin -> the inner display defaults to AI.
        fsm.onFoldProfileChanged(
            newProfile = dev.rotateyes.core.model.DisplayFoldProfile.INNER_UNFOLDED,
            liveOrientation = ScreenOrientation.PORTRAIT,
            isNaturalLandscape = true
        )
        assertEquals(dev.rotateyes.core.display.EffectiveForegroundOverride.None, fsm.activeForegroundOverride.value)
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(listOf(TriggerReason.FOLD_STATE_CHANGED), probeReasons)

        // 3. Fold shut back to cover screen -> the cover rule immediately re-locks LANDSCAPE (90°)!
        fsm.onFoldProfileChanged(
            newProfile = dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB,
            liveOrientation = ScreenOrientation.PORTRAIT,
            isNaturalLandscape = false
        )
        assertEquals(listOf(ScreenOrientation.LANDSCAPE, ScreenOrientation.LANDSCAPE), forceFixedCalls)
        assertTrue(fsm.activeForegroundOverride.value is dev.rotateyes.core.display.EffectiveForegroundOverride.ForceFixed)
    }

    @Test
    fun sameRuleOnBothDisplays_mapsSemanticallyAcrossWideNaturalLandscapeInnerScreen() = runTest {
        val forceFixedCalls = mutableListOf<ScreenOrientation>()

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { error("Fixed direction rule must never open camera") },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) = Unit
                override fun applyForceFixedOrientation(orientation: ScreenOrientation) {
                    forceFixedCalls += orientation
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                perAppRules = mapOf(
                    "com.miHoYo.Yuanshen" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_LEFT)
                )
            )
        )
        fsm.start(
            initialOrientation = ScreenOrientation.PORTRAIT,
            initialFoldProfile = dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB,
            initialIsNaturalLandscape = false
        )

        // Outer portrait-natural screen: FORCE_LANDSCAPE_LEFT -> ROTATION_90 (LANDSCAPE)
        fsm.onForegroundAppChanged("com.miHoYo.Yuanshen", dev.rotateyes.core.display.WindowCategory.NORMAL_APP)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), forceFixedCalls)

        // Unfold to Xiaomi 18 Fold wide natural-landscape inner screen (2364x1672):
        // FORCE_LANDSCAPE_LEFT MUST semantically map to ROTATION_0 (ScreenOrientation.PORTRAIT = natural horizontal)!
        fsm.onFoldProfileChanged(
            newProfile = dev.rotateyes.core.model.DisplayFoldProfile.INNER_UNFOLDED,
            liveOrientation = ScreenOrientation.PORTRAIT,
            isNaturalLandscape = true
        )
        assertEquals(listOf(ScreenOrientation.LANDSCAPE, ScreenOrientation.PORTRAIT), forceFixedCalls)
    }

    @Test
    fun selfHeal_recoversFromStuckPausedScreenOffAndStaleExternalCameraBusy() = runTest {
        var probeCount = 0
        val preconditions = FakePreconditions(interactive = true, keyguardLocked = false, cameraAvailable = true)
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCount++
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 100L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 90f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.LANDSCAPE,
                        detection = sampleFace(),
                        residualRollDeg = 1.5f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = applier(),
            preconditions = preconditions,
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(AppSettings(postSettleRecheckEnabled = false, cooldownMs = 400L))
        fsm.start(ScreenOrientation.PORTRAIT)

        // 1. Screen turns off -> PAUSED_SCREEN_OFF. Then screen wakes unlocked WITHOUT USER_PRESENT!
        fsm.onScreenOff()
        assertEquals(ServiceState.PAUSED_SCREEN_OFF, fsm.state.value)
        preconditions.interactive = true
        preconditions.keyguardLocked = false

        // Self-heal recovers cleanly on checkHealthSelfHeal() AND on motion
        assertTrue(fsm.checkHealthSelfHeal())
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)

        // 2. Simulate dropped CameraAvailabilityCallback release: externalCameraBusy stuck true
        //    even though live preconditions report front camera is free!
        fsm.onExternalCameraBusyChanged(busy = true)
        preconditions.cameraAvailable = true

        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(500L)
        runCurrent()

        assertEquals("Stale externalCameraBusy must self-heal and allow probe", 1, probeCount)
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
    }

    @Test
    fun probeHardTimeout_recoversBackToIdleMonitoringInsteadOfFreezing() = runTest {
        var callIndex = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                callIndex++
                if (callIndex == 1) {
                    // Simulate hung Camera2 HAL or stalled inference that never returns
                    kotlinx.coroutines.delay(20_000L)
                }
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 120L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 90f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.LANDSCAPE,
                        detection = sampleFace(),
                        residualRollDeg = 2f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = applier(),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(AppSettings(postSettleRecheckEnabled = false, cooldownMs = 500L))
        fsm.start(ScreenOrientation.PORTRAIT)

        // First motion triggers hung probe -> must time out at 6500ms + 500ms cooldown = 7000ms
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(7_500L)
        runCurrent()

        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
        assertTrue(
            "Hung probe must record Failed timeout outcome, got ${fsm.lastReport.value?.outcome}",
            fsm.lastReport.value?.outcome is ProbeOutcome.Failed
        )

        // Second motion MUST succeed normally instead of staying frozen!
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(2, callIndex)
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
    }

    @Test
    fun globalMode_enteringAndLeavingFollowRotateyes_doesNotYieldOrFlashSystem() = runTest {
        val actions = mutableListOf<String>()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(ScreenOrientation.LANDSCAPE) },
            rotationApplier = applier(
                onApply = { actions += "ai-${it.degrees}" },
                onYield = { actions += "yield" }
            ),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                perAppRules = mapOf("reader" to AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES)),
                gravityAlignedPassThroughEnabled = false,
                postSettleRecheckEnabled = false
            ),
            restrictToFaceRules = false
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onForegroundAppChanged("other", false)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        actions.clear()

        // Entering and leaving an explicit FOLLOW_ROTATEYES app while GLOBAL mode is already active
        // must never yield back to system auto-rotate and flash the screen.
        fsm.onForegroundAppChanged("reader", false)
        runCurrent()
        fsm.onForegroundAppChanged("other", false)
        runCurrent()

        assertFalse("GLOBAL mode must not yield on FOLLOW_ROTATEYES transitions: $actions", "yield" in actions)
        assertEquals(EffectiveForegroundOverride.None, fsm.activeForegroundOverride.value)
    }

    @Test
    fun splashToGameSamePackageReassert_resetsFixedGuardBackoffImmediately() = runTest {
        var display = ScreenOrientation.PORTRAIT
        val actions = mutableListOf<String>()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { error("Fixed rule must not probe camera") },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) { actions += "ai-${orientation.degrees}" }
                override fun applyForceFixedOrientation(orientation: ScreenOrientation) { actions += "fixed-${orientation.degrees}" }
                override fun reassertForceFixedOrientation(orientation: ScreenOrientation) { actions += "reassert-${orientation.degrees}" }
                override fun needsForceFixedReassert(orientation: ScreenOrientation) = display != orientation
                override fun yieldToSystem() { actions += "yield" }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { display }
        )
        fsm.updateSettings(
            AppSettings(perAppRules = mapOf("game" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT))),
            restrictToFaceRules = false
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onForegroundAppChanged("game", false)
        // Exhaust splash-screen retries (display stubbornly stays PORTRAIT).
        advanceTimeBy(1_500L)
        runCurrent()
        val countAfterSplashBackoff = actions.count { it == "reassert-270" }
        assertTrue(countAfterSplashBackoff >= 1)

        // Display hint during backoff is suppressed, but a real Splash -> GameActivity transition
        // (same-package onForegroundAppChanged) MUST immediately clear backoff and reassert!
        fsm.onForegroundAppChanged("game", false)
        advanceTimeBy(200L)
        runCurrent()
        assertTrue(
            "Same-package Splash->GameActivity transition must trigger fresh reassert: $actions",
            actions.count { it == "reassert-270" } > countAfterSplashBackoff
        )
    }

    @Test
    fun standbyMode_fixedGameToRecents_preservesCoherentOverlayWithdraw() = runTest {
        val calls = RecentsApplier()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { error("No probe expected") },
            rotationApplier = calls,
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(perAppRules = mapOf("game" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT))),
            restrictToFaceRules = true
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        calls.actions.clear()

        fsm.onForegroundAppChanged("game", false)
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.RECENTS_OVERVIEW)
        assertEquals(listOf("fixed-270", "withdraw"), calls.actions)

        // Leaving Recents to Home Desktop finishes cleanup cleanly.
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.HOME_DESKTOP)
        assertEquals("release", calls.actions.last())
    }

    @Test
    fun globalMode_forceFixedToFollowRotateyes_withdrawsFixedOverlayImmediately() = runTest {
        val calls = RecentsApplier()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(ScreenOrientation.PORTRAIT) },
            rotationApplier = calls,
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                perAppRules = mapOf(
                    "game" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT),
                    "reader" to AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES)
                ),
                gravityAlignedPassThroughEnabled = false,
                postSettleRecheckEnabled = false
            ),
            restrictToFaceRules = false
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onForegroundAppChanged("other", false)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        calls.actions.clear()

        fsm.onForegroundAppChanged("game", false)
        runCurrent()
        assertEquals(listOf("fixed-270"), calls.actions)
        calls.actions.clear()

        // Directly switching from ForceFixed -> FOLLOW_ROTATEYES in GLOBAL mode must drop the fixed overlay.
        fsm.onForegroundAppChanged("reader", false)
        runCurrent()
        assertEquals(EffectiveForegroundOverride.None, fsm.activeForegroundOverride.value)
        assertTrue(
            "Expected AI/release call to withdraw ForceFixed overlay on FOLLOW_ROTATEYES entry: ${calls.actions}",
            calls.actions.any { it.startsWith("ai-") || it == "release" }
        )
    }

    @Test
    fun standbyMode_lockDesktopAndRecentsPolicy_doesNotLockRecentsToNatural() = runTest {
        val calls = RecentsApplier()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { error("No probe expected") },
            rotationApplier = calls,
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                outerLauncherPolicy = OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS,
                perAppRules = mapOf("game" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT))
            ),
            restrictToFaceRules = true
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        calls.actions.clear()

        fsm.onForegroundAppChanged("game", false)
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.RECENTS_OVERVIEW)
        assertEquals(
            "RULES standby must yield rather than force-lock Recents to 0°",
            listOf("fixed-270", "release"),
            calls.actions
        )
    }

    @Test
    fun explicitFollowRotateyes_forcesOverlayWithoutPassThrough_andWithdrawsOnExit() = runTest {
        val actions = mutableListOf<String>()
        var liveDisplay = ScreenOrientation.PORTRAIT
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(ScreenOrientation.LANDSCAPE) },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) { actions += "ai-${orientation.degrees}" }
                override fun applyForceFaceOrientation(orientation: ScreenOrientation) { actions += "force-face-${orientation.degrees}" }
                override fun reapplyForceFaceOrientation(actualCurrent: ScreenOrientation, desired: ScreenOrientation) {
                    actions += "reapply-face-${desired.degrees}"
                }
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    actions += "pass-${alignedOrientation.degrees}"
                }
                override fun withdrawForcedOverlay() { actions += "withdraw" }
                override fun suspendForLauncher(lockNatural: Boolean, coherentOrientation: ScreenOrientation?) {
                    actions += "launcher"
                }
                override fun yieldToSystem() { actions += "yield" }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { liveDisplay }
        )
        fsm.updateSettings(
            AppSettings(
                perAppRules = mapOf("com.tencent.mm" to AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES)),
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = false
            ),
            restrictToFaceRules = false
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onForegroundAppChanged("com.tencent.mm", false)
        fsm.onLiveGravitySample(0f, false, ScreenOrientation.LANDSCAPE)
        runCurrent()

        // Even when Face == Gravity, explicit FOLLOW_ROTATEYES must force overlay & never pass-through!
        assertTrue(fsm.isExplicitFaceRuleActive)
        assertFalse(fsm.isGravityPassThroughActive.value)
        assertTrue("Expected force-face-90 in $actions", "force-face-90" in actions)
        assertFalse("Explicit FOLLOW_ROTATEYES must not drop to pass-through: $actions", actions.any { it.startsWith("pass-") })

        // Same-package Activity switch that fights back against verified LANDSCAPE triggers immediate reapply!
        actions.clear()
        liveDisplay = ScreenOrientation.PORTRAIT
        fsm.onForegroundAppChanged("com.tencent.mm", false)
        assertTrue("Expected reapply-face-90 on fightback: $actions", "reapply-face-90" in actions)

        // Switching to an unconfigured DEFAULT app immediately withdraws the forced overlay without flashing yield!
        actions.clear()
        liveDisplay = ScreenOrientation.LANDSCAPE
        fsm.onForegroundAppChanged("com.android.settings", false)
        assertFalse(fsm.isExplicitFaceRuleActive)
        assertFalse("GLOBAL exit to DEFAULT must not yield: $actions", "yield" in actions)
        assertTrue(
            "Expected withdraw or pass-through when leaving FOLLOW_ROTATEYES to DEFAULT: $actions",
            "withdraw" in actions || "pass-90" in actions
        )
    }

    @Test
    fun explicitSystemNativeRule_callsForceSystemControl_andReassertsOnDisplayChange() = runTest {
        val actions = mutableListOf<String>()
        var controlDrifted = false
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { error("No face probe expected for SYSTEM_NATIVE") },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) { actions += "ai-${orientation.degrees}" }
                override fun forceSystemControl() { actions += "sys-ctrl" }
                override fun needsForceSystemControlReassert(): Boolean = controlDrifted
                override fun suspendForLauncher(lockNatural: Boolean, coherentOrientation: ScreenOrientation?) {
                    actions += "launcher"
                }
                override fun yieldToSystem() { actions += "yield" }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                perAppRules = mapOf("com.miHoYo.Yuanshen" to AppScreenRules(AppRotationRule.SYSTEM_NATIVE))
            ),
            restrictToFaceRules = true
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        actions.clear()

        // Unconfigured app in RULES standby resolves to passive SystemNative -> pure yield, NEVER sys-ctrl!
        fsm.onForegroundAppChanged("com.other.app", false)
        assertEquals(EffectiveForegroundOverride.SystemNative, fsm.activeForegroundOverride.value)
        assertFalse("Unconfigured app must not invoke forceSystemControl: $actions", "sys-ctrl" in actions)
        actions.clear()

        // Explicit SYSTEM_NATIVE app resolves to ForceSystemControl -> calls forceSystemControl()!
        fsm.onForegroundAppChanged("com.miHoYo.Yuanshen", false)
        assertEquals(EffectiveForegroundOverride.ForceSystemControl, fsm.activeForegroundOverride.value)
        assertEquals(listOf("sys-ctrl"), actions)

        // When overlay already matches, same-package window / display hints do NOT spam redundant calls.
        actions.clear()
        fsm.onDisplayChangeHint()
        assertTrue("Expected zero redundant sys-ctrl calls when already matched: $actions", actions.isEmpty())

        // When display/overlay drifts away from Control Center state, onDisplayChangeHint reasserts immediately!
        controlDrifted = true
        fsm.onDisplayChangeHint()
        assertEquals(listOf("sys-ctrl"), actions)

        // Exiting to Home Desktop withdraws cleanly via yieldToSystem()!
        actions.clear()
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.HOME_DESKTOP)
        assertEquals(EffectiveForegroundOverride.SystemNative, fsm.activeForegroundOverride.value)
        assertEquals(listOf("yield"), actions)
    }

    @Test
    fun explicitGravitySensorRule_enforcesSensorAutoRotate_andRestoresOnHome() = runTest {
        val actions = mutableListOf<String>()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { error("No face probe expected for SYSTEM_AUTO_ROTATE") },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) { actions += "ai-${orientation.degrees}" }
                override fun forceSystemAutoRotate() { actions += "force-gravity" }
                override fun suspendForLauncher(lockNatural: Boolean, coherentOrientation: ScreenOrientation?) {
                    actions += "launcher"
                }
                override fun yieldToSystem() { actions += "yield" }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                perAppRules = mapOf("tv.danmaku.bili" to AppScreenRules(AppRotationRule.SYSTEM_AUTO_ROTATE))
            ),
            restrictToFaceRules = false
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        actions.clear()

        fsm.onForegroundAppChanged("tv.danmaku.bili", false)
        assertEquals(EffectiveForegroundOverride.ForceSystemAutoRotate, fsm.activeForegroundOverride.value)
        assertEquals("依据重力传感器", fsm.activeForegroundOverride.value.shortLabelZh())
        assertEquals(listOf("force-gravity"), actions)

        actions.clear()
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.HOME_DESKTOP)
        assertTrue("Leaving gravity rule to Home must withdraw overlay: $actions", "yield" in actions || "launcher" in actions)
    }

    @Test
    fun landscapeOnlyGameCoarseMode_ignoresGripJitterAndPortraitTilt_stillTriggers180FlipAndPitchNudge() = runTest {
        val reasons = mutableListOf<TriggerReason>()
        var liveDisplay = ScreenOrientation.LANDSCAPE
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 120L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 90f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.REVERSE_LANDSCAPE,
                        detection = sampleFace(),
                        residualRollDeg = 2f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 180
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    liveDisplay = orientation
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { liveDisplay }
        )
        fsm.updateSettings(
            AppSettings(
                outerRotationEngine = dev.rotateyes.core.model.OuterRotationEngine.SYSTEM_COHERENT,
                postSettleRecheckEnabled = true,
                cooldownMs = 500L,
                settleConfirmDelayMs = 1500L
            )
        )
        fsm.start(
            initialOrientation = ScreenOrientation.PORTRAIT,
            initialFoldProfile = dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB,
            initialIsNaturalLandscape = false,
            initialIsLargeScreen = false
        )

        // Enter manifest landscape-only game (e.g. Genshin Impact) with live display already LANDSCAPE
        fsm.onForegroundAppChanged(
            packageName = "com.miHoYo.Yuanshen",
            windowCategory = WindowCategory.NORMAL_APP,
            manifestLandscapeOnly = true
        )
        assertTrue("Expected landscape coarse mode active", fsm.isLandscapeCoarseMotionActive)

        // 1. Small 45° grip jitter while gaming -> 0 probes!
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 45f,
                peakExcursionDeg = 55f,
                pitchDeltaDeg = 15f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertTrue("Small gaming jitter must trigger 0 probes, got $reasons", reasons.isEmpty())

        // 2. Tilting 60° toward PORTRAIT crosses gravity bucket -> game cannot go portrait, so 0 probes!
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 60f,
                peakExcursionDeg = 68f,
                pitchDeltaDeg = 25f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertTrue("Tilting toward portrait in a landscape-only game must trigger 0 probes, got $reasons", reasons.isEmpty())

        // 3. Full 180° flip (LANDSCAPE -> REVERSE_LANDSCAPE) triggers immediately with NO redundant confirm recheck!
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.REVERSE_LANDSCAPE,
                delta3DDeg = 165f,
                peakExcursionDeg = 170f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(5000L)
        runCurrent()
        assertEquals(
            "180° flip must trigger exactly 1 POSTURE_SETTLED probe with no redundant confirmation probe",
            listOf(TriggerReason.POSTURE_SETTLED),
            reasons
        )
        assertEquals(ScreenOrientation.REVERSE_LANDSCAPE, liveDisplay)

        // 4. "把手机顶一下" Pitch-Nudge still triggers immediately anytime during gameplay!
        fsm.onMotionEvent(
            MotionEvent.PitchNudge(
                proposedGravity = ScreenOrientation.REVERSE_LANDSCAPE,
                detection = dev.rotateyes.core.motion.PitchNudgeDetection(
                    axis = dev.rotateyes.core.motion.PitchNudgeAxis.Y_POS,
                    pitchAngleDeg = 16f,
                    peakSpeedDegPerSec = 140f,
                    offAxisDeg = 2f,
                    axisPurity = 0.92f
                ),
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals(listOf(TriggerReason.POSTURE_SETTLED, TriggerReason.PITCH_NUDGE), reasons)
    }

    @Test
    fun landscapeOnlyCoarseMode_exitsImmediatelyOnSafetyGuardChangesAndSamePkgActivitySwitch() = runTest {
        var probeCount = 0
        var liveDisplay = ScreenOrientation.LANDSCAPE
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probeCount++
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 100L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 90f,
                    usedLowLightBoost = false,
                    outcome = ProbeOutcome.FaceMatched(
                        orientation = ScreenOrientation.LANDSCAPE,
                        detection = sampleFace(),
                        residualRollDeg = 2f,
                        probePassIndex = 0,
                        rotatedWidth = 240,
                        rotatedHeight = 180,
                        cwRotateDeg = 0
                    )
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) = Unit
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { liveDisplay }
        )
        fsm.updateSettings(
            AppSettings(
                outerRotationEngine = dev.rotateyes.core.model.OuterRotationEngine.SYSTEM_COHERENT,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        fsm.start(
            initialOrientation = ScreenOrientation.LANDSCAPE,
            initialFoldProfile = dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB,
            initialIsNaturalLandscape = false,
            initialIsLargeScreen = false
        )

        // Portrait SplashActivity enters first -> coarse mode OFF
        fsm.onForegroundAppChanged("com.miHoYo.Yuanshen", WindowCategory.NORMAL_APP, manifestLandscapeOnly = false)
        assertFalse(fsm.isLandscapeCoarseMotionActive)

        // Same-package transition to landscape MainGameActivity -> coarse mode ON!
        fsm.onForegroundActivityOrientationChanged("com.miHoYo.Yuanshen", manifestLandscapeOnly = true)
        assertTrue(fsm.isLandscapeCoarseMotionActive)

        // Guard 4: live display dynamically switches to PORTRAIT -> coarse mode OFF immediately!
        liveDisplay = ScreenOrientation.PORTRAIT
        assertFalse(fsm.isLandscapeCoarseMotionActive)
        liveDisplay = ScreenOrientation.LANDSCAPE
        assertTrue(fsm.isLandscapeCoarseMotionActive)

        // Guard 1: OVERLAY_APP_ONLY disables coarse mode
        fsm.updateSettings(
            AppSettings(
                outerRotationEngine = dev.rotateyes.core.model.OuterRotationEngine.OVERLAY_APP_ONLY,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        assertFalse(fsm.isLandscapeCoarseMotionActive)

        // Guard 1: explicit per-app FOLLOW_ROTATEYES disables coarse mode
        fsm.updateSettings(
            AppSettings(
                outerRotationEngine = dev.rotateyes.core.model.OuterRotationEngine.SYSTEM_COHERENT,
                perAppRules = mapOf("com.miHoYo.Yuanshen" to AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES)),
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        assertFalse(fsm.isLandscapeCoarseMotionActive)

        // Restore DEFAULT rule + SYSTEM_COHERENT -> coarse mode ON again
        fsm.updateSettings(
            AppSettings(
                outerRotationEngine = dev.rotateyes.core.model.OuterRotationEngine.SYSTEM_COHERENT,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        assertTrue(fsm.isLandscapeCoarseMotionActive)

        // Guard 2: unfolding to INNER_UNFOLDED disables coarse mode
        fsm.onFoldProfileChanged(
            newProfile = dev.rotateyes.core.model.DisplayFoldProfile.INNER_UNFOLDED,
            liveOrientation = ScreenOrientation.LANDSCAPE,
            isNaturalLandscape = false,
            isLargeScreen = true
        )
        assertFalse(fsm.isLandscapeCoarseMotionActive)

        // Fold back to OUTER_OR_SLAB -> coarse mode ON, then leave game to WeChat -> normal 35° shift triggers!
        fsm.onFoldProfileChanged(
            newProfile = dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB,
            liveOrientation = ScreenOrientation.LANDSCAPE,
            isNaturalLandscape = false,
            isLargeScreen = false
        )
        advanceTimeBy(1500L)
        runCurrent()
        assertTrue(fsm.isLandscapeCoarseMotionActive)

        val probesBeforeLeave = probeCount
        fsm.onForegroundAppChanged("com.tencent.mm", WindowCategory.NORMAL_APP, manifestLandscapeOnly = false)
        assertFalse(fsm.isLandscapeCoarseMotionActive)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 35f,
                peakExcursionDeg = 35f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals("Normal sensitivity must restore immediately after leaving the game", probesBeforeLeave + 1, probeCount)
    }

    @Test
    fun v0810_sideLyingWeChatPortraitApp_suppressesSameBucketFidget_butTriggersSitUpAndPhotoViewer() = runTest {
        var probes = 0
        var passThroughEnabled = 0
        var liveDisplay = ScreenOrientation.PORTRAIT
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probes++
                matched(ScreenOrientation.PORTRAIT)
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) { liveDisplay = orientation }
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    passThroughEnabled++
                    liveDisplay = alignedOrientation
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { liveDisplay }
        )
        fsm.updateSettings(AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE, cooldownMs = 600L))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onForegroundAppChanged("com.tencent.mm", WindowCategory.NORMAL_APP, ManifestOrientationClass.PORTRAIT_ONLY)
        assertEquals("竖屏降噪", fsm.currentSceneDiagnosticTag())

        // 1. User lies down on side (gravity crosses to LANDSCAPE) -> MUST probe & lock PORTRAIT!
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 5f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(3000L)
        runCurrent()
        val probesAfterLieDown = probes
        assertTrue("Initial lie-down cross-bucket must probe", probesAfterLieDown >= 1)

        // 2. While side-lying in WeChat chat (live 0° PORTRAIT, Face != Gravity), 35° same-bucket fidget -> 0 camera wakes!
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 35f,
                peakExcursionDeg = 40f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals("Side-lying same-bucket micro-sway in portrait-declared WeChat must skip camera", probesAfterLieDown, probes)

        // 3. User opens a landscape photo viewer (FLEXIBLE Activity in WeChat) -> immediate full sensitivity!
        fsm.onForegroundActivityOrientationChanged("com.tencent.mm", ManifestOrientationClass.FLEXIBLE)
        assertNull(fsm.currentSceneDiagnosticTag())
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 35f,
                peakExcursionDeg = 40f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(3000L)
        runCurrent()
        assertTrue("Switching to FLEXIBLE photo viewer must immediately restore full sensitivity", probes > probesAfterLieDown)

        // 4. Back in portrait chat, user sits up (gravity crosses back to PORTRAIT) -> triggers and restores AUTO=1!
        fsm.onForegroundActivityOrientationChanged("com.tencent.mm", ManifestOrientationClass.PORTRAIT_ONLY)
        val probesBeforeSitUp = probes
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 5f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals("Sitting up cross-bucket must probe and restore pass-through", probesBeforeSitUp + 1, probes)
        assertTrue("Sitting up into Face==Gravity should enable native pass-through", passThroughEnabled >= 1)
    }

    @Test
    fun v0810_tier3PureUprightPitchAndBounceBack_skipCameraAndResumePassThrough_whileSidewaysRollTriggers() = runTest {
        var probes = 0
        var anchorAcks = 0
        var passThroughCalls = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probes++
                matched(ScreenOrientation.PORTRAIT)
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {}
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    passThroughCalls++
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.onAnchorAcknowledged = { anchorAcks++ }
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                gravityAlignedPassThroughEnabled = true,
                cooldownMs = 500L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // Establish verified upright PORTRAIT with native pass-through active
        fsm.onLiveGravitySample(tiltFromCurrentDeg = 2f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT)
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(1, probes)
        assertTrue(fsm.isGravityPassThroughActive.value)
        val initialPassThroughCalls = passThroughCalls
        val initialAnchors = anchorAcks

        // 1. Brief bounce-back (pre-locks at 28° then returns upright at 6° and settles) -> 0 camera wakes & auto-resumes AUTO=1!
        fsm.onLiveGravitySample(tiltFromCurrentDeg = 28f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 28f)
        assertFalse(fsm.isGravityPassThroughActive.value)
        fsm.onLiveGravitySample(tiltFromCurrentDeg = 6f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 6f)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 6f,
                peakExcursionDeg = 38f,
                pitchDeltaDeg = 4f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals("Bounce-back must not wake camera under Tier 3", 1, probes)
        assertTrue("Pass-through must smoothly resume with 0 camera wakes after bounce-back", fsm.isGravityPassThroughActive.value)
        assertEquals(initialPassThroughCalls + 1, passThroughCalls)

        // 2. Pure upright viewing elevation adjustment (35° 3D, 34° pitch) -> 0 camera wakes + re-anchors!
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 35f,
                peakExcursionDeg = 35f,
                pitchDeltaDeg = 34f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals("Pure upright pitch adjustment must not wake camera under Tier 3", 1, probes)
        assertEquals("Pure pitch skip must re-anchor smoothly", initialAnchors + 1, anchorAcks)

        // 3. Sideways roll (25° 3D, 2° pitch -> nonPitch ≈ 24.9°) -> triggers immediately!
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 25f,
                peakExcursionDeg = 25f,
                pitchDeltaDeg = 2f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals("Sideways roll of 25° must trigger under Tier 3", 2, probes)
    }

    @Test
    fun v0810_crispUprightAlignedTurn_skipsRedundantConfirmOnTiers2To4_butKeepsOnTier5Extreme() = runTest {
        for (tier in listOf(
            SensitivityProfile.BALANCED,
            SensitivityProfile.RESPONSIVE,
            SensitivityProfile.ULTRA_RESPONSIVE,
            SensitivityProfile.EXTREME
        )) {
            val reasons = mutableListOf<TriggerReason>()
            val fsm = RotationStateMachine(
                scope = this,
                probeExecutor = { req ->
                    reasons += req.reason
                    ProbeExecutionResult(
                        sensorOrientationDeg = 270,
                        captureMs = 120L,
                        inferMs = 20L,
                        totalPasses = 2,
                        meanLuma = 120f,
                        usedLowLightBoost = false,
                        outcome = ProbeOutcome.FaceMatched(
                            orientation = ScreenOrientation.LANDSCAPE,
                            detection = sampleFace(),
                            residualRollDeg = 4f,
                            probePassIndex = 0,
                            rotatedWidth = 240,
                            rotatedHeight = 180,
                            cwRotateDeg = 0
                        )
                    )
                },
                rotationApplier = applier(),
                preconditions = FakePreconditions(),
                clockMs = { testScheduler.currentTime }
            )
            fsm.updateSettings(
                AppSettings(
                    sensitivityProfile = tier,
                    postSettleRecheckEnabled = true,
                    cooldownMs = 500L,
                    settleConfirmDelayMs = 1700L
                )
            )
            fsm.start(ScreenOrientation.PORTRAIT)

            fsm.onMotionEvent(
                MotionEvent.Settled(
                    proposedGravity = ScreenOrientation.LANDSCAPE,
                    delta3DDeg = 90f,
                    peakExcursionDeg = 90f,
                    pitchDeltaDeg = 5f,
                    gravityBucketChanged = true,
                    isFaceUpFlat = false,
                    isFaceDownFlat = false,
                    isBedPosture = false
                )
            )
            advanceTimeBy(5000L)
            runCurrent()

            if (tier == SensitivityProfile.EXTREME) {
                assertEquals(
                    "Tier 5 EXTREME should keep full confirmation on 90° upright turn",
                    listOf(TriggerReason.POSTURE_SETTLED, TriggerReason.POST_SETTLE_CONFIRM),
                    reasons
                )
            } else {
                assertEquals(
                    "Tier $tier should skip redundant 2nd confirmation on crisp upright aligned turn",
                    listOf(TriggerReason.POSTURE_SETTLED),
                    reasons
                )
            }
        }
    }

    @Test
    fun v0810_darkBackoff_suppressesFidgetInsideWindow_andBreaksOutImmediatelyOnStructuralTriggerOrAppSwitchOrNudge() = runTest {
        var probes = 0
        var dark = true
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probes++
                if (dark) {
                    ProbeExecutionResult(
                        sensorOrientationDeg = 270,
                        captureMs = 220L,
                        inferMs = 25L,
                        totalPasses = 8,
                        meanLuma = 4f,
                        usedLowLightBoost = true,
                        outcome = ProbeOutcome.NoFaceFound(isDark = true)
                    )
                } else {
                    matched(ScreenOrientation.PORTRAIT)
                }
            },
            rotationApplier = applier(),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE, // darkBackoffMs = 15_000L
                fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM,
                cooldownMs = 600L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // Initial dark probe arms 15s dark backoff
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 80f,
                peakExcursionDeg = 80f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(2000L)
        runCurrent()
        assertEquals(1, probes)
        assertEquals("暗光退避", fsm.currentSceneDiagnosticTag())

        // Non-structural fidget at t = 5s (< 15s) is suppressed!
        advanceTimeBy(3000L)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 32f,
                peakExcursionDeg = 32f,
                pitchDeltaDeg = 5f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals("Fidget inside dark backoff window must not wake camera", 1, probes)

        // Switching to a new app immediately clears dark backoff!
        fsm.onForegroundAppChanged("com.example.bright", WindowCategory.NORMAL_APP, ManifestOrientationClass.FLEXIBLE)
        assertNull(fsm.currentSceneDiagnosticTag())
        dark = false
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 32f,
                peakExcursionDeg = 32f,
                pitchDeltaDeg = 5f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals("App switch must clear dark backoff immediately", 2, probes)

        // Re-arm dark backoff, then verify PitchNudge breaks out instantaneously
        dark = true
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 80f,
                peakExcursionDeg = 80f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(3, probes)
        assertEquals("暗光退避", fsm.currentSceneDiagnosticTag())

        dark = false
        fsm.onMotionEvent(
            MotionEvent.PitchNudge(
                proposedGravity = ScreenOrientation.PORTRAIT,
                detection = PitchNudgeDetection(
                    axis = PitchNudgeAxis.X_POS,
                    pitchAngleDeg = 14f,
                    peakSpeedDegPerSec = 95f,
                    offAxisDeg = 2f,
                    axisPurity = 0.85f
                ),
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals("PitchNudge must break dark backoff immediately", 4, probes)
        assertNull(fsm.currentSceneDiagnosticTag())
    }

    @Test
    fun v0810_pocketPullUnlockDeferral_waitsForSettleOrFallbackCap_whileExtremeFiresImmediately() = runTest {
        val reasons = mutableListOf<TriggerReason>()
        val pre = FakePreconditions()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                matched(ScreenOrientation.PORTRAIT)
            },
            rotationApplier = applier(),
            preconditions = pre,
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE, recheckOnUnlock = true))
        fsm.start(ScreenOrientation.PORTRAIT)

        // 1. Pocket-pull moving unlock: Moving arrives at 60ms, Settled arrives at 320ms -> single UNLOCK_RECHECK at 320ms!
        fsm.onScreenOff()
        fsm.onScreenUnlocked(deferIfMovingDelayMs = 160L)
        advanceTimeBy(60L)
        runCurrent()
        assertTrue("Must not fire mid-air before defer window", reasons.isEmpty())

        fsm.onMotionEvent(MotionEvent.Moving(ScreenOrientation.PORTRAIT, 15f, 90f))
        advanceTimeBy(200L) // t = 260ms (> 160ms, < 550ms cap) -> still moving, so still deferred!
        runCurrent()
        assertTrue("Must stay deferred while phone is still moving up from pocket", reasons.isEmpty())

        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 55f,
                peakExcursionDeg = 60f,
                pitchDeltaDeg = 40f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals(listOf(TriggerReason.UNLOCK_RECHECK), reasons)

        // 2. Continuous moving past 550ms hard fallback cap -> fires UNLOCK_RECHECK at 550ms (never starved!)
        reasons.clear()
        fsm.onScreenOff()
        fsm.onScreenUnlocked(deferIfMovingDelayMs = 160L)
        advanceTimeBy(50L)
        fsm.onMotionEvent(MotionEvent.Moving(ScreenOrientation.PORTRAIT, 20f, 80f))
        advanceTimeBy(499L) // total 549ms
        runCurrent()
        assertTrue(reasons.isEmpty())
        advanceTimeBy(2L) // total 551ms -> fallback fires!
        runCurrent()
        assertEquals(listOf(TriggerReason.UNLOCK_RECHECK), reasons)

        // 3. Stationary unlock -> fires cleanly at 160ms
        reasons.clear()
        fsm.onScreenOff()
        fsm.onScreenUnlocked(deferIfMovingDelayMs = 160L)
        advanceTimeBy(159L)
        runCurrent()
        assertTrue(reasons.isEmpty())
        advanceTimeBy(2L)
        runCurrent()
        assertEquals(listOf(TriggerReason.UNLOCK_RECHECK), reasons)

        // 4. Tier 5 EXTREME disables unlock deferral -> fires at 0ms immediately
        reasons.clear()
        fsm.updateSettings(AppSettings(sensitivityProfile = SensitivityProfile.EXTREME, recheckOnUnlock = true))
        fsm.onScreenOff()
        fsm.onScreenUnlocked(deferIfMovingDelayMs = 160L)
        runCurrent()
        assertEquals(listOf(TriggerReason.UNLOCK_RECHECK), reasons)
    }

    @Test
    fun v0810_externalCameraRelease_skipsRedundantStationaryProbeAndRestoresPassThrough_butProbesIfMovedOrExtreme() = runTest {
        val reasons = mutableListOf<TriggerReason>()
        var passThroughCalls = 0
        val pre = FakePreconditions()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                matched(ScreenOrientation.PORTRAIT)
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {}
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    passThroughCalls++
                }
            },
            preconditions = pre,
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                cameraBusyPolicy = CameraBusyPolicy.KEEP_LAST_ORIENTATION,
                gravityAlignedPassThroughEnabled = true
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // Calibrate first so hasAppliedControl == true and pass-through is active
        fsm.onLiveGravitySample(2f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT)
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(listOf(TriggerReason.SERVICE_STARTED), reasons)
        assertTrue(fsm.isGravityPassThroughActive.value)
        val ptBeforeBusy = passThroughCalls

        // 1. Stationary QR scan under KEEP_LAST_ORIENTATION -> skips redundant probe and restores AUTO=1!
        reasons.clear()
        pre.cameraAvailable = false
        fsm.onExternalCameraBusyChanged(busy = true, proposedGravity = ScreenOrientation.PORTRAIT)
        assertFalse(fsm.isGravityPassThroughActive.value)
        pre.cameraAvailable = true
        fsm.onExternalCameraBusyChanged(busy = false, proposedGravity = ScreenOrientation.PORTRAIT)
        advanceTimeBy(1000L)
        runCurrent()
        assertTrue("Stationary camera release under KEEP_LAST_ORIENTATION should skip redundant probe", reasons.isEmpty())
        assertTrue("Pass-through should smoothly restore without opening camera", fsm.isGravityPassThroughActive.value)
        assertEquals(ptBeforeBusy + 1, passThroughCalls)

        // 2. Phone moved while external camera was busy -> MUST schedule CAMERA_RELEASED_RECHECK!
        pre.cameraAvailable = false
        fsm.onExternalCameraBusyChanged(busy = true, proposedGravity = ScreenOrientation.PORTRAIT)
        fsm.onMotionEvent(MotionEvent.Moving(ScreenOrientation.LANDSCAPE, 45f, 80f))
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                pitchDeltaDeg = 5f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        pre.cameraAvailable = true
        fsm.onExternalCameraBusyChanged(busy = false, proposedGravity = ScreenOrientation.LANDSCAPE)
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(listOf(TriggerReason.CAMERA_RELEASED_RECHECK), reasons)

        // 3. Tier 5 EXTREME always runs CAMERA_RELEASED_RECHECK even when stationary
        reasons.clear()
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.EXTREME,
                cameraBusyPolicy = CameraBusyPolicy.KEEP_LAST_ORIENTATION
            )
        )
        pre.cameraAvailable = false
        fsm.onExternalCameraBusyChanged(busy = true, proposedGravity = ScreenOrientation.PORTRAIT)
        pre.cameraAvailable = true
        fsm.onExternalCameraBusyChanged(busy = false, proposedGravity = ScreenOrientation.PORTRAIT)
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(listOf(TriggerReason.CAMERA_RELEASED_RECHECK), reasons)
    }

    @Test
    fun v0810_appRuleCameraBusyInGlobalMode_stillRecoversWhenStationaryUnderKeepLastOrientation() = runTest {
        val reasons = mutableListOf<TriggerReason>()
        val pre = FakePreconditions()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                matched(ScreenOrientation.PORTRAIT)
            },
            rotationApplier = applier(),
            preconditions = pre,
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                cameraBusyPolicy = CameraBusyPolicy.KEEP_LAST_ORIENTATION,
                perAppRules = mapOf("com.example.reader" to AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES))
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // Prior app already calibrated -> hasAppliedControl == true
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT)
        advanceTimeBy(1000L)
        runCurrent()
        reasons.clear()

        // Switch into FOLLOW_ROTATEYES app while Camera2 is transiently busy (without onExternalCameraBusyChanged(true))
        pre.cameraAvailable = false
        fsm.onForegroundAppChanged("com.example.reader", WindowCategory.NORMAL_APP)
        runCurrent()
        assertTrue(reasons.isEmpty())

        // Camera becomes available while phone stays stationary -> MUST still run CAMERA_RELEASED_RECHECK!
        pre.cameraAvailable = true
        assertTrue(fsm.onCameraAvailableHint())
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(listOf(TriggerReason.CAMERA_RELEASED_RECHECK), reasons)
    }

    @Test
    fun cameraRecoveryWaitsForBothReleaseDelayAndSettlementWithoutRepeating() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        for (alreadyMoving in listOf(false, true)) for (settleAt in listOf(300L, 600L)) {
            val pre = FakePreconditions(cameraAvailable = false)
            val calls = mutableListOf<Pair<TriggerReason, Long>>()
            val fsm = RotationStateMachine(this, {
                calls += it.reason to testScheduler.currentTime
                matched(upright)
            }, applier(), pre, { testScheduler.currentTime })
            fsm.start(upright)
            fsm.onExternalCameraBusyChanged(true, upright)
            val movement = MotionEvent.Moving(upright, 75f, 12f)
            if (alreadyMoving) fsm.onMotionEvent(movement)
            val releasedAt = testScheduler.currentTime
            pre.cameraAvailable = true
            fsm.onExternalCameraBusyChanged(false, upright)
            advanceTimeBy(50)
            fsm.onMotionEvent(movement)
            advanceTimeBy(settleAt - 50)
            assertTrue(calls.isEmpty())
            fsm.onMotionEvent(MotionEvent.Settled(upright, 1f, 12f, 0f, false, false, false, false))
            advanceTimeBy(5_000)
            assertEquals(listOf(TriggerReason.CAMERA_RELEASED_RECHECK to releasedAt + maxOf(450L, settleAt)), calls)
            assertFalse(fsm.isYieldedToSystem.value)
            assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
            fsm.stop()
        }
    }

    @Test
    fun releaseDuringMovementMergesWithFreshCalibrationOrStopsWhenControlChanges() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        val sideways = ScreenOrientation.LANDSCAPE
        val config = AppSettings(serviceDesiredEnabled = true,
            perAppRules = mapOf("fixed" to AppScreenRules(AppRotationRule.FORCE_PORTRAIT)))
        val cases = mapOf(
            "turn" to TriggerReason.POSTURE_SETTLED,
            "restart" to TriggerReason.CAMERA_RELEASED_RECHECK,
            "reoccupied" to TriggerReason.CAMERA_RELEASED_RECHECK,
            "fold" to TriggerReason.FOLD_STATE_CHANGED,
            "unlock" to TriggerReason.UNLOCK_RECHECK,
            "fixed" to null, "paused" to null, "off" to null, "stop" to null
        )
        for ((event, expected) in cases) {
            val pre = FakePreconditions(cameraAvailable = false)
            val calls = mutableListOf<TriggerReason>()
            val fsm = RotationStateMachine(this, {
                calls += it.reason
                matched(it.proposedGravityOrientation ?: upright)
            }, applier(), pre, { testScheduler.currentTime })
            fsm.updateSettings(config)
            fsm.start(upright)
            fsm.onExternalCameraBusyChanged(true, upright)
            if (event == "unlock") {
                fsm.onScreenOff()
                fsm.onScreenUnlocked(deferIfMovingDelayMs = 220)
                advanceTimeBy(600)
            }
            fsm.onMotionEvent(MotionEvent.Moving(upright, 75f, 12f))
            pre.cameraAvailable = true
            fsm.onExternalCameraBusyChanged(false, upright)
            val small = MotionEvent.Settled(upright, 1f, 12f, 0f, false, false, false, false)
            when (event) {
                "turn" -> fsm.onMotionEvent(MotionEvent.Settled(sideways, 90f, 90f, 1f, true, false, false, false))
                "restart" -> fsm.onMotionStreamRestarted()
                "reoccupied" -> {
                    fsm.onMotionEvent(small)
                    pre.cameraAvailable = false
                    advanceTimeBy(900)
                    assertTrue(calls.isEmpty())
                    pre.cameraAvailable = true
                    assertTrue(fsm.onCameraAvailableHint())
                }
                "fold" -> fsm.onFoldProfileChanged(DisplayFoldProfile.INNER_UNFOLDED, upright)
                "unlock" -> fsm.onMotionEvent(small)
                "fixed" -> {
                    fsm.onForegroundAppChanged("fixed", false)
                    fsm.onForegroundAppChanged("normal", false)
                    fsm.onMotionEvent(small)
                }
                "paused" -> {
                    val pause = config.copy(powerSaveModePolicy = PowerSaveModePolicy.PAUSE_GLOBAL)
                    val effective = PowerSavePolicyResolver.resolve(pause, true).effectiveSettings
                    fsm.updateSettings(effective, restrictToFaceRules = !effective.serviceDesiredEnabled)
                    fsm.updateSettings(config)
                    fsm.onMotionEvent(small)
                }
                "off" -> fsm.onScreenOff()
                "stop" -> fsm.stop()
            }
            advanceTimeBy(5_000)
            assertEquals(event, listOfNotNull(expected), calls)
            fsm.stop()
        }
    }

    @Test
    fun timedCalibrationUsesFreshSignedGravityAtCaptureAndStillAppliesARealFace() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        val starts = mapOf(
            TriggerReason.UNLOCK_RECHECK to 220L,
            TriggerReason.FOLD_STATE_CHANGED to 550L,
            TriggerReason.CAMERA_RELEASED_RECHECK to 450L
        )
        for ((reason, delayMs) in starts) for (pose in listOf("desk", "overhead", "unknown", "stale", "face")) {
            val calls = mutableListOf<TriggerReason>()
            val desk = DeskEvidence()
            val fsm = RotationStateMachine(this, {
                calls += it.reason
                delay(100)
                if (pose == "face" || calls.size == 2) matched(ScreenOrientation.LANDSCAPE)
                else matched().copy(outcome = ProbeOutcome.NoFaceFound(false))
            }, applier(), FakePreconditions(), { testScheduler.currentTime })
            fsm.isFaceUpDesk = { desk.isFresh(testScheduler.currentTime) }
            fsm.start(upright)
            when (reason) {
                TriggerReason.UNLOCK_RECHECK -> {
                    fsm.onScreenOff()
                    fsm.onScreenUnlocked(deferIfMovingDelayMs = delayMs)
                }
                TriggerReason.FOLD_STATE_CHANGED -> fsm.onFoldProfileChanged(DisplayFoldProfile.INNER_UNFOLDED, upright)
                TriggerReason.CAMERA_RELEASED_RECHECK -> {
                    fsm.onExternalCameraBusyChanged(true)
                    fsm.onExternalCameraBusyChanged(false)
                }
                else -> error("unexpected reason")
            }
            if (pose != "unknown") {
                val last = testScheduler.currentTime + if (pose == "stale") 50L else delayMs - 10L
                val z = if (pose == "overhead") -9.81f else 9.81f
                desk.accept(last - 50, true, z)
                desk.accept(last, true, z)
                fsm.onLiveGravitySample(0f, true, null)
            }
            advanceTimeBy(delayMs)
            runCurrent()
            assertEquals(listOf(reason), calls)
            desk.reset()
            advanceTimeBy(5_000)
            if (pose == "desk") {
                assertEquals(listOf(reason), calls)
                assertEquals(upright, fsm.currentOrientation.value)
            } else {
                val expected = if (pose == "face") listOf(reason) else listOf(reason, TriggerReason.POST_SETTLE_RETRY)
                assertEquals("$reason/$pose", expected, calls)
                assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
            }
            fsm.stop()
        }
    }

    @Test
    fun changingPowerOrRecheckSettingsOnlyRetractsIneligibleFollowUps() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        val config = AppSettings(serviceDesiredEnabled = true, powerSaveModePolicy = PowerSaveModePolicy.SWITCH_TO_ECO)
        val eco = PowerSavePolicyResolver.resolve(config, true).effectiveSettings
        for (whenChanged in listOf(300L, 900L)) for (roll in listOf(null, 16f, 20f)) {
            for (next in listOf(eco, config.copy(postSettleRecheckEnabled = false), config.copy(statusNotificationEnabled = true))) {
                val calls = mutableListOf<TriggerReason>()
                val fsm = RotationStateMachine(this, {
                    calls += it.reason
                    val result = matched(upright)
                    if (roll == null) result.copy(outcome = ProbeOutcome.NoFaceFound(false))
                    else result.copy(outcome = (result.outcome as ProbeOutcome.FaceMatched).copy(residualRollDeg = roll))
                }, applier(), FakePreconditions(), { testScheduler.currentTime })
                fsm.updateSettings(config)
                fsm.start(upright)
                fsm.onMotionEvent(MotionEvent.Settled(upright, 32f, 32f, 0f, false, false, false, false))
                advanceTimeBy(whenChanged)
                fsm.updateSettings(next)
                if (next == eco) fsm.onMotionStreamRestarted()
                fsm.updateSettings(config) // Re-enabling cannot revive a retracted request.
                advanceTimeBy(5_000)
                val allowed = next.postSettleRecheckEnabled && (next != eco || roll == 20f)
                assertEquals(if (allowed) 2 else 1, calls.size)
                assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
                fsm.stop()
            }
        }
    }

    @Test
    fun interruptedUnlock_calibratesOnceAfterCameraReleaseEvenWhenStill() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        for (busyAt in listOf(90L, 260L)) for (duration in listOf(60L, 220L)) {
            val pre = FakePreconditions()
            val completed = mutableListOf<TriggerReason>()
            val fsm = RotationStateMachine(this, {
                assertTrue(pre.cameraAvailable)
                delay(100)
                completed += it.reason
                matched(upright)
            }, applier(), pre, { testScheduler.currentTime }, { upright })
            fsm.updateSettings(AppSettings(
                recheckOnUnlock = true,
                cameraBusyPolicy = CameraBusyPolicy.KEEP_LAST_ORIENTATION
            ))
            fsm.start(upright)
            fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, upright)
            advanceTimeBy(1_500)
            assertEquals(listOf(TriggerReason.SERVICE_STARTED), completed)
            completed.clear()
            fsm.onScreenOff()
            fsm.onScreenUnlocked(deferIfMovingDelayMs = 220)
            advanceTimeBy(50)
            fsm.onLiveGravitySample(2f, false, upright)
            advanceTimeBy(busyAt - 50)
            pre.cameraAvailable = false
            fsm.onExternalCameraBusyChanged(true, upright)
            advanceTimeBy(duration)
            assertTrue(completed.isEmpty())
            pre.cameraAvailable = true
            fsm.onExternalCameraBusyChanged(false, upright)
            advanceTimeBy(5_000)
            assertEquals("busy at $busyAt for $duration", listOf(TriggerReason.UNLOCK_RECHECK), completed)
            assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
            fsm.stop()
        }
    }

    @Test
    fun waitingUnlockIsRevokedByScreenOffRuleOrDisabledSetting() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        val config = AppSettings(
            recheckOnUnlock = true,
            cameraBusyPolicy = CameraBusyPolicy.KEEP_LAST_ORIENTATION,
            perAppRules = mapOf("fixed" to AppScreenRules(AppRotationRule.FORCE_PORTRAIT))
        )
        for (revocation in listOf("off", "fixed", "disabled")) {
            val pre = FakePreconditions()
            val requests = mutableListOf<TriggerReason>()
            val fsm = RotationStateMachine(this, { requests += it.reason; matched(upright) },
                applier(), pre, { testScheduler.currentTime }, { upright })
            fsm.updateSettings(config)
            fsm.start(upright)
            fsm.onScreenOff()
            fsm.onScreenUnlocked(deferIfMovingDelayMs = 220)
            advanceTimeBy(90)
            pre.cameraAvailable = false
            fsm.onExternalCameraBusyChanged(true)
            advanceTimeBy(220)
            pre.cameraAvailable = true
            fsm.onExternalCameraBusyChanged(false)
            when (revocation) {
                "off" -> fsm.onScreenOff()
                "fixed" -> fsm.onForegroundAppChanged("fixed", false)
                "disabled" -> fsm.updateSettings(config.copy(recheckOnUnlock = false))
            }
            advanceTimeBy(6_000)
            assertTrue(revocation, requests.isEmpty())
            fsm.stop()
        }
    }

    @Test
    fun staleMissCannotYieldArmBackoffOrRetryButAValidFaceIsReusable() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        val horizontal = ScreenOrientation.LANDSCAPE
        val tilt = MotionEvent.Settled(horizontal, 32f, 32f, 5f, false, false, false, false)
        for (face in listOf(false, true)) for (returnToFirst in listOf(false, true)) {
            val requests = mutableListOf<TriggerReason>()
            val actions = mutableListOf<String>()
            val fsm = RotationStateMachine(this, {
                requests += it.reason
                delay(300)
                if (face || requests.size > 1) matched(horizontal)
                else matched().copy(meanLuma = 4f, outcome = ProbeOutcome.NoFaceFound(true))
            }, applier({ actions += "rotate" }, { actions += "yield" }), FakePreconditions(),
                { testScheduler.currentTime })
            fsm.updateSettings(AppSettings(fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM))
            fsm.start(upright)
            fsm.onForegroundAppChanged("first", false)
            fsm.onMotionEvent(tilt)
            advanceTimeBy(100)
            fsm.onForegroundAppChanged("second", false)
            if (returnToFirst) fsm.onForegroundAppChanged("first", false)
            advanceTimeBy(2_200)
            assertNull(fsm.currentSceneDiagnosticTag())
            assertEquals(listOf(TriggerReason.POSTURE_SETTLED), requests)
            if (!face) {
                assertTrue(actions.isEmpty())
                fsm.onMotionEvent(tilt)
                advanceTimeBy(1_000)
                assertEquals(2, requests.size)
            }
            assertEquals(listOf("rotate"), actions)
            fsm.stop()
        }
    }

    @Test
    fun noFaceRetryDoesNotCrossAppsDuringCooldownOrRetryDelay() = runTest {
        for (switchAt in listOf(300L, 900L, null)) {
            val requests = mutableListOf<TriggerReason>()
            val fsm = RotationStateMachine(this, {
                requests += it.reason
                matched().copy(meanLuma = 80f, outcome = ProbeOutcome.NoFaceFound(false))
            }, applier(), FakePreconditions(), { testScheduler.currentTime })
            fsm.updateSettings(AppSettings(cooldownMs = 600, settleRetryDelayMs = 1_250))
            fsm.start(ScreenOrientation.PORTRAIT)
            fsm.onForegroundAppChanged("first", false)
            fsm.onMotionEvent(MotionEvent.Settled(ScreenOrientation.LANDSCAPE,
                85f, 85f, 2f, true, false, false, false))
            if (switchAt != null) {
                advanceTimeBy(switchAt)
                fsm.onForegroundAppChanged("second", false)
                if (switchAt > 600) assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
                fsm.onForegroundAppChanged("first", false)
            }
            advanceTimeBy(6_000)
            assertEquals(if (switchAt == null) 2 else 1, requests.size)
            assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
            fsm.stop()
        }
    }

    @Test
    fun newSettlementDuringOrdinaryMissDoesNotWaitForCooldownOrYieldOnStaleEvidence() = runTest {
        val requests = mutableListOf<Long>()
        val fsm = RotationStateMachine(this, {
            requests += testScheduler.currentTime
            if (requests.size == 1) {
                delay(160)
                matched().copy(meanLuma = 6f, outcome = ProbeOutcome.NoFaceFound(true))
            } else matched()
        }, applier(onYield = { throw AssertionError("Stale miss yielded") }),
            FakePreconditions(), { testScheduler.currentTime })
        fsm.updateSettings(AppSettings(cooldownMs = 1_000))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        advanceTimeBy(80)
        fsm.onMotionEvent(MotionEvent.Settled(ScreenOrientation.LANDSCAPE, 90f, 90f, 0f, true, false, false, false))
        advanceTimeBy(90)
        assertEquals(listOf(0L, 160L), requests)
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
        assertNull(fsm.currentSceneDiagnosticTag())
        fsm.stop()
    }

    @Test
    fun darkConfirmationCannotUndoRescuedFaceOrSuppressNextMotionButFreshFaceCanCorrect() = runTest {
        for (policy in FallbackPolicy.entries) {
            for (correct in listOf(false, true)) {
                val decisions = mutableListOf<String>()
                val reasons = mutableListOf<TriggerReason>()
                val upright = ScreenOrientation.PORTRAIT
                val gravity = ScreenOrientation.LANDSCAPE
                val fsm = RotationStateMachine(this, { req ->
                    reasons += req.reason
                    if (req.reason == TriggerReason.POST_SETTLE_CONFIRM) {
                        assertTrue(req.rescueConsumed)
                        assertFalse(req.allowDarkRescueBurst)
                        if (correct) matched(gravity) else matched().copy(
                            outcome = ProbeOutcome.NoFaceFound(true), meanLuma = 9f
                        )
                    } else {
                        val result = matched(upright)
                        result.copy(
                            outcome = (result.outcome as ProbeOutcome.FaceMatched).copy(usedDarkRescue = true),
                            meanLuma = 9f, usedDarkRescue = true
                        )
                    }
                }, applier({ decisions += it.name }, { decisions += "yield" }),
                    FakePreconditions(), { testScheduler.currentTime })
                fsm.updateSettings(AppSettings(fallbackPolicy = policy))
                fsm.start(gravity)
                fsm.onMotionEvent(MotionEvent.Settled(gravity, 80f, 80f, 5f, true, false, false, true))
                advanceTimeBy(4_000)
                assertEquals(listOf(TriggerReason.POSTURE_SETTLED, TriggerReason.POST_SETTLE_CONFIRM), reasons)
                assertEquals(if (correct) gravity else upright, fsm.currentOrientation.value)
                assertFalse(fsm.isYieldedToSystem.value)
                assertFalse("yield" in decisions)
                assertNull(fsm.currentSceneDiagnosticTag())
                fsm.stop()
            }
        }
    }

    @Test
    fun nudgeDuringCaptureCoalescesWithoutApplyingTheOldFrameOrSurvivingScreenOff() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        val gesture = MotionEvent.PitchNudge(upright,
            PitchNudgeDetection(PitchNudgeAxis.X_POS, 16f, 120f, 2f, 0.89f), false, false, false)
        for (off in listOf(false, true)) {
            val requests = mutableListOf<TriggerReason>()
            val applied = mutableListOf<ScreenOrientation>()
            var capturing = false
            val fsm = RotationStateMachine(this, {
                assertFalse(capturing)
                capturing = true
                requests += it.reason
                try {
                    delay(300)
                } finally {
                    capturing = false
                }
                matched(if (it.reason == TriggerReason.PITCH_NUDGE) upright else ScreenOrientation.LANDSCAPE)
            }, applier({ applied += it }), FakePreconditions(), { testScheduler.currentTime })
            fsm.updateSettings(AppSettings(cooldownMs = 5_000))
            fsm.start(upright)
            fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
            advanceTimeBy(100)
            repeat(3) { fsm.onMotionEvent(gesture) }
            if (off) fsm.onScreenOff()
            runCurrent()
            assertEquals(if (off) 1 else 2, requests.size)
            advanceTimeBy(800)
            if (off) {
                assertEquals(listOf(TriggerReason.SERVICE_STARTED), requests)
                assertTrue(applied.isEmpty())
            } else {
                assertEquals(listOf(TriggerReason.SERVICE_STARTED, TriggerReason.PITCH_NUDGE), requests)
                assertEquals(listOf(upright), applied)
            }
            fsm.stop()
        }
    }

    @Test
    fun unlockDeferralDoesNotFireOrClobberReportIntoSustainedExternalCameraBusy_andRecoversOnRelease() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        for (busyAtUnlock in listOf(true, false)) {
            val pre = FakePreconditions()
            val requests = mutableListOf<TriggerReason>()
            val fsm = RotationStateMachine(
                this,
                { requests += it.reason; matched(upright) },
                applier(),
                pre,
                { testScheduler.currentTime },
                { upright }
            )
            fsm.updateSettings(AppSettings(recheckOnUnlock = true))
            fsm.start(upright)
            fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, upright)
            advanceTimeBy(1_500)
            assertEquals(listOf(TriggerReason.SERVICE_STARTED), requests)
            assertTrue(fsm.lastReport.value?.outcome is ProbeOutcome.FaceMatched)
            requests.clear()

            fsm.onScreenOff()
            if (busyAtUnlock) {
                pre.cameraAvailable = false
                fsm.onScreenUnlocked(deferIfMovingDelayMs = 220)
            } else {
                fsm.onScreenUnlocked(deferIfMovingDelayMs = 220)
                advanceTimeBy(50)
                pre.cameraAvailable = false
                fsm.onExternalCameraBusyChanged(true, upright)
            }
            val reportDuringBusy = fsm.lastReport.value
            advanceTimeBy(1_000)
            assertTrue("busyAtUnlock=$busyAtUnlock should not launch probe", requests.isEmpty())
            assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
            assertEquals(reportDuringBusy, fsm.lastReport.value)

            pre.cameraAvailable = true
            fsm.onExternalCameraBusyChanged(false, upright)
            advanceTimeBy(5_000)
            assertEquals(listOf(TriggerReason.UNLOCK_RECHECK), requests)
            assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
            fsm.stop()
        }
    }

    @Test
    fun staleAmbiguous180AndFailedCannotYieldOrRetryInNextApp() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        val horizontal = ScreenOrientation.LANDSCAPE
        val tilt = MotionEvent.Settled(horizontal, 32f, 32f, 5f, false, false, false, false)
        val uncertainOutcomes = listOf(
            ProbeOutcome.Ambiguous180(
                bestOrientation = horizontal,
                oppositeOrientation = ScreenOrientation.REVERSE_LANDSCAPE,
                bestFusedScore = 0.82f,
                oppositeFusedScore = 0.79f
            ),
            ProbeOutcome.InRollDeadzone(
                candidateOrientation = horizontal,
                detection = sampleFace(),
                residualRollDeg = 44f,
                rotatedWidth = 240,
                rotatedHeight = 180,
                cwRotateDeg = 0
            ),
            ProbeOutcome.Failed("transient"),
            ProbeOutcome.Skipped("busy")
        )
        for (outcome in uncertainOutcomes) {
            val requests = mutableListOf<TriggerReason>()
            val actions = mutableListOf<String>()
            val fsm = RotationStateMachine(
                this,
                {
                    requests += it.reason
                    delay(300)
                    matched().copy(meanLuma = 80f, outcome = outcome)
                },
                applier({ actions += "rotate" }, { actions += "yield" }),
                FakePreconditions(),
                { testScheduler.currentTime }
            )
            fsm.updateSettings(
                AppSettings(
                    sensitivityProfile = SensitivityProfile.ULTRA_RESPONSIVE,
                    fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM,
                    cooldownMs = 400,
                    settleRetryDelayMs = 900
                )
            )
            fsm.start(upright)
            fsm.onForegroundAppChanged("first", false)
            fsm.onMotionEvent(tilt)
            advanceTimeBy(100)
            fsm.onForegroundAppChanged("second", false)
            advanceTimeBy(5_000)
            assertEquals("$outcome should not spawn cross-app retries", listOf(TriggerReason.POSTURE_SETTLED), requests)
            assertTrue("$outcome from previous app should not yield", actions.isEmpty())
            assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
            fsm.stop()
        }

        // Also verify already-scheduled POST_SETTLE_RETRY for Ambiguous180 / InRollDeadzone is cancelled on app switch.
        for (retryOutcome in listOf(
            ProbeOutcome.Ambiguous180(
                bestOrientation = horizontal,
                oppositeOrientation = ScreenOrientation.REVERSE_LANDSCAPE,
                bestFusedScore = 0.82f,
                oppositeFusedScore = 0.79f
            ),
            ProbeOutcome.InRollDeadzone(
                candidateOrientation = horizontal,
                detection = sampleFace(),
                residualRollDeg = 44f,
                rotatedWidth = 240,
                rotatedHeight = 180,
                cwRotateDeg = 0
            )
        )) {
            val requests = mutableListOf<TriggerReason>()
            val fsm = RotationStateMachine(
                this,
                {
                    requests += it.reason
                    matched().copy(meanLuma = 80f, outcome = retryOutcome)
                },
                applier(),
                FakePreconditions(),
                { testScheduler.currentTime }
            )
            fsm.updateSettings(
                AppSettings(
                    sensitivityProfile = SensitivityProfile.ULTRA_RESPONSIVE,
                    fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                    cooldownMs = 400,
                    settleRetryDelayMs = 1_200
                )
            )
            fsm.start(upright)
            fsm.onForegroundAppChanged("first", false)
            fsm.onMotionEvent(tilt)
            advanceTimeBy(700) // inside RECHECKING wait window
            assertEquals(ServiceState.RECHECKING, fsm.state.value)
            fsm.onForegroundAppChanged("second", false)
            assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
            fsm.onForegroundAppChanged("first", false)
            advanceTimeBy(5_000)
            assertEquals("$retryOutcome retry must not cross app visits", 1, requests.size)
            fsm.stop()
        }
    }

    @Test
    fun v090_bimodalBacklight4aHit_confirmNoFaceIsDarkFalse_keepsOrientationPreservesReportAndSkipsBackoff() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        val gravity = ScreenOrientation.LANDSCAPE
        val actions = mutableListOf<String>()
        val reasons = mutableListOf<TriggerReason>()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                if (req.reason == TriggerReason.POST_SETTLE_CONFIRM) {
                    assertTrue(req.rescueConsumed)
                    assertFalse(req.allowDarkRescueBurst)
                    ProbeExecutionResult(
                        sensorOrientationDeg = 270,
                        captureMs = 95L,
                        inferMs = 15L,
                        totalPasses = 4,
                        meanLuma = 62f,
                        usedLowLightBoost = false,
                        outcome = ProbeOutcome.NoFaceFound(isDark = false)
                    )
                } else {
                    val base = matched(upright)
                    base.copy(
                        meanLuma = 62f,
                        usedLowLightBoost = true,
                        usedDarkRescue = true,
                        darkRescueFrames = 1,
                        darkBurstAttempted = false,
                        darkRescueExposureMs = 33f,
                        darkRescueIso = 1600,
                        outcome = (base.outcome as ProbeOutcome.FaceMatched).copy(usedDarkRescue = true)
                    )
                }
            },
            rotationApplier = applier(
                onApply = { actions += "apply-${it.degrees}" },
                onYield = { actions += "yield" }
            ),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM
            )
        )
        fsm.start(gravity)

        // Bed posture with gravity mismatch triggers 4A rescue hit + scheduled POST_SETTLE_CONFIRM.
        fsm.onMotionEvent(MotionEvent.Settled(gravity, 80f, 80f, 5f, true, false, false, true))
        advanceTimeBy(4_000L)
        runCurrent()

        assertEquals(listOf(TriggerReason.POSTURE_SETTLED, TriggerReason.POST_SETTLE_CONFIRM), reasons)
        assertEquals(upright, fsm.currentOrientation.value)
        assertFalse(fsm.isYieldedToSystem.value)
        assertFalse("Inconclusive confirmation must never yield: $actions", "yield" in actions)
        assertNull("Inconclusive confirmation must not arm dark backoff", fsm.currentSceneDiagnosticTag())

        // Telemetry from the successful 4A dark-rescue hit must be preserved intact.
        val report = checkNotNull(fsm.lastReport.value)
        assertTrue(report.outcome is ProbeOutcome.FaceMatched)
        assertTrue(report.usedDarkRescue)
        assertEquals(1, report.darkRescueFrames)
        assertEquals(33f, report.darkRescueExposureMs)
        assertEquals(1600, report.darkRescueIso)
        fsm.stop()
    }

    @Test
    fun v090_darkBurst4bHighConfidenceUprightHit_skipsConfirm_whileTiltedOrLowMarginStillConfirms() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        val gravity = ScreenOrientation.LANDSCAPE
        val cases = listOf(
            // (label, darkBurstAttempted, rollDeg, margin, expectConfirm)
            arrayOf("4B upright high margin", true, 8f, 0.45f, false),
            arrayOf("4B boundary roll=15 margin=0.30", true, 15f, 0.30f, false),
            arrayOf("4B tilted >15 deg", true, 18f, 0.55f, true),
            arrayOf("4B low margin <0.30", true, 6f, 0.25f, true),
            arrayOf("4A single frame upright", false, 4f, 0.70f, true),
            arrayOf("4B early stop on one frame", true, 4f, 0.70f, true, 1),
            arrayOf("4B unavailable, deferred 4A hit", true, 4f, 0.70f, true, 0),
            arrayOf("4B aligned two frames", true, 4f, 0.70f, false, 2)
        )
        for (c in cases) {
            val label = c[0] as String
            val burst = c[1] as Boolean
            val roll = c[2] as Float
            val margin = c[3] as Float
            val expectConfirm = c[4] as Boolean

            val reasons = mutableListOf<TriggerReason>()
            val fsm = RotationStateMachine(
                scope = this,
                probeExecutor = { req ->
                    reasons += req.reason
                    val base = matched(upright)
                    base.copy(
                        meanLuma = 9f,
                        usedLowLightBoost = true,
                        usedDarkRescue = true,
                        darkRescueFrames = c.getOrNull(5) as? Int ?: if (burst) 4 else 1,
                        darkBurstAttempted = burst,
                        outcome = (base.outcome as ProbeOutcome.FaceMatched).copy(
                            residualRollDeg = roll,
                            marginVsOpposite = margin,
                            usedDarkRescue = true
                        )
                    )
                },
                rotationApplier = applier(),
                preconditions = FakePreconditions(),
                clockMs = { testScheduler.currentTime }
            )
            fsm.updateSettings(AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE))
            fsm.start(gravity)

            // Bed posture + face != gravity would normally always schedule POST_SETTLE_CONFIRM.
            fsm.onMotionEvent(MotionEvent.Settled(gravity, 80f, 80f, 5f, true, false, false, true))
            advanceTimeBy(4_000L)
            runCurrent()

            val expected = if (expectConfirm) {
                listOf(TriggerReason.POSTURE_SETTLED, TriggerReason.POST_SETTLE_CONFIRM)
            } else {
                listOf(TriggerReason.POSTURE_SETTLED)
            }
            assertEquals(label, expected, reasons)
            assertEquals(label, upright, fsm.currentOrientation.value)
            fsm.stop()
        }
    }

    @Test
    fun v090_cooldownPitchNudgeSupersededBySettled_replaysDeferredSettledAfterCooldownWithoutLoss() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        val landscape = ScreenOrientation.LANDSCAPE
        val reverseLandscape = ScreenOrientation.REVERSE_LANDSCAPE
        val nudge = MotionEvent.PitchNudge(
            proposedGravity = upright,
            detection = PitchNudgeDetection(PitchNudgeAxis.X_POS, 16f, 120f, 2f, 0.89f),
            isFaceUpFlat = false,
            isFaceDownFlat = false,
            isBedPosture = false
        )
        val reasons = mutableListOf<TriggerReason>()
        val pre = FakePreconditions()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                when (reasons.size) {
                    1 -> matched(landscape)
                    2 -> {
                        delay(100L)
                        matched().copy(meanLuma = 80f, outcome = ProbeOutcome.NoFaceFound(isDark = false))
                    }
                    else -> matched(reverseLandscape)
                }
            },
            rotationApplier = applier(),
            preconditions = pre,
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                cooldownMs = 1_000L,
                postSettleRecheckEnabled = false,
                fallbackPolicy = FallbackPolicy.KEEP_CURRENT
            )
        )
        fsm.start(upright)

        // 1. Initial probe succeeds and enters 1000ms COOLDOWN (cooldownUntilMs = 1000).
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        assertEquals(ServiceState.COOLDOWN, fsm.state.value)

        // 2. At t=200ms (inside cooldown), PitchNudge launches a new capture.
        advanceTimeBy(200L)
        fsm.onMotionEvent(nudge)
        runCurrent()
        assertEquals(ServiceState.CAPTURING, fsm.state.value)

        // 3. At t=250ms (mid-capture), a new Settled arrives -> stored as deferredSettledEvent.
        advanceTimeBy(50L)
        fsm.onMotionEvent(
            MotionEvent.Settled(reverseLandscape, 90f, 90f, 0f, true, false, false, false)
        )

        // 4. At t=300ms (still < cooldownUntilMs=1000ms!), PitchNudge misses (supersededMiss=true)
        //    and synchronously replays deferredSettledEvent via onMotionEvent(pending).
        advanceTimeBy(55L)
        runCurrent()
        assertEquals("Replayed Settled inside cooldown must enter COOLDOWN timer", ServiceState.COOLDOWN, fsm.state.value)

        // 5. After cooldown expires at t=1000ms, deferredSettledEvent MUST dispatch cleanly!
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(
            listOf(TriggerReason.SERVICE_STARTED, TriggerReason.PITCH_NUDGE, TriggerReason.POSTURE_SETTLED),
            reasons
        )
        assertEquals(reverseLandscape, fsm.currentOrientation.value)

        // 6. Also verify skipReason != null during COOLDOWN cancels the stale cooldown probeJob so a
        //    later Settled within cooldownUntilMs still dispatches instead of being stranded.
        reasons.clear()
        advanceTimeBy(2_000L)
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
        runCurrent()
        assertEquals(ServiceState.COOLDOWN, fsm.state.value)

        advanceTimeBy(100L)
        pre.keyguardLocked = true
        fsm.triggerManualProbe(TriggerReason.MANUAL_TILE)
        runCurrent()
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)

        pre.keyguardLocked = false
        advanceTimeBy(100L) // still inside 1000ms cooldown window
        fsm.onMotionEvent(MotionEvent.Settled(landscape, 90f, 90f, 0f, true, false, false, false))
        assertEquals(ServiceState.COOLDOWN, fsm.state.value)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(listOf(TriggerReason.MANUAL_NOTIFICATION, TriggerReason.POSTURE_SETTLED), reasons)
        fsm.stop()
    }

    @Test
    fun v090_pitchNudgeTailBounceWithin260ms_preservesDarkRescue_whileLargeTurnInterruptsImmediately() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        val landscape = ScreenOrientation.LANDSCAPE
        val nudge = MotionEvent.PitchNudge(
            proposedGravity = landscape,
            detection = PitchNudgeDetection(PitchNudgeAxis.X_POS, 16f, 120f, 2f, 0.89f),
            isFaceUpFlat = false,
            isFaceDownFlat = false,
            isBedPosture = false
        )

        for (largeTurn in listOf(false, true)) {
            var rescueCancelled = false
            var rescueStillCurrentAtEnd = false
            val applied = mutableListOf<ScreenOrientation>()
            val fsm = RotationStateMachine(
                scope = this,
                probeExecutor = { req ->
                    val completed = try {
                        kotlinx.coroutines.withTimeoutOrNull(800L) {
                            req.onRescueJob?.invoke(coroutineContext[kotlinx.coroutines.Job])
                            delay(400L)
                            true
                        } == true
                    } catch (_: RescueInvalidated) {
                        rescueCancelled = true
                        false
                    } finally {
                        req.onRescueJob?.invoke(null)
                    }
                    rescueStillCurrentAtEnd = req.isRescueCurrent?.invoke() == true
                    val base = matched(landscape)
                    if (completed) {
                        base.copy(
                            meanLuma = 8f,
                            usedLowLightBoost = true,
                            usedDarkRescue = true,
                            darkRescueFrames = 4,
                            darkBurstAttempted = true,
                            outcome = (base.outcome as ProbeOutcome.FaceMatched).copy(usedDarkRescue = true)
                        )
                    } else {
                        base.copy(
                            meanLuma = 8f,
                            usedLowLightBoost = true,
                            usedDarkRescue = true,
                            darkBurstAttempted = true,
                            outcome = ProbeOutcome.NoFaceFound(isDark = true)
                        )
                    }
                },
                rotationApplier = applier(onApply = { applied += it }),
                preconditions = FakePreconditions(),
                clockMs = { testScheduler.currentTime }
            )
            fsm.updateSettings(AppSettings(postSettleRecheckEnabled = false))
            fsm.start(upright)

            fsm.onMotionEvent(nudge)
            runCurrent()
            assertEquals(ServiceState.CAPTURING, fsm.state.value)

            // 100ms after PitchNudge (inside 260ms tail guard):
            // - Mild wrist recoil (32°/s, 10°) must NOT kill dark rescue;
            // - Real large turn (75°/s, 30°) MUST interrupt dark rescue immediately.
            advanceTimeBy(100L)
            if (largeTurn) {
                fsm.onMotionEvent(MotionEvent.Moving(upright, speedDegPerSec = 75f, peakExcursionDeg = 30f))
            } else {
                fsm.onMotionEvent(MotionEvent.Moving(landscape, speedDegPerSec = 32f, peakExcursionDeg = 10f))
            }
            runCurrent()
            advanceTimeBy(1_200L)
            runCurrent()

            if (largeTurn) {
                assertTrue("Large turn must interrupt dark rescue immediately", rescueCancelled)
                assertFalse("Large turn must mark rescue non-current", rescueStillCurrentAtEnd)
                assertTrue("Interrupted rescue must not apply stale orientation", applied.isEmpty())
            } else {
                assertFalse("Mild tail bounce within 260ms must NOT cancel dark rescue", rescueCancelled)
                assertTrue("Mild tail bounce must keep rescue current", rescueStillCurrentAtEnd)
                assertEquals(listOf(landscape), applied)
                assertEquals(landscape, fsm.currentOrientation.value)
            }
            fsm.stop()
        }
    }

    @Test
    fun v090_foldProfileChangedWhileKeyguardLocked_skipsSyncAndNeverMountsOverlayOrWritesSettings() = runTest {
        for (outerRule in listOf(AppRotationRule.FORCE_LANDSCAPE_RIGHT, AppRotationRule.FOLLOW_ROTATEYES)) {
            val pre = FakePreconditions(interactive = true, keyguardLocked = false)
            val actions = mutableListOf<String>()
            val reasons = mutableListOf<TriggerReason>()
            val fsm = RotationStateMachine(
                scope = this,
                probeExecutor = { req ->
                    reasons += req.reason
                    matched(ScreenOrientation.LANDSCAPE)
                },
                rotationApplier = object : RotationApplier {
                    override fun applyOrientation(orientation: ScreenOrientation) { actions += "ai-${orientation.degrees}" }
                    override fun applyForceFixedOrientation(orientation: ScreenOrientation) { actions += "fixed-${orientation.degrees}" }
                    override fun applyForceFaceOrientation(orientation: ScreenOrientation) { actions += "force-face-${orientation.degrees}" }
                    override fun forceSystemControl() { actions += "sys-ctrl" }
                    override fun forceSystemAutoRotate() { actions += "sys-auto" }
                    override fun yieldToSystem() { actions += "yield" }
                },
                preconditions = pre,
                clockMs = { testScheduler.currentTime }
            )
            fsm.updateSettings(
                AppSettings(
                    perAppRules = mapOf(
                        "com.example.app" to AppScreenRules(
                            outer = outerRule,
                            inner = AppRotationRule.DEFAULT
                        )
                    ),
                    postSettleRecheckEnabled = false
                )
            )
            fsm.start(
                initialOrientation = ScreenOrientation.PORTRAIT,
                initialFoldProfile = DisplayFoldProfile.INNER_UNFOLDED,
                initialIsNaturalLandscape = true
            )
            fsm.onForegroundAppChanged("com.example.app", WindowCategory.NORMAL_APP)
            actions.clear()
            reasons.clear()

            // Fold shut straight onto a locked cover screen BEFORE onScreenOff() arrives!
            pre.keyguardLocked = true
            fsm.onFoldProfileChanged(
                newProfile = DisplayFoldProfile.OUTER_OR_SLAB,
                liveOrientation = ScreenOrientation.PORTRAIT,
                isNaturalLandscape = false
            )
            advanceTimeBy(1_000L)
            runCurrent()

            assertTrue("Locked cover fold must never write Settings or mount overlays ($outerRule): $actions", actions.isEmpty())
            assertTrue("Locked cover fold must never open camera ($outerRule): $reasons", reasons.isEmpty())
            assertEquals(ServiceState.PAUSED_SCREEN_OFF, fsm.state.value)
            assertEquals(EffectiveForegroundOverride.None, fsm.activeForegroundOverride.value)

            // Unlocking the cover screen later applies the outer rule / fold recalibration cleanly.
            pre.keyguardLocked = false
            fsm.onScreenUnlocked()
            advanceTimeBy(1_000L)
            runCurrent()
            if (outerRule == AppRotationRule.FORCE_LANDSCAPE_RIGHT) {
                assertEquals(listOf("fixed-270"), actions)
                assertTrue(reasons.isEmpty())
            } else {
                assertEquals(listOf(TriggerReason.FOLD_STATE_CHANGED), reasons)
                assertTrue("Expected force-face-90 after unlock: $actions", "force-face-90" in actions)
            }
            fsm.stop()
        }
    }

    @Test
    fun v090_followRotateyesUnlockWithDeferredRecheck_synchronouslyReattachesOverlayBeforeAsyncProbe() = runTest {
        val pre = FakePreconditions()
        val actions = mutableListOf<String>()
        val reasons = mutableListOf<TriggerReason>()
        var probeIndex = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                probeIndex++
                if (probeIndex == 1) {
                    matched(ScreenOrientation.LANDSCAPE)
                } else {
                    // Simulate UNLOCK_RECHECK resolving to KeepOnly (InRollDeadzone)
                    matched(ScreenOrientation.LANDSCAPE).copy(
                        outcome = ProbeOutcome.InRollDeadzone(
                            candidateOrientation = ScreenOrientation.LANDSCAPE,
                            detection = sampleFace(),
                            residualRollDeg = 44f,
                            rotatedWidth = 240,
                            rotatedHeight = 180,
                            cwRotateDeg = 0
                        )
                    )
                }
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) { actions += "ai-${orientation.degrees}" }
                override fun applyForceFaceOrientation(orientation: ScreenOrientation) { actions += "force-face-${orientation.degrees}" }
                override fun withdrawForcedOverlay() { actions += "withdraw" }
                override fun yieldToSystem() { actions += "yield" }
            },
            preconditions = pre,
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                recheckOnUnlock = true,
                postSettleRecheckEnabled = false,
                perAppRules = mapOf("com.tencent.mm" to AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES))
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onForegroundAppChanged("com.tencent.mm", WindowCategory.NORMAL_APP)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
        assertTrue("force-face-90" in actions)

        // Screen off withdraws forced overlay cleanly.
        actions.clear()
        reasons.clear()
        pre.interactive = false
        fsm.onScreenOff()
        assertEquals(listOf("withdraw"), actions)

        // Unlock with 220ms deferral (Tiers 1-4): MUST synchronously re-attach force-face-90
        // BEFORE the deferred UNLOCK_RECHECK runs so the app never flashes back to portrait!
        actions.clear()
        pre.interactive = true
        fsm.onScreenUnlocked(deferIfMovingDelayMs = 220L)
        assertEquals(listOf("force-face-90"), actions)
        assertTrue("Deferred UNLOCK_RECHECK must not have fired synchronously", reasons.isEmpty())

        // After 220ms deferral, UNLOCK_RECHECK runs and resolves to KeepOnly; lock remains intact.
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(listOf(TriggerReason.UNLOCK_RECHECK), reasons)
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
        assertFalse("yield" in actions)
        fsm.stop()
    }

    @Test
    fun v090_darkRoomMemory_passesPreferLowLightExposureWithin60s_andClearsOnBrightOrScreenOff() = runTest {
        val observedPreferLowLight = mutableListOf<Boolean>()
        var nextLuma = 12f
        val pre = FakePreconditions()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                observedPreferLowLight += req.preferLowLightExposure
                matched(ScreenOrientation.PORTRAIT).copy(meanLuma = nextLuma)
            },
            rotationApplier = applier(),
            preconditions = pre,
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                lowLightBoostEnabled = true,
                darkRescueEnabled = true,
                recheckOnUnlock = false,
                postSettleRecheckEnabled = false,
                cooldownMs = 200L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // 1. First probe in dark room (luma=12f): no prior memory -> false, records dark-room timestamp.
        nextLuma = 12f
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(listOf(false), observedPreferLowLight)

        // 2. 30s later (within 60s window): preferLowLightExposure == true!
        advanceTimeBy(30_000L)
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(listOf(false, true), observedPreferLowLight)

        // 3. 61s later (expired > 60s window): preferLowLightExposure == false, refreshes dark memory with luma=15f.
        advanceTimeBy(61_000L)
        nextLuma = 15f
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(listOf(false, true, false), observedPreferLowLight)

        // 4. 5s later with bright scene (luma=40f >= 35f): sees true on launch, then clears dark memory!
        advanceTimeBy(5_000L)
        nextLuma = 40f
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(listOf(false, true, false, true), observedPreferLowLight)

        // 5. 5s after bright scene: dark memory was cleared -> false! Re-arm with luma=10f.
        advanceTimeBy(5_000L)
        nextLuma = 10f
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(listOf(false, true, false, true, false), observedPreferLowLight)

        // 6. Screen off clears dark-room memory -> first probe after unlock has preferLowLightExposure == false!
        pre.interactive = false
        fsm.onScreenOff()
        pre.interactive = true
        fsm.onScreenUnlocked()
        advanceTimeBy(1_000L)
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(listOf(false, true, false, true, false, false), observedPreferLowLight)

        // 7. When both lowLightBoostEnabled and darkRescueEnabled are OFF, preferLowLightExposure stays false.
        fsm.updateSettings(
            AppSettings(
                lowLightBoostEnabled = false,
                darkRescueEnabled = false,
                recheckOnUnlock = false,
                postSettleRecheckEnabled = false,
                cooldownMs = 200L
            )
        )
        advanceTimeBy(5_000L)
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(listOf(false, true, false, true, false, false, false), observedPreferLowLight)
        fsm.stop()
    }

    @Test
    fun v090_slowHalOwnCameraHandoff_avoidsFalseYieldAndRecoversOnRelease() = runTest {
        val upright = ScreenOrientation.PORTRAIT
        val landscape = ScreenOrientation.LANDSCAPE
        val pre = FakePreconditions()
        val actions = mutableListOf<String>()
        val reasons = mutableListOf<TriggerReason>()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                if (reasons.size == 1) {
                    delay(200L)
                    matched(upright).copy(meanLuma = 8f, outcome = ProbeOutcome.NoFaceFound(isDark = true))
                } else {
                    matched(landscape)
                }
            },
            rotationApplier = applier(
                onApply = { actions += "apply-${it.degrees}" },
                onYield = { actions += "yield" }
            ),
            preconditions = pre,
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                cameraBusyPolicy = CameraBusyPolicy.YIELD_TO_SYSTEM,
                postSettleRecheckEnabled = false,
                cooldownMs = 400L
            )
        )
        fsm.start(upright)

        // Initial capture runs, superseded by a new Settled mid-capture.
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        advanceTimeBy(100L)
        fsm.onMotionEvent(MotionEvent.Settled(landscape, 90f, 90f, 0f, true, false, false, false))
        // Simulate a slow HAL (>120ms): camera is still unavailable when the replayed Settled checks Camera2.
        pre.cameraAvailable = false
        advanceTimeBy(120L)
        runCurrent()

        assertFalse("Slow own-camera HAL handoff must NOT flash yieldToSystem(): $actions", "yield" in actions)
        assertFalse(fsm.isYieldedToSystem.value)

        // HAL finishes releasing 200ms later -> recovers cleanly and applies landscape!
        advanceTimeBy(200L)
        pre.cameraAvailable = true
        assertTrue(fsm.onCameraAvailableHint())
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(listOf(TriggerReason.SERVICE_STARTED, TriggerReason.CAMERA_RELEASED_RECHECK), reasons)
        assertEquals(landscape, fsm.currentOrientation.value)
        assertFalse("yield" in actions)
        fsm.stop()
    }

    @Test
    fun v090_holdingFixedInRecents_preservesBeforeFixedAcrossExternalCameraBusy_andSelfHealDelegatesGlobalUnlock() = runTest {
        val calls = RecentsApplier()
        val pre = FakePreconditions()
        val reasons = mutableListOf<TriggerReason>()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                matched(ScreenOrientation.LANDSCAPE)
            },
            rotationApplier = calls,
            preconditions = pre,
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                perAppRules = mapOf("game" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT)),
                cameraBusyPolicy = CameraBusyPolicy.YIELD_TO_SYSTEM,
                gravityAlignedPassThroughEnabled = false,
                recheckOnUnlock = true,
                postSettleRecheckEnabled = false
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)

        // Enter ForceFixed game (270°), swipe to Recents (holdingFixedInRecents == true),
        // then encounter external camera busy -> must NOT wipe beforeFixed!
        fsm.onForegroundAppChanged("game", WindowCategory.NORMAL_APP)
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.RECENTS_OVERVIEW)
        assertEquals(ScreenOrientation.REVERSE_LANDSCAPE, fsm.currentOrientation.value)

        pre.cameraAvailable = false
        fsm.onExternalCameraBusyChanged(busy = true)
        assertTrue(fsm.isYieldedToSystem.value)

        // Exiting Recents to an ordinary app restores the saved pre-game orientation (90°), not 270°!
        fsm.onForegroundAppChanged("reader", WindowCategory.NORMAL_APP)
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)

        // Global-mode checkHealthSelfHeal() from PAUSED_SCREEN_OFF delegates to onScreenUnlocked()
        // so unlock/fold calibration is never skipped when USER_PRESENT broadcast was missed.
        pre.cameraAvailable = true
        pre.interactive = false
        fsm.onScreenOff()
        reasons.clear()
        fsm.onFoldProfileChanged(DisplayFoldProfile.INNER_UNFOLDED, ScreenOrientation.PORTRAIT)
        pre.interactive = true
        assertTrue(fsm.checkHealthSelfHeal())
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(listOf(TriggerReason.FOLD_STATE_CHANGED), reasons)
        fsm.stop()
    }

    @Test
    fun v092_45degSideLying_neverEnablesGravityPassThroughOrPingPongsAutoRotate() = runTest {
        val lockedApplies = mutableListOf<ScreenOrientation>()
        val passThroughApplies = mutableListOf<ScreenOrientation>()
        var faceTarget = ScreenOrientation.PORTRAIT
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(faceTarget) },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    lockedApplies += orientation
                }
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    passThroughApplies += alignedOrientation
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = false,
                cooldownMs = 400L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT, DisplayFoldProfile.INNER_UNFOLDED)

        // User lies on side holding unfolded foldable at ~45° CCW:
        // proposedGravity is still PORTRAIT (45° < 55° switch threshold), face is upright at PORTRAIT,
        // yet enabling AUTO=1 would let Android's ~45° WindowOrientationListener jump to LANDSCAPE!
        fsm.onLiveGravitySample(
            tiltFromCurrentDeg = 45f,
            isFlat = false,
            proposedGravity = ScreenOrientation.PORTRAIT,
            continuousCcwDeg = 45f
        )
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT)
        runCurrent()

        assertFalse("45° side-lying must NOT activate AUTO=1 pass-through", fsm.isGravityPassThroughActive.value)
        assertTrue("No pass-through enable allowed while tilted 45°", passThroughApplies.isEmpty())
        assertEquals(listOf(ScreenOrientation.PORTRAIT), lockedApplies)

        // Slight hand jitter around 42°..48° triggers filtered Settled events: must stay locked (zero AUTO=1 strobe!)
        for (tilt in listOf(42f, 48f, 44f, 46f)) {
            fsm.onLiveGravitySample(
                tiltFromCurrentDeg = tilt,
                isFlat = false,
                proposedGravity = ScreenOrientation.PORTRAIT,
                continuousCcwDeg = tilt
            )
            fsm.onMotionEvent(
                MotionEvent.Settled(
                    proposedGravity = ScreenOrientation.PORTRAIT,
                    delta3DDeg = 5f,
                    peakExcursionDeg = 10f,
                    pitchDeltaDeg = 2f,
                    gravityBucketChanged = false,
                    isFaceUpFlat = false,
                    isFaceDownFlat = false,
                    isBedPosture = true
                )
            )
            runCurrent()
            assertFalse("Must stay locked at tilt=$tilt°", fsm.isGravityPassThroughActive.value)
            assertTrue("Must never strobe pass-through at tilt=$tilt°", passThroughApplies.isEmpty())
        }

        // Cross-orientation check: tilting to 64° (26° away from LANDSCAPE) with face matching LANDSCAPE
        // must still hold AUTO=0 locked rather than letting Android snap back to PORTRAIT.
        advanceTimeBy(1_000L)
        faceTarget = ScreenOrientation.LANDSCAPE
        fsm.onLiveGravitySample(
            tiltFromCurrentDeg = 64f,
            isFlat = false,
            proposedGravity = ScreenOrientation.LANDSCAPE,
            continuousCcwDeg = 64f
        )
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 25f,
                peakExcursionDeg = 25f,
                pitchDeltaDeg = 2f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = true
            )
        )
        runCurrent()
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
        assertFalse("26° away from LANDSCAPE must stay locked", fsm.isGravityPassThroughActive.value)
        assertTrue(passThroughApplies.isEmpty())

        // Sitting upright at 94° (only 4° away from LANDSCAPE) smoothly activates pass-through!
        advanceTimeBy(1_000L)
        fsm.onLiveGravitySample(
            tiltFromCurrentDeg = 4f,
            isFlat = false,
            proposedGravity = ScreenOrientation.LANDSCAPE,
            continuousCcwDeg = 94f
        )
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 4f,
                peakExcursionDeg = 8f,
                pitchDeltaDeg = 2f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertTrue("Upright 4° from LANDSCAPE should cleanly resume pass-through", fsm.isGravityPassThroughActive.value)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), passThroughApplies)
        fsm.stop()
    }

    @Test
    fun cancelledDarkEnhancementCannotYieldOrApplyBackoffToNewMotion() = runTest {
        val reasons = mutableListOf<TriggerReason>()
        val fsm = RotationStateMachine(this, { request ->
            reasons += request.reason
            if (reasons.size == 1) {
                try {
                    kotlinx.coroutines.withTimeoutOrNull(850L) {
                        request.onRescueJob?.invoke(coroutineContext[kotlinx.coroutines.Job])
                        delay(500)
                    }
                } catch (_: RescueInvalidated) {
                    // A cancelled rescue falls back to the original miss without claiming a hit.
                } finally {
                    request.onRescueJob?.invoke(null)
                }
                matched().copy(
                    meanLuma = 8f,
                    usedDarkRescue = false,
                    darkBurstAttempted = true,
                    outcome = ProbeOutcome.NoFaceFound(isDark = true)
                )
            } else matched()
        }, applier(), FakePreconditions(), { testScheduler.currentTime })
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        advanceTimeBy(90L)
        fsm.onMotionEvent(MotionEvent.Moving(ScreenOrientation.LANDSCAPE, 75f, 90f))
        runCurrent()
        assertFalse(fsm.isYieldedToSystem.value)
        assertNull(fsm.lastReport.value)
        assertNull(fsm.currentSceneDiagnosticTag())
        assertEquals(ServiceState.DEBOUNCING, fsm.state.value)
        fsm.onMotionEvent(MotionEvent.Settled(
            ScreenOrientation.LANDSCAPE, 36f, 40f, 0f, false, false, false, false
        ))
        runCurrent()
        assertEquals(listOf(TriggerReason.SERVICE_STARTED, TriggerReason.POSTURE_SETTLED), reasons)
        fsm.stop()
    }

    @Test
    fun interruptedFoldCalibrationSurvivesSensorRestartWhileTheNewAnchorStaysStill() = runTest {
        val calls = mutableListOf<TriggerReason>()
        val fsm = RotationStateMachine(this, { calls += it.reason; matched() },
            applier(), FakePreconditions(), { testScheduler.currentTime })
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onFoldProfileChanged(DisplayFoldProfile.INNER_UNFOLDED, ScreenOrientation.LANDSCAPE)
        advanceTimeBy(80L)
        fsm.onMotionEvent(MotionEvent.Moving(null, 50f, 30f))
        advanceTimeBy(80L)
        fsm.onMotionStreamRestarted()
        advanceTimeBy(40L)
        fsm.onMotionStreamRestarted()
        advanceTimeBy(4_000L)
        assertEquals(listOf(TriggerReason.FOLD_STATE_CHANGED), calls)
        assertEquals(ServiceState.IDLE_MONITORING, fsm.state.value)
        fsm.stop()
    }

    @Test
    fun screenUnlockRestoresOnlyTheMissingGlobalOverlayWithoutReopeningCamera() = runTest {
        val left = ScreenOrientation.LANDSCAPE
        var probes = 0
        var writes = 0
        var attached = false
        val fsm = RotationStateMachine(this, { probes++; matched(left) }, object : RotationApplier {
            override fun needsReassert(desiredOrientation: ScreenOrientation) = !attached
            override fun applyOrientation(orientation: ScreenOrientation) { attached = true; writes++ }
            override fun withdrawForcedOverlay() { attached = false }
        }, FakePreconditions(), { testScheduler.currentTime })
        fsm.updateSettings(AppSettings(
            recheckOnUnlock = false, gravityAlignedPassThroughEnabled = false,
            outerRotationEngine = OuterRotationEngine.OVERLAY_APP_ONLY
        ))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        assertTrue(attached)
        fsm.onScreenOff()
        assertFalse(attached)
        fsm.onScreenUnlocked()
        assertTrue(attached)
        fsm.onScreenUnlocked()
        advanceTimeBy(1_000L)
        assertEquals(2, writes)
        assertEquals(1, probes)
        fsm.stop()
    }

    @Test
    fun leavingDiagnosticsWithPendingMotionDoesNotMistakeSlowSelfReleaseForAnotherApp() = runTest {
        val pre = FakePreconditions()
        val reasons = mutableListOf<TriggerReason>()
        val fsm = RotationStateMachine(this, { req ->
            reasons += req.reason
            delay(250L)
            matched()
        }, applier(), pre, { testScheduler.currentTime })
        fsm.updateSettings(AppSettings(postSettleRecheckEnabled = false,
            cameraBusyPolicy = CameraBusyPolicy.YIELD_TO_SYSTEM))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.MANUAL_DEBUG)
        advanceTimeBy(50L)
        fsm.onMotionEvent(MotionEvent.Settled(
            ScreenOrientation.LANDSCAPE, 90f, 90f, 0f, true, false, false, false
        ))
        pre.cameraAvailable = false
        fsm.cancelDebugCapture(resumePendingMotion = true)
        assertFalse(fsm.isYieldedToSystem.value)
        advanceTimeBy(120L)
        pre.cameraAvailable = true
        assertTrue(fsm.onCameraAvailableHint())
        advanceTimeBy(1_000L)
        assertEquals(listOf(TriggerReason.MANUAL_DEBUG, TriggerReason.CAMERA_RELEASED_RECHECK), reasons)
        fsm.stop()
    }

    @Test
    fun v092_30to45DegBedTilt_brightConfirmMissTransientRetryAndDeadzoneNeverFlashLandscape() = runTest {
        val reasons = mutableListOf<TriggerReason>()
        val applied = mutableListOf<ScreenOrientation>()
        var yieldCount = 0
        var nextOutcome: (TriggerReason) -> ProbeOutcome = {
            ProbeOutcome.FaceMatched(
                orientation = ScreenOrientation.PORTRAIT,
                detection = sampleFace(),
                residualRollDeg = 31f,
                probePassIndex = 0,
                rotatedWidth = 180,
                rotatedHeight = 240,
                cwRotateDeg = 270
            )
        }
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                reasons += req.reason
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 120L,
                    inferMs = 18L,
                    totalPasses = 4,
                    meanLuma = 120f,
                    usedLowLightBoost = false,
                    outcome = nextOutcome(req.reason)
                )
            },
            rotationApplier = applier(
                onApply = { applied += it },
                onYield = { yieldCount++ }
            ),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM,
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = true,
                cooldownMs = 600L,
                settleConfirmDelayMs = 1650L,
                settleRetryDelayMs = 1250L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // 1. User lies tilted 40° in bed (bright room): Probe #1 matches PORTRAIT at 31° roll,
        //    schedules POST_SETTLE_CONFIRM, and POST_SETTLE_CONFIRM misses (NoFaceFound bright).
        //    Must keep PORTRAIT locked with ZERO yieldToSystem!
        fsm.onLiveGravitySample(40f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 40f)
        nextOutcome = { reason ->
            if (reason == TriggerReason.POST_SETTLE_CONFIRM) {
                ProbeOutcome.NoFaceFound(isDark = false)
            } else {
                ProbeOutcome.FaceMatched(
                    orientation = ScreenOrientation.PORTRAIT,
                    detection = sampleFace(),
                    residualRollDeg = 31f,
                    probePassIndex = 0,
                    rotatedWidth = 180,
                    rotatedHeight = 240,
                    cwRotateDeg = 270
                )
            }
        }
        val bedShift = MotionEvent.Settled(
            proposedGravity = ScreenOrientation.PORTRAIT,
            delta3DDeg = 25f,
            peakExcursionDeg = 25f,
            pitchDeltaDeg = 10f,
            gravityBucketChanged = false,
            isFaceUpFlat = false,
            isFaceDownFlat = false,
            isBedPosture = true
        )
        fsm.onMotionEvent(bedShift)
        advanceTimeBy(4_000L)
        runCurrent()

        assertEquals(listOf(TriggerReason.POSTURE_SETTLED, TriggerReason.POST_SETTLE_CONFIRM), reasons)
        assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
        assertEquals("Bright POST_SETTLE_CONFIRM miss must NEVER yield AUTO=1", 0, yieldCount)
        assertFalse(fsm.isYieldedToSystem.value)

        // 2. Transient bright NoFaceFound on attempt 0 followed by FaceMatched on POST_SETTLE_RETRY:
        //    must defer YieldToSystem during the 1.25s retry wait so screen NEVER flashes Landscape -> Portrait!
        reasons.clear()
        nextOutcome = { reason ->
            if (reason == TriggerReason.POST_SETTLE_RETRY) {
                ProbeOutcome.FaceMatched(
                    orientation = ScreenOrientation.PORTRAIT,
                    detection = sampleFace(),
                    residualRollDeg = 28f,
                    probePassIndex = 0,
                    rotatedWidth = 180,
                    rotatedHeight = 240,
                    cwRotateDeg = 270
                )
            } else {
                ProbeOutcome.NoFaceFound(isDark = false)
            }
        }
        fsm.onMotionEvent(bedShift)
        advanceTimeBy(4_000L)
        runCurrent()

        assertEquals(listOf(TriggerReason.POSTURE_SETTLED, TriggerReason.POST_SETTLE_RETRY), reasons)
        assertEquals("Transient bright miss recovered on retry must produce ZERO yields", 0, yieldCount)
        assertFalse(fsm.isYieldedToSystem.value)

        // 3. Persistent bright NoFaceFound on BOTH attempt 0 and POST_SETTLE_RETRY: yields cleanly once retries exhaust.
        reasons.clear()
        nextOutcome = { ProbeOutcome.NoFaceFound(isDark = false) }
        fsm.onMotionEvent(bedShift)
        advanceTimeBy(4_000L)
        runCurrent()

        assertEquals(listOf(TriggerReason.POSTURE_SETTLED, TriggerReason.POST_SETTLE_RETRY), reasons)
        assertEquals("Exhausted bright retries should cleanly yield once", 1, yieldCount)
        assertTrue(fsm.isYieldedToSystem.value)

        // 4. Same-orientation InRollDeadzone (head tilted 40° while screen is PORTRAIT) recovers lock
        //    from yielded state AND spawns ZERO motionless POST_SETTLE_RETRY camera flashes!
        reasons.clear()
        applied.clear()
        nextOutcome = {
            ProbeOutcome.InRollDeadzone(
                candidateOrientation = ScreenOrientation.PORTRAIT,
                detection = sampleFace(),
                residualRollDeg = 40f,
                rotatedWidth = 180,
                rotatedHeight = 240,
                cwRotateDeg = 270
            )
        }
        fsm.onMotionEvent(bedShift)
        advanceTimeBy(5_000L)
        runCurrent()

        assertEquals(
            "Same-orientation InRollDeadzone must NOT spam motionless POST_SETTLE_RETRY flashes",
            listOf(TriggerReason.POSTURE_SETTLED),
            reasons
        )
        assertFalse("Same-orientation InRollDeadzone must re-assert control instead of staying yielded", fsm.isYieldedToSystem.value)
        assertEquals(listOf(ScreenOrientation.PORTRAIT), applied)
        fsm.stop()
    }

    @Test
    fun v093_portraitNaturalInnerUnfolded180AndHighPitchBed_neverEnablePassThrough() = runTest {
        val passThroughs = mutableListOf<ScreenOrientation>()
        val locks = mutableListOf<ScreenOrientation>()
        var faceOut = ScreenOrientation.REVERSE_PORTRAIT

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(faceOut) },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) { locks += orientation }
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    passThroughs += alignedOrientation
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                allowReversePortrait = true,
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = false,
                cooldownMs = 400L
            )
        )
        // Portrait-natural wide foldable inner screen (like 1280x1809, isNaturalLandscape = false):
        // REVERSE_PORTRAIT (180°) MUST stay locked AUTO=0, NEVER AUTO=1 pass-through!
        fsm.start(
            initialOrientation = ScreenOrientation.PORTRAIT,
            initialFoldProfile = DisplayFoldProfile.INNER_UNFOLDED,
            initialIsNaturalLandscape = false
        )
        fsm.onLiveGravitySample(0f, false, ScreenOrientation.REVERSE_PORTRAIT, continuousCcwDeg = 180f, unitZ = 0f)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.REVERSE_PORTRAIT)
        runCurrent()
        assertEquals(ScreenOrientation.REVERSE_PORTRAIT, fsm.currentOrientation.value)
        assertFalse("Portrait-natural INNER_UNFOLDED 180° must never enable AUTO=1", fsm.isGravityPassThroughActive.value)
        assertTrue(passThroughs.isEmpty())

        // High-pitch (unitZ = 0.76f) and bed posture (unitZ = -0.45f) in PORTRAIT must also block pass-through,
        // and entering high-pitch/bed from upright pass-through must immediately pre-lock AUTO=0!
        advanceTimeBy(600L)
        faceOut = ScreenOrientation.PORTRAIT
        fsm.onLiveGravitySample(2f, false, ScreenOrientation.PORTRAIT, continuousCcwDeg = 2f, unitZ = 0.1f)
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION, proposedGravity = ScreenOrientation.PORTRAIT)
        runCurrent()
        assertTrue("Upright non-bed PORTRAIT should enable pass-through", fsm.isGravityPassThroughActive.value)

        // Mild reclined holding (unitZ = -0.42, ~91% in-plane gravity) stays smooth in pass-through;
        // entering overhead bed pitch (unitZ = -0.74 <= -0.72) immediately pre-locks AUTO=0 even at 2° roll!
        fsm.onLiveGravitySample(2f, false, ScreenOrientation.PORTRAIT, continuousCcwDeg = 2f, unitZ = -0.42f)
        assertTrue("Mild reclined posture unitZ=-0.42 keeps pass-through smooth", fsm.isGravityPassThroughActive.value)
        fsm.onLiveGravitySample(2f, false, ScreenOrientation.PORTRAIT, continuousCcwDeg = 2f, unitZ = -0.74f)
        assertFalse("Overhead bed pitch unitZ=-0.74 must immediately pre-lock pass-through", fsm.isGravityPassThroughActive.value)

        // Probing at high pitch (unitZ = 0.76 >= 0.68) must stay locked AUTO=0
        advanceTimeBy(600L)
        passThroughs.clear()
        fsm.onLiveGravitySample(2f, false, ScreenOrientation.PORTRAIT, continuousCcwDeg = 2f, unitZ = 0.76f)
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION, proposedGravity = ScreenOrientation.PORTRAIT)
        runCurrent()
        assertFalse("High-pitch unitZ=0.76 must never enable AUTO=1 pass-through", fsm.isGravityPassThroughActive.value)
        assertTrue(passThroughs.isEmpty())
        fsm.stop()
    }

    @Test
    fun v093_deadzoneOnDifferentCandidateDropsPassThroughAndUnlockSyncsDriftedDisplay() = runTest {
        val locks = mutableListOf<ScreenOrientation>()
        val passThroughs = mutableListOf<ScreenOrientation>()
        var liveDisplay = ScreenOrientation.PORTRAIT
        var nextOutcome: ProbeOutcome = ProbeOutcome.FaceMatched(
            orientation = ScreenOrientation.PORTRAIT,
            detection = sampleFace(),
            residualRollDeg = 2f,
            probePassIndex = 0,
            rotatedWidth = 180,
            rotatedHeight = 240,
            cwRotateDeg = 270
        )
        var lastVerifiedFlag = true
        val pre = FakePreconditions()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                lastVerifiedFlag = req.currentOrientationVerified
                ProbeExecutionResult(
                    sensorOrientationDeg = 270,
                    captureMs = 40L,
                    inferMs = 20L,
                    totalPasses = 4,
                    meanLuma = 120f,
                    usedLowLightBoost = false,
                    outcome = nextOutcome
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    locks += orientation
                    liveDisplay = orientation
                }
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    passThroughs += alignedOrientation
                    liveDisplay = alignedOrientation
                }
            },
            preconditions = pre,
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { liveDisplay }
        )
        fsm.updateSettings(
            AppSettings(
                gravityAlignedPassThroughEnabled = true,
                recheckOnUnlock = false,
                postSettleRecheckEnabled = false,
                cooldownMs = 400L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // 1. Before first face lock, currentOrientationVerified MUST be false!
        fsm.onLiveGravitySample(2f, false, ScreenOrientation.PORTRAIT, continuousCcwDeg = 2f, unitZ = 0f)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT)
        runCurrent()
        assertFalse("Before first lock, currentOrientationVerified must be false", lastVerifiedFlag)
        assertTrue(fsm.isGravityPassThroughActive.value)

        // 2. While in pass-through (AUTO=1), InRollDeadzone with candidateOrientation = LANDSCAPE (!= cur PORTRAIT)
        //    must IMMEDIATELY drop pass-through and lock PORTRAIT so Android doesn't flip it sideways!
        advanceTimeBy(600L)
        locks.clear()
        nextOutcome = ProbeOutcome.InRollDeadzone(
            candidateOrientation = ScreenOrientation.LANDSCAPE,
            detection = sampleFace(),
            residualRollDeg = 36f,
            rotatedWidth = 240,
            rotatedHeight = 180,
            cwRotateDeg = 0
        )
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION, proposedGravity = ScreenOrientation.PORTRAIT)
        runCurrent()
        assertFalse("InRollDeadzone must drop active AUTO=1 pass-through even for another candidate", fsm.isGravityPassThroughActive.value)
        assertEquals(listOf(ScreenOrientation.PORTRAIT), locks)

        // 3. Re-enter pass-through, sleep, Android rotates display to LANDSCAPE on unlock ->
        //    onScreenUnlocked() must sync _currentOrientation to LANDSCAPE and clear stale pass-through!
        advanceTimeBy(600L)
        nextOutcome = ProbeOutcome.FaceMatched(
            orientation = ScreenOrientation.PORTRAIT,
            detection = sampleFace(),
            residualRollDeg = 2f,
            probePassIndex = 0,
            rotatedWidth = 180,
            rotatedHeight = 240,
            cwRotateDeg = 270
        )
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION, proposedGravity = ScreenOrientation.PORTRAIT)
        runCurrent()
        assertTrue(fsm.isGravityPassThroughActive.value)

        pre.interactive = false
        fsm.onScreenOff()
        liveDisplay = ScreenOrientation.LANDSCAPE
        pre.interactive = true
        fsm.onScreenUnlocked()
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
        assertFalse("Drifted live display on unlock must clear stale pass-through", fsm.isGravityPassThroughActive.value)
        fsm.stop()
    }

    @Test
    fun v093_staleFoldProbeReArmsPendingFoldRecheckAndRefreshesPostFoldGravity() = runTest {
        val observedRequests = mutableListOf<Pair<TriggerReason, ScreenOrientation?>>()
        var attempt = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                observedRequests += (req.reason to req.proposedGravityOrientation)
                attempt++
                if (attempt == 1) {
                    delay(200L)
                    // First fold probe finishes with NoFaceFound after user started moving -> staleEvidence discards it!
                    ProbeExecutionResult(
                        sensorOrientationDeg = 270, captureMs = 40L, inferMs = 20L,
                        totalPasses = 4, meanLuma = 120f, usedLowLightBoost = false,
                        outcome = ProbeOutcome.NoFaceFound(isDark = false)
                    )
                } else {
                    matched(ScreenOrientation.LANDSCAPE)
                }
            },
            rotationApplier = applier(),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(AppSettings(postSettleRecheckEnabled = false, cooldownMs = 400L))
        fsm.start(ScreenOrientation.PORTRAIT, DisplayFoldProfile.OUTER_OR_SLAB)

        // Fold transitions with old outer gravity = PORTRAIT, then new panel delivers LANDSCAPE before 550ms fires!
        fsm.onFoldProfileChanged(
            newProfile = DisplayFoldProfile.INNER_UNFOLDED,
            liveOrientation = ScreenOrientation.PORTRAIT,
            proposedGravity = ScreenOrientation.PORTRAIT
        )
        advanceTimeBy(200L)
        fsm.onLiveGravitySample(2f, false, ScreenOrientation.LANDSCAPE, continuousCcwDeg = 92f, unitZ = 0f)
        advanceTimeBy(400L) // t=600ms: fold probe launches and sees fresh LANDSCAPE gravity!
        runCurrent()
        assertEquals(1, observedRequests.size)
        assertEquals(TriggerReason.FOLD_STATE_CHANGED to ScreenOrientation.LANDSCAPE, observedRequests[0])

        // Mid-probe motion starts -> makes the NoFaceFound result stale; pendingFoldRecheck MUST stay armed!
        fsm.onMotionEvent(MotionEvent.Moving(ScreenOrientation.LANDSCAPE, 30f, 30f))
        advanceTimeBy(250L)
        runCurrent()

        // Motion settles with small delta -> sticky pendingFoldRecheck MUST fire FOLD_STATE_CHANGED!
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 5f,
                peakExcursionDeg = 5f,
                pitchDeltaDeg = 1f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals(2, observedRequests.size)
        assertEquals(TriggerReason.FOLD_STATE_CHANGED, observedRequests[1].first)
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
        fsm.stop()
    }

    @Test
    fun v094_darkRescuedSideLyingLock_outerAndInner_neverYieldsOnStationaryMissAmbiguous180OrSidewaysGravity() = runTest {
        for (profile in listOf(DisplayFoldProfile.OUTER_OR_SLAB, DisplayFoldProfile.INNER_UNFOLDED)) {
            val isNaturalLandscape = profile == DisplayFoldProfile.INNER_UNFOLDED
            val targetFaceOri = if (!isNaturalLandscape) {
                ScreenOrientation.PORTRAIT
            } else {
                ScreenOrientation.REVERSE_LANDSCAPE
            }
            val sidewaysGravityOri = if (!isNaturalLandscape) {
                ScreenOrientation.LANDSCAPE
            } else {
                ScreenOrientation.PORTRAIT
            }
            val sidewaysCcw = sidewaysGravityOri.degrees.toFloat()

            var probeIdx = 0
            var yieldCount = 0
            val applied = mutableListOf<ScreenOrientation>()
            var liveDisplay = targetFaceOri

            val fsm = RotationStateMachine(
                scope = this,
                probeExecutor = { _ ->
                    probeIdx++
                    when (probeIdx) {
                        1 -> ProbeExecutionResult(
                            sensorOrientationDeg = 270, captureMs = 260L, inferMs = 80L,
                            totalPasses = 12, meanLuma = 7f, usedLowLightBoost = true,
                            usedDarkRescue = true, darkRescueFrames = 4,
                            displayProfile = profile,
                            isNaturalLandscape = isNaturalLandscape,
                            outcome = ProbeOutcome.FaceMatched(
                                orientation = targetFaceOri,
                                detection = sampleFace(),
                                residualRollDeg = 8f,
                                probePassIndex = 0,
                                rotatedWidth = 180,
                                rotatedHeight = 240,
                                cwRotateDeg = 270,
                                fusedScore = 0.51f,
                                marginVsOpposite = 0.28f,
                                usedDarkRescue = true
                            )
                        )
                        2 -> ProbeExecutionResult(
                            sensorOrientationDeg = 270, captureMs = 120L, inferMs = 40L,
                            totalPasses = 8, meanLuma = 7f, usedLowLightBoost = true,
                            displayProfile = profile,
                            isNaturalLandscape = isNaturalLandscape,
                            outcome = ProbeOutcome.NoFaceFound(isDark = true)
                        )
                        else -> ProbeExecutionResult(
                            sensorOrientationDeg = 270, captureMs = 120L, inferMs = 40L,
                            totalPasses = 8, meanLuma = 8f, usedLowLightBoost = true,
                            displayProfile = profile,
                            isNaturalLandscape = isNaturalLandscape,
                            outcome = ProbeOutcome.Ambiguous180(
                                bestOrientation = targetFaceOri,
                                oppositeOrientation = targetFaceOri.opposite(),
                                bestFusedScore = 0.44f,
                                oppositeFusedScore = 0.39f
                            )
                        )
                    }
                },
                rotationApplier = applier(
                    onApply = { applied += it; liveDisplay = it },
                    onYield = { yieldCount++ }
                ),
                preconditions = FakePreconditions(),
                clockMs = { testScheduler.currentTime },
                displayOrientationProvider = { liveDisplay }
            )
            fsm.updateSettings(
                AppSettings(
                    sensitivityProfile = SensitivityProfile.BALANCED,
                    fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM,
                    postSettleRecheckEnabled = true,
                    cooldownMs = 500L,
                    settleConfirmDelayMs = 1500L,
                    settleRetryDelayMs = 1200L
                )
            )
            fsm.start(targetFaceOri, profile, initialIsNaturalLandscape = isNaturalLandscape)

            // 1. Dark Rescue succeeds while user lies on side (gravity is 90° orthogonal to face).
            fsm.onLiveGravitySample(86f, isFlat = false, proposedGravity = sidewaysGravityOri, continuousCcwDeg = sidewaysCcw, unitZ = 0.08f)
            val stationarySideShift = MotionEvent.Settled(
                proposedGravity = sidewaysGravityOri,
                delta3DDeg = 22f,
                peakExcursionDeg = 22f,
                pitchDeltaDeg = 6f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = true
            )
            fsm.onMotionEvent(stationarySideShift)
            advanceTimeBy(3_500L)
            runCurrent()

            assertEquals("[$profile] Dark rescue must lock $targetFaceOri", targetFaceOri, fsm.currentOrientation.value)
            assertEquals("[$profile] Dark POST_SETTLE_CONFIRM miss must NEVER yield AUTO=1", 0, yieldCount)
            assertFalse("[$profile] Must not be yielded to system", fsm.isYieldedToSystem.value)

            // 2. Subsequent tiny stationary hand fidget gets dark NoFaceFound (or Ambiguous180) without
            //    changing gravity bucket -> MUST preserve side-lying lock with ZERO yieldToSystem!
            advanceTimeBy(12_000L) // past any dark backoff
            fsm.onMotionEvent(stationarySideShift)
            advanceTimeBy(3_000L)
            runCurrent()
            assertEquals("[$profile] Stationary dark Ambiguous180 on verified axis must keep lock", targetFaceOri, fsm.currentOrientation.value)
            assertEquals("[$profile] Must NEVER yield to system during stationary side-lying jitter", 0, yieldCount)

            // 3. Stream steady sideways gravity samples for 5+ seconds: zero-camera upright rescue MUST NOT
            //    arm or overwrite the verified dark-rescued face lock!
            repeat(30) {
                advanceTimeBy(200L)
                fsm.onLiveGravitySample(
                    tiltFromCurrentDeg = 88f,
                    isFlat = false,
                    proposedGravity = sidewaysGravityOri,
                    continuousCcwDeg = sidewaysCcw,
                    unitZ = 0.10f
                )
            }
            runCurrent()
            assertEquals("[$profile] Steady sideways gravity must NEVER overwrite dark-rescued face lock", targetFaceOri, fsm.currentOrientation.value)
            assertEquals("[$profile] Yield count must remain 0", 0, yieldCount)
            assertFalse("[$profile] Low-confidence rescue must NOT arm on protected side-lying lock",
                fsm.currentLivePostureTelemetry().lowConfidenceRescueArmed)
            fsm.stop()
        }
    }

    @Test
    fun v094_zeroCameraSteadyUprightSelfRescue_recoversStuckSidewaysWithoutCameraAndRespectsTiltBedFlatGuards() = runTest {
        var probeCount = 0
        var passThroughCalls = 0
        val applied = mutableListOf<ScreenOrientation>()
        var liveDisplay = ScreenOrientation.LANDSCAPE

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { _ ->
                probeCount++
                if (probeCount == 1) {
                    matched(ScreenOrientation.LANDSCAPE)
                } else {
                    ProbeExecutionResult(
                        sensorOrientationDeg = 270, captureMs = 100L, inferMs = 30L,
                        totalPasses = 4, meanLuma = 5f, usedLowLightBoost = true,
                        outcome = ProbeOutcome.NoFaceFound(isDark = true)
                    )
                }
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    applied += orientation
                    liveDisplay = orientation
                }
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    passThroughCalls++
                    liveDisplay = alignedOrientation
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { liveDisplay }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.BALANCED,
                fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        fsm.start(ScreenOrientation.LANDSCAPE)
        // 1. Rotateyes takes active LANDSCAPE control, then dark miss happens under KEEP_CURRENT.
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, bypassCooldown = true)
        runCurrent()
        advanceTimeBy(1_000L)
        passThroughCalls = 0

        // Dark NoFaceFound while Rotateyes holds LANDSCAPE lock -> arms upright rescue.
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 40f,
                peakExcursionDeg = 40f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        val probesAfterMiss = probeCount
        assertTrue("KEEP_CURRENT must arm upright rescue when Rotateyes holds LANDSCAPE lock",
            fsm.currentLivePostureTelemetry().lowConfidenceRescueArmed)

        // Guard 1: Tilted 32° -> must NOT rescue
        repeat(10) {
            advanceTimeBy(200L)
            fsm.onLiveGravitySample(58f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 32f, unitZ = 0.25f)
        }
        assertEquals("32° tilt must not trigger zero-camera rescue", ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)

        // Guard 2: Overhead bed-lying (unitZ = -0.75 < -0.68) even at 4° -> must NOT rescue
        repeat(10) {
            advanceTimeBy(200L)
            fsm.onLiveGravitySample(86f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 4f, unitZ = -0.75f)
        }
        assertEquals("Overhead bed-lying posture must not trigger zero-camera rescue", ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)

        // Guard 3: Flat on table -> must NOT rescue
        repeat(10) {
            advanceTimeBy(200L)
            fsm.onLiveGravitySample(0f, isFlat = true, proposedGravity = null, continuousCcwDeg = Float.NaN, unitZ = 0.96f)
        }
        assertEquals("Flat posture must not trigger zero-camera rescue", ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)

        // Guard 4: Sideways 270° gravity -> must NEVER rescue into sideways!
        repeat(10) {
            advanceTimeBy(200L)
            fsm.onLiveGravitySample(180f, isFlat = false, proposedGravity = ScreenOrientation.REVERSE_LANDSCAPE, continuousCcwDeg = 270f, unitZ = 0.05f)
        }
        assertEquals("Sideways 270° gravity must never trigger upright rescue", ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)

        // Steady unmistakable upright PORTRAIT (ccw=5°, unitZ=+0.25) for >= 1.2s (>= 6 samples):
        // MUST rescue cleanly back to locked PORTRAIT with ZERO extra camera opens and ZERO AUTO=1 pass-through!
        repeat(8) {
            advanceTimeBy(200L)
            fsm.onLiveGravitySample(85f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 5f, unitZ = 0.25f)
        }
        runCurrent()
        assertEquals("Must rescue stuck LANDSCAPE back to upright PORTRAIT", ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
        assertEquals("Zero-camera rescue must open camera 0 additional times", probesAfterMiss, probeCount)
        assertEquals("Zero-camera rescue must NEVER force AUTO=1 pass-through without a face", 0, passThroughCalls)
        assertFalse("Zero-camera rescue must leave passThrough inactive", fsm.isGravityPassThroughActive.value)
        assertFalse("Dark backoff must be cleared after upright rescue",
            fsm.currentLivePostureTelemetry().inDarkBackoff)
        assertFalse("Rescue armed flag must reset after recovery",
            fsm.currentLivePostureTelemetry().lowConfidenceRescueArmed)
        fsm.stop()
    }

    @Test
    fun v094_sideLyingUserSittingUpInPitchDark_gravityBucketChangedYieldsAndRescuesCleanly() = runTest {
        var probeIdx = 0
        var yieldCount = 0
        var liveDisplay = ScreenOrientation.PORTRAIT
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { _ ->
                probeIdx++
                if (probeIdx == 1) {
                    matched(ScreenOrientation.PORTRAIT)
                } else {
                    ProbeExecutionResult(
                        sensorOrientationDeg = 270, captureMs = 100L, inferMs = 30L,
                        totalPasses = 4, meanLuma = 4f, usedLowLightBoost = true,
                        outcome = ProbeOutcome.NoFaceFound(isDark = true)
                    )
                }
            },
            rotationApplier = applier(
                onApply = { liveDisplay = it },
                onYield = { yieldCount++ }
            ),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { liveDisplay }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.BALANCED,
                fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // 1. User side-lying locked to PORTRAIT (gravity = LANDSCAPE)
        fsm.onLiveGravitySample(88f, isFlat = false, proposedGravity = ScreenOrientation.LANDSCAPE, continuousCcwDeg = 90f, unitZ = 0.05f)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 30f, peakExcursionDeg = 30f, pitchDeltaDeg = 5f,
                gravityBucketChanged = true, isFaceUpFlat = false, isFaceDownFlat = false, isBedPosture = true
            )
        )
        runCurrent()
        assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
        assertEquals(0, yieldCount)

        // 2. User physically turns phone to LANDSCAPE upright (gravityBucketChanged = true) in pitch dark ->
        //    NoFaceFound MUST NOT be suppressed by stationary side-lying guard; yields to system as expected!
        advanceTimeBy(1_000L)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.REVERSE_LANDSCAPE,
                delta3DDeg = 90f, peakExcursionDeg = 90f, pitchDeltaDeg = 12f,
                gravityBucketChanged = true, isFaceUpFlat = false, isFaceDownFlat = false, isBedPosture = false
            )
        )
        runCurrent()
        assertEquals("Deliberate gravity bucket change in pitch dark must yield cleanly", 1, yieldCount)
        assertTrue(fsm.isYieldedToSystem.value)
        fsm.stop()
    }

    @Test
    fun v100_passThroughDisabledOrOverlayEngine_neverHoldsHighRateSensorsAwake() = runTest {
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(ScreenOrientation.PORTRAIT) },
            rotationApplier = applier(),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        // Case 1: gravityAlignedPassThroughEnabled = false
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                gravityAlignedPassThroughEnabled = false,
                postSettleRecheckEnabled = false
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT, bypassCooldown = true)
        runCurrent()
        advanceTimeBy(1_000L)
        fsm.onLiveGravitySample(3f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 3f, unitZ = 0.2f)
        assertFalse(
            "Disabled pass-through must never arm PassThroughGuard and block L1 sensor sleep",
            fsm.shouldKeepHighRateSensorsAwake()
        )

        // Case 2: OVERLAY_APP_ONLY on small screen -> pass-through ineligible, must not hold L1 awake
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                outerRotationEngine = dev.rotateyes.core.model.OuterRotationEngine.OVERLAY_APP_ONLY,
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = false
            )
        )
        fsm.onLiveGravitySample(3f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 3f, unitZ = 0.2f)
        assertFalse(
            "OVERLAY_APP_ONLY on small screen must never arm PassThroughGuard and block L1 sensor sleep",
            fsm.shouldKeepHighRateSensorsAwake()
        )
        fsm.stop()
    }

    @Test
    fun v100_staleUnlockOrFoldPendingFlag_neverHoldsHighRateSensorsAwakeAfterTransition() = runTest {
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(ScreenOrientation.PORTRAIT) },
            rotationApplier = applier(),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                recheckOnUnlock = true,
                postSettleRecheckEnabled = false
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onScreenOff()
        fsm.onScreenUnlocked(deferIfMovingDelayMs = 200L)
        // Simulate moving while unlocking so pendingUnlockRecheck gets armed, then switch to Launcher lock
        fsm.onMotionEvent(MotionEvent.Moving(ScreenOrientation.PORTRAIT, 60f, 15f))
        advanceTimeBy(300L)
        runCurrent()
        fsm.onForegroundAppChanged("com.miui.home", dev.rotateyes.core.display.WindowCategory.HOME_DESKTOP)
        fsm.onForegroundAppChanged("com.example.app", dev.rotateyes.core.display.WindowCategory.NORMAL_APP)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 5f, peakExcursionDeg = 5f, pitchDeltaDeg = 2f,
                gravityBucketChanged = false, isFaceUpFlat = false, isFaceDownFlat = false, isBedPosture = false
            )
        )
        runCurrent()
        advanceTimeBy(1_500L)
        runCurrent()
        assertFalse(
            "After settled app transition, stale unlock flag must not keep L2 6DoF awake",
            fsm.shouldKeepHighRateSensorsAwake()
        )
        fsm.stop()
    }

    @Test
    fun v100_screenOffAfterForceFixedClearsControlAndDiagnosticYieldCancelsReapplyWatchdog() = runTest {
        var reapplyCalls = 0
        var liveDisplay = ScreenOrientation.PORTRAIT
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(ScreenOrientation.LANDSCAPE) },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) = Unit
                override fun reapplyOrientation(actualCurrent: ScreenOrientation, desired: ScreenOrientation) {
                    reapplyCalls++
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { liveDisplay }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                postSettleRecheckEnabled = false,
                perAppRules = mapOf("com.game.fixed" to dev.rotateyes.core.model.AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_LEFT))
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

        // 1. Trigger a match whose live display doesn't immediately flip -> arms pendingReapplyWatchdog
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.LANDSCAPE, bypassCooldown = true)
        runCurrent()
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)

        // User yields via Debug screen -> MUST cancel pending reapply watchdog immediately!
        fsm.onDiagnosticYieldedToSystem()
        val beforeAdvance = reapplyCalls
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals("Diagnostic yield must cancel pending reapply watchdog", beforeAdvance, reapplyCalls)
        assertTrue(fsm.isYieldedToSystem.value)

        // 2. Enter ForceFixed app, then turn screen off -> must clear hasAppliedControl cleanly!
        fsm.onForegroundAppChanged("com.game.fixed", dev.rotateyes.core.display.WindowCategory.NORMAL_APP)
        runCurrent()
        fsm.onScreenOff()
        assertFalse(
            "Screen off after ForceFixed must leave hasAppliedControl cleared",
            fsm.currentLivePostureTelemetry().hasAppliedControl
        )
        fsm.stop()
    }

    @Test
    fun v100_debugProbeTimeout_scrubsInFlightDebugPreviewBytes() = runTest {
        val leakedPreview = ByteArray(16) { 0x7F.toByte() }
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { req ->
                req.onDebugPreviewCreated?.invoke(leakedPreview)
                kotlinx.coroutines.delay(20_000L) // exceed probe timeout
                matched(ScreenOrientation.PORTRAIT)
            },
            rotationApplier = applier(),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(
            reason = TriggerReason.MANUAL_DEBUG,
            includeDebugImage = true,
            bypassCooldown = true
        )
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(
            "Timed-out debug probe must zero out transferred preview buffer",
            leakedPreview.all { it == 0.toByte() }
        )
        fsm.stop()
    }

    @Test
    fun v100_preLockedPassThroughDoesNotBlockL1SensorSleep() = runTest {
        var appliedLockCalls = 0
        var passThroughCalls = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(ScreenOrientation.PORTRAIT) },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    appliedLockCalls++
                }
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                    passThroughCalls++
                }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = false
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT, bypassCooldown = true)
        runCurrent()
        advanceTimeBy(1_000L)

        // First enter ACTIVE pass-through at 5° aligned tilt.
        fsm.onLiveGravitySample(
            tiltFromCurrentDeg = 5f,
            isFlat = false,
            proposedGravity = ScreenOrientation.PORTRAIT,
            continuousCcwDeg = 5f,
            unitZ = 0.2f
        )
        assertTrue("Expected ACTIVE pass-through at 5° aligned tilt", fsm.isGravityPassThroughActive.value)
        assertTrue(passThroughCalls > 0)
        val locksBeforePreLock = appliedLockCalls

        // Now tilt to 35° (exits ACTIVE into PRE_LOCKED pass-through state and pre-locks Portrait).
        fsm.onLiveGravitySample(
            tiltFromCurrentDeg = 35f,
            isFlat = false,
            proposedGravity = ScreenOrientation.PORTRAIT,
            continuousCcwDeg = 35f,
            unitZ = 0.2f
        )
        assertFalse("Expected PRE_LOCKED exit from ACTIVE pass-through at 35° tilt", fsm.isGravityPassThroughActive.value)
        assertTrue("Expected PRE_LOCKED to apply pre-lock orientation", appliedLockCalls > locksBeforePreLock)
        assertFalse(
            "Steady PRE_LOCKED posture must allow L1 gyroscope sleep instead of holding L2 awake",
            fsm.shouldKeepHighRateSensorsAwake()
        )
        fsm.stop()
    }

    @Test
    fun v101_sideLyingWithSystemPortraitLockAndFaceMiss_neverFlipsLandscapeOrAutoRotate() = runTest {
        // Exact real-world scenario: System Rotation Lock ON (AUTO=0, USER=0 Portrait),
        // default Tier 3 (RESPONSIVE) + YIELD_TO_SYSTEM + gravityAlignedPassThroughEnabled = true.
        // User starts upright (or directly side-lying), rolls onto side (270° REVERSE_LANDSCAPE),
        // dark face recognition gets NoFaceFound -> yields to system (restores AUTO=0, USER=0).
        // Sustained 270° sideways gravity MUST NEVER trigger upright rescue, force Landscape,
        // or enable AUTO=1 pass-through!
        for (startWithUprightMatch in listOf(false, true)) {
            var systemAuto = 0
            var systemUser = 0 // Portrait lock
            var origAuto: Int? = null
            var origUser: Int? = null
            var probeIdx = 0

            val fsm = RotationStateMachine(
                scope = this,
                probeExecutor = { _ ->
                    probeIdx++
                    if (startWithUprightMatch && probeIdx == 1) {
                        matched(ScreenOrientation.PORTRAIT)
                    } else {
                        ProbeExecutionResult(
                            sensorOrientationDeg = 270, captureMs = 100L, inferMs = 30L,
                            totalPasses = 4, meanLuma = 4f, usedLowLightBoost = true,
                            outcome = ProbeOutcome.NoFaceFound(isDark = true)
                        )
                    }
                },
                rotationApplier = object : RotationApplier {
                    private fun acquire() {
                        if (origAuto == null) {
                            origAuto = systemAuto
                            origUser = systemUser
                        }
                    }
                    override fun applyOrientation(orientation: ScreenOrientation) {
                        acquire()
                        systemAuto = 0
                        systemUser = orientation.surfaceRotation
                    }
                    override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) {
                        acquire()
                        systemUser = alignedOrientation.surfaceRotation
                        systemAuto = 1
                    }
                    override fun yieldToSystem() {
                        origAuto?.let { systemAuto = it }
                        origUser?.let { systemUser = it }
                        origAuto = null
                        origUser = null
                    }
                },
                preconditions = FakePreconditions(),
                clockMs = { testScheduler.currentTime },
                displayOrientationProvider = {
                    if (systemAuto == 0) {
                        ScreenOrientation.fromSurfaceRotation(systemUser)
                    } else {
                        ScreenOrientation.REVERSE_LANDSCAPE
                    }
                }
            )
            fsm.updateSettings(
                AppSettings(
                    sensitivityProfile = SensitivityProfile.RESPONSIVE,
                    fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM,
                    gravityAlignedPassThroughEnabled = true,
                    postSettleRecheckEnabled = false,
                    cooldownMs = 500L
                )
            )
            fsm.start(ScreenOrientation.PORTRAIT)

            if (startWithUprightMatch) {
                // Upright match enters PassThrough (AUTO=1), then tilting sideways pre-locks Portrait (AUTO=0, USER=0).
                fsm.onLiveGravitySample(3f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 3f, unitZ = 0.2f)
                fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT, bypassCooldown = true)
                runCurrent()
                assertTrue(fsm.isGravityPassThroughActive.value)
                assertEquals(1, systemAuto)
                advanceTimeBy(1_000L)
                fsm.onLiveGravitySample(35f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 35f, unitZ = 0.1f)
                assertEquals(0, systemAuto)
                assertEquals(0, systemUser)
            }

            // Now phone settles sideways (270° REVERSE_LANDSCAPE) while user lies on their side -> dark NoFaceFound!
            fsm.onMotionEvent(
                MotionEvent.Settled(
                    proposedGravity = ScreenOrientation.REVERSE_LANDSCAPE,
                    delta3DDeg = 85f,
                    peakExcursionDeg = 85f,
                    pitchDeltaDeg = 5f,
                    gravityBucketChanged = true,
                    isFaceUpFlat = false,
                    isFaceDownFlat = false,
                    isBedPosture = false
                )
            )
            runCurrent()
            assertTrue("Face miss must yield cleanly to system", fsm.isYieldedToSystem.value)
            assertEquals("System Rotation Lock AUTO=0 must be restored", 0, systemAuto)
            assertEquals("System Portrait lock USER=0 must be restored", 0, systemUser)
            assertFalse("Yielded state must NEVER arm lowConfidenceRescue",
                fsm.currentLivePostureTelemetry().lowConfidenceRescueArmed)

            // Stream 10 full seconds (50 samples) of steady 270° sideways gravity with unitZ=0.05 (horizontal side-lying).
            repeat(50) {
                advanceTimeBy(200L)
                fsm.onLiveGravitySample(
                    tiltFromCurrentDeg = 88f,
                    isFlat = false,
                    proposedGravity = ScreenOrientation.REVERSE_LANDSCAPE,
                    continuousCcwDeg = 272f,
                    unitZ = 0.05f
                )
            }
            runCurrent()
            assertEquals("Must NEVER override System Rotation Lock AUTO=0", 0, systemAuto)
            assertEquals("Must NEVER rotate side-lying Portrait lock to Landscape", 0, systemUser)
            assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
            assertTrue(fsm.isYieldedToSystem.value)
            assertFalse("Must NEVER turn on native pass-through after face miss", fsm.isGravityPassThroughActive.value)
            assertFalse("Must allow L1 sensor sleep while yielded", fsm.shouldKeepHighRateSensorsAwake())
            fsm.stop()
        }
    }

    @Test
    fun v101_stuckLandscapeWhileHoldingUpright_yieldsToSystemInsteadOfStationarySideLyingGuard() = runTest {
        var probeIdx = 0
        var yieldCount = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { _ ->
                probeIdx++
                if (probeIdx == 1) {
                    matched(ScreenOrientation.LANDSCAPE)
                } else {
                    ProbeExecutionResult(
                        sensorOrientationDeg = 270, captureMs = 100L, inferMs = 30L,
                        totalPasses = 4, meanLuma = 4f, usedLowLightBoost = true,
                        outcome = ProbeOutcome.NoFaceFound(isDark = true)
                    )
                }
            },
            rotationApplier = applier(onYield = { yieldCount++ }),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { ScreenOrientation.LANDSCAPE }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        // Suppose a wrong dark read locked LANDSCAPE while phone is held upright (PORTRAIT, !isBedPosture).
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT, bypassCooldown = true)
        runCurrent()
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)

        // Small upright adjustment -> dark NoFaceFound (gravityBucketChanged=false, proposedGravity=PORTRAIT, !isBedPosture).
        // MUST NOT be falsely protected as a "side-lying Portrait lock"; must yield cleanly back to system!
        advanceTimeBy(1_000L)
        fsm.onMotionEvent(
            MotionEvent.Settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 32f,
                peakExcursionDeg = 32f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = false,
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals("Stuck Landscape while holding phone upright must yield cleanly to system", 1, yieldCount)
        assertTrue(fsm.isYieldedToSystem.value)
        fsm.stop()
    }

    @Test
    fun v101_keepOnlySealsPassThroughAcrossAmbiguousFailedAndNoFaceFound() = runTest {
        val outcomes = listOf(
            ProbeOutcome.Ambiguous180(ScreenOrientation.PORTRAIT, ScreenOrientation.REVERSE_PORTRAIT, 0.72f, 0.70f),
            ProbeOutcome.Failed("camera_timeout"),
            ProbeOutcome.NoFaceFound(isDark = true)
        )
        for (secondOutcome in outcomes) {
            var idx = 0
            val locks = mutableListOf<ScreenOrientation>()
            var passThroughCount = 0
            val fsm = RotationStateMachine(
                scope = this,
                probeExecutor = {
                    idx++
                    if (idx == 1) matched(ScreenOrientation.PORTRAIT)
                    else ProbeExecutionResult(
                        sensorOrientationDeg = 270, captureMs = 80L, inferMs = 20L,
                        totalPasses = 4, meanLuma = 12f, usedLowLightBoost = false,
                        outcome = secondOutcome
                    )
                },
                rotationApplier = object : RotationApplier {
                    override fun applyOrientation(orientation: ScreenOrientation) { locks += orientation }
                    override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) { passThroughCount++ }
                },
                preconditions = FakePreconditions(),
                clockMs = { testScheduler.currentTime }
            )
            fsm.updateSettings(
                AppSettings(
                    sensitivityProfile = SensitivityProfile.RESPONSIVE,
                    fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                    gravityAlignedPassThroughEnabled = true,
                    postSettleRecheckEnabled = false,
                    cooldownMs = 500L
                )
            )
            fsm.start(ScreenOrientation.PORTRAIT)
            fsm.onLiveGravitySample(3f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 3f, unitZ = 0.2f)
            fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT, bypassCooldown = true)
            runCurrent()
            assertEquals("Expected pass-through on upright face match", 1, passThroughCount)
            assertTrue(fsm.isGravityPassThroughActive.value)
            locks.clear()

            advanceTimeBy(1_000L)
            fsm.onMotionEvent(
                MotionEvent.Settled(
                    proposedGravity = ScreenOrientation.REVERSE_LANDSCAPE,
                    delta3DDeg = 80f,
                    peakExcursionDeg = 80f,
                    pitchDeltaDeg = 5f,
                    gravityBucketChanged = true,
                    isFaceUpFlat = false,
                    isFaceDownFlat = false,
                    isBedPosture = false
                )
            )
            runCurrent()
            assertFalse("KeepOnly on $secondOutcome must seal active AUTO=1 pass-through", fsm.isGravityPassThroughActive.value)
            assertEquals("KeepOnly on $secondOutcome must explicitly lock current orientation", listOf(ScreenOrientation.PORTRAIT), locks)
            fsm.stop()
        }
    }

    @Test
    fun v101_nonFaceVerifiedControlNeverReenablesPassThroughOnSettingToggleOrLiveSample() = runTest {
        val locks = mutableListOf<ScreenOrientation>()
        var passThroughCount = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                ProbeExecutionResult(
                    sensorOrientationDeg = 270, captureMs = 80L, inferMs = 20L,
                    totalPasses = 4, meanLuma = 5f, usedLowLightBoost = false,
                    outcome = ProbeOutcome.NoFaceFound(isDark = true)
                )
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) { locks += orientation }
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) { passThroughCount++ }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                fallbackPolicy = FallbackPolicy.FALLBACK_TO_GRAVITY,
                gravityAlignedPassThroughEnabled = false,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onLiveGravitySample(2f, isFlat = false, proposedGravity = ScreenOrientation.LANDSCAPE, continuousCcwDeg = 90f, unitZ = 0.1f)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.LANDSCAPE, bypassCooldown = true)
        runCurrent()
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), locks)
        assertEquals(0, passThroughCount)

        // Enabling gravityAlignedPassThroughEnabled after a gravity-only fallback must NOT turn on AUTO=1 without a verified face.
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                fallbackPolicy = FallbackPolicy.FALLBACK_TO_GRAVITY,
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        fsm.onLiveGravitySample(1f, isFlat = false, proposedGravity = ScreenOrientation.LANDSCAPE, continuousCcwDeg = 90f, unitZ = 0.1f)
        runCurrent()
        assertEquals("Non-face lock must never enable AUTO=1 pass-through", 0, passThroughCount)
        assertFalse(fsm.isGravityPassThroughActive.value)
        fsm.stop()
    }

    @Test
    fun v101_passThroughBlockedOnHomeDesktopAndNaturalLandscapeUpsideDown90() = runTest {
        var passThroughCount = 0
        val locks = mutableListOf<ScreenOrientation>()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(ScreenOrientation.LANDSCAPE) },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) { locks += orientation }
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) { passThroughCount++ }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        // Natural-landscape tablet: LANDSCAPE (90°) is 180° from REVERSE_LANDSCAPE natural upside-down (mUpsideDownRotation).
        fsm.start(
            initialOrientation = ScreenOrientation.LANDSCAPE,
            initialFoldProfile = DisplayFoldProfile.INNER_UNFOLDED,
            initialIsLargeScreen = true,
            initialIsNaturalLandscape = true
        )
        fsm.onLiveGravitySample(2f, isFlat = false, proposedGravity = ScreenOrientation.LANDSCAPE, continuousCcwDeg = 90f, unitZ = 0.1f)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.LANDSCAPE, bypassCooldown = true)
        runCurrent()
        assertEquals("Landscape-natural tablet must not enable AUTO=1 pass-through at 90°", 0, passThroughCount)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), locks)
        fsm.stop()

        // Home Desktop on large screen with ALLOW_ROTATE must never enable AUTO=1 pass-through.
        var homePassThrough = 0
        val homeLocks = mutableListOf<ScreenOrientation>()
        val homeFsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(ScreenOrientation.PORTRAIT) },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) { homeLocks += orientation }
                override fun enableGravityAlignedPassThrough(alignedOrientation: ScreenOrientation) { homePassThrough++ }
            },
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        homeFsm.updateSettings(
            AppSettings(
                innerLauncherPolicy = dev.rotateyes.core.model.InnerLauncherPolicy.ALLOW_ROTATE,
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        homeFsm.start(
            initialOrientation = ScreenOrientation.PORTRAIT,
            initialFoldProfile = DisplayFoldProfile.INNER_UNFOLDED,
            initialIsLargeScreen = true,
            initialIsNaturalLandscape = false
        )
        homeFsm.onForegroundAppChanged("com.miui.home", WindowCategory.HOME_DESKTOP)
        homeFsm.onLiveGravitySample(2f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT, continuousCcwDeg = 2f, unitZ = 0.1f)
        homeFsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT, bypassCooldown = true)
        runCurrent()
        assertEquals("Home Desktop must never enable AUTO=1 pass-through", 0, homePassThrough)
        assertEquals(listOf(ScreenOrientation.PORTRAIT), homeLocks)
        homeFsm.stop()
    }

    @Test
    fun v101_fallbackToGravityHonorsAllowReversePortraitOffAndHandlesAmbiguousAndFailed() = runTest {
        val outcomes = listOf(
            ProbeOutcome.Ambiguous180(ScreenOrientation.PORTRAIT, ScreenOrientation.REVERSE_PORTRAIT, 0.72f, 0.70f),
            ProbeOutcome.Failed("camera_error"),
            ProbeOutcome.NoFaceFound(isDark = true)
        )
        for (outcome in outcomes) {
            val locks = mutableListOf<ScreenOrientation>()
            val fsm = RotationStateMachine(
                scope = this,
                probeExecutor = {
                    ProbeExecutionResult(
                        sensorOrientationDeg = 270, captureMs = 80L, inferMs = 20L,
                        totalPasses = 4, meanLuma = 5f, usedLowLightBoost = false,
                        outcome = outcome
                    )
                },
                rotationApplier = applier(onApply = { locks += it }),
                preconditions = FakePreconditions(),
                clockMs = { testScheduler.currentTime }
            )
            fsm.updateSettings(
                AppSettings(
                    fallbackPolicy = FallbackPolicy.FALLBACK_TO_GRAVITY,
                    allowReversePortrait = false,
                    postSettleRecheckEnabled = false,
                    cooldownMs = 500L
                )
            )
            fsm.start(ScreenOrientation.PORTRAIT, DisplayFoldProfile.OUTER_OR_SLAB)
            // Gravity is REVERSE_PORTRAIT, but allowReversePortrait is OFF -> must NOT rotate to 180°.
            fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.REVERSE_PORTRAIT, bypassCooldown = true)
            runCurrent()
            assertFalse("Must never lock 180° when allowReversePortrait=false ($outcome)", ScreenOrientation.REVERSE_PORTRAIT in locks)

            // Gravity is LANDSCAPE -> FALLBACK_TO_GRAVITY must follow LANDSCAPE across all 3 miss/failure outcomes.
            locks.clear()
            advanceTimeBy(1_000L)
            fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION, proposedGravity = ScreenOrientation.LANDSCAPE, bypassCooldown = true)
            runCurrent()
            assertEquals("FALLBACK_TO_GRAVITY must follow gravity on $outcome", listOf(ScreenOrientation.LANDSCAPE), locks)
            fsm.stop()
        }
    }

    @Test
    fun v101_cameraBusyStillWithdrawsForcedOverlayOnHomeAndUnlockIntoBusyCameraYieldsAfterGrace() = runTest {
        var forcedOverlayWithdraws = 0
        var launcherSuspends = 0
        val pre = FakePreconditions()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(ScreenOrientation.LANDSCAPE) },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {}
                override fun withdrawForcedOverlay() { forcedOverlayWithdraws++ }
                override fun suspendForLauncher(lockNatural: Boolean, coherentOrientation: ScreenOrientation?) {
                    launcherSuspends++
                }
            },
            preconditions = pre,
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                outerRotationEngine = OuterRotationEngine.OVERLAY_APP_ONLY,
                outerLauncherPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
                cameraBusyPolicy = CameraBusyPolicy.KEEP_LAST_ORIENTATION,
                postSettleRecheckEnabled = false
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onForegroundAppChanged("com.video.call", WindowCategory.NORMAL_APP)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, ScreenOrientation.LANDSCAPE, bypassCooldown = true)
        runCurrent()
        // Video call opens front camera while user goes to Home Desktop (PiP call).
        pre.cameraAvailable = false
        fsm.onExternalCameraBusyChanged(true)
        forcedOverlayWithdraws = 0
        launcherSuspends = 0
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.HOME_DESKTOP)
        assertTrue(
            "Leaving to Home during externalCameraBusy must still withdraw forced overlay (withdraws=$forcedOverlayWithdraws, suspends=$launcherSuspends)",
            forcedOverlayWithdraws > 0 || launcherSuspends > 0
        )
        fsm.stop()

        // Unlock into a busy camera under YIELD_TO_SYSTEM yields cleanly after 500ms grace without clobbering lastReport.
        var yieldCount = 0
        val preUnlock = FakePreconditions()
        val unlockFsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(ScreenOrientation.LANDSCAPE) },
            rotationApplier = applier(onYield = { yieldCount++ }),
            preconditions = preUnlock,
            clockMs = { testScheduler.currentTime }
        )
        unlockFsm.updateSettings(
            AppSettings(
                cameraBusyPolicy = CameraBusyPolicy.YIELD_TO_SYSTEM,
                recheckOnUnlock = false,
                postSettleRecheckEnabled = false
            )
        )
        unlockFsm.start(ScreenOrientation.PORTRAIT)
        unlockFsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, ScreenOrientation.LANDSCAPE, bypassCooldown = true)
        runCurrent()
        val reportBeforeSleep = unlockFsm.lastReport.value
        assertTrue(reportBeforeSleep?.outcome is ProbeOutcome.FaceMatched)
        unlockFsm.onScreenOff()
        preUnlock.cameraAvailable = false
        unlockFsm.onScreenUnlocked(ScreenOrientation.LANDSCAPE)
        runCurrent()
        assertEquals("Grace window should not yield immediately at 0ms", 0, yieldCount)
        advanceTimeBy(600L)
        runCurrent()
        assertEquals("Sustained busy camera on unlock must yield after 500ms grace", 1, yieldCount)
        assertTrue(unlockFsm.isYieldedToSystem.value)
        assertEquals("Unlock busy-camera yield must not clobber lastReport", reportBeforeSleep, unlockFsm.lastReport.value)
        unlockFsm.stop()
    }

    @Test
    fun v101_foldOuterHomeToInnerHomeDoesNotHijackInnerSettingsBeforeFace() = runTest {
        val locks = mutableListOf<ScreenOrientation>()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(ScreenOrientation.LANDSCAPE) },
            rotationApplier = applier(onApply = { locks += it }),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                outerLauncherPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
                innerLauncherPolicy = dev.rotateyes.core.model.InnerLauncherPolicy.ALLOW_ROTATE,
                postSettleRecheckEnabled = false
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT, DisplayFoldProfile.OUTER_OR_SLAB, initialIsLargeScreen = false)
        fsm.onForegroundAppChanged("com.miui.home", WindowCategory.HOME_DESKTOP)
        locks.clear()

        // Unfolding directly on Home Desktop (Outer Home -> Inner Home ALLOW_ROTATE) must NOT write a stale lock before first face!
        fsm.onFoldProfileChanged(
            newProfile = DisplayFoldProfile.INNER_UNFOLDED,
            liveOrientation = ScreenOrientation.PORTRAIT,
            proposedGravity = ScreenOrientation.PORTRAIT,
            isLargeScreen = true,
            incoming = ForegroundWindow("com.miui.home", WindowCategory.HOME_DESKTOP)
        )
        assertTrue("Unfolding Outer Home -> Inner Home must not write stale orientation before probe", locks.isEmpty())
        fsm.stop()
    }

    @Test
    fun v101_allowReversePortraitToggledOffExits180AndPitchNudgeDisabledIgnoresNudge() = runTest {
        val locks = mutableListOf<ScreenOrientation>()
        var probes = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probes++
                matched(ScreenOrientation.REVERSE_PORTRAIT)
            },
            rotationApplier = applier(onApply = { locks += it }),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                allowReversePortrait = true,
                pitchNudgeEnabled = false,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT, DisplayFoldProfile.OUTER_OR_SLAB)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, ScreenOrientation.REVERSE_PORTRAIT, bypassCooldown = true)
        runCurrent()
        assertEquals(ScreenOrientation.REVERSE_PORTRAIT, fsm.currentOrientation.value)
        assertEquals(1, probes)

        // Pitch nudge while disabled must be ignored completely.
        advanceTimeBy(1_000L)
        fsm.onMotionEvent(
            MotionEvent.PitchNudge(
                proposedGravity = ScreenOrientation.PORTRAIT,
                detection = PitchNudgeDetection(
                    axis = PitchNudgeAxis.X_POS,
                    pitchAngleDeg = 18f,
                    peakSpeedDegPerSec = 140f,
                    offAxisDeg = 3f,
                    axisPurity = 0.92f
                ),
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = false
            )
        )
        runCurrent()
        assertEquals("PitchNudge must be ignored when pitchNudgeEnabled=false", 1, probes)

        // Disabling allowReversePortrait while currently locked at 180° must immediately exit to PORTRAIT.
        locks.clear()
        fsm.updateSettings(
            AppSettings(
                allowReversePortrait = false,
                pitchNudgeEnabled = false,
                postSettleRecheckEnabled = false,
                cooldownMs = 500L
            )
        )
        assertEquals(ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
        assertEquals(listOf(ScreenOrientation.PORTRAIT), locks)
        fsm.stop()
    }

    @Test
    fun v101_multiWindowSuspensionClearsForceFixedGameAndRestoresCleanControl() = runTest {
        val recentsApplier = RecentsApplier()
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = { matched(ScreenOrientation.PORTRAIT) },
            rotationApplier = recentsApplier,
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                perAppRules = mapOf("com.game.foo" to AppScreenRules(AppRotationRule.FORCE_LANDSCAPE_RIGHT)),
                postSettleRecheckEnabled = false
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.onForegroundAppChanged("com.game.foo", WindowCategory.NORMAL_APP)
        assertEquals(listOf("fixed-270"), recentsApplier.actions)
        assertEquals(EffectiveForegroundOverride.ForceFixed(ScreenOrientation.REVERSE_LANDSCAPE), fsm.activeForegroundOverride.value)

        // Game enters Split-Screen or Freeform-only mode -> Accessibility emits packageName = "" (multi-window suspended).
        recentsApplier.actions.clear()
        fsm.onForegroundAppChanged("", WindowCategory.NORMAL_APP)
        assertEquals(EffectiveForegroundOverride.None, fsm.activeForegroundOverride.value)
        assertTrue(
            "Suspending ForceFixed for multi-window must release/withdraw the fixed game lock: ${recentsApplier.actions}",
            recentsApplier.actions.contains("release")
        )
        fsm.stop()
    }

    @Test
    fun v102_stuckUpsideDown180AgainstUprightGravity_yieldsInsteadOfSideLyingOrAmbiguous180Trap() = runTest {
        for (secondOutcome in listOf(
            ProbeOutcome.NoFaceFound(isDark = true),
            ProbeOutcome.Ambiguous180(ScreenOrientation.REVERSE_PORTRAIT, ScreenOrientation.PORTRAIT, 0.50f, 0.45f)
        )) {
            var probeIdx = 0
            var yieldCount = 0
            val fsm = RotationStateMachine(
                scope = this,
                probeExecutor = {
                    probeIdx++
                    if (probeIdx == 1) {
                        matched(ScreenOrientation.REVERSE_PORTRAIT)
                    } else {
                        ProbeExecutionResult(
                            sensorOrientationDeg = 270, captureMs = 80L, inferMs = 20L,
                            totalPasses = 4, meanLuma = 42f, usedLowLightBoost = false,
                            outcome = secondOutcome
                        )
                    }
                },
                rotationApplier = applier(onYield = { yieldCount++ }),
                preconditions = FakePreconditions(),
                clockMs = { testScheduler.currentTime },
                displayOrientationProvider = { ScreenOrientation.REVERSE_PORTRAIT }
            )
            fsm.updateSettings(
                AppSettings(
                    sensitivityProfile = SensitivityProfile.RESPONSIVE,
                    fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM,
                    postSettleRecheckEnabled = false,
                    cooldownMs = 500L
                )
            )
            fsm.start(
                initialOrientation = ScreenOrientation.PORTRAIT,
                initialFoldProfile = DisplayFoldProfile.INNER_UNFOLDED,
                initialIsLargeScreen = true
            )
            fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT, bypassCooldown = true)
            runCurrent()
            assertEquals(ScreenOrientation.REVERSE_PORTRAIT, fsm.currentOrientation.value)

            // User lies in bed (isBedPosture = true) holding phone upright (proposedGravity = PORTRAIT 0°)
            // while screen is stuck 180° opposite (REVERSE_PORTRAIT). Moving without changing gravity bucket
            // MUST yield back to system instead of pretending 180° is a "side-lying lock"!
            advanceTimeBy(1_000L)
            fsm.onMotionEvent(
                MotionEvent.Settled(
                    proposedGravity = ScreenOrientation.PORTRAIT,
                    delta3DDeg = 30f,
                    peakExcursionDeg = 30f,
                    pitchDeltaDeg = 10f,
                    gravityBucketChanged = false,
                    isFaceUpFlat = false,
                    isFaceDownFlat = false,
                    isBedPosture = true
                )
            )
            runCurrent()
            assertEquals("Stuck 180° against upright 0° gravity must yield cleanly on $secondOutcome", 1, yieldCount)
            assertTrue(fsm.isYieldedToSystem.value)
            fsm.stop()
        }
    }

    @Test
    fun v102_stuck180AutoArmsUprightRescueInReclinedBedUnderYieldToSystem_andTypingWobbleFiltered() = runTest {
        var probes = 0
        var yieldCount = 0
        val applied = mutableListOf<ScreenOrientation>()
        var liveDisplay = ScreenOrientation.PORTRAIT
        var nextFace = ScreenOrientation.REVERSE_PORTRAIT

        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                probes++
                matched(nextFace)
            },
            rotationApplier = applier(
                onApply = { applied += it; liveDisplay = it },
                onYield = { yieldCount++ }
            ),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { liveDisplay }
        )
        fsm.updateSettings(
            AppSettings(
                sensitivityProfile = SensitivityProfile.RESPONSIVE,
                fallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM,
                allowReversePortrait = true,
                gravityAlignedPassThroughEnabled = true,
                postSettleRecheckEnabled = false,
                pitchNudgeEnabled = true,
                cooldownMs = 400L
            )
        )
        fsm.start(
            initialOrientation = ScreenOrientation.PORTRAIT,
            initialFoldProfile = DisplayFoldProfile.INNER_UNFOLDED,
            initialIsNaturalLandscape = false,
            initialIsLargeScreen = true
        )

        // 1. Stuck upside-down 180° lock while user holds phone upright reclined in bed (uZ = -0.50, tilt = 5°):
        //    even under YIELD_TO_SYSTEM with ZERO camera opens, upright rescue auto-arms and unwinds back to PORTRAIT!
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, proposedGravity = ScreenOrientation.PORTRAIT, bypassCooldown = true)
        runCurrent()
        assertEquals(ScreenOrientation.REVERSE_PORTRAIT, fsm.currentOrientation.value)
        val probesBeforeRescue = probes

        repeat(10) {
            advanceTimeBy(200L)
            fsm.onLiveGravitySample(
                tiltFromCurrentDeg = 175f,
                isFlat = false,
                proposedGravity = ScreenOrientation.PORTRAIT,
                continuousCcwDeg = 5f,
                unitZ = -0.50f
            )
        }
        runCurrent()
        assertEquals("Reclined upright holding must zero-camera auto-rescue stuck 180° to PORTRAIT", ScreenOrientation.PORTRAIT, fsm.currentOrientation.value)
        assertEquals("Auto-rescue must open camera 0 additional times", probesBeforeRescue, probes)
        assertTrue("Under YIELD_TO_SYSTEM, rescue writes upright and yields cleanly", yieldCount >= 1 && fsm.isYieldedToSystem.value)

        // 2. Establish aligned face-verified PORTRAIT -> weak perpendicular ±Y two-thumb typing wobble is ignored,
        //    while deliberate aligned +X pitch-nudge triggers immediately!
        advanceTimeBy(600L)
        nextFace = ScreenOrientation.PORTRAIT
        fsm.onLiveGravitySample(3f, false, ScreenOrientation.PORTRAIT, continuousCcwDeg = 3f, unitZ = -0.45f)
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION, proposedGravity = ScreenOrientation.PORTRAIT)
        runCurrent()
        val probesAligned = probes
        fsm.onMotionEvent(
            MotionEvent.PitchNudge(
                proposedGravity = ScreenOrientation.PORTRAIT,
                detection = dev.rotateyes.core.motion.PitchNudgeDetection(
                    axis = dev.rotateyes.core.motion.PitchNudgeAxis.Y_POS,
                    pitchAngleDeg = 11f,
                    peakSpeedDegPerSec = 72f,
                    offAxisDeg = 3f,
                    axisPurity = 0.85f
                ),
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = true
            )
        )
        runCurrent()
        assertEquals("Weak perpendicular ±Y typing wobble while aligned & verified must be ignored", probesAligned, probes)

        fsm.onMotionEvent(
            MotionEvent.PitchNudge(
                proposedGravity = ScreenOrientation.PORTRAIT,
                detection = dev.rotateyes.core.motion.PitchNudgeDetection(
                    axis = dev.rotateyes.core.motion.PitchNudgeAxis.X_POS,
                    pitchAngleDeg = 12f,
                    peakSpeedDegPerSec = 75f,
                    offAxisDeg = 2f,
                    axisPurity = 0.90f
                ),
                isFaceUpFlat = false,
                isFaceDownFlat = false,
                isBedPosture = true
            )
        )
        runCurrent()
        assertEquals("Deliberate aligned +X pitch-nudge must still fire immediately", probesAligned + 1, probes)

        // 3. During active pass-through, if OS changes live display rotation, onDisplayChangeHint revokes passThrough!
        assertTrue(fsm.isGravityPassThroughActive.value)
        liveDisplay = ScreenOrientation.LANDSCAPE
        fsm.onDisplayChangeHint()
        assertEquals(ScreenOrientation.LANDSCAPE, fsm.currentOrientation.value)
        assertFalse("OS rotation during pass-through must immediately clear passThrough", fsm.isGravityPassThroughActive.value)
        fsm.stop()
    }
}
