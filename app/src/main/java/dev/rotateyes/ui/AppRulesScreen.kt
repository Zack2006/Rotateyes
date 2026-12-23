package dev.rotateyes.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.app.AppContainer
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.service.LauncherGuardAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
    val scope = rememberCoroutineScope()

    val accessibilityEnabled = permissions.accessibilityGuardEnabled || accessibilityLive
    val hasAnyRotationPerm = permissions.writeSettingsGranted || permissions.overlayGranted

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

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item(key = "header_status") {
            // Status & standalone-tool explanation banner (scrolls away cleanly with the page)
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
                        text = "可为任意应用设置白名单或固定四向；关闭智能旋转总开关时仍作为独立 0 相机工具生效。",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (accessibilityEnabled && hasAnyRotationPerm) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onErrorContainer
                        }
                    )
                    standaloneActive?.let { (pkg, activeRule) ->
                        Text(
                            text = "独立小工具生效中：$pkg → ${activeRule.shortLabel}",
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
                        onClick = { scope.launch { container.settingsRepository.clearAllPerAppRules() } }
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
                AppRuleRow(
                    app = app,
                    rule = currentRule,
                    onClick = { editingApp = app }
                )
            }
            item(key = "footer_spacer") {
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    editingApp?.let { targetApp ->
        val currentRule = rules[targetApp.packageName] ?: AppRotationRule.DEFAULT
        AppRulePickerDialog(
            app = targetApp,
            currentRule = currentRule,
            onSelectRule = { newRule ->
                scope.launch {
                    container.settingsRepository.setPerAppRule(targetApp.packageName, newRule)
                }
                editingApp = null
            },
            onDismiss = { editingApp = null }
        )
    }
}

@Composable
private fun AppRuleRow(
    app: InstalledAppEntry,
    rule: AppRotationRule,
    onClick: () -> Unit
) {
    val isCustom = rule != AppRotationRule.DEFAULT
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
                        text = rule.shortLabel,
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
    currentRule: AppRotationRule,
    onSelectRule: (AppRotationRule) -> Unit,
    onDismiss: () -> Unit
) {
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
            Column(
                modifier = Modifier
                    .fillMaxWidth()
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
                    selected = currentRule == AppRotationRule.DEFAULT,
                    onClick = { onSelectRule(AppRotationRule.DEFAULT) }
                )
                RuleRadioOption(
                    rule = AppRotationRule.FOLLOW_ROTATEYES,
                    selected = currentRule == AppRotationRule.FOLLOW_ROTATEYES,
                    onClick = { onSelectRule(AppRotationRule.FOLLOW_ROTATEYES) }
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
                    selected = currentRule == AppRotationRule.SYSTEM_NATIVE,
                    onClick = { onSelectRule(AppRotationRule.SYSTEM_NATIVE) }
                )
                RuleRadioOption(
                    rule = AppRotationRule.SYSTEM_AUTO_ROTATE,
                    selected = currentRule == AppRotationRule.SYSTEM_AUTO_ROTATE,
                    onClick = { onSelectRule(AppRotationRule.SYSTEM_AUTO_ROTATE) }
                )
                RuleRadioOption(
                    rule = AppRotationRule.LOCK_CURRENT,
                    selected = currentRule == AppRotationRule.LOCK_CURRENT,
                    onClick = { onSelectRule(AppRotationRule.LOCK_CURRENT) }
                )

                HorizontalDivider()

                // Section 3: 4 Fixed Directions in a clean 2x2 visual pad
                Text(
                    text = "三、固定四个方向（独立小工具也生效）",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "无视人脸识别与陀螺仪，打开此应用立即强制转到指定方向，退出自动还原：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FixedDirectionButton(
                        label = "↑ 竖屏 0°",
                        selected = currentRule == AppRotationRule.FORCE_PORTRAIT,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelectRule(AppRotationRule.FORCE_PORTRAIT) }
                    )
                    FixedDirectionButton(
                        label = "↓ 倒立 180°",
                        selected = currentRule == AppRotationRule.FORCE_REVERSE_PORTRAIT,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelectRule(AppRotationRule.FORCE_REVERSE_PORTRAIT) }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FixedDirectionButton(
                        label = "← 左横屏 90°",
                        selected = currentRule == AppRotationRule.FORCE_LANDSCAPE_LEFT,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelectRule(AppRotationRule.FORCE_LANDSCAPE_LEFT) }
                    )
                    FixedDirectionButton(
                        label = "→ 右横屏 270°",
                        selected = currentRule == AppRotationRule.FORCE_LANDSCAPE_RIGHT,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelectRule(AppRotationRule.FORCE_LANDSCAPE_RIGHT) }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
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
private fun FixedDirectionButton(
    label: String,
    selected: Boolean,
    modifier: Modifier,
    onClick: () -> Unit
) {
    if (selected) {
        FilledTonalButton(
            onClick = onClick,
            modifier = modifier,
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            modifier = modifier,
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp)
        ) {
            Text(label, style = MaterialTheme.typography.labelMedium)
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
