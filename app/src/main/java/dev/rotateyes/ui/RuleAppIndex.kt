// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

internal data class RuleApp(
    val packageName: String,
    val label: String,
    val launchable: Boolean = true
) {
    val normalizedLabel = label.lowercase()
    private val normalizedPackage = packageName.lowercase()

    fun matches(query: String): Boolean = normalizedLabel.contains(query) || normalizedPackage.contains(query)
}

/** Pin configured packages and keep hidden/uninstalled entries individually editable. */
internal class RuleAppIndex(launchableApps: List<RuleApp>, configuredPackages: Set<String>) {
    private val configured: List<RuleApp>
    private val all: List<RuleApp>
    val size get() = all.size

    init {
        val missing = configuredPackages.toMutableSet()
        val (pinned, others) = launchableApps.partition { missing.remove(it.packageName) }
        configured = pinned + missing.sorted().map { RuleApp(it, "未找到启动入口", launchable = false) }
        all = configured + others
    }

    fun filter(searchQuery: String, onlyConfigured: Boolean): List<RuleApp> {
        val candidates = if (onlyConfigured) configured else all
        val query = searchQuery.trim().lowercase()
        return if (query.isEmpty()) candidates else candidates.filter { it.matches(query) }
    }
}
