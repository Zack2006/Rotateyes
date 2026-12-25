// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.vision

import dev.rotateyes.camera.CapturedYuvFrame
import dev.rotateyes.camera.estimateYPlaneGridStats
import dev.rotateyes.camera.isPlaneReadable
import dev.rotateyes.core.fsm.ProbeExecutionResult
import dev.rotateyes.core.fsm.ProbeRequest
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.TriggerReason

/** One decision per physical frame, shared by the memory and camera stages. */
internal class RescueCandidate(
    val frame: CapturedYuvFrame,
    val meanLuma: Float,
    val baselineLuma: Float,
    val allowBurst: Boolean,
    private val shadowLuma: Float,
    private val hasFaceEvidence: Boolean
) {
    /** Preserve lens ranking on ties. A lamp alone is not evidence of a usable second lens. */
    fun preferredOver(first: RescueCandidate?): Boolean {
        if (first == null) return true
        if (hasFaceEvidence != first.hasFaceEvidence) return hasFaceEvidence
        return first.shadowLuma < 8f && shadowLuma >= first.shadowLuma * 2f &&
            meanLuma >= first.meanLuma * 2f
    }
}

internal fun ProbeRequest.rescueCandidate(
    frame: CapturedYuvFrame,
    result: ProbeExecutionResult
): RescueCandidate? {
    if (!settings.darkRescueEnabled || rescueConsumed) return null
    if (result.outcome !is ProbeOutcome.NoFaceFound && result.outcome !is ProbeOutcome.Ambiguous180) return null
    val mean = result.meanLuma
    if (!mean.isFinite() || mean < OrientationProbePipeline.PITCH_BLACK_LUMA_THRESHOLD || mean >= 85f) return null
    if (!isPlaneReadable(frame.width, frame.height, frame.yRowStride, 1, frame.yPlane.size)) return null
    val stats = estimateYPlaneGridStats(frame.yPlane, frame.width, frame.height, frame.yRowStride)
    // Use the same physical mean for both gates. A sparse grid can
    // over-sample a small lamp and must never authorize a reopen.
    val backlit = stats.medianLuma < 45f && stats.p96Luma >= 180
    if (mean >= OrientationProbePipeline.LOW_LIGHT_LUMA_THRESHOLD && !backlit) return null
    // Uniform black pedestals may be Y=16. Confirm against all visible pixels
    // before rejecting a weak face whose detail fell between grid points.
    if (stats.meanLuma == stats.maxLuma.toFloat() && frame.isUniform(stats.maxLuma.toByte())) return null
    val deliberate = reason == TriggerReason.MANUAL_DEBUG || reason == TriggerReason.PITCH_NUDGE
    val burst = allowDarkRescueBurst && !backlit && (!isFaceUpFlat || deliberate)
    return RescueCandidate(
        frame, mean, maxOf(mean, stats.meanLuma), burst, stats.medianLuma,
        result.outcome is ProbeOutcome.Ambiguous180
    )
}

private fun CapturedYuvFrame.isUniform(value: Byte): Boolean {
    // Called only after estimateYPlaneGridStats validated the visible extent.
    for (y in 0 until height) {
        val base = y * yRowStride
        for (x in 0 until width) if (yPlane[base + x] != value) return false
    }
    return true
}

/** Local deadline, including dispatch, camera teardown, fusion and model calls. */
internal class RescueAttempt(private val now: () -> Long) {
    private val started = now()
    val remainingMs get() = OrientationProbePipeline.TOTAL_DARK_RESCUE_BUDGET_MS - (now() - started)
    var passes = 0
    private var fullFrameMs = 0L

    fun recordFullFrame() {
        if (!burstAttempted) fullFrameMs = now() - started
    }

    // The first full scan and restoration are the minimum useful work after
    // reopening. Never shorten the previous allowance on fast phones.
    fun inferenceReserveMs(): Long = maxOf(fullFrameMs, (now() - started).coerceIn(40L, 120L))

    var burstAttempted = false
    var captureMs = 0L
    var aligned = 0
    var exposureMs: Float? = null
    var iso: Int? = null

    fun checkBudget() {
        if (remainingMs <= 0) throw Expired()
    }

    class Expired : RuntimeException()

    fun finish(original: ProbeExecutionResult, match: ProbeExecutionResult?): ProbeExecutionResult {
        val extraMs = (now() - started - captureMs).coerceAtLeast(0L)
        return (match ?: original).copy(
            captureMs = original.captureMs + captureMs,
            inferMs = original.inferMs + extraMs,
            totalPasses = original.totalPasses + passes,
            usedLowLightBoost = original.usedLowLightBoost,
            usedDarkRescue = true,
            darkBurstAttempted = burstAttempted,
            darkRescueFrames = aligned,
            darkRescueExposureMs = exposureMs,
            darkRescueIso = iso
        )
    }
}
