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
        return first.shadowLuma < 8f && shadowLuma >= maxOf(2f, first.shadowLuma * 2f) &&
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
    // Pitch-dark bedrooms with a small nightlight still need 4B multi-frame capture;
    // medium-bright backlit scenes stay zero-reopen Stage 4A only.
    val blockBurstForBacklight = backlit && !(mean < 30f && stats.medianLuma < 20f)
    val burst = allowDarkRescueBurst && !blockBurstForBacklight && (!isFaceUpFlat || deliberate)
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

/** Some privacy shutters return studio black (Y=16, neutral U/V). Check every
 * visible sample, including the final unpadded row, before dropping any work. */
internal fun CapturedYuvFrame.isBlackPedestal(): Boolean {
    if (!isPlaneReadable(width, height, yRowStride, 1, yPlane.size) || !isUniform(16)) return false
    val cols = (width + 1) / 2
    val rows = (height + 1) / 2
    if (!isPlaneReadable(cols, rows, uvRowStride, uvPixelStride, minOf(uPlane.size, vPlane.size))) return false
    for (y in 0 until rows) {
        var i = y * uvRowStride
        for (x in 0 until cols) {
            if (uPlane[i] != (-128).toByte() || vPlane[i] != (-128).toByte()) return false
            i += uvPixelStride
        }
    }
    return true
}

/** Never fuse exposures from distinct fields of view, even if two physical
 * sensors report the same orientation. Keep the original list on a stable HAL. */
internal fun List<CapturedYuvFrame>.sameViewAs(raw: CapturedYuvFrame): List<CapturedYuvFrame> {
    fun compatible(frame: CapturedYuvFrame) =
        frame.cameraId == raw.cameraId && frame.sensorOrientationDeg == raw.sensorOrientationDeg &&
            frame.width == raw.width && frame.height == raw.height
    val lens = raw.activePhysicalCameraId
        ?: firstOrNull { compatible(it) && it.activePhysicalCameraId != null }?.activePhysicalCameraId
    val identified = lens != null && any { it.activePhysicalCameraId != null }
    fun usable(frame: CapturedYuvFrame) = compatible(frame) && (!identified || frame.activePhysicalCameraId == lens)
    return if (all { usable(it) }) this else filter { usable(it) }
}

/** Local deadline, including dispatch, camera teardown, fusion and model calls. */
internal class RescueAttempt(
    private val now: () -> Long,
    private val totalBudgetMs: Long
) {
    constructor(now: () -> Long) : this(now, OrientationProbePipeline.TOTAL_DARK_RESCUE_BUDGET_MS)
    private val started = now()
    val remainingMs get() = totalBudgetMs - (now() - started)
    var passes = 0
    private var fullFrameMs = 0L

    fun recordFullFrame() {
        if (!burstAttempted) fullFrameMs = now() - started
    }

    // The first full scan and restoration are the minimum useful work after
    // reopening. Never shorten the previous allowance on fast phones.
    fun inferenceReserveMs(): Long = maxOf(fullFrameMs, (now() - started).coerceIn(40L, 120L))

    /**
     * Checks whether Stage 4A half-face expansion can run right after the full-frame pass
     * without crowding out the minimum Stage 4B burst window plus post-burst inference reserve.
     */
    fun canFitHalfFaceBeforeBurst(): Boolean {
        val projectedReserve = maxOf(fullFrameMs, ((now() - started) + fullFrameMs).coerceIn(40L, 120L))
        return remainingMs - fullFrameMs >= OrientationProbePipeline.MIN_BURST_BUDGET_MS + projectedReserve
    }

    var burstAttempted = false
    var captureMs = 0L
    var aligned = 0
    var exposureMs: Float? = null
    var iso: Int? = null

    fun checkBudget() {
        if (remainingMs <= 0) throw Expired()
    }

    class Expired : RuntimeException()

    fun finish(
        original: ProbeExecutionResult,
        match: ProbeExecutionResult?,
        cancelled: Boolean = false
    ): ProbeExecutionResult {
        val extraMs = (now() - started - captureMs).coerceAtLeast(0L)
        val chosen = match ?: original
        return chosen.copy(
            captureMs = original.captureMs + captureMs,
            inferMs = original.inferMs + extraMs,
            totalPasses = original.totalPasses + passes,
            usedLowLightBoost = original.usedLowLightBoost,
            usedDarkRescue = match != null || !cancelled,
            darkBurstAttempted = burstAttempted,
            darkRescueFrames = aligned,
            darkRescueExposureMs = exposureMs,
            darkRescueIso = iso,
            rawSensorOrientationDeg = original.rawSensorOrientationDeg,
            activePhysicalCameraId = chosen.activePhysicalCameraId ?: original.activePhysicalCameraId,
            halRotateAndCropMode = chosen.halRotateAndCropMode ?: original.halRotateAndCropMode,
            captureWidth = if (original.captureWidth > 0) original.captureWidth else chosen.captureWidth,
            captureHeight = if (original.captureHeight > 0) original.captureHeight else chosen.captureHeight
        )
    }
}
