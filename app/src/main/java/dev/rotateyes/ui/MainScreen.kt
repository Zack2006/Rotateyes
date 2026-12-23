package dev.rotateyes.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.app.AppContainer
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.RotationMode
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RotateyesAppScaffold(
    container: AppContainer,
    permissions: PermissionSnapshot,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    onToggleService: (Boolean) -> Unit,
    onRequestCamera: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestWriteSettings: () -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestBatteryExemption: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Rotateyes", fontWeight = FontWeight.Bold)
                        Text(
                            text = "100% 本地离线 · 零联网权限 · YuNet + BlazeFace + 478点FaceMesh",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { onSelectTab(0) },
                    icon = { Icon(Icons.Default.Home, contentDescription = "控制面板") },
                    label = { Text("控制面板") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { onSelectTab(1) },
                    icon = { Icon(Icons.Default.BugReport, contentDescription = "真机诊断") },
                    label = { Text("真机诊断") }
                )
            }
        }
    ) { innerPadding ->
        if (selectedTab == 0) {
            MainControlScreen(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                container = container,
                permissions = permissions,
                onToggleService = onToggleService,
                onRequestCamera = onRequestCamera,
                onRequestNotifications = onRequestNotifications,
                onRequestWriteSettings = onRequestWriteSettings,
                onRequestOverlay = onRequestOverlay,
                onRequestBatteryExemption = onRequestBatteryExemption
            )
        } else {
            DebugDiagnosticScreen(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                container = container,
                cameraGranted = permissions.cameraGranted,
                onRequestCamera = onRequestCamera
            )
        }
    }
}

@Composable
private fun MainControlScreen(
    modifier: Modifier,
    container: AppContainer,
    permissions: PermissionSnapshot,
    onToggleService: (Boolean) -> Unit,
    onRequestCamera: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestWriteSettings: () -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestBatteryExemption: () -> Unit
) {
    val settings by container.settings.collectAsStateWithLifecycle()
    val serviceState by container.stateMachine.state.collectAsStateWithLifecycle()
    val currentOrientation by container.stateMachine.currentOrientation.collectAsStateWithLifecycle()
    val lastReport by container.stateMachine.lastReport.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    val isRunning = serviceState != ServiceState.STOPPED && serviceState != ServiceState.DEGRADED
    val rotationPermReady = when (settings.rotationMode) {
        RotationMode.SYSTEM_SETTINGS -> permissions.writeSettingsGranted
        RotationMode.OVERLAY_FORCE -> permissions.overlayGranted
    }
    val canStart = permissions.cameraGranted && rotationPermReady

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Privacy badge
        AssistChip(
            onClick = {},
            leadingIcon = { Icon(Icons.Default.Lock, contentDescription = null) },
            label = { Text("已从 Manifest 移除 INTERNET 权限 · 图像帧仅驻内存即刻销毁") }
        )

        // Master switch card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (isRunning) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                }
            )
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isRunning) "智能人脸旋转已开启" else "智能人脸旋转已关闭",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "状态：${serviceState.labelZh} · 当前方向：${currentOrientation.labelZh}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = isRunning,
                        enabled = isRunning || canStart,
                        onCheckedChange = { checked -> onToggleService(checked) }
                    )
                }

                if (!canStart && !isRunning) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "请先在下方授予「相机」及当前控制模式所需的屏幕方向权限。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                if (isRunning) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = {
                                container.stateMachine.triggerManualProbe(
                                    reason = TriggerReason.MANUAL_TILE,
                                    bypassCooldown = true
                                )
                            }
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("立即校准一次")
                        }
                    }
                }

                lastReport?.let { report ->
                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider()
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "最近判定（${report.triggerReason.labelZh}）：${report.decisionSummary}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "抓拍 ${report.captureMs}ms · 推理 ${report.inferMs}ms (${report.totalPasses} 轮) · 亮度 ${"%.0f".format(report.meanLuma)}${if (report.usedLowLightBoost) " · 暗光增强" else ""}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Permissions checklist card
        PermissionsCard(
            settings = settings,
            permissions = permissions,
            onRequestCamera = onRequestCamera,
            onRequestNotifications = onRequestNotifications,
            onRequestWriteSettings = onRequestWriteSettings,
            onRequestOverlay = onRequestOverlay,
            onRequestBatteryExemption = onRequestBatteryExemption
        )

        // Dual-mode rotation strategy card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("屏幕方向接管模式", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                RotationMode.entries.forEach { mode ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = settings.rotationMode == mode,
                            onClick = { scope.launch { container.settingsRepository.setRotationMode(mode) } }
                        )
                        Column(modifier = Modifier.padding(start = 6.dp)) {
                            Text(mode.labelZh, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                mode.descZh,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // Posture settlement & fallback strategy card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("姿势停稳触发与兜底策略", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "姿势停稳等待时长（移动中不抢拍）",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "通过 3D 姿态矢量持续等待手机完全拿稳后再抓拍；微调角度 ≥28° 或轻转手腕停稳可重检，平放桌面不误触。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val presets = listOf(
                            300L to "快速 0.3s",
                            450L to "均衡 0.45s",
                            700L to "稳健 0.7s"
                        )
                        presets.forEach { (ms, label) ->
                            val selected = settings.debounceMs == ms
                            if (selected) {
                                FilledTonalButton(
                                    onClick = { scope.launch { container.settingsRepository.setDebounceMs(ms) } },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(label, style = MaterialTheme.typography.labelMedium)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { scope.launch { container.settingsRepository.setDebounceMs(ms) } },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(label, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }

                SettingToggleRow(
                    title = "躺卧稳态二次复核（推荐）",
                    subtitle = "大角度躺下/翻身后约 2 秒自动复核一次，首拍遮挡或无人脸时最多补检 2 次，防止还没靠稳枕头导致方向一直错着",
                    checked = settings.postSettleRecheckEnabled,
                    onCheckedChange = { scope.launch { container.settingsRepository.setPostSettleRecheckEnabled(it) } }
                )

                HorizontalDivider()

                FallbackPolicy.entries.forEach { policy ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = settings.fallbackPolicy == policy,
                            onClick = { scope.launch { container.settingsRepository.setFallbackPolicy(policy) } }
                        )
                        Column(modifier = Modifier.padding(start = 6.dp)) {
                            Text(policy.labelZh, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                policy.descZh,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                HorizontalDivider()

                SettingToggleRow(
                    title = "暗光二段自适应提亮",
                    subtitle = "首轮未检出且画面偏暗时自动做 Native Gamma 拉伸补检",
                    checked = settings.lowLightBoostEnabled,
                    onCheckedChange = { scope.launch { container.settingsRepository.setLowLightBoostEnabled(it) } }
                )

                SettingToggleRow(
                    title = "解锁亮屏自动复核",
                    subtitle = "解锁屏幕后自动单次校验当前视线方向",
                    checked = settings.recheckOnUnlock,
                    onCheckedChange = { scope.launch { container.settingsRepository.setRecheckOnUnlock(it) } }
                )

                SettingToggleRow(
                    title = "允许 180° 倒置竖屏",
                    subtitle = "默认关闭，开启后倒拿手机也能翻转",
                    checked = settings.allowReversePortrait,
                    onCheckedChange = { scope.launch { container.settingsRepository.setAllowReversePortrait(it) } }
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
private fun PermissionsCard(
    settings: AppSettings,
    permissions: PermissionSnapshot,
    onRequestCamera: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestWriteSettings: () -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestBatteryExemption: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("权限状态", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

            PermissionRow(
                title = "前置摄像头（必需）",
                subtitle = "仅在姿态变化后瞬时抓拍 1 帧并立即关闭",
                granted = permissions.cameraGranted,
                onGrant = onRequestCamera
            )

            PermissionRow(
                title = "修改系统设置 WRITE_SETTINGS" + if (settings.rotationMode == RotationMode.SYSTEM_SETTINGS) "（当前模式必需）" else "（温和模式用）",
                subtitle = "用于写入系统 USER_ROTATION，兼容视频全屏",
                granted = permissions.writeSettingsGranted,
                onGrant = onRequestWriteSettings
            )

            PermissionRow(
                title = "悬浮窗权限 SYSTEM_ALERT_WINDOW" + if (settings.rotationMode == RotationMode.OVERLAY_FORCE) "（当前模式必需）" else "（仅强锁模式用）",
                subtitle = "仅在开启强力悬浮窗模式时使用",
                granted = permissions.overlayGranted,
                onGrant = onRequestOverlay
            )

            PermissionRow(
                title = "通知权限（推荐）",
                subtitle = "用于显示常驻状态栏控制与一键校准入口",
                granted = permissions.notificationsGranted,
                onGrant = onRequestNotifications
            )

            PermissionRow(
                title = "忽略电池优化（推荐）",
                subtitle = "防止国产系统在后台回收重力监听服务",
                granted = permissions.ignoringBatteryOptimizations,
                onGrant = onRequestBatteryExemption
            )
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    onGrant: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.Warning,
                contentDescription = null,
                tint = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column {
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (!granted) {
            Spacer(modifier = Modifier.width(8.dp))
            OutlinedButton(onClick = onGrant) {
                Text("去授权")
            }
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
