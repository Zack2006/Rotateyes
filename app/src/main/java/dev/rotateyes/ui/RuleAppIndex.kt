// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.rotation.RuleStatus
import dev.rotateyes.rotation.RuleTrace

internal enum class RuleMode(val label: String) {
    NONE("无配置"), DYNAMIC("动态"), FIXED("固定")
}

/** Keep both choices while editing. A null mode represents an untouched legacy lock. */
internal data class RuleSelection(
    val mode: RuleMode? = RuleMode.NONE,
    val fixed: AppRotationRule? = null,
    val dynamic: AppRotationRule? = null
) {
    val rule: AppRotationRule?
        get() = when (mode) {
            RuleMode.NONE -> AppRotationRule.DEFAULT
            RuleMode.DYNAMIC -> dynamic?.takeIf { it in dynamicChoices }
            RuleMode.FIXED -> fixed?.takeIf { it.isFixedDirection() }
            null -> AppRotationRule.LOCK_CURRENT
        }

    val needsCamera get() = rule == AppRotationRule.FOLLOW_ROTATEYES

    fun preview(screen: DisplayFoldProfile? = null): String = when (val choice = rule) {
        null -> if (mode == RuleMode.FIXED) "请选择方向。" else "请选择旋转方式。"
        AppRotationRule.DEFAULT -> ""
        AppRotationRule.LOCK_CURRENT -> "旧版规则仍有效，可改选或选择「无配置」删除。"
        AppRotationRule.FOLLOW_ROTATEYES -> {
            val where = when (screen) {
                DisplayFoldProfile.OUTER_OR_SLAB -> "外屏"
                DisplayFoldProfile.INNER_UNFOLDED -> "内屏"
                null -> ""
            }
            "需相机与悬浮窗权限。仅在${where}使用此应用时调用前摄识别人脸，并通过悬浮窗强行旋转（总开关关闭时也可独立生效）。"
        }
        AppRotationRule.SYSTEM_NATIVE -> "需悬浮窗权限。不改系统设置，实时跟随控制中心的自动旋转或锁定角度强行执行，覆盖应用自身限制。"
        AppRotationRule.SYSTEM_AUTO_ROTATE -> "需悬浮窗权限。无视控制中心锁定，按重力传感器四向强行旋转，覆盖应用自身限制。"
        else -> "需悬浮窗权限。使用全程强行${choice.shortLabel}，覆盖应用自身限制。"
    }

    companion object {
        val dynamicChoices = listOf(
            AppRotationRule.SYSTEM_NATIVE,
            AppRotationRule.FOLLOW_ROTATEYES,
            AppRotationRule.SYSTEM_AUTO_ROTATE
        )

        fun fromStored(rule: AppRotationRule) = when {
            rule == AppRotationRule.DEFAULT -> RuleSelection()
            rule == AppRotationRule.LOCK_CURRENT -> RuleSelection(mode = null)
            rule.isFixedDirection() -> RuleSelection(RuleMode.FIXED, fixed = rule)
            else -> RuleSelection(RuleMode.DYNAMIC, dynamic = rule)
        }
    }
}

/** A tab change never writes through to the other screen, even if both started identically. */
internal data class ScreenRuleDraft(
    val editing: DisplayFoldProfile,
    val outer: RuleSelection,
    val inner: RuleSelection
) {
    val editingInner get() = editing == DisplayFoldProfile.INNER_UNFOLDED
    val selected get() = if (editingInner) inner else outer
    val other get() = if (editingInner) outer else inner
    fun update(choice: RuleSelection) = if (editingInner) copy(inner = choice) else copy(outer = choice)

    fun confirmed(original: AppScreenRules, foldable: Boolean): AppScreenRules? {
        val current = selected.rule ?: return null
        val result = when {
            foldable -> AppScreenRules(outer.rule ?: return null, inner.rule ?: return null)
            current == AppRotationRule.LOCK_CURRENT -> return null
            current == AppRotationRule.DEFAULT || original.outer == original.inner -> AppScreenRules(current)
            // A restored split rule must not silently opt the other display into face recognition.
            editingInner -> original.copy(inner = current)
            else -> original.copy(outer = current)
        }
        return result.takeUnless { it == original }
    }

    companion object {
        fun fromStored(rules: AppScreenRules, active: DisplayFoldProfile) =
            ScreenRuleDraft(active, RuleSelection.fromStored(rules.outer), RuleSelection.fromStored(rules.inner))
    }
}

internal fun AppScreenRules.needsCamera(foldable: Boolean, profile: DisplayFoldProfile): Boolean =
    if (foldable) outer == AppRotationRule.FOLLOW_ROTATEYES || inner == AppRotationRule.FOLLOW_ROTATEYES
    else ruleFor(profile) == AppRotationRule.FOLLOW_ROTATEYES

internal fun AppScreenRules.summary(foldable: Boolean, profile: DisplayFoldProfile): String {
    fun label(rule: AppRotationRule) = when (rule) {
        AppRotationRule.DEFAULT -> "无配置"
        AppRotationRule.LOCK_CURRENT -> "旧版 · 锁定当前方向"
        else -> rule.shortLabel
    }
    return if (foldable) "外屏 ${label(outer)} · 内屏 ${label(inner)}" else label(ruleFor(profile))
}

internal data class RuleApp(
    val packageName: String,
    val label: String,
    val launchable: Boolean = true
) {
    val normalizedLabel = label.lowercase()
    private val normalizedPackage = packageName.lowercase()

    fun matches(query: String): Boolean = normalizedLabel.contains(query) || normalizedPackage.contains(query)
}

/** Only the diagnostics screen renders trace details. */
internal data class RecentRuleResult(val app: String, val outcome: String, val status: RuleStatus) {
    val showDiagnostics = status == RuleStatus.WRONG_DIRECTION ||
        status == RuleStatus.BACKEND_MISMATCH || status == RuleStatus.MISSING_PERMISSION || status == RuleStatus.INACTIVE

    companion object {
        fun from(trace: RuleTrace, apps: List<RuleApp>): RecentRuleResult? {
            val outcome = when (trace.status) {
                RuleStatus.NONE -> return null
                RuleStatus.PENDING -> "正在确认方向"
                RuleStatus.MATCHED -> "方向已匹配"
                RuleStatus.WRONG_DIRECTION -> "方向未匹配"
                RuleStatus.BACKEND_MISMATCH -> "已匹配，锁定异常"
                RuleStatus.MISSING_PERMISSION -> "权限不足"
                RuleStatus.OUT_OF_SCOPE -> "此屏未启用"
                RuleStatus.GRAVITY -> "依据重力传感器"
                RuleStatus.SYSTEM -> "依据系统控制中心"
                RuleStatus.ROTATEYES -> "依据 Rotateyes"
                RuleStatus.INACTIVE -> "按应用识别未就绪"
                RuleStatus.KEEP_CURRENT -> "保持当前方向"
            }
            val label = apps.firstOrNull { it.packageName == trace.packageName }
                ?.label?.takeUnless { it == trace.packageName || it.isBlank() } ?: "最近应用"
            return RecentRuleResult(label, outcome, trace.status)
        }
    }
}

/** Keep launcher order in both filters. Append hidden or uninstalled packages for cleanup. */
internal class RuleAppIndex(
    launchableApps: List<RuleApp>,
    configuredPackages: Set<String>,
    private val summaries: Map<String, String> = emptyMap(),
    unlaunchableLabel: String = "未找到启动入口"
) {
    private val configured: List<RuleApp>
    private val all: List<RuleApp>
    val size get() = all.size

    init {
        val missing = configuredPackages.toMutableSet()
        val matched = launchableApps.filter { missing.remove(it.packageName) }
        val hidden = missing.sorted().map { RuleApp(it, unlaunchableLabel, launchable = false) }
        configured = matched + hidden
        all = if (hidden.isEmpty()) launchableApps else launchableApps + hidden
    }

    fun filter(searchQuery: String, onlyConfigured: Boolean): List<RuleApp> {
        val candidates = if (onlyConfigured) configured else all
        val query = searchQuery.trim().lowercase()
        return if (query.isEmpty()) candidates else candidates.filter {
            it.matches(query) || summaries[it.packageName]?.contains(query, ignoreCase = true) == true
        }
    }
}
