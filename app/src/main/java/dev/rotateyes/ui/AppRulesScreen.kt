// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.app.AppContainer
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.rotation.RuleStatus
import dev.rotateyes.service.LauncherGuardAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val IconDecodeDispatcher = Dispatchers.IO.limitedParallelism(3)

/** Independent per-app overrides. Foldables maintain a separate choice for each display. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppRulesScreen(
    modifier: Modifier,
    onOpenDiagnostics: () -> Unit,
    container: AppContainer,
    permissions: PermissionSnapshot,
    onRequestCamera: () -> Unit,
    onRequestAccessibilityGuard: () -> Unit,
    onRequestWriteSettings: () -> Unit,
    onRequestOverlay: () -> Unit,
    onOpenAppDetails: () -> Unit
) {
    val appContext = LocalContext.current.applicationContext
    val settings by container.settings.collectAsStateWithLifecycle()
    val accessibilityLive by LauncherGuardAccessibilityService.isRunning.collectAsStateWithLifecycle()
    val ruleTrace by container.ruleTrace.collectAsStateWithLifecycle()
    val catalog by container.catalog.collectAsStateWithLifecycle()
    val installedApps = catalog.apps
    val loadingApps by container.launchableAppsLoading.collectAsStateWithLifecycle()
    val loadFailed by container.launchableAppsFailed.collectAsStateWithLifecycle()

    val geometry = remember(LocalConfiguration.current) { container.currentDisplayGeometry() }
    val hasRotationPerm = permissions.writeSettingsGranted || permissions.overlayGranted
    val formFactor = remember(geometry) { container.currentDeviceFormFactor(geometry) }
    val isFoldable = formFactor == DeviceFormFactor.FOLDABLE
    val iconPx = with(LocalDensity.current) { 38.dp.roundToPx().coerceIn(72, 160) }

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var onlyConfigured by rememberSaveable { mutableStateOf(false) }
    var editingPackage by rememberSaveable { mutableStateOf<String?>(null) }
    var editingLabel by rememberSaveable { mutableStateOf("") }
    var editingLaunchable by rememberSaveable { mutableStateOf(true) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val iconCache = catalog.icons

    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        container.ensureLaunchableAppsLoaded()
    }

    val rules = settings.perAppRules
    val configuredCount = rules.size
    val needsOverlayForRules = remember(rules, isFoldable, geometry.foldProfile, permissions.overlayGranted) {
        !permissions.overlayGranted && rules.values.any { entry ->
            if (isFoldable) entry.outer != AppRotationRule.DEFAULT || entry.inner != AppRotationRule.DEFAULT
            else entry.ruleFor(geometry.foldProfile) != AppRotationRule.DEFAULT
        }
    }
    val needsGravityPermission = remember(rules, isFoldable, geometry, permissions.writeSettingsGranted) {
        !permissions.writeSettingsGranted && rules.values.any { entry ->
            (geometry.isLargeScreen && entry.ruleFor(geometry.foldProfile) == AppRotationRule.SYSTEM_AUTO_ROTATE) ||
                (isFoldable && entry.inner == AppRotationRule.SYSTEM_AUTO_ROTATE)
        }
    }
    val needsCameraPermission = remember(rules, isFoldable, geometry.foldProfile, permissions.cameraGranted) {
        !permissions.cameraGranted && rules.values.any { it.needsCamera(isFoldable, geometry.foldProfile) }
    }
    val showPermissions = permissions.loaded && (!accessibilityLive || !hasRotationPerm ||
        needsOverlayForRules || needsGravityPermission || needsCameraPermission)
    val latest = remember(ruleTrace.packageName, ruleTrace.status, installedApps) {
        RecentRuleResult.from(ruleTrace, installedApps)
    }
    val summaries = remember(rules, geometry.foldProfile, isFoldable) {
        rules.mapValues { (_, entry) -> entry.summary(isFoldable, geometry.foldProfile) }
    }
    val index = remember(installedApps, summaries) { RuleAppIndex(installedApps, summaries.keys, summaries) }
    val filteredApps = remember(index, searchQuery, onlyConfigured) {
        index.filter(searchQuery, onlyConfigured)
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        val availableWidth = maxWidth
        val columns = when {
            availableWidth >= 960.dp -> 3
            availableWidth >= 520.dp -> 2
            else -> 1
        }
        val wideToolbar = availableWidth >= 600.dp
        val maxContentWidth = if (columns >= 3) 1140.dp else 960.dp
        val chunkedApps = remember(filteredApps, columns) {
            if (columns == 1) emptyList() else filteredApps.chunked(columns)
        }

        val searchField: @Composable (Modifier) -> Unit = { fieldModifier ->
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = fieldModifier,
                shape = RoundedCornerShape(14.dp),
                singleLine = true,
                placeholder = { Text("搜索应用、包名或规则", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "清除搜索")
                        }
                    }
                }
            )
        }

        val filterChips: @Composable () -> Unit = {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = !onlyConfigured,
                    onClick = { onlyConfigured = false },
                    label = { Text("全部 (${index.size})", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = onlyConfigured,
                    onClick = { onlyConfigured = true },
                    label = { Text("已配置 ($configuredCount)", maxLines = 1, softWrap = false) }
                )
                if (configuredCount > 0) {
                    TextButton(
                        onClick = { confirmClear = true }
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("清空", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        LazyColumn(
            modifier = Modifier
                .widthIn(max = maxContentWidth)
                .fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (latest != null || showPermissions) {
                item(key = "header_status") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (latest != null) RecentRuleRow(latest, onOpenDiagnostics)
                        if (showPermissions) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = when {
                                            !accessibilityLive && permissions.accessibilityGuardEnabled ->
                                                "无障碍服务已断开，请在系统设置中重新开关"
                                            !accessibilityLive -> "开启窗口感知无障碍后，规则才能随应用切换"
                                            !hasRotationPerm -> "控制方向需允许修改系统设置或显示悬浮窗"
                                            needsOverlayForRules -> "自定义规则（动态与固定）需要「悬浮窗权限」，否则锁死竖屏/横屏的应用和游戏会忽略规则"
                                            needsGravityPermission -> "大屏/内屏依据重力传感器建议允许修改系统设置"
                                            else -> "「依据 Rotateyes」需要相机权限"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (!accessibilityLive) {
                                            FilledTonalButton(onClick = onRequestAccessibilityGuard) {
                                                Text(if (permissions.accessibilityGuardEnabled) "重新连接" else "开启无障碍")
                                            }
                                            if (!permissions.accessibilityGuardEnabled) {
                                                OutlinedButton(onClick = onOpenAppDetails) { Text("受限设置") }
                                            }
                                        } else {
                                            if (needsOverlayForRules || (!hasRotationPerm && !needsGravityPermission)) {
                                                FilledTonalButton(onClick = onRequestOverlay) { Text("授予悬浮窗权限") }
                                            }
                                            if (!hasRotationPerm || needsGravityPermission) {
                                                FilledTonalButton(onClick = onRequestWriteSettings) { Text("修改系统设置") }
                                            }
                                        }
                                        if (needsCameraPermission) {
                                            FilledTonalButton(onClick = onRequestCamera) { Text("授予相机权限") }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (wideToolbar) {
                item(key = "header_toolbar_wide") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        searchField(Modifier.weight(1f))
                        filterChips()
                    }
                }
            } else {
                item(key = "header_search") {
                    searchField(Modifier.fillMaxWidth())
                }
                item(key = "header_filters") {
                    filterChips()
                }
            }

            if (loadFailed && !loadingApps) {
                item(key = "state_failure") {
                    OutlinedButton(onClick = { container.reloadLaunchableApps() }, modifier = Modifier.fillMaxWidth()) {
                        Text("读取应用列表失败，点击重试")
                    }
                }
            }
            if (loadingApps && installedApps.isEmpty()) {
                item(key = "state_loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                }
            } else if (filteredApps.isEmpty()) {
                item(key = "state_empty") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (onlyConfigured && configuredCount == 0) "暂无自定义规则" else "未找到匹配应用",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else if (columns == 1) {
                items(
                    items = filteredApps,
                    key = { it.packageName },
                    contentType = { "app_rule_row" }
                ) { app ->
                    AppRuleRow(
                        app = app,
                        iconCache = iconCache,
                        iconPx = iconPx,
                        summary = summaries[app.packageName],
                        onClick = {
                            editingPackage = app.packageName
                            editingLabel = app.label
                            editingLaunchable = app.launchable
                        }
                    )
                }
                item(key = "footer_spacer") {
                    Spacer(modifier = Modifier.height(12.dp))
                }
            } else {
                items(
                    items = chunkedApps,
                    key = { row -> row.first().packageName },
                    contentType = { "app_rule_grid_row" }
                ) { rowApps ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowApps.forEach { app ->
                            AppRuleRow(
                                app = app,
                                iconCache = iconCache,
                                iconPx = iconPx,
                                summary = summaries[app.packageName],
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    editingPackage = app.packageName
                                    editingLabel = app.label
                                    editingLaunchable = app.launchable
                                }
                            )
                        }
                        repeat(columns - rowApps.size) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
                item(key = "footer_spacer") {
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }

    if (confirmClear && configuredCount > 0) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空全部应用规则？") },
            text = { Text("将删除全部 ${configuredCount} 条规则，包括搜索结果以外的规则。此操作无法撤销。") },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    container.clearAllPerAppRulesAndApply {
                        Toast.makeText(appContext, "已清空应用规则", Toast.LENGTH_SHORT).show()
                    }
                }) {
                    Text("全部清空", color = MaterialTheme.colorScheme.error)
                }
            }
        )
    }

    editingPackage?.let { packageName ->
        val targetApp = RuleApp(packageName, editingLabel, launchable = editingLaunchable)
        AppRulePickerDialog(
            app = targetApp,
            initialRules = rules[packageName] ?: AppScreenRules(),
            isFoldable = isFoldable,
            geometry = geometry,
            suggestOverlay = !permissions.overlayGranted,
            writeSettingsGranted = permissions.writeSettingsGranted,
            cameraGranted = permissions.cameraGranted,
            onRequestCamera = onRequestCamera,
            onRequestWriteSettings = onRequestWriteSettings,
            onRequestOverlay = onRequestOverlay,
            onSaveRule = { selected ->
                editingPackage = null
                container.savePerAppRuleAndApply(
                    packageName = packageName,
                    rules = selected,
                    onCommitted = {
                        val message = if (selected.configured) {
                            "已保存 · ${selected.summary(isFoldable, geometry.foldProfile)}"
                        } else {
                            "已删除规则"
                        }
                        Toast.makeText(appContext, "${targetApp.label}  $message", Toast.LENGTH_SHORT).show()
                    }
                )
            },
            onDismiss = { editingPackage = null }
        )
    }
}

@Composable
private fun RecentRuleRow(result: RecentRuleResult, onOpenDiagnostics: () -> Unit) {
    val action = if (result.showDiagnostics) {
        Modifier.clickable(role = Role.Button, onClick = onOpenDiagnostics).heightIn(min = 48.dp)
    } else {
        Modifier
    }
    Row(
        modifier = Modifier.fillMaxWidth().then(action).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (result.showDiagnostics || result.status == RuleStatus.MATCHED) {
            Icon(
                if (result.showDiagnostics) Icons.Default.Warning else Icons.Default.CheckCircle,
                contentDescription = null,
                tint = if (result.showDiagnostics) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
        }
        Text(
            text = result.app,
            modifier = Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = if (result.showDiagnostics) "${result.outcome} · 去诊断" else result.outcome,
            style = MaterialTheme.typography.bodySmall,
            color = if (result.showDiagnostics) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun AppRuleRow(
    app: RuleApp,
    iconCache: LruCache<String, ImageBitmap>,
    iconPx: Int,
    summary: String?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    // Decode only visible rows with bounded parallelism; scrolling back reuses the shared cache.
    val appContext = LocalContext.current.applicationContext
    val iconKey = remember(app.packageName, iconPx) { "${app.packageName}:$iconPx" }
    var icon by remember(iconKey, iconCache) {
        mutableStateOf(if (app.launchable) iconCache.get(iconKey) else null)
    }
    LaunchedEffect(app.packageName, iconPx, iconCache) {
        if (!app.launchable || icon != null) return@LaunchedEffect
        val loaded = withContext(IconDecodeDispatcher) {
            runCatching {
                val drawable = appContext.packageManager.getApplicationIcon(app.packageName)
                drawableToSmallBitmap(drawable, iconPx)?.asImageBitmap()
            }.getOrNull()
        }
        if (loaded != null) {
            iconCache.put(iconKey, loaded)
            icon = loaded
        }
    }
    val isCustom = summary != null
    Card(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 66.dp),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isCustom) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.50f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 66.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val bitmap = icon
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = null,
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(10.dp))
                    )
                } else if (!app.launchable) {
                    Surface(
                        modifier = Modifier.size(38.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                } else {
                    Surface(
                        modifier = Modifier.size(38.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {}
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = app.label,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = app.packageName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (summary != null) {
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

private val screenDraftSaver = listSaver<ScreenRuleDraft, String>(
    save = { draft ->
        buildList {
            add(draft.editing.name)
            for (selection in listOf(draft.outer, draft.inner)) {
                add(selection.mode?.name.orEmpty())
                add(selection.fixed?.name.orEmpty())
                add(selection.dynamic?.name.orEmpty())
            }
        }
    },
    restore = { values ->
        fun selection(offset: Int) = RuleSelection(
            mode = RuleMode.entries.firstOrNull { it.name == values[offset] },
            fixed = AppRotationRule.entries.firstOrNull { it.name == values[offset + 1] },
            dynamic = AppRotationRule.entries.firstOrNull { it.name == values[offset + 2] }
        )
        if (values.size != 7) null else DisplayFoldProfile.entries.firstOrNull { it.name == values[0] }?.let {
            ScreenRuleDraft(it, selection(1), selection(4))
        }
    }
)

private val fixedChoices = listOf(
    AppRotationRule.FORCE_PORTRAIT to "竖屏",
    AppRotationRule.FORCE_REVERSE_PORTRAIT to "倒置",
    AppRotationRule.FORCE_LANDSCAPE_LEFT to "左横",
    AppRotationRule.FORCE_LANDSCAPE_RIGHT to "右横"
)

@Composable
private fun AppRulePickerDialog(
    app: RuleApp,
    initialRules: AppScreenRules,
    isFoldable: Boolean,
    geometry: DisplayGeometry,
    suggestOverlay: Boolean,
    writeSettingsGranted: Boolean,
    cameraGranted: Boolean,
    onRequestCamera: () -> Unit,
    onRequestWriteSettings: () -> Unit,
    onRequestOverlay: () -> Unit,
    onSaveRule: (AppScreenRules) -> Unit,
    onDismiss: () -> Unit
) {
    var draft by rememberSaveable(app.packageName, initialRules, stateSaver = screenDraftSaver) {
        mutableStateOf(ScreenRuleDraft.fromStored(initialRules, geometry.foldProfile))
    }
    val selection = draft.selected
    val confirmed = draft.confirmed(initialRules, isFoldable)
    val deleting = confirmed != null && !confirmed.configured
    val removedScreen = when {
        confirmed == null || deleting || !isFoldable -> null
        initialRules.outer != AppRotationRule.DEFAULT && confirmed.outer == AppRotationRule.DEFAULT -> "外屏"
        initialRules.inner != AppRotationRule.DEFAULT && confirmed.inner == AppRotationRule.DEFAULT -> "内屏"
        else -> null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    app.label,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!app.launchable) {
                    Text(
                        text = app.packageName,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        },
        text = {
            // Keep the save action visible while the entire editor scrolls on short displays.
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (isFoldable) {
                    RuleSegments(
                        options = listOf(DisplayFoldProfile.OUTER_OR_SLAB, DisplayFoldProfile.INNER_UNFOLDED),
                        current = draft.editing,
                        label = { if (it == DisplayFoldProfile.OUTER_OR_SLAB) "外屏设置" else "内屏设置" },
                        prominent = false
                    ) { draft = draft.copy(editing = it) }
                }
                RuleSegments(
                    options = RuleMode.entries,
                    current = selection.mode,
                    label = { it.label },
                    prominent = true
                ) { draft = draft.update(selection.copy(mode = it)) }

                when (selection.mode) {
                    RuleMode.DYNAMIC -> Column(modifier = Modifier.selectableGroup()) {
                        RuleSelection.dynamicChoices.forEach { rule ->
                            RuleRadioOption(rule.shortLabel, selection.dynamic == rule) {
                                draft = draft.update(selection.copy(dynamic = rule))
                            }
                        }
                    }
                    RuleMode.FIXED -> FixedDirectionChoices(selection.fixed) {
                        draft = draft.update(selection.copy(fixed = it))
                    }
                    RuleMode.NONE, null -> Unit
                }

                val message = if (deleting) {
                    if (isFoldable || initialRules.outer != initialRules.inner) {
                        "确认后将删除此应用的全部规则。"
                    } else "确认后将删除这条规则。"
                } else selection.preview(if (isFoldable) draft.editing else null)
                if (message.isNotBlank()) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (isFoldable && draft.other.rule == null) {
                    Text(
                        if (draft.editingInner) "请补全外屏设置或选无配置。" else "请补全内屏设置或选无配置。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (removedScreen != null) {
                    Text("保存后将删除${removedScreen}规则。", style = MaterialTheme.typography.bodySmall)
                }
                val needsInnerGravityPerm = selection.rule == AppRotationRule.SYSTEM_AUTO_ROTATE &&
                    !writeSettingsGranted && (
                    (geometry.isLargeScreen && draft.editing == geometry.foldProfile) ||
                        (isFoldable && draft.editing == DisplayFoldProfile.INNER_UNFOLDED)
                    )
                val needsRuleOverlay = selection.rule != null &&
                    selection.rule != AppRotationRule.DEFAULT &&
                    suggestOverlay
                if (selection.needsCamera && !cameraGranted) {
                    FilledTonalButton(onClick = onRequestCamera) { Text("授予相机权限") }
                }
                if (needsRuleOverlay) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "自定义规则（动态与固定）需要「悬浮窗权限」，否则锁死竖屏或横屏的应用和游戏会忽略规则。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        FilledTonalButton(onClick = onRequestOverlay) {
                            Text("授予悬浮窗权限")
                        }
                    }
                } else if (needsInnerGravityPerm) {
                    FilledTonalButton(onClick = onRequestWriteSettings) {
                        Text("授予修改系统设置（大屏/内屏建议）")
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            if (confirmed != null && deleting) {
                TextButton(onClick = { onSaveRule(confirmed) }) {
                    Text("删除规则", color = MaterialTheme.colorScheme.error)
                }
            } else {
                Button(
                    onClick = { confirmed?.let(onSaveRule) },
                    enabled = confirmed != null
                ) { Text("保存") }
            }
        }
    )
}

@Composable
private fun <T> RuleSegments(
    options: List<T>,
    current: T?,
    label: (T) -> String,
    prominent: Boolean,
    onChange: (T) -> Unit
) {
    val background = if (prominent) {
        Modifier.clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceVariant).padding(3.dp)
    } else Modifier
    Row(modifier = Modifier.fillMaxWidth().selectableGroup().then(background)) {
        options.forEach { option ->
            val selected = option == current
            Box(
                modifier = Modifier.weight(1f)
                    .clip(if (prominent) MaterialTheme.shapes.small else RoundedCornerShape(0.dp))
                    .background(if (prominent && selected) MaterialTheme.colorScheme.primary else Color.Transparent)
                    .selectable(selected, role = if (prominent) Role.RadioButton else Role.Tab) { onChange(option) }
                    .heightIn(min = 48.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label(option),
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    color = when {
                        !selected -> MaterialTheme.colorScheme.onSurfaceVariant
                        prominent -> MaterialTheme.colorScheme.onPrimary
                        else -> MaterialTheme.colorScheme.primary
                    }
                )
                if (!prominent) {
                    HorizontalDivider(
                        modifier = Modifier.align(Alignment.BottomCenter),
                        thickness = if (selected) 3.dp else 1.dp,
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun FixedDirectionChoices(rule: AppRotationRule?, onSelect: (AppRotationRule) -> Unit) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val minCardWidth = maxOf(48.dp, (30 * LocalConfiguration.current.fontScale).dp)
        val columns = if (maxWidth >= minCardWidth * 4 + 18.dp) 4 else 2
        Column(
            modifier = Modifier.selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            fixedChoices.chunked(columns).forEach { choices ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    choices.forEach { (direction, title) ->
                        FixedDirectionVisualCard(
                            orientation = requireNotNull(DisplayGeometry.resolveSemanticFixedOrientation(direction, false)),
                            title = title,
                            selected = rule == direction,
                            modifier = Modifier.weight(1f),
                            onClick = { onSelect(direction) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RuleRadioOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 48.dp).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun FixedDirectionVisualCard(
    orientation: ScreenOrientation,
    title: String,
    selected: Boolean,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surface
    }
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val contentColor = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val accentColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(if (selected) 1.8.dp else 1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            PhoneOrientationDiagram(
                orientation = orientation,
                frameColor = contentColor,
                screenFillColor = accentColor.copy(alpha = if (selected) 0.14f else 0.08f),
                cameraColor = if (selected) MaterialTheme.colorScheme.primary else contentColor
            )
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = contentColor
            )
        }
    }
}

/**
 * Clean vector schematic of a modern punch-hole slab smartphone rotated to one of the 4
 * Android [ScreenOrientation] states:
 * - [ScreenOrientation.PORTRAIT] (0°): vertical phone, circular camera punch-hole at TOP
 * - [ScreenOrientation.REVERSE_PORTRAIT] (180°): vertical phone, circular camera punch-hole at BOTTOM
 * - [ScreenOrientation.LANDSCAPE] (90° CCW): horizontal phone, circular camera punch-hole at LEFT
 * - [ScreenOrientation.REVERSE_LANDSCAPE] (270° CCW): horizontal phone, circular camera punch-hole at RIGHT
 */
@Composable
private fun PhoneOrientationDiagram(
    orientation: ScreenOrientation,
    frameColor: Color,
    screenFillColor: Color,
    cameraColor: Color
) {
    ComposeCanvas(modifier = Modifier.size(36.dp)) {
        val isHorizontal = orientation == ScreenOrientation.LANDSCAPE ||
            orientation == ScreenOrientation.REVERSE_LANDSCAPE

        val bodyW = if (isHorizontal) size.width * 0.88f else size.width * 0.50f
        val bodyH = if (isHorizontal) size.height * 0.50f else size.height * 0.88f
        val left = (size.width - bodyW) / 2f
        val top = (size.height - bodyH) / 2f
        val corner = CornerRadius(6.dp.toPx(), 6.dp.toPx())

        // Inner screen fill
        val inset = 2.5.dp.toPx()
        drawRoundRect(
            color = screenFillColor,
            topLeft = Offset(left + inset, top + inset),
            size = Size(bodyW - inset * 2f, bodyH - inset * 2f),
            cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
        )

        // Outer phone body outline
        drawRoundRect(
            color = frameColor,
            topLeft = Offset(left, top),
            size = Size(bodyW, bodyH),
            cornerRadius = corner,
            style = Stroke(width = 1.8.dp.toPx())
        )

        // Prominent circular front-camera punch-hole marking the physical top edge of the phone
        val holeRadius = 2.6.dp.toPx()
        val holeEdgeOffset = 6.dp.toPx()
        val holeCenter = when (orientation) {
            ScreenOrientation.PORTRAIT ->
                Offset(left + bodyW / 2f, top + holeEdgeOffset)
            ScreenOrientation.REVERSE_PORTRAIT ->
                Offset(left + bodyW / 2f, top + bodyH - holeEdgeOffset)
            ScreenOrientation.LANDSCAPE ->
                Offset(left + holeEdgeOffset, top + bodyH / 2f)
            ScreenOrientation.REVERSE_LANDSCAPE ->
                Offset(left + bodyW - holeEdgeOffset, top + bodyH / 2f)
        }
        drawCircle(
            color = cameraColor,
            radius = holeRadius,
            center = holeCenter
        )

        // Subtle opposite-edge bottom pill/chin bar so phone top vs bottom reads instantly at a glance
        val barThick = 1.6.dp.toPx()
        val barLen = 8.dp.toPx()
        val barOffset = 4.5.dp.toPx()
        val barColor = frameColor.copy(alpha = 0.45f)
        when (orientation) {
            ScreenOrientation.PORTRAIT -> drawRoundRect(
                color = barColor,
                topLeft = Offset(left + (bodyW - barLen) / 2f, top + bodyH - barOffset - barThick / 2f),
                size = Size(barLen, barThick),
                cornerRadius = CornerRadius(barThick, barThick)
            )
            ScreenOrientation.REVERSE_PORTRAIT -> drawRoundRect(
                color = barColor,
                topLeft = Offset(left + (bodyW - barLen) / 2f, top + barOffset - barThick / 2f),
                size = Size(barLen, barThick),
                cornerRadius = CornerRadius(barThick, barThick)
            )
            ScreenOrientation.LANDSCAPE -> drawRoundRect(
                color = barColor,
                topLeft = Offset(left + bodyW - barOffset - barThick / 2f, top + (bodyH - barLen) / 2f),
                size = Size(barThick, barLen),
                cornerRadius = CornerRadius(barThick, barThick)
            )
            ScreenOrientation.REVERSE_LANDSCAPE -> drawRoundRect(
                color = barColor,
                topLeft = Offset(left + barOffset - barThick / 2f, top + (bodyH - barLen) / 2f),
                size = Size(barThick, barLen),
                cornerRadius = CornerRadius(barThick, barThick)
            )
        }
    }
}

private fun drawableToSmallBitmap(drawable: Drawable?, sizePx: Int): Bitmap? {
    if (drawable == null) return null
    if (drawable is BitmapDrawable && drawable.bitmap != null &&
        drawable.bitmap.width <= sizePx * 2 && drawable.bitmap.height <= sizePx * 2
    ) {
        return drawable.bitmap
    }
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    drawable.setBounds(0, 0, sizePx, sizePx)
    drawable.draw(canvas)
    return bmp
}
