// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion

import dev.rotateyes.core.fsm.PreconditionChecker
import dev.rotateyes.core.fsm.ProbeExecutionResult
import dev.rotateyes.core.fsm.RotationApplier
import dev.rotateyes.core.fsm.RotationStateMachine
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.model.TriggerReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@OptIn(ExperimentalCoroutinesApi::class)
class FlatDeskMotionTest {
    private val portrait = ScreenOrientation.PORTRAIT
    private val ready = object : PreconditionChecker {
        override fun isScreenInteractive() = true
        override fun isKeyguardLocked() = false
        override fun isFrontCameraAvailable() = true
    }

    @Test
    fun darkBackoffDoesNotConsumeRejectedDeskTurns() = runTest {
        for (profile in SensitivityProfile.entries) {
            val extreme = profile == SensitivityProfile.EXTREME
            assertEquals(profile.name, 1, probes(profile, 90))
            assertEquals(profile.name, if (extreme) 2 else 1, probes(profile, 45, 45))
            assertEquals(profile.name, if (extreme) 3 else 1, probes(profile, -32, -32, -32))
            assertEquals(profile.name, if (extreme) 4 else 0, probes(profile, 32, -32, 32, -32))
        }
    }

    private fun TestScope.probes(profile: SensitivityProfile, vararg turns: Int): Int {
        val settings = AppSettings(serviceDesiredEnabled = true, sensitivityProfile = profile)
        val config = MotionConfigs.forProfile(profile, settings.pitchNudgeEnabled, landscapeCoarse = false)
        val tracker = MotionSettlementTracker { config }
        var requests = 0
        val fsm = RotationStateMachine(
            scope = this,
            probeExecutor = {
                requests++
                ProbeExecutionResult(270, 100L, 10L, 4, 5f, true, ProbeOutcome.NoFaceFound(isDark = true))
            },
            rotationApplier = object : RotationApplier {
                override fun applyOrientation(orientation: ScreenOrientation) = Unit
            },
            preconditions = ready,
            clockMs = { testScheduler.currentTime },
            displayOrientationProvider = { portrait }
        )
        fsm.onAnchorAcknowledged = tracker::acknowledgeAnchor
        fsm.updateSettings(settings)
        fsm.start(portrait)
        fsm.onForegroundAppChanged("viewer", false)
        val dt = if (profile.lowPowerSensorCadence) 80L else 50L
        var radians = 0.0
        fun sample(step: Double = 0.0) {
            advanceTimeBy(dt)
            val delta = step * PI / 180
            radians += delta
            val pose = PoseSample(
                testScheduler.currentTime, 0f, 0f, 9.81f,
                qz = sin(radians / 2).toFloat(), qw = cos(radians / 2).toFloat(), hasQuaternion = true,
                gyroZRadPerSec = (delta * 1000 / dt).toFloat(), hasGyroscope = true
            )
            fsm.onLiveGravitySample(0f, true, null)
            tracker.onSample(pose, portrait, false, 55f)?.let(fsm::onMotionEvent)
            runCurrent()
        }
        repeat(8) { sample() }
        fsm.triggerManualProbe(TriggerReason.SERVICE_STARTED)
        repeat(22) { sample() }
        assertEquals(1, requests)
        for (turn in turns) {
            repeat(6) { sample(turn / 6.0) }
            repeat(14) { sample() }
        }
        fsm.stop()
        return requests - 1
    }
}
