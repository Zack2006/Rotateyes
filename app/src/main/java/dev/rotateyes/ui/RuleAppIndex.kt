// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.RuleScreenScope
import dev.rotateyes.rotation.RuleStatus
import dev.rotateyes.rotation.RuleTrace

internal enum class RuleTiming(val label: String) {
    NONE("无配置"), LAUNCH("启动时"), FULL("使用全程")
}

/** Selecting NONE hides the draft. Only confirmation can turn it into a deletion. */
internal data class RuleSelection(
    val rule: AppRotationRule = AppRotationRule.DEFAULT,
    val timing: RuleTiming = if (rule == AppRotationRule.DEFAULT) RuleTiming.NONE else RuleTiming.FULL,
    val dynamic: Boolean = rule in dynamicChoices
) {
    val launchOnly get() = timing == RuleTiming.LAUNCH
    val configured get() = timing != RuleTiming.NONE && rule != AppRotationRule.DEFAULT
    val canSave get() = configured && (if (dynamic) rule in dynamicChoices else rule.isFixedDirection())

    fun confirmed(existingRule: Boolean): RuleSelection? = when {
        timing == RuleTiming.NONE && existingRule -> RuleSelection()
        canSave -> this
        else -> null
    }

    // A hidden choice from the other segment must never get saved.
    fun showDynamic(value: Boolean): RuleSelection =
        if (dynamic == value) this else RuleSelection(timing = timing, dynamic = value)

    fun summary(scope: RuleScreenScope): String {
        if (!configured) return ""
        if (rule == AppRotationRule.LOCK_CURRENT) return scope.shortPrefixZh + "旧版 · 锁定当前方向"
        return "${scope.shortPrefixZh}${timing.label} · ${rule.shortLabel}"
    }

    fun preview(): String {
        if (timing == RuleTiming.NONE) return ""
        if (!canSave) return if (dynamic) "请选择旋转方式。" else "请选择方向。"
        val action = when (rule) {
            AppRotationRule.FOLLOW_ROTATEYES -> return if (launchOnly) {
                "启动时校准一次，需要开启智能旋转。"
            } else {
                "开启智能旋转后，按人脸方向旋转，直到离开应用。"
            }
            AppRotationRule.SYSTEM_NATIVE -> "沿用系统的自动旋转或方向锁定设置"
            AppRotationRule.SYSTEM_AUTO_ROTATE -> "根据设备姿态自动旋转"
            else -> rule.shortLabel
        }
        val duration = if (launchOnly) "方向稳定后结束。" else "持续到离开应用。"
        val note = if (rule.isFixedDirection()) "固定期间不跟随人脸。" else ""
        return "$action，$duration$note"
    }

    companion object {
        fun fromStored(rule: AppRotationRule, launchOnly: Boolean): RuleSelection = when {
            rule == AppRotationRule.DEFAULT -> RuleSelection()
            launchOnly -> RuleSelection(rule, RuleTiming.LAUNCH)
            else -> RuleSelection(rule)
        }

        val dynamicChoices = listOf(
            AppRotationRule.SYSTEM_NATIVE,
            AppRotationRule.FOLLOW_ROTATEYES,
            AppRotationRule.SYSTEM_AUTO_ROTATE
        )
    }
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
        status == RuleStatus.BACKEND_MISMATCH || status == RuleStatus.MISSING_PERMISSION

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
                RuleStatus.GRAVITY -> "听陀螺仪"
                RuleStatus.SYSTEM -> "听系统控制中心设置"
                RuleStatus.ROTATEYES -> "听 Rotateyes"
                RuleStatus.INACTIVE -> "智能旋转未开启"
                RuleStatus.MASTER -> "启动规则已完成"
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
    private val summaries: Map<String, String> = emptyMap()
) {
    private val configured: List<RuleApp>
    private val all: List<RuleApp>
    val size get() = all.size

    init {
        val missing = configuredPackages.toMutableSet()
        val matched = launchableApps.filter { missing.remove(it.packageName) }
        val hidden = missing.sorted().map { RuleApp(it, "未找到启动入口", launchable = false) }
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
