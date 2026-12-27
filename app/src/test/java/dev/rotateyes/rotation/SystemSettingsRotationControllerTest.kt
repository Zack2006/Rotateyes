// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.rotation

import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.ScreenOrientation.LANDSCAPE
import dev.rotateyes.core.model.ScreenOrientation.PORTRAIT
import dev.rotateyes.core.model.ScreenOrientation.REVERSE_LANDSCAPE
import org.junit.Assert.*
import org.junit.Test

class SystemSettingsRotationControllerTest {
    private class Store : RotationSettings {
        var auto = 0
        var rotation: Int? = 3
        var permission = true
        var rejectNextAuto = false
        val writes = mutableListOf<String>()
        var pending: Runnable? = null
        override fun canWrite() = permission
        override fun read() = SystemRotationSnapshot(permission, auto, rotation)
        override fun writeAuto(value: Int): Boolean {
            if (rejectNextAuto) {
                rejectNextAuto = false
                return false
            }
            writes += "auto=$value"
            auto = value
            return true
        }
        override fun writeRotation(value: Int): Boolean {
            writes += "rotation=$value"
            rotation = value
            return true
        }
        override fun schedule(delayMs: Long, task: Runnable) {
            check(pending == null)
            pending = task
        }
        override fun cancel(task: Runnable) {
            if (pending === task) pending = null
        }
    }

    private val store = Store()
    private val controller = SystemSettingsRotationController(store)

    @Test fun yieldRestoresOriginalDirectionAndSwitchAcrossModesExactlyOnce() {
        val original = store.read()
        controller.applyOrientation(LANDSCAPE)
        controller.forceSystemAutoRotate()
        controller.enableGravityAlignedPassThrough(PORTRAIT)
        controller.suspendForLauncher(true, null)
        controller.yieldToSystem()
        assertNull(store.pending)
        assertEquals(original, store.read())
        store.writes.clear()
        controller.release()
        assertTrue(store.writes.isEmpty())
    }

    @Test fun forcedRuleSnapshotBelongsToControllerUntilYieldOrPanelChange() {
        store.auto = 1
        val original = store.read()
        assertFalse(controller.holdsSnapshot)
        controller.applyForceFixedOrientation(LANDSCAPE)
        assertTrue(controller.holdsSnapshot)
        controller.yieldToSystem()
        assertFalse(controller.holdsSnapshot)
        assertNull(store.pending)
        assertEquals(original, store.read())

        controller.applyForceFixedOrientation(PORTRAIT)
        controller.onFoldProfileChanged(DisplayFoldProfile.INNER_UNFOLDED)
        assertFalse(controller.holdsSnapshot)
        store.writes.clear()
        controller.yieldToSystem()
        assertTrue(store.writes.isEmpty())
    }

    @Test fun repeatedTargetsDoNotRewriteAStableLock() {
        repeat(100) { controller.applyOrientation(LANDSCAPE) }
        assertEquals(listOf("rotation=1"), store.writes)
        assertFalse(controller.needsReassert(LANDSCAPE))
    }

    @Test fun delayedVerificationSurvivesDuplicateEventsAndUsesLatestDirection() {
        store.auto = 1
        controller.applyOrientation(PORTRAIT)
        controller.applyOrientation(PORTRAIT)
        controller.applyOrientation(LANDSCAPE)
        store.rotation = 3 // OEM overwrote the target during AUTO 1 -> 0.
        store.pending!!.run()
        assertEquals(1, store.rotation)
        controller.release()
        assertEquals(1, store.auto)
        assertEquals(3, store.rotation)
    }

    @Test fun foldDropsPendingWritesAndPreviousPanelSnapshot() {
        store.auto = 1
        controller.applyOrientation(LANDSCAPE)
        controller.onFoldProfileChanged(DisplayFoldProfile.INNER_UNFOLDED)
        assertNull(store.pending)
        store.rotation = 2
        controller.applyOrientation(REVERSE_LANDSCAPE)
        controller.release()
        assertEquals(0, store.auto)
        assertEquals(2, store.rotation)
    }

    @Test fun autoTransitionFailureRollsBackTheFirstWrite() {
        store.auto = 1
        store.rejectNextAuto = true
        val before = store.read()
        controller.applyOrientation(PORTRAIT)
        assertEquals(before, store.read())
        assertNull(store.pending)
        assertTrue(controller.needsReassert(PORTRAIT))
    }

    @Test fun missingSnapshotOrPermissionPreventsWrites() {
        store.rotation = null
        controller.applyOrientation(PORTRAIT)
        store.rotation = 1
        store.permission = false
        controller.forceSystemAutoRotate()
        controller.release()
        assertTrue(store.writes.isEmpty())
    }

    @Test fun reassertPulsesOnlyOncePerBlockedTarget() {
        controller.applyOrientation(LANDSCAPE)
        store.writes.clear()
        repeat(5) {
            controller.reapplyOrientation(PORTRAIT, LANDSCAPE)
            controller.applyOrientation(LANDSCAPE)
        }
        assertEquals(listOf("rotation=0", "rotation=1"), store.writes)
    }

    @Test fun forceFixedPulsesWhenStoredRotationMatchesButLiveDisplayDiffers() {
        var liveDisplay = PORTRAIT
        val ctrl = SystemSettingsRotationController(store) { liveDisplay }
        store.auto = 0
        store.rotation = LANDSCAPE.surfaceRotation
        store.writes.clear()

        ctrl.applyForceFixedOrientation(LANDSCAPE)
        assertEquals(listOf("rotation=0", "rotation=1"), store.writes)
    }

    @Test fun confirmedDisplaySuccessRearmsOnePulseForLaterGameTakeover() {
        var actual = LANDSCAPE
        val ctrl = SystemSettingsRotationController(store) { actual }
        repeat(100) {
            ctrl.onDisplayObserved(actual)
            ctrl.applyForceFixedOrientation(REVERSE_LANDSCAPE)
        }
        assertEquals(listOf("rotation=1", "rotation=3"), store.writes)
        store.writes.clear()
        actual = REVERSE_LANDSCAPE
        ctrl.onDisplayObserved(actual)
        assertTrue(store.writes.isEmpty())
        actual = LANDSCAPE
        repeat(100) { ctrl.applyForceFixedOrientation(REVERSE_LANDSCAPE) }
        assertEquals(listOf("rotation=1", "rotation=3"), store.writes)
    }

    @Test fun yieldToLockedSnapshotWritesRotationBeforeDisablingAuto() {
        store.auto = 0
        store.rotation = 0
        controller.forceSystemAutoRotate()
        store.rotation = 1
        store.writes.clear()

        controller.yieldToSystem()
        val autoIdx = store.writes.indexOf("auto=0")
        val firstRotIdx = store.writes.indexOf("rotation=0")
        assertTrue("Expected rotation=0 before auto=0, got ${store.writes}", firstRotIdx in 0 until autoIdx)
        assertEquals(0, store.auto)
        assertEquals(0, store.rotation)
    }

    @Test fun aDequeuedOldPanelVerificationCannotOverwriteOrDisarmItsReplacement() {
        store.auto = 1
        controller.applyOrientation(LANDSCAPE)
        val stale = checkNotNull(store.pending)
        controller.onFoldProfileChanged(DisplayFoldProfile.INNER_UNFOLDED)
        store.auto = 1
        controller.applyOrientation(PORTRAIT)
        val active = checkNotNull(store.pending)
        store.rotation = 3
        store.writes.clear()
        stale.run()
        assertTrue(store.writes.isEmpty())
        controller.yieldToSystem()
        assertNull(store.pending)
        store.writes.clear()
        active.run()
        assertTrue(store.writes.isEmpty())
    }

    @Test fun screenOffCancelsVerificationWhilePreservingTheRestoreSnapshot() {
        store.auto = 1
        val saved = store.read()
        controller.applyForceFixedOrientation(LANDSCAPE)
        val stale = checkNotNull(store.pending)
        controller.onScreenOff()
        assertNull(store.pending)
        assertTrue(controller.holdsSnapshot)
        store.rotation = 2
        store.writes.clear()
        stale.run()
        assertTrue(store.writes.isEmpty())
        controller.yieldToSystem()
        assertEquals(saved, store.read())
    }

    @Test fun pendingVerificationChecksTheLivePanelAndKeyguardBeforeAnyWrite() {
        var mayVerify = true
        val ctrl = SystemSettingsRotationController(
            store, verificationDisplay = { if (mayVerify) PORTRAIT else null }
        ) { PORTRAIT }
        store.auto = 1
        val saved = store.read()
        ctrl.applyForceFixedOrientation(LANDSCAPE)
        val delayed = checkNotNull(store.pending)
        mayVerify = false // Display changed before its broadcast.
        store.rotation = 3
        store.writes.clear()
        delayed.run()
        assertTrue(store.writes.isEmpty())
        assertTrue(ctrl.holdsSnapshot)
        ctrl.yieldToSystem()
        assertEquals(saved, store.read())
    }

    @Test fun delayedVerificationDoesNotPrematurelyPulseOrExhaustReapplyPulse() {
        var liveDisplay = PORTRAIT
        val ctrl = SystemSettingsRotationController(
            store,
            verificationDisplay = { liveDisplay },
            displayOrientationProvider = { liveDisplay }
        )
        store.auto = 1
        store.rotation = 0
        ctrl.applyOrientation(LANDSCAPE)
        val delayed = checkNotNull(store.pending)
        store.writes.clear()

        // At 120ms, Settings already hold AUTO=0 and USER=1 while the 300ms rotation animation
        // hasn't finished (liveDisplay is still PORTRAIT). scheduleVerify MUST NOT pulse or burn
        // hasPulsedForTarget!
        delayed.run()
        assertTrue("120ms verify must not pulse when Settings already match target: ${store.writes}", store.writes.isEmpty())

        // Later, if a blocked window genuinely requires a reapply pulse, the single pulse MUST still work!
        ctrl.reapplyOrientation(PORTRAIT, LANDSCAPE)
        assertEquals(listOf("rotation=0", "rotation=1"), store.writes)
    }

    @Test fun yieldToSystemRetriesTransientFailureAndRespectsUserEditOrNewOwner() {
        // Case A: transient writeAuto failure on restore schedules a bounded retry that succeeds.
        store.auto = 1
        store.rotation = 0
        controller.applyOrientation(LANDSCAPE)
        store.writes.clear()
        store.rejectNextAuto = true
        controller.yieldToSystem()
        assertFalse(controller.holdsSnapshot)
        assertNotNull("Transient restore failure must schedule a bounded retry", store.pending)
        assertEquals(0, store.auto)
        val firstRetry = checkNotNull(store.pending)
        store.pending = null
        firstRetry.run()
        assertNull("Successful retry must not schedule another retry", store.pending)
        assertEquals(1, store.auto)
        assertEquals(0, store.rotation)

        // Case B: if the user manually edits USER_ROTATION to an unrelated value before retry fires,
        // retry MUST abort and never overwrite the user's manual choice.
        store.auto = 1
        store.rotation = 0
        controller.applyOrientation(LANDSCAPE)
        store.writes.clear()
        store.rejectNextAuto = true
        controller.yieldToSystem()
        val retryAfterUserEdit = checkNotNull(store.pending)
        store.pending = null
        store.rotation = 2 // Neither lastWrittenRotation (1) nor saved.userRotation (0).
        store.writes.clear()
        retryAfterUserEdit.run()
        assertNull("Aborted retry after user edit must not reschedule", store.pending)
        assertTrue("Retry must abort after an unattributable user edit: ${store.writes}", store.writes.isEmpty())
        assertEquals(2, store.rotation)

        // Case C: a new owner acquiring control cancels any pending restore retry immediately.
        store.auto = 1
        store.rotation = 0
        controller.applyOrientation(LANDSCAPE)
        store.rejectNextAuto = true
        controller.yieldToSystem()
        val staleRetry = checkNotNull(store.pending)
        controller.applyOrientation(REVERSE_LANDSCAPE)
        store.writes.clear()
        staleRetry.run()
        assertTrue("Stale restore retry must be ignored after new owner acquires: ${store.writes}", store.writes.isEmpty())
        assertTrue(controller.holdsSnapshot)
    }

    @Test fun cancelPendingVerifyCancelsDelayedVerifyWhilePreservingOriginalSnapshot() {
        store.auto = 1
        store.rotation = 0
        val saved = store.read()
        controller.applyOrientation(LANDSCAPE)
        val cancelledVerify = checkNotNull(store.pending)

        controller.cancelPendingVerify()
        assertNull("cancelPendingVerify must remove delayed verify callback", store.pending)
        assertTrue("cancelPendingVerify must preserve original restore snapshot", controller.holdsSnapshot)

        store.rotation = 3
        store.writes.clear()
        cancelledVerify.run()
        assertTrue("Cancelled verify runnable must no-op if already dequeued", store.writes.isEmpty())

        controller.yieldToSystem()
        assertEquals(saved, store.read())
    }
}

