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

    /**
     * Human-readable orientation label aware of whether the active display's natural 0° state
     * is landscape (e.g. wide book-style foldable inner screens like 2364x1672) or portrait.
     */
    fun labelForDisplay(isNaturalLandscape: Boolean): String = if (!isNaturalLandscape) {
        labelZh
    } else {
        when (this) {
            PORTRAIT -> "自然横屏 (0°)"
            LANDSCAPE -> "竖屏 (90°)"
            REVERSE_PORTRAIT -> "反向横屏 (180°)"
            REVERSE_LANDSCAPE -> "竖屏 (270°)"
        }
    }

    fun shortLabelForDisplay(isNaturalLandscape: Boolean): String = if (!isNaturalLandscape) {
        shortLabel
    } else {
        when (this) {
            PORTRAIT -> "横屏 0°"
            LANDSCAPE -> "竖屏 90°"
            REVERSE_PORTRAIT -> "反横 180°"
            REVERSE_LANDSCAPE -> "竖屏 270°"
        }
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

enum class DisplayFoldProfile(val labelZh: String) {
    OUTER_OR_SLAB("外屏/直板"),
    INNER_UNFOLDED("展开内屏")
}

data class FrontCameraInfo(
    val id: String,
    val sensorOrientationDeg: Int,
    val isAvailable: Boolean,
    val pixelArrayWidth: Int = 0,
    val pixelArrayHeight: Int = 0
)

enum class SensitivityProfile(
    val level: Int,
    val labelZh: String,
    val shortLabel: String,
    val descZh: String,
    val stillnessWindowMs: Long,
    val cooldownMs: Long,
    val postureShiftTriggerDeg: Float,
    val peakExcursionTriggerDeg: Float,
    val movingSpeedThresholdDegPerSec: Float,
    val quietDriftThresholdDeg: Float,
    val maxMotionHoldMs: Long,
    val settleConfirmDelayMs: Long,
    val settleRetryDelayMs: Long,
    val settleSecondRetryDelayMs: Long,
    val maxUncertainRetries: Int,
    val allowConfirmRecheck: Boolean
) {
    ULTRA_SAVER(
        level = 1,
        labelZh = "1档 · 极简省电（极保守）",
        shortLabel = "极简省电",
        descZh = "仅在 ≥52° 明显大翻转且完全静止 0.85s 后触发单次识别，无自动补检，冷却 3.5s，最大化省电与隐私静默",
        stillnessWindowMs = 850L,
        cooldownMs = 3500L,
        postureShiftTriggerDeg = 52f,
        peakExcursionTriggerDeg = 65f,
        movingSpeedThresholdDegPerSec = 16f,
        quietDriftThresholdDeg = 5.0f,
        maxMotionHoldMs = 3000L,
        settleConfirmDelayMs = 3200L,
        settleRetryDelayMs = 2800L,
        settleSecondRetryDelayMs = 3800L,
        maxUncertainRetries = 0,
        allowConfirmRecheck = false
    ),
    CONSERVATIVE(
        level = 2,
        labelZh = "2档 · 稳健省电",
        shortLabel = "稳健省电",
        descZh = "等待 0.52s 停稳、≥38° 姿态变化才识别，冷却 1.8s，最多补检 1 次，少亮绿点且抗误触",
        stillnessWindowMs = 520L,
        cooldownMs = 1800L,
        postureShiftTriggerDeg = 38f,
        peakExcursionTriggerDeg = 46f,
        movingSpeedThresholdDegPerSec = 20f,
        quietDriftThresholdDeg = 6.0f,
        maxMotionHoldMs = 2200L,
        settleConfirmDelayMs = 2600L,
        settleRetryDelayMs = 2200L,
        settleSecondRetryDelayMs = 3200L,
        maxUncertainRetries = 1,
        allowConfirmRecheck = true
    ),
    BALANCED(
        level = 3,
        labelZh = "3档 · 智能均衡（默认推荐）",
        shortLabel = "智能均衡",
        descZh = "停稳 0.32s、≥26° 触发，冷却 0.85s，兼顾躺床稳态复核、单手竖持流畅度与低功耗",
        stillnessWindowMs = 320L,
        cooldownMs = 850L,
        postureShiftTriggerDeg = 26f,
        peakExcursionTriggerDeg = 34f,
        movingSpeedThresholdDegPerSec = 26f,
        quietDriftThresholdDeg = 7.5f,
        maxMotionHoldMs = 1600L,
        settleConfirmDelayMs = 2000L,
        settleRetryDelayMs = 1600L,
        settleSecondRetryDelayMs = 2400L,
        maxUncertainRetries = 2,
        allowConfirmRecheck = true
    ),
    RESPONSIVE(
        level = 4,
        labelZh = "4档 · 敏捷响应",
        shortLabel = "敏捷响应",
        descZh = "停稳 0.22s、≥21° 轻微调整即检，冷却 0.65s，复核提速至 1.7s，适合频繁横竖切换",
        stillnessWindowMs = 220L,
        cooldownMs = 650L,
        postureShiftTriggerDeg = 21f,
        peakExcursionTriggerDeg = 28f,
        movingSpeedThresholdDegPerSec = 30f,
        quietDriftThresholdDeg = 8.5f,
        maxMotionHoldMs = 1200L,
        settleConfirmDelayMs = 1700L,
        settleRetryDelayMs = 1300L,
        settleSecondRetryDelayMs = 2000L,
        maxUncertainRetries = 2,
        allowConfirmRecheck = true
    ),
    ULTRA_RESPONSIVE(
        level = 5,
        labelZh = "5档 · 极速高频（极灵敏）",
        shortLabel = "极速高频",
        descZh = "紧贴硬件调度安全上限：停稳 0.14s、≥16° 微调即检、冷却 0.45s，反应极快但前摄唤醒较频繁",
        stillnessWindowMs = 140L,
        cooldownMs = 450L,
        postureShiftTriggerDeg = 16f,
        peakExcursionTriggerDeg = 22f,
        movingSpeedThresholdDegPerSec = 36f,
        quietDriftThresholdDeg = 10.0f,
        maxMotionHoldMs = 850L,
        settleConfirmDelayMs = 1400L,
        settleRetryDelayMs = 1000L,
        settleSecondRetryDelayMs = 1600L,
        maxUncertainRetries = 2,
        allowConfirmRecheck = true
    );

    companion object {
        fun fromLevel(level: Int): SensitivityProfile =
            entries.firstOrNull { it.level == level } ?: BALANCED
    }
}

enum class CameraBusyPolicy(val labelZh: String, val descZh: String) {
    YIELD_TO_SYSTEM(
        labelZh = "交还系统原生决定（推荐）",
        descZh = "自拍、刷脸支付、活体认证或视频通话占用前摄时立刻退让不干涉，交回系统陀螺仪与当前 App 方向约束；前摄释放后自动复核接回"
    ),
    KEEP_LAST_ORIENTATION(
        labelZh = "保持最后一次识别方向",
        descZh = "前摄被占用期间维持当前方向不变（适合侧躺微信视频防误转；强力悬浮窗模式下若停在横屏可能影响竖屏刷脸页）"
    )
}

enum class FallbackPolicy(val labelZh: String, val descZh: String) {
    YIELD_TO_SYSTEM(
        labelZh = "交还系统原生决定（推荐）",
        descZh = "黑灯暗光、遮挡或置信度过低时不干涉，交回系统自身的自动旋转或方向锁设置"
    ),
    KEEP_CURRENT(
        labelZh = "保持当前方向",
        descZh = "暗光或未检测到人脸时不旋转，继续锁定当前方向"
    ),
    FALLBACK_TO_GRAVITY(
        labelZh = "回退重力传感器",
        descZh = "暗光或未检测到人脸时，强制按重力方向旋转"
    )
}

enum class OuterRotationEngine(val labelZh: String, val descZh: String) {
    SYSTEM_COHERENT(
        labelZh = "系统原生连贯通道 · USER_ROTATION（默认推荐）",
        descZh = "不挂载越权悬浮窗，通过系统方向控制支持旋转的应用；外屏桌面绝不横屏重叠，切多任务与回桌面动画 100% 连贯丝滑"
    ),
    OVERLAY_APP_ONLY(
        labelZh = "仅普通应用悬浮窗强力覆盖（进阶）",
        descZh = "可将原生锁死竖屏的普通应用强掰横屏；进入桌面/多任务自动撤除悬浮窗，竖屏 0° 不挂悬浮窗（注意：上滑手势首帧早于无障碍回调，强掰横屏后切多任务仍可能出现短暂过渡跳变）"
    )
}

enum class OuterLauncherRecentsPolicy(val labelZh: String, val descZh: String) {
    COHERENT_NATIVE(
        labelZh = "桌面禁横屏 · 多任务连贯跟随前应用（默认推荐）",
        descZh = "桌面与多任务绝不挂载悬浮窗；从横屏应用上滑多任务保持原生横屏多任务不撕裂，回桌面由系统原生播放连贯竖屏倒放动画，零图标重叠"
    ),
    LOCK_DESKTOP_ONLY(
        labelZh = "仅桌面强制锁竖屏 0° · 多任务跟随前应用",
        descZh = "回到桌面时额外锁回 USER_ROTATION=0（适配系统自带外屏横屏桌面的机型），上滑多任务保持与前应用方向一致不撕裂"
    ),
    LOCK_DESKTOP_AND_RECENTS(
        labelZh = "桌面与多任务一律强制锁竖屏 0°",
        descZh = "进入桌面或上滑多任务均撤除悬浮窗并强制回正竖屏 0°（偏好任何状态下后台卡片均为竖屏时选用）"
    ),
    NO_PROTECTION(
        labelZh = "不干涉桌面与多任务",
        descZh = "不做特殊处理，完全跟随人脸或系统（仅建议原生适配横屏的第三方桌面）"
    )
}

enum class InnerLauncherPolicy(val labelZh: String, val descZh: String) {
    ALLOW_ROTATE(
        labelZh = "允许内屏桌面与多任务自由跟随人脸旋转（默认推荐）",
        descZh = "展开大屏原生适配四向桌面与多任务，直接彻底切换系统方向，动画完全连贯"
    ),
    LOCK_NATURAL(
        labelZh = "内屏桌面与多任务锁回默认 0°",
        descZh = "仅普通应用跟随人脸旋转，回到内屏桌面或多任务时自动锁回默认自然方向 0°"
    )
}

enum class LauncherRotationPolicy(val labelZh: String, val descZh: String) {
    RESPECT_SYSTEM_AUTO(
        labelZh = "智能遵循系统桌面规则（推荐）",
        descZh = "直板机与折叠屏外屏保护桌面不乱序，展开内屏允许桌面自由旋转"
    ),
    ALWAYS_LOCK_NATURAL(
        labelZh = "始终禁止桌面与多任务旋转",
        descZh = "无论外屏还是内屏，进入桌面与多任务一律锁回 0°"
    ),
    ALLOW_FOLLOW_FACE(
        labelZh = "允许桌面与多任务跟随人脸旋转",
        descZh = "不对桌面与多任务做特殊保护"
    )
}

enum class AppRuleCategory(val titleZh: String) {
    FOLLOW("一、跟随与智能控制"),
    SYSTEM_OR_LOCK("二、交由系统与锁定"),
    FIXED_DIRECTION("三、固定四个方向（与识别无关）")
}

/**
 * Per-app orientation rule supporting both AI-service whitelist overrides and standalone
 * custom orientation locking even when the camera face-rotation service is OFF.
 */
enum class AppRotationRule(
    val category: AppRuleCategory,
    val labelZh: String,
    val shortLabel: String,
    val descZh: String
) {
    DEFAULT(
        category = AppRuleCategory.FOLLOW,
        labelZh = "默认（跟随总开关）",
        shortLabel = "默认",
        descZh = "优先听总开关：开启智能旋转时用人脸识别；关闭智能旋转时完全交回系统原生控制"
    ),
    FOLLOW_ROTATEYES(
        category = AppRuleCategory.FOLLOW,
        labelZh = "听 Rotateyes 人脸识别",
        shortLabel = "听本软件",
        descZh = "进入此应用时强制由本软件人脸识别接管（需智能旋转总开关已开启）"
    ),
    SYSTEM_NATIVE(
        category = AppRuleCategory.SYSTEM_OR_LOCK,
        labelZh = "听系统原生（白名单跳过）",
        shortLabel = "听系统",
        descZh = "完全交还操作系统：系统开了自动旋转就自动转，系统锁了方向就按系统锁定的来，不干涉"
    ),
    SYSTEM_AUTO_ROTATE(
        category = AppRuleCategory.SYSTEM_OR_LOCK,
        labelZh = "强制听陀螺仪（自动旋转）",
        shortLabel = "听陀螺仪",
        descZh = "忽略人脸与系统锁定，进入时自动开启系统陀螺仪旋转；退出该应用自动还原"
    ),
    LOCK_CURRENT(
        category = AppRuleCategory.SYSTEM_OR_LOCK,
        labelZh = "纯锁定当前方向",
        shortLabel = "纯锁定",
        descZh = "人脸与陀螺仪都不听，保持进入该应用前原本的屏幕方向不动"
    ),
    FORCE_PORTRAIT(
        category = AppRuleCategory.FIXED_DIRECTION,
        labelZh = "固定竖屏（正立 0°）",
        shortLabel = "固定 0°",
        descZh = "打开即锁定 0° 正立方向（无论怎么拿手机、是否开启人脸识别）"
    ),
    FORCE_LANDSCAPE_LEFT(
        category = AppRuleCategory.FIXED_DIRECTION,
        labelZh = "固定左横屏（90°）",
        shortLabel = "固定左横",
        descZh = "打开即锁定 90° 左横屏（适合横屏游戏/视频，开闭总开关均生效）"
    ),
    FORCE_REVERSE_PORTRAIT(
        category = AppRuleCategory.FIXED_DIRECTION,
        labelZh = "固定倒置（倒立 180°）",
        shortLabel = "固定 180°",
        descZh = "打开即锁定 180° 倒立方向（宽屏折叠内屏对应反向横屏）"
    ),
    FORCE_LANDSCAPE_RIGHT(
        category = AppRuleCategory.FIXED_DIRECTION,
        labelZh = "固定右横屏（270°）",
        shortLabel = "固定右横",
        descZh = "打开即锁定 270° 右横屏（开闭总开关均生效）"
    );

    fun isFixedDirection(): Boolean = category == AppRuleCategory.FIXED_DIRECTION

    companion object {
        fun fromNameOrDefault(raw: String?): AppRotationRule =
            entries.firstOrNull { it.name == raw } ?: DEFAULT
    }
}

/**
 * Hardware form factor classified purely from Android OS hardware signals (zero extra permissions):
 * - [SLAB_PHONE]: standard bar smartphone (hides all inner/outer foldable menus cleanly).
 * - [FOLDABLE]: device with hardware hinge sensor/feature or observed fold transition.
 * - [TABLET]: non-foldable large-screen tablet (>=600dp without hinge hardware).
 */
enum class DeviceFormFactor(val labelZh: String) {
    SLAB_PHONE("直板手机"),
    FOLDABLE("折叠屏设备"),
    TABLET("大屏平板")
}

/**
 * Scheme A per-app foldable screen scope: lets foldable users keep a single clean rule per app
 * while optionally restricting it to outer cover screen only or unfolded inner screen only.
 * Completely hidden on non-foldable slab phones and tablets (defaults to [BOTH]).
 */
enum class RuleScreenScope(
    val labelZh: String,
    val shortPrefixZh: String,
    val descZh: String
) {
    BOTH(
        labelZh = "内外屏通用",
        shortPrefixZh = "",
        descZh = "折叠外屏与展开内屏均按此规则生效（宽屏内屏自动映射语义横/竖屏）"
    ),
    OUTER_ONLY(
        labelZh = "仅外屏生效",
        shortPrefixZh = "外屏·",
        descZh = "仅折叠外屏按此规则生效，展开内屏自动回退智能旋转"
    ),
    INNER_ONLY(
        labelZh = "仅内屏生效",
        shortPrefixZh = "内屏·",
        descZh = "仅展开内屏按此规则生效，折叠外屏自动回退智能旋转"
    );

    fun matches(foldProfile: DisplayFoldProfile): Boolean = when (this) {
        BOTH -> true
        OUTER_ONLY -> foldProfile == DisplayFoldProfile.OUTER_OR_SLAB
        INNER_ONLY -> foldProfile == DisplayFoldProfile.INNER_UNFOLDED
    }

    companion object {
        fun fromNameOrBoth(raw: String?): RuleScreenScope =
            entries.firstOrNull { it.name == raw } ?: BOTH
    }
}

data class AppSettings(
    val outerRotationEngine: OuterRotationEngine = OuterRotationEngine.SYSTEM_COHERENT,
    val outerLauncherPolicy: OuterLauncherRecentsPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
    val innerLauncherPolicy: InnerLauncherPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
    val rotationMode: RotationMode = if (outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY) {
        RotationMode.OVERLAY_FORCE
    } else {
        RotationMode.SYSTEM_SETTINGS
    },
    val sensitivityProfile: SensitivityProfile = SensitivityProfile.BALANCED,
    val cameraBusyPolicy: CameraBusyPolicy = CameraBusyPolicy.YIELD_TO_SYSTEM,
    val fallbackPolicy: FallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM,
    val launcherRotationPolicy: LauncherRotationPolicy = LauncherRotationPolicy.RESPECT_SYSTEM_AUTO,
    val perAppRules: Map<String, AppRotationRule> = emptyMap(),
    val perAppRuleScopes: Map<String, RuleScreenScope> = emptyMap(),
    val gravityAlignedPassThroughEnabled: Boolean = true,
    val allowReversePortrait: Boolean = false,
    val recheckOnUnlock: Boolean = true,
    val lowLightBoostEnabled: Boolean = true,
    val postSettleRecheckEnabled: Boolean = true,
    val statusNotificationEnabled: Boolean = false,
    val excludeFromRecentsEnabled: Boolean = false,
    val preferredOuterCameraId: String = "",
    val preferredInnerCameraId: String = "",
    val debounceMs: Long = sensitivityProfile.stillnessWindowMs,
    val cooldownMs: Long = sensitivityProfile.cooldownMs,
    val settleConfirmDelayMs: Long = sensitivityProfile.settleConfirmDelayMs,
    val settleRetryDelayMs: Long = sensitivityProfile.settleRetryDelayMs,
    val settleSecondRetryDelayMs: Long = sensitivityProfile.settleSecondRetryDelayMs,
    val postureShiftTriggerDeg: Float = sensitivityProfile.postureShiftTriggerDeg,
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
    SERVICE_STARTED("服务启动校准"),
    GRAVITY_CHANGE("重力姿态变化"),
    POSTURE_SETTLED("姿态停稳触发"),
    POST_SETTLE_CONFIRM("稳态二次复核"),
    POST_SETTLE_RETRY("稳态自动补检"),
    FOLD_STATE_CHANGED("折叠/展开形态切换"),
    CAMERA_RELEASED_RECHECK("前摄释放复核"),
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
        val anatomy: AnatomyLandmarks? = null,
        val usedPartialFaceExpansion: Boolean = false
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
    val usedPartialFaceExpansion: Boolean = false,
    val outcome: ProbeOutcome,
    val decisionSummary: String,
    val cameraId: String = "",
    val displayProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB,
    val yieldedToSystem: Boolean = false,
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
            usedPartialFaceExpansion == other.usedPartialFaceExpansion &&
            outcome == other.outcome &&
            decisionSummary == other.decisionSummary &&
            cameraId == other.cameraId &&
            displayProfile == other.displayProfile &&
            yieldedToSystem == other.yieldedToSystem &&
            orientationScores == other.orientationScores &&
            debugWidth == other.debugWidth &&
            debugHeight == other.debugHeight
    }

    override fun hashCode(): Int = timestampMs.hashCode() * 31 + decisionSummary.hashCode()
}
