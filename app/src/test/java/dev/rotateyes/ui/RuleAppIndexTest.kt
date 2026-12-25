// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.DisplayFoldProfile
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

    private val outer = DisplayFoldProfile.OUTER_OR_SLAB
    private val inner = DisplayFoldProfile.INNER_UNFOLDED
    private val right = AppRotationRule.FORCE_LANDSCAPE_RIGHT
    private val left = AppRotationRule.FORCE_LANDSCAPE_LEFT
    private val system = AppRotationRule.SYSTEM_NATIVE
    private val none = AppRotationRule.DEFAULT

    @Test
    fun newAppsStartUnconfiguredAndIncompleteChoicesCannotSave() {
        assertEquals(listOf("无配置", "动态", "固定"), RuleMode.entries.map { it.label })
        val original = AppScreenRules()
        val draft = ScreenRuleDraft.fromStored(original, outer)
        assertEquals(RuleMode.NONE, draft.selected.mode)
        assertEquals("", draft.selected.preview())
        assertNull(draft.confirmed(original, true))
        for (mode in listOf(RuleMode.DYNAMIC, RuleMode.FIXED)) {
            val incomplete = draft.update(RuleSelection(mode))
            assertNull(incomplete.selected.rule)
            assertNull(incomplete.confirmed(original, true))
            assertNull(incomplete.confirmed(original, false))
            val hidden = incomplete.copy(editing = inner).update(RuleSelection.fromStored(left))
            assertNull(hidden.confirmed(original, true))
        }
    }

    @Test
    fun oneConfiguredScreenCanBeSavedEvenAfterSwitchingToTheEmptyTab() {
        val original = AppScreenRules()
        for (active in listOf(outer, inner)) {
            val draft = ScreenRuleDraft.fromStored(original, active)
            assertEquals(active, draft.editing)
            val changed = draft.update(RuleSelection.fromStored(right))
            val expected = if (active == inner) AppScreenRules(none, right) else AppScreenRules(right, none)
            assertEquals(expected, changed.confirmed(original, true))
            val switched = changed.copy(editing = if (active == inner) outer else inner)
            assertEquals(none, switched.selected.rule)
            assertEquals(right, switched.other.rule)
            assertEquals(expected, switched.confirmed(original, true))
            assertEquals(none, draft.selected.rule)
        }
    }

    @Test
    fun identicalSavedScreensRemainIndependentAndChangesSurviveTabSwitches() {
        val original = AppScreenRules(right)
        val draft = ScreenRuleDraft.fromStored(original, inner)
        assertNull(draft.confirmed(original, true))
        val innerUpdated = draft.update(RuleSelection.fromStored(system))
        assertEquals(AppScreenRules(right, system), innerUpdated.confirmed(original, true))
        val outerUpdated = innerUpdated.copy(editing = outer).update(RuleSelection.fromStored(left))
        assertEquals(AppScreenRules(left, system), outerUpdated.confirmed(original, true))
        assertEquals(system, outerUpdated.copy(editing = inner).selected.rule)
        assertEquals(AppScreenRules(right, right), original)
    }

    @Test
    fun removingOneScreenKeepsTheOtherAndRemovingBothClearsTheApp() {
        val original = AppScreenRules(right, system)
        val draft = ScreenRuleDraft.fromStored(original, outer)
        val outerRemoved = draft.update(draft.selected.copy(mode = RuleMode.NONE))
        assertEquals(AppScreenRules(none, system), outerRemoved.confirmed(original, true))
        val restored = outerRemoved.update(outerRemoved.selected.copy(mode = RuleMode.FIXED))
        assertEquals(draft, restored)
        val bothRemoved = outerRemoved.copy(editing = inner).update(RuleSelection())
        val deletion = requireNotNull(bothRemoved.confirmed(original, true))
        assertFalse(deletion.configured)
        assertEquals(AppScreenRules(), deletion)
    }

    @Test
    fun phoneAndTabletEachHaveOneEffectiveSetting() {
        for (profile in listOf(outer, inner)) {
            val original = AppScreenRules(right)
            val draft = ScreenRuleDraft.fromStored(original, profile)
            assertEquals(AppScreenRules(left), draft.update(RuleSelection.fromStored(left)).confirmed(original, false))
            assertEquals(AppScreenRules(), draft.update(RuleSelection()).confirmed(original, false))
            assertEquals("固定右横屏", original.summary(false, profile))
        }
    }

    @Test
    fun restoredSplitRulesNeverExtendFacePermissionToTheOtherScreenOnEdit() {
        val face = AppRotationRule.FOLLOW_ROTATEYES
        val original = AppScreenRules(right, system)
        val phone = ScreenRuleDraft.fromStored(original, outer)
        val tablet = ScreenRuleDraft.fromStored(original, inner)
        val choice = RuleSelection.fromStored(face)
        assertEquals(AppScreenRules(face, system), phone.update(choice).confirmed(original, false))
        assertEquals(AppScreenRules(right, face), tablet.update(choice).confirmed(original, false))
        assertEquals(AppScreenRules(), phone.update(RuleSelection()).confirmed(original, false))
    }

    @Test
    fun switchingBetweenDynamicAndFixedPreservesDraftsWithoutSavingHiddenValues() {
        val fixed = RuleSelection.fromStored(right)
        val dynamic = fixed.copy(mode = RuleMode.DYNAMIC)
        assertNull(dynamic.rule)
        val selected = dynamic.copy(dynamic = system)
        assertEquals(system, selected.rule)
        assertEquals(right, selected.copy(mode = RuleMode.FIXED).rule)
        assertEquals(none, selected.copy(mode = RuleMode.NONE).rule)
        assertTrue(fixed.preview().contains("悬浮窗"))
        assertTrue(fixed.preview().contains("使用全程"))
        assertTrue(fixed.preview().contains("覆盖应用自身限制"))
    }

    @Test
    fun dynamicChoicesUseTheRequestedLabelsAndExplainRequirements() {
        assertEquals(
            listOf("依据系统控制中心", "依据 Rotateyes", "依据重力传感器"),
            RuleSelection.dynamicChoices.map { it.shortLabel }
        )
        for (rule in RuleSelection.dynamicChoices) {
            val draft = RuleSelection.fromStored(rule)
            assertEquals(RuleMode.DYNAMIC, draft.mode)
            assertEquals(rule, draft.rule)
        }
        val face = RuleSelection.fromStored(AppRotationRule.FOLLOW_ROTATEYES)
        val preview = face.preview()
        for (phrase in listOf("需相机与悬浮窗权限", "总开关关闭", "仅在使用此应用时", "悬浮窗强行旋转")) {
            assertTrue(preview.contains(phrase))
        }
        assertTrue(face.preview(outer).contains("仅在外屏使用此应用时"))
        assertTrue(face.preview(inner).contains("仅在内屏使用此应用时"))
        assertTrue(RuleSelection.fromStored(AppRotationRule.SYSTEM_NATIVE).preview().contains("控制中心"))
        assertTrue(RuleSelection.fromStored(AppRotationRule.SYSTEM_AUTO_ROTATE).preview().contains("重力传感器四向强行旋转"))
    }

    @Test
    fun cameraPermissionOnlyAppliesToAnActiveFaceRuleOnASupportedScreen() {
        val face = AppRotationRule.FOLLOW_ROTATEYES
        for (rule in AppRotationRule.entries) {
            assertEquals(rule == face, RuleSelection.fromStored(rule).needsCamera)
        }
        val draft = RuleSelection.fromStored(face)
        assertFalse(draft.copy(mode = RuleMode.NONE).needsCamera)
        assertFalse(draft.copy(mode = RuleMode.FIXED, fixed = right).needsCamera)
        val innerOnly = AppScreenRules(right, face)
        assertTrue(innerOnly.needsCamera(true, outer))
        assertTrue(innerOnly.needsCamera(true, inner))
        assertFalse(innerOnly.needsCamera(false, outer))
        assertTrue(innerOnly.needsCamera(false, inner))
        assertFalse(AppScreenRules(system, right).needsCamera(true, inner))
    }

    @Test
    fun legacyLockCanBePreservedOnOneScreenWhileEditingTheOtherOrDeleted() {
        val lock = AppRotationRule.LOCK_CURRENT
        val original = AppScreenRules(lock, right)
        val draft = ScreenRuleDraft.fromStored(original, outer)
        assertNull(draft.selected.mode)
        assertNull(draft.confirmed(original, true))
        assertEquals("旧版 · 锁定当前方向", original.summary(false, outer))
        assertEquals(AppScreenRules(none, right), draft.update(RuleSelection()).confirmed(original, true))
        val changeInner = draft.copy(editing = inner).update(RuleSelection.fromStored(left))
        assertEquals(AppScreenRules(lock, left), changeInner.confirmed(original, true))
    }

    @Test
    fun listAndSearchShowBothScreensEvenWhenEqualOrOnlyOneIsConfigured() {
        val summary = AppScreenRules(right, AppRotationRule.FOLLOW_ROTATEYES).summary(true, inner)
        assertEquals("外屏 固定右横屏 · 内屏 依据 Rotateyes", summary)
        assertEquals("外屏 固定右横屏 · 内屏 无配置", AppScreenRules(right, none).summary(true, inner))
        assertEquals("外屏 固定右横屏 · 内屏 固定右横屏", AppScreenRules(right).summary(true, outer))
        val index = RuleAppIndex(apps, setOf("org.video"), mapOf("org.video" to summary))
        assertEquals(apps, index.filter("", false))
        for (query in listOf("右横", "rotateyes", "内屏", "外屏")) {
            assertEquals(listOf(apps[2]), index.filter(query, true))
        }
        val afterDelete = RuleAppIndex(apps, emptySet())
        assertEquals(apps, afterDelete.filter("", false))
        assertTrue(afterDelete.filter("", true).isEmpty())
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
        val failures = setOf(
            RuleStatus.WRONG_DIRECTION, RuleStatus.BACKEND_MISMATCH, RuleStatus.MISSING_PERMISSION, RuleStatus.INACTIVE
        )
        for (status in RuleStatus.entries - RuleStatus.NONE) {
            val result = requireNotNull(RecentRuleResult.from(trace.copy(status = status), apps))
            assertEquals("Chess", result.app)
            assertEquals(status, result.status)
            assertEquals(status in failures, result.showDiagnostics)
        }
    }

    @Test
    fun recentResultDistinguishesFaceRotationFromInactive() {
        fun outcome(status: RuleStatus) = RecentRuleResult.from(RuleTrace("org.chess", status, ""), apps)?.outcome
        assertEquals("依据 Rotateyes", outcome(RuleStatus.ROTATEYES))
        assertEquals("按应用识别未就绪", outcome(RuleStatus.INACTIVE))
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
