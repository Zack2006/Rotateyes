// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import dev.rotateyes.ui.RuleApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale

/**
 * Owns incremental launchable-application catalog loading and bounded icon LRU cache for the
 * per-app rules screen. Uses PackageManager.getChangedPackages() sequence numbers so returning
 * to the tab incurs zero full package rescans when nothing was installed or removed.
 */
internal class LaunchableAppCatalog(
    private val appContext: Context,
    private val appScope: CoroutineScope
) {
    // Keep rows and their icons in the same generation. A late icon load from a removed
    // package may complete in its old cache, but cannot overwrite the new application's icon.
    internal class AppCatalog(val apps: List<RuleApp>, val sequence: Int, val locales: String) {
        val icons = object : LruCache<String, ImageBitmap>(6 * 1024 * 1024) {
            override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
        }
    }

    private val _catalog = MutableStateFlow(AppCatalog(emptyList(), -1, ""))
    val catalog: StateFlow<AppCatalog> = _catalog.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _failed = MutableStateFlow(false)
    val failed: StateFlow<Boolean> = _failed.asStateFlow()

    private var reloadJob: Job? = null

    fun ensureLoaded() {
        if (reloadJob?.isActive != true) reload(force = false)
    }

    fun reload(force: Boolean = true) {
        reloadJob?.cancel()
        val last = _catalog.value
        val locales = appContext.resources.configuration.locales.toLanguageTags()
        _loading.value = last.apps.isEmpty()
        _failed.value = false
        reloadJob = appScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                // Check once when the picker becomes visible. No permanent package receiver,
                // and no full scan just for switching tabs or returning from permission settings.
                val sequence = runCatching {
                    appContext.packageManager.getChangedPackages(last.sequence.coerceAtLeast(0))
                        ?.sequenceNumber ?: last.sequence.coerceAtLeast(0)
                }.getOrDefault(-1)
                if (!force && sequence >= 0 && sequence == last.sequence && locales == last.locales) last
                else queryLaunchableApps()?.let { AppCatalog(it, sequence, locales) }
            }
            if (loaded != null) _catalog.value = loaded
            _failed.value = loaded == null
            _loading.value = false
        }
    }

    fun evictIcons() {
        _catalog.value.icons.evictAll()
    }

    private suspend fun queryLaunchableApps(): List<RuleApp>? {
        val pm = appContext.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
        }.getOrNull() ?: return null

        val seen = HashSet<String>(resolved.size)
        val entries = ArrayList<RuleApp>(resolved.size)
        for (info in resolved) {
            currentCoroutineContext().ensureActive()
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == appContext.packageName || !seen.add(pkg)) continue
            val label = runCatching { info.loadLabel(pm)?.toString().orEmpty() }.getOrDefault(pkg)
                .ifBlank { pkg }
            entries += RuleApp(pkg, label)
        }
        val collator = Collator.getInstance(Locale.CHINA).apply {
            strength = Collator.PRIMARY
        }
        entries.sortWith { a, b ->
            val cmp = collator.compare(a.label, b.label)
            if (cmp != 0) cmp else a.packageName.compareTo(b.packageName)
        }
        return entries
    }
}
