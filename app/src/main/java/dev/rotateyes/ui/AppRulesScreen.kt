package dev.rotateyes.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.app.AppContainer
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.RuleScreenScope
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.service.LauncherGuardAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class InstalledAppEntry(
    val packageName: String,
    val label: String,
    val iconBitmap: ImageBitmap?
)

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
@Composable
fun AppRulesScreen(
    modifier: Modifier,
    container: AppContainer,
    permissions: PermissionSnapshot,
    onRequestAccessibilityGuard: () -> Unit,
    onRequestWriteSettings: () -> Unit,
    onOpenAppDetails: () -> Unit
) {
    val context = LocalContext.current
    val settings by container.settings.collectAsStateWithLifecycle()
    val accessibilityLive by LauncherGuardAccessibilityService.isRunning.collectAsStateWithLifecycle()
    val standaloneActive by container.standaloneActiveRule.collectAsStateWithLifecycle()

    val accessibilityEnabled = permissions.accessibilityGuardEnabled || accessibilityLive
    val hasAnyRotationPerm = permissions.writeSettingsGranted || permissions.overlayGranted
    val formFactor = remember(settings.perAppRules, settings.perAppRuleScopes) {
        container.currentDeviceFormFactor()
    }
    val isFoldable = formFactor == DeviceFormFactor.FOLDABLE

    var installedApps by remember { mutableStateOf<List<InstalledAppEntry>>(emptyList()) }
    var loadingApps by remember { mutableStateOf(true) }
    var searchQuery by remember { mutableStateOf("") }
    var onlyConfigured by remember { mutableStateOf(false) }
    var editingApp by remember { mutableStateOf<InstalledAppEntry?>(null) }

    LaunchedEffect(Unit) {
        loadingApps = true
        installedApps = withContext(Dispatchers.IO) {
            loadLaunchableApps(context)
        }
        loadingApps = false
    }

    val rules = settings.perAppRules
    val ruleScopes = settings.perAppRuleScopes
    val configuredCount = rules.size

    val filteredApps = remember(installedApps, rules, searchQuery, onlyConfigured) {
        val q = searchQuery.trim().lowercase()
        installedApps
            .filter { entry ->
                val hasRule = rules.containsKey(entry.packageName)
                val matchesFilter = !onlyConfigured || hasRule
                val matchesQuery = q.isEmpty() ||
                    entry.label.lowercase().contains(q) ||
                    entry.packageName.lowercase().contains(q)
                matchesFilter && matchesQuery
            }
            .sortedWith(
                compareByDescending<InstalledAppEntry> { rules.containsKey(it.packageName) }
                    .thenBy { it.label.lowercase() }
            )
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 800.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "header_status") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = if (accessibilityEnabled && hasAnyRotationPerm) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.errorContainer
                        }
                    )
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = if (accessibilityEnabled && hasAnyRotationPerm) {
                                    Icons.Default.CheckCircle
                                } else {
                                    Icons.Default.Warning
                                },
                                contentDescription = null,
                                tint = if (accessibilityEnabled && hasAnyRotationPerm) {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onErrorContainer
                                }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (accessibilityEnabled && hasAnyRotationPerm) {
                                    "按应用自定义规则已就绪（已配置 $configuredCount 个）"
                                } else {
                                    "开启下方权限后，按应用方向规则即刻生效"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (accessibilityEnabled && hasAnyRotationPerm) {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onErrorContainer
                                }
                            )
                        }
                        Text(
                            text = if (isFoldable) {
                                "可为任意应用设置白名单或固定四向，并按需限定仅外屏/仅内屏/内外屏通用；关闭总开关时仍作为独立 0 相机工具生效。"
                            } else {
                                "可为任意应用设置白名单或固定四向；关闭智能旋转总开关时仍作为独立 0 相机工具生效。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (accessibilityEnabled && hasAnyRotationPerm) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onErrorContainer
                            }
                        )
                        standaloneActive?.let { (pkg, activeRule) ->
                            val scopePrefix = if (isFoldable) {
                                (ruleScopes[pkg] ?: RuleScreenScope.BOTH).shortPrefixZh
                            } else {
                                ""
                            }
                            Text(
                                text = "独立小工具生效中：$pkg → $scopePrefix${activeRule.shortLabel}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (!accessibilityEnabled || !hasAnyRotationPerm) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!accessibilityEnabled) {
                                    FilledTonalButton(
                                        onClick = onRequestAccessibilityGuard,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Text("开启应用感知无障碍", style = MaterialTheme.typography.labelSmall)
                                    }
                                    OutlinedButton(
                                        onClick = onOpenAppDetails,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) {
                                        Text("允许受限设置", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                                if (!hasAnyRotationPerm) {
                                    FilledTonalButton(
                                        onClick = onRequestWriteSettings,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Text("授予修改系统设置", style = MaterialTheme.typography.labelSmall)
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
                    placeholder = { Text("搜索应用名称或包名") },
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !onlyConfigured,
                            onClick = { onlyConfigured = false },
                            label = { Text("全部应用 (${installedApps.size})") }
                        )
                        FilterChip(
                            selected = onlyConfigured,
                            onClick = { onlyConfigured = true },
                            label = { Text("已自定义 ($configuredCount)") }
                        )
                    }
                    if (configuredCount > 0) {
                        TextButton(
                            onClick = {
                                container.clearAllPerAppRulesAndApply {
                                    Toast.makeText(context, "已清空并生效所有应用规则", Toast.LENGTH_SHORT).show()
                                }
                            }
                        ) {
                            Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("清空", style = MaterialTheme.typography.labelMedium)
                        }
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
                            text = if (onlyConfigured) "尚未配置任何应用规则，切到「全部应用」点选配置" else "未找到匹配的应用",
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
                        rule = currentRule,
                        scope = currentScope,
                        showScopePrefix = isFoldable,
                        onClick = { editingApp = app }
                    )
                }
                item(key = "footer_spacer") {
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }

    editingApp?.let { targetApp ->
        val currentRule = rules[targetApp.packageName] ?: AppRotationRule.DEFAULT
        val currentScope = ruleScopes[targetApp.packageName] ?: RuleScreenScope.BOTH
        AppRulePickerDialog(
            app = targetApp,
            initialRule = currentRule,
            initialScope = currentScope,
            isFoldable = isFoldable,
            overlayGranted = permissions.overlayGranted,
            onSaveRule = { newRule, newScope ->
                editingApp = null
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
                            "已保存并生效：${targetApp.label} → $scopePrefix${newRule.shortLabel}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                )
            },
            onDismiss = { editingApp = null }
        )
    }
}

@Composable
private fun AppRuleRow(
    app: InstalledAppEntry,
    rule: AppRotationRule,
    scope: RuleScreenScope,
    showScopePrefix: Boolean,
    onClick: () -> Unit
) {
    val isCustom = rule != AppRotationRule.DEFAULT
    val badgeText = if (isCustom && showScopePrefix) {
        "${scope.shortPrefixZh}${rule.shortLabel}"
    } else {
        rule.shortLabel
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
                if (app.iconBitmap != null) {
                    Image(
                        bitmap = app.iconBitmap,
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
    app: InstalledAppEntry,
    initialRule: AppRotationRule,
    initialScope: RuleScreenScope,
    isFoldable: Boolean,
    overlayGranted: Boolean,
    onSaveRule: (AppRotationRule, RuleScreenScope) -> Unit,
    onDismiss: () -> Unit
) {
    var selectedRule by remember(app.packageName, initialRule) { mutableStateOf(initialRule) }
    var selectedScope by remember(app.packageName, initialScope) { mutableStateOf(initialScope) }

    val isFixedSelected = selectedRule.isFixedDirection()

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
            Column(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Section 1: Smart / Default follow
                    Text(
                        text = "一、跟随与智能控制",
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

                    // Section 2: System native / Gyroscope / Lock current
                    Text(
                        text = "二、交由系统与锁定（白名单）",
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

                    // Section 3: 4 Fixed Directions with visual phone-with-camera-hole schematics
                    Text(
                        text = "三、固定四个方向（独立小工具也生效）",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = if (isFoldable) {
                            "图示圆点为前置摄像头开孔位置；打开此应用即锁定对应语义朝向（宽屏展开内屏自动映射真实横/竖屏），退出自动还原："
                        } else {
                            "图示圆点为前置摄像头开孔位置；打开此应用后立即强制锁定对应朝向，退出自动还原："
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FixedDirectionVisualCard(
                            orientation = ScreenOrientation.PORTRAIT,
                            title = "竖屏 0°",
                            subtitle = "镜头在上",
                            selected = selectedRule == AppRotationRule.FORCE_PORTRAIT,
                            modifier = Modifier.weight(1f),
                            onClick = { selectedRule = AppRotationRule.FORCE_PORTRAIT }
                        )
                        FixedDirectionVisualCard(
                            orientation = ScreenOrientation.REVERSE_PORTRAIT,
                            title = "倒立 180°",
                            subtitle = "镜头在下",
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
                            title = "左横屏 90°",
                            subtitle = "镜头在左",
                            selected = selectedRule == AppRotationRule.FORCE_LANDSCAPE_LEFT,
                            modifier = Modifier.weight(1f),
                            onClick = { selectedRule = AppRotationRule.FORCE_LANDSCAPE_LEFT }
                        )
                        FixedDirectionVisualCard(
                            orientation = ScreenOrientation.REVERSE_LANDSCAPE,
                            title = "右横屏 270°",
                            subtitle = "镜头在右",
                            selected = selectedRule == AppRotationRule.FORCE_LANDSCAPE_RIGHT,
                            modifier = Modifier.weight(1f),
                            onClick = { selectedRule = AppRotationRule.FORCE_LANDSCAPE_RIGHT }
                        )
                    }
                    if (isFixedSelected && !overlayGranted) {
                        Text(
                            text = if (isFoldable) {
                                "提示：对于自带横/竖屏锁定的游戏或应用，授予「悬浮窗权限」后可在折叠外屏精确强制锁定指定左右方向。"
                            } else {
                                "提示：对于自带横/竖屏锁定的游戏或应用，授予「悬浮窗权限」后可精确强制锁定指定左右方向。"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }

                // Scheme A foldable screen scope bar (sticky above Cancel/Save, ONLY shown on foldables!)
                if (isFoldable && selectedRule != AppRotationRule.DEFAULT) {
                    HorizontalDivider(modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
                    Text(
                        text = "折叠屏生效范围",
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
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onClick)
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

private fun loadLaunchableApps(context: Context): List<InstalledAppEntry> {
    val pm = context.packageManager
    val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = runCatching {
        pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
    }.getOrDefault(emptyList())

    val seen = HashSet<String>(resolved.size)
    val entries = ArrayList<InstalledAppEntry>(resolved.size)
    for (info in resolved) {
        val pkg = info.activityInfo?.packageName ?: continue
        if (pkg == context.packageName || !seen.add(pkg)) continue
        val label = runCatching { info.loadLabel(pm)?.toString().orEmpty() }.getOrDefault(pkg)
            .ifBlank { pkg }
        val iconBitmap = runCatching {
            drawableToSmallBitmap(info.loadIcon(pm), 76)?.asImageBitmap()
        }.getOrNull()
        entries += InstalledAppEntry(
            packageName = pkg,
            label = label,
            iconBitmap = iconBitmap
        )
    }
    return entries.sortedBy { it.label.lowercase() }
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
