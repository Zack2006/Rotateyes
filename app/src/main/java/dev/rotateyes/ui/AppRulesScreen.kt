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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.app.AppContainer
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.RuleScreenScope
import dev.rotateyes.core.model.ScreenOrientation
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
    val standaloneActive by container.standaloneActiveRule.collectAsStateWithLifecycle()

    val accessibilityEnabled = permissions.accessibilityGuardEnabled || accessibilityLive
    val geometry = remember(LocalConfiguration.current) { container.currentDisplayGeometry() }
    val hasRotationPerm = permissions.writeSettingsGranted || permissions.overlayGranted
    val hasFixedRule = settings.perAppRules.values.any { it.isFixedDirection() }
    val needsOverlayForFixed = hasFixedRule && !permissions.overlayGranted
    val ready = accessibilityLive && hasRotationPerm && !needsOverlayForFixed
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
    val ruleScopes = settings.perAppRuleScopes
    val configuredCount = rules.size
    val index = remember(installedApps, rules) { RuleAppIndex(installedApps, rules.keys) }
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
            item(key = "header_status") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = if (ready) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.errorContainer
                        }
                    )
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = if (ready) {
                                    Icons.Default.CheckCircle
                                } else {
                                    Icons.Default.Warning
                                },
                                contentDescription = null,
                                tint = if (ready) {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onErrorContainer
                                }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = when {
                                    ready -> "已配置 $configuredCount 个 · 总开关关闭时，固定方向、纯锁定和陀螺仪规则仍生效"
                                    !accessibilityLive -> if (accessibilityEnabled) "无障碍服务尚未连接，请在系统设置中重新开关" else "需开启「窗口感知无障碍」才能监听应用切换"
                                    !hasRotationPerm -> "需授予「修改系统设置」或「悬浮窗权限」"
                                    needsOverlayForFixed -> "已配置固定方向规则，需授予「悬浮窗权限」才能强行覆盖应用/游戏自带的方向锁定"
                                    else -> "请补齐下方所需权限"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (ready) {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onErrorContainer
                                }
                            )
                        }
                        standaloneActive?.let { (pkg, activeRule) ->
                            val scopePrefix = if (isFoldable) {
                                (ruleScopes[pkg] ?: RuleScreenScope.BOTH).shortPrefixZh
                            } else {
                                ""
                            }
                            Text(
                                text = "独立生效中：$pkg → $scopePrefix${activeRule.ruleSummary}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (!ready) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!accessibilityLive) {
                                    FilledTonalButton(
                                        onClick = onRequestAccessibilityGuard,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Text(if (accessibilityEnabled) "检查无障碍" else "开启无障碍", style = MaterialTheme.typography.labelSmall)
                                    }
                                    OutlinedButton(
                                        onClick = onOpenAppDetails,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) {
                                        Text("受限设置", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                                if (!permissions.writeSettingsGranted) {
                                    FilledTonalButton(
                                        onClick = onRequestWriteSettings,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Text("修改系统设置", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                                if (needsOverlayForFixed || !hasRotationPerm) {
                                    FilledTonalButton(
                                        onClick = onRequestOverlay,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Text("授予悬浮窗权限", style = MaterialTheme.typography.labelSmall)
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
                    placeholder = { Text("搜索应用") },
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
                    val currentRule = rules[app.packageName] ?: AppRotationRule.DEFAULT
                    val currentScope = ruleScopes[app.packageName] ?: RuleScreenScope.BOTH
                    AppRuleRow(
                        app = app,
                        iconCache = iconCache,
                        rule = currentRule,
                        scope = currentScope,
                        showScopePrefix = isFoldable,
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
            initialRule = currentRule,
            initialScope = currentScope,
            isFoldable = isFoldable,
            geometry = geometry,
            suggestOverlay = !permissions.overlayGranted,
            onRequestOverlay = onRequestOverlay,
            onSaveRule = { newRule, newScope ->
                editingPackage = null
                val effectiveScope = if (isFoldable) newScope else RuleScreenScope.BOTH
                container.savePerAppRuleAndApply(
                    packageName = targetApp.packageName,
                    rule = newRule,
                    scope = effectiveScope,
                    onCommitted = {
                        val scopePrefix = if (isFoldable && newRule != AppRotationRule.DEFAULT) {
                            effectiveScope.shortPrefixZh
                        } else {
                            ""
                        }
                        Toast.makeText(
                            context,
                            "已保存：${targetApp.label} → $scopePrefix${newRule.ruleSummary}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                )
            },
            onDismiss = { editingPackage = null }
        )
    }
}

// A fixed portrait rule can be ROTATION_0 on the cover screen and ROTATION_270 inside.
private val AppRotationRule.ruleSummary: String
    get() = when (this) {
        AppRotationRule.FORCE_PORTRAIT -> "固定竖屏"
        AppRotationRule.FORCE_REVERSE_PORTRAIT -> "固定倒竖"
        else -> shortLabel
    }

@Composable
private fun AppRuleRow(
    app: RuleApp,
    iconCache: LruCache<String, ImageBitmap>,
    rule: AppRotationRule,
    scope: RuleScreenScope,
    showScopePrefix: Boolean,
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
    val isCustom = rule != AppRotationRule.DEFAULT
    val badgeText = if (isCustom && showScopePrefix) {
        "${scope.shortPrefixZh}${rule.ruleSummary}"
    } else {
        rule.ruleSummary
    }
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
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            AssistChip(
                onClick = onClick,
                label = {
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (isCustom) FontWeight.Bold else FontWeight.Normal,
                        color = if (isCustom) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            )
        }
    }
}

@Composable
private fun AppRulePickerDialog(
    app: RuleApp,
    initialRule: AppRotationRule,
    initialScope: RuleScreenScope,
    isFoldable: Boolean,
    geometry: DisplayGeometry,
    suggestOverlay: Boolean,
    onRequestOverlay: () -> Unit,
    onSaveRule: (AppRotationRule, RuleScreenScope) -> Unit,
    onDismiss: () -> Unit
) {
    var selectedRule by rememberSaveable(app.packageName, initialRule) { mutableStateOf(initialRule) }
    var selectedScope by rememberSaveable(app.packageName, initialScope) { mutableStateOf(initialScope) }

    val isFixedSelected = selectedRule.isFixedDirection()
    val configuration = LocalConfiguration.current
    val compactHeight = configuration.screenHeightDp < 480 * configuration.fontScale
    val scroll = rememberScrollState()

    fun angleHint(rule: AppRotationRule): String {
        if (isFoldable && !selectedScope.matches(geometry.foldProfile)) return selectedScope.labelZh
        val target = DisplayGeometry.resolveSemanticFixedOrientation(rule, geometry.isNaturalLandscape) ?: return ""
        return "当前屏幕 ${target.degrees}°"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(app.label, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = app.packageName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            // In a short landscape window the sticky scope picker would consume all
            // available height. Let the rules and scope controls scroll together there.
            Column(modifier = Modifier.fillMaxWidth().then(if (compactHeight) Modifier.verticalScroll(scroll) else Modifier)) {
                Column(
                    modifier = if (compactHeight) Modifier else Modifier.weight(1f, fill = false).verticalScroll(scroll),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "智能控制",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    RuleRadioOption(
                        rule = AppRotationRule.DEFAULT,
                        selected = selectedRule == AppRotationRule.DEFAULT,
                        onClick = { selectedRule = AppRotationRule.DEFAULT }
                    )
                    RuleRadioOption(
                        rule = AppRotationRule.FOLLOW_ROTATEYES,
                        selected = selectedRule == AppRotationRule.FOLLOW_ROTATEYES,
                        onClick = { selectedRule = AppRotationRule.FOLLOW_ROTATEYES }
                    )

                    HorizontalDivider()

                    Text(
                        text = "白名单与锁定",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    RuleRadioOption(
                        rule = AppRotationRule.SYSTEM_NATIVE,
                        selected = selectedRule == AppRotationRule.SYSTEM_NATIVE,
                        onClick = { selectedRule = AppRotationRule.SYSTEM_NATIVE }
                    )
                    RuleRadioOption(
                        rule = AppRotationRule.SYSTEM_AUTO_ROTATE,
                        selected = selectedRule == AppRotationRule.SYSTEM_AUTO_ROTATE,
                        onClick = { selectedRule = AppRotationRule.SYSTEM_AUTO_ROTATE }
                    )
                    RuleRadioOption(
                        rule = AppRotationRule.LOCK_CURRENT,
                        selected = selectedRule == AppRotationRule.LOCK_CURRENT,
                        onClick = { selectedRule = AppRotationRule.LOCK_CURRENT }
                    )

                    HorizontalDivider()

                    Text(
                        text = "固定方向",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "圆点示意竖屏手机顶端，旋转角度随屏幕调整",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FixedDirectionVisualCard(
                            orientation = ScreenOrientation.PORTRAIT,
                            title = "竖屏",
                            subtitle = angleHint(AppRotationRule.FORCE_PORTRAIT),
                            selected = selectedRule == AppRotationRule.FORCE_PORTRAIT,
                            modifier = Modifier.weight(1f),
                            onClick = { selectedRule = AppRotationRule.FORCE_PORTRAIT }
                        )
                        FixedDirectionVisualCard(
                            orientation = ScreenOrientation.REVERSE_PORTRAIT,
                            title = "倒立",
                            subtitle = angleHint(AppRotationRule.FORCE_REVERSE_PORTRAIT),
                            selected = selectedRule == AppRotationRule.FORCE_REVERSE_PORTRAIT,
                            modifier = Modifier.weight(1f),
                            onClick = { selectedRule = AppRotationRule.FORCE_REVERSE_PORTRAIT }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FixedDirectionVisualCard(
                            orientation = ScreenOrientation.LANDSCAPE,
                            title = "左横屏",
                            subtitle = angleHint(AppRotationRule.FORCE_LANDSCAPE_LEFT),
                            selected = selectedRule == AppRotationRule.FORCE_LANDSCAPE_LEFT,
                            modifier = Modifier.weight(1f),
                            onClick = { selectedRule = AppRotationRule.FORCE_LANDSCAPE_LEFT }
                        )
                        FixedDirectionVisualCard(
                            orientation = ScreenOrientation.REVERSE_LANDSCAPE,
                            title = "右横屏",
                            subtitle = angleHint(AppRotationRule.FORCE_LANDSCAPE_RIGHT),
                            selected = selectedRule == AppRotationRule.FORCE_LANDSCAPE_RIGHT,
                            modifier = Modifier.weight(1f),
                            onClick = { selectedRule = AppRotationRule.FORCE_LANDSCAPE_RIGHT }
                        )
                    }
                    if (isFixedSelected && suggestOverlay) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "提示：覆盖应用自带竖屏/横屏锁定（如游戏左右横屏）需要授予「悬浮窗权限」。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                            OutlinedButton(
                                onClick = onRequestOverlay,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text("去授悬浮窗权限", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }

                // Keep the scope visible above the action buttons when height permits.
                if (isFoldable && selectedRule != AppRotationRule.DEFAULT) {
                    HorizontalDivider(modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
                    Text(
                        text = "生效屏幕",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        RuleScreenScope.entries.forEach { sc ->
                            val isSel = selectedScope == sc
                            val shortTitle = when (sc) {
                                RuleScreenScope.BOTH -> "内外屏通用"
                                RuleScreenScope.OUTER_ONLY -> "仅外屏"
                                RuleScreenScope.INNER_ONLY -> "仅内屏"
                            }
                            if (isSel) {
                                FilledTonalButton(
                                    onClick = { selectedScope = sc },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                                ) {
                                    Text(shortTitle, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { selectedScope = sc },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                                ) {
                                    Text(shortTitle, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = selectedScope.descZh,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
        confirmButton = {
            Button(onClick = { onSaveRule(selectedRule, selectedScope) }) {
                Text("保存")
            }
        }
    )
}

@Composable
private fun RuleRadioOption(
    rule: AppRotationRule,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(modifier = Modifier.padding(start = 4.dp)) {
            Text(
                text = rule.labelZh,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            )
            Text(
                text = rule.descZh,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun FixedDirectionVisualCard(
    orientation: ScreenOrientation,
    title: String,
    subtitle: String,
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
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        border = BorderStroke(if (selected) 1.8.dp else 1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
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
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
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
    ComposeCanvas(modifier = Modifier.size(48.dp)) {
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
