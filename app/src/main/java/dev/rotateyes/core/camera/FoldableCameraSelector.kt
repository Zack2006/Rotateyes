// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.camera

import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FrontCameraInfo

/**
 * Pure-Kotlin foldable display classifier and multi-front-camera candidate ranker.
 * Zero Android dependencies so every foldable OEM edge case is JVM unit-testable.
 */
object FoldableCameraSelector {

    /**
     * Distinguishes unfolded book-style foldable inner screens from folded cover screens / slab phones.
     *
     * Real-world reference dimensions:
     * - Slab phones & cover screens: smallestWidthDp ~ 340–440dp, aspect ~ 1.95–2.45
     * - Unfolded inner screens (Galaxy Z Fold, Xiaomi MIX Fold, Honor Magic V, vivo X Fold,
     *   OPPO Find N, Huawei Mate X, Pixel Fold): smallestWidthDp ~ 580–780dp, aspect ~ 1.05–1.35
     */
    fun classifyDisplayProfile(
        widthPx: Int,
        heightPx: Int,
        density: Float
    ): DisplayFoldProfile {
        if (widthPx <= 0 || heightPx <= 0 || density <= 0f) {
            return DisplayFoldProfile.OUTER_OR_SLAB
        }
        val minPx = minOf(widthPx, heightPx).toFloat()
        val maxPx = maxOf(widthPx, heightPx).toFloat()
        val smallestWidthDp = minPx / density
        val aspectRatio = maxPx / minPx
        // Wide √2:1 cover screens (e.g. Xiaomi 18 Fold 5.38" 1168x1712, aspect ~1.466) sit around
        // 425-490dp even under custom DPI; unfolded book-style inner screens are either >=550dp,
        // wide √2:1 >=500dp (e.g. 1280x1809 aspect 1.413 under enlarged scaling), or nearly square.
        return if (smallestWidthDp >= 550f ||
            (smallestWidthDp >= 500f && aspectRatio <= 1.43f) ||
            (smallestWidthDp >= 490f && aspectRatio <= 1.32f)
        ) {
            DisplayFoldProfile.INNER_UNFOLDED
        } else {
            DisplayFoldProfile.OUTER_OR_SLAB
        }
    }

    /** A known, pinned but busy camera must not cause the other panel to be opened. */
    fun hasAvailableCamera(cameras: List<FrontCameraInfo>, userPinnedId: String): Boolean {
        if (userPinnedId.isNotBlank()) {
            cameras.firstOrNull { it.id == userPinnedId }?.let { return it.isAvailable }
        }
        // A stored ID can disappear entirely on a different device or after a HAL update.
        return cameras.any { it.isAvailable }
    }

    /**
     * Ranks currently available front cameras for [profile] in order of probe priority:
     * 1. Explicit user-pinned camera ID (if configured and available)
     * 2. Learned winning camera ID for this [profile]
     * 3. Foldable heuristic when multiple front cameras are simultaneously available:
     *    - On [DisplayFoldProfile.INNER_UNFOLDED], prefer cameras other than [knownOppositeWinnerId]
     *      and prefer secondary front IDs (index > 0) before falling back to index 0.
     *    - On [DisplayFoldProfile.OUTER_OR_SLAB], prefer cameras other than [knownOppositeWinnerId]
     *      and prefer index 0 first.
     */
    fun rankFrontCameraCandidates(
        cameras: List<FrontCameraInfo>,
        profile: DisplayFoldProfile,
        userPinnedId: String = "",
        learnedWinnerId: String? = null,
        knownOppositeWinnerId: String? = null
    ): List<FrontCameraInfo> {
        if (!hasAvailableCamera(cameras, userPinnedId)) return emptyList()
        val available = cameras.filter { it.isAvailable }
        if (available.size == 1) return available

        val result = ArrayList<FrontCameraInfo>(available.size)
        val seen = HashSet<String>(available.size)

        fun addIfPresent(id: String?) {
            if (id.isNullOrBlank() || id in seen) return
            val match = available.firstOrNull { it.id == id } ?: return
            result += match
            seen += match.id
        }

        // 1. User-pinned override takes top priority
        addIfPresent(userPinnedId)

        // 2. Learned winner for this exact display profile
        addIfPresent(learnedWinnerId)

        // 3. Remaining available cameras ordered by foldable profile heuristic
        val remaining = available.filter { it.id !in seen }
        val nonOpposite = remaining.filter { it.id != knownOppositeWinnerId }
        val opposite = remaining.filter { it.id == knownOppositeWinnerId }

        val orderedNonOpposite = if (profile == DisplayFoldProfile.INNER_UNFOLDED && nonOpposite.size >= 2) {
            // Most Android foldables enumerate the cover selfie camera first (e.g. "1")
            // and the unfolded inner selfie / UDC camera as a later ID (e.g. "3", "4", "5").
            nonOpposite.drop(1) + nonOpposite.first()
        } else {
            nonOpposite
        }

        for (cam in orderedNonOpposite) {
            if (seen.add(cam.id)) result += cam
        }
        for (cam in opposite) {
            if (seen.add(cam.id)) result += cam
        }

        return result
    }
}
