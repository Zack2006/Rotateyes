// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.app.AppContainer
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.RuleScreenScope
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.rotation.RuleStatus
import dev.rotateyes.service.LauncherGuardAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Dedicated per-app custom orientation & whitelist management tab.
 *
 * Works BOTH:
 * - Alongside AI face rotation (whitelist apps to follow system / force gyroscope / lock / fix direction)
 * - As a standalone 0-camera orientation utility even when the AI face-rotation master switch is OFF.
 *
 * On foldable devices, Scheme A lets each configured rule optionally target Both / Outer Only / Inner Only,
 * with automatic semantic orientation mapping on wide landscape-natural inner screens. On standard slab
 * phones and tablets, all foldable scope controls are completely hidden.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppRulesScreen(
    modifier: Modifier,
    onOpenDiagnostics: () -> Unit,
    container: AppContainer,
    permissions: PermissionSnapshot,
    onRequestAccessibilityGuard: () -> Unit,
    onRequestWriteSettings: () -> Unit,
    onRequestOverlay: () -> Unit,
    onOpenAppDetails: () -> Unit
) {
    val context = LocalContext.current
    val settings by container.settings.collectAsStateWithLifecycle()
    val accessibilityLive by LauncherGuardAccessibilityService.isRunning.collectAsStateWithLifecycle()
    val ruleTrace by container.ruleTrace.collectAsStateWithLifecycle()

    val geometry = remember(LocalConfiguration.current) { container.currentDisplayGeometry() }
    val hasRotationPerm = permissions.writeSettingsGranted || permissions.overlayGranted
    val formFactor = remember(geometry) { container.currentDeviceFormFactor(geometry) }
    val isFoldable = formFactor == DeviceFormFactor.FOLDABLE

    var installedApps by remember { mutableStateOf<List<RuleApp>>(emptyList()) }
    var loadingApps by remember { mutableStateOf(true) }
    var loadFailed by remember { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var onlyConfigured by rememberSaveable { mutableStateOf(false) }
    var editingPackage by rememberSaveable { mutableStateOf<String?>(null) }
    var editingLabel by rememberSaveable { mutableStateOf("") }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val iconCache = remember { LruCache<String, ImageBitmap>(32) }

    LaunchedEffect(loadingApps) {
        if (!loadingApps) return@LaunchedEffect
        val apps = withContext(Dispatchers.IO) { loadLaunchableApps(context) }
        loadFailed = apps == null
        installedApps = apps.orEmpty()
        loadingApps = false
    }

    val rules = settings.perAppRules
    val launchOnlyApps = settings.perAppLaunchOnly
    val ruleScopes = settings.perAppRuleScopes
    val configuredCount = rules.size
    val needsGravityPermission = remember(rules, ruleScopes, geometry, permissions.writeSettingsGranted) {
        geometry.isLargeScreen && !permissions.writeSettingsGranted && rules.any { (pkg, entry) ->
            ruleScopes[pkg]?.matches(geometry.foldProfile) != false && entry == AppRotationRule.SYSTEM_AUTO_ROTATE
        }
    }
    val showPermissions = !accessibilityLive || !hasRotationPerm || needsGravityPermission
    val latest = remember(ruleTrace.packageName, ruleTrace.status, installedApps) {
        RecentRuleResult.from(ruleTrace, installedApps)
    }
    val summaries = remember(rules, launchOnlyApps, ruleScopes, isFoldable) {
        rules.mapValues { (pkg, entry) ->
            val scope = if (isFoldable) ruleScopes[pkg] else null
            RuleSelection.fromStored(entry, pkg in launchOnlyApps).summary(scope ?: RuleScreenScope.BOTH)
        }
    }
    val index = remember(installedApps, summaries) { RuleAppIndex(installedApps, summaries.keys, summaries) }
    val filteredApps = remember(index, searchQuery, onlyConfigured) {
        index.filter(searchQuery, onlyConfigured)
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .widthIn(max = 800.dp)
                .fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "header_description") {
                Text(
                    text = "应用规则不受总开关影响，独立配置",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (latest != null || showPermissions) {
                item(key = "header_status") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (latest != null) RecentRuleRow(latest, onOpenDiagnostics)
                        if (showPermissions) {
                            Text(
                                text = when {
                                    !accessibilityLive && permissions.accessibilityGuardEnabled ->
                                        "无障碍服务已断开，请在系统设置中重新开关"
                                    !accessibilityLive -> "开启窗口感知无障碍后，规则才能随应用切换"
                                    needsGravityPermission -> "大屏听陀螺仪需允许修改系统设置"
                                    else -> "控制方向需允许修改系统设置或显示悬浮窗"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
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
                                    FilledTonalButton(onClick = onRequestWriteSettings) { Text("修改系统设置") }
                                    if (!hasRotationPerm && !needsGravityPermission) {
                                        OutlinedButton(onClick = onRequestOverlay) { Text("悬浮窗权限") }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "header_search") {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("搜索应用、包名或规则") },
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

            item(key = "header_filters") {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = !onlyConfigured,
                        onClick = { onlyConfigured = false },
                        label = { Text("全部 (${index.size})") }
                    )
                    FilterChip(
                        selected = onlyConfigured,
                        onClick = { onlyConfigured = true },
                        label = { Text("已配置 ($configuredCount)") }
                    )
                    if (configuredCount > 0) {
                        TextButton(
                            onClick = { confirmClear = true }
                        ) {
                            Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("清空", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            if (loadFailed && !loadingApps) {
                item(key = "state_failure") {
                    OutlinedButton(onClick = { loadingApps = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("读取应用列表失败，点击重试")
                    }
                }
            }
            if (loadingApps) {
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
            } else {
                items(filteredApps, key = { it.packageName }) { app ->
                    AppRuleRow(
                        app = app,
                        iconCache = iconCache,
                        summary = summaries[app.packageName],
                        onClick = {
                            editingPackage = app.packageName
                            editingLabel = app.label
                        }
                    )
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
                        Toast.makeText(context, "已清空应用规则", Toast.LENGTH_SHORT).show()
                    }
                }) {
                    Text("全部清空", color = MaterialTheme.colorScheme.error)
                }
            }
        )
    }

    editingPackage?.let { packageName ->
        val targetApp = RuleApp(packageName, editingLabel)
        val currentRule = rules[targetApp.packageName] ?: AppRotationRule.DEFAULT
        val currentScope = ruleScopes[targetApp.packageName] ?: RuleScreenScope.BOTH
        AppRulePickerDialog(
            app = targetApp,
            initialSelection = RuleSelection.fromStored(currentRule, packageName in launchOnlyApps),
            initialScope = currentScope,
            isFoldable = isFoldable,
            geometry = geometry,
            suggestOverlay = !permissions.overlayGranted,
            writeSettingsGranted = permissions.writeSettingsGranted,
            onRequestWriteSettings = onRequestWriteSettings,
            onRequestOverlay = onRequestOverlay,
            onSaveRule = { selected, newScope ->
                editingPackage = null
                val effectiveScope = if (isFoldable && selected.configured) newScope else RuleScreenScope.BOTH
                container.savePerAppRuleAndApply(
                    packageName = packageName,
                    rule = selected.rule,
                    launchOnly = selected.launchOnly,
                    scope = effectiveScope,
                    onCommitted = {
                        val message = if (selected.configured) {
                            "已保存 · ${selected.summary(effectiveScope)}"
                        } else {
                            "已删除规则"
                        }
                        Toast.makeText(context, "${targetApp.label}  $message", Toast.LENGTH_SHORT).show()
                    }
                )
            },
            onDismiss = { editingPackage = null }
        )
    }
}

@Composable
private fun RecentRuleRow(result: RecentRuleResult, onOpenDiagnostics: () -> Unit) {
    val action = if (result.showDiagnostics) Modifier.clickable(onClick = onOpenDiagnostics) else Modifier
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
    summary: String?,
    onClick: () -> Unit
) {
    // Decode only visible rows; scrolling back reuses a bounded screen-local cache.
    val context = LocalContext.current
    var icon by remember(app, iconCache) {
        mutableStateOf(if (app.launchable) iconCache.get(app.packageName) else null)
    }
    LaunchedEffect(app, iconCache) {
        if (!app.launchable || icon != null) return@LaunchedEffect
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val drawable = context.packageManager.getApplicationIcon(app.packageName)
                drawableToSmallBitmap(drawable, 76)?.asImageBitmap()
            }.getOrNull()
        }
        if (loaded != null) {
            iconCache.put(app.packageName, loaded)
            icon = loaded
        }
    }
    val isCustom = summary != null
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (isCustom) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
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

private val ruleSelectionSaver = listSaver<RuleSelection, String>(
    save = { listOf(it.rule.name, it.timing.name, it.dynamic.toString()) },
    restore = { values ->
        val timing = RuleTiming.entries.firstOrNull { it.name == values[1] }
        timing?.let { RuleSelection(AppRotationRule.fromNameOrDefault(values[0]), it, values[2].toBoolean()) }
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
    initialSelection: RuleSelection,
    initialScope: RuleScreenScope,
    isFoldable: Boolean,
    geometry: DisplayGeometry,
    suggestOverlay: Boolean,
    writeSettingsGranted: Boolean,
    onRequestWriteSettings: () -> Unit,
    onRequestOverlay: () -> Unit,
    onSaveRule: (RuleSelection, RuleScreenScope) -> Unit,
    onDismiss: () -> Unit
) {
    var selection by rememberSaveable(app.packageName, initialSelection, stateSaver = ruleSelectionSaver) {
        mutableStateOf(initialSelection)
    }
    var scope by rememberSaveable(app.packageName, initialScope) { mutableStateOf(initialScope) }
    var screenExpanded by rememberSaveable(app.packageName) { mutableStateOf(false) }

    val confirmed = selection.confirmed(initialSelection.configured)

    fun choose(rule: AppRotationRule) {
        selection = RuleSelection(rule, selection.timing)
        screenExpanded = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                app.label,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            // Keep the save action visible while the entire editor scrolls on short displays.
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    "生效时机",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
                RuleSegments(
                    options = RuleTiming.entries,
                    current = selection.timing,
                    label = { it.label },
                    prominent = true
                ) {
                    selection = selection.copy(timing = it)
                    screenExpanded = false
                }
                if (selection.timing != RuleTiming.NONE) {
                    Text(
                        "旋转方式",
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    RuleSegments(
                        options = listOf(true, false),
                        current = selection.dynamic,
                        label = { if (it) "动态" else "固定" },
                        prominent = false
                    ) {
                        selection = selection.showDynamic(it)
                        screenExpanded = false
                    }
                    if (selection.dynamic) {
                        Column(modifier = Modifier.selectableGroup()) {
                            RuleSelection.dynamicChoices.forEach { rule ->
                                RuleRadioOption(rule.shortLabel, selection.rule == rule) { choose(rule) }
                            }
                        }
                    } else {
                        FixedDirectionChoices(selection.rule, ::choose)
                    }

                    if (isFoldable && selection.canSave) {
                        RuleDetailsRow(
                            title = "生效屏幕",
                            value = scope.labelZh,
                            expanded = screenExpanded,
                            onToggle = { screenExpanded = !screenExpanded }
                        )
                        if (screenExpanded) {
                            RuleScreenScope.entries.forEach { choice ->
                                RuleRadioOption(choice.labelZh, scope == choice) {
                                    scope = choice
                                    screenExpanded = false
                                }
                            }
                        }
                    }

                    Text(
                        text = if (initialSelection.rule == AppRotationRule.LOCK_CURRENT && !selection.canSave) {
                            "旧版规则仍有效，可改选或删除。"
                        } else selection.preview(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (isFoldable && selection.canSave && !scope.matches(geometry.foldProfile)) {
                        Text("当前屏幕不应用这条规则。", style = MaterialTheme.typography.labelSmall)
                    }
                    if (selection.rule == AppRotationRule.SYSTEM_AUTO_ROTATE && geometry.isLargeScreen &&
                        !writeSettingsGranted && (!isFoldable || scope.matches(geometry.foldProfile))
                    ) {
                        TextButton(onClick = onRequestWriteSettings, contentPadding = PaddingValues(0.dp)) {
                            Text("大屏听陀螺仪需允许修改系统设置", style = MaterialTheme.typography.labelSmall)
                        }
                    } else if (selection.rule.isFixedDirection() && suggestOverlay) {
                        TextButton(onClick = onRequestOverlay, contentPadding = PaddingValues(0.dp)) {
                            Text("应用限制方向时，可尝试授权悬浮窗", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                } else if (initialSelection.configured) {
                    Text("确认后将删除这条应用规则。", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            if (confirmed != null && !confirmed.configured) {
                TextButton(onClick = { onSaveRule(confirmed, RuleScreenScope.BOTH) }) {
                    Text("删除规则", color = MaterialTheme.colorScheme.error)
                }
            } else {
                Button(
                    onClick = { confirmed?.let { onSaveRule(it, scope) } },
                    enabled = confirmed != null
                ) { Text("保存") }
            }
        }
    )
}

@Composable
private fun <T> RuleSegments(
    options: List<T>,
    current: T,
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
private fun FixedDirectionChoices(rule: AppRotationRule, onSelect: (AppRotationRule) -> Unit) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val minCardWidth = maxOf(48.dp, (30 * LocalConfiguration.current.fontScale).dp)
        val columns = if (maxWidth >= minCardWidth * 4 + 18.dp) 4 else 2
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
private fun RuleDetailsRow(title: String, value: String, expanded: Boolean, onToggle: () -> Unit) {
    HorizontalDivider()
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle).heightIn(min = 48.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Icon(
            imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
            contentDescription = if (expanded) "收起" else "展开",
            modifier = Modifier.size(20.dp)
        )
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
        onClick = onClick,
        modifier = modifier.semantics { this.selected = selected },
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

private suspend fun loadLaunchableApps(context: Context): List<RuleApp>? {
    val pm = context.packageManager
    val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = runCatching {
        pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
    }.getOrNull() ?: return null

    val seen = HashSet<String>(resolved.size)
    val entries = ArrayList<RuleApp>(resolved.size)
    for (info in resolved) {
        currentCoroutineContext().ensureActive()
        val pkg = info.activityInfo?.packageName ?: continue
        if (pkg == context.packageName || !seen.add(pkg)) continue
        val label = runCatching { info.loadLabel(pm)?.toString().orEmpty() }.getOrDefault(pkg)
            .ifBlank { pkg }
        entries += RuleApp(pkg, label)
    }
    entries.sortWith(compareBy({ it.normalizedLabel }, { it.packageName }))
    return entries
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
