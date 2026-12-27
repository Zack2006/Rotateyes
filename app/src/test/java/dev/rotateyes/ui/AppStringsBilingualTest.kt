// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.model.AppLanguage
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.CameraBusyPolicy
import dev.rotateyes.core.model.DarkEnhancementMode
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.PowerSaveModePolicy
import dev.rotateyes.core.model.ResolvedLanguage
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.rotation.RuleStatus
import dev.rotateyes.rotation.RuleTrace
import dev.rotateyes.service.A11yPowerMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class AppStringsBilingualTest {

    private val cjkRegex = Regex("[\\u4E00-\\u9FFF]")

    @Test
    fun localeResolution_handlesSystemZhAndEnDeterministically() {
        assertEquals(ResolvedLanguage.ZH, AppLocaleHelper.resolveLanguage(AppLanguage.SYSTEM, Locale.SIMPLIFIED_CHINESE))
        assertEquals(ResolvedLanguage.ZH, AppLocaleHelper.resolveLanguage(AppLanguage.SYSTEM, Locale.TRADITIONAL_CHINESE))
        assertEquals(ResolvedLanguage.EN, AppLocaleHelper.resolveLanguage(AppLanguage.SYSTEM, Locale.US))
        assertEquals(ResolvedLanguage.EN, AppLocaleHelper.resolveLanguage(AppLanguage.SYSTEM, Locale.JAPAN))
        assertEquals(ResolvedLanguage.ZH, AppLocaleHelper.resolveLanguage(AppLanguage.ZH_CN, Locale.US))
        assertEquals(ResolvedLanguage.EN, AppLocaleHelper.resolveLanguage(AppLanguage.EN, Locale.SIMPLIFIED_CHINESE))
    }

    @Test
    fun enStrings_allStaticFieldsAreNonBlankAndContainZeroUnexpectedCjk() {
        val allowedDualScriptGetters = setOf("getLanguageSectionTitle")
        var checkedCount = 0
        for (method in UiStrings::class.java.declaredMethods) {
            if (method.parameterCount != 0 || method.returnType != String::class.java) continue
            val zhVal = method.invoke(ZhStrings) as String
            val enVal = method.invoke(EnStrings) as String
            assertTrue("ZhStrings.${method.name} must not be blank", zhVal.isNotBlank())
            assertTrue("EnStrings.${method.name} must not be blank", enVal.isNotBlank())
            if (method.name !in allowedDualScriptGetters) {
                assertFalse(
                    "EnStrings.${method.name} leaked CJK characters: $enVal",
                    cjkRegex.containsMatchIn(enVal)
                )
            }
            checkedCount++
        }
        assertTrue("Expected at least 150 static string properties, found $checkedCount", checkedCount >= 150)
        assertTrue(ZhStrings.languageSectionTitle.contains("Language"))
        assertTrue(EnStrings.languageSectionTitle.contains("语言"))
    }

    @Test
    fun allModelEnums_haveCompleteNonBlankZhAndEnTranslationsWithZeroEnglishCjkLeak() {
        val langs = listOf(ResolvedLanguage.ZH, ResolvedLanguage.EN)
        for (lang in langs) {
            for (ori in ScreenOrientation.entries) {
                for (natLand in listOf(false, true)) {
                    val s = ori.localizedShortLabel(natLand, lang)
                    val c = ori.localizedCompactLabel(natLand, lang)
                    assertTrue(s.isNotBlank() && c.isNotBlank())
                    if (lang == ResolvedLanguage.EN) {
                        assertFalse(cjkRegex.containsMatchIn(s))
                        assertFalse(cjkRegex.containsMatchIn(c))
                    }
                }
            }
            for (tier in SensitivityProfile.entries) {
                val lbl = tier.localizedLabel(lang)
                val shortLbl = tier.localizedShortLabel(lang)
                val desc = tier.localizedDesc(lang)
                assertTrue(lbl.isNotBlank() && shortLbl.isNotBlank() && desc.isNotBlank())
                if (lang == ResolvedLanguage.EN) {
                    assertFalse("Leaked CJK in tier $tier label: $lbl", cjkRegex.containsMatchIn(lbl))
                    assertFalse("Leaked CJK in tier $tier short: $shortLbl", cjkRegex.containsMatchIn(shortLbl))
                    assertFalse("Leaked CJK in tier $tier desc: $desc", cjkRegex.containsMatchIn(desc))
                }
            }
            for (mode in DarkEnhancementMode.entries) {
                val lbl = mode.localizedLabel(lang)
                val desc = mode.localizedDesc(lang)
                val short = mode.localizedShortLabel(lang)
                assertTrue(lbl.isNotBlank() && desc.isNotBlank() && short.isNotBlank())
                if (lang == ResolvedLanguage.EN) {
                    assertFalse(cjkRegex.containsMatchIn(lbl) || cjkRegex.containsMatchIn(desc) || cjkRegex.containsMatchIn(short))
                }
            }
            for (policy in CameraBusyPolicy.entries) {
                assertTrue(policy.localizedLabel(lang).isNotBlank() && policy.localizedDesc(lang).isNotBlank())
                if (lang == ResolvedLanguage.EN) {
                    assertFalse(cjkRegex.containsMatchIn(policy.localizedLabel(lang)))
                    assertFalse(cjkRegex.containsMatchIn(policy.localizedDesc(lang)))
                }
            }
            for (policy in FallbackPolicy.entries) {
                assertTrue(policy.localizedLabel(lang).isNotBlank() && policy.localizedDesc(lang).isNotBlank())
                if (lang == ResolvedLanguage.EN) {
                    assertFalse(cjkRegex.containsMatchIn(policy.localizedLabel(lang)))
                    assertFalse(cjkRegex.containsMatchIn(policy.localizedDesc(lang)))
                    assertFalse(cjkRegex.containsMatchIn(policy.localizedShortLabel(lang)))
                }
            }
            for (policy in PowerSaveModePolicy.entries) {
                assertTrue(policy.localizedLabel(lang).isNotBlank() && policy.localizedDesc(lang).isNotBlank())
                if (lang == ResolvedLanguage.EN) {
                    assertFalse(cjkRegex.containsMatchIn(policy.localizedLabel(lang)))
                    assertFalse(cjkRegex.containsMatchIn(policy.localizedShortLabel(lang)))
                    assertFalse(cjkRegex.containsMatchIn(policy.localizedDesc(lang)))
                }
            }
            for (engine in OuterRotationEngine.entries) {
                assertTrue(engine.localizedLabel(lang).isNotBlank() && engine.localizedDesc(lang).isNotBlank())
                if (lang == ResolvedLanguage.EN) {
                    assertFalse(cjkRegex.containsMatchIn(engine.localizedLabel(lang)))
                    assertFalse(cjkRegex.containsMatchIn(engine.localizedDesc(lang)))
                }
            }
            for (policy in OuterLauncherRecentsPolicy.entries) {
                assertTrue(policy.localizedLabel(lang).isNotBlank() && policy.localizedDesc(lang).isNotBlank())
                if (lang == ResolvedLanguage.EN) {
                    assertFalse(cjkRegex.containsMatchIn(policy.localizedLabel(lang)))
                    assertFalse(cjkRegex.containsMatchIn(policy.localizedDesc(lang)))
                }
            }
            for (policy in InnerLauncherPolicy.entries) {
                assertTrue(policy.localizedLabel(lang).isNotBlank() && policy.localizedDesc(lang).isNotBlank())
                if (lang == ResolvedLanguage.EN) {
                    assertFalse(cjkRegex.containsMatchIn(policy.localizedLabel(lang)))
                    assertFalse(cjkRegex.containsMatchIn(policy.localizedDesc(lang)))
                }
            }
            for (rule in AppRotationRule.entries) {
                val s = rule.localizedShortLabel(lang)
                assertTrue(s.isNotBlank())
                if (lang == ResolvedLanguage.EN) assertFalse(cjkRegex.containsMatchIn(s))
            }
            for (state in ServiceState.entries) {
                val s = state.localizedLabel(lang)
                assertTrue(s.isNotBlank())
                if (lang == ResolvedLanguage.EN) assertFalse(cjkRegex.containsMatchIn(s))
            }
            for (reason in TriggerReason.entries) {
                val s = reason.localizedLabel(lang)
                assertTrue(s.isNotBlank())
                if (lang == ResolvedLanguage.EN) assertFalse(cjkRegex.containsMatchIn(s))
            }
            for (mode in A11yPowerMode.entries) {
                val s = mode.localizedShortLabel(lang)
                assertTrue(s.isNotBlank())
                if (lang == ResolvedLanguage.EN) assertFalse(cjkRegex.containsMatchIn(s))
            }
            for (ff in DeviceFormFactor.entries) {
                val summary = AppSettings().localizedRotationSummary(ff, lang)
                assertTrue(summary.isNotBlank())
                if (lang == ResolvedLanguage.EN) assertFalse(cjkRegex.containsMatchIn(summary))
            }
            val fallbackSummary = AppSettings().localizedFallbackSummary(lang)
            assertTrue(fallbackSummary.isNotBlank())
            if (lang == ResolvedLanguage.EN) assertFalse(cjkRegex.containsMatchIn(fallbackSummary))

            for (profile in DisplayFoldProfile.entries) {
                val s = AppScreenRules(AppRotationRule.FOLLOW_ROTATEYES, AppRotationRule.SYSTEM_NATIVE)
                    .localizedSummary(foldable = true, profile = profile, lang = lang)
                assertTrue(s.isNotBlank())
                if (lang == ResolvedLanguage.EN) assertFalse(cjkRegex.containsMatchIn(s))
            }
            for (status in RuleStatus.entries) {
                val r = RecentRuleResult.fromLocalized(RuleTrace("com.example.app", status, "detail"), emptyList(), lang)
                if (status != RuleStatus.NONE) {
                    assertTrue(r != null && r.outcome.isNotBlank())
                    if (lang == ResolvedLanguage.EN) {
                        assertFalse(cjkRegex.containsMatchIn(r!!.outcome))
                        assertFalse(cjkRegex.containsMatchIn(r.app))
                    }
                }
            }
            val overrides = listOf(
                EffectiveForegroundOverride.None,
                EffectiveForegroundOverride.LauncherWithdrawOverlayOnly,
                EffectiveForegroundOverride.LauncherNaturalLock,
                EffectiveForegroundOverride.SystemNative,
                EffectiveForegroundOverride.ForceSystemControl,
                EffectiveForegroundOverride.ForceSystemAutoRotate,
                EffectiveForegroundOverride.LockCurrent,
                EffectiveForegroundOverride.ForceFixed(ScreenOrientation.LANDSCAPE)
            )
            for (ov in overrides) {
                val ctrl = ov.localizedControlLabel(ScreenOrientation.PORTRAIT, false, false, false, lang)
                assertTrue(ctrl.isNotBlank())
                if (lang == ResolvedLanguage.EN) assertFalse(cjkRegex.containsMatchIn(ctrl))
            }
        }
    }

    @Test
    fun preservedCanonicalTermsMatchProductDecisions() {
        assertEquals("极致", SensitivityProfile.ULTRA_RESPONSIVE.localizedShortLabel(ResolvedLanguage.ZH))
        assertEquals("满血", SensitivityProfile.EXTREME.localizedShortLabel(ResolvedLanguage.ZH))
        assertEquals("Ultra", SensitivityProfile.ULTRA_RESPONSIVE.localizedShortLabel(ResolvedLanguage.EN))
        assertEquals("Max", SensitivityProfile.EXTREME.localizedShortLabel(ResolvedLanguage.EN))
        assertEquals("Follow Rotateyes", AppRotationRule.FOLLOW_ROTATEYES.localizedShortLabel(ResolvedLanguage.EN))
        assertEquals("System Control", AppRotationRule.SYSTEM_NATIVE.localizedShortLabel(ResolvedLanguage.EN))
        assertEquals("Gravity Sensor", AppRotationRule.SYSTEM_AUTO_ROTATE.localizedShortLabel(ResolvedLanguage.EN))
        assertEquals("简体中文", AppLanguage.ZH_CN.endonymLabel(EnStrings))
        assertEquals("English", AppLanguage.EN.endonymLabel(ZhStrings))
    }

    @Test
    fun backendDiagnosticStrings_translateCompletelyToEnglishWithZeroCjkAndPunctuationLeaks() {
        val fullCjkAndPunctRegex = Regex("[\\u4E00-\\u9FFF\\u3000-\\u303F\\uFF00-\\uFFEF]")
        val samples = listOf(
            "暗光低置信度防烂尾兜底：重力连续确认直立（倾角 8.5°），零前摄自动回正至 竖屏 0°",
            "前摄正被其他应用占用（自拍/刷脸/通话），已避让并交还系统原生控制",
            "前摄正被其他应用占用（自拍/刷脸/通话），已避让并保持 横屏 90°",
            "前摄正被其他应用占用，已避让",
            "锁屏状态，避免与人脸解锁冲突",
            "等待相机权限，跳过探测",
            "屏幕已熄灭，跳过探测",
            "前摄抓拍或识别超时，已自动恢复",
            "未检测到可用的前置摄像头",
            "离线视觉模型初始化失败",
            "前摄图像无效或离线视觉处理失败",
            "离线视觉旋转推理失败",
            "离线视觉模型输出无效",
            "前摄 YUV 图像布局无效",
            "暗光补拍未及时返回图像",
            "暗光补拍预算已用尽",
            "无法获取前摄输出尺寸",
            "未找到前置摄像头",
            "前摄帧回调线程已退出",
            "Camera2 会话配置失败",
            "Camera2 会话已中断",
            "Camera2 拍摄序列已中止",
            "前摄打开失败 (code=4)",
            "前摄抓拍超时",
            "前摄抓拍失败",
            "前摄已关闭",
            "前摄已断开",
            "尚未感知到窗口切换",
            "已收 12 条事件，待切换（最近: com.tencent.mm/LauncherUI）",
            "com.tencent.mm/LauncherUI → 普通应用（声明竖屏）",
            "com.miHoYo.Yuanshen/MainActivity → 普通应用（纯横屏）",
            "com.miui.home/Launcher → 系统桌面",
            "com.miui.home/RecentsActivity → 系统多任务",
            "未运行",
            "尚无规则触发",
            "14:20:01 com.game · 已请求固定 左横屏 90°，等待屏幕反馈",
            "14:20:02 com.game · 依据重力传感器缺少悬浮窗与系统设置权限",
            "14:20:03 com.game · 依据重力传感器（悬浮窗四向强控）",
            "14:20:04 com.game · 依据系统控制中心（自动旋转开 · 悬浮窗四向强控）",
            "14:20:05 com.game · 依据系统控制中心（已锁 竖屏 0° · 悬浮窗强控）",
            "14:20:06 com.game · 依据 Rotateyes（悬浮窗强控）",
            "14:20:07 com.game · 按应用识别未就绪，请检查相机、方向控制权限和服务状态",
            "14:20:08 com.game → 独立规则(纯锁定 竖屏 0°)",
            "com.game · 内屏展开\n目标 竖屏 0° · 实际 横屏 90° · 屏幕方向未匹配\nAUTO=0 · USER=0 · 悬浮窗已挂载",
            "com.game · 外屏 / 直板\n目标 横屏 90° · 实际 横屏 90° · 方向已匹配\n无系统写权限 · 悬浮窗挂载失败 (SecurityException)",
            "尚无自启恢复记录",
            "14:21:00 boot → 屏幕未解锁，等待解锁后自动拉起",
            "14:21:01 boot → 尝试经无障碍通道 弹出无感跳板",
            "14:21:02 boot → 后台跳板抛出异常，已发送一键恢复通知",
            "14:21:03 澎湃 OS 拦截了后台跳板（未开启「后台弹出界面」）",
            "14:21:04 系统拦截或延迟了后台跳板，请检查「后台弹出界面」与通知",
            "14:21:05 无感跳板已弹出，正在前台启动核心服务…",
            "14:21:06 自启成功：核心服务已在前台就绪",
            "14:21:07 跳板启动超时或被系统拒绝（未知原因），已发出恢复通知"
        )
        for (raw in samples) {
            val en = localizeBackendDiagnosticText(raw, ResolvedLanguage.EN)
            assertTrue("Translated text must not be blank for: $raw", en.isNotBlank())
            assertFalse(
                "Leaked CJK or full-width punctuation in English translation:\n  raw=$raw\n  en=$en",
                fullCjkAndPunctRegex.containsMatchIn(en)
            )
        }
        // Verify sceneDiagnosticTag(english = true) emits zero CJK across all combinations
        for (scene in dev.rotateyes.core.motion.ForegroundScene.entries) {
            for (profile in SensitivityProfile.entries) {
                for (backoff in listOf(false, true)) {
                    val tag = dev.rotateyes.core.motion.MotionTriggerPolicy.sceneDiagnosticTag(
                        scene = scene,
                        profile = profile,
                        inDarkBackoff = backoff,
                        english = true
                    )
                    if (tag != null) {
                        assertFalse("Scene tag leaked CJK: $tag", fullCjkAndPunctRegex.containsMatchIn(tag))
                    }
                }
            }
        }
    }

    @Test
    fun diagnosticOutcomeToken_returnsStableUnobfuscatedNames() {
        val sampleFace = dev.rotateyes.core.model.FaceDetection(
            x = 40f,
            y = 40f,
            width = 120f,
            height = 140f,
            score = 0.92f,
            rightEye = dev.rotateyes.core.model.Point2D(80f, 80f),
            leftEye = dev.rotateyes.core.model.Point2D(120f, 80f),
            nose = dev.rotateyes.core.model.Point2D(100f, 110f),
            rightMouth = dev.rotateyes.core.model.Point2D(85f, 140f),
            leftMouth = dev.rotateyes.core.model.Point2D(115f, 140f)
        )
        assertEquals(
            "FaceMatched",
            diagnosticOutcomeToken(
                dev.rotateyes.core.model.ProbeOutcome.FaceMatched(
                    orientation = ScreenOrientation.PORTRAIT,
                    detection = sampleFace,
                    residualRollDeg = 2f,
                    probePassIndex = 1,
                    rotatedWidth = 240,
                    rotatedHeight = 320,
                    cwRotateDeg = 0
                )
            )
        )
        assertEquals(
            "InRollDeadzone",
            diagnosticOutcomeToken(
                dev.rotateyes.core.model.ProbeOutcome.InRollDeadzone(
                    candidateOrientation = ScreenOrientation.PORTRAIT,
                    detection = sampleFace,
                    residualRollDeg = 32f,
                    rotatedWidth = 240,
                    rotatedHeight = 320,
                    cwRotateDeg = 0
                )
            )
        )
        assertEquals(
            "Ambiguous180",
            diagnosticOutcomeToken(
                dev.rotateyes.core.model.ProbeOutcome.Ambiguous180(
                    bestOrientation = ScreenOrientation.PORTRAIT,
                    oppositeOrientation = ScreenOrientation.REVERSE_PORTRAIT,
                    bestFusedScore = 0.7f,
                    oppositeFusedScore = 0.65f
                )
            )
        )
        assertEquals(
            "DisallowedOrientation",
            diagnosticOutcomeToken(
                dev.rotateyes.core.model.ProbeOutcome.DisallowedOrientation(
                    detectedOrientation = ScreenOrientation.REVERSE_PORTRAIT,
                    fusedScore = 0.9f
                )
            )
        )
        assertEquals("NoFaceFound", diagnosticOutcomeToken(dev.rotateyes.core.model.ProbeOutcome.NoFaceFound(false)))
        assertEquals("NoFaceFound(dark)", diagnosticOutcomeToken(dev.rotateyes.core.model.ProbeOutcome.NoFaceFound(true)))
        assertEquals("Skipped", diagnosticOutcomeToken(dev.rotateyes.core.model.ProbeOutcome.Skipped("reason")))
        assertEquals("Failed", diagnosticOutcomeToken(dev.rotateyes.core.model.ProbeOutcome.Failed("err")))
    }

    @Test
    fun probeDecisionPolicy_usesLandscapeNaturalChineseLabelsWhenIsNaturalLandscapeTrue() {
        val sampleFace = dev.rotateyes.core.model.FaceDetection(
            x = 40f,
            y = 40f,
            width = 120f,
            height = 140f,
            score = 0.95f,
            rightEye = dev.rotateyes.core.model.Point2D(80f, 80f),
            leftEye = dev.rotateyes.core.model.Point2D(120f, 80f),
            nose = dev.rotateyes.core.model.Point2D(100f, 110f),
            rightMouth = dev.rotateyes.core.model.Point2D(85f, 140f),
            leftMouth = dev.rotateyes.core.model.Point2D(115f, 140f)
        )
        val action = dev.rotateyes.core.fsm.ProbeDecisionPolicy.resolveDecision(
            outcome = dev.rotateyes.core.model.ProbeOutcome.FaceMatched(
                orientation = ScreenOrientation.PORTRAIT,
                detection = sampleFace,
                residualRollDeg = 2.0f,
                probePassIndex = 1,
                rotatedWidth = 240,
                rotatedHeight = 320,
                cwRotateDeg = 0,
                fusedScore = 0.94f,
                marginVsOpposite = 0.88f
            ),
            currentOrientation = ScreenOrientation.LANDSCAPE,
            proposedGravity = ScreenOrientation.PORTRAIT,
            policy = FallbackPolicy.YIELD_TO_SYSTEM,
            isNaturalLandscape = true
        )
        assertTrue(
            "Expected landscape-natural 0° label in Chinese summary, got: ${action.summary}",
            action.summary.contains("横0°") || action.summary.contains("横屏 0°")
        )
        assertFalse("Must not report portrait 0° on landscape-natural display: ${action.summary}", action.summary.contains("竖屏 0°"))
    }
}

