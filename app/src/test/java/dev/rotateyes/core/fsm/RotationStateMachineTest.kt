// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.fsm

import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.display.ForegroundRuleSession
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.CameraBusyPolicy
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.RuleScreenScope
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.core.motion.MotionEvent
import dev.rotateyes.core.motion.PitchNudgeAxis
import dev.rotateyes.core.motion.PitchNudgeDetection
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
        var canWrite: Boolean = true
    ) : PreconditionChecker {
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
            perAppRules = mapOf(game to AppRotationRule.FORCE_LANDSCAPE_RIGHT),
            perAppRuleScopes = mapOf(game to RuleScreenScope.OUTER_ONLY)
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
            perAppRules = mapOf(game to AppRotationRule.FORCE_LANDSCAPE_RIGHT),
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
        fsm.updateSettings(AppSettings(perAppRules = mapOf("game" to AppRotationRule.FORCE_LANDSCAPE_RIGHT)))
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
            perAppRules = mapOf("game" to AppRotationRule.FORCE_LANDSCAPE_RIGHT),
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
        fsm.updateSettings(AppSettings(perAppRules = mapOf("fixed" to AppRotationRule.FORCE_LANDSCAPE_RIGHT)))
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
    fun runningRuleSession_requiresActualStableRightLandscapeEvenAfterStartupChecksExpire() = runTest {
        val game = "com.miHoYo.Yuanshen"
        val right = ScreenOrientation.REVERSE_LANDSCAPE
        val left = ScreenOrientation.LANDSCAPE
        var actual = left
        var releases = 0
        var probes = 0
        val settings = AppSettings(
            perAppRules = mapOf(game to AppRotationRule.FORCE_LANDSCAPE_RIGHT),
            perAppLaunchOnly = setOf(game)
        )
        lateinit var fsm: RotationStateMachine
        val visit = ForegroundRuleSession(
            this, stillDisplayed = { it == actual },
            onHandoff = { owner -> fsm.onRunningRuleReady(owner) }
        )
        visit.enter(game, WindowCategory.NORMAL_APP, settings) {
            DisplayGeometry.fromMetrics(2244, 1080, 2.75f, actual.surfaceRotation)
        }
        fsm = RotationStateMachine(this, { probes++; matched(left) }, object : RotationApplier {
            override fun applyOrientation(orientation: ScreenOrientation) = Unit
            override fun needsForceFixedReassert(orientation: ScreenOrientation): Boolean {
                visit.onDisplaySample(actual)
                return actual != orientation
            }
            override fun finishLaunchLock(orientation: ScreenOrientation) {
                assertEquals(right, orientation)
                releases++
            }
        }, FakePreconditions(), { testScheduler.currentTime })
        fsm.foregroundRuleProvider = visit::overrideFor
        fsm.updateSettings(settings)
        fsm.onForegroundAppChanged(game, false)
        fsm.start(left)
        advanceTimeBy(8_000)
        assertEquals(0, releases)
        actual = right
        fsm.onDisplayChangeHint()
        advanceTimeBy(400)
        actual = left
        fsm.onDisplayChangeHint()
        advanceTimeBy(3_000)
        assertEquals(0, releases)
        actual = right
        fsm.onDisplayChangeHint()
        advanceTimeBy(3_000)
        assertEquals(1, releases)
        assertEquals(0, probes)
        assertEquals(EffectiveForegroundOverride.None, fsm.activeForegroundOverride.value)
        assertEquals(right, fsm.currentOrientation.value)
    }

    @Test
    fun runningMasterSwitch_preservesLaunchUntilFreshMotionAndCancelsFixedGuard() = runTest {
        val right = ScreenOrientation.REVERSE_LANDSCAPE
        val left = ScreenOrientation.LANDSCAPE
        val requests = mutableListOf<TriggerReason>()
        val writes = mutableListOf<String>()
        var phase: EffectiveForegroundOverride = EffectiveForegroundOverride.ForceFixed(right)
        val fsm = RotationStateMachine(
            this, { requests += it.reason; matched(left) }, object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) { writes += "ai-${orientation.degrees}" }
                override fun applyForceFixedOrientation(orientation: ScreenOrientation) {
                    writes += "fixed-${orientation.degrees}"
                }
                override fun suspendForLauncher(lockNatural: Boolean, coherentOrientation: ScreenOrientation?) {
                    assertFalse(lockNatural)
                    writes += "withdraw-${coherentOrientation?.degrees}"
                }
                override fun yieldToSystem() = error("Must preserve launch direction")
            }, FakePreconditions(), { testScheduler.currentTime }, { left }
        )
        fsm.foregroundRuleProvider = { pkg -> if (pkg == "game") phase else null }
        fsm.updateSettings(AppSettings(
            perAppRules = mapOf("game" to AppRotationRule.LOCK_CURRENT),
            gravityAlignedPassThroughEnabled = false, postSettleRecheckEnabled = false
        ))
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        runCurrent()
        fsm.onForegroundAppChanged("game", false)
        phase = EffectiveForegroundOverride.None
        fsm.onRunningRuleReady("game")
        fsm.onRunningRuleReady("game")
        fsm.onDisplayChangeHint()
        advanceTimeBy(10_000)
        assertEquals(EffectiveForegroundOverride.None, fsm.activeForegroundOverride.value)
        assertEquals(right, fsm.currentOrientation.value)
        assertEquals(listOf("ai-90", "fixed-270", "withdraw-270"), writes)
        assertEquals(listOf(TriggerReason.SERVICE_STARTED), requests)

        fsm.onMotionEvent(MotionEvent.Settled(left, 90f, 90f, 0f, true, false, false, false))
        runCurrent()
        assertEquals(listOf(TriggerReason.SERVICE_STARTED, TriggerReason.POSTURE_SETTLED), requests)
        assertEquals(left, fsm.currentOrientation.value)
        assertEquals("ai-90", writes.last())
    }

    @Test
    fun launchOnlySystemRules_resumeFromTheLiveScreenAndIgnoreStaleOrLockedCallbacks() = runTest {
        val left = ScreenOrientation.LANDSCAPE
        val right = ScreenOrientation.REVERSE_LANDSCAPE
        for ((rule, initial) in listOf(
            AppRotationRule.SYSTEM_NATIVE to EffectiveForegroundOverride.SystemNative,
            AppRotationRule.SYSTEM_AUTO_ROTATE to EffectiveForegroundOverride.ForceSystemAutoRotate
        )) {
            var phase: EffectiveForegroundOverride? = initial
            var display = left
            val calls = mutableListOf<String>()
            val requests = mutableListOf<TriggerReason>()
            val pre = FakePreconditions()
            val fsm = RotationStateMachine(this, { requests += it.reason; matched(left) }, object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) {
                    calls += "ai-${orientation.degrees}"
                    display = orientation
                }
                override fun forceSystemAutoRotate() { calls += "auto" }
                override fun yieldToSystem() { calls += "release" }
            }, pre, { testScheduler.currentTime }, { display })
            fsm.foregroundRuleProvider = { if (it == "game") phase else null }
            fsm.updateSettings(AppSettings(
                perAppRules = mapOf("game" to rule), perAppLaunchOnly = setOf("game"),
                gravityAlignedPassThroughEnabled = false, postSettleRecheckEnabled = false
            ))
            fsm.start(left)
            fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
            runCurrent()
            fsm.onForegroundAppChanged("game", false)
            val opening = if (rule == AppRotationRule.SYSTEM_NATIVE) "release" else "auto"
            assertEquals(listOf("ai-90", opening), calls)
            phase = null
            fsm.onRunningRuleReady("game")
            phase = EffectiveForegroundOverride.None
            fsm.onRunningRuleReady("other")
            pre.keyguardLocked = true
            fsm.onRunningRuleReady("game")
            pre.keyguardLocked = false
            pre.interactive = false
            fsm.onRunningRuleReady("game")
            assertEquals(initial, fsm.activeForegroundOverride.value)

            display = right
            pre.interactive = true
            fsm.onRunningRuleReady("game")
            fsm.onRunningRuleReady("game")
            advanceTimeBy(6_000)
            assertEquals(listOf("ai-90", opening, "ai-270"), calls)
            assertEquals(right, fsm.currentOrientation.value)
            assertFalse(fsm.isYieldedToSystem.value)
            assertEquals(EffectiveForegroundOverride.None, fsm.activeForegroundOverride.value)
            assertEquals(listOf(TriggerReason.SERVICE_STARTED), requests)
            fsm.onMotionEvent(MotionEvent.Settled(left, 90f, 90f, 0f, true, false, false, false))
            runCurrent()
            assertEquals("ai-90", calls.last())
            assertEquals(listOf(TriggerReason.SERVICE_STARTED, TriggerReason.POSTURE_SETTLED), requests)
            fsm.stop()
        }
    }

    @Test
    fun launchOnlyAutoRotate_yieldsWhenCameraIsBusyButKeepsTheLiveStartingOrientation() = runTest {
        var phase: EffectiveForegroundOverride = EffectiveForegroundOverride.ForceSystemAutoRotate
        val calls = mutableListOf<String>()
        val fsm = RotationStateMachine(this, { error("No probe expected") }, object : RotationApplier {
            override fun applyOrientation(orientation: ScreenOrientation) = error("Camera is busy")
            override fun forceSystemAutoRotate() { calls += "auto" }
            override fun yieldToSystem() { calls += "release" }
        }, FakePreconditions(), displayOrientationProvider = { ScreenOrientation.REVERSE_LANDSCAPE })
        fsm.foregroundRuleProvider = { phase }
        fsm.onForegroundAppChanged("game", false)
        fsm.start(ScreenOrientation.LANDSCAPE)
        fsm.onExternalCameraBusyChanged(true)
        phase = EffectiveForegroundOverride.None
        fsm.onRunningRuleReady("game")
        assertEquals(EffectiveForegroundOverride.None, fsm.activeForegroundOverride.value)
        assertEquals(ScreenOrientation.REVERSE_LANDSCAPE, fsm.currentOrientation.value)
        assertTrue(fsm.isYieldedToSystem.value)
        assertEquals(listOf("auto", "release"), calls)
    }

    @Test
    fun appEntry_assertsMatchingFaceEvenWhenDisplayAlreadyMatches() = runTest {
        val right = ScreenOrientation.REVERSE_LANDSCAPE
        val applied = mutableListOf<ScreenOrientation>()
        val fsm = RotationStateMachine(this, { matched(right) }, applier(onApply = { applied += it }),
            FakePreconditions(), displayOrientationProvider = { right })
        fsm.start(right)
        fsm.triggerManualProbe(TriggerReason.APP_ENTRY)
        runCurrent()
        assertEquals(listOf(right), applied)
        assertEquals(TriggerReason.APP_ENTRY, fsm.lastReport.value?.triggerReason)
    }

    @Test
    fun runningSystemRules_selectNativeRestoreOrForcedAutoWithoutProbing() = runTest {
        val fixed = EffectiveForegroundOverride.ForceFixed(ScreenOrientation.REVERSE_LANDSCAPE)
        val actions = mutableListOf<String>()
        var probes = 0
        var phase: EffectiveForegroundOverride? = fixed
        val fsm = RotationStateMachine(this, { probes++; matched() }, object : RotationApplier {
            override fun applyOrientation(orientation: ScreenOrientation) { actions += "fixed" }
            override fun yieldToSystem() { actions += "restore" }
            override fun forceSystemAutoRotate() { actions += "auto" }
        }, FakePreconditions(), { testScheduler.currentTime })
        fsm.foregroundRuleProvider = { phase }
        fsm.onForegroundAppChanged("a", false)
        fsm.start(ScreenOrientation.PORTRAIT)
        phase = null
        fsm.onRunningRuleReady("a")
        assertEquals(fixed, fsm.activeForegroundOverride.value)
        phase = EffectiveForegroundOverride.SystemNative
        fsm.onRunningRuleReady("a")
        assertEquals(EffectiveForegroundOverride.SystemNative, fsm.activeForegroundOverride.value)
        fsm.triggerManualProbe(TriggerReason.MANUAL_NOTIFICATION)
        phase = fixed
        fsm.onForegroundAppChanged("b", false)
        phase = EffectiveForegroundOverride.ForceSystemAutoRotate
        fsm.onRunningRuleReady("a") // The old package's delayed completion is stale.
        assertEquals(fixed, fsm.activeForegroundOverride.value)
        fsm.onRunningRuleReady("b")
        fsm.onMotionEvent(MotionEvent.Settled(ScreenOrientation.LANDSCAPE, 90f, 90f, 0f, true, false, false, false))
        advanceTimeBy(10_000)
        assertEquals(listOf("fixed", "restore", "fixed", "auto"), actions)
        assertEquals(0, probes)
        assertEquals(EffectiveForegroundOverride.ForceSystemAutoRotate, fsm.activeForegroundOverride.value)
        phase = fixed
        fsm.onForegroundAppChanged("c", false)
        fsm.onScreenOff()
        phase = EffectiveForegroundOverride.None
        fsm.onRunningRuleReady("c")
        assertEquals(ServiceState.PAUSED_SCREEN_OFF, fsm.state.value)
        assertEquals("restore", actions.last())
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
        fsm.updateSettings(AppSettings(perAppRules = rules.associateBy { it.name }))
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
        fsm.updateSettings(AppSettings(perAppRules = mapOf("fixed" to AppRotationRule.FORCE_LANDSCAPE_RIGHT)))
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
        fsm.updateSettings(AppSettings(perAppRules = mapOf("fixed" to AppRotationRule.FORCE_LANDSCAPE_RIGHT)))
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
        fsm.start(ScreenOrientation.PORTRAIT)
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED, ScreenOrientation.LANDSCAPE)
        runCurrent()
        assertEquals(1, passThrough)
        fsm.updateSettings(AppSettings(
            outerRotationEngine = OuterRotationEngine.OVERLAY_APP_ONLY,
            cameraBusyPolicy = CameraBusyPolicy.KEEP_LAST_ORIENTATION
        ))
        assertEquals(2, passThrough)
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
        assertTrue(applied.isEmpty())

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
            rotationApplier = applier(),
            preconditions = FakePreconditions(),
            clockMs = { testScheduler.currentTime }
        )
        fsm.updateSettings(
            AppSettings(
                fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                cooldownMs = 1000L,
                postSettleRecheckEnabled = true,
                settleRetryDelayMs = 1600L,
                settleSecondRetryDelayMs = 2400L
            )
        )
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

        // Lights turn on -> even though face matches PORTRAIT (same as stored currentOrientation),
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
                isBedPosture = false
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
                        residualRollDeg = 18f,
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
                postSettleRecheckEnabled = true
            )
        )
        fsm.start(ScreenOrientation.PORTRAIT)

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
        advanceTimeBy(15000L)
        runCurrent()

        // Tier 1 POWER_SAVER must open camera strictly ONCE (no confirm recheck, no retries)
        assertEquals(listOf(TriggerReason.POSTURE_SETTLED), reasons)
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
                isBedPosture = true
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
                    "com.game.left" to dev.rotateyes.core.model.AppRotationRule.FORCE_LANDSCAPE_LEFT,
                    "com.bank.native" to dev.rotateyes.core.model.AppRotationRule.SYSTEM_NATIVE,
                    "com.video.gyro" to dev.rotateyes.core.model.AppRotationRule.SYSTEM_AUTO_ROTATE,
                    "com.reader.lock" to dev.rotateyes.core.model.AppRotationRule.LOCK_CURRENT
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

        // Brief 28° tilt triggers instant pre-lock (AUTO=0), then user settles straight back at PORTRAIT (delta=4°)
        fsm.onLiveGravitySample(tiltFromCurrentDeg = 28f, isFlat = false, proposedGravity = ScreenOrientation.PORTRAIT)
        assertFalse(fsm.isGravityPassThroughActive.value)
        assertEquals(listOf(ScreenOrientation.PORTRAIT), lockedApplies)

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
                    "com.miHoYo.Yuanshen" to dev.rotateyes.core.model.AppRotationRule.FORCE_LANDSCAPE_LEFT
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
                    "com.miHoYo.Yuanshen" to dev.rotateyes.core.model.AppRotationRule.FORCE_LANDSCAPE_RIGHT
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
    fun schemeAOuterOnlyRule_locksOuterScreenAndYieldsToAiAutomaticallyOnUnfold() = runTest {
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
                    "com.miHoYo.Yuanshen" to dev.rotateyes.core.model.AppRotationRule.FORCE_LANDSCAPE_LEFT
                ),
                perAppRuleScopes = mapOf(
                    "com.miHoYo.Yuanshen" to dev.rotateyes.core.model.RuleScreenScope.OUTER_ONLY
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

        // 1. Open Genshin Impact on outer cover screen -> OUTER_ONLY rule locks LANDSCAPE (90°), 0 probes
        fsm.onForegroundAppChanged("com.miHoYo.Yuanshen", dev.rotateyes.core.display.WindowCategory.NORMAL_APP)
        assertEquals(listOf(ScreenOrientation.LANDSCAPE), forceFixedCalls)
        assertTrue(fsm.activeForegroundOverride.value is dev.rotateyes.core.display.EffectiveForegroundOverride.ForceFixed)
        assertTrue(probeReasons.isEmpty())

        // 2. Unfold Xiaomi 18 Fold while inside Genshin -> OUTER_ONLY lifts cleanly and AI recalibrates inner screen!
        fsm.onFoldProfileChanged(
            newProfile = dev.rotateyes.core.model.DisplayFoldProfile.INNER_UNFOLDED,
            liveOrientation = ScreenOrientation.PORTRAIT,
            isNaturalLandscape = true
        )
        assertEquals(dev.rotateyes.core.display.EffectiveForegroundOverride.None, fsm.activeForegroundOverride.value)
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(listOf(TriggerReason.FOLD_STATE_CHANGED), probeReasons)

        // 3. Fold shut back to cover screen -> OUTER_ONLY immediately re-locks LANDSCAPE (90°)!
        fsm.onFoldProfileChanged(
            newProfile = dev.rotateyes.core.model.DisplayFoldProfile.OUTER_OR_SLAB,
            liveOrientation = ScreenOrientation.PORTRAIT,
            isNaturalLandscape = false
        )
        assertEquals(listOf(ScreenOrientation.LANDSCAPE, ScreenOrientation.LANDSCAPE), forceFixedCalls)
        assertTrue(fsm.activeForegroundOverride.value is dev.rotateyes.core.display.EffectiveForegroundOverride.ForceFixed)
    }

    @Test
    fun schemeABothScopeFixedRule_mapsSemanticallyAcrossWideNaturalLandscapeInnerScreen() = runTest {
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
                    "com.miHoYo.Yuanshen" to dev.rotateyes.core.model.AppRotationRule.FORCE_LANDSCAPE_LEFT
                ),
                perAppRuleScopes = emptyMap() // BOTH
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
}
