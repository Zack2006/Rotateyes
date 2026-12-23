package dev.rotateyes.core.model

/**
 * Display rotation matching Android [android.view.Surface.ROTATION_*] values.
 * [degrees] is the device's counter-clockwise rotation from its natural portrait orientation.
 */
enum class ScreenOrientation(
    val surfaceRotation: Int,
    val degrees: Int,
    val labelZh: String,
    val shortLabel: String
) {
    PORTRAIT(0, 0, "正常竖屏 (0°)", "竖屏 0°"),
    LANDSCAPE(1, 90, "左横屏 (90°)", "左横 90°"),
    REVERSE_PORTRAIT(2, 180, "倒置竖屏 (180°)", "倒竖 180°"),
    REVERSE_LANDSCAPE(3, 270, "右横屏 (270°)", "右横 270°");

    fun opposite(): ScreenOrientation = when (this) {
        PORTRAIT -> REVERSE_PORTRAIT
        REVERSE_PORTRAIT -> PORTRAIT
        LANDSCAPE -> REVERSE_LANDSCAPE
        REVERSE_LANDSCAPE -> LANDSCAPE
    }

    companion object {
        fun fromSurfaceRotation(rotation: Int): ScreenOrientation =
            entries.firstOrNull { it.surfaceRotation == rotation } ?: PORTRAIT

        fun fromDegrees(deg: Int): ScreenOrientation {
            val normalized = ((deg % 360) + 360) % 360
            return entries.minBy { angularDistance(normalized.toFloat(), it.degrees.toFloat()) }
        }

        fun angularDistance(a: Float, b: Float): Float {
            val diff = (((a - b) % 360f) + 540f) % 360f - 180f
            return kotlin.math.abs(diff)
        }
    }
}

enum class RotationMode(val labelZh: String, val descZh: String) {
    SYSTEM_SETTINGS(
        labelZh = "温和模式（推荐）",
        descZh = "通过系统 USER_ROTATION 控制方向，不干扰视频全屏按钮与游戏横屏"
    ),
    OVERLAY_FORCE(
        labelZh = "强力悬浮窗模式",
        descZh = "通过 0×0 透明悬浮窗全局接管方向，可覆盖锁死竖屏的应用（可能压制视频手动全屏）"
    )
}

enum class FallbackPolicy(val labelZh: String, val descZh: String) {
    KEEP_CURRENT(
        labelZh = "保持当前方向（推荐）",
        descZh = "关灯暗光、遮挡或未检测到人脸时不乱转，专注防误转"
    ),
    FALLBACK_TO_GRAVITY(
        labelZh = "回退重力传感器",
        descZh = "暗光或未检测到人脸时，按重力方向自然旋转"
    )
}

data class AppSettings(
    val rotationMode: RotationMode = RotationMode.SYSTEM_SETTINGS,
    val fallbackPolicy: FallbackPolicy = FallbackPolicy.KEEP_CURRENT,
    val allowReversePortrait: Boolean = false,
    val recheckOnUnlock: Boolean = true,
    val lowLightBoostEnabled: Boolean = true,
    val postSettleRecheckEnabled: Boolean = true,
    val debounceMs: Long = 450L,
    val cooldownMs: Long = 1200L,
    val settleConfirmDelayMs: Long = 2000L,
    val settleRetryDelayMs: Long = 1600L,
    val settleSecondRetryDelayMs: Long = 2400L,
    val postureShiftTriggerDeg: Float = 28f,
    val gravitySwitchThresholdDeg: Float = 55f,
    val rollConfirmMaxDeg: Float = 35f,
    val rollDeadzoneMaxDeg: Float = 55f
)

data class Point2D(
    val x: Float,
    val y: Float
)

/**
 * Single face detection in the coordinate system of the rotated upright-candidate image.
 * Landmark naming follows YuNet convention for unmirrored images:
 * - [rightEye]: subject's right eye (smaller x in upright image)
 * - [leftEye]: subject's left eye (larger x in upright image)
 */
data class FaceDetection(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val score: Float,
    val rightEye: Point2D,
    val leftEye: Point2D,
    val nose: Point2D,
    val rightMouth: Point2D,
    val leftMouth: Point2D
) {
    val area: Float get() = width * height
    val centerX: Float get() = x + width * 0.5f
    val centerY: Float get() = y + height * 0.5f
}

/**
 * Key anatomical landmarks extracted from 478-point FaceMesh mapped back into the rotated frame.
 * Verifies upright polarity: forehead < eyes < nose < lips < chin, plus left/right ears.
 */
data class AnatomyLandmarks(
    val forehead: Point2D,
    val rightEyeOuter: Point2D,
    val leftEyeOuter: Point2D,
    val noseTip: Point2D,
    val upperLip: Point2D,
    val lowerLip: Point2D,
    val chin: Point2D,
    val rightEar: Point2D,
    val leftEar: Point2D
)

/**
 * Per-orientation score breakdown across all 3 offline models for 4-way arbitration & debugging.
 */
data class OrientationScoreCard(
    val orientation: ScreenOrientation,
    val cwRotateDeg: Int,
    val yunetScore: Float,
    val blazeScore: Float,
    val meshLogit: Float,
    val meshProb: Float,
    val fusedScore: Float,
    val rollDeg: Float?,
    val anatomyOrderValid: Boolean
)

enum class TriggerReason(val labelZh: String) {
    GRAVITY_CHANGE("重力姿态变化"),
    POSTURE_SETTLED("姿态停稳触发"),
    POST_SETTLE_CONFIRM("稳态二次复核"),
    POST_SETTLE_RETRY("稳态自动补检"),
    UNLOCK_RECHECK("亮屏解锁校准"),
    MANUAL_TILE("快捷磁贴触发"),
    MANUAL_NOTIFICATION("通知栏校准"),
    MANUAL_DEBUG("调试页抓取")
}

enum class ServiceState(val labelZh: String) {
    STOPPED("未运行"),
    IDLE_MONITORING("监听中（0 相机占用）"),
    PAUSED_SCREEN_OFF("息屏休眠"),
    DEBOUNCING("等待姿势稳定"),
    CAPTURING("瞬时抓拍中"),
    INFERRING("离线识别中"),
    COOLDOWN("冷却防抖中"),
    RECHECKING("等待稳态复核"),
    DEGRADED("已暂停（需点击恢复）")
}

sealed class ProbeOutcome {
    data class FaceMatched(
        val orientation: ScreenOrientation,
        val detection: FaceDetection,
        val residualRollDeg: Float,
        val probePassIndex: Int,
        val rotatedWidth: Int,
        val rotatedHeight: Int,
        val cwRotateDeg: Int,
        val fusedScore: Float = detection.score,
        val marginVsOpposite: Float = 1f,
        val anatomy: AnatomyLandmarks? = null
    ) : ProbeOutcome()

    data class InRollDeadzone(
        val candidateOrientation: ScreenOrientation,
        val detection: FaceDetection,
        val residualRollDeg: Float,
        val rotatedWidth: Int,
        val rotatedHeight: Int,
        val cwRotateDeg: Int,
        val anatomy: AnatomyLandmarks? = null
    ) : ProbeOutcome()

    data class Ambiguous180(
        val bestOrientation: ScreenOrientation,
        val oppositeOrientation: ScreenOrientation,
        val bestFusedScore: Float,
        val oppositeFusedScore: Float
    ) : ProbeOutcome()

    data class DisallowedOrientation(
        val detectedOrientation: ScreenOrientation,
        val fusedScore: Float
    ) : ProbeOutcome()

    data class NoFaceFound(
        val isDark: Boolean
    ) : ProbeOutcome()

    data class Skipped(
        val reason: String
    ) : ProbeOutcome()

    data class Failed(
        val error: String
    ) : ProbeOutcome()
}

data class ProbeReport(
    val timestampMs: Long,
    val triggerReason: TriggerReason,
    val sensorOrientationDeg: Int,
    val proposedGravityOrientation: ScreenOrientation?,
    val previousOrientation: ScreenOrientation,
    val appliedOrientation: ScreenOrientation,
    val captureMs: Long,
    val inferMs: Long,
    val totalPasses: Int,
    val meanLuma: Float,
    val usedLowLightBoost: Boolean,
    val outcome: ProbeOutcome,
    val decisionSummary: String,
    val orientationScores: List<OrientationScoreCard> = emptyList(),
    val debugRgbaBytes: ByteArray? = null,
    val debugWidth: Int = 0,
    val debugHeight: Int = 0
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ProbeReport) return false
        return timestampMs == other.timestampMs &&
            triggerReason == other.triggerReason &&
            sensorOrientationDeg == other.sensorOrientationDeg &&
            proposedGravityOrientation == other.proposedGravityOrientation &&
            previousOrientation == other.previousOrientation &&
            appliedOrientation == other.appliedOrientation &&
            captureMs == other.captureMs &&
            inferMs == other.inferMs &&
            totalPasses == other.totalPasses &&
            meanLuma == other.meanLuma &&
            usedLowLightBoost == other.usedLowLightBoost &&
            outcome == other.outcome &&
            decisionSummary == other.decisionSummary &&
            orientationScores == other.orientationScores &&
            debugWidth == other.debugWidth &&
            debugHeight == other.debugHeight
    }

    override fun hashCode(): Int = timestampMs.hashCode() * 31 + decisionSummary.hashCode()
}
