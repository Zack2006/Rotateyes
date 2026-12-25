// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.RuleScreenScope
import dev.rotateyes.rotation.RuleStatus
import dev.rotateyes.rotation.RuleTrace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleAppIndexTest {
    private val apps = listOf(
        RuleApp("org.chess", "Chess"),
        RuleApp("org.games.Racing", "Race"),
        RuleApp("org.video", "影院")
    )

    @Test
    fun configuredIsAFilterOfAllAndHiddenRulesStayAccessible() {
        val index = RuleAppIndex(apps, setOf("org.video", "org.hidden", "org.chess"))
        assertEquals(4, index.size)
        assertEquals(
            listOf("org.chess", "org.games.Racing", "org.video", "org.hidden"),
            index.filter("", false).map { it.packageName }
        )
        assertEquals(
            listOf("org.chess", "org.video", "org.hidden"),
            index.filter("", true).map { it.packageName }
        )
        assertTrue(index.filter("", false).containsAll(index.filter("", true)))
        val hidden = index.filter("HIDDEN", true).single()
        assertEquals("org.hidden", hidden.packageName)
        assertFalse(hidden.launchable)
    }

    @Test
    fun searchesBothLabelsAndPackageNamesWithoutReordering() {
        val index = RuleAppIndex(apps, setOf("org.video"))
        assertEquals(listOf(apps[1]), index.filter("  racing ", false))
        assertEquals(listOf(apps[0]), index.filter("chEss", false))
        assertTrue(index.filter("chEss", true).isEmpty())
        assertEquals(listOf(apps[2]), index.filter("影院", true))
        assertEquals(index.filter("", false), index.filter("org.", false))
    }

    @Test
    fun missingRulesAreRemovedFromListAsSoonAsTheyAreDeleted() {
        assertEquals(0, RuleAppIndex(emptyList(), emptySet()).size)
        assertEquals("org.hidden", RuleAppIndex(emptyList(), setOf("org.hidden")).filter("", true).single().packageName)
        assertEquals(apps, RuleAppIndex(apps, emptySet()).filter("", false))
    }

    @Test
    fun newAppsStartUnconfiguredAndTimingAloneCannotSaveOrDelete() {
        assertEquals(listOf("无配置", "启动时", "使用全程"), RuleTiming.entries.map { it.label })
        val initial = RuleSelection.fromStored(AppRotationRule.DEFAULT, launchOnly = true)
        assertEquals(RuleTiming.NONE, initial.timing)
        assertFalse(initial.configured)
        assertFalse(initial.dynamic)
        assertEquals("", initial.summary(RuleScreenScope.BOTH))
        for (timing in RuleTiming.entries) {
            val draft = initial.copy(timing = timing)
            assertFalse(draft.canSave)
            assertNull(draft.confirmed(existingRule = false))
            if (timing != RuleTiming.NONE) assertNull(draft.confirmed(existingRule = true))
        }
    }

    @Test
    fun unconfiguredHidesTheDraftAndOnlyConfirmationRemovesAnExistingRule() {
        for (rule in listOf(AppRotationRule.FORCE_LANDSCAPE_RIGHT, AppRotationRule.SYSTEM_NATIVE)) {
            val draft = RuleSelection.fromStored(rule, launchOnly = true)
            val hidden = draft.copy(timing = RuleTiming.NONE)
            assertFalse(hidden.configured)
            assertEquals("", hidden.preview())
            assertNull(hidden.confirmed(existingRule = false))
            val deletion = requireNotNull(hidden.confirmed(existingRule = true))
            assertEquals(AppRotationRule.DEFAULT, deletion.rule)
            assertFalse(deletion.launchOnly)
            assertEquals(draft, hidden.copy(timing = RuleTiming.LAUNCH))
            val full = hidden.copy(timing = RuleTiming.FULL)
            assertEquals(rule, full.confirmed(existingRule = false)?.rule)
            assertFalse(full.launchOnly)
            assertEquals(draft.dynamic, full.dynamic)
        }
    }

    @Test
    fun savingAndRemovingRulesNeverReordersAllApps() {
        for (timing in listOf(RuleTiming.LAUNCH, RuleTiming.FULL)) {
            val draft = RuleSelection(AppRotationRule.FORCE_PORTRAIT, timing)
            val summary = requireNotNull(draft.confirmed(false)).summary(RuleScreenScope.BOTH)
            val index = RuleAppIndex(apps, setOf("org.video"), mapOf("org.video" to summary))
            assertEquals(apps, index.filter("", false))
            assertEquals(listOf(apps[2]), index.filter("", true))
            assertEquals(listOf(apps[2]), index.filter(timing.label, false))
        }
        val afterDelete = RuleAppIndex(apps, emptySet())
        assertEquals(apps, afterDelete.filter("", false))
        assertTrue(afterDelete.filter("", true).isEmpty())
    }

    @Test
    fun eachExistingDirectionDefaultsToFullDurationAndCanBeLimitedToLaunch() {
        for (rule in AppRotationRule.entries.filter { it.isFixedDirection() }) {
            val initial = RuleSelection(rule)
            assertTrue(initial.configured)
            assertFalse(initial.launchOnly)
            assertTrue(initial.preview().contains("不跟随人脸"))
            assertTrue(initial.preview().contains("离开应用"))
            assertFalse(initial.dynamic)
            assertTrue(initial.canSave)
            val launch = initial.copy(timing = RuleTiming.LAUNCH)
            assertEquals(rule, launch.rule)
            assertTrue(launch.preview().contains("方向稳定"))
            assertEquals(initial, launch.copy(timing = RuleTiming.FULL))
        }
        val right = RuleSelection(AppRotationRule.FORCE_LANDSCAPE_RIGHT)
        assertEquals("外屏·使用全程 · 固定右横屏", right.summary(RuleScreenScope.OUTER_ONLY))
    }

    @Test
    fun followRotateyesIsAnExplicitChoiceAndNeedsSmartRotation() {
        val follow = RuleSelection(AppRotationRule.FOLLOW_ROTATEYES)
        assertTrue(follow.configured)
        assertTrue(follow.dynamic)
        assertTrue(follow.preview().contains("开启智能旋转"))
        assertTrue(follow.copy(timing = RuleTiming.LAUNCH).preview().contains("校准一次"))
        val summary = follow.copy(timing = RuleTiming.LAUNCH).summary(RuleScreenScope.BOTH)
        assertEquals("启动时 · 听 Rotateyes", summary)
        val index = RuleAppIndex(apps, setOf("org.video"), mapOf("org.video" to summary))
        assertEquals(listOf(apps[2]), index.filter("rotateyes", false))
    }

    @Test
    fun onlyThreeDynamicChoicesCanBeSaved() {
        assertEquals(
            listOf("听系统控制中心设置", "听 Rotateyes", "听陀螺仪"),
            RuleSelection.dynamicChoices.map { it.shortLabel }
        )
        for (rule in RuleSelection.dynamicChoices) {
            val draft = RuleSelection(rule, timing = RuleTiming.LAUNCH)
            assertTrue(draft.dynamic)
            assertTrue(draft.canSave)
            assertEquals(rule, draft.copy(timing = RuleTiming.FULL).rule)
            assertEquals("启动时 · ${rule.shortLabel}", draft.summary(RuleScreenScope.BOTH))
        }
    }

    @Test
    fun switchingModeClearsTheHiddenChoiceButKeepsDuration() {
        val fixed = RuleSelection(AppRotationRule.FORCE_LANDSCAPE_RIGHT, timing = RuleTiming.LAUNCH)
        assertEquals(fixed, fixed.showDynamic(false))
        val dynamic = fixed.showDynamic(true)
        assertTrue(dynamic.launchOnly)
        assertTrue(dynamic.dynamic)
        assertFalse(dynamic.canSave)
        assertFalse(RuleSelection(AppRotationRule.SYSTEM_NATIVE).showDynamic(false).canSave)
    }

    @Test
    fun legacyLocksStayVisibleForDeletionButAreNotAnEditorOption() {
        val legacy = RuleSelection(AppRotationRule.LOCK_CURRENT)
        assertTrue(legacy.configured)
        assertFalse(legacy.canSave)
        assertEquals("旧版 · 锁定当前方向", legacy.summary(RuleScreenScope.BOTH))
        assertFalse(legacy.copy(timing = RuleTiming.LAUNCH).canSave)
        assertFalse(legacy.showDynamic(true).canSave)
        assertEquals(RuleSelection(), legacy.copy(timing = RuleTiming.NONE).confirmed(existingRule = true))
    }

    @Test
    fun searchIncludesDirectionDurationAndScreen() {
        val summaries = mapOf(
            "org.video" to RuleSelection(AppRotationRule.FORCE_LANDSCAPE_RIGHT, timing = RuleTiming.LAUNCH)
                .summary(RuleScreenScope.INNER_ONLY)
        )
        val index = RuleAppIndex(apps, summaries.keys, summaries)
        for (query in listOf("右横", "启动时", "内屏")) {
            assertEquals(listOf(apps[2]), index.filter(query, true))
        }
        assertTrue(index.filter("外屏", false).isEmpty())
    }

    @Test
    fun recentResultUsesStatusEvenWhenDetailsContradictIt() {
        val apps = listOf(RuleApp("com.miHoYo.Yuanshen", "原神"))
        val trace = RuleTrace("com.miHoYo.Yuanshen", RuleStatus.MATCHED, "org.other · 屏幕方向未匹配，缺少权限")
        val matched = requireNotNull(RecentRuleResult.from(trace, apps))
        assertEquals("原神", matched.app)
        assertEquals("方向已匹配", matched.outcome)
        assertFalse(matched.showDiagnostics)
        val wrong = trace.copy(status = RuleStatus.WRONG_DIRECTION, details = "方向已匹配")
        val result = requireNotNull(RecentRuleResult.from(wrong, apps))
        assertEquals("方向未匹配", result.outcome)
        assertTrue(result.showDiagnostics)
    }

    @Test
    fun recentResultOffersDiagnosticsOnlyForFailuresAndHidesEmptyState() {
        val trace = RuleTrace("org.chess", RuleStatus.NONE, "方向已匹配")
        assertNull(RecentRuleResult.from(trace, apps))
        val failures = setOf(RuleStatus.WRONG_DIRECTION, RuleStatus.BACKEND_MISMATCH, RuleStatus.MISSING_PERMISSION)
        for (status in RuleStatus.entries - RuleStatus.NONE) {
            val result = requireNotNull(RecentRuleResult.from(trace.copy(status = status), apps))
            assertEquals("Chess", result.app)
            assertEquals(status, result.status)
            assertEquals(status in failures, result.showDiagnostics)
        }
    }

    @Test
    fun recentResultDistinguishesFaceRotationFromInactiveOrCompletedLaunch() {
        fun outcome(status: RuleStatus) = RecentRuleResult.from(RuleTrace("org.chess", status, ""), apps)?.outcome
        assertEquals("听 Rotateyes", outcome(RuleStatus.ROTATEYES))
        assertEquals("智能旋转未开启", outcome(RuleStatus.INACTIVE))
        assertEquals("启动规则已完成", outcome(RuleStatus.MASTER))
    }

    @Test
    fun recentResultDoesNotLeakPackageWhenAppIsHiddenOrUninstalled() {
        val trace = RuleTrace("org.hidden", RuleStatus.MISSING_PERMISSION, "")
        val expected = RecentRuleResult("最近应用", "权限不足", RuleStatus.MISSING_PERMISSION)
        assertEquals(expected, RecentRuleResult.from(trace, emptyList()))
        assertEquals(expected, RecentRuleResult.from(trace, listOf(RuleApp("org.hidden", "org.hidden"))))
    }

    @Test
    fun largeScreensRequireWriteSettingsRegardlessOfOuterScreenEngine() {
        for (engine in OuterRotationEngine.entries) {
            assertFalse(engine.hasRotationPermission(true, false, true))
            assertTrue(engine.hasRotationPermission(true, true, false))
        }
        assertFalse(OuterRotationEngine.SYSTEM_COHERENT.hasRotationPermission(false, false, true))
        assertTrue(OuterRotationEngine.SYSTEM_COHERENT.hasRotationPermission(false, true, false))
        assertFalse(OuterRotationEngine.OVERLAY_APP_ONLY.hasRotationPermission(false, true, false))
        assertTrue(OuterRotationEngine.OVERLAY_APP_ONLY.hasRotationPermission(false, false, true))
    }
}
