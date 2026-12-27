// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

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

/**
 * Post-settle confirmation strategy controlling when a second confirmation capture is scheduled
 * after a valid first face match.
 */
enum class ConfirmMode {
    /** Never schedule a second confirmation probe. */
    NONE,

    /** Only confirm extreme borderline roll angles (|roll| >= 18°) or disallowed orientations. */
    BORDERLINE_ONLY,

    /** Confirm only high-risk postures (bed/overhead, face-gravity conflict, |roll| >= 15°, or disallowed). */
    HIGH_RISK_ONLY,

    /** Confirm all major posture transitions (delta >= 45°, pitch >= 20°) plus high-risk postures. */
    FULL
}

enum class SensitivityProfile(
    val level: Int,
    val labelZh: String,
    val shortLabel: String,
    val descZh: String,
    val stillnessWindowMs: Long,
    val cooldownMs: Long,
    val postureShiftTriggerDeg: Float,
    val peakExcursionTriggerDeg: Float,
    val flatYawTriggerDeg: Float,
    val portraitSameBucketMaxDeg: Float,
    val bounceIgnoreMaxPeakDeg: Float,
    val filterPureUprightPitch: Boolean,
    val movingSpeedThresholdDegPerSec: Float,
    val quietDriftThresholdDeg: Float,
    val maxMotionHoldMs: Long,
    val settleConfirmDelayMs: Long,
    val settleRetryDelayMs: Long,
    val settleSecondRetryDelayMs: Long,
    val confirmMode: ConfirmMode,
    val maxAmbiguousRetries: Int,
    val maxNoFaceRetries: Int,
    val darkBackoffMs: Long,
    val skipSameGravityUprightProbes: Boolean = false,
    val deferUnlockWhileMoving: Boolean = true,
    val unlockSettleCheckMs: Long = 200L,
    val lowPowerSensorCadence: Boolean = false,
    val allowL1SensorSleep: Boolean = true,
    val l1EnterStillMs: Long = 3_000L,
    val l2WakeHoldMs: Long = 3_500L,
    val l1FifoMaxLatencyUs: Int = 160_000,
    val l1WakeTiltCosThreshold: Float = 0.9990482f, // cos(2.5°)
    val l1WakeLinearImpulseMps2: Float = 1.15f,
    val preserveConflictGyro: Boolean = true,
    val screenOffModelKeepAliveMs: Long = 15_000L,
    val screenOffRapidCycleKeepAliveMs: Long = 45_000L,
    val interactiveWatchdogIntervalMs: Long = 25_000L,
    val uprightRescueHoldMs: Long = 1_100L,
    val clearSameOrientConfirmSkipMaxRollDeg: Float = 12f,
    val clearSameOrientConfirmSkipMinMargin: Float = 0.40f,
    val allowDarkBurstOnConfirm: Boolean = false,
    val preferPerformanceInferThread: Boolean = false,
    val disableOppositeShortCircuit: Boolean = false,
    val yuNetFullFrameMaxLongEdge: Int = 256,
    val darkRescueBudgetMs: Long = 850L,
    val darkRescueBurstTargetFrames: Int = 4,
    val nudgeMinPeakSpeedDegPerSec: Float = 65f,
    val nudgeMinAngleDeg: Float = 10f,
    val nudgeMaxAngleDeg: Float = 50f,
    val nudgeMinAxisPurity: Float = 0.74f,
    val nudgeMaxOffAxisDeg: Float = 11f,
    val nudgeMaxRollZDeg: Float = 9.5f,
    val nudgeMaxImpulseMs: Long = 450L,
    val nudgeCooldownMs: Long = 900L
) {
    POWER_SAVER(
        level = 1,
        labelZh = "1档 · 极致能效",
        shortLabel = "能效",
        descZh = "2秒入眠断陀螺 + 240ms 批处理抗微震，侧躺静置同休眠，保留3帧暗光融合并省尽低收益唤醒",
        stillnessWindowMs = 240L,
        cooldownMs = 950L,
        postureShiftTriggerDeg = 26f,
        peakExcursionTriggerDeg = 34f,
        flatYawTriggerDeg = 50f,
        portraitSameBucketMaxDeg = 65f,
        bounceIgnoreMaxPeakDeg = 75f,
        filterPureUprightPitch = false,
        movingSpeedThresholdDegPerSec = 28f,
        quietDriftThresholdDeg = 8.0f,
        maxMotionHoldMs = 1400L,
        settleConfirmDelayMs = 1900L,
        settleRetryDelayMs = 1500L,
        settleSecondRetryDelayMs = 2200L,
        confirmMode = ConfirmMode.BORDERLINE_ONLY,
        maxAmbiguousRetries = 1,
        maxNoFaceRetries = 0,
        darkBackoffMs = 30_000L,
        skipSameGravityUprightProbes = true,
        deferUnlockWhileMoving = true,
        unlockSettleCheckMs = 280L,
        lowPowerSensorCadence = true,
        allowL1SensorSleep = true,
        l1EnterStillMs = 2_000L,
        l2WakeHoldMs = 2_500L,
        l1FifoMaxLatencyUs = 240_000,
        l1WakeTiltCosThreshold = 0.9975641f, // cos(4.0°)
        l1WakeLinearImpulseMps2 = 1.55f,
        preserveConflictGyro = false,
        screenOffModelKeepAliveMs = 10_000L,
        screenOffRapidCycleKeepAliveMs = 20_000L,
        interactiveWatchdogIntervalMs = 45_000L,
        uprightRescueHoldMs = 1_400L,
        clearSameOrientConfirmSkipMaxRollDeg = 0f,
        clearSameOrientConfirmSkipMinMargin = 1f,
        allowDarkBurstOnConfirm = false,
        preferPerformanceInferThread = false,
        disableOppositeShortCircuit = false,
        yuNetFullFrameMaxLongEdge = 256,
        darkRescueBudgetMs = 720L,
        darkRescueBurstTargetFrames = 3,
        nudgeMinPeakSpeedDegPerSec = 95f,
        nudgeMinAngleDeg = 14f,
        nudgeMaxAngleDeg = 48f,
        nudgeMinAxisPurity = 0.82f,
        nudgeMaxOffAxisDeg = 7.0f,
        nudgeMaxRollZDeg = 6.0f,
        nudgeMaxImpulseMs = 360L,
        nudgeCooldownMs = 1300L
    ),
    BALANCED(
        level = 2,
        labelZh = "2档 · 精准均衡",
        shortLabel = "均衡",
        descZh = "20Hz 同步响应 + 4帧暗光融合，2.5秒入眠且侧躺静置同断陀螺，最大限度减少日常误开前摄",
        stillnessWindowMs = 210L,
        cooldownMs = 700L,
        postureShiftTriggerDeg = 24f,
        peakExcursionTriggerDeg = 32f,
        flatYawTriggerDeg = 38f,
        portraitSameBucketMaxDeg = 60f,
        bounceIgnoreMaxPeakDeg = 68f,
        filterPureUprightPitch = false,
        movingSpeedThresholdDegPerSec = 27f,
        quietDriftThresholdDeg = 7.8f,
        maxMotionHoldMs = 1400L,
        settleConfirmDelayMs = 1800L,
        settleRetryDelayMs = 1400L,
        settleSecondRetryDelayMs = 2100L,
        confirmMode = ConfirmMode.HIGH_RISK_ONLY,
        maxAmbiguousRetries = 1,
        maxNoFaceRetries = 0,
        darkBackoffMs = 20_000L,
        skipSameGravityUprightProbes = true,
        deferUnlockWhileMoving = true,
        unlockSettleCheckMs = 240L,
        lowPowerSensorCadence = false,
        allowL1SensorSleep = true,
        l1EnterStillMs = 2_500L,
        l2WakeHoldMs = 3_000L,
        l1FifoMaxLatencyUs = 160_000,
        l1WakeTiltCosThreshold = 0.9984408f, // cos(3.2°)
        l1WakeLinearImpulseMps2 = 1.35f,
        preserveConflictGyro = false,
        screenOffModelKeepAliveMs = 15_000L,
        screenOffRapidCycleKeepAliveMs = 35_000L,
        interactiveWatchdogIntervalMs = 30_000L,
        uprightRescueHoldMs = 1_200L,
        clearSameOrientConfirmSkipMaxRollDeg = 12f,
        clearSameOrientConfirmSkipMinMargin = 0.40f,
        allowDarkBurstOnConfirm = false,
        preferPerformanceInferThread = false,
        disableOppositeShortCircuit = false,
        yuNetFullFrameMaxLongEdge = 256,
        darkRescueBudgetMs = 850L,
        darkRescueBurstTargetFrames = 4,
        nudgeMinPeakSpeedDegPerSec = 80f,
        nudgeMinAngleDeg = 12f,
        nudgeMaxAngleDeg = 48f,
        nudgeMinAxisPurity = 0.78f,
        nudgeMaxOffAxisDeg = 9.0f,
        nudgeMaxRollZDeg = 7.5f,
        nudgeMaxImpulseMs = 400L,
        nudgeCooldownMs = 1050L
    ),
    RESPONSIVE(
        level = 3,
        labelZh = "3档 · 智感默认",
        shortLabel = "智感",
        descZh = "全场景流畅跟手（含侧躺短手势保活），3秒智能断陀螺并消除虚晃、纯调仰角与同向冗余复拍（推荐）",
        stillnessWindowMs = 190L,
        cooldownMs = 600L,
        postureShiftTriggerDeg = 20f,
        peakExcursionTriggerDeg = 28f,
        flatYawTriggerDeg = 30f,
        portraitSameBucketMaxDeg = 55f,
        bounceIgnoreMaxPeakDeg = 58f,
        filterPureUprightPitch = true,
        movingSpeedThresholdDegPerSec = 30f,
        quietDriftThresholdDeg = 8.2f,
        maxMotionHoldMs = 1150L,
        settleConfirmDelayMs = 1650L,
        settleRetryDelayMs = 1250L,
        settleSecondRetryDelayMs = 1950L,
        confirmMode = ConfirmMode.HIGH_RISK_ONLY,
        maxAmbiguousRetries = 2,
        maxNoFaceRetries = 1,
        darkBackoffMs = 15_000L,
        skipSameGravityUprightProbes = false,
        deferUnlockWhileMoving = true,
        unlockSettleCheckMs = 200L,
        lowPowerSensorCadence = false,
        allowL1SensorSleep = true,
        l1EnterStillMs = 3_000L,
        l2WakeHoldMs = 3_500L,
        l1FifoMaxLatencyUs = 160_000,
        l1WakeTiltCosThreshold = 0.9990482f, // cos(2.5°)
        l1WakeLinearImpulseMps2 = 1.15f,
        preserveConflictGyro = true,
        screenOffModelKeepAliveMs = 15_000L,
        screenOffRapidCycleKeepAliveMs = 45_000L,
        interactiveWatchdogIntervalMs = 25_000L,
        uprightRescueHoldMs = 1_100L,
        clearSameOrientConfirmSkipMaxRollDeg = 12f,
        clearSameOrientConfirmSkipMinMargin = 0.40f,
        allowDarkBurstOnConfirm = false,
        preferPerformanceInferThread = false,
        disableOppositeShortCircuit = false,
        yuNetFullFrameMaxLongEdge = 256,
        darkRescueBudgetMs = 850L,
        darkRescueBurstTargetFrames = 4,
        nudgeMinPeakSpeedDegPerSec = 65f,
        nudgeMinAngleDeg = 10f,
        nudgeMaxAngleDeg = 50f,
        nudgeMinAxisPurity = 0.74f,
        nudgeMaxOffAxisDeg = 11.0f,
        nudgeMaxRollZDeg = 9.5f,
        nudgeMaxImpulseMs = 450L,
        nudgeCooldownMs = 850L
    ),
    ULTRA_RESPONSIVE(
        level = 4,
        labelZh = "4档 · 极致跟手",
        shortLabel = "极致",
        descZh = "零批处理极敏休眠 + 息屏45秒模型热保持 + 950ms 暗光预算，可旋转页极致敏锐且保留无损降噪",
        stillnessWindowMs = 160L,
        cooldownMs = 450L,
        postureShiftTriggerDeg = 18f,
        peakExcursionTriggerDeg = 24f,
        flatYawTriggerDeg = 24f,
        portraitSameBucketMaxDeg = 50f,
        bounceIgnoreMaxPeakDeg = 0f,
        filterPureUprightPitch = false,
        movingSpeedThresholdDegPerSec = 34f,
        quietDriftThresholdDeg = 9.0f,
        maxMotionHoldMs = 950L,
        settleConfirmDelayMs = 1500L,
        settleRetryDelayMs = 1100L,
        settleSecondRetryDelayMs = 1750L,
        confirmMode = ConfirmMode.HIGH_RISK_ONLY,
        maxAmbiguousRetries = 2,
        maxNoFaceRetries = 1,
        darkBackoffMs = 10_000L,
        skipSameGravityUprightProbes = false,
        deferUnlockWhileMoving = true,
        unlockSettleCheckMs = 160L,
        lowPowerSensorCadence = false,
        allowL1SensorSleep = true,
        l1EnterStillMs = 5_000L,
        l2WakeHoldMs = 5_000L,
        l1FifoMaxLatencyUs = 0,
        l1WakeTiltCosThreshold = 0.9993908f, // cos(2.0°)
        l1WakeLinearImpulseMps2 = 0.95f,
        preserveConflictGyro = true,
        screenOffModelKeepAliveMs = 45_000L,
        screenOffRapidCycleKeepAliveMs = 90_000L,
        interactiveWatchdogIntervalMs = 15_000L,
        uprightRescueHoldMs = 900L,
        clearSameOrientConfirmSkipMaxRollDeg = 10f,
        clearSameOrientConfirmSkipMinMargin = 0.45f,
        allowDarkBurstOnConfirm = false,
        preferPerformanceInferThread = false,
        disableOppositeShortCircuit = false,
        yuNetFullFrameMaxLongEdge = 256,
        darkRescueBudgetMs = 950L,
        darkRescueBurstTargetFrames = 4,
        nudgeMinPeakSpeedDegPerSec = 56f,
        nudgeMinAngleDeg = 9f,
        nudgeMaxAngleDeg = 52f,
        nudgeMinAxisPurity = 0.70f,
        nudgeMaxOffAxisDeg = 13.0f,
        nudgeMaxRollZDeg = 11.0f,
        nudgeMaxImpulseMs = 480L,
        nudgeCooldownMs = 720L
    ),
    EXTREME(
        level = 5,
        labelZh = "5档 · 满血全开",
        shortLabel = "满血",
        descZh = "常驻 20Hz 6DoF、前台优先级全4向三模型 + 原生320px + 5帧暗光融合，关闭降噪退避满负荷响应",
        stillnessWindowMs = 140L,
        cooldownMs = 380L,
        postureShiftTriggerDeg = 16f,
        peakExcursionTriggerDeg = 22f,
        flatYawTriggerDeg = 18f,
        portraitSameBucketMaxDeg = 0f,
        bounceIgnoreMaxPeakDeg = 0f,
        filterPureUprightPitch = false,
        movingSpeedThresholdDegPerSec = 36f,
        quietDriftThresholdDeg = 10.0f,
        maxMotionHoldMs = 850L,
        settleConfirmDelayMs = 1400L,
        settleRetryDelayMs = 1000L,
        settleSecondRetryDelayMs = 1600L,
        confirmMode = ConfirmMode.FULL,
        maxAmbiguousRetries = 2,
        maxNoFaceRetries = 2,
        darkBackoffMs = 0L,
        skipSameGravityUprightProbes = false,
        deferUnlockWhileMoving = false,
        unlockSettleCheckMs = 0L,
        lowPowerSensorCadence = false,
        allowL1SensorSleep = false,
        l1EnterStillMs = Long.MAX_VALUE,
        l2WakeHoldMs = 0L,
        l1FifoMaxLatencyUs = 0,
        l1WakeTiltCosThreshold = 0.9993908f, // cos(2.0°)
        l1WakeLinearImpulseMps2 = 0.95f,
        preserveConflictGyro = true,
        screenOffModelKeepAliveMs = 120_000L,
        screenOffRapidCycleKeepAliveMs = 180_000L,
        interactiveWatchdogIntervalMs = 10_000L,
        uprightRescueHoldMs = 750L,
        clearSameOrientConfirmSkipMaxRollDeg = 0f,
        clearSameOrientConfirmSkipMinMargin = 1f,
        allowDarkBurstOnConfirm = true,
        preferPerformanceInferThread = true,
        disableOppositeShortCircuit = true,
        yuNetFullFrameMaxLongEdge = 320,
        darkRescueBudgetMs = 1_200L,
        darkRescueBurstTargetFrames = 5,
        nudgeMinPeakSpeedDegPerSec = 48f,
        nudgeMinAngleDeg = 8f,
        nudgeMaxAngleDeg = 52f,
        nudgeMinAxisPurity = 0.66f,
        nudgeMaxOffAxisDeg = 15.0f,
        nudgeMaxRollZDeg = 12.5f,
        nudgeMaxImpulseMs = 500L,
        nudgeCooldownMs = 650L
    );

    val allowConfirmRecheck: Boolean
        get() = confirmMode != ConfirmMode.NONE

    companion object {
        fun fromLevel(level: Int): SensitivityProfile =
            entries.firstOrNull { it.level == level } ?: RESPONSIVE
    }
}

/** SettingsRepository maps legacy preferences onto these three coherent modes. */
enum class DarkEnhancementMode(
    val labelZh: String,
    val descZh: String,
    val lowLightBoostEnabled: Boolean,
    val darkRescueEnabled: Boolean
) {
    DEEP_RESCUE(
        labelZh = "深度兜底（推荐）",
        descZh = "暗光与逆光自动增亮，即将回退时介入单帧降噪拉伸与多帧长曝光融合（常规光线零开销）",
        lowLightBoostEnabled = true,
        darkRescueEnabled = true
    ),
    LIGHT_BOOST_ONLY(
        labelZh = "仅轻量提亮（旧版模式）",
        descZh = "仅对单帧做轻量暗光增亮，不介入深度降噪与多帧补拍，沿用旧版低光降级逻辑",
        lowLightBoostEnabled = true,
        darkRescueEnabled = false
    ),
    OFF(
        labelZh = "关闭",
        descZh = "不做暗光增强，弱光未识别时直接按回退策略处理",
        lowLightBoostEnabled = false,
        darkRescueEnabled = false
    )
}

enum class CameraBusyPolicy(val labelZh: String, val descZh: String) {
    YIELD_TO_SYSTEM(
        labelZh = "交还系统（推荐）",
        descZh = "自拍、刷脸或通话时暂让，释放后自动接回"
    ),
    KEEP_LAST_ORIENTATION(
        labelZh = "保持当前方向",
        descZh = "前摄被占用期间锁定上次方向不动"
    )
}

enum class FallbackPolicy(val labelZh: String, val descZh: String) {
    YIELD_TO_SYSTEM(
        labelZh = "交还系统（推荐）",
        descZh = "暗光或无人脸时不干涉，依据系统自身设置"
    ),
    KEEP_CURRENT(
        labelZh = "保持当前方向",
        descZh = "识别失败时继续锁定当前方向"
    ),
    FALLBACK_TO_GRAVITY(
        labelZh = "跟随重力旋转",
        descZh = "识别失败时按重力传感器方向旋转"
    )
}

enum class PowerSaveModePolicy(
    val labelZh: String,
    val shortLabel: String,
    val descZh: String
) {
    SWITCH_TO_ECO(
        labelZh = "切到能效档（推荐）",
        shortLabel = "切到能效档",
        descZh = "系统省电模式开启时临时切至 1档 · 极致能效，退出后自动恢复原档位"
    ),
    PAUSE_GLOBAL(
        labelZh = "暂停全局智能旋转",
        shortLabel = "暂停全局识别",
        descZh = "系统省电模式开启时暂停全局识别，退出后自动恢复；应用自定义规则不受影响"
    ),
    KEEP_UNCHANGED(
        labelZh = "维持原样",
        shortLabel = "维持原样",
        descZh = "不随系统省电模式自动调整"
    )
}

enum class OuterRotationEngine(val labelZh: String, val descZh: String) {
    SYSTEM_COHERENT(
        labelZh = "系统原生通道（推荐）",
        descZh = "无悬浮窗，桌面与多任务动画连贯不重叠"
    ),
    OVERLAY_APP_ONLY(
        labelZh = "应用内悬浮窗强锁（进阶）",
        descZh = "可覆盖应用的方向限制，进桌面与多任务自动撤除"
    );

    fun hasRotationPermission(
        isLargeScreen: Boolean,
        writeSettingsGranted: Boolean,
        overlayGranted: Boolean
    ): Boolean = if (isLargeScreen || this == SYSTEM_COHERENT) writeSettingsGranted else overlayGranted
}

enum class OuterLauncherRecentsPolicy(val labelZh: String, val descZh: String) {
    COHERENT_NATIVE(
        labelZh = "桌面禁横屏 · 多任务跟前应用（推荐）",
        descZh = "横屏切多任务不撕裂，回桌面原生竖屏"
    ),
    LOCK_DESKTOP_ONLY(
        labelZh = "仅桌面锁 0° · 多任务跟前应用",
        descZh = "适合系统自带横屏桌面的机型"
    ),
    LOCK_DESKTOP_AND_RECENTS(
        labelZh = "桌面与多任务均锁 0°",
        descZh = "后台卡片一律强制竖屏显示"
    ),
    NO_PROTECTION(
        labelZh = "不干涉",
        descZh = "桌面与多任务同样跟随识别结果"
    )
}

enum class InnerLauncherPolicy(val labelZh: String, val descZh: String) {
    ALLOW_ROTATE(
        labelZh = "允许桌面与多任务自由旋转（推荐）",
        descZh = "展开大屏原生支持四向桌面与多任务"
    ),
    LOCK_NATURAL(
        labelZh = "桌面与多任务锁回 0°",
        descZh = "仅应用内旋转，回桌面自动回正"
    )
}

enum class AppRuleCategory(val titleZh: String) {
    FOLLOW("动态方向"),
    SYSTEM_OR_LOCK("旧版规则"),
    FIXED_DIRECTION("固定方向")
}

/** DEFAULT inherits the global switch. FOLLOW_ROTATEYES opts this app and screen into face rotation. */
enum class AppRotationRule(
    val category: AppRuleCategory,
    val labelZh: String,
    val shortLabel: String,
    val descZh: String
) {
    DEFAULT(
        category = AppRuleCategory.FOLLOW,
        labelZh = "跟随总开关",
        shortLabel = "默认",
        descZh = "此屏幕沿用总开关设置"
    ),
    FOLLOW_ROTATEYES(
        category = AppRuleCategory.FOLLOW,
        labelZh = "依据 Rotateyes",
        shortLabel = "依据 Rotateyes",
        descZh = "依据 Rotateyes 人脸识别结果强行旋转，覆盖应用自身限制（总开关关闭也可生效）"
    ),
    SYSTEM_NATIVE(
        category = AppRuleCategory.FOLLOW,
        labelZh = "依据系统控制中心",
        shortLabel = "依据系统控制中心",
        descZh = "依据系统控制中心当前自动旋转或锁定状态强行执行，覆盖应用自身限制"
    ),
    SYSTEM_AUTO_ROTATE(
        category = AppRuleCategory.FOLLOW,
        labelZh = "依据重力传感器",
        shortLabel = "依据重力传感器",
        descZh = "无视控制中心锁定，依据重力传感器四向强行旋转，覆盖应用自身限制"
    ),
    // Retain existing saved locks without exposing this as a new dynamic option.
    LOCK_CURRENT(
        category = AppRuleCategory.SYSTEM_OR_LOCK,
        labelZh = "关闭自动旋转",
        shortLabel = "关闭自动旋转",
        descZh = "使用此应用时锁定当前方向"
    ),
    FORCE_PORTRAIT(
        category = AppRuleCategory.FIXED_DIRECTION,
        labelZh = "固定竖屏",
        shortLabel = "固定竖屏",
        descZh = "使用此应用时强行保持竖屏"
    ),
    FORCE_LANDSCAPE_LEFT(
        category = AppRuleCategory.FIXED_DIRECTION,
        labelZh = "固定左横屏",
        shortLabel = "固定左横屏",
        descZh = "使用此应用时强行保持左横屏"
    ),
    FORCE_REVERSE_PORTRAIT(
        category = AppRuleCategory.FIXED_DIRECTION,
        labelZh = "固定倒置竖屏",
        shortLabel = "固定倒置竖屏",
        descZh = "使用此应用时强行保持倒置竖屏"
    ),
    FORCE_LANDSCAPE_RIGHT(
        category = AppRuleCategory.FIXED_DIRECTION,
        labelZh = "固定右横屏",
        shortLabel = "固定右横屏",
        descZh = "使用此应用时强行保持右横屏"
    );

    fun isFixedDirection(): Boolean = category == AppRuleCategory.FIXED_DIRECTION

    companion object {
        fun fromNameOrDefault(raw: String?): AppRotationRule =
            entries.firstOrNull { it.name == raw } ?: DEFAULT
    }
}

/** A single rule applies to both displays unless the inner display is configured separately. */
data class AppScreenRules(
    val outer: AppRotationRule = AppRotationRule.DEFAULT,
    val inner: AppRotationRule = outer
) {
    val configured: Boolean
        get() = outer != AppRotationRule.DEFAULT || inner != AppRotationRule.DEFAULT

    fun ruleFor(profile: DisplayFoldProfile): AppRotationRule = when (profile) {
        DisplayFoldProfile.OUTER_OR_SLAB -> outer
        DisplayFoldProfile.INNER_UNFOLDED -> inner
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
    FOLDABLE("折叠屏"),
    TABLET("平板")
}

/** Legacy v41 storage scope. Runtime screen selection uses [AppScreenRules.ruleFor]. */
enum class RuleScreenScope {
    BOTH,
    OUTER_ONLY,
    INNER_ONLY;

    fun matches(foldProfile: DisplayFoldProfile): Boolean = when (this) {
        BOTH -> true
        OUTER_ONLY -> foldProfile == DisplayFoldProfile.OUTER_OR_SLAB
        INNER_ONLY -> foldProfile == DisplayFoldProfile.INNER_UNFOLDED
    }
}

enum class AppLanguage {
    SYSTEM,
    ZH_CN,
    EN
}

enum class ResolvedLanguage {
    ZH,
    EN
}

data class AppSettings(
    val outerRotationEngine: OuterRotationEngine = OuterRotationEngine.SYSTEM_COHERENT,
    val outerLauncherPolicy: OuterLauncherRecentsPolicy = OuterLauncherRecentsPolicy.COHERENT_NATIVE,
    val innerLauncherPolicy: InnerLauncherPolicy = InnerLauncherPolicy.ALLOW_ROTATE,
    val sensitivityProfile: SensitivityProfile = SensitivityProfile.RESPONSIVE,
    val powerSaveModePolicy: PowerSaveModePolicy = PowerSaveModePolicy.SWITCH_TO_ECO,
    val cameraBusyPolicy: CameraBusyPolicy = CameraBusyPolicy.YIELD_TO_SYSTEM,
    val fallbackPolicy: FallbackPolicy = FallbackPolicy.YIELD_TO_SYSTEM,
    val perAppRules: Map<String, AppScreenRules> = emptyMap(),
    val gravityAlignedPassThroughEnabled: Boolean = true,
    val allowReversePortrait: Boolean = false,
    val recheckOnUnlock: Boolean = true,
    val lowLightBoostEnabled: Boolean = true,
    val darkRescueEnabled: Boolean = true,
    val postSettleRecheckEnabled: Boolean = true,
    val pitchNudgeEnabled: Boolean = true,
    val statusNotificationEnabled: Boolean = false,
    val excludeFromRecentsEnabled: Boolean = false,
    val serviceDesiredEnabled: Boolean = false,
    val preferredOuterCameraId: String = "",
    val preferredInnerCameraId: String = "",
    val appLanguage: AppLanguage = AppLanguage.SYSTEM,
    val debounceMs: Long = sensitivityProfile.stillnessWindowMs,
    val cooldownMs: Long = sensitivityProfile.cooldownMs,
    val settleConfirmDelayMs: Long = sensitivityProfile.settleConfirmDelayMs,
    val settleRetryDelayMs: Long = sensitivityProfile.settleRetryDelayMs,
    val settleSecondRetryDelayMs: Long = sensitivityProfile.settleSecondRetryDelayMs,
    val postureShiftTriggerDeg: Float = sensitivityProfile.postureShiftTriggerDeg,
    val gravitySwitchThresholdDeg: Float = 55f,
    val rollConfirmMaxDeg: Float = 35f,
    val rollDeadzoneMaxDeg: Float = 55f
) {
    // Compute once per settings snapshot. Camera use still requires a matching foreground rule.
    val hasFaceRules: Boolean = perAppRules.values.any {
        it.outer == AppRotationRule.FOLLOW_ROTATEYES || it.inner == AppRotationRule.FOLLOW_ROTATEYES
    }

    val darkEnhancementMode: DarkEnhancementMode
        get() = when {
            darkRescueEnabled -> DarkEnhancementMode.DEEP_RESCUE
            lowLightBoostEnabled -> DarkEnhancementMode.LIGHT_BOOST_ONLY
            else -> DarkEnhancementMode.OFF
        }

    /**
     * Derives a non-destructive runtime copy with updated effective global enablement and
     * sensitivity profile, recomputing every profile-derived timing and threshold field so
     * persisted user settings never need to be mutated or restored across reboots/kills.
     */
    fun withEffectiveRuntime(
        effectiveGlobalEnabled: Boolean,
        effectiveProfile: SensitivityProfile
    ): AppSettings {
        if (effectiveGlobalEnabled == serviceDesiredEnabled && effectiveProfile == sensitivityProfile) {
            return this
        }
        return copy(
            serviceDesiredEnabled = effectiveGlobalEnabled,
            sensitivityProfile = effectiveProfile,
            debounceMs = effectiveProfile.stillnessWindowMs,
            cooldownMs = effectiveProfile.cooldownMs,
            settleConfirmDelayMs = effectiveProfile.settleConfirmDelayMs,
            settleRetryDelayMs = effectiveProfile.settleRetryDelayMs,
            settleSecondRetryDelayMs = effectiveProfile.settleSecondRetryDelayMs,
            postureShiftTriggerDeg = effectiveProfile.postureShiftTriggerDeg
        )
    }
}

/**
 * Pure runtime derivation of system Battery Saver linkage on top of immutable persisted [AppSettings].
 * Per-app custom rules are intentionally preserved across all modes to avoid unexpected side effects.
 */
data class EffectivePowerSaveState(
    val effectiveSettings: AppSettings,
    val isSystemPowerSaveMode: Boolean,
    val isPausedByPowerSave: Boolean,
    val isDowngradedToEcoByPowerSave: Boolean
)

object PowerSavePolicyResolver {
    fun resolve(raw: AppSettings, isSystemPowerSaveMode: Boolean): EffectivePowerSaveState {
        if (!isSystemPowerSaveMode) {
            return EffectivePowerSaveState(
                effectiveSettings = raw,
                isSystemPowerSaveMode = false,
                isPausedByPowerSave = false,
                isDowngradedToEcoByPowerSave = false
            )
        }
        return when (raw.powerSaveModePolicy) {
            PowerSaveModePolicy.KEEP_UNCHANGED -> EffectivePowerSaveState(
                effectiveSettings = raw,
                isSystemPowerSaveMode = true,
                isPausedByPowerSave = false,
                isDowngradedToEcoByPowerSave = false
            )
            PowerSaveModePolicy.SWITCH_TO_ECO -> {
                val downgraded = raw.sensitivityProfile != SensitivityProfile.POWER_SAVER
                EffectivePowerSaveState(
                    effectiveSettings = raw.withEffectiveRuntime(
                        effectiveGlobalEnabled = raw.serviceDesiredEnabled,
                        effectiveProfile = SensitivityProfile.POWER_SAVER
                    ),
                    isSystemPowerSaveMode = true,
                    isPausedByPowerSave = false,
                    isDowngradedToEcoByPowerSave = downgraded
                )
            }
            PowerSaveModePolicy.PAUSE_GLOBAL -> EffectivePowerSaveState(
                effectiveSettings = raw.withEffectiveRuntime(
                    effectiveGlobalEnabled = false,
                    effectiveProfile = raw.sensitivityProfile
                ),
                isSystemPowerSaveMode = true,
                isPausedByPowerSave = raw.serviceDesiredEnabled,
                isDowngradedToEcoByPowerSave = false
            )
        }
    }
}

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
    val leftMouth: Point2D,
    val rightEar: Point2D? = null,
    val leftEar: Point2D? = null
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
    PITCH_NUDGE("顶一下校准"),
    POST_SETTLE_CONFIRM("稳态二次复核"),
    POST_SETTLE_RETRY("稳态自动补检"),
    FOLD_STATE_CHANGED("折叠/展开形态切换"),
    CAMERA_RELEASED_RECHECK("前摄释放复核"),
    UNLOCK_RECHECK("亮屏解锁校准"),
    MANUAL_TILE("快捷磁贴触发"),
    MANUAL_NOTIFICATION("通知栏校准"),
    MANUAL_DEBUG("调试页抓取"),
    APP_RULE("应用规则校准")
}

enum class ServiceState(val labelZh: String) {
    STOPPED("未运行"),
    IDLE_MONITORING("监听中"),
    PAUSED_SCREEN_OFF("息屏休眠"),
    DEBOUNCING("等待停稳"),
    CAPTURING("抓拍中"),
    INFERRING("识别中"),
    COOLDOWN("冷却中"),
    RECHECKING("复核中"),
    DEGRADED("已暂停")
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
        val usedPartialFaceExpansion: Boolean = false,
        val usedDarkRescue: Boolean = false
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
    val usedDarkRescue: Boolean = false,
    val darkRescueFrames: Int = 0,
    val darkBurstAttempted: Boolean = false,
    val darkRescueExposureMs: Float? = null,
    val darkRescueIso: Int? = null,
    val outcome: ProbeOutcome,
    val decisionSummary: String,
    val cameraId: String = "",
    val displayProfile: DisplayFoldProfile = DisplayFoldProfile.OUTER_OR_SLAB,
    val isNaturalLandscape: Boolean = false,
    val yieldedToSystem: Boolean = false,
    val orientationScores: List<OrientationScoreCard> = emptyList(),
    val debugRgbaBytes: ByteArray? = null,
    val debugWidth: Int = 0,
    val debugHeight: Int = 0,
    // Request to decision, including parallel engine initialization and any fallback.
    val probeElapsedMs: Long? = null,
    val rawSensorOrientationDeg: Int = sensorOrientationDeg,
    val activePhysicalCameraId: String? = null,
    val halRotateAndCropMode: Int? = null,
    val captureWidth: Int = 0,
    val captureHeight: Int = 0,
    val debugOrientation: ScreenOrientation? = null,
    val debugCwRotateDeg: Int? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ProbeReport) return false
        return timestampMs == other.timestampMs &&
            triggerReason == other.triggerReason &&
            sensorOrientationDeg == other.sensorOrientationDeg &&
            rawSensorOrientationDeg == other.rawSensorOrientationDeg &&
            activePhysicalCameraId == other.activePhysicalCameraId &&
            halRotateAndCropMode == other.halRotateAndCropMode &&
            captureWidth == other.captureWidth &&
            captureHeight == other.captureHeight &&
            proposedGravityOrientation == other.proposedGravityOrientation &&
            previousOrientation == other.previousOrientation &&
            appliedOrientation == other.appliedOrientation &&
            probeElapsedMs == other.probeElapsedMs &&
            captureMs == other.captureMs &&
            inferMs == other.inferMs &&
            totalPasses == other.totalPasses &&
            meanLuma == other.meanLuma &&
            usedLowLightBoost == other.usedLowLightBoost &&
            usedPartialFaceExpansion == other.usedPartialFaceExpansion &&
            usedDarkRescue == other.usedDarkRescue &&
            darkRescueFrames == other.darkRescueFrames &&
            darkBurstAttempted == other.darkBurstAttempted &&
            darkRescueExposureMs == other.darkRescueExposureMs &&
            darkRescueIso == other.darkRescueIso &&
            outcome == other.outcome &&
            decisionSummary == other.decisionSummary &&
            cameraId == other.cameraId &&
            displayProfile == other.displayProfile &&
            isNaturalLandscape == other.isNaturalLandscape &&
            yieldedToSystem == other.yieldedToSystem &&
            orientationScores == other.orientationScores &&
            debugWidth == other.debugWidth &&
            debugHeight == other.debugHeight &&
            debugOrientation == other.debugOrientation &&
            debugCwRotateDeg == other.debugCwRotateDeg
    }

    override fun hashCode(): Int = timestampMs.hashCode() * 31 + decisionSummary.hashCode()
}
