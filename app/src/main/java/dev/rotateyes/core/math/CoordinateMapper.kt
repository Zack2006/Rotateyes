// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.math

import dev.rotateyes.core.model.AnatomyLandmarks
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.OrientationScoreCard
import dev.rotateyes.core.model.Point2D
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sqrt

data class GravityReading(
    val isFlat: Boolean,
    val continuousCcwDeg: Float?,
    val proposedOrientation: ScreenOrientation?
)

enum class RollVerdict {
    CONFIRMED_UPRIGHT,
    DEADZONE,
    REJECTED_GEOMETRY
}

data class FaceRollEvaluation(
    val verdict: RollVerdict,
    val residualRollDeg: Float,
    val geometryReason: String = "OK"
)

/**
 * Full evaluation bundle for one of the 4 candidate screen orientations (0°/90°/180°/270°).
 */
data class FourWayCandidate(
    val scoreCard: OrientationScoreCard,
    val detection: FaceDetection?,
    val rollEvaluation: FaceRollEvaluation?,
    val anatomy: AnatomyLandmarks?,
    val rotatedWidth: Int,
    val rotatedHeight: Int,
    val anti180OppositeFusedScore: Float? = null
)

/**
 * Pure-Kotlin coordinate, geometry, and 4-way anti-180° arbitration math.
 * Zero Android framework dependencies so every formula is 100% JVM unit-testable.
 */
object CoordinateMapper {

    fun sigmoid(x: Float): Float {
        val clamped = x.coerceIn(-60f, 60f)
        return (1.0 / (1.0 + exp(-clamped.toDouble()))).toFloat()
    }

    /**
     * Converts raw MediaPipe 478-pt FaceMesh face_flag logit (typically +10..+20 for upright,
     * -5..-30 for upside-down/invalid) into a calibrated [0, 1] uprightness probability.
     */
    fun meshLogitToProb(logit: Float): Float = sigmoid(logit / 5.0f)

    /**
     * Fuses independent upright evidence from:
     * - YuNet (5-pt detector, excels in dark & half-occluded faces)
     * - BlazeFace Short-Range (6-pt incl. ears, +0.30..0.38 margin on close-up selfies)
     * - FaceMesh 478-pt (forehead, eyebrows, eyes, nose, lips, chin, ears, +15..30 logit gap)
     */
    fun computeFusedUprightScore(
        yunetScore: Float,
        blazeScore: Float,
        meshLogit: Float,
        meshProb: Float,
        anatomyOrderValid: Boolean,
        hasAnatomyVerifier: Boolean,
        blazeActiveAcrossFrame: Boolean = true
    ): Float {
        // Reject non-finite model outputs before coerceIn() can silently clamp +Inf/-Inf into 1f/0f.
        if (!yunetScore.isFinite() || !blazeScore.isFinite() ||
            !meshLogit.isFinite() || !meshProb.isFinite()
        ) return Float.NaN
        if (!hasAnatomyVerifier) return yunetScore
        // Give 478-pt FaceMesh real discriminative weight alongside YuNet and BlazeFace, while
        // redistributing BlazeFace's weight cleanly in dim bedrooms where 128x128 BlazeFace is blind.
        val base = if (blazeActiveAcrossFrame) {
            0.38f * yunetScore + 0.30f * blazeScore + 0.32f * meshProb
        } else {
            0.66f * yunetScore + 0.34f * meshProb
        }
        // When FaceMesh actually evaluated this view (meshLogit > -45f), strongly suppress
        // upside-down/sideways hallucinations with deep negative logits (e.g. -10.8 / -10.2)
        // without harming ~40° tilted real faces whose un-derotated logit dips mildly to ~-3.0.
        val negMeshPenalty = if (meshLogit > -45f && meshLogit < -3.5f) {
            ((-meshLogit - 3.5f) / 5.5f).coerceIn(0f, 1f) * 0.24f
        } else {
            0f
        }
        val anatomyPenalty = when {
            meshLogit > 0f && !anatomyOrderValid -> 0.18f
            // When primary YuNet found nothing and FaceMesh failed to confirm anatomy (e.g. dark
            // close-up BlazeFace noise on the 180°-opposite view), prevent noise from inflating
            // oppositeFused and shrinking the 0° vs 180° margin into a false Ambiguous180.
            yunetScore <= 0f && meshLogit > -45f && !anatomyOrderValid -> 0.16f
            else -> 0f
        }
        return (base - negMeshPenalty - anatomyPenalty).coerceIn(0f, 1f)
    }

    /**
     * Mirrors a face bounding box 180° inside an image of size [width] x [height] so FaceMesh
     * can directly inspect the 180°-opposite orientation even if YuNet missed one side.
     * Preserves exact box center symmetry even when the source box extends slightly past frame edges.
     */
    fun rotateFaceBox180(box: FaceDetection, width: Int, height: Int): FaceDetection {
        val w = width.toFloat()
        val h = height.toFloat()
        fun rotPt(p: Point2D) = Point2D(w - p.x, h - p.y)
        return FaceDetection(
            x = w - (box.x + box.width),
            y = h - (box.y + box.height),
            width = box.width,
            height = box.height,
            score = 0f,
            rightEye = rotPt(box.leftEye),
            leftEye = rotPt(box.rightEye),
            nose = rotPt(box.nose),
            rightMouth = rotPt(box.leftMouth),
            leftMouth = rotPt(box.rightMouth),
            rightEar = box.leftEar?.let(::rotPt),
            leftEar = box.rightEar?.let(::rotPt)
        )
    }

    /**
     * Exhaustive 4-way orientation arbitration with Anti-180° margin guard.
     *
     * Key anti-180° guarantees:
     * 1. Evaluates ALL 4 orientations (0°, 90°, 180°, 270°) — never early-stops on a weak 180° false positive.
     * 2. Includes 180° (REVERSE_PORTRAIT) in the competition even when [allowReversePortrait] is false,
     *    so a genuine upside-down face beats a false-positive 0° detection and is safely suppressed.
     * 3. Requires a clear margin (>= [minOppositeMargin]) over the 180°-opposite orientation;
     *    if 0° vs 180° is ambiguous, returns [ProbeOutcome.Ambiguous180] instead of flipping blindly.
     */
    fun arbitrateFourWay(
        candidates: List<FourWayCandidate>,
        currentOrientation: ScreenOrientation,
        allowReversePortrait: Boolean,
        isDarkFrame: Boolean,
        hasAnatomyVerifier: Boolean,
        minFusedScore: Float = 0.50f,
        minOppositeMargin: Float = 0.08f,
        partialFaceMode: Boolean = false,
        confirmMaxRollDeg: Float = 35f,
        deadzoneMaxRollDeg: Float = 55f,
        currentOrientationVerified: Boolean = true,
        isMirroredCanvas: Boolean = false
    ): Pair<FourWayCandidate?, ProbeOutcome> {
        if (candidates.isEmpty()) {
            return null to ProbeOutcome.NoFaceFound(isDark = isDarkFrame)
        }

        val effectiveMinFused = when {
            partialFaceMode -> minOf(minFusedScore, 0.38f)
            isDarkFrame -> minOf(minFusedScore, 0.44f)
            else -> minFusedScore
        }
        val minYunetDirect = when {
            partialFaceMode -> 0.36f
            isDarkFrame -> 0.50f
            else -> 0.56f
        }
        val effectiveMinMargin = if (partialFaceMode) maxOf(minOppositeMargin, 0.10f) else minOppositeMargin

        fun isCandidateEligible(c: FourWayCandidate): Boolean {
            val sc = c.scoreCard
            val rollExplicitlyRejected = c.rollEvaluation?.verdict == RollVerdict.REJECTED_GEOMETRY
            val yunetOk = c.detection != null &&
                c.rollEvaluation != null &&
                !rollExplicitlyRejected &&
                (sc.yunetScore >= minYunetDirect ||
                    (hasAnatomyVerifier && sc.yunetScore >= (if (partialFaceMode) 0.30f else 0.44f) &&
                        sc.blazeScore >= (if (partialFaceMode) 0.48f else 0.62f)))
            val anatomyOverrideOk = hasAnatomyVerifier &&
                !rollExplicitlyRejected &&
                c.anatomy != null &&
                sc.anatomyOrderValid &&
                // A mesh-only view beyond the dead zone cannot win as upright.
                (c.rollEvaluation?.residualRollDeg ?: sc.rollDeg)?.let { abs(it) <= deadzoneMaxRollDeg } == true &&
                sc.blazeScore >= (if (partialFaceMode) 0.58f else 0.72f) &&
                sc.meshLogit >= (if (partialFaceMode) 4.0f else 5.0f)
            if (!yunetOk && !anatomyOverrideOk) return false

            // Reject dark/partial sideways hallucinations where FaceMesh strongly denies an upright
            // face (e.g. Mesh = -5.3..-6.4 ✗, fused = 0.38..0.41) while preserving real dark close-ups
            // (e.g. YuNet = 0.84, Mesh = -4.3, fused = 0.51).
            val deepNegMeshNoise = hasAnatomyVerifier &&
                (isDarkFrame || partialFaceMode) &&
                sc.meshLogit > -45f &&
                sc.meshLogit < DARK_DEEP_NEG_MESH_LOGIT &&
                !sc.anatomyOrderValid &&
                sc.fusedScore < DARK_DEEP_NEG_MESH_OVERRIDE_FUSED
            if (deepNegMeshNoise) return false

            // On Pass 3B synthetic horizontal-mirror canvases in dark rooms, mirrored shadows easily
            // form symmetric Rorschach ghosts with high YuNet but deep negative FaceMesh.
            val darkMirrorHallucination = isDarkFrame &&
                isMirroredCanvas &&
                hasAnatomyVerifier &&
                sc.meshLogit > -45f &&
                !sc.anatomyOrderValid &&
                (sc.meshLogit < DARK_MIRROR_MIN_MESH_LOGIT || sc.fusedScore < DARK_MIRROR_MIN_FUSED)
            if (darkMirrorHallucination) return false

            if (sc.fusedScore >= effectiveMinFused) return true
            // At 35°-55° head tilt in bright rooms, un-derotated BlazeFace/FaceMesh scores dip even
            // when YuNet cleanly detects the tilted face. Recognize it as DEADZONE (keeping current
            // orientation) instead of falling into a false NoFaceFound -> YieldToSystem flip.
            return !partialFaceMode &&
                c.rollEvaluation?.verdict == RollVerdict.DEADZONE &&
                sc.yunetScore >= 0.60f &&
                sc.fusedScore >= 0.40f
        }

        // Consider candidates that have either a valid YuNet face or strong BlazeFace + FaceMesh confirmation
        var best: FourWayCandidate? = null
        var bestIndex = -1
        for ((index, c) in candidates.withIndex()) {
            val sc = c.scoreCard
            // Opposite evidence matters even if the candidate itself is ineligible.
            if (!sc.fusedScore.isFinite() || !sc.yunetScore.isFinite() || !sc.blazeScore.isFinite() ||
                !sc.meshLogit.isFinite() || !sc.meshProb.isFinite() ||
                (c.anti180OppositeFusedScore != null && !c.anti180OppositeFusedScore.isFinite())
            ) return null to ProbeOutcome.Failed("离线视觉模型输出无效")
            if (isCandidateEligible(c) && (best == null || sc.fusedScore > best.scoreCard.fusedScore)) {
                best = c
                bestIndex = index
            }
        }

        val winner = best ?: return null to ProbeOutcome.NoFaceFound(isDark = isDarkFrame)
        val winCard = winner.scoreCard
        val oppositeOrientation = winCard.orientation.opposite()
        val opposite = candidates.lastOrNull { it.scoreCard.orientation == oppositeOrientation }
        val directOppositeFused = opposite?.scoreCard?.fusedScore ?: 0f
        val oppositeFused = maxOf(directOppositeFused, winner.anti180OppositeFusedScore ?: 0f)
        val marginVsOpposite = winCard.fusedScore - oppositeFused

        if (marginVsOpposite < effectiveMinMargin) {
            return winner to ProbeOutcome.Ambiguous180(
                bestOrientation = winCard.orientation,
                oppositeOrientation = winCard.orientation.opposite(),
                bestFusedScore = winCard.fusedScore,
                oppositeFusedScore = oppositeFused
            )
        }

        // Only filter disallowed REVERSE_PORTRAIT AFTER it has won the 4-way competition
        if (winCard.orientation == ScreenOrientation.REVERSE_PORTRAIT &&
            !allowReversePortrait &&
            currentOrientation != ScreenOrientation.REVERSE_PORTRAIT
        ) {
            return winner to ProbeOutcome.DisallowedOrientation(
                detectedOrientation = ScreenOrientation.REVERSE_PORTRAIT,
                fusedScore = winCard.fusedScore
            )
        }

        val effectiveDetection = winner.detection ?: synthesizeDetectionFromAnatomy(winner.anatomy!!, winCard.fusedScore)
        val effectiveRoll = winner.rollEvaluation?.residualRollDeg ?: winCard.rollDeg ?: 0f
        val absEffectiveRoll = abs(effectiveRoll)
        val inRollDeadzone = winner.rollEvaluation?.verdict == RollVerdict.DEADZONE ||
            (winner.rollEvaluation == null && winCard.rollDeg != null &&
                absEffectiveRoll > confirmMaxRollDeg && absEffectiveRoll <= deadzoneMaxRollDeg)

        if (inRollDeadzone) {
            return winner to ProbeOutcome.InRollDeadzone(
                candidateOrientation = winCard.orientation,
                detection = effectiveDetection,
                residualRollDeg = effectiveRoll,
                rotatedWidth = winner.rotatedWidth,
                rotatedHeight = winner.rotatedHeight,
                cwRotateDeg = winCard.cwRotateDeg,
                anatomy = winner.anatomy
            )
        }

        // 90°-adjacent conflict guard (Schmitt-trigger hysteresis around ~30°-50° head tilt):
        // Only protect a face-verified currentOrientation against genuinely ambiguous diagonal
        // competition — NEVER protect an unverified OS-flashed orientation and NEVER hijack an
        // unambiguously upright winner whose FaceMesh decisively crushes a sideways hallucination.
        val isAdjacentSwitch = winCard.orientation != currentOrientation &&
            winCard.orientation != currentOrientation.opposite()
        if (isAdjacentSwitch && currentOrientationVerified) {
            val currentCandidate = candidates.lastOrNull { it.scoreCard.orientation == currentOrientation }
            if (currentCandidate != null) {
                val curSc = currentCandidate.scoreCard
                val curRoll = currentCandidate.rollEvaluation?.residualRollDeg ?: curSc.rollDeg
                val curRollOk = currentCandidate.rollEvaluation?.verdict != RollVerdict.REJECTED_GEOMETRY &&
                    curRoll != null && curRoll.isFinite() && abs(curRoll) <= deadzoneMaxRollDeg
                val curCredible = curRollOk &&
                    (isCandidateEligible(currentCandidate) ||
                        (currentCandidate.detection != null &&
                            currentCandidate.rollEvaluation != null &&
                            curSc.yunetScore >= minYunetDirect &&
                            curSc.fusedScore >= effectiveMinFused * 0.78f))
                if (curCredible) {
                    val curAbsRoll = abs(curRoll!!)
                    val scoreMargin = winCard.fusedScore - curSc.fusedScore
                    val rollAdvantage = curAbsRoll - absEffectiveRoll
                    val winnerClearlyUpright = absEffectiveRoll <= minOf(confirmMaxRollDeg, ADJACENT_SWITCH_DIRECT_ROLL_DEG)
                    val winnerDecisiveMesh = winnerClearlyUpright &&
                        hasAnatomyVerifier &&
                        winCard.anatomyOrderValid &&
                        winCard.meshLogit >= ADJACENT_SWITCH_DECISIVE_MESH_LOGIT &&
                        (winCard.meshLogit - curSc.meshLogit) >= ADJACENT_SWITCH_DECISIVE_MESH_GAP
                    val winnerDecisiveScore = scoreMargin >= ADJACENT_SWITCH_MIN_SCORE_MARGIN
                    val winnerTiltedButDecisive = absEffectiveRoll <= confirmMaxRollDeg &&
                        ((winnerDecisiveScore && rollAdvantage >= ADJACENT_SWITCH_MIN_ROLL_ADVANTAGE_DEG) ||
                            (scoreMargin >= ADJACENT_SWITCH_ESCAPE_SCORE_MARGIN && rollAdvantage >= ADJACENT_SWITCH_ESCAPE_ROLL_ADVANTAGE_DEG))
                    val allowAdjacentFlip = winnerDecisiveMesh ||
                        (winnerDecisiveScore && winnerClearlyUpright) ||
                        winnerTiltedButDecisive
                    if (!allowAdjacentFlip) {
                        val keepDet = currentCandidate.detection
                            ?: currentCandidate.anatomy?.let { synthesizeDetectionFromAnatomy(it, curSc.fusedScore) }
                            ?: effectiveDetection
                        return currentCandidate to ProbeOutcome.InRollDeadzone(
                            candidateOrientation = currentOrientation,
                            detection = keepDet,
                            residualRollDeg = curRoll,
                            rotatedWidth = currentCandidate.rotatedWidth,
                            rotatedHeight = currentCandidate.rotatedHeight,
                            cwRotateDeg = curSc.cwRotateDeg,
                            anatomy = currentCandidate.anatomy
                        )
                    }
                }
            }
        }

        // In dark or partial-face recovery frames, switching away from currentOrientation without
        // positive FaceMesh confirmation requires stronger fused confidence (never flip on 0.38-0.47 noise).
        if (winCard.orientation != currentOrientation &&
            (isDarkFrame || partialFaceMode) &&
            hasAnatomyVerifier &&
            winCard.meshLogit > -45f &&
            winCard.meshLogit < 0f &&
            !winCard.anatomyOrderValid &&
            winCard.fusedScore < DARK_NEG_MESH_SWITCH_MIN_FUSED
        ) {
            return null to ProbeOutcome.NoFaceFound(isDark = isDarkFrame)
        }

        return winner to ProbeOutcome.FaceMatched(
            orientation = winCard.orientation,
            detection = effectiveDetection,
            residualRollDeg = effectiveRoll,
            probePassIndex = bestIndex,
            rotatedWidth = winner.rotatedWidth,
            rotatedHeight = winner.rotatedHeight,
            cwRotateDeg = winCard.cwRotateDeg,
            fusedScore = winCard.fusedScore,
            marginVsOpposite = marginVsOpposite,
            anatomy = winner.anatomy,
            usedPartialFaceExpansion = partialFaceMode
        )
    }

    private fun synthesizeDetectionFromAnatomy(anatomy: AnatomyLandmarks, score: Float): FaceDetection {
        val minX = minOf(anatomy.rightEar.x, anatomy.rightEyeOuter.x, anatomy.forehead.x)
        val maxX = maxOf(anatomy.leftEar.x, anatomy.leftEyeOuter.x, anatomy.forehead.x)
        val minY = anatomy.forehead.y
        val maxY = anatomy.chin.y
        val mouthHalf = (maxX - minX) * 0.14f
        val mouthMidX = (anatomy.upperLip.x + anatomy.lowerLip.x) * 0.5f
        val mouthMidY = (anatomy.upperLip.y + anatomy.lowerLip.y) * 0.5f
        return FaceDetection(
            x = minX,
            y = minY,
            width = (maxX - minX).coerceAtLeast(10f),
            height = (maxY - minY).coerceAtLeast(10f),
            score = score,
            rightEye = anatomy.rightEyeOuter,
            leftEye = anatomy.leftEyeOuter,
            nose = anatomy.noseTip,
            rightMouth = Point2D(mouthMidX - mouthHalf, mouthMidY),
            leftMouth = Point2D(mouthMidX + mouthHalf, mouthMidY)
        )
    }

    /** Reusable zero-allocation output container for the 20 Hz sensor hot path. */
    internal class MutableGravityReading {
        var isFlat: Boolean = true
        var continuousCcwDeg: Float = Float.NaN
        var tiltFromCurrentDeg: Float = 0f
        var proposedOrientation: ScreenOrientation? = null
    }

    /**
     * Allocation-free gravity orientation solver writing directly into [out].
     */
    internal fun computeGravityOrientationInto(
        gx: Float,
        gy: Float,
        gz: Float,
        currentOrientation: ScreenOrientation,
        allowReversePortrait: Boolean,
        out: MutableGravityReading,
        switchThresholdDeg: Float = 55f,
        flatZRatio: Float = 0.88f
    ) {
        val mag = sqrt(gx * gx + gy * gy + gz * gz)
        if (!mag.isFinite() || mag < 1e-3f || abs(gz) / mag > flatZRatio) {
            out.isFlat = true
            out.continuousCcwDeg = Float.NaN
            out.tiltFromCurrentDeg = 0f
            out.proposedOrientation = null
            return
        }

        val rawDeg = Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
        // atan2 is bounded to ±180°. Keep the original Float rounding at the wrap.
        val shifted = rawDeg + 360f
        val alphaCcw = if (shifted >= 360f) shifted - 360f else shifted
        out.isFlat = false
        out.continuousCcwDeg = alphaCcw

        val distFromCurrent = ScreenOrientation.angularDistance(alphaCcw, currentOrientation.degrees.toFloat())
        out.tiltFromCurrentDeg = distFromCurrent
        if (distFromCurrent < switchThresholdDeg) {
            out.proposedOrientation = currentOrientation
            return
        }

        val maxSnapDist = (90f - switchThresholdDeg).coerceIn(15f, 45f)
        var proposed: ScreenOrientation? = null
        var bestDist = Float.POSITIVE_INFINITY
        var fallbackNearest: ScreenOrientation? = null
        var fallbackDist = Float.POSITIVE_INFINITY
        for (candidate in GRAVITY_CANDIDATES) {
            if (!allowReversePortrait && candidate == ScreenOrientation.REVERSE_PORTRAIT) continue
            val distance = if (candidate == currentOrientation) distFromCurrent
                else ScreenOrientation.angularDistance(alphaCcw, candidate.degrees.toFloat())
            if (distance <= maxSnapDist && distance < bestDist) {
                proposed = candidate
                bestDist = distance
            }
            if (candidate != currentOrientation && distance < fallbackDist) {
                fallbackNearest = candidate
                fallbackDist = distance
            }
        }
        // Eliminate far-side 20° dead holes (e.g. 215°–235° when currentOrientation=90°) that used
        // to teleport proposedOrientation 135° back to currentOrientation, while still preserving
        // pure upside-down (~180°, dist=90° from both landscapes) fallback when allowReversePortrait=false.
        out.proposedOrientation = proposed
            ?: fallbackNearest?.takeIf { fallbackDist < GRAVITY_FAR_HOLE_MAX_SNAP_DEG }
            ?: currentOrientation
    }

    /**
     * Converts Android accelerometer/gravity vector (m/s^2, +X right, +Y top, +Z out of screen)
     * into a target [ScreenOrientation] with flat-surface guard and hysteresis.
     */
    fun computeGravityOrientation(
        gx: Float,
        gy: Float,
        gz: Float,
        currentOrientation: ScreenOrientation,
        allowReversePortrait: Boolean,
        switchThresholdDeg: Float = 55f,
        flatZRatio: Float = 0.88f
    ): GravityReading {
        val scratch = MutableGravityReading()
        computeGravityOrientationInto(
            gx = gx,
            gy = gy,
            gz = gz,
            currentOrientation = currentOrientation,
            allowReversePortrait = allowReversePortrait,
            out = scratch,
            switchThresholdDeg = switchThresholdDeg,
            flatZRatio = flatZRatio
        )
        return GravityReading(
            isFlat = scratch.isFlat,
            continuousCcwDeg = if (scratch.continuousCcwDeg.isNaN()) null else scratch.continuousCcwDeg,
            proposedOrientation = scratch.proposedOrientation
        )
    }

    private val GRAVITY_CANDIDATES = arrayOf(
        ScreenOrientation.PORTRAIT, ScreenOrientation.LANDSCAPE,
        ScreenOrientation.REVERSE_LANDSCAPE, ScreenOrientation.REVERSE_PORTRAIT
    )

    /**
     * Exact clockwise rotation angle to transform a raw unmirrored front-camera sensor frame
     * (with [sensorOrientationDeg] = CameraCharacteristics.SENSOR_ORIENTATION) into an upright
     * image assuming the user is viewing the device at [candidateDisplayOrientation].
     *
     * Front-facing camera formula: (S + D) mod 360.
     */
    fun frontCameraCwRotationDeg(
        sensorOrientationDeg: Int,
        candidateDisplayOrientation: ScreenOrientation
    ): Int {
        return (((sensorOrientationDeg + candidateDisplayOrientation.degrees) % 360) + 360) % 360
    }

    /**
     * Returns all 4 orientations (always including REVERSE_PORTRAIT for 4-way anti-180° competition),
     * ordered cleanly with proposed & current first.
     */
    fun buildAllFourOrientations(
        proposedGravity: ScreenOrientation?,
        currentOrientation: ScreenOrientation
    ): List<ScreenOrientation> {
        val result = LinkedHashSet<ScreenOrientation>()
        proposedGravity?.let { result.add(it) }
        result.add(currentOrientation)
        result.add(ScreenOrientation.PORTRAIT)
        result.add(ScreenOrientation.LANDSCAPE)
        result.add(ScreenOrientation.REVERSE_PORTRAIT)
        result.add(ScreenOrientation.REVERSE_LANDSCAPE)
        return result.toList()
    }

    /**
     * Kept for backward compatibility & display ordering of allowed targets.
     */
    fun buildProbeOrder(
        proposedGravity: ScreenOrientation?,
        currentOrientation: ScreenOrientation,
        allowReversePortrait: Boolean
    ): List<ScreenOrientation> {
        val result = LinkedHashSet<ScreenOrientation>()
        fun addIfAllowed(o: ScreenOrientation?) {
            if (o == null) return
            if (o == ScreenOrientation.REVERSE_PORTRAIT && !allowReversePortrait && o != currentOrientation) return
            result.add(o)
        }

        addIfAllowed(proposedGravity)
        addIfAllowed(currentOrientation)
        addIfAllowed(ScreenOrientation.PORTRAIT)
        addIfAllowed(ScreenOrientation.LANDSCAPE)
        addIfAllowed(ScreenOrientation.REVERSE_LANDSCAPE)
        if (allowReversePortrait) {
            addIfAllowed(ScreenOrientation.REVERSE_PORTRAIT)
        }
        return result.toList()
    }

    /**
     * Evaluates a detected face's 5-point landmarks in an unmirrored upright-candidate image.
     * - When [imageHeight] is provided and the lower face (chin/mouth) is clipped against the bottom
     *   border, validates upright polarity using the rigid eyes + nose downward triangle so valid
     *   missing-chin upright faces are not discarded when mouth landmarks compress upward.
     * - In [partialFaceMode] (half-face / edge-cropped / close-up recovery), relaxes tight eye-spacing
     *   and vertical-span ratios slightly while keeping upright polarity strictly enforced.
     */
    fun evaluateFaceRoll(
        detection: FaceDetection,
        confirmMaxRollDeg: Float = 35f,
        deadzoneMaxRollDeg: Float = 55f,
        partialFaceMode: Boolean = false,
        imageWidth: Int = 0,
        imageHeight: Int = 0
    ): FaceRollEvaluation {
        val eyeDx = detection.leftEye.x - detection.rightEye.x
        val eyeDy = detection.leftEye.y - detection.rightEye.y
        val eyeDist = hypot(eyeDx, eyeDy)

        val minEyeWidthRatio = if (partialFaceMode) 0.085f else 0.12f
        if (eyeDist < 3.5f || (detection.width > 1f && eyeDist < detection.width * minEyeWidthRatio)) {
            return FaceRollEvaluation(
                verdict = RollVerdict.REJECTED_GEOMETRY,
                residualRollDeg = 0f,
                geometryReason = "eye_distance_too_small"
            )
        }

        val eyeMidX = (detection.rightEye.x + detection.leftEye.x) * 0.5f
        val eyeMidY = (detection.rightEye.y + detection.leftEye.y) * 0.5f
        val mouthMidX = (detection.rightMouth.x + detection.leftMouth.x) * 0.5f
        val mouthMidY = (detection.rightMouth.y + detection.leftMouth.y) * 0.5f

        // Real eyes and nose must lie inside the actual captured frame (with tiny sub-pixel border margin).
        // Immediately eliminates sideways/edge hallucinations where a regressed eye sits off-frame (e.g. y < 0).
        if (imageWidth > 0 && imageHeight > 0) {
            val tol = 1.5f
            fun inBounds(p: Point2D): Boolean =
                p.x in -tol..(imageWidth + tol) && p.y in -tol..(imageHeight + tol)
            if (!inBounds(detection.rightEye) || !inBounds(detection.leftEye) || !inBounds(detection.nose)) {
                return FaceRollEvaluation(
                    verdict = RollVerdict.REJECTED_GEOMETRY,
                    residualRollDeg = 0f,
                    geometryReason = "landmarks_out_of_frame"
                )
            }
            val bottomMouthAllowance = maxOf(18f, eyeDist * 0.55f)
            if (mouthMidX !in -6f..(imageWidth + 6f) ||
                mouthMidY !in -4f..(imageHeight + bottomMouthAllowance)
            ) {
                return FaceRollEvaluation(
                    verdict = RollVerdict.REJECTED_GEOMETRY,
                    residualRollDeg = 0f,
                    geometryReason = "mouth_out_of_frame"
                )
            }
        }

        val downDx = mouthMidX - eyeMidX
        val downDy = mouthMidY - eyeMidY
        val faceVertDist = hypot(downDx, downDy)

        val noseDx = detection.nose.x - eyeMidX
        val noseDy = detection.nose.y - eyeMidY
        val noseDist = hypot(noseDx, noseDy)

        val eyeRollDeg = Math.toDegrees(atan2(eyeDy.toDouble(), eyeDx.toDouble())).toFloat()

        // When BlazeFace ear keypoints are available, reject swapped/sideways ear polarity.
        val rEar = detection.rightEar
        val lEar = detection.leftEar
        if (rEar != null && lEar != null &&
            rEar.x.isFinite() && rEar.y.isFinite() && lEar.x.isFinite() && lEar.y.isFinite()
        ) {
            val earDx = lEar.x - rEar.x
            val earDy = lEar.y - rEar.y
            val earSpan = hypot(earDx, earDy)
            val earRollDeg = Math.toDegrees(atan2(earDy.toDouble(), earDx.toDouble())).toFloat()
            val maxEarRollDiff = if (partialFaceMode) 58f else 50f
            if (earSpan < eyeDist * 0.50f ||
                ScreenOrientation.angularDistance(eyeRollDeg, earRollDeg) > maxEarRollDiff
            ) {
                return FaceRollEvaluation(
                    verdict = RollVerdict.REJECTED_GEOMETRY,
                    residualRollDeg = eyeRollDeg,
                    geometryReason = "ear_polarity_mismatch"
                )
            }
        }

        val effectiveBottom = if (partialFaceMode && imageHeight > 0) {
            imageHeight * 0.82f
        } else {
            imageHeight.toFloat()
        }
        val bottomEdgeMargin = maxOf(6f, detection.height * 0.08f)
        val mouthEdgeMargin = maxOf(8f, eyeDist * 0.28f)
        val boxBottom = detection.y + detection.height
        val lowerFaceBottomClipped = imageHeight > 0 &&
            (boxBottom >= effectiveBottom - bottomEdgeMargin || mouthMidY >= effectiveBottom - mouthEdgeMargin) &&
            eyeMidY < effectiveBottom - maxOf(8f, eyeDist * 0.35f)

        val minVertRatio = if (partialFaceMode) 0.24f else 0.35f
        val maxConsistencyDiff = if (partialFaceMode) 48f else 40f

        val standardVertOk = downDy > 0f && faceVertDist >= eyeDist * minVertRatio
        val standardAxisOk = if (standardVertOk) {
            val axisRollDeg = Math.toDegrees(atan2((-downDx).toDouble(), downDy.toDouble())).toFloat()
            ScreenOrientation.angularDistance(eyeRollDeg, axisRollDeg) <= maxConsistencyDiff
        } else {
            false
        }
        val noseNotInverted = noseDy >= -eyeDist * 0.12f && mouthMidY >= detection.nose.y - eyeDist * 0.15f

        // Verify the nose lies reasonably near the eyeMid -> mouthMid symmetry axis rather than
        // forming a sharp sideways lightning-bolt zig-zag (typical hallucination on 90°-rotated faces).
        val noseCollinearOk = if (standardVertOk && noseNotInverted) {
            val uDownX = downDx / faceVertDist
            val uDownY = downDy / faceVertDist
            val latOffset = abs(noseDx * uDownY - noseDy * uDownX)
            val maxLatOffset = maxOf(
                eyeDist * (if (partialFaceMode) 0.72f else 0.62f),
                faceVertDist * (if (partialFaceMode) 0.48f else 0.42f)
            )
            val nmDx = mouthMidX - detection.nose.x
            val nmDy = mouthMidY - detection.nose.y
            val nmDist = hypot(nmDx, nmDy)
            val kinkOk = if (noseDist >= eyeDist * 0.20f && nmDist >= eyeDist * 0.20f) {
                val upperAngle = Math.toDegrees(atan2((-noseDx).toDouble(), noseDy.toDouble())).toFloat()
                val lowerAngle = Math.toDegrees(atan2((-nmDx).toDouble(), nmDy.toDouble())).toFloat()
                val maxKink = if (partialFaceMode) 62f else 55f
                ScreenOrientation.angularDistance(upperAngle, lowerAngle) <= maxKink
            } else {
                true
            }
            latOffset <= maxLatOffset && kinkOk
        } else {
            false
        }

        val mouthDx = detection.leftMouth.x - detection.rightMouth.x
        val mouthDy = detection.leftMouth.y - detection.rightMouth.y
        val mouthDist = hypot(mouthDx, mouthDy)
        val mouthRollOk = if (mouthDist >= eyeDist * 0.25f) {
            val mouthRollDeg = Math.toDegrees(atan2(mouthDy.toDouble(), mouthDx.toDouble())).toFloat()
            val maxMouthRollDiff = if (partialFaceMode) 68f else 60f
            ScreenOrientation.angularDistance(eyeRollDeg, mouthRollDeg) <= maxMouthRollDiff
        } else {
            true
        }

        if (standardVertOk && standardAxisOk && noseNotInverted && noseCollinearOk && mouthRollOk) {
            // Standard full-face (or top-cropped missing-forehead) geometry passed cleanly.
        } else if (lowerFaceBottomClipped) {
            // Missing-chin / bottom-cropped face: mouth landmarks can compress near the bottom edge,
            // so validate upright polarity via the rigid downward eyes -> nose triangle instead.
            val noseAxisRollDeg = Math.toDegrees(atan2((-noseDx).toDouble(), noseDy.toDouble())).toFloat()
            val noseConsistencyDiff = ScreenOrientation.angularDistance(eyeRollDeg, noseAxisRollDeg)
            val maxNoseConsistency = if (partialFaceMode) 44f else 36f
            val noseTriangleOk = eyeDx > 0f &&
                noseDy > 0f &&
                noseDist >= eyeDist * 0.16f &&
                noseConsistencyDiff <= maxNoseConsistency &&
                mouthMidY >= eyeMidY + eyeDist * 0.05f &&
                mouthMidY >= detection.nose.y - eyeDist * 0.18f
            if (!noseTriangleOk) {
                return FaceRollEvaluation(
                    verdict = RollVerdict.REJECTED_GEOMETRY,
                    residualRollDeg = if (noseDy <= 0f || downDy <= 0f) 180f else eyeRollDeg,
                    geometryReason = "bottom_clipped_nose_geometry_invalid"
                )
            }
        } else if (!standardVertOk) {
            return FaceRollEvaluation(
                verdict = RollVerdict.REJECTED_GEOMETRY,
                residualRollDeg = 180f,
                geometryReason = "mouth_not_below_eyes"
            )
        } else if (!noseNotInverted) {
            return FaceRollEvaluation(
                verdict = RollVerdict.REJECTED_GEOMETRY,
                residualRollDeg = 180f,
                geometryReason = "nose_polarity_invalid"
            )
        } else if (!noseCollinearOk) {
            return FaceRollEvaluation(
                verdict = RollVerdict.REJECTED_GEOMETRY,
                residualRollDeg = eyeRollDeg,
                geometryReason = "nose_zigzag_mismatch"
            )
        } else if (!mouthRollOk) {
            return FaceRollEvaluation(
                verdict = RollVerdict.REJECTED_GEOMETRY,
                residualRollDeg = eyeRollDeg,
                geometryReason = "mouth_roll_mismatch"
            )
        } else {
            return FaceRollEvaluation(
                verdict = RollVerdict.REJECTED_GEOMETRY,
                residualRollDeg = eyeRollDeg,
                geometryReason = "eye_mouth_axis_mismatch"
            )
        }

        val absRoll = abs(eyeRollDeg)
        return when {
            absRoll <= confirmMaxRollDeg -> FaceRollEvaluation(
                verdict = RollVerdict.CONFIRMED_UPRIGHT,
                residualRollDeg = eyeRollDeg
            )
            absRoll <= deadzoneMaxRollDeg -> FaceRollEvaluation(
                verdict = RollVerdict.DEADZONE,
                residualRollDeg = eyeRollDeg
            )
            else -> FaceRollEvaluation(
                verdict = RollVerdict.REJECTED_GEOMETRY,
                residualRollDeg = eyeRollDeg,
                geometryReason = "roll_exceeds_deadzone"
            )
        }
    }

    /**
     * Guards Pass 3B (`MirrorSides` horizontal-reflection canvas) against detections hallucinated
     * inside synthetic side/top/bottom padding strips: requires substantial bounding-box overlap
     * with the unpadded real frame plus at least one real eye and a grounded nose.
     */
    fun isGroundedInMirroredCanvas(
        detection: FaceDetection,
        canvasWidth: Int,
        canvasHeight: Int
    ): Boolean {
        if (canvasWidth <= 0 || canvasHeight <= 0) return true
        val realMinX = canvasWidth * 0.215f
        val realMaxX = canvasWidth * 0.785f
        val realMinY = canvasHeight * 0.185f
        val realMaxY = canvasHeight * 0.815f

        val interLeft = maxOf(detection.x, realMinX)
        val interRight = minOf(detection.x + detection.width, realMaxX)
        val interTop = maxOf(detection.y, realMinY)
        val interBottom = minOf(detection.y + detection.height, realMaxY)
        val interW = (interRight - interLeft).coerceAtLeast(0f)
        val interH = (interBottom - interTop).coerceAtLeast(0f)
        val boxArea = (detection.width * detection.height).coerceAtLeast(1f)
        if ((interW * interH) / boxArea < 0.42f) return false

        fun inReal(p: Point2D): Boolean = p.x in realMinX..realMaxX && p.y in realMinY..realMaxY
        val hasRealEye = inReal(detection.rightEye) || inReal(detection.leftEye)
        val noseToleranceX = detection.width * 0.12f
        val noseGrounded = detection.nose.x in (realMinX - noseToleranceX)..(realMaxX + noseToleranceX) &&
            detection.nose.y in realMinY..realMaxY
        return hasRealEye && noseGrounded
    }

    /**
     * Picks the primary viewer's face when multiple faces appear in frame:
     * prefers larger faces closer to the center of the camera FOV.
     */
    fun selectPrimaryFace(
        detections: List<FaceDetection>,
        imageWidth: Int,
        imageHeight: Int
    ): FaceDetection? {
        if (detections.isEmpty()) return null
        if (detections.size == 1) return detections.first()

        val halfW = (imageWidth * 0.5f).coerceAtLeast(1f)
        val halfH = (imageHeight * 0.5f).coerceAtLeast(1f)
        val maxDist = hypot(halfW, halfH)

        return detections.maxByOrNull { det ->
            val dist = hypot(det.centerX - halfW, det.centerY - halfH) / maxDist
            val centerWeight = (1f - 0.35f * dist).coerceAtLeast(0.5f)
            det.area * centerWeight * det.score
        }
    }

    private const val ADJACENT_SWITCH_DIRECT_ROLL_DEG = 18f
    private const val ADJACENT_SWITCH_MIN_ROLL_ADVANTAGE_DEG = 12f
    private const val ADJACENT_SWITCH_MIN_SCORE_MARGIN = 0.12f
    private const val ADJACENT_SWITCH_ESCAPE_SCORE_MARGIN = 0.22f
    private const val ADJACENT_SWITCH_ESCAPE_ROLL_ADVANTAGE_DEG = 10f
    private const val ADJACENT_SWITCH_DECISIVE_MESH_LOGIT = 8.0f
    private const val ADJACENT_SWITCH_DECISIVE_MESH_GAP = 5.0f
    private const val DARK_DEEP_NEG_MESH_LOGIT = -4.8f
    private const val DARK_DEEP_NEG_MESH_OVERRIDE_FUSED = 0.54f
    private const val DARK_MIRROR_MIN_MESH_LOGIT = -3.0f
    private const val DARK_MIRROR_MIN_FUSED = 0.48f
    private const val DARK_NEG_MESH_SWITCH_MIN_FUSED = 0.48f
    private const val GRAVITY_FAR_HOLE_MAX_SNAP_DEG = 65f
}
