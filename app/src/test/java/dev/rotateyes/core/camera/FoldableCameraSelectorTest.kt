// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.camera

import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FrontCameraInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class FoldableCameraSelectorTest {

    @Test
    fun classifyDisplayProfile_slabAndCoverScreen_returnsOuterOrSlab() {
        // Standard slab phone: 1080x2400 @ density 2.75 (~392dp)
        assertEquals(
            DisplayFoldProfile.OUTER_OR_SLAB,
            FoldableCameraSelector.classifyDisplayProfile(1080, 2400, 2.75f)
        )
        // Galaxy Z Fold cover screen: 968x2376 @ density 2.8 (~345dp)
        assertEquals(
            DisplayFoldProfile.OUTER_OR_SLAB,
            FoldableCameraSelector.classifyDisplayProfile(968, 2376, 2.8f)
        )
    }

    @Test
    fun classifyDisplayProfile_unfoldedBookFoldables_returnsInnerUnfolded() {
        // Galaxy Z Fold inner screen: 1856x2160 @ density 2.625 (~707dp)
        assertEquals(
            DisplayFoldProfile.INNER_UNFOLDED,
            FoldableCameraSelector.classifyDisplayProfile(1856, 2160, 2.625f)
        )
        // Xiaomi MIX Fold / Honor Magic V inner screen: 2224x2488 @ density 3.0 (~741dp)
        assertEquals(
            DisplayFoldProfile.INNER_UNFOLDED,
            FoldableCameraSelector.classifyDisplayProfile(2224, 2488, 3.0f)
        )
        // Compact foldable / zoomed inner screen: 1500x1800 @ density 3.0 (500dp, aspect 1.2)
        assertEquals(
            DisplayFoldProfile.INNER_UNFOLDED,
            FoldableCameraSelector.classifyDisplayProfile(1500, 1800, 3.0f)
        )
        // Portrait-natural wide foldable inner screen under enlarged display scaling:
        // 1280x1809 @ density 2.5 (512dp, aspect 1.413) MUST remain INNER_UNFOLDED!
        assertEquals(
            DisplayFoldProfile.INNER_UNFOLDED,
            FoldableCameraSelector.classifyDisplayProfile(1280, 1809, 2.5f)
        )
        // Wide cover screen 1168x1712 @ density 2.5 (467dp, aspect 1.466) MUST remain OUTER_OR_SLAB!
        assertEquals(
            DisplayFoldProfile.OUTER_OR_SLAB,
            FoldableCameraSelector.classifyDisplayProfile(1168, 1712, 2.5f)
        )
    }

    @Test
    fun rankFrontCameras_unfoldedWhenHalDisablesCover_selectsOnlyInnerCamera() {
        val cameras = listOf(
            FrontCameraInfo(id = "1", sensorOrientationDeg = 270, isAvailable = false),
            FrontCameraInfo(id = "3", sensorOrientationDeg = 90, isAvailable = true)
        )
        val ranked = FoldableCameraSelector.rankFrontCameraCandidates(
            cameras = cameras,
            profile = DisplayFoldProfile.INNER_UNFOLDED
        )
        assertEquals(listOf("3"), ranked.map { it.id })
    }

    @Test
    fun rankFrontCameras_unfoldedBothAvailable_prefersSecondaryInnerFirstWithFallback() {
        val cameras = listOf(
            FrontCameraInfo(id = "1", sensorOrientationDeg = 270, isAvailable = true),
            FrontCameraInfo(id = "3", sensorOrientationDeg = 90, isAvailable = true)
        )
        val rankedInner = FoldableCameraSelector.rankFrontCameraCandidates(
            cameras = cameras,
            profile = DisplayFoldProfile.INNER_UNFOLDED
        )
        assertEquals(listOf("3", "1"), rankedInner.map { it.id })

        val rankedOuter = FoldableCameraSelector.rankFrontCameraCandidates(
            cameras = cameras,
            profile = DisplayFoldProfile.OUTER_OR_SLAB
        )
        assertEquals(listOf("1", "3"), rankedOuter.map { it.id })
    }

    @Test
    fun rankFrontCameras_learnedAndPinnedOverrides_takePriority() {
        val cameras = listOf(
            FrontCameraInfo(id = "1", sensorOrientationDeg = 270, isAvailable = true),
            FrontCameraInfo(id = "3", sensorOrientationDeg = 90, isAvailable = true)
        )
        // Learned inner winner is "1" (OEM with reversed numbering) -> beats default secondary heuristic
        val learnedRanked = FoldableCameraSelector.rankFrontCameraCandidates(
            cameras = cameras,
            profile = DisplayFoldProfile.INNER_UNFOLDED,
            learnedWinnerId = "1"
        )
        assertEquals(listOf("1", "3"), learnedRanked.map { it.id })

        // Explicit user pin beats learned winner
        val pinnedRanked = FoldableCameraSelector.rankFrontCameraCandidates(
            cameras = cameras,
            profile = DisplayFoldProfile.INNER_UNFOLDED,
            userPinnedId = "3",
            learnedWinnerId = "1"
        )
        assertEquals(listOf("3", "1"), pinnedRanked.map { it.id })
    }

    @Test
    fun rankFrontCameras_knownOppositeWinner_deprioritized() {
        val cameras = listOf(
            FrontCameraInfo(id = "0_front", sensorOrientationDeg = 270, isAvailable = true),
            FrontCameraInfo(id = "2_front", sensorOrientationDeg = 270, isAvailable = true)
        )
        // If we already learned "2_front" is the INNER camera, OUTER screen puts "0_front" first
        val rankedOuter = FoldableCameraSelector.rankFrontCameraCandidates(
            cameras = cameras,
            profile = DisplayFoldProfile.OUTER_OR_SLAB,
            knownOppositeWinnerId = "2_front"
        )
        assertEquals(listOf("0_front", "2_front"), rankedOuter.map { it.id })
    }

    @Test
    fun rankingAndPreconditionsAgreeWhenPinnedCameraIsBusyOrMissing() {
        val cameras = listOf(
            FrontCameraInfo(id = "1", sensorOrientationDeg = 270, isAvailable = false),
            FrontCameraInfo(id = "3", sensorOrientationDeg = 90, isAvailable = true)
        )
        fun checkPin(pin: String, expected: List<String>) {
            assertEquals(expected.isNotEmpty(), FoldableCameraSelector.hasAvailableCamera(cameras, pin))
            assertEquals(
                expected,
                FoldableCameraSelector.rankFrontCameraCandidates(
                    cameras, DisplayFoldProfile.OUTER_OR_SLAB, userPinnedId = pin
                ).map { it.id }
            )
        }
        checkPin("1", emptyList())
        checkPin("3", listOf("3"))
        checkPin("", listOf("3"))
        checkPin("removed", listOf("3"))
    }
}
