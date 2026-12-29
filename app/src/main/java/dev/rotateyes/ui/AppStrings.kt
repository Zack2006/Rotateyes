// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import androidx.compose.runtime.Immutable
import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.model.AppLanguage
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.CameraBusyPolicy
import dev.rotateyes.core.model.ConfirmMode
import dev.rotateyes.core.model.DarkEnhancementMode
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.PowerSaveModePolicy
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ProbeReport
import dev.rotateyes.core.model.ResolvedLanguage
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.rotation.RuleStatus
import dev.rotateyes.rotation.RuleTrace
import dev.rotateyes.service.A11yPowerMode

@Immutable
interface UiStrings {
    val language: ResolvedLanguage
    // Navigation & TopBar
    val navControl: String
    val navRules: String
    val navDiagnostics: String
    val topBarControlTitle: String
    val topBarRulesTitle: String
    val topBarDebugTitle: String
    val topBarOfflinePill: String
    val topBarSettingsReadFailed: String
    val topBarDebugPrivacyNote: String
    val topBarAntiScreenshot: String
    // Hero Control Card
    val heroTitleRunning: String
    val heroTitlePowerSavePaused: String
    val heroTitlePendingRecovery: String
    val heroTitleOff: String
    val heroPillRunning: String
    val heroPillPowerSave: String
    val heroPillStandby: String
    val heroPillOff: String
    val heroEcoDowngradeTag: String
    val heroSubtitlePowerSavePaused: (String) -> String
    val heroSubtitleNeedRestart: String
    val heroSubtitleNeedPerm: String
    val heroSubtitleRulesRunning: String
    val heroSubtitleRulesNeedRestart: String
    val heroSubtitleRulesNotReady: String
    val heroSubtitlePerAppActive: String
    val heroMissingPermissions: (String) -> String
    val heroCalibrateNow: String
    val heroRestart: String
    val heroAddQsTile: String
    // Permissions
    val permSectionTitle: String
    val permChecking: String
    val permPendingPrefix: String
    val permReadyNoA11y: String
    val permAllReady: String
    val permCameraTitle: String
    val permCameraDesc: String
    val permWriteSettingsTitle: String
    val permWriteSettingsDesc: String
    val permOverlayTitle: String
    val permOverlayDesc: String
    val permA11yTitle: String
    val permA11yDisconnectedDesc: String
    val permA11yDesc: String
    val permRestrictedSettingsHint: String
    val permAppDetailsBtn: String
    val permBadgeRequired: String
    val permBadgeOuterRequired: String
    val permBadgeRulesRequired: String
    val permBadgeRecommended: String
    val permBadgeOptional: String
    val permGrantBtn: String
    val permReconnectBtn: String
    val permEnableBtn: String
    val permGoSettingsBtn: String
    val permGrantedA11y: String
    val permGapCamera: String
    val permGapWriteSettings: String
    val permGapOverlay: String
    val permGapA11y: String
    val permGapOuterOverlay: String
    val permGapRulesOverlay: String
    val permJoinSeparator: String
    // Response / 5-Tier Card
    val responseTitle: String
    val responsePowerSaveBanner: (String) -> String
    val nudgeTitle: String
    val nudgeSubtitle: String
    // Settings Groups
    val expandLabel: String
    val collapseLabel: String
    val expandedState: String
    val collapsedState: String
    val displayGroupFoldableTitle: String
    val displayGroupStandardTitle: String
    val innerScreenSection: String
    val desktopAndRecentsSection: String
    val outerEngineFoldableSection: String
    val outerEngineStandardSection: String
    val overlayWriteWarnLarge: String
    val overlayWriteWarnCompact: String
    val outerLauncherFoldableSection: String
    val outerLauncherStandardSection: String
    val videoPassThroughTitle: String
    val videoPassThroughSubtitle: String
    val cameraGroupTitle: String
    val cameraBusySection: String
    val darkFallbackSection: String
    val powerGroupTitle: String
    val powerSummaryMissingNotif: String
    val powerSummaryHidePlaceholderTap: String
    val powerSummaryHidePlaceholder: (String) -> String
    val powerSummaryHyperOsPopup: String
    val powerSummaryPaused: String
    val powerSummaryDowngraded: String
    val powerSummaryStatusNotifOn: (String) -> String
    val powerSummaryDefault: (String) -> String
    val powerSaveSectionActive: String
    val powerSaveSectionIdle: String
    val statusNotifTitle: String
    val statusNotifMissingPerm: String
    val statusNotifEnabledDesc: String
    val statusNotifSilentDesc: String
    val statusNotifDisabledDesc: String
    val hidePlaceholderTitle: String
    val hidePlaceholderPre13Body: String
    val hidePlaceholderPost13Body: String
    val hidePlaceholderChannelBtn: String
    val hidePlaceholderAppBtn: String
    val hideRecentsTitle: String
    val hideRecentsSubtitle: String
    val notifPermTitle: String
    val notifPermSubtitle: String
    val notifSystemSilentTitle: String
    val notifSystemTitle: String
    val notifSystemSilentDesc: String
    val notifSystemDesc: String
    val batteryOptTitle: String
    val batteryOptDesc: String
    val autoStartTitle: String
    val autoStartDesc: String
    val hyperOsPopupTitle: String
    val hyperOsPopupDescKnown: String
    val hyperOsPopupDescUnknown: String
    val moreGroupTitle: String
    val moreGroupSummaryTablet: String
    val moreGroupSummaryPhone: String
    val languageSectionTitle: String
    val languageSystemOption: String
    val recheckTitle: String
    val recheckDescNone: String
    val recheckDescBorderline: String
    val recheckDescHighRisk: String
    val recheckDescFull: String
    val darkEnhancementSection: String
    val unlockRecheckTitle: String
    val unlockRecheckSubtitle: String
    val reversePortraitFoldableTitle: String
    val reversePortraitStandardTitle: String
    val reversePortraitFoldableSubtitle: String
    val reversePortraitStandardSubtitle: String
    val cameraSelectFoldableTitle: String
    val cameraSelectStandardTitle: String
    val cameraSelectNoneFound: String
    val cameraSelectSummaryFoldable: (String, String) -> String
    val cameraSelectSummaryStandard: (String) -> String
    val cameraSelectInnerLabel: String
    val cameraSelectOuterLabel: String
    val cameraSelectMissingPin: (String) -> String
    val cameraAutoOption: String
    val cameraLensOption: (String) -> String
    // App Rules Screen
    val rulesSearchPlaceholder: String
    val rulesClearSearchA11y: String
    val rulesFilterAll: (Int) -> String
    val rulesFilterConfigured: (Int) -> String
    val rulesClearAllBtn: String
    val rulesPermA11yDisconnected: String
    val rulesPermA11yOff: String
    val rulesPermNoRotation: String
    val rulesPermNeedsOverlay: String
    val rulesPermNeedsGravity: String
    val rulesPermNeedsCamera: String
    val rulesBtnEnableA11y: String
    val rulesBtnRestrictedSettings: String
    val rulesBtnGrantOverlay: String
    val rulesBtnWriteSettings: String
    val rulesBtnGrantCamera: String
    val rulesLoadFailedRetry: String
    val rulesEmptyNoneConfigured: String
    val rulesEmptyNoMatches: String
    val rulesEmptyClearSearchBtn: String
    val rulesEmptyShowAllBtn: String
    val rulesRecentGoDiagSuffix: String
    val rulesClearDialogTitle: String
    val rulesClearDialogBody: (Int) -> String
    val rulesClearDialogConfirm: String
    val rulesClearedToast: String
    val rulesSavedToast: (String, String) -> String
    val rulesDeletedToast: (String) -> String
    val rulesNotLoadedToast: String
    val rulesOuterTab: String
    val rulesInnerTab: String
    val rulesDeleteAllConfirmHint: String
    val rulesDeleteSingleConfirmHint: String
    val rulesCompleteOuterHint: String
    val rulesCompleteInnerHint: String
    val rulesScreenRemoveHint: (String) -> String
    val rulesOuterShort: String
    val rulesInnerShort: String
    val rulesOverlayRequiredDialogHint: String
    val rulesWriteSettingsRecommendedBtn: String
    val rulesCancelBtn: String
    val rulesDeleteRuleBtn: String
    val rulesSaveBtn: String
    val rulesSavingBtn: String
    val rulesFixedPortrait: String
    val rulesFixedReversePortrait: String
    val rulesFixedLandscapeLeft: String
    val rulesFixedLandscapeRight: String
    val rulesUnlaunchableLabel: String
    val rulesRecentAppFallback: String
    // Debug Diagnostics Screen
    val debugGrantCameraFirst: String
    val debugProbing: String
    val debugCaptureNow: String
    val debugFreeze: String
    val debugUnfreeze: String
    val debugCopySummary: String
    val debugCopiedSummaryToast: String
    val debugFrozenBanner: (String) -> String
    val debugHudTitle: String
    val debugFrozenBadge: (String) -> String
    val debugRefreshBtn: String
    val debugReadOnlyTag: String
    val debugHudScreenGravity: String
    val debugHudTiltHeading: String
    val debugHudPitchPosture: String
    val debugHudSystem: (Boolean) -> String
    val debugHudControl: String
    val debugHudGuard: String
    val debugHudSensorTier: String
    val debugHudCameraOpens: String
    val debugHudA11yModels: String
    val debugFlatShort: String
    val debugFlatTable: String
    val debugTiltFormat: (String, String) -> String
    val debugPostureLying: String
    val debugPostureSideLying: String
    val debugPostureUpright: String
    val debugPostureMoving: String
    val debugPostureTilted: String
    val debugCtrlPassThrough: String
    val debugCtrlFaceGuard: String
    val debugCtrlStopped: String
    val debugCtrlSystem: String
    val debugGuardRescue: (String) -> String
    val debugGuardBackoff: (String) -> String
    val debugGuardArmed: String
    val debugGuardPowerSave: String
    val debugGuardStandby: String
    val debugSensorL1: (Int) -> String
    val debugSensorL2: (Int) -> String
    val debugSensorStopped: String
    val debugSensorSuspended: String
    val debugCamOpensFormat: (Int, Int) -> String
    val debugModelHot: String
    val debugModelReleased: String
    val debugNaturalLandscapeTag: String
    val debugNaturalPortraitTag: String
    val debugProbeTitle: String
    val debugProbeEmptyHint: String
    val debugProbeYieldedTag: String
    val debugProbePassesFormat: (Int) -> String
    val debugPreviewDestroyBtn: String
    val debugPreviewDestroyA11y: String
    val debugPreviewContentDesc: String
    val debugLegend: String
    val debugSpecView: String
    val debugSpecLens: String
    val debugSpecFrame: String
    val debugSpecEnhance: String
    val debugSpecResult: String
    val debugSpecRotateTag: (Int) -> String
    val debugSpecRawDegTag: (Int) -> String
    val debugSpecPhysicalTag: (String) -> String
    val debugDark4A: String
    val debugDark4B: (Int, String) -> String
    val debugDarkAborted: String
    val debugDarkLightBoost: String
    val debugDarkNormal: String
    val debugDarkNone: String
    val debugOutcomeMatched: (String, String, String) -> String
    val debugOutcomeDeadzone: (String, String) -> String
    val debugOutcomeConflict: (String, String) -> String
    val debugOutcomeDisallowed: (String, String) -> String
    val debugOutcomeNoFaceDark: String
    val debugOutcomeNoFace: String
    val debugOutcomeSkipped: String
    val debugOutcomeFailed: String
    val debugScoreboardTitle: String
    val debugScoreboardSubtitle: String
    val debugScoreColDir: String
    val debugScoreColFused: String
    val debugScoreWinnerA11y: String
    val debugChannelCardTitle: String
    val debugCurrentPanel: (String) -> String
    val debugYieldBtn: String
    val debugCamPermLoading: String
    val debugCamPermMissing: String
    val debugCamNoneFound: String
    val debugCamUntracked: String
    val debugCamIdle: String
    val debugCamBusy: String
    val debugCamChipPrefix: (String, Int) -> String
    val debugTracesTitle: String
    val debugTraceBackend: String
    val debugTraceOverlay: String
    val debugTraceOverlayGranted: String
    val debugTraceOverlayMissingNeeded: String
    val debugTraceOverlayMissingOptional: String
    val debugTraceHyperOsPopup: String
    val debugTraceHyperOsAllowed: String
    val debugTraceHyperOsDenied: String
    val debugTraceA11yWindow: String
    val debugTraceA11yOff: String
    val debugTracePowerSave: String
    val debugTraceSensorStream: String
    val debugTraceRecentRule: String
    val debugTraceRecovery: String
    val debugReading: String
    val debugPowerSaveOff: (String) -> String
    val debugPowerSavePaused: (String) -> String
    val debugPowerSaveDowngraded: (String) -> String
    val debugPowerSaveActive: (String) -> String
    val debugFooterAuthor: String
    val debugFooterTrustBadge: String
    val debugFooterCopyUrl: String
    val debugFooterOpenRepo: String
    val debugToastNoBrowser: String
    val debugToastCopiedRepo: String
    val debugToastCopyFailed: String
    // Activity / Service / Tile Toasts & Notifications
    val toastCameraDenied: String
    val toastNotifDenied: String
    val toastAutoStartFallback: String
    val toastHyperOsPopupGuide: String
    val toastHyperOsPopupFallback: String
    val toastA11yGuide: (String) -> String
    val toastAppDetailsFallback: String
    val toastTileAdded: String
    val toastTileAlreadyAdded: String
    val toastTileNotAdded: String
    val toastTileManual: String
    val toastTilePre13Manual: String
    val toastMinimalChannelGuide: (String) -> String
    val toastDesiredSaveFailed: String
    val toastSettingsSaveFailed: String
    val toastServiceSettingsLoading: String
    val toastServiceMissingPerms: String
    val toastServicePowerSavePaused: String
    val toastServiceStartBlocked: String
    val tileLabel: String
    val tileSubtitleRulesOnly: String
    val tileSubtitleOff: String
    val tileSubtitleEcoPrefix: (String) -> String
    val tileSubtitlePowerSavePaused: String
    val tileSubtitlePausedTap: String
    val notifMinimalTitle: String
    val notifMinimalText: String
    val notifRecoveryTitle: String
    val notifRecoveryText: String
    val notifActionRecheckFixed: String
    val notifActionCalibrate: String
    val notifActionStopGlobal: String
    val notifActionManageRules: String
}

object ZhStrings : UiStrings {
    override val language = ResolvedLanguage.ZH
    override val navControl = "控制"
    override val navRules = "应用规则"
    override val navDiagnostics = "诊断"
    override val topBarControlTitle = "Rotateyes"
    override val topBarRulesTitle = "应用规则"
    override val topBarDebugTitle = "真机诊断"
    override val topBarOfflinePill = "本地离线"
    override val topBarSettingsReadFailed = "设置读取失败，正在重试"
    override val topBarDebugPrivacyNote = "仅驻内存 · 零落盘 · 离页即清"
    override val topBarAntiScreenshot = "防截屏"
    override val heroTitleRunning = "智能旋转运行中"
    override val heroTitlePowerSavePaused = "智能旋转 · 省电已暂停"
    override val heroTitlePendingRecovery = "智能旋转待恢复"
    override val heroTitleOff = "智能旋转已关闭"
    override val heroPillRunning = "守护中"
    override val heroPillPowerSave = "省电暂停"
    override val heroPillStandby = "按应用待命"
    override val heroPillOff = "未开启"
    override val heroEcoDowngradeTag = "省电临时 1档"
    override val heroSubtitlePowerSavePaused: (String) -> String = { "退出系统省电后自动恢复（原设置：$it）" }
    override val heroSubtitleNeedRestart = "服务未运行，点按下方按钮即可重新启动"
    override val heroSubtitleNeedPerm = "服务未运行，请先开启下方所需权限"
    override val heroSubtitleRulesRunning = "全局已关闭 · 仅在指定应用与屏幕上识别人脸"
    override val heroSubtitleRulesNeedRestart = "按应用识别未运行，点按下方按钮即可重启"
    override val heroSubtitleRulesNotReady = "按应用识别未就绪，请检查相机或方向权限"
    override val heroSubtitlePerAppActive = "全局已关闭 · 已配置应用仍按独立规则生效"
    override val heroMissingPermissions: (String) -> String = { "请先开启${it}权限" }
    override val heroCalibrateNow = "立即校准"
    override val heroRestart = "重新启动"
    override val heroAddQsTile = "控制中心磁贴"
    override val permSectionTitle = "权限与就绪度"
    override val permChecking = "正在检查权限状态…"
    override val permPendingPrefix = "待开启"
    override val permReadyNoA11y = "智能旋转已就绪 · 应用规则需开启无障碍"
    override val permAllReady = "全部核心权限已就绪"
    override val permCameraTitle = "前置相机"
    override val permCameraDesc = "仅在姿态变动时短暂取帧，全程本机离线处理"
    override val permWriteSettingsTitle = "修改系统设置"
    override val permWriteSettingsDesc = "通过系统原生方向接口平滑旋转屏幕"
    override val permOverlayTitle = "显示在其他应用上层"
    override val permOverlayDesc = "按应用规则强行突破锁屏方向限制，回桌面自动撤除"
    override val permA11yTitle = "窗口感知无障碍"
    override val permA11yDisconnectedDesc = "系统已断开连接，请在无障碍设置中重新开启"
    override val permA11yDesc = "本机区分前台应用、桌面与多任务，零数据上传"
    override val permRestrictedSettingsHint = "提示「受限设置」时，先去应用详情右上角允许"
    override val permAppDetailsBtn = "应用详情"
    override val permBadgeRequired = "必需"
    override val permBadgeOuterRequired = "外屏必需"
    override val permBadgeRulesRequired = "规则必需"
    override val permBadgeRecommended = "推荐"
    override val permBadgeOptional = "可选"
    override val permGrantBtn = "去授权"
    override val permReconnectBtn = "重新连接"
    override val permEnableBtn = "去开启"
    override val permGoSettingsBtn = "去设置"
    override val permGrantedA11y = "已授权"
    override val permGapCamera = "相机"
    override val permGapWriteSettings = "修改系统设置"
    override val permGapOverlay = "悬浮窗"
    override val permGapA11y = "无障碍"
    override val permGapOuterOverlay = "外屏悬浮窗"
    override val permGapRulesOverlay = "应用规则悬浮窗"
    override val permJoinSeparator = "、"
    override val responseTitle = "响应灵敏度"
    override val responsePowerSaveBanner: (String) -> String = { "系统省电生效中：当前临时运行于 1档 · 极致能效，退出省电后自动恢复为 $it" }
    override val nudgeTitle = "顶一下校准"
    override val nudgeSubtitle = "方向不合意时，把屏幕上沿朝脸快速轻顶一下即可立即重判"
    override val expandLabel = "展开"
    override val collapseLabel = "收起"
    override val expandedState = "已展开"
    override val collapsedState = "已收起"
    override val displayGroupFoldableTitle = "内外屏与桌面"
    override val displayGroupStandardTitle = "旋转与桌面"
    override val innerScreenSection = "展开内屏"
    override val desktopAndRecentsSection = "桌面与多任务"
    override val outerEngineFoldableSection = "外屏旋转通道"
    override val outerEngineStandardSection = "旋转通道"
    override val overlayWriteWarnLarge = "当前大屏需要「修改系统设置」权限"
    override val overlayWriteWarnCompact = "建议同时授予「修改系统设置」以保持动画连贯"
    override val outerLauncherFoldableSection = "外屏桌面与多任务"
    override val outerLauncherStandardSection = "桌面与多任务"
    override val videoPassThroughTitle = "视频自动全屏协同"
    override val videoPassThroughSubtitle = "人脸与重力同向时自动放行，让视频应用顺滑切全屏"
    override val cameraGroupTitle = "相机占用与识别回退"
    override val cameraBusySection = "前摄被占用时"
    override val darkFallbackSection = "暗光或无人脸时"
    override val powerGroupTitle = "省电联动、后台与通知"
    override val powerSummaryMissingNotif = "实时状态通知需要通知权限"
    override val powerSummaryHidePlaceholderTap = "系统仍显示前台占位通知 · 点此隐藏"
    override val powerSummaryHidePlaceholder: (String) -> String = { "可隐藏前台占位通知 · 省电时$it" }
    override val powerSummaryHyperOsPopup = "自动恢复需允许后台弹出界面"
    override val powerSummaryPaused = "系统省电生效中 · 已暂停全局识别"
    override val powerSummaryDowngraded = "系统省电生效中 · 临时切至 1档能效"
    override val powerSummaryStatusNotifOn: (String) -> String = { "实时状态通知已开启 · 省电时$it" }
    override val powerSummaryDefault: (String) -> String = { "省电时$it · 自启动与通知" }
    override val powerSaveSectionActive = "系统省电模式联动（当前已开启）"
    override val powerSaveSectionIdle = "系统省电模式联动"
    override val statusNotifTitle = "实时状态通知"
    override val statusNotifMissingPerm = "请在下方开启通知权限"
    override val statusNotifEnabledDesc = "通知栏展示实时判定、快捷校准与异常恢复提醒"
    override val statusNotifSilentDesc = "已静默，通知栏零打扰"
    override val statusNotifDisabledDesc = "关闭状态详情，仅保留系统前台服务占位通道"
    override val hidePlaceholderTitle = "隐藏系统前台占位通知"
    override val hidePlaceholderPre13Body = "Android 10–12 默认开启应用通知，服务运行时系统会展示占位卡片。关闭「后台服务占位」通道或关闭应用通知即可永久隐藏，不影响后台运行。"
    override val hidePlaceholderPost13Body = "当前已开启通知权限，系统会为前台相机服务展示占位卡片。关闭「后台服务占位」通道或关闭应用通知即可永久隐藏，不影响后台运行。"
    override val hidePlaceholderChannelBtn = "关闭占位通道"
    override val hidePlaceholderAppBtn = "关闭应用通知"
    override val hideRecentsTitle = "隐藏后台任务卡片"
    override val hideRecentsSubtitle = "退回桌面后不在最近任务列表中显示本应用"
    override val notifPermTitle = "通知权限"
    override val notifPermSubtitle = "用于实时状态通知与异常恢复提醒"
    override val notifSystemSilentTitle = "系统通知（已静默）"
    override val notifSystemTitle = "系统通知设置"
    override val notifSystemSilentDesc = "通知栏零打扰，前台服务持续稳定运行"
    override val notifSystemDesc = "如需隐藏占位卡片，可关闭「后台服务占位」通道"
    override val batteryOptTitle = "忽略电池优化"
    override val batteryOptDesc = "后台偶发中断时，在系统列表中将 Rotateyes 设为不优化"
    override val autoStartTitle = "后台自启动"
    override val autoStartDesc = "允许开机或深度省电清理后由系统自动拉起"
    override val hyperOsPopupTitle = "后台弹出界面（澎湃 OS）"
    override val hyperOsPopupDescKnown = "允许重启或深度省电后无感恢复核心监听服务"
    override val hyperOsPopupDescUnknown = "在权限管理中允许后台弹出界面，确保重启后自动拉起"
    override val moreGroupTitle = "更多设置与语言"
    override val moreGroupSummaryTablet = "应用语言、躺卧复核、暗光增强与解锁校准"
    override val moreGroupSummaryPhone = "应用语言、躺卧复核、暗光增强与倒置"
    override val languageSectionTitle = "应用语言 · Language"
    override val languageSystemOption = "跟随系统"
    override val recheckTitle = "躺卧与临界复核"
    override val recheckDescNone = "当前档位已关闭二次复核"
    override val recheckDescBorderline = "1档仅在歪头极度临界时补拍确认，日常清晰识别零复拍"
    override val recheckDescHighRisk = "仅在仰躺、侧躺冲突或歪头临界角时复核，坐姿转屏只拍一帧"
    override val recheckDescFull = "大角度转动及躺卧后均延迟复核一次，防止首拍未稳"
    override val darkEnhancementSection = "暗光识别增强"
    override val unlockRecheckTitle = "解锁自动校准"
    override val unlockRecheckSubtitle = "亮屏解锁后自动校验一次屏幕方向"
    override val reversePortraitFoldableTitle = "允许 180° 倒置竖屏"
    override val reversePortraitStandardTitle = "允许 180° 倒置竖屏"
    override val reversePortraitFoldableSubtitle = "允许倒握竖屏翻转（展开大屏双向横屏始终不受限）"
    override val reversePortraitStandardSubtitle = "允许手机倒握时上下翻转屏幕"
    override val cameraSelectFoldableTitle = "折叠屏前摄镜头"
    override val cameraSelectStandardTitle = "前摄镜头选择"
    override val cameraSelectNoneFound = "未检测到前置摄像头"
    override val cameraSelectSummaryFoldable: (String, String) -> String = { profile, ids -> "当前$profile · 镜头 $ids" }
    override val cameraSelectSummaryStandard: (String) -> String = { ids -> "镜头 $ids" }
    override val cameraSelectInnerLabel = "展开内屏前摄"
    override val cameraSelectOuterLabel = "折叠外屏前摄"
    override val cameraSelectMissingPin: (String) -> String = { id -> "未找到前摄 #$id，暂时自动选择" }
    override val cameraAutoOption = "自动"
    override val cameraLensOption: (String) -> String = { id -> "前摄 #$id" }
    override val rulesSearchPlaceholder = "搜索应用名称或规则"
    override val rulesClearSearchA11y = "清除搜索"
    override val rulesFilterAll: (Int) -> String = { "全部 ($it)" }
    override val rulesFilterConfigured: (Int) -> String = { "已配置 ($it)" }
    override val rulesClearAllBtn = "清空"
    override val rulesPermA11yDisconnected = "无障碍服务已断开，请在系统设置中重新开关"
    override val rulesPermA11yOff = "开启窗口感知无障碍后，规则即可随前台应用自动切换"
    override val rulesPermNoRotation = "控制应用方向需允许「悬浮窗」或「修改系统设置」"
    override val rulesPermNeedsOverlay = "自定义规则需开启「悬浮窗权限」，否则锁死方向的应用和游戏会忽略规则"
    override val rulesPermNeedsGravity = "大屏/内屏依据重力传感器建议同时允许「修改系统设置」"
    override val rulesPermNeedsCamera = "「依据 Rotateyes」需要相机权限"
    override val rulesBtnEnableA11y = "开启无障碍"
    override val rulesBtnRestrictedSettings = "受限设置"
    override val rulesBtnGrantOverlay = "授予悬浮窗权限"
    override val rulesBtnWriteSettings = "修改系统设置"
    override val rulesBtnGrantCamera = "授予相机权限"
    override val rulesLoadFailedRetry = "读取应用列表失败，点按重试"
    override val rulesEmptyNoneConfigured = "暂无自定义规则"
    override val rulesEmptyNoMatches = "未找到匹配的应用"
    override val rulesEmptyClearSearchBtn = "清除搜索"
    override val rulesEmptyShowAllBtn = "显示全部应用"
    override val rulesRecentGoDiagSuffix = " · 查看诊断"
    override val rulesClearDialogTitle = "清空全部应用规则？"
    override val rulesClearDialogBody: (Int) -> String = { "将移除全部 $it 条自定义规则（含当前筛选之外的规则）。此操作无法撤销。" }
    override val rulesClearDialogConfirm = "全部清空"
    override val rulesClearedToast = "已清空全部应用规则"
    override val rulesSavedToast: (String, String) -> String = { label, summary -> "$label · 已保存（$summary）" }
    override val rulesDeletedToast: (String) -> String = { label -> "$label · 已删除规则" }
    override val rulesNotLoadedToast = "设置尚未加载完成，请稍候"
    override val rulesOuterTab = "外屏设置"
    override val rulesInnerTab = "内屏设置"
    override val rulesDeleteAllConfirmHint = "确认后将删除此应用的全部规则。"
    override val rulesDeleteSingleConfirmHint = "确认后将删除这条规则。"
    override val rulesCompleteOuterHint = "请补全外屏设置或选择「无配置」。"
    override val rulesCompleteInnerHint = "请补全内屏设置或选择「无配置」。"
    override val rulesScreenRemoveHint: (String) -> String = { "保存后将移除${it}规则。" }
    override val rulesOuterShort = "外屏"
    override val rulesInnerShort = "内屏"
    override val rulesOverlayRequiredDialogHint = "自定义规则需要「悬浮窗权限」，否则锁死方向的应用与游戏会忽略规则。"
    override val rulesWriteSettingsRecommendedBtn = "授予修改系统设置（大屏建议）"
    override val rulesCancelBtn = "取消"
    override val rulesDeleteRuleBtn = "删除规则"
    override val rulesSaveBtn = "保存"
    override val rulesSavingBtn = "保存中…"
    override val rulesFixedPortrait = "竖屏"
    override val rulesFixedReversePortrait = "倒置"
    override val rulesFixedLandscapeLeft = "左横"
    override val rulesFixedLandscapeRight = "右横"
    override val rulesUnlaunchableLabel = "未找到启动入口"
    override val rulesRecentAppFallback = "最近应用"
    override val debugGrantCameraFirst = "先授予相机权限"
    override val debugProbing = "三模型识别中…"
    override val debugCaptureNow = "诊断抓拍"
    override val debugFreeze = "冻结页"
    override val debugUnfreeze = "解冻"
    override val debugCopySummary = "复制摘要"
    override val debugCopiedSummaryToast = "已复制诊断文本摘要（不含图像像素）"
    override val debugFrozenBanner: (String) -> String = { "已冻结 $it 快照 · 旋转屏幕保留，切页 / 退后台 / 锁屏或重拍自动清零" }
    override val debugHudTitle = "实时姿态与能效"
    override val debugFrozenBadge: (String) -> String = { "冻结 $it" }
    override val debugRefreshBtn = "刷新"
    override val debugReadOnlyTag = "只读快照"
    override val debugHudScreenGravity = "屏幕 / 重力"
    override val debugHudTiltHeading = "偏角 / 航向"
    override val debugHudPitchPosture = "俯仰 / 场景"
    override val debugHudSystem: (Boolean) -> String = { ok -> if (ok) "系统 (写✓)" else "系统 (写✗)" }
    override val debugHudControl = "控制状态"
    override val debugHudGuard = "护锁 / 兜底"
    override val debugHudSensorTier = "传感状态 / L1占比"
    override val debugHudCameraOpens = "本次自动开镜"
    override val debugHudA11yModels = "无障碍 / 模型"
    override val debugFlatShort = "平放"
    override val debugFlatTable = "平放桌面"
    override val debugTiltFormat: (String, String) -> String = { tilt, ccw -> "偏$tilt · $ccw" }
    override val debugPostureLying = "卧床"
    override val debugPostureSideLying = "侧躺"
    override val debugPostureUpright = "直立"
    override val debugPostureMoving = "移动"
    override val debugPostureTilted = "倾斜"
    override val debugCtrlPassThrough = "同向放行"
    override val debugCtrlFaceGuard = "人脸护锁"
    override val debugCtrlStopped = "服务未开"
    override val debugCtrlSystem = "系统托管"
    override val debugGuardRescue: (String) -> String = { "自救 ${it}s" }
    override val debugGuardBackoff: (String) -> String = { "退避 ${it}s" }
    override val debugGuardArmed = "自救待命"
    override val debugGuardPowerSave = "省电联动"
    override val debugGuardStandby = "正常待机"
    override val debugSensorL1: (Int) -> String = { "L1休眠 · 低功${it}%" }
    override val debugSensorL2: (Int) -> String = { "L2全速 · 低功${it}%" }
    override val debugSensorStopped = "未启动"
    override val debugSensorSuspended = "暂停断传"
    override val debugCamOpensFormat: (Int, Int) -> String = { opens, bursts -> "${opens}次 · 补${bursts}" }
    override val debugModelHot = "热驻"
    override val debugModelReleased = "已释"
    override val debugNaturalLandscapeTag = "自然横"
    override val debugNaturalPortraitTag = "自然竖"
    override val debugProbeTitle = "光学识别与四向仲裁"
    override val debugProbeEmptyHint = "尚无抓拍记录。点按「诊断抓拍」（仅预览，不改变屏幕方向）或转动手机触发识别，此处将呈现图像、参数与四向三模型矩阵。"
    override val debugProbeYieldedTag = "(交还)"
    override val debugProbePassesFormat: (Int) -> String = { "${it}轮" }
    override val debugPreviewDestroyBtn = "销毁"
    override val debugPreviewDestroyA11y = "销毁预览帧"
    override val debugPreviewContentDesc = "诊断抓拍画面"
    override val debugLegend = "图例：绿框=人脸 · 绿轴=额→下巴 · 红/蓝=双眼 · 青=耳 · 粉=唇"
    override val debugSpecView = "视角"
    override val debugSpecLens = "镜头"
    override val debugSpecFrame = "画幅"
    override val debugSpecEnhance = "增强"
    override val debugSpecResult = "结论"
    override val debugSpecRotateTag: (Int) -> String = { "旋${it}°" }
    override val debugSpecRawDegTag: (Int) -> String = { "原${it}°" }
    override val debugSpecPhysicalTag: (String) -> String = { "物#$it" }
    override val debugDark4A = "4A · 单帧降噪"
    override val debugDark4B: (Int, String) -> String = { frames, meta -> "4B · ${frames}帧融合$meta" }
    override val debugDarkAborted = "暗光补救中断"
    override val debugDarkLightBoost = "轻量提亮"
    override val debugDarkNormal = "常规直出"
    override val debugDarkNone = "未触发"
    override val debugOutcomeMatched: (String, String, String) -> String = { fused, margin, roll -> "综$fused Δ+$margin R${roll}°" }
    override val debugOutcomeDeadzone: (String, String) -> String = { ori, roll -> "死区 $ori R${roll}°" }
    override val debugOutcomeConflict: (String, String) -> String = { a, b -> "180°冲突 $a/$b" }
    override val debugOutcomeDisallowed: (String, String) -> String = { ori, score -> "禁 $ori ($score)" }
    override val debugOutcomeNoFaceDark = "暗光无人脸"
    override val debugOutcomeNoFace = "未检出人脸"
    override val debugOutcomeSkipped = "跳过"
    override val debugOutcomeFailed = "抓拍失败"
    override val debugScoreboardTitle = "四向三模型矩阵"
    override val debugScoreboardSubtitle = "含歪头角 Roll° · 防 180° 倒置"
    override val debugScoreColDir = "方向"
    override val debugScoreColFused = "综合"
    override val debugScoreWinnerA11y = "胜出方向"
    override val debugChannelCardTitle = "方向通道直测与前摄硬件"
    override val debugCurrentPanel: (String) -> String = { "当前：$it" }
    override val debugYieldBtn = "交还"
    override val debugCamPermLoading = "正在读取相机权限…"
    override val debugCamPermMissing = "请先授予相机权限以探测前置摄像头"
    override val debugCamNoneFound = "未发现可用前置摄像头"
    override val debugCamUntracked = "未监听"
    override val debugCamIdle = "空闲"
    override val debugCamBusy = "占用"
    override val debugCamChipPrefix: (String, Int) -> String = { id, deg -> "前摄 #$id · ${deg}°" }
    override val debugTracesTitle = "通道、权限与原始追踪"
    override val debugTraceBackend = "接管通道"
    override val debugTraceOverlay = "悬浮窗权限"
    override val debugTraceOverlayGranted = "已允许"
    override val debugTraceOverlayMissingNeeded = "未允许（规则/强锁必需）"
    override val debugTraceOverlayMissingOptional = "未允许（原生通道无需）"
    override val debugTraceHyperOsPopup = "澎湃后台弹出"
    override val debugTraceHyperOsAllowed = "已允许"
    override val debugTraceHyperOsDenied = "未允许（重启无法静默拉起）"
    override val debugTraceA11yWindow = "无障碍窗口"
    override val debugTraceA11yOff = "未开启"
    override val debugTracePowerSave = "省电联动"
    override val debugTraceSensorStream = "传感流与休眠明细"
    override val debugTraceRecentRule = "最近应用规则"
    override val debugTraceRecovery = "自启与恢复诊断"
    override val debugReading = "读取中…"
    override val debugPowerSaveOff: (String) -> String = { "未开启系统省电 · 策略：$it" }
    override val debugPowerSavePaused: (String) -> String = { "系统省电生效中 · 已暂停全局（原：$it）" }
    override val debugPowerSaveDowngraded: (String) -> String = { "系统省电生效中 · 临时1档能效（原：$it）" }
    override val debugPowerSaveActive: (String) -> String = { "系统省电生效中 · $it" }
    override val debugFooterAuthor = "Rotateyes · Zack"
    override val debugFooterTrustBadge = "GPL-3.0 · 100% 离线开源"
    override val debugFooterCopyUrl = "复制链接"
    override val debugFooterOpenRepo = "打开仓库"
    override val debugToastNoBrowser = "未找到可用浏览器，请复制链接后访问"
    override val debugToastCopiedRepo = "已复制 GitHub 仓库链接"
    override val debugToastCopyFailed = "复制失败，请手动查看链接"
    override val toastCameraDenied = "请在应用权限中允许「相机」权限"
    override val toastNotifDenied = "请在系统通知设置中允许通知权限"
    override val toastAutoStartFallback = "请在应用详情中开启「自启动」与无限制省电策略"
    override val toastHyperOsPopupGuide = "请开启「后台弹出界面」（允许重启或深度省电后自动拉起）"
    override val toastHyperOsPopupFallback = "请在「权限管理」中开启「后台弹出界面」"
    override val toastA11yGuide: (String) -> String = { "请在「已下载的应用」中开启「$it」（若提示受限设置，先去应用详情右上角允许）" }
    override val toastAppDetailsFallback = "请在系统设置中查找 Rotateyes 并手动授权"
    override val toastTileAdded = "已将「智能旋转」添加到控制中心"
    override val toastTileAlreadyAdded = "控制中心中已存在「智能旋转」开关"
    override val toastTileNotAdded = "未添加，可随时下拉控制中心手动编辑添加"
    override val toastTileManual = "请在系统控制中心编辑面板中添加「智能旋转」"
    override val toastTilePre13Manual = "请下拉系统控制中心 → 点击编辑 → 拖入「智能旋转」开关"
    override val toastMinimalChannelGuide: (String) -> String = { "关闭「$it」通道即可隐藏系统占位通知，不影响后台运行" }
    override val toastDesiredSaveFailed = "已应用本次开关操作，但未能保存。请检查存储空间。"
    override val toastSettingsSaveFailed = "设置保存失败，请检查存储空间后重试"
    override val toastServiceSettingsLoading = "设置尚未读取完成，请稍后重试"
    override val toastServiceMissingPerms = "请先授予相机和当前模式所需的方向控制权限"
    override val toastServicePowerSavePaused = "全局智能旋转已开启；系统省电模式下已暂停，退出省电后自动恢复"
    override val toastServiceStartBlocked = "系统限制了服务启动，请在前台重新开启"
    override val tileLabel = "智能旋转"
    override val tileSubtitleRulesOnly = "仅应用规则"
    override val tileSubtitleOff = "已关闭"
    override val tileSubtitleEcoPrefix: (String) -> String = { "省电能效 · $it" }
    override val tileSubtitlePowerSavePaused = "省电已暂停"
    override val tileSubtitlePausedTap = "已暂停 · 点此恢复"
    override val notifMinimalTitle = "Rotateyes 运行中"
    override val notifMinimalText = "点按管理智能旋转与应用规则"
    override val notifRecoveryTitle = "Rotateyes 服务已暂停"
    override val notifRecoveryText = "重启或省电清理后等待恢复，轻点此处一键重启监听"
    override val notifActionRecheckFixed = "复核固定方向"
    override val notifActionCalibrate = "立即校准"
    override val notifActionStopGlobal = "关闭全局旋转"
    override val notifActionManageRules = "管理应用规则"
}

object EnStrings : UiStrings {
    override val language = ResolvedLanguage.EN
    override val navControl = "Control"
    override val navRules = "App Rules"
    override val navDiagnostics = "Diagnostics"
    override val topBarControlTitle = "Rotateyes"
    override val topBarRulesTitle = "App Rules"
    override val topBarDebugTitle = "Diagnostics"
    override val topBarOfflinePill = "On-Device"
    override val topBarSettingsReadFailed = "Failed to load settings, retrying…"
    override val topBarDebugPrivacyNote = "RAM-only · Zero storage · Auto-wiped on exit"
    override val topBarAntiScreenshot = "Block Shots"
    override val heroTitleRunning = "Smart Rotation Active"
    override val heroTitlePowerSavePaused = "Paused · Battery Saver"
    override val heroTitlePendingRecovery = "Awaiting Recovery"
    override val heroTitleOff = "Smart Rotation Off"
    override val heroPillRunning = "Active"
    override val heroPillPowerSave = "Battery Saver"
    override val heroPillStandby = "Per-App Standby"
    override val heroPillOff = "Off"
    override val heroEcoDowngradeTag = "Battery Saver · Eco"
    override val heroSubtitlePowerSavePaused: (String) -> String = { "Resumes automatically when Battery Saver turns off (was $it)" }
    override val heroSubtitleNeedRestart = "Service isn't running — tap Restart below"
    override val heroSubtitleNeedPerm = "Grant required permissions below to start"
    override val heroSubtitleRulesRunning = "Global off · Face detection active only for assigned apps"
    override val heroSubtitleRulesNeedRestart = "Per-app face rotation stopped — tap Restart below"
    override val heroSubtitleRulesNotReady = "Per-app face rotation needs camera or rotation permission"
    override val heroSubtitlePerAppActive = "Global off · Configured per-app rules stay active"
    override val heroMissingPermissions: (String) -> String = { "Grant required permissions: $it" }
    override val heroCalibrateNow = "Calibrate Now"
    override val heroRestart = "Restart"
    override val heroAddQsTile = "Quick Settings Tile"
    override val permSectionTitle = "Permissions & Readiness"
    override val permChecking = "Checking permissions…"
    override val permPendingPrefix = "Needed"
    override val permReadyNoA11y = "Ready · Enable Accessibility for App Rules"
    override val permAllReady = "All core permissions granted"
    override val permCameraTitle = "Front Camera"
    override val permCameraDesc = "Briefly samples on posture shift — 100% offline on-device"
    override val permWriteSettingsTitle = "Modify System Settings"
    override val permWriteSettingsDesc = "Smoothly rotates via Android's native orientation API"
    override val permOverlayTitle = "Display Over Other Apps"
    override val permOverlayDesc = "Overrides orientation-locked apps; auto-hides on Home"
    override val permA11yTitle = "Window Accessibility"
    override val permA11yDisconnectedDesc = "Service disconnected — re-enable in Accessibility settings"
    override val permA11yDesc = "Detects foreground apps, Home, and Recents locally"
    override val permRestrictedSettingsHint = "If blocked by Restricted Settings, allow it in App Info menu"
    override val permAppDetailsBtn = "App Info"
    override val permBadgeRequired = "Required"
    override val permBadgeOuterRequired = "Cover Req."
    override val permBadgeRulesRequired = "Rules Req."
    override val permBadgeRecommended = "Recommended"
    override val permBadgeOptional = "Optional"
    override val permGrantBtn = "Grant"
    override val permReconnectBtn = "Reconnect"
    override val permEnableBtn = "Enable"
    override val permGoSettingsBtn = "Settings"
    override val permGrantedA11y = "Granted"
    override val permGapCamera = "Camera"
    override val permGapWriteSettings = "Modify System Settings"
    override val permGapOverlay = "Overlay"
    override val permGapA11y = "Accessibility"
    override val permGapOuterOverlay = "Cover Overlay"
    override val permGapRulesOverlay = "Rules Overlay"
    override val permJoinSeparator = ", "
    override val responseTitle = "Response Sensitivity"
    override val responsePowerSaveBanner: (String) -> String = { "Battery Saver active: temporarily running Tier 1 Eco, restores $it automatically" }
    override val nudgeTitle = "Tilt-Up Nudge"
    override val nudgeSubtitle = "Quickly tilt the top edge toward your face to force an instant recheck"
    override val expandLabel = "Expand"
    override val collapseLabel = "Collapse"
    override val expandedState = "Expanded"
    override val collapsedState = "Collapsed"
    override val displayGroupFoldableTitle = "Displays & Launcher"
    override val displayGroupStandardTitle = "Rotation & Launcher"
    override val innerScreenSection = "Unfolded Inner Screen"
    override val desktopAndRecentsSection = "Home & Recents"
    override val outerEngineFoldableSection = "Cover Screen Channel"
    override val outerEngineStandardSection = "Rotation Channel"
    override val overlayWriteWarnLarge = "Large display requires Modify System Settings permission"
    override val overlayWriteWarnCompact = "Grant Modify System Settings too for seamless transitions"
    override val outerLauncherFoldableSection = "Cover Home & Recents"
    override val outerLauncherStandardSection = "Home & Recents"
    override val videoPassThroughTitle = "Video Fullscreen Pass-Through"
    override val videoPassThroughSubtitle = "Releases lock when face matches gravity so video players enter fullscreen smoothly"
    override val cameraGroupTitle = "Camera Busy & Fallback"
    override val cameraBusySection = "When Front Camera Is Busy"
    override val darkFallbackSection = "When Dark or No Face Detected"
    override val powerGroupTitle = "Battery Saver, Background & Notifications"
    override val powerSummaryMissingNotif = "Notification permission required for live status"
    override val powerSummaryHidePlaceholderTap = "Placeholder notification visible · Tap to hide"
    override val powerSummaryHidePlaceholder: (String) -> String = { "Hide placeholder notice · Battery Saver: $it" }
    override val powerSummaryHyperOsPopup = "Allow Background Pop-up for seamless recovery"
    override val powerSummaryPaused = "Battery Saver active · Global detection paused"
    override val powerSummaryDowngraded = "Battery Saver active · Running Tier 1 Eco"
    override val powerSummaryStatusNotifOn: (String) -> String = { "Live status on · Battery Saver: $it" }
    override val powerSummaryDefault: (String) -> String = { "Battery Saver: $it · Autostart & alerts" }
    override val powerSaveSectionActive = "Battery Saver Behavior (Active)"
    override val powerSaveSectionIdle = "Battery Saver Behavior"
    override val statusNotifTitle = "Live Status Notification"
    override val statusNotifMissingPerm = "Grant Notification permission below"
    override val statusNotifEnabledDesc = "Shows live verdict, quick calibrate action, and recovery alerts"
    override val statusNotifSilentDesc = "Silent — zero clutter in your shade"
    override val statusNotifDisabledDesc = "Status details off; only Android's FGS placeholder channel remains"
    override val hidePlaceholderTitle = "Hide Placeholder Notification"
    override val hidePlaceholderPre13Body = "Android 10–12 enables notifications by default, showing a placeholder card while running. Disable the \"Background service placeholder\" channel or app notifications to hide it permanently."
    override val hidePlaceholderPost13Body = "Because notifications are allowed, Android displays a placeholder card for the camera service. Turn off the \"Background service placeholder\" channel or app notifications to hide it."
    override val hidePlaceholderChannelBtn = "Mute Channel"
    override val hidePlaceholderAppBtn = "App Notifications"
    override val hideRecentsTitle = "Exclude from Recents"
    override val hideRecentsSubtitle = "Hide Rotateyes from the recent apps switcher after leaving"
    override val notifPermTitle = "Notifications"
    override val notifPermSubtitle = "Required for live status cards and recovery alerts"
    override val notifSystemSilentTitle = "System Notifications (Silent)"
    override val notifSystemTitle = "Notification Settings"
    override val notifSystemSilentDesc = "Zero shade clutter while background protection stays active"
    override val notifSystemDesc = "Disable the \"Background service placeholder\" channel to keep your shade clean"
    override val batteryOptTitle = "Unrestricted Battery"
    override val batteryOptDesc = "If background monitoring stops, set Rotateyes to Unrestricted"
    override val autoStartTitle = "Background Autostart"
    override val autoStartDesc = "Allow system auto-recovery after reboot or deep sleep"
    override val hyperOsPopupTitle = "Background Pop-up (HyperOS)"
    override val hyperOsPopupDescKnown = "Enables silent recovery after reboot or deep power saving"
    override val hyperOsPopupDescUnknown = "Enable in Permissions so Rotateyes recovers automatically"
    override val moreGroupTitle = "More Settings & Language"
    override val moreGroupSummaryTablet = "Language, settle recheck, low-light boost & unlock check"
    override val moreGroupSummaryPhone = "Language, settle recheck, low-light boost & 180°"
    override val languageSectionTitle = "App Language · 语言"
    override val languageSystemOption = "System"
    override val recheckTitle = "Bed & Borderline Recheck"
    override val recheckDescNone = "Disabled in the current sensitivity tier"
    override val recheckDescBorderline = "Tier 1 rechecks only at extreme tilt angles; normal turns stay single-shot"
    override val recheckDescHighRisk = "Rechecks only when lying down, conflicting with gravity, or borderline tilted"
    override val recheckDescFull = "Confirms every large turn and lying posture to prevent early misreads"
    override val darkEnhancementSection = "Low-Light Enhancement"
    override val unlockRecheckTitle = "Recheck on Unlock"
    override val unlockRecheckSubtitle = "Verify screen orientation automatically right after unlocking"
    override val reversePortraitFoldableTitle = "Allow 180° Upside-Down Portrait"
    override val reversePortraitStandardTitle = "Allow 180° Upside-Down Portrait"
    override val reversePortraitFoldableSubtitle = "Allow inverting portrait upside down (landscape-natural inner screens always support both landscape sides)"
    override val reversePortraitStandardSubtitle = "Allow inverting portrait when holding the phone upside down"
    override val cameraSelectFoldableTitle = "Foldable Front Cameras"
    override val cameraSelectStandardTitle = "Front Camera Selection"
    override val cameraSelectNoneFound = "No front camera detected"
    override val cameraSelectSummaryFoldable: (String, String) -> String = { profile, ids -> "$profile · Lenses $ids" }
    override val cameraSelectSummaryStandard: (String) -> String = { ids -> "Lenses $ids" }
    override val cameraSelectInnerLabel = "Inner Screen Front Camera"
    override val cameraSelectOuterLabel = "Cover Screen Front Camera"
    override val cameraSelectMissingPin: (String) -> String = { id -> "Camera #$id unavailable — using Auto" }
    override val cameraAutoOption = "Auto"
    override val cameraLensOption: (String) -> String = { id -> "Cam #$id" }
    override val rulesSearchPlaceholder = "Search apps or rules"
    override val rulesClearSearchA11y = "Clear search"
    override val rulesFilterAll: (Int) -> String = { "All ($it)" }
    override val rulesFilterConfigured: (Int) -> String = { "Configured ($it)" }
    override val rulesClearAllBtn = "Clear All"
    override val rulesPermA11yDisconnected = "Accessibility service disconnected — toggle it back on in Settings"
    override val rulesPermA11yOff = "Enable Window Accessibility so rules switch with foreground apps"
    override val rulesPermNoRotation = "Grant Overlay or Modify System Settings to control app orientation"
    override val rulesPermNeedsOverlay = "Custom rules require Overlay permission so orientation-locked apps and games obey"
    override val rulesPermNeedsGravity = "Grant Modify System Settings for reliable large-screen gravity rules"
    override val rulesPermNeedsCamera = "\"Follow Rotateyes\" requires Camera permission"
    override val rulesBtnEnableA11y = "Enable Accessibility"
    override val rulesBtnRestrictedSettings = "Restricted Settings"
    override val rulesBtnGrantOverlay = "Grant Overlay"
    override val rulesBtnWriteSettings = "Modify Settings"
    override val rulesBtnGrantCamera = "Grant Camera"
    override val rulesLoadFailedRetry = "Couldn't load app list — tap to retry"
    override val rulesEmptyNoneConfigured = "No custom app rules yet"
    override val rulesEmptyNoMatches = "No matching apps found"
    override val rulesEmptyClearSearchBtn = "Clear Search"
    override val rulesEmptyShowAllBtn = "Show All Apps"
    override val rulesRecentGoDiagSuffix = " · Diagnose"
    override val rulesClearDialogTitle = "Clear all app rules?"
    override val rulesClearDialogBody: (Int) -> String = { "This removes all $it custom rules, including apps outside your current filter. This can't be undone." }
    override val rulesClearDialogConfirm = "Clear All"
    override val rulesClearedToast = "All app rules cleared"
    override val rulesSavedToast: (String, String) -> String = { label, summary -> "$label · Saved ($summary)" }
    override val rulesDeletedToast: (String) -> String = { label -> "$label · Rule removed" }
    override val rulesNotLoadedToast = "Settings are still loading, please wait"
    override val rulesOuterTab = "Cover Screen"
    override val rulesInnerTab = "Inner Screen"
    override val rulesDeleteAllConfirmHint = "Confirming removes all rules for this app."
    override val rulesDeleteSingleConfirmHint = "Confirming removes this rule."
    override val rulesCompleteOuterHint = "Finish Cover Screen rule or set to None."
    override val rulesCompleteInnerHint = "Finish Inner Screen rule or set to None."
    override val rulesScreenRemoveHint: (String) -> String = { "Saving removes the $it rule." }
    override val rulesOuterShort = "Cover"
    override val rulesInnerShort = "Inner"
    override val rulesOverlayRequiredDialogHint = "Custom rules need Overlay permission so orientation-locked apps and games obey."
    override val rulesWriteSettingsRecommendedBtn = "Grant Modify Settings (Large Screen)"
    override val rulesCancelBtn = "Cancel"
    override val rulesDeleteRuleBtn = "Remove Rule"
    override val rulesSaveBtn = "Save"
    override val rulesSavingBtn = "Saving…"
    override val rulesFixedPortrait = "Portrait"
    override val rulesFixedReversePortrait = "Inverted"
    override val rulesFixedLandscapeLeft = "Land. L"
    override val rulesFixedLandscapeRight = "Land. R"
    override val rulesUnlaunchableLabel = "No launcher entry"
    override val rulesRecentAppFallback = "Recent app"
    override val debugGrantCameraFirst = "Grant Camera First"
    override val debugProbing = "Running 3 Models…"
    override val debugCaptureNow = "Probe Now"
    override val debugFreeze = "Freeze"
    override val debugUnfreeze = "Unfreeze"
    override val debugCopySummary = "Copy Summary"
    override val debugCopiedSummaryToast = "Copied diagnostic text summary (no image pixels)"
    override val debugFrozenBanner: (String) -> String = { "Snapshot frozen at $it · Survives rotation; auto-wipes on tab switch, background, lock, or recapture" }
    override val debugHudTitle = "Live Posture & Power HUD"
    override val debugFrozenBadge: (String) -> String = { "Frozen $it" }
    override val debugRefreshBtn = "Refresh"
    override val debugReadOnlyTag = "Read-only"
    override val debugHudScreenGravity = "Display / Gravity"
    override val debugHudTiltHeading = "Tilt / Heading"
    override val debugHudPitchPosture = "Pitch / Scene"
    override val debugHudSystem: (Boolean) -> String = { ok -> if (ok) "System (W✓)" else "System (W✗)" }
    override val debugHudControl = "Control"
    override val debugHudGuard = "Guard / Rescue"
    override val debugHudSensorTier = "Sensor / L1 Duty"
    override val debugHudCameraOpens = "Auto Cam Opens"
    override val debugHudA11yModels = "A11y / Models"
    override val debugFlatShort = "Flat"
    override val debugFlatTable = "Flat Surface"
    override val debugTiltFormat: (String, String) -> String = { tilt, ccw -> "Δ$tilt · $ccw" }
    override val debugPostureLying = "Supine"
    override val debugPostureSideLying = "Side-Lying"
    override val debugPostureUpright = "Upright"
    override val debugPostureMoving = "Moving"
    override val debugPostureTilted = "Tilted"
    override val debugCtrlPassThrough = "Pass-Through"
    override val debugCtrlFaceGuard = "Face Guard"
    override val debugCtrlStopped = "Stopped"
    override val debugCtrlSystem = "System"
    override val debugGuardRescue: (String) -> String = { "Rescue ${it}s" }
    override val debugGuardBackoff: (String) -> String = { "Backoff ${it}s" }
    override val debugGuardArmed = "Rescue Armed"
    override val debugGuardPowerSave = "Battery Saver"
    override val debugGuardStandby = "Standby"
    override val debugSensorL1: (Int) -> String = { "L1 Sleep · ${it}%" }
    override val debugSensorL2: (Int) -> String = { "L2 6DoF · ${it}%" }
    override val debugSensorStopped = "Stopped"
    override val debugSensorSuspended = "Suspended"
    override val debugCamOpensFormat: (Int, Int) -> String = { opens, bursts -> "$opens (+${bursts}D)" }
    override val debugModelHot = "Hot"
    override val debugModelReleased = "Idle"
    override val debugNaturalLandscapeTag = "Nat-Land"
    override val debugNaturalPortraitTag = "Nat-Port"
    override val debugProbeTitle = "Optical Probe & 4-Way Arbitration"
    override val debugProbeEmptyHint = "No captures yet. Tap Probe Now (read-only preview without rotating) or turn your phone to inspect frame geometry and 3-model scores."
    override val debugProbeYieldedTag = " (Yielded)"
    override val debugProbePassesFormat: (Int) -> String = { "${it}p" }
    override val debugPreviewDestroyBtn = "Wipe"
    override val debugPreviewDestroyA11y = "Wipe preview frame"
    override val debugPreviewContentDesc = "Diagnostic captured frame"
    override val debugLegend = "Box=Face · Green axis=Forehead→Chin · R/B=Eyes · Teal=Ears · Pink=Lips"
    override val debugSpecView = "View"
    override val debugSpecLens = "Camera"
    override val debugSpecFrame = "Frame"
    override val debugSpecEnhance = "Rescue"
    override val debugSpecResult = "Verdict"
    override val debugSpecRotateTag: (Int) -> String = { "CW ${it}°" }
    override val debugSpecRawDegTag: (Int) -> String = { "raw ${it}°" }
    override val debugSpecPhysicalTag: (String) -> String = { "phys #$it" }
    override val debugDark4A = "4A · 1-Frame Denoise"
    override val debugDark4B: (Int, String) -> String = { frames, meta -> "4B · ${frames}f Fusion$meta" }
    override val debugDarkAborted = "Dark Rescue Aborted"
    override val debugDarkLightBoost = "Light Boost"
    override val debugDarkNormal = "Standard"
    override val debugDarkNone = "Inactive"
    override val debugOutcomeMatched: (String, String, String) -> String = { fused, margin, roll -> "F$fused Δ+$margin R${roll}°" }
    override val debugOutcomeDeadzone: (String, String) -> String = { ori, roll -> "Deadzone $ori R${roll}°" }
    override val debugOutcomeConflict: (String, String) -> String = { a, b -> "180° Tie $a/$b" }
    override val debugOutcomeDisallowed: (String, String) -> String = { ori, score -> "Blocked $ori ($score)" }
    override val debugOutcomeNoFaceDark = "No Face (Dark)"
    override val debugOutcomeNoFace = "No Face Found"
    override val debugOutcomeSkipped = "Skipped"
    override val debugOutcomeFailed = "Capture Failed"
    override val debugScoreboardTitle = "4-Way 3-Model Matrix"
    override val debugScoreboardSubtitle = "Roll° tilt · 180° anti-inversion"
    override val debugScoreColDir = "Dir"
    override val debugScoreColFused = "Fused"
    override val debugScoreWinnerA11y = "Winning orientation"
    override val debugChannelCardTitle = "Direct Channel Test & Front Cameras"
    override val debugCurrentPanel: (String) -> String = { "Panel: $it" }
    override val debugYieldBtn = "Yield"
    override val debugCamPermLoading = "Checking camera permission…"
    override val debugCamPermMissing = "Grant Camera permission to inspect front cameras"
    override val debugCamNoneFound = "No front camera detected"
    override val debugCamUntracked = "Untracked"
    override val debugCamIdle = "Free"
    override val debugCamBusy = "Busy"
    override val debugCamChipPrefix: (String, Int) -> String = { id, deg -> "Cam #$id · ${deg}°" }
    override val debugTracesTitle = "Channel, Permissions & Raw Traces"
    override val debugTraceBackend = "Active Channel"
    override val debugTraceOverlay = "Overlay"
    override val debugTraceOverlayGranted = "Granted"
    override val debugTraceOverlayMissingNeeded = "Missing (required for rules/lock)"
    override val debugTraceOverlayMissingOptional = "Not granted (optional on native)"
    override val debugTraceHyperOsPopup = "HyperOS Pop-up"
    override val debugTraceHyperOsAllowed = "Allowed"
    override val debugTraceHyperOsDenied = "Denied (blocks silent recovery)"
    override val debugTraceA11yWindow = "Accessibility"
    override val debugTraceA11yOff = "Off"
    override val debugTracePowerSave = "Battery Saver"
    override val debugTraceSensorStream = "Sensor Hub & Sleep Stream"
    override val debugTraceRecentRule = "Latest App Rule Trace"
    override val debugTraceRecovery = "Autostart & Recovery Trace"
    override val debugReading = "Loading…"
    override val debugPowerSaveOff: (String) -> String = { "Battery Saver off · Policy: $it" }
    override val debugPowerSavePaused: (String) -> String = { "Battery Saver active · Global paused (was $it)" }
    override val debugPowerSaveDowngraded: (String) -> String = { "Battery Saver active · Tier 1 Eco (was $it)" }
    override val debugPowerSaveActive: (String) -> String = { "Battery Saver active · $it" }
    override val debugFooterAuthor = "Rotateyes · Zack"
    override val debugFooterTrustBadge = "GPL-3.0 · 100% Offline Open-Source"
    override val debugFooterCopyUrl = "Copy Link"
    override val debugFooterOpenRepo = "GitHub Repo"
    override val debugToastNoBrowser = "No browser found — copy the link to visit"
    override val debugToastCopiedRepo = "GitHub link copied"
    override val debugToastCopyFailed = "Couldn't copy link"
    override val toastCameraDenied = "Allow Camera permission in App Settings"
    override val toastNotifDenied = "Allow Notifications in System Settings"
    override val toastAutoStartFallback = "Enable Autostart & Unrestricted Battery in App Info"
    override val toastHyperOsPopupGuide = "Enable \"Display pop-up windows in background\" for seamless recovery"
    override val toastHyperOsPopupFallback = "Enable \"Display pop-up windows in background\" in Permissions"
    override val toastA11yGuide: (String) -> String = { "Enable \"$it\" under Downloaded Apps (allow Restricted Settings in App Info if prompted)" }
    override val toastAppDetailsFallback = "Open System Settings → Rotateyes to grant permissions"
    override val toastTileAdded = "\"Smart Rotation\" tile added to Quick Settings"
    override val toastTileAlreadyAdded = "\"Smart Rotation\" tile is already in Quick Settings"
    override val toastTileNotAdded = "Not added — you can add it anytime from Quick Settings edit"
    override val toastTileManual = "Add \"Smart Rotation\" from your Quick Settings panel editor"
    override val toastTilePre13Manual = "Swipe down Quick Settings → Edit → drag \"Smart Rotation\" into active tiles"
    override val toastMinimalChannelGuide: (String) -> String = { "Disable the \"$it\" channel to hide the placeholder notification cleanly" }
    override val toastDesiredSaveFailed = "Applied toggle, but failed to persist — check storage space"
    override val toastSettingsSaveFailed = "Failed to save setting — check storage space"
    override val toastServiceSettingsLoading = "Settings are still loading, please try again"
    override val toastServiceMissingPerms = "Grant Camera and required rotation permission first"
    override val toastServicePowerSavePaused = "Smart Rotation enabled — paused during Battery Saver, auto-resumes afterward"
    override val toastServiceStartBlocked = "System blocked background start — please enable in foreground"
    override val tileLabel = "Smart Rotation"
    override val tileSubtitleRulesOnly = "App Rules Only"
    override val tileSubtitleOff = "Off"
    override val tileSubtitleEcoPrefix: (String) -> String = { "Eco · $it" }
    override val tileSubtitlePowerSavePaused = "Battery Saver"
    override val tileSubtitlePausedTap = "Paused · Tap to resume"
    override val notifMinimalTitle = "Rotateyes Running"
    override val notifMinimalText = "Tap to manage smart rotation and app rules"
    override val notifRecoveryTitle = "Rotateyes Paused"
    override val notifRecoveryText = "Waiting to recover after reboot or deep sleep — tap to resume"
    override val notifActionRecheckFixed = "Recheck Fixed"
    override val notifActionCalibrate = "Calibrate"
    override val notifActionStopGlobal = "Turn Off Global"
    override val notifActionManageRules = "App Rules"
}

// ==================== Localized Model Formatters ====================

fun ScreenOrientation.localizedShortLabel(isNaturalLandscape: Boolean, lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) shortLabelForDisplay(isNaturalLandscape)
    else if (!isNaturalLandscape) {
        when (this) {
            ScreenOrientation.PORTRAIT -> "Portrait 0°"
            ScreenOrientation.LANDSCAPE -> "Land L 90°"
            ScreenOrientation.REVERSE_PORTRAIT -> "Inverted 180°"
            ScreenOrientation.REVERSE_LANDSCAPE -> "Land R 270°"
        }
    } else {
        when (this) {
            ScreenOrientation.PORTRAIT -> "Land 0°"
            ScreenOrientation.LANDSCAPE -> "Port 90°"
            ScreenOrientation.REVERSE_PORTRAIT -> "Rev Land 180°"
            ScreenOrientation.REVERSE_LANDSCAPE -> "Port 270°"
        }
    }

fun ScreenOrientation.localizedCompactLabel(isNaturalLandscape: Boolean, lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) {
        if (!isNaturalLandscape) {
            when (this) {
                ScreenOrientation.PORTRAIT -> "竖0°"
                ScreenOrientation.LANDSCAPE -> "左横90°"
                ScreenOrientation.REVERSE_PORTRAIT -> "倒180°"
                ScreenOrientation.REVERSE_LANDSCAPE -> "右横270°"
            }
        } else {
            when (this) {
                ScreenOrientation.PORTRAIT -> "横0°"
                ScreenOrientation.LANDSCAPE -> "竖90°"
                ScreenOrientation.REVERSE_PORTRAIT -> "反横180°"
                ScreenOrientation.REVERSE_LANDSCAPE -> "竖270°"
            }
        }
    } else {
        if (!isNaturalLandscape) {
            when (this) {
                ScreenOrientation.PORTRAIT -> "P 0°"
                ScreenOrientation.LANDSCAPE -> "L 90°"
                ScreenOrientation.REVERSE_PORTRAIT -> "Inv 180°"
                ScreenOrientation.REVERSE_LANDSCAPE -> "R 270°"
            }
        } else {
            when (this) {
                ScreenOrientation.PORTRAIT -> "L 0°"
                ScreenOrientation.LANDSCAPE -> "P 90°"
                ScreenOrientation.REVERSE_PORTRAIT -> "RL 180°"
                ScreenOrientation.REVERSE_LANDSCAPE -> "P 270°"
            }
        }
    }

fun DisplayFoldProfile.localizedLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) labelZh
    else when (this) {
        DisplayFoldProfile.OUTER_OR_SLAB -> "Cover"
        DisplayFoldProfile.INNER_UNFOLDED -> "Inner"
    }

fun DeviceFormFactor.localizedLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) labelZh
    else when (this) {
        DeviceFormFactor.SLAB_PHONE -> "Phone"
        DeviceFormFactor.FOLDABLE -> "Foldable"
        DeviceFormFactor.TABLET -> "Tablet"
    }

fun SensitivityProfile.localizedLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) labelZh
    else when (this) {
        SensitivityProfile.POWER_SAVER -> "Tier 1 · Eco"
        SensitivityProfile.BALANCED -> "Tier 2 · Balanced"
        SensitivityProfile.RESPONSIVE -> "Tier 3 · Smart"
        SensitivityProfile.ULTRA_RESPONSIVE -> "Tier 4 · Ultra"
        SensitivityProfile.EXTREME -> "Tier 5 · Max"
    }

fun SensitivityProfile.localizedShortLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) shortLabel
    else when (this) {
        SensitivityProfile.POWER_SAVER -> "Eco"
        SensitivityProfile.BALANCED -> "Steady"
        SensitivityProfile.RESPONSIVE -> "Smart"
        SensitivityProfile.ULTRA_RESPONSIVE -> "Ultra"
        SensitivityProfile.EXTREME -> "Max"
    }

fun SensitivityProfile.localizedDesc(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) descZh
    else when (this) {
        SensitivityProfile.POWER_SAVER ->
            "2s gyro sleep with 240ms batching and 3-frame dark fusion — eliminates low-value wakeups while keeping reliable accuracy."
        SensitivityProfile.BALANCED ->
            "20Hz responsive tracking with 4-frame dark fusion and 2.5s gyro sleep — minimizes redundant camera wakeups in daily use."
        SensitivityProfile.RESPONSIVE ->
            "Smooth full-scenario tracking (including side-lying gesture keep-alive) with 3s smart gyro sleep and anti-bounce filtering (Recommended)."
        SensitivityProfile.ULTRA_RESPONSIVE ->
            "Zero-batch instant sleep wake, 45s warm model keep-alive, and 950ms dark budget — razor-sharp response with lossless noise guards."
        SensitivityProfile.EXTREME ->
            "Continuous 20Hz 6DoF, foreground-priority 320px 4-way 3-model inference, and 5-frame dark fusion — zero compromises for peak responsiveness."
    }

fun DarkEnhancementMode.localizedLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) labelZh
    else when (this) {
        DarkEnhancementMode.DEEP_RESCUE -> "Deep Rescue (Recommended)"
        DarkEnhancementMode.LIGHT_BOOST_ONLY -> "Light Boost Only (Legacy)"
        DarkEnhancementMode.OFF -> "Off"
    }

fun DarkEnhancementMode.localizedDesc(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) descZh
    else when (this) {
        DarkEnhancementMode.DEEP_RESCUE ->
            "Auto-brightens dark/backlit scenes and engages single-frame denoise + multi-frame fusion before fallback (zero cost in good light)."
        DarkEnhancementMode.LIGHT_BOOST_ONLY ->
            "Applies lightweight single-frame brightening only, skipping deep denoise and multi-frame burst capture."
        DarkEnhancementMode.OFF ->
            "No low-light enhancement; follows your fallback policy immediately when too dark."
    }

fun CameraBusyPolicy.localizedLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) labelZh
    else when (this) {
        CameraBusyPolicy.YIELD_TO_SYSTEM -> "Yield to System (Recommended)"
        CameraBusyPolicy.KEEP_LAST_ORIENTATION -> "Keep Last Orientation"
    }

fun CameraBusyPolicy.localizedDesc(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) descZh
    else when (this) {
        CameraBusyPolicy.YIELD_TO_SYSTEM -> "Steps aside during selfies, video calls, or face unlock and resumes automatically"
        CameraBusyPolicy.KEEP_LAST_ORIENTATION -> "Holds your last detected orientation until the front camera is free"
    }

fun FallbackPolicy.localizedLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) labelZh
    else when (this) {
        FallbackPolicy.YIELD_TO_SYSTEM -> "Yield to System (Recommended)"
        FallbackPolicy.KEEP_CURRENT -> "Keep Current Orientation"
        FallbackPolicy.FALLBACK_TO_GRAVITY -> "Follow Gravity Sensor"
    }

fun FallbackPolicy.localizedDesc(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) descZh
    else when (this) {
        FallbackPolicy.YIELD_TO_SYSTEM -> "Lets Android handle rotation natively when dark or no face is visible"
        FallbackPolicy.KEEP_CURRENT -> "Keeps the current orientation locked when detection fails"
        FallbackPolicy.FALLBACK_TO_GRAVITY -> "Rotates according to the gravity sensor when detection fails"
    }

fun FallbackPolicy.localizedShortLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) {
        when (this) {
            FallbackPolicy.YIELD_TO_SYSTEM -> "交还系统"
            FallbackPolicy.KEEP_CURRENT -> "保持原向"
            FallbackPolicy.FALLBACK_TO_GRAVITY -> "跟随重力"
        }
    } else {
        when (this) {
            FallbackPolicy.YIELD_TO_SYSTEM -> "Yield"
            FallbackPolicy.KEEP_CURRENT -> "Hold"
            FallbackPolicy.FALLBACK_TO_GRAVITY -> "Gravity"
        }
    }

fun DarkEnhancementMode.localizedShortLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) {
        when (this) {
            DarkEnhancementMode.DEEP_RESCUE -> "暗光深度"
            DarkEnhancementMode.LIGHT_BOOST_ONLY -> "暗光轻量"
            DarkEnhancementMode.OFF -> "暗光关闭"
        }
    } else {
        when (this) {
            DarkEnhancementMode.DEEP_RESCUE -> "Dark:Deep"
            DarkEnhancementMode.LIGHT_BOOST_ONLY -> "Dark:Light"
            DarkEnhancementMode.OFF -> "Dark:Off"
        }
    }

fun PowerSaveModePolicy.localizedLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) labelZh
    else when (this) {
        PowerSaveModePolicy.SWITCH_TO_ECO -> "Switch to Eco Tier (Recommended)"
        PowerSaveModePolicy.PAUSE_GLOBAL -> "Pause Global Rotation"
        PowerSaveModePolicy.KEEP_UNCHANGED -> "Keep Current Tier"
    }

fun PowerSaveModePolicy.localizedShortLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) shortLabel
    else when (this) {
        PowerSaveModePolicy.SWITCH_TO_ECO -> "Eco Tier"
        PowerSaveModePolicy.PAUSE_GLOBAL -> "Pause Global"
        PowerSaveModePolicy.KEEP_UNCHANGED -> "Unchanged"
    }

fun PowerSaveModePolicy.localizedDesc(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) descZh
    else when (this) {
        PowerSaveModePolicy.SWITCH_TO_ECO -> "Temporarily steps down to Tier 1 Eco during Battery Saver and restores automatically"
        PowerSaveModePolicy.PAUSE_GLOBAL -> "Pauses global face rotation during Battery Saver while keeping per-app rules intact"
        PowerSaveModePolicy.KEEP_UNCHANGED -> "Does not adjust sensitivity when Battery Saver toggles"
    }

fun OuterRotationEngine.localizedLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) labelZh
    else when (this) {
        OuterRotationEngine.SYSTEM_COHERENT -> "Native System Channel (Recommended)"
        OuterRotationEngine.OVERLAY_APP_ONLY -> "In-App Overlay Force Lock (Advanced)"
    }

fun OuterRotationEngine.localizedDesc(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) descZh
    else when (this) {
        OuterRotationEngine.SYSTEM_COHERENT -> "No overlay window; keeps Home and Recents animations silky-native"
        OuterRotationEngine.OVERLAY_APP_ONLY -> "Overrides orientation-locked apps; auto-withdraws on Home and Recents"
    }

fun OuterLauncherRecentsPolicy.localizedLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) labelZh
    else when (this) {
        OuterLauncherRecentsPolicy.COHERENT_NATIVE -> "Portrait Home · Native Recents (Recommended)"
        OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY -> "Lock Home 0° · Follow App in Recents"
        OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS -> "Lock Both Home & Recents 0°"
        OuterLauncherRecentsPolicy.NO_PROTECTION -> "Follow Face Everywhere"
    }

fun OuterLauncherRecentsPolicy.localizedDesc(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) descZh
    else when (this) {
        OuterLauncherRecentsPolicy.COHERENT_NATIVE -> "Prevents gesture tearing in Recents while keeping Home natively portrait"
        OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY -> "Best for launchers that natively enable Home screen landscape"
        OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS -> "Forces upright portrait on both Home screen and Recents switcher"
        OuterLauncherRecentsPolicy.NO_PROTECTION -> "Home and Recents rotate alongside detected face orientation"
    }

fun InnerLauncherPolicy.localizedLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) labelZh
    else when (this) {
        InnerLauncherPolicy.ALLOW_ROTATE -> "Free Rotation on Home & Recents (Recommended)"
        InnerLauncherPolicy.LOCK_NATURAL -> "Lock Home & Recents to 0°"
    }

fun InnerLauncherPolicy.localizedDesc(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) descZh
    else when (this) {
        InnerLauncherPolicy.ALLOW_ROTATE -> "Matches native 4-way launcher & multitasking support on large screens"
        InnerLauncherPolicy.LOCK_NATURAL -> "Rotates inside apps only; resets upright when returning Home"
    }

fun AppRotationRule.localizedShortLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) shortLabel
    else when (this) {
        AppRotationRule.DEFAULT -> "Default"
        AppRotationRule.FOLLOW_ROTATEYES -> "Follow Rotateyes"
        AppRotationRule.SYSTEM_NATIVE -> "System Control"
        AppRotationRule.SYSTEM_AUTO_ROTATE -> "Gravity Sensor"
        AppRotationRule.LOCK_CURRENT -> "Lock Current"
        AppRotationRule.FORCE_PORTRAIT -> "Force Portrait"
        AppRotationRule.FORCE_LANDSCAPE_LEFT -> "Force Land. Left"
        AppRotationRule.FORCE_REVERSE_PORTRAIT -> "Force Inverted"
        AppRotationRule.FORCE_LANDSCAPE_RIGHT -> "Force Land. Right"
    }

fun ServiceState.localizedLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) labelZh
    else when (this) {
        ServiceState.STOPPED -> "Stopped"
        ServiceState.IDLE_MONITORING -> "Monitoring"
        ServiceState.PAUSED_SCREEN_OFF -> "Screen Off"
        ServiceState.DEBOUNCING -> "Settling"
        ServiceState.CAPTURING -> "Capturing"
        ServiceState.INFERRING -> "Analyzing"
        ServiceState.COOLDOWN -> "Cooldown"
        ServiceState.RECHECKING -> "Rechecking"
        ServiceState.DEGRADED -> "Paused"
    }

fun TriggerReason.localizedLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) labelZh
    else when (this) {
        TriggerReason.SERVICE_STARTED -> "Service Started"
        TriggerReason.GRAVITY_CHANGE -> "Gravity Shift"
        TriggerReason.POSTURE_SETTLED -> "Posture Settled"
        TriggerReason.PITCH_NUDGE -> "Tilt-Up Nudge"
        TriggerReason.POST_SETTLE_CONFIRM -> "Settle Confirm"
        TriggerReason.POST_SETTLE_RETRY -> "Auto Retry"
        TriggerReason.FOLD_STATE_CHANGED -> "Fold Transition"
        TriggerReason.CAMERA_RELEASED_RECHECK -> "Camera Released"
        TriggerReason.UNLOCK_RECHECK -> "Screen Unlock"
        TriggerReason.MANUAL_TILE -> "Quick Tile"
        TriggerReason.MANUAL_NOTIFICATION -> "Notification"
        TriggerReason.MANUAL_DEBUG -> "Diagnostic Capture"
        TriggerReason.APP_RULE -> "App Rule"
    }

fun A11yPowerMode.localizedShortLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) shortLabelZh
    else when (this) {
        A11yPowerMode.OFF -> "Off"
        A11yPowerMode.SCREEN_OFF_SILENT -> "Sleep"
        A11yPowerMode.IDLE_MINIMAL -> "Idle"
        A11yPowerMode.NORMAL_APP_GATED -> "Gated"
        A11yPowerMode.FULL_WATCH -> "Full"
    }

fun EffectiveForegroundOverride.localizedShortLabel(
    isNaturalLandscape: Boolean,
    lang: ResolvedLanguage
): String = if (lang == ResolvedLanguage.ZH) {
    shortLabelZh(isNaturalLandscape)
} else {
    when (this) {
        EffectiveForegroundOverride.None -> ""
        EffectiveForegroundOverride.LauncherWithdrawOverlayOnly -> "Home Coherent"
        EffectiveForegroundOverride.LauncherNaturalLock -> "Home Locked 0°"
        EffectiveForegroundOverride.SystemNative -> "App-Rule Standby"
        EffectiveForegroundOverride.ForceSystemControl -> "System Control"
        EffectiveForegroundOverride.ForceSystemAutoRotate -> "Gravity Sensor"
        EffectiveForegroundOverride.LockCurrent -> "Locked Current"
        is EffectiveForegroundOverride.ForceFixed -> "Fixed ${orientation.localizedShortLabel(isNaturalLandscape, lang)}"
    }
}

fun EffectiveForegroundOverride.localizedCompactHudLabel(
    isNaturalLandscape: Boolean,
    lang: ResolvedLanguage
): String = if (lang == ResolvedLanguage.ZH) {
    when (this) {
        EffectiveForegroundOverride.None -> ""
        EffectiveForegroundOverride.LauncherWithdrawOverlayOnly -> "桌面连贯"
        EffectiveForegroundOverride.LauncherNaturalLock -> "桌面锁0°"
        EffectiveForegroundOverride.SystemNative -> "按应用待命"
        EffectiveForegroundOverride.ForceSystemControl -> "依系统控制"
        EffectiveForegroundOverride.ForceSystemAutoRotate -> "依重力传感"
        EffectiveForegroundOverride.LockCurrent -> "规则锁当前"
        is EffectiveForegroundOverride.ForceFixed -> "固定${orientation.localizedCompactLabel(isNaturalLandscape, lang)}"
    }
} else {
    when (this) {
        EffectiveForegroundOverride.None -> ""
        EffectiveForegroundOverride.LauncherWithdrawOverlayOnly -> "Home Native"
        EffectiveForegroundOverride.LauncherNaturalLock -> "Home 0°"
        EffectiveForegroundOverride.SystemNative -> "Rules Only"
        EffectiveForegroundOverride.ForceSystemControl -> "Sys Control"
        EffectiveForegroundOverride.ForceSystemAutoRotate -> "Gravity"
        EffectiveForegroundOverride.LockCurrent -> "Locked"
        is EffectiveForegroundOverride.ForceFixed -> "Fix ${orientation.localizedCompactLabel(isNaturalLandscape, lang)}"
    }
}

fun EffectiveForegroundOverride.localizedControlLabel(
    orientation: ScreenOrientation,
    isNaturalLandscape: Boolean,
    yielded: Boolean,
    passThrough: Boolean,
    lang: ResolvedLanguage
): String = if (lang == ResolvedLanguage.ZH) {
    controlLabel(orientation, isNaturalLandscape, yielded, passThrough)
} else {
    when {
        this != EffectiveForegroundOverride.None -> localizedShortLabel(isNaturalLandscape, lang)
        yielded -> "System Control"
        passThrough -> "${orientation.localizedShortLabel(isNaturalLandscape, lang)} · Native Pass"
        else -> orientation.localizedShortLabel(isNaturalLandscape, lang)
    }
}

fun AppSettings.localizedRotationSummary(formFactor: DeviceFormFactor, lang: ResolvedLanguage): String {
    if (lang == ResolvedLanguage.ZH) {
        val inner = when (innerLauncherPolicy) {
            InnerLauncherPolicy.ALLOW_ROTATE -> "桌面自由旋转"
            InnerLauncherPolicy.LOCK_NATURAL -> "桌面与多任务回正"
        }
        val outer = when (outerRotationEngine) {
            OuterRotationEngine.SYSTEM_COHERENT -> "系统旋转"
            OuterRotationEngine.OVERLAY_APP_ONLY -> "悬浮窗锁定"
        }
        val launcher = when (outerLauncherPolicy) {
            OuterLauncherRecentsPolicy.COHERENT_NATIVE -> "桌面原生竖屏"
            OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY -> "仅桌面锁定竖屏"
            OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS -> "桌面与多任务锁定竖屏"
            OuterLauncherRecentsPolicy.NO_PROTECTION -> "桌面跟随识别"
        }
        return when (formFactor) {
            DeviceFormFactor.FOLDABLE -> "内屏$inner · 外屏$outer，$launcher"
            DeviceFormFactor.TABLET -> inner
            DeviceFormFactor.SLAB_PHONE -> "$outer · $launcher"
        }
    }
    val inner = when (innerLauncherPolicy) {
        InnerLauncherPolicy.ALLOW_ROTATE -> "Free Home"
        InnerLauncherPolicy.LOCK_NATURAL -> "Lock Home 0°"
    }
    val outer = when (outerRotationEngine) {
        OuterRotationEngine.SYSTEM_COHERENT -> "Native"
        OuterRotationEngine.OVERLAY_APP_ONLY -> "Overlay Lock"
    }
    val launcher = when (outerLauncherPolicy) {
        OuterLauncherRecentsPolicy.COHERENT_NATIVE -> "Portrait Home"
        OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY -> "Home 0°"
        OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS -> "Home & Recents 0°"
        OuterLauncherRecentsPolicy.NO_PROTECTION -> "Follow Face"
    }
    return when (formFactor) {
        DeviceFormFactor.FOLDABLE -> "Inner $inner · Cover $outer, $launcher"
        DeviceFormFactor.TABLET -> inner
        DeviceFormFactor.SLAB_PHONE -> "$outer · $launcher"
    }
}

fun AppSettings.localizedFallbackSummary(lang: ResolvedLanguage): String {
    if (lang == ResolvedLanguage.ZH) {
        val busy = when (cameraBusyPolicy) {
            CameraBusyPolicy.YIELD_TO_SYSTEM -> "交给系统"
            CameraBusyPolicy.KEEP_LAST_ORIENTATION -> "保持方向"
        }
        val failed = when (fallbackPolicy) {
            FallbackPolicy.YIELD_TO_SYSTEM -> "交给系统"
            FallbackPolicy.KEEP_CURRENT -> "保持方向"
            FallbackPolicy.FALLBACK_TO_GRAVITY -> "跟随重力"
        }
        return "占用时$busy · 识别失败时$failed"
    }
    val busy = when (cameraBusyPolicy) {
        CameraBusyPolicy.YIELD_TO_SYSTEM -> "Yield"
        CameraBusyPolicy.KEEP_LAST_ORIENTATION -> "Hold"
    }
    val failed = when (fallbackPolicy) {
        FallbackPolicy.YIELD_TO_SYSTEM -> "Yield"
        FallbackPolicy.KEEP_CURRENT -> "Hold"
        FallbackPolicy.FALLBACK_TO_GRAVITY -> "Gravity"
    }
    return "Busy: $busy · Fallback: $failed"
}

internal fun RuleMode.localizedLabel(lang: ResolvedLanguage): String =
    if (lang == ResolvedLanguage.ZH) label
    else when (this) {
        RuleMode.NONE -> "None"
        RuleMode.DYNAMIC -> "Dynamic"
        RuleMode.FIXED -> "Fixed"
    }

internal fun RuleSelection.localizedPreview(screen: DisplayFoldProfile?, lang: ResolvedLanguage): String {
    if (lang == ResolvedLanguage.ZH) return preview(screen)
    return when (val choice = rule) {
        null -> if (mode == RuleMode.FIXED) "Choose a fixed orientation." else "Choose a rotation mode."
        AppRotationRule.DEFAULT -> ""
        AppRotationRule.LOCK_CURRENT -> "Legacy lock stays active. Pick a new mode or select None to remove."
        AppRotationRule.FOLLOW_ROTATEYES -> {
            val where = when (screen) {
                DisplayFoldProfile.OUTER_OR_SLAB -> " on the Cover screen"
                DisplayFoldProfile.INNER_UNFOLDED -> " on the Inner screen"
                null -> ""
            }
            "Requires Camera & Overlay. Uses face orientation only for this app$where (works even with Global off)."
        }
        AppRotationRule.SYSTEM_NATIVE ->
            "Requires Overlay. Enforces your Control Center's live auto-rotate or lock state, overriding app locks."
        AppRotationRule.SYSTEM_AUTO_ROTATE ->
            "Requires Overlay. Forces 4-way gravity rotation regardless of Control Center lock or app locks."
        else -> "Requires Overlay. Forces ${choice.localizedShortLabel(lang)} throughout this app."
    }
}

internal fun AppScreenRules.localizedSummary(
    foldable: Boolean,
    profile: DisplayFoldProfile,
    lang: ResolvedLanguage
): String {
    if (lang == ResolvedLanguage.ZH) return summary(foldable, profile)
    fun label(rule: AppRotationRule) = when (rule) {
        AppRotationRule.DEFAULT -> "None"
        AppRotationRule.LOCK_CURRENT -> "Legacy · Lock"
        else -> rule.localizedShortLabel(lang)
    }
    return if (foldable) "Cover ${label(outer)} · Inner ${label(inner)}" else label(ruleFor(profile))
}

internal fun RecentRuleResult.Companion.fromLocalized(
    trace: RuleTrace,
    apps: List<RuleApp>,
    lang: ResolvedLanguage
): RecentRuleResult? {
    if (lang == ResolvedLanguage.ZH) return from(trace, apps)
    val outcome = when (trace.status) {
        RuleStatus.NONE -> return null
        RuleStatus.PENDING -> "Confirming orientation"
        RuleStatus.MATCHED -> "Orientation matched"
        RuleStatus.WRONG_DIRECTION -> "Orientation mismatch"
        RuleStatus.BACKEND_MISMATCH -> "Matched, lock issue"
        RuleStatus.MISSING_PERMISSION -> "Missing permission"
        RuleStatus.OUT_OF_SCOPE -> "Not configured on this screen"
        RuleStatus.GRAVITY -> "Gravity Sensor"
        RuleStatus.SYSTEM -> "System Control"
        RuleStatus.ROTATEYES -> "Follow Rotateyes"
        RuleStatus.INACTIVE -> "Per-app detection inactive"
        RuleStatus.KEEP_CURRENT -> "Holding current orientation"
    }
    val label = apps.firstOrNull { it.packageName == trace.packageName }
        ?.label?.takeUnless { it == trace.packageName || it.isBlank() }
        ?: EnStrings.rulesRecentAppFallback
    return RecentRuleResult(label, outcome, trace.status)
}

fun ProbeReport.localizedDecisionSummary(lang: ResolvedLanguage): String {
    if (lang == ResolvedLanguage.ZH) return decisionSummary
    val natLand = isNaturalLandscape
    return when (val o = outcome) {
        is ProbeOutcome.FaceMatched -> {
            val ori = o.orientation.localizedShortLabel(natLand, lang)
            val roll = "%+.0f°".format(java.util.Locale.US, o.residualRollDeg)
            val fused = "%.2f".format(java.util.Locale.US, o.fusedScore)
            if (triggerReason == TriggerReason.MANUAL_DEBUG) {
                "Diagnostic match: $ori (Fused $fused, Roll $roll)"
            } else if (yieldedToSystem) {
                "Matched $ori ($fused) · Yielded to system"
            } else {
                "Face matched: $ori (Fused $fused, Roll $roll)"
            }
        }
        is ProbeOutcome.InRollDeadzone -> {
            val ori = o.candidateOrientation.localizedShortLabel(natLand, lang)
            val roll = "%+.0f°".format(java.util.Locale.US, o.residualRollDeg)
            "Tilt deadzone near $ori (Roll $roll) — holding orientation"
        }
        is ProbeOutcome.Ambiguous180 -> {
            val best = o.bestOrientation.localizedShortLabel(natLand, lang)
            "180° ambiguity around $best (${"%.2f".format(java.util.Locale.US, o.bestFusedScore)} vs ${"%.2f".format(java.util.Locale.US, o.oppositeFusedScore)})"
        }
        is ProbeOutcome.DisallowedOrientation -> {
            val ori = o.detectedOrientation.localizedShortLabel(natLand, lang)
            "Detected $ori (disabled in settings)"
        }
        is ProbeOutcome.NoFaceFound -> if (o.isDark) {
            "No face detected in low light (Y=${"%.0f".format(java.util.Locale.US, meanLuma)})"
        } else {
            "No face detected in frame"
        }
        is ProbeOutcome.Skipped -> {
            val translated = localizeBackendDiagnosticText(o.reason, lang)
            if (translated.startsWith("Low-light upright rescue") ||
                translated.startsWith("Front camera busy") ||
                translated.startsWith("Skipped")
            ) {
                translated
            } else {
                "Probe skipped: $translated"
            }
        }
        is ProbeOutcome.Failed -> "Capture failed: ${localizeBackendDiagnosticText(o.error, lang)}"
    }
}

private val BACKEND_DIAG_REPLACEMENTS: List<Pair<String, String>> = listOf(
    // Upright rescue & camera busy skip reasons
    "暗光低置信度防烂尾兜底：重力连续确认直立（倾角 " to "Low-light upright rescue: gravity confirmed upright (tilt ",
    "），零前摄自动回正至 " to "), auto-aligned without camera to ",
    "前摄正被其他应用占用（自拍/刷脸/通话），已避让并交还系统原生控制" to "Front camera busy (selfie/face-auth/call), yielded to system",
    "前摄正被其他应用占用（自拍/刷脸/通话），已避让并保持 " to "Front camera busy (selfie/face-auth/call), holding ",
    "前摄正被其他应用占用，已避让" to "Front camera busy, skipped",
    "锁屏状态，避免与人脸解锁冲突" to "Lockscreen active, avoiding face-unlock conflict",
    "等待相机权限，跳过探测" to "Waiting for camera permission",
    "屏幕已熄灭，跳过探测" to "Screen off",
    "前摄抓拍或识别超时，已自动恢复" to "Front camera capture or inference timed out (auto-recovered)",
    // Probe pipeline / camera / detector failures
    "未检测到可用的前置摄像头" to "No available front camera detected",
    "离线视觉模型初始化失败" to "Offline vision model initialization failed",
    "前摄图像无效或离线视觉处理失败" to "Invalid front camera frame or offline vision processing error",
    "离线视觉旋转推理失败" to "Offline vision rotated inference failed",
    "离线视觉模型输出无效" to "Invalid offline vision model output",
    "前摄 YUV 图像布局无效" to "Invalid front camera YUV image layout",
    "暗光补拍未及时返回图像" to "Dark-rescue burst returned no image in time",
    "暗光补拍预算已用尽" to "Dark-rescue burst budget exhausted",
    "无法获取前摄输出尺寸" to "Could not query front camera output sizes",
    "未找到前置摄像头" to "Front camera not found",
    "前摄帧回调线程已退出" to "Front camera callback thread exited",
    "Camera2 会话配置失败" to "Camera2 session configuration failed",
    "Camera2 会话已中断" to "Camera2 session interrupted",
    "Camera2 拍摄序列已中止" to "Camera2 capture sequence aborted",
    "前摄打开失败" to "Failed to open front camera",
    "前摄抓拍超时" to "Front camera capture timed out",
    "前摄抓拍失败" to "Front camera capture failed",
    "前摄已关闭" to "Front camera closed",
    "前摄已断开" to "Front camera disconnected",
    // Window / accessibility diagnostics
    "尚未感知到窗口切换" to "No window transition observed yet",
    "已收 " to "Received ",
    " 条事件，待切换（最近: " to " events, awaiting switch (latest: ",
    "普通应用（纯横屏）" to "App (landscape-only)",
    "普通应用（声明竖屏）" to "App (portrait-declared)",
    "普通应用" to "App",
    "系统多任务" to "Recents",
    "系统桌面" to "Home",
    "（纯横屏）" to " (landscape-only)",
    "（声明竖屏）" to " (portrait-declared)",
    "忽略" to "Ignored",
    "未运行" to "Not running",
    // Rule traces & FixedRotationCheck & Overlay status
    "尚无规则触发" to "No per-app rule triggered yet",
    "已请求固定 " to "Requested fixed ",
    "，等待屏幕反馈" to ", awaiting display feedback",
    "依据重力传感器缺少悬浮窗与系统设置权限" to "Gravity Sensor rule missing Overlay & Modify System Settings",
    "依据重力传感器缺少悬浮窗权限（仅尝试系统自动旋转）" to "Gravity Sensor rule missing Overlay (system auto-rotate fallback)",
    "依据重力传感器（悬浮窗四向强控）" to "Gravity Sensor (4-way overlay active)",
    "依据系统控制中心缺少悬浮窗权限（仅沿用原生）" to "System Control rule missing Overlay (native fallback)",
    "依据系统控制中心缺少悬浮窗权限" to "System Control rule missing Overlay",
    "自动旋转开 · 悬浮窗四向强控" to "Auto-rotate ON · 4-way overlay",
    "悬浮窗跟随控制中心" to "Overlay mirrors Control Center",
    "依据系统控制中心（" to "System Control (",
    "已锁 " to "Locked ",
    " · 悬浮窗强控" to " · Overlay active",
    "应用规则(依据 Rotateyes)：需启动智能旋转服务" to "App Rule (Rotateyes): start Smart Rotation service",
    "应用规则(依据 Rotateyes)：已由人脸识别强控接管" to "App Rule (Rotateyes): active face-forced lock",
    "旧版规则(保持当前)：已忽略" to "Legacy Rule (Hold): ignored",
    "应用规则(保持当前)：已维持原有方向" to "App Rule (Hold): keeping current orientation",
    "当前屏幕无配置" to "Not configured on this screen",
    "依据 Rotateyes（悬浮窗强控）" to "Follow Rotateyes (overlay active)",
    "依据 Rotateyes 缺少悬浮窗权限（受限应用可能拒绝旋转）" to "Follow Rotateyes missing Overlay (locked apps may resist)",
    "依据 Rotateyes（等待前台窗口确认）" to "Follow Rotateyes (awaiting window confirmation)",
    "按应用识别未就绪，请检查相机、方向控制权限和服务状态" to "Per-app face control not ready; check camera, rotation permission & service",
    "独立规则跳过（缺少悬浮窗/系统设置权限）" to "Standalone rule skipped (missing Overlay / Modify System Settings)",
    "独立规则(纯锁定 " to "Standalone rule (locked ",
    "缺少方向控制权限" to "Missing rotation permission",
    "屏幕方向未匹配" to "Display orientation mismatch",
    "系统锁定值被改写" to "System lock overwritten",
    "悬浮窗未就绪" to "Overlay not ready",
    "方向已匹配" to "Orientation matched",
    "无系统写权限" to "No WRITE_SETTINGS",
    "无悬浮窗权限" to "No Overlay perm",
    "悬浮窗已挂载" to "Overlay attached",
    "悬浮窗已更新" to "Overlay updated",
    "悬浮窗已请求" to "Overlay requested",
    "悬浮窗挂载失败" to "Overlay attach failed",
    "未挂载" to "Not attached",
    "目标 " to "Target ",
    "实际 " to "Actual ",
    // Auto-recovery & trampoline traces
    "尚无自启恢复记录" to "No autostart recovery record yet",
    "屏幕未解锁，等待解锁后自动拉起" to "Screen locked; waiting for unlock to recover",
    "尝试经无障碍通道 弹出无感跳板" to "Attempting silent recovery trampoline via Accessibility",
    "尝试经常规通道 弹出无感跳板" to "Attempting silent recovery trampoline via standard channel",
    "尝试经无障碍通道弹出无感跳板" to "Attempting silent recovery trampoline via Accessibility",
    "尝试经常规通道弹出无感跳板" to "Attempting silent recovery trampoline via standard channel",
    "后台跳板抛出异常，已发送一键恢复通知" to "Background trampoline threw an exception; sent 1-tap recovery notice",
    "后台跳板抛出异常" to "Background trampoline threw an exception",
    "澎湃 OS 拦截了后台跳板（未开启「后台弹出界面」）" to "HyperOS blocked background trampoline (enable \"Display pop-up windows while running in the background\")",
    "系统拦截或延迟了后台跳板，请检查「后台弹出界面」与通知" to "System blocked or delayed background trampoline; check background pop-up & notification settings",
    "核心服务启动失败" to "Core service failed to start",
    "无感跳板已弹出，正在前台启动核心服务…" to "Recovery trampoline launched; starting core service in foreground…",
    "自启成功：核心服务已在前台就绪" to "Auto-recovery succeeded: core service running",
    "跳板启动超时或被系统拒绝" to "Trampoline start timed out or was denied by OS",
    "，已发出恢复通知" to ", recovery notice sent",
    "，已发送一键恢复通知" to ", 1-tap recovery notice sent",
    "未知原因" to "unknown reason",
    // Display fold profiles & orientations (longest first)
    "内屏展开" to "Unfolded Inner",
    "外屏 / 直板" to "Cover / Standard",
    "外屏/直板" to "Cover / Standard",
    "倒置竖屏" to "Rev. Portrait",
    "倒置横屏" to "Rev. Landscape",
    "反向横屏" to "Landscape R",
    "反向竖屏" to "Rev. Portrait",
    "正向竖屏" to "Portrait",
    "正向横屏" to "Landscape",
    "自然横屏" to "Nat. Landscape",
    "左横屏" to "Landscape L",
    "右横屏" to "Landscape R",
    "竖屏" to "Portrait",
    "横屏" to "Landscape",
    "服务未启动" to "Service not running"
)

/**
 * Translates backend-generated Chinese diagnostic/error/trace strings into crisp English when
 * [lang] is [ResolvedLanguage.EN], ensuring zero CJK leaks even across live language switches.
 */
fun localizeBackendDiagnosticText(raw: String, lang: ResolvedLanguage): String {
    if (lang == ResolvedLanguage.ZH || raw.isEmpty()) return raw
    var hasCjk = false
    for (ch in raw) {
        if (ch in '\u4E00'..'\u9FFF' || ch in '\u3000'..'\u303F' || ch in '\uFF00'..'\uFFEF') {
            hasCjk = true
            break
        }
    }
    if (!hasCjk) return raw
    var text = raw
    for ((zh, en) in BACKEND_DIAG_REPLACEMENTS) {
        if (text.contains(zh)) {
            text = text.replace(zh, en)
        }
    }
    text = text
        .replace("（", " (")
        .replace("）", ")")
        .replace("，", ", ")
        .replace("：", ": ")
        .replace("「", "\"")
        .replace("」", "\"")
        .replace("  (", " (")
        .replace(" ,", ",")
        .trim()
    return text
}

fun AppLanguage.endonymLabel(strings: UiStrings): String = when (this) {
    AppLanguage.SYSTEM -> strings.languageSystemOption
    AppLanguage.ZH_CN -> "简体中文"
    AppLanguage.EN -> "English"
}
