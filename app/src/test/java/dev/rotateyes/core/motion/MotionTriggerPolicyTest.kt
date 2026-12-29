// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.motion

import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.display.ManifestOrientationClass
import dev.rotateyes.core.display.WindowCategory
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.SensitivityProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionTriggerPolicyTest {

    private fun sampleFace() = FaceDetection(
        x = 60f,
        y = 40f,
        width = 80f,
        height = 90f,
        score = 0.95f,
        rightEye = Point2D(80f, 70f),
        leftEye = Point2D(120f, 70f),
        nose = Point2D(100f, 90f),
        rightMouth = Point2D(85f, 110f),
        leftMouth = Point2D(115f, 110f)
    )

    private fun faceMatch(
        orientation: ScreenOrientation = ScreenOrientation.PORTRAIT,
        rollDeg: Float = 4f
    ) = ProbeOutcome.FaceMatched(
        orientation = orientation,
        detection = sampleFace(),
        residualRollDeg = rollDeg,
        probePassIndex = 0,
        rotatedWidth = 240,
        rotatedHeight = 180,
        cwRotateDeg = 0
    )

    private fun settled(
        proposedGravity: ScreenOrientation? = ScreenOrientation.PORTRAIT,
        delta3DDeg: Float = 30f,
        peakExcursionDeg: Float = delta3DDeg,
        pitchDeltaDeg: Float = 0f,
        gravityBucketChanged: Boolean = false,
        isFaceUpFlat: Boolean = false,
        isFaceDownFlat: Boolean = false,
        isBedPosture: Boolean = false,
        wasFaceUpFlat: Boolean = false,
        wasBedPosture: Boolean = false,
        yawDeltaDeg: Float = 0f,
        isHighPitch: Boolean = false,
        isOverheadBed: Boolean = false,
        wasOverheadBed: Boolean = false
    ) = MotionEvent.Settled(
        proposedGravity = proposedGravity,
        delta3DDeg = delta3DDeg,
        peakExcursionDeg = peakExcursionDeg,
        pitchDeltaDeg = pitchDeltaDeg,
        gravityBucketChanged = gravityBucketChanged,
        isFaceUpFlat = isFaceUpFlat,
        isFaceDownFlat = isFaceDownFlat,
        isBedPosture = isBedPosture,
        wasFaceUpFlat = wasFaceUpFlat,
        wasBedPosture = wasBedPosture,
        yawDeltaDeg = yawDeltaDeg,
        isHighPitch = isHighPitch,
        isOverheadBed = isOverheadBed,
        wasOverheadBed = wasOverheadBed
    )

    @Test
    fun resolveScene_classifiesAllSixScenesWithSafetyBoundaries() {
        fun resolve(
            override: EffectiveForegroundOverride = EffectiveForegroundOverride.None,
            isExplicitFaceRuleActive: Boolean = false,
            foregroundRule: AppRotationRule = AppRotationRule.DEFAULT,
            windowCategory: WindowCategory = WindowCategory.NORMAL_APP,
            manifestOrientation: ManifestOrientationClass = ManifestOrientationClass.FLEXIBLE,
            outerRotationEngine: OuterRotationEngine = OuterRotationEngine.SYSTEM_COHERENT,
            foldProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB,
            isLargeScreen: Boolean = false,
            isNaturalLandscape: Boolean = false,
            liveDisplayOrientation: ScreenOrientation = ScreenOrientation.PORTRAIT
        ) = MotionTriggerPolicy.resolveScene(
            override = override,
            isExplicitFaceRuleActive = isExplicitFaceRuleActive,
            foregroundRule = foregroundRule,
            windowCategory = windowCategory,
            manifestOrientation = manifestOrientation,
            outerRotationEngine = outerRotationEngine,
            foldProfile = foldProfile,
            isLargeScreen = isLargeScreen,
            isNaturalLandscape = isNaturalLandscape,
            liveDisplayOrientation = liveDisplayOrientation
        )

        // S0: Suspended by non-Rotateyes custom rule
        assertEquals(
            ForegroundScene.SUSPENDED_BY_RULE,
            resolve(override = EffectiveForegroundOverride.ForceFixed(ScreenOrientation.LANDSCAPE))
        )
        assertEquals(
            ForegroundScene.SUSPENDED_BY_RULE,
            resolve(override = EffectiveForegroundOverride.ForceSystemAutoRotate)
        )

        // S5: Explicit FOLLOW_ROTATEYES overrides manifest filters
        assertEquals(
            ForegroundScene.EXPLICIT_FACE_RULE,
            resolve(
                isExplicitFaceRuleActive = true,
                foregroundRule = AppRotationRule.FOLLOW_ROTATEYES,
                manifestOrientation = ManifestOrientationClass.PORTRAIT_ONLY
            )
        )

        // S1: Outer launcher / recents
        assertEquals(
            ForegroundScene.OUTER_LAUNCHER,
            resolve(windowCategory = WindowCategory.HOME_DESKTOP)
        )
        assertEquals(
            ForegroundScene.OUTER_LAUNCHER,
            resolve(windowCategory = WindowCategory.RECENTS_OVERVIEW)
        )

        // S2: Outer manifest landscape-only currently in landscape
        assertEquals(
            ForegroundScene.LANDSCAPE_ONLY_GAME,
            resolve(
                manifestOrientation = ManifestOrientationClass.LANDSCAPE_ONLY,
                liveDisplayOrientation = ScreenOrientation.LANDSCAPE
            )
        )
        assertEquals(
            ForegroundScene.FREE_ROTATE,
            resolve(
                manifestOrientation = ManifestOrientationClass.LANDSCAPE_ONLY,
                liveDisplayOrientation = ScreenOrientation.PORTRAIT
            )
        )

        // S3: Outer manifest portrait-only currently in portrait
        assertEquals(
            ForegroundScene.PORTRAIT_DECLARED_APP,
            resolve(
                manifestOrientation = ManifestOrientationClass.PORTRAIT_ONLY,
                liveDisplayOrientation = ScreenOrientation.PORTRAIT
            )
        )
        // Switching to landscape (e.g. fullscreen video / photo viewer) immediately becomes S4 FREE_ROTATE
        assertEquals(
            ForegroundScene.FREE_ROTATE,
            resolve(
                manifestOrientation = ManifestOrientationClass.PORTRAIT_ONLY,
                liveDisplayOrientation = ScreenOrientation.LANDSCAPE
            )
        )

        // Inner unfolded screen, tablets, natural landscape, and overlay engine always become S4 FREE_ROTATE
        assertEquals(
            ForegroundScene.FREE_ROTATE,
            resolve(
                manifestOrientation = ManifestOrientationClass.PORTRAIT_ONLY,
                foldProfile = DisplayFoldProfile.INNER_UNFOLDED
            )
        )
        assertEquals(
            ForegroundScene.FREE_ROTATE,
            resolve(
                manifestOrientation = ManifestOrientationClass.PORTRAIT_ONLY,
                isLargeScreen = true
            )
        )
        assertEquals(
            ForegroundScene.FREE_ROTATE,
            resolve(
                manifestOrientation = ManifestOrientationClass.PORTRAIT_ONLY,
                isNaturalLandscape = true
            )
        )
        assertEquals(
            ForegroundScene.FREE_ROTATE,
            resolve(
                manifestOrientation = ManifestOrientationClass.PORTRAIT_ONLY,
                outerRotationEngine = OuterRotationEngine.OVERLAY_APP_ONLY
            )
        )
    }

    @Test
    fun landscapeOnlyGame_appliesCoarseFilterAcrossAllFiveTiersIncludingExtreme() {
        for (tier in SensitivityProfile.entries) {
            val settings = AppSettings(sensitivityProfile = tier)
            // 50° wobble toward portrait is ignored on ALL 5 tiers
            val wobble = MotionTriggerPolicy.evaluateSettled(
                event = settled(
                    proposedGravity = ScreenOrientation.PORTRAIT,
                    delta3DDeg = 50f,
                    peakExcursionDeg = 55f,
                    gravityBucketChanged = true
                ),
                scene = ForegroundScene.LANDSCAPE_ONLY_GAME,
                settings = settings,
                currentOrientation = ScreenOrientation.LANDSCAPE,
                liveDisplayOrientation = ScreenOrientation.LANDSCAPE,
                hasAppliedControl = true,
                isYieldedToSystem = false,
                inDarkBackoff = false
            )
            assertFalse("Tier $tier should suppress 50° wobble in landscape-only game", wobble.shouldTrigger)
            assertEquals(MotionFilterOutcome.SKIP_LANDSCAPE_COARSE, wobble.outcome)

            // 180° opposite landscape flip always triggers immediately with confirmation disabled
            val flip = MotionTriggerPolicy.evaluateSettled(
                event = settled(
                    proposedGravity = ScreenOrientation.REVERSE_LANDSCAPE,
                    delta3DDeg = 120f,
                    peakExcursionDeg = 125f,
                    gravityBucketChanged = true
                ),
                scene = ForegroundScene.LANDSCAPE_ONLY_GAME,
                settings = settings,
                currentOrientation = ScreenOrientation.LANDSCAPE,
                liveDisplayOrientation = ScreenOrientation.LANDSCAPE,
                hasAppliedControl = true,
                isYieldedToSystem = false,
                inDarkBackoff = false
            )
            assertTrue("Tier $tier must trigger on 180° landscape flip", flip.shouldTrigger)
            assertFalse("Landscape-only game disables redundant confirmation", flip.allowConfirmation)
        }
    }

    @Test
    fun portraitDeclaredApp_suppressesSideLyingSameBucketFidgetOnTiers1To4_butNeverBlocksTransitionsOrTier5() {
        val sideLyingFidget = settled(
            proposedGravity = ScreenOrientation.LANDSCAPE, // side-lying while screen is locked PORTRAIT!
            delta3DDeg = 35f,
            peakExcursionDeg = 40f,
            gravityBucketChanged = false
        )
        for (tier in listOf(
            SensitivityProfile.POWER_SAVER,
            SensitivityProfile.BALANCED,
            SensitivityProfile.RESPONSIVE,
            SensitivityProfile.ULTRA_RESPONSIVE
        )) {
            val d = MotionTriggerPolicy.evaluateSettled(
                event = sideLyingFidget,
                scene = ForegroundScene.PORTRAIT_DECLARED_APP,
                settings = AppSettings(sensitivityProfile = tier),
                currentOrientation = ScreenOrientation.PORTRAIT,
                liveDisplayOrientation = ScreenOrientation.PORTRAIT,
                hasAppliedControl = true,
                isYieldedToSystem = false,
                inDarkBackoff = false
            )
            assertFalse("Tier $tier should suppress 35° same-bucket side-lying fidget in S3", d.shouldTrigger)
            assertFalse("Must NOT acknowledge anchor so large shifts accumulate", d.shouldAcknowledgeAnchor)
            assertEquals(MotionFilterOutcome.SKIP_PORTRAIT_SAME_BUCKET, d.outcome)
        }

        // Tier 5 EXTREME bypasses S3 portrait same-bucket filtering
        val extreme = MotionTriggerPolicy.evaluateSettled(
            event = sideLyingFidget,
            scene = ForegroundScene.PORTRAIT_DECLARED_APP,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.EXTREME),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = false
        )
        assertTrue(extreme.shouldTrigger)

        // Sitting up (gravity crosses back to PORTRAIT from LANDSCAPE) is NOT blocked even when proposed == current
        // Wait: when sitting up, gravityBucketChanged = true, proposedGravity = PORTRAIT, and currentOrientation = PORTRAIT,
        // delta3DDeg = 85° (>= portraitSameBucketMaxDeg) AND gravityBucketChanged = true -> triggers immediately!
        val sitUp = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                gravityBucketChanged = true
            ),
            scene = ForegroundScene.PORTRAIT_DECLARED_APP,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = false
        )
        assertTrue("Sitting up cross-bucket must immediately trigger to restore AUTO=1", sitUp.shouldTrigger)

        // S5 EXPLICIT_FACE_RULE ignores portrait filtering completely
        val explicitRule = MotionTriggerPolicy.evaluateSettled(
            event = sideLyingFidget,
            scene = ForegroundScene.EXPLICIT_FACE_RULE,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = false
        )
        assertTrue("FOLLOW_ROTATEYES must bypass portrait same-bucket filter", explicitRule.shouldTrigger)
    }

    @Test
    fun bounceBackFilter_skipsTiers1To3AndTriggersOnTiers4To5OrLargeSwing() {
        val bounce = settled(
            proposedGravity = ScreenOrientation.LANDSCAPE, // even side-lying
            delta3DDeg = 8f,
            peakExcursionDeg = 42f,
            gravityBucketChanged = false
        )
        for (tier in listOf(
            SensitivityProfile.POWER_SAVER,
            SensitivityProfile.BALANCED,
            SensitivityProfile.RESPONSIVE
        )) {
            val d = MotionTriggerPolicy.evaluateSettled(
                event = bounce,
                scene = ForegroundScene.FREE_ROTATE,
                settings = AppSettings(sensitivityProfile = tier),
                currentOrientation = ScreenOrientation.PORTRAIT,
                liveDisplayOrientation = ScreenOrientation.PORTRAIT,
                hasAppliedControl = true,
                isYieldedToSystem = false,
                inDarkBackoff = false
            )
            assertFalse("Tier $tier should ignore round-trip bounce", d.shouldTrigger)
            assertEquals(MotionFilterOutcome.SKIP_BOUNCE_BACK, d.outcome)
        }

        // Tiers 4 and 5 disable bounce-back filter
        for (tier in listOf(SensitivityProfile.ULTRA_RESPONSIVE, SensitivityProfile.EXTREME)) {
            val d = MotionTriggerPolicy.evaluateSettled(
                event = bounce,
                scene = ForegroundScene.FREE_ROTATE,
                settings = AppSettings(sensitivityProfile = tier),
                currentOrientation = ScreenOrientation.PORTRAIT,
                liveDisplayOrientation = ScreenOrientation.PORTRAIT,
                hasAppliedControl = true,
                isYieldedToSystem = false,
                inDarkBackoff = false
            )
            assertTrue("Tier $tier should trigger on peak 42° even if net delta is small", d.shouldTrigger)
        }

        // Large 62° swing (> 58° Tier 3 cap) triggers under Tier 3
        val largeSwing = MotionTriggerPolicy.evaluateSettled(
            event = bounce.copy(peakExcursionDeg = 62f),
            scene = ForegroundScene.FREE_ROTATE,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = false
        )
        assertTrue("Large 62° swing exceeds Tier 3 bounce cap and must trigger", largeSwing.shouldTrigger)
    }

    @Test
    fun tier3PureUprightPitchFilter_separatesViewingElevationFromSidewaysRollAndYaw() {
        val tier3 = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE)

        // Pure upright viewing elevation adjustment (35° 3D, 34° pitch -> nonPitch ≈ 8.3° < 16°)
        val purePitch = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 35f,
                peakExcursionDeg = 35f,
                pitchDeltaDeg = 34f,
                yawDeltaDeg = 3f
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = tier3,
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = false
        )
        assertFalse("Pure upright pitch shift < 45° should skip under Tier 3", purePitch.shouldTrigger)
        assertTrue("Pure upright pitch skip should smoothly re-anchor", purePitch.shouldAcknowledgeAnchor)
        assertEquals(MotionFilterOutcome.SKIP_PURE_UPRIGHT_PITCH, purePitch.outcome)

        // Sideways roll (25° 3D, 2° pitch -> nonPitch ≈ 24.9° >= 16°) -> triggers immediately!
        val sidewaysRoll = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 25f,
                peakExcursionDeg = 25f,
                pitchDeltaDeg = 2f,
                yawDeltaDeg = 2f
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = tier3,
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = false
        )
        assertTrue("Sideways roll of 25° must trigger under Tier 3", sidewaysRoll.shouldTrigger)

        // Horizontal yaw twist (22° yaw even with small roll) -> triggers immediately!
        val yawTwist = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 24f,
                peakExcursionDeg = 24f,
                pitchDeltaDeg = 20f,
                yawDeltaDeg = 22f
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = tier3,
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = false
        )
        assertTrue("Horizontal yaw >= 16° must not be misclassified as pure pitch", yawTwist.shouldTrigger)

        // Tier 4 disables pure-pitch filtering
        val tier4Pitch = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 35f,
                peakExcursionDeg = 35f,
                pitchDeltaDeg = 34f
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.ULTRA_RESPONSIVE),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = false
        )
        assertTrue("Tier 4 disables pure-pitch filter on free-rotate pages", tier4Pitch.shouldTrigger)
    }

    @Test
    fun flatDeskThresholds_andDarkBackoffBreakout_behaveAsSpecified() {
        val flatBump25 = settled(
            proposedGravity = null,
            delta3DDeg = 25f,
            peakExcursionDeg = 26f,
            isFaceUpFlat = true,
            wasFaceUpFlat = true,
            yawDeltaDeg = 25f
        )
        // Tier 3 flatYawTriggerDeg = 30° -> 25° bump ignored
        assertFalse(
            MotionTriggerPolicy.evaluateSettled(
                event = flatBump25,
                scene = ForegroundScene.FREE_ROTATE,
                settings = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE),
                currentOrientation = ScreenOrientation.PORTRAIT,
                liveDisplayOrientation = ScreenOrientation.PORTRAIT,
                hasAppliedControl = true,
                isYieldedToSystem = false,
                inDarkBackoff = false
            ).shouldTrigger
        )
        // Tier 4 flatYawTriggerDeg = 24° -> 25° spin triggers
        assertTrue(
            MotionTriggerPolicy.evaluateSettled(
                event = flatBump25,
                scene = ForegroundScene.FREE_ROTATE,
                settings = AppSettings(sensitivityProfile = SensitivityProfile.ULTRA_RESPONSIVE),
                currentOrientation = ScreenOrientation.PORTRAIT,
                liveDisplayOrientation = ScreenOrientation.PORTRAIT,
                hasAppliedControl = true,
                isYieldedToSystem = false,
                inDarkBackoff = false
            ).shouldTrigger
        )

        // Dark backoff suppresses non-structural fidgeting...
        val darkFidget = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 30f,
                peakExcursionDeg = 30f,
                gravityBucketChanged = false
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = false,
            isYieldedToSystem = true,
            inDarkBackoff = true
        )
        assertFalse(darkFidget.shouldTrigger)
        assertEquals(MotionFilterOutcome.SKIP_DARK_BACKOFF, darkFidget.outcome)

        // ...but cross-bucket or bed transition breaks out immediately!
        val darkCrossBucket = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 80f,
                peakExcursionDeg = 80f,
                gravityBucketChanged = true
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = false,
            isYieldedToSystem = true,
            inDarkBackoff = true
        )
        assertTrue("Cross-bucket motion must break dark-room backoff immediately", darkCrossBucket.shouldTrigger)

        val darkBedTransition = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 40f,
                peakExcursionDeg = 40f,
                isBedPosture = false,
                wasBedPosture = true
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = false,
            isYieldedToSystem = true,
            inDarkBackoff = true
        )
        assertTrue("Sitting up from bed must break dark-room backoff immediately", darkBedTransition.shouldTrigger)

        // Side-lying in dark bedroom (currentOrientation = PORTRAIT, anchor = LANDSCAPE) -> sit up to PORTRAIT!
        val darkSideLyingSitUp = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 85f,
                peakExcursionDeg = 85f,
                gravityBucketChanged = true,
                isBedPosture = false,
                wasBedPosture = false
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = false,
            isYieldedToSystem = true,
            inDarkBackoff = true
        )
        assertTrue("Side-lying sit-up into matching PORTRAIT must break dark backoff immediately", darkSideLyingSitUp.shouldTrigger)

        // Flat on dark nightstand -> pick up into matching PORTRAIT!
        val darkFlatPickup = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 45f,
                peakExcursionDeg = 45f,
                isFaceUpFlat = false,
                wasFaceUpFlat = true
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = true
        )
        assertTrue("Picking up phone from dark flat desk must break dark backoff immediately", darkFlatPickup.shouldTrigger)

        // Dark flat desk: small 35° bump stays suppressed, deliberate 90° spin breaks out!
        val darkFlatSmallBump = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = null,
                delta3DDeg = 35f,
                peakExcursionDeg = 38f,
                isFaceUpFlat = true,
                wasFaceUpFlat = true,
                yawDeltaDeg = 35f
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = true
        )
        assertFalse("Small 35° flat bump during dark backoff stays suppressed", darkFlatSmallBump.shouldTrigger)
        assertEquals(MotionFilterOutcome.SKIP_DARK_BACKOFF, darkFlatSmallBump.outcome)

        val darkFlatDeliberateSpin = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = null,
                delta3DDeg = 90f,
                peakExcursionDeg = 90f,
                isFaceUpFlat = true,
                wasFaceUpFlat = true,
                yawDeltaDeg = 90f
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = true
        )
        assertTrue("Deliberate 90° flat-desk spin must break dark backoff", darkFlatDeliberateSpin.shouldTrigger)
    }

    @Test
    fun confirmModeAndSplitRetries_matchFiveTierMatrix() {
        // Tier 1 BORDERLINE_ONLY: crisp bed match -> false; extreme |roll| = 18° -> true
        assertFalse(
            MotionTriggerPolicy.shouldScheduleConfirmation(
                profile = SensitivityProfile.POWER_SAVER,
                outcome = faceMatch(ScreenOrientation.LANDSCAPE, rollDeg = 10f),
                appliedOrientation = ScreenOrientation.LANDSCAPE,
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 90f,
                pitchDeltaDeg = 30f,
                isBedPosture = true,
                isFaceUpFlat = false
            )
        )
        assertTrue(
            MotionTriggerPolicy.shouldScheduleConfirmation(
                profile = SensitivityProfile.POWER_SAVER,
                outcome = faceMatch(ScreenOrientation.LANDSCAPE, rollDeg = 18f),
                appliedOrientation = ScreenOrientation.LANDSCAPE,
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 30f,
                pitchDeltaDeg = 0f,
                isBedPosture = false,
                isFaceUpFlat = false
            )
        )

        // Tiers 2/3/4 HIGH_RISK_ONLY: upright crisp aligned 90° turn -> false; bed/side-lying/borderline -> true
        for (tier in listOf(
            SensitivityProfile.BALANCED,
            SensitivityProfile.RESPONSIVE,
            SensitivityProfile.ULTRA_RESPONSIVE
        )) {
            assertFalse(
                "Tier $tier must skip redundant 2nd frame for crisp upright aligned turn",
                MotionTriggerPolicy.shouldScheduleConfirmation(
                    profile = tier,
                    outcome = faceMatch(ScreenOrientation.LANDSCAPE, rollDeg = 5f),
                    appliedOrientation = ScreenOrientation.LANDSCAPE,
                    proposedGravity = ScreenOrientation.LANDSCAPE,
                    delta3DDeg = 90f,
                    pitchDeltaDeg = 25f,
                    isBedPosture = false,
                    isFaceUpFlat = false
                )
            )
            assertTrue(
                "Tier $tier must confirm bed posture",
                MotionTriggerPolicy.shouldScheduleConfirmation(
                    profile = tier,
                    outcome = faceMatch(ScreenOrientation.LANDSCAPE, rollDeg = 5f),
                    appliedOrientation = ScreenOrientation.LANDSCAPE,
                    proposedGravity = ScreenOrientation.LANDSCAPE,
                    delta3DDeg = 40f,
                    pitchDeltaDeg = 10f,
                    isBedPosture = true,
                    isFaceUpFlat = false
                )
            )
            assertTrue(
                "Tier $tier must confirm side-lying Face != Gravity",
                MotionTriggerPolicy.shouldScheduleConfirmation(
                    profile = tier,
                    outcome = faceMatch(ScreenOrientation.PORTRAIT, rollDeg = 5f),
                    appliedOrientation = ScreenOrientation.PORTRAIT,
                    proposedGravity = ScreenOrientation.LANDSCAPE,
                    delta3DDeg = 40f,
                    pitchDeltaDeg = 5f,
                    isBedPosture = false,
                    isFaceUpFlat = false
                )
            )
        }

        // Tier 5 FULL: confirms large upright 90° turn
        assertTrue(
            MotionTriggerPolicy.shouldScheduleConfirmation(
                profile = SensitivityProfile.EXTREME,
                outcome = faceMatch(ScreenOrientation.LANDSCAPE, rollDeg = 5f),
                appliedOrientation = ScreenOrientation.LANDSCAPE,
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 90f,
                pitchDeltaDeg = 0f,
                isBedPosture = false,
                isFaceUpFlat = false
            )
        )

        // Split retries: pitch-black covered lens (<1.2) -> 0 on all tiers; NoFace vs InRollDeadzone split
        assertEquals(
            0,
            MotionTriggerPolicy.maxRetriesForOutcome(
                profile = SensitivityProfile.EXTREME,
                fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                outcome = ProbeOutcome.NoFaceFound(isDark = true),
                meanLuma = 0.5f,
                isFaceUpFlat = false
            )
        )
        assertEquals(
            0,
            MotionTriggerPolicy.maxRetriesForOutcome(
                profile = SensitivityProfile.POWER_SAVER,
                fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                outcome = ProbeOutcome.NoFaceFound(isDark = false),
                meanLuma = 100f,
                isFaceUpFlat = false
            )
        )
        val rollDeadzone = ProbeOutcome.InRollDeadzone(
            candidateOrientation = ScreenOrientation.LANDSCAPE,
            detection = sampleFace(),
            residualRollDeg = 32f,
            rotatedWidth = 240,
            rotatedHeight = 180,
            cwRotateDeg = 0
        )
        assertEquals(
            1,
            MotionTriggerPolicy.maxRetriesForOutcome(
                profile = SensitivityProfile.POWER_SAVER,
                fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                outcome = rollDeadzone,
                meanLuma = 100f,
                isFaceUpFlat = false
            )
        )
        assertEquals(
            1,
            MotionTriggerPolicy.maxRetriesForOutcome(
                profile = SensitivityProfile.RESPONSIVE,
                fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                outcome = ProbeOutcome.NoFaceFound(isDark = false),
                meanLuma = 100f,
                isFaceUpFlat = false
            )
        )
        assertEquals(
            2,
            MotionTriggerPolicy.maxRetriesForOutcome(
                profile = SensitivityProfile.RESPONSIVE,
                fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                outcome = rollDeadzone,
                meanLuma = 100f,
                isFaceUpFlat = false
            )
        )
        assertEquals(
            2,
            MotionTriggerPolicy.maxRetriesForOutcome(
                profile = SensitivityProfile.EXTREME,
                fallbackPolicy = FallbackPolicy.KEEP_CURRENT,
                outcome = ProbeOutcome.NoFaceFound(isDark = false),
                meanLuma = 100f,
                isFaceUpFlat = false
            )
        )

        // Diagnostic tags
        assertEquals(
            "横屏降敏",
            MotionTriggerPolicy.sceneDiagnosticTag(ForegroundScene.LANDSCAPE_ONLY_GAME, SensitivityProfile.EXTREME, false)
        )
        assertEquals(
            "竖屏降噪",
            MotionTriggerPolicy.sceneDiagnosticTag(ForegroundScene.PORTRAIT_DECLARED_APP, SensitivityProfile.RESPONSIVE, false)
        )
        assertEquals(
            "竖屏降噪 · 暗光退避",
            MotionTriggerPolicy.sceneDiagnosticTag(ForegroundScene.PORTRAIT_DECLARED_APP, SensitivityProfile.RESPONSIVE, true)
        )
        assertNull(
            MotionTriggerPolicy.sceneDiagnosticTag(ForegroundScene.PORTRAIT_DECLARED_APP, SensitivityProfile.EXTREME, false)
        )
        assertEquals(
            "暗光退避",
            MotionTriggerPolicy.sceneDiagnosticTag(ForegroundScene.FREE_ROTATE, SensitivityProfile.RESPONSIVE, true)
        )
    }

    @Test
    fun v093_highPitchAndUncalibratedBypassUprightSkip_andBedMicroWobbleAndMatchingFlatPickupAreHandled() {
        // 1. High-pitch shift must NOT be skipped by SKIP_UPRIGHT_SAME_GRAVITY or SKIP_PURE_UPRIGHT_PITCH
        val highPitchShift = settled(
            proposedGravity = ScreenOrientation.PORTRAIT,
            delta3DDeg = 36f,
            peakExcursionDeg = 36f,
            pitchDeltaDeg = 35f,
            gravityBucketChanged = false,
            isHighPitch = true
        )
        for (tier in listOf(SensitivityProfile.POWER_SAVER, SensitivityProfile.BALANCED, SensitivityProfile.RESPONSIVE)) {
            val d = MotionTriggerPolicy.evaluateSettled(
                event = highPitchShift,
                scene = ForegroundScene.FREE_ROTATE,
                settings = AppSettings(sensitivityProfile = tier),
                currentOrientation = ScreenOrientation.PORTRAIT,
                liveDisplayOrientation = ScreenOrientation.PORTRAIT,
                hasAppliedControl = true,
                isYieldedToSystem = false,
                inDarkBackoff = false
            )
            assertTrue("High-pitch 36° shift must trigger on $tier, got ${d.outcome}", d.shouldTrigger)
        }

        // 2. Uncalibrated session (hasAppliedControl = false) must NOT be skipped by uprightSameGravity
        val uncalibrated = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 42f,
                peakExcursionDeg = 42f,
                pitchDeltaDeg = 42f,
                gravityBucketChanged = false
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.POWER_SAVER),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = false,
            isYieldedToSystem = false,
            inDarkBackoff = false
        )
        assertTrue("Uncalibrated session must trigger instead of silently skipping", uncalibrated.shouldTrigger)

        // 3. Mild bed micro-wobble (< 8° net, < 34° peak) under verified control is absorbed as bounce-back
        val bedWobble = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 5f,
                peakExcursionDeg = 24f,
                pitchDeltaDeg = 3f,
                gravityBucketChanged = false,
                isBedPosture = true,
                wasBedPosture = true
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE),
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = false
        )
        assertFalse("Mild bed micro-wobble must be absorbed", bedWobble.shouldTrigger)
        assertEquals(MotionFilterOutcome.SKIP_BOUNCE_BACK, bedWobble.outcome)

        // 4. Gentle pickup from flat desk directly into matching current==live display orientation
        //    under verified control (gravityBucketChanged=true from null->LANDSCAPE) allows 0-camera resume!
        val gentleFlatPickup = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 28f,
                peakExcursionDeg = 28f,
                pitchDeltaDeg = 28f,
                gravityBucketChanged = true,
                isFaceUpFlat = false,
                wasFaceUpFlat = true
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = AppSettings(sensitivityProfile = SensitivityProfile.POWER_SAVER),
            currentOrientation = ScreenOrientation.LANDSCAPE,
            liveDisplayOrientation = ScreenOrientation.LANDSCAPE,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = false
        )
        assertFalse("Gentle flat pickup into matching verified orientation must skip camera", gentleFlatPickup.shouldTrigger)
    }

    @Test
    fun v097_clearSameOrientationConfirmSkip_cutsBedDoubleFlashesWithoutCompromisingTransitionsOrTier5() {
        val clearStraight = faceMatch(ScreenOrientation.PORTRAIT, rollDeg = 6f).copy(marginVsOpposite = 0.62f)
        val tiltedFace = faceMatch(ScreenOrientation.PORTRAIT, rollDeg = 16f).copy(marginVsOpposite = 0.62f)
        val lowMarginFace = faceMatch(ScreenOrientation.PORTRAIT, rollDeg = 5f).copy(marginVsOpposite = 0.25f)
        val partialFace = clearStraight.copy(usedPartialFaceExpansion = true)
        val rescueFace = clearStraight.copy(usedDarkRescue = true)

        for (tier in listOf(
            SensitivityProfile.BALANCED,
            SensitivityProfile.RESPONSIVE,
            SensitivityProfile.ULTRA_RESPONSIVE
        )) {
            // Already locked PORTRAIT + Shot #1 clearly re-confirms PORTRAIT straight-on -> skip redundant 2nd flash!
            assertFalse(
                "Tier $tier should skip redundant bed confirmation when already verified and crystal-clear",
                MotionTriggerPolicy.shouldScheduleConfirmation(
                    profile = tier,
                    outcome = clearStraight,
                    appliedOrientation = ScreenOrientation.PORTRAIT,
                    proposedGravity = ScreenOrientation.LANDSCAPE,
                    delta3DDeg = 32f,
                    pitchDeltaDeg = 8f,
                    isBedPosture = true,
                    isFaceUpFlat = false,
                    alreadyVerifiedSameOrientation = true
                )
            )
            // Orientation changed / first verification -> MUST still confirm!
            assertTrue(
                "Tier $tier must still confirm when orientation changed or first lock",
                MotionTriggerPolicy.shouldScheduleConfirmation(
                    profile = tier,
                    outcome = clearStraight,
                    appliedOrientation = ScreenOrientation.PORTRAIT,
                    proposedGravity = ScreenOrientation.LANDSCAPE,
                    delta3DDeg = 32f,
                    pitchDeltaDeg = 8f,
                    isBedPosture = true,
                    isFaceUpFlat = false,
                    alreadyVerifiedSameOrientation = false
                )
            )
            // Tilted, low-margin, partial-face, or 4A rescue -> MUST still confirm!
            for (risky in listOf(tiltedFace, lowMarginFace, partialFace, rescueFace)) {
                assertTrue(
                    "Tier $tier must confirm risky bed outcome $risky",
                    MotionTriggerPolicy.shouldScheduleConfirmation(
                        profile = tier,
                        outcome = risky,
                        appliedOrientation = ScreenOrientation.PORTRAIT,
                        proposedGravity = ScreenOrientation.LANDSCAPE,
                        delta3DDeg = 32f,
                        pitchDeltaDeg = 8f,
                        isBedPosture = true,
                        isFaceUpFlat = false,
                        alreadyVerifiedSameOrientation = true
                    )
                )
            }
        }

        // Tier 5 EXTREME (ConfirmMode.FULL) NEVER skips confirmation
        assertTrue(
            MotionTriggerPolicy.shouldScheduleConfirmation(
                profile = SensitivityProfile.EXTREME,
                outcome = clearStraight,
                appliedOrientation = ScreenOrientation.PORTRAIT,
                proposedGravity = ScreenOrientation.LANDSCAPE,
                delta3DDeg = 32f,
                pitchDeltaDeg = 8f,
                isBedPosture = true,
                isFaceUpFlat = false,
                alreadyVerifiedSameOrientation = true
            )
        )
    }

    @Test
    fun v097_fiveTierFullStackMatrix_isStrictlyMonotonicFromPowerSaverToExtreme() {
        val tiers = SensitivityProfile.entries
        assertEquals(5, tiers.size)
        for (i in 0 until tiers.lastIndex) {
            val lo = tiers[i]
            val hi = tiers[i + 1]
            assertTrue("stillnessWindowMs ${lo.name} >= ${hi.name}", lo.stillnessWindowMs >= hi.stillnessWindowMs)
            assertTrue("cooldownMs ${lo.name} >= ${hi.name}", lo.cooldownMs >= hi.cooldownMs)
            assertTrue("unlockSettleCheckMs ${lo.name} >= ${hi.name}", lo.unlockSettleCheckMs >= hi.unlockSettleCheckMs)
            assertTrue("l1EnterStillMs ${lo.name} <= ${hi.name}", lo.l1EnterStillMs <= hi.l1EnterStillMs)
            assertTrue("l1FifoMaxLatencyUs ${lo.name} >= ${hi.name}", lo.l1FifoMaxLatencyUs >= hi.l1FifoMaxLatencyUs)
            assertTrue("l1WakeTiltCosThreshold ${lo.name} <= ${hi.name}", lo.l1WakeTiltCosThreshold <= hi.l1WakeTiltCosThreshold)
            assertTrue("l1WakeLinearImpulseMps2 ${lo.name} >= ${hi.name}", lo.l1WakeLinearImpulseMps2 >= hi.l1WakeLinearImpulseMps2)
            assertTrue("screenOffModelKeepAliveMs ${lo.name} <= ${hi.name}", lo.screenOffModelKeepAliveMs <= hi.screenOffModelKeepAliveMs)
            assertTrue("screenOffRapidCycleKeepAliveMs ${lo.name} <= ${hi.name}", lo.screenOffRapidCycleKeepAliveMs <= hi.screenOffRapidCycleKeepAliveMs)
            assertTrue("interactiveWatchdogIntervalMs ${lo.name} >= ${hi.name}", lo.interactiveWatchdogIntervalMs >= hi.interactiveWatchdogIntervalMs)
            assertTrue("uprightRescueHoldMs ${lo.name} >= ${hi.name}", lo.uprightRescueHoldMs >= hi.uprightRescueHoldMs)
            assertTrue("darkRescueBudgetMs ${lo.name} <= ${hi.name}", lo.darkRescueBudgetMs <= hi.darkRescueBudgetMs)
            assertTrue("darkRescueBurstTargetFrames ${lo.name} <= ${hi.name}", lo.darkRescueBurstTargetFrames <= hi.darkRescueBurstTargetFrames)
            assertTrue("yuNetFullFrameMaxLongEdge ${lo.name} <= ${hi.name}", lo.yuNetFullFrameMaxLongEdge <= hi.yuNetFullFrameMaxLongEdge)
        }
        assertEquals(3, SensitivityProfile.POWER_SAVER.darkRescueBurstTargetFrames)
        assertEquals(4, SensitivityProfile.RESPONSIVE.darkRescueBurstTargetFrames)
        assertEquals(5, SensitivityProfile.EXTREME.darkRescueBurstTargetFrames)
        assertEquals(320, SensitivityProfile.EXTREME.yuNetFullFrameMaxLongEdge)
        assertTrue(SensitivityProfile.EXTREME.disableOppositeShortCircuit)
        assertTrue(SensitivityProfile.EXTREME.preferPerformanceInferThread)
        assertTrue(SensitivityProfile.EXTREME.allowDarkBurstOnConfirm)
        assertFalse(SensitivityProfile.ULTRA_RESPONSIVE.disableOppositeShortCircuit)
        assertEquals(0, SensitivityProfile.ULTRA_RESPONSIVE.l1FifoMaxLatencyUs)
    }

    @Test
    fun v102_contradictingUprightBypassesBackoffAndBounce_whileReclinedUprightFiltersPitchAndSmallBedConfirms() {
        val tier3 = AppSettings(sensitivityProfile = SensitivityProfile.RESPONSIVE)

        // 1. Stuck 180° (REVERSE_PORTRAIT) while holding phone upright (PORTRAIT) under dark backoff:
        //    even a modest 14° recovery gesture MUST break darkBackoff & bounceBack immediately!
        val stuck180Recovery = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 14f,
                peakExcursionDeg = 20f,
                pitchDeltaDeg = 10f,
                gravityBucketChanged = false,
                isBedPosture = true
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = tier3,
            currentOrientation = ScreenOrientation.REVERSE_PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.REVERSE_PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = true
        )
        assertTrue("Stuck 180° contradicting upright gravity must bypass darkBackoff & bounceBack", stuck180Recovery.shouldTrigger)

        // 2. Normal reclined upright holding (isBedPosture=true, isOverheadBed=false) crossing uZ=-0.35 by 7°
        //    MUST NOT trigger, and pure upright pitch adjustment (28° pitch) MUST filter quietly!
        val mildBedNod = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 8f,
                peakExcursionDeg = 12f,
                pitchDeltaDeg = 8f,
                isBedPosture = true,
                wasBedPosture = false,
                isOverheadBed = false,
                wasOverheadBed = false
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = tier3,
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = false
        )
        assertFalse("Mild 8° nod across uZ=-0.35 must NOT wake camera", mildBedNod.shouldTrigger)

        val reclinedPurePitch = MotionTriggerPolicy.evaluateSettled(
            event = settled(
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 28f,
                peakExcursionDeg = 28f,
                pitchDeltaDeg = 27f,
                isBedPosture = true,
                wasBedPosture = true,
                isOverheadBed = false,
                wasOverheadBed = false
            ),
            scene = ForegroundScene.FREE_ROTATE,
            settings = tier3,
            currentOrientation = ScreenOrientation.PORTRAIT,
            liveDisplayOrientation = ScreenOrientation.PORTRAIT,
            hasAppliedControl = true,
            isYieldedToSystem = false,
            inDarkBackoff = false
        )
        assertFalse("Reclined pure upright pitch shift must be filtered on Tier 3", reclinedPurePitch.shouldTrigger)
        assertEquals(MotionFilterOutcome.SKIP_PURE_UPRIGHT_PITCH, reclinedPurePitch.outcome)

        // 3. Minor reclined typing shift (delta3D=24°, pitch=8°, Face==Gravity, !isOverheadBed)
        //    skips redundant 1.65s confirmation on Tier 3 HIGH_RISK_ONLY!
        assertFalse(
            MotionTriggerPolicy.shouldScheduleConfirmation(
                profile = SensitivityProfile.RESPONSIVE,
                outcome = faceMatch(ScreenOrientation.PORTRAIT, rollDeg = 4f),
                appliedOrientation = ScreenOrientation.PORTRAIT,
                proposedGravity = ScreenOrientation.PORTRAIT,
                delta3DDeg = 24f,
                pitchDeltaDeg = 8f,
                isBedPosture = true,
                isFaceUpFlat = false,
                isHighPitchOrOverhead = false
            )
        )
    }
}
