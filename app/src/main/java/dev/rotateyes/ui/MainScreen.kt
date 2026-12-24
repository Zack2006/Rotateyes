package dev.rotateyes.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.app.AppContainer
import dev.rotateyes.core.display.AdaptiveNavigationPolicy
import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.CameraBusyPolicy
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.FrontCameraInfo
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.service.LauncherGuardAccessibilityService
import kotlinx.coroutines.launch
import kotlin.math.round

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RotateyesAppScaffold(
    container: AppContainer,
    permissions: PermissionSnapshot,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    onToggleService: (Boolean) -> Unit,
    onRequestAddQuickSettingsTile: () -> Unit,
    onRequestCamera: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestWriteSettings: () -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onRequestAutoStart: () -> Unit,
    onRequestAccessibilityGuard: () -> Unit,
    onOpenAppDetails: () -> Unit
) {
    val settings by container.settings.collectAsStateWithLifecycle()
    val customRuleCount = settings.perAppRules.size
    val rulesLabel = if (customRuleCount > 0) "应用规则($customRuleCount)" else "应用规则"

    val contentBody: @Composable (Modifier) -> Unit = { contentModifier ->
        when (selectedTab) {
            0 -> MainControlScreen(
                modifier = contentModifier,
                container = container,
                permissions = permissions,
                onToggleService = onToggleService,
                onRequestAddQuickSettingsTile = onRequestAddQuickSettingsTile,
                onRequestCamera = onRequestCamera,
                onRequestNotifications = onRequestNotifications,
                onRequestWriteSettings = onRequestWriteSettings,
                onRequestOverlay = onRequestOverlay,
                onRequestBatteryExemption = onRequestBatteryExemption,
                onRequestAutoStart = onRequestAutoStart,
                onRequestAccessibilityGuard = onRequestAccessibilityGuard,
                onOpenAppDetails = onOpenAppDetails
            )
            2 -> AppRulesScreen(
                modifier = contentModifier,
                container = container,
                permissions = permissions,
                onRequestAccessibilityGuard = onRequestAccessibilityGuard,
                onRequestWriteSettings = onRequestWriteSettings,
                onOpenAppDetails = onOpenAppDetails
            )
            else -> DebugDiagnosticScreen(
                modifier = contentModifier,
                container = container,
                cameraGranted = permissions.cameraGranted,
                onRequestCamera = onRequestCamera
            )
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        // Aspect-ratio-aware foldable & large-screen navigation:
        // - Horizontal / Landscape wide screen (e.g. 860x608dp) or nearly-square big foldable -> Left NavigationRail
        // - Vertical / Portrait wide foldable (e.g. 608x860dp), compact outer screen, or split screen -> Bottom NavigationBar
        val useNavigationRail = AdaptiveNavigationPolicy.shouldUseNavigationRail(
            widthDp = maxWidth.value,
            heightDp = maxHeight.value
        )
        val scaffoldFormFactor = remember(maxWidth, maxHeight) {
            container.currentDeviceFormFactor()
        }
        val topBarSubtitle = when (scaffoldFormFactor) {
            DeviceFormFactor.FOLDABLE -> "100% 本地离线 · 零联网权限 · 折叠屏内外屏适配 · 按应用定制方向"
            DeviceFormFactor.TABLET -> "100% 本地离线 · 零联网权限 · 大屏原生适配 · 按应用定制方向"
            DeviceFormFactor.SLAB_PHONE -> "100% 本地离线 · 零联网权限 · 按应用定制方向"
        }

        if (useNavigationRail) {
            Row(modifier = Modifier.fillMaxSize()) {
                NavigationRail(
                    modifier = Modifier.fillMaxHeight(),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Spacer(modifier = Modifier.height(16.dp))
                    NavigationRailItem(
                        selected = selectedTab == 0,
                        onClick = { onSelectTab(0) },
                        icon = { Icon(Icons.Default.Home, contentDescription = "控制面板") },
                        label = { Text("控制面板") }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    NavigationRailItem(
                        selected = selectedTab == 2,
                        onClick = { onSelectTab(2) },
                        icon = { Icon(Icons.Default.Apps, contentDescription = "应用规则") },
                        label = { Text(rulesLabel) }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    NavigationRailItem(
                        selected = selectedTab == 1,
                        onClick = { onSelectTab(1) },
                        icon = { Icon(Icons.Default.BugReport, contentDescription = "真机诊断") },
                        label = { Text("真机诊断") }
                    )
                }
                VerticalDivider(modifier = Modifier.fillMaxHeight())
                Scaffold(
                    modifier = Modifier.weight(1f),
                    topBar = {
                        TopAppBar(
                            title = {
                                Column {
                                    Text("Rotateyes", fontWeight = FontWeight.Bold)
                                    Text(
                                        text = topBarSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        )
                    }
                ) { innerPadding ->
                    contentBody(
                        Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    )
                }
            }
        } else {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = {
                            Column {
                                Text("Rotateyes", fontWeight = FontWeight.Bold)
                                Text(
                                    text = topBarSubtitle,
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
                            selected = selectedTab == 2,
                            onClick = { onSelectTab(2) },
                            icon = { Icon(Icons.Default.Apps, contentDescription = "应用规则") },
                            label = { Text(rulesLabel) }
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
                contentBody(
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                )
            }
        }
    }
}

@Composable
private fun MainControlScreen(
    modifier: Modifier,
    container: AppContainer,
    permissions: PermissionSnapshot,
    onToggleService: (Boolean) -> Unit,
    onRequestAddQuickSettingsTile: () -> Unit,
    onRequestCamera: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestWriteSettings: () -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onRequestAutoStart: () -> Unit,
    onRequestAccessibilityGuard: () -> Unit,
    onOpenAppDetails: () -> Unit
) {
    val settings by container.settings.collectAsStateWithLifecycle()
    val serviceState by container.stateMachine.state.collectAsStateWithLifecycle()
    val currentOrientation by container.stateMachine.currentOrientation.collectAsStateWithLifecycle()
    val isYielded by container.stateMachine.isYieldedToSystem.collectAsStateWithLifecycle()
    val isPassThroughActive by container.stateMachine.isGravityPassThroughActive.collectAsStateWithLifecycle()
    val activeOverride by container.stateMachine.activeForegroundOverride.collectAsStateWithLifecycle()
    val accessibilityLive by LauncherGuardAccessibilityService.isRunning.collectAsStateWithLifecycle()
    val lastReport by container.stateMachine.lastReport.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    val accessibilityEnabled = permissions.accessibilityGuardEnabled || accessibilityLive

    val frontCameras = remember(serviceState, lastReport?.timestampMs) {
        container.cameraAvailabilityTracker.listFrontCameras()
    }
    val displayGeometry = remember(serviceState, lastReport?.timestampMs, currentOrientation) {
        container.currentDisplayGeometry()
    }
    val displayProfile = displayGeometry.foldProfile
    val formFactor = remember(displayGeometry) {
        container.currentDeviceFormFactor(displayGeometry)
    }
    val isFoldable = formFactor == DeviceFormFactor.FOLDABLE
    val isTablet = formFactor == DeviceFormFactor.TABLET

    val isRunning = serviceState != ServiceState.STOPPED && serviceState != ServiceState.DEGRADED
    val rotationPermReady = when (settings.outerRotationEngine) {
        OuterRotationEngine.SYSTEM_COHERENT -> permissions.writeSettingsGranted
        OuterRotationEngine.OVERLAY_APP_ONLY -> permissions.overlayGranted || (displayGeometry.isLargeScreen && permissions.writeSettingsGranted)
    }
    val canStart = permissions.cameraGranted && rotationPermReady

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 800.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Privacy badge
            AssistChip(
                onClick = {},
                leadingIcon = { Icon(Icons.Default.Lock, contentDescription = null) },
                label = { Text("零联网与零存储权限 · 图像帧仅驻内存用完即清零销毁") }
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
                            val orientLabel = currentOrientation.labelForDisplay(displayGeometry.isNaturalLandscape)
                            val controlStatus = when {
                                isRunning && activeOverride != EffectiveForegroundOverride.None ->
                                    activeOverride.shortLabelZh()
                                isRunning && isYielded -> "已交还系统原生控制（不干涉）"
                                isRunning && isPassThroughActive -> "$orientLabel（同向原生放行）"
                                else -> "当前方向：$orientLabel"
                            }
                            Text(
                                text = "状态：${serviceState.labelZh} · $controlStatus",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = if (isFoldable) {
                                    "屏幕：${displayProfile.labelZh}（${displayGeometry.widthPx}×${displayGeometry.heightPx}${if (displayGeometry.isNaturalLandscape) " · 自然横屏" else ""}）"
                                } else {
                                    "屏幕：${displayGeometry.widthPx}×${displayGeometry.heightPx}${if (displayGeometry.isNaturalLandscape) " · 自然横屏" else ""}"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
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

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isRunning) {
                        FilledTonalButton(
                            onClick = {
                                container.stateMachine.triggerManualProbe(
                                    reason = TriggerReason.MANUAL_TILE,
                                    bypassCooldown = true
                                )
                            }
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("立即校准")
                        }
                    }
                    OutlinedButton(onClick = onRequestAddQuickSettingsTile) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("添加到控制中心")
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
                    val camInfo = if (report.cameraId.isNotBlank()) {
                        if (isFoldable) {
                            "${report.displayProfile.labelZh}前摄#${report.cameraId} · "
                        } else {
                            "前摄#${report.cameraId} · "
                        }
                    } else {
                        ""
                    }
                    Text(
                        text = "${camInfo}抓拍 ${report.captureMs}ms · 推理 ${report.inferMs}ms · 亮度 ${"%.0f".format(report.meanLuma)}" +
                            (if (report.usedLowLightBoost) " · 暗光增强" else "") +
                            (if (report.usedPartialFaceExpansion) " · 半脸/局部补全" else ""),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Permissions & onboarding checklist card (tailored to form factor)
        PermissionsCard(
            settings = settings,
            permissions = permissions,
            accessibilityEnabled = accessibilityEnabled,
            isFoldable = isFoldable,
            isTablet = isTablet,
            onRequestCamera = onRequestCamera,
            onRequestNotifications = onRequestNotifications,
            onRequestWriteSettings = onRequestWriteSettings,
            onRequestOverlay = onRequestOverlay,
            onRequestBatteryExemption = onRequestBatteryExemption,
            onRequestAutoStart = onRequestAutoStart,
            onRequestAccessibilityGuard = onRequestAccessibilityGuard,
            onOpenAppDetails = onOpenAppDetails
        )

        // Form-factor-aware rotation & Desktop/Recents coherence strategy card:
        // - FOLDABLE: Inner unfolded + Outer cover + Video pass-through
        // - TABLET: Large-screen native desktop + Video pass-through (no outer cover clutter)
        // - SLAB_PHONE: Rotation engine + Desktop/Recents + Video pass-through (no inner-screen clutter)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = when (formFactor) {
                        DeviceFormFactor.FOLDABLE -> "内外屏分层旋转策略"
                        DeviceFormFactor.TABLET -> "大屏旋转与桌面策略"
                        DeviceFormFactor.SLAB_PHONE -> "旋转通道与桌面防错乱策略"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )

                // Large-screen / unfolded inner-screen section (ONLY shown on foldables & tablets!)
                if (isFoldable || isTablet) {
                    Text(
                        text = if (isFoldable) {
                            "一、折叠屏展开内屏（大屏 ≥600dp）"
                        } else {
                            "一、大屏桌面与多任务策略"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = if (isFoldable) {
                            "展开内屏始终走系统原生 USER_ROTATION 通道（零悬浮窗），直接切换完整桌面与四向方向。"
                        } else {
                            "大屏设备始终走系统原生 USER_ROTATION 通道（零悬浮窗），直接切换完整桌面与四向方向。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    InnerLauncherPolicy.entries.forEach { innerPolicy ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = settings.innerLauncherPolicy == innerPolicy,
                                onClick = { scope.launch { container.settingsRepository.setInnerLauncherPolicy(innerPolicy) } }
                            )
                            Column(modifier = Modifier.padding(start = 6.dp)) {
                                Text(innerPolicy.labelZh, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(
                                    innerPolicy.descZh,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    HorizontalDivider()
                }

                // Compact-screen engine & Desktop/Recents section (shown on foldables & slab phones; hidden on tablets)
                if (!isTablet) {
                    Text(
                        text = if (isFoldable) {
                            "二、折叠外屏（小屏 <600dp）"
                        } else {
                            "一、屏幕方向接管通道"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (isFoldable) {
                        Text(
                            text = "外屏方向接管通道",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    OuterRotationEngine.entries.forEach { engine ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = settings.outerRotationEngine == engine,
                                onClick = { scope.launch { container.settingsRepository.setOuterRotationEngine(engine) } }
                            )
                            Column(modifier = Modifier.padding(start = 6.dp)) {
                                Text(engine.labelZh, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(
                                    engine.descZh,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    if (settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY && !permissions.writeSettingsGranted) {
                        Text(
                            text = if (isFoldable) {
                                "重要提示：建议同时授予「修改系统设置 WRITE_SETTINGS」，既用于折叠屏展开内屏（≥600dp）原生接管，也让外屏竖屏 0° 与多任务过渡无需挂载悬浮窗。"
                            } else {
                                "重要提示：建议同时授予「修改系统设置 WRITE_SETTINGS」，让竖屏 0° 与桌面/多任务过渡无需挂载悬浮窗。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (isFoldable) "外屏桌面与多任务连贯策略" else "二、桌面与多任务连贯策略",
                        style = if (isFoldable) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isFoldable) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary
                    )
                    val needsA11yUrgently = settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY ||
                        settings.outerLauncherPolicy == OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY ||
                        settings.outerLauncherPolicy == OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS
                    Text(
                        text = when {
                            accessibilityEnabled ->
                                "窗口感知已就绪：已精准区分「系统桌面」与「系统多任务」，普通应用切多任务与回桌面动画连贯不重叠。"
                            needsA11yUrgently ->
                                "尚未开启「桌面与多任务感知（无障碍）」：当前策略需要无障碍准确区分桌面、多任务与普通应用才能撤除悬浮窗或锁回桌面。"
                            else ->
                                "当前为「系统原生连贯通道」，即使不开无障碍也绝不会将桌面强掰横屏；开启无障碍后可额外支持按应用规则与精确返回保护。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = when {
                            accessibilityEnabled -> MaterialTheme.colorScheme.primary
                            needsA11yUrgently -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    if (!accessibilityEnabled) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                onClick = onRequestAccessibilityGuard,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Text("去开启无障碍感知", style = MaterialTheme.typography.labelSmall)
                            }
                            OutlinedButton(
                                onClick = onOpenAppDetails,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text("允许受限设置", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    OuterLauncherRecentsPolicy.entries.forEach { policy ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = settings.outerLauncherPolicy == policy,
                                onClick = { scope.launch { container.settingsRepository.setOuterLauncherPolicy(policy) } }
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
                }

                Text(
                    text = if (isTablet) "二、视频播放器自动全屏协同" else "三、视频播放器自动全屏协同",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                SettingToggleRow(
                    title = "同向原生自动旋转放行（默认开启）",
                    subtitle = "视觉确认人脸与重力同向（如正常坐姿横持或竖持）时自动放行原生自动旋转，使 B站、YouTube 等视频 App 自然自动全屏/退全屏；手机倾斜 ≥26° 即抢先预锁防侧躺闪屏。关闭则完全保持 V0.5.0 纯锁向模式",
                    checked = settings.gravityAlignedPassThroughEnabled,
                    onCheckedChange = { enabled ->
                        scope.launch { container.settingsRepository.setGravityAlignedPassThroughEnabled(enabled) }
                    }
                )
            }
        }

        // Notification, background recents, and (foldable / multi-front-camera only) camera card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (isFoldable) "系统集成与折叠屏选项" else "系统集成选项",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )

                SettingToggleRow(
                    title = "常驻实时状态通知（可选）",
                    subtitle = "关闭时仅保留系统前台相机服务所需的最低优先级静默占位，不推送判定；开启后在通知栏实时显示运行状态、前摄、四向得分与一键校准",
                    checked = settings.statusNotificationEnabled,
                    onCheckedChange = { enabled ->
                        scope.launch { container.settingsRepository.setStatusNotificationEnabled(enabled) }
                        if (enabled && !permissions.notificationsGranted) {
                            onRequestNotifications()
                        }
                    }
                )

                HorizontalDivider()

                SettingToggleRow(
                    title = "在后台多任务中隐藏任务卡片",
                    subtitle = "开启后退出界面自动从最近任务列表隐藏，服务仍在后台运行，可通过桌面图标或控制中心「智能旋转」开关再次打开",
                    checked = settings.excludeFromRecentsEnabled,
                    onCheckedChange = { enabled ->
                        scope.launch { container.settingsRepository.setExcludeFromRecentsEnabled(enabled) }
                    }
                )

                // Hide foldable camera section completely on standard single-selfie slab phones & tablets!
                if (isFoldable || frontCameras.size >= 2) {
                    HorizontalDivider()
                    FoldableCameraSection(
                        frontCameras = frontCameras,
                        currentProfile = displayProfile,
                        isFoldable = isFoldable,
                        settings = settings,
                        onSelectOuter = { id -> scope.launch { container.settingsRepository.setPreferredOuterCameraId(id) } },
                        onSelectInner = { id -> scope.launch { container.settingsRepository.setPreferredInnerCameraId(id) } }
                    )
                }
            }
        }

        // Posture settlement, 5-tier sensitivity & camera-busy / dark fallback card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("灵敏度档位与避让/暗光策略", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                val profile = settings.sensitivityProfile
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "触发灵敏度与功耗档位（5 档）",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = profile.shortLabel,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Text(
                        text = profile.descZh,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Slider(
                        value = profile.level.toFloat(),
                        onValueChange = { raw ->
                            val target = SensitivityProfile.fromLevel(round(raw).toInt())
                            if (target != profile) {
                                scope.launch { container.settingsRepository.setSensitivityProfile(target) }
                            }
                        },
                        valueRange = 1f..5f,
                        steps = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("1 极简省电", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("3 均衡(默认)", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                        Text("5 极速高频", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        SensitivityProfile.entries.forEach { tier ->
                            val selected = tier == profile
                            if (selected) {
                                FilledTonalButton(
                                    onClick = { scope.launch { container.settingsRepository.setSensitivityProfile(tier) } },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 6.dp)
                                ) {
                                    Text("${tier.level}档", style = MaterialTheme.typography.labelSmall)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { scope.launch { container.settingsRepository.setSensitivityProfile(tier) } },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 6.dp)
                                ) {
                                    Text("${tier.level}档", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                    Text(
                        text = "当前参数：停稳 ${profile.stillnessWindowMs}ms · 冷却 ${profile.cooldownMs}ms · 触发角 ≥${profile.postureShiftTriggerDeg.toInt()}° · " +
                            if (profile.allowConfirmRecheck) "复核 ${profile.settleConfirmDelayMs / 1000f}s (最多补检 ${profile.maxUncertainRetries} 次)" else "关闭自动补检",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                SettingToggleRow(
                    title = "躺卧稳态二次复核（推荐）",
                    subtitle = if (profile.allowConfirmRecheck) {
                        "大角度躺下/翻身后约 ${"%.1f".format(profile.settleConfirmDelayMs / 1000f)} 秒自动复核一次，防止首拍时头还没靠稳枕头导致方向一直错着"
                    } else {
                        "当前处于「1档·极简省电」，已自动禁用二次复核以减少前摄唤醒"
                    },
                    checked = settings.postSettleRecheckEnabled && profile.allowConfirmRecheck,
                    onCheckedChange = { scope.launch { container.settingsRepository.setPostSettleRecheckEnabled(it) } }
                )

                HorizontalDivider()

                Text(
                    text = "前摄被占用时的避让策略（自拍 / 刷脸支付 / 视频通话）",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                CameraBusyPolicy.entries.forEach { busyPolicy ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = settings.cameraBusyPolicy == busyPolicy,
                            onClick = { scope.launch { container.settingsRepository.setCameraBusyPolicy(busyPolicy) } }
                        )
                        Column(modifier = Modifier.padding(start = 6.dp)) {
                            Text(busyPolicy.labelZh, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                busyPolicy.descZh,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                HorizontalDivider()

                Text(
                    text = "黑灯暗光 / 低置信度时的处理方式",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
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
                    subtitle = "低屏亮黑灯环境自动重分配模型权重并做 Native Gamma 拉伸补检，减少无谓拒识",
                    checked = settings.lowLightBoostEnabled,
                    onCheckedChange = { scope.launch { container.settingsRepository.setLowLightBoostEnabled(it) } }
                )

                SettingToggleRow(
                    title = "解锁亮屏自动复核",
                    subtitle = "解锁屏幕后自动单次校验当前视线方向",
                    checked = settings.recheckOnUnlock,
                    onCheckedChange = { scope.launch { container.settingsRepository.setRecheckOnUnlock(it) } }
                )

                if (!isTablet) {
                    SettingToggleRow(
                        title = if (isFoldable) "允许外屏 180° 倒置竖屏" else "允许 180° 倒置竖屏",
                        subtitle = if (isFoldable) {
                            "默认关闭（折叠屏展开内屏与自然横屏已自动开放四向旋转，无需开启此项）"
                        } else {
                            "默认关闭，开启后允许倒拿手机时屏幕上下 180° 翻转"
                        },
                        checked = settings.allowReversePortrait,
                        onCheckedChange = { scope.launch { container.settingsRepository.setAllowReversePortrait(it) } }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
    }
    }
}

@Composable
private fun FoldableCameraSection(
    frontCameras: List<FrontCameraInfo>,
    currentProfile: DisplayFoldProfile,
    isFoldable: Boolean,
    settings: AppSettings,
    onSelectOuter: (String) -> Unit,
    onSelectInner: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = if (isFoldable) "折叠屏与多前摄识别" else "多前摄镜头选择",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
        val summary = if (frontCameras.isEmpty()) {
            if (isFoldable) "当前屏幕：${currentProfile.labelZh} · 未枚举到前置摄像头" else "未枚举到前置摄像头"
        } else {
            val ids = frontCameras.joinToString("，") { "#${it.id}(${it.sensorOrientationDeg}°)" }
            if (isFoldable) {
                "当前屏幕：${currentProfile.labelZh} · 发现 ${frontCameras.size} 颗前摄：$ids"
            } else {
                "发现 ${frontCameras.size} 颗前置摄像头：$ids"
            }
        }
        Text(
            text = summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (frontCameras.size >= 2) {
            if (isFoldable) {
                Text(
                    text = "展开内屏前摄（默认自动探测并记忆）：",
                    style = MaterialTheme.typography.labelMedium
                )
                CameraChoiceRow(
                    cameras = frontCameras,
                    selectedId = settings.preferredInnerCameraId,
                    onSelect = onSelectInner
                )
                Text(
                    text = "折叠外屏前摄（默认自动探测并记忆）：",
                    style = MaterialTheme.typography.labelMedium
                )
                CameraChoiceRow(
                    cameras = frontCameras,
                    selectedId = settings.preferredOuterCameraId,
                    onSelect = onSelectOuter
                )
            } else {
                Text(
                    text = "首选前置摄像头（默认自动选择）：",
                    style = MaterialTheme.typography.labelMedium
                )
                CameraChoiceRow(
                    cameras = frontCameras,
                    selectedId = settings.preferredOuterCameraId,
                    onSelect = onSelectOuter
                )
            }
        } else if (isFoldable) {
            Text(
                text = "已支持展开内屏动态前摄切换；单前摄或由系统底层自动路由内外屏前摄的机型无需手动配置。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun CameraChoiceRow(
    cameras: List<FrontCameraInfo>,
    selectedId: String,
    onSelect: (String) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val options = listOf("" to "自动") + cameras.map { it.id to "前摄 #${it.id}" }
        options.forEach { (id, label) ->
            if (selectedId == id) {
                FilledTonalButton(
                    onClick = { onSelect(id) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(label, style = MaterialTheme.typography.labelSmall)
                }
            } else {
                OutlinedButton(
                    onClick = { onSelect(id) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(label, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun PermissionsCard(
    settings: AppSettings,
    permissions: PermissionSnapshot,
    accessibilityEnabled: Boolean,
    isFoldable: Boolean,
    isTablet: Boolean,
    onRequestCamera: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestWriteSettings: () -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onRequestAutoStart: () -> Unit,
    onRequestAccessibilityGuard: () -> Unit,
    onOpenAppDetails: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("权限与新手引导清单", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

            PermissionRow(
                title = "前置摄像头（必需）",
                subtitle = "仅在姿态停稳后瞬时抓拍 1 帧并立即关闭",
                granted = permissions.cameraGranted,
                onGrant = onRequestCamera
            )

            PermissionRow(
                title = "修改系统设置 WRITE_SETTINGS" + when {
                    isTablet || settings.outerRotationEngine == OuterRotationEngine.SYSTEM_COHERENT -> "（默认原生通道必需）"
                    isFoldable -> "（折叠内屏与连贯过渡必需）"
                    else -> "（桌面连贯过渡推荐）"
                },
                subtitle = when {
                    isFoldable -> "用于写入系统 USER_ROTATION；默认原生通道与折叠屏展开内屏（≥600dp）均通过此权限实现零重叠旋转"
                    isTablet -> "用于写入系统 USER_ROTATION，实现大屏原生四向无重叠旋转"
                    else -> "用于写入系统 USER_ROTATION，实现默认原生通道的零重叠流畅旋转"
                },
                granted = permissions.writeSettingsGranted,
                onGrant = onRequestWriteSettings
            )

            if (!isTablet) {
                PermissionRow(
                    title = "悬浮窗权限 SYSTEM_ALERT_WINDOW" +
                        if (settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY) "（当前悬浮窗通道必需）" else "（可选 · 仅强锁固定方向应用用）",
                    subtitle = "仅在强锁游戏固定左右横屏或开启「悬浮窗强力覆盖」时用于应用内部，进入桌面与多任务一律立即撤除",
                    granted = permissions.overlayGranted,
                    onGrant = onRequestOverlay
                )
            }

            PermissionRow(
                title = "通知权限（可选）",
                subtitle = "仅在开启「常驻实时状态通知」或接收后台恢复提醒时需要",
                granted = permissions.notificationsGranted,
                onGrant = onRequestNotifications
            )

            PermissionRow(
                title = "忽略电池优化 / 无限制省电（推荐）",
                subtitle = "防止国产系统在息屏或后台回收传感器监听服务",
                granted = permissions.ignoringBatteryOptimizations,
                onGrant = onRequestBatteryExemption
            )

            // OEM AutoStart deep-link jump (HyperOS / MIUI / ColorOS / OriginOS / Harmony / OneUI)
            ActionJumpRow(
                title = "添加到后台自启动（国产系统防杀推荐）",
                subtitle = "直达小米澎湃 OS 等系统自启动设置页，避免清理后台或息屏后被系统强杀",
                buttonLabel = "去开启",
                onClick = onRequestAutoStart
            )

            // Optional zero-content Accessibility Launcher/Recents guard
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                PermissionRow(
                    title = "窗口与桌面感知 · 无障碍（可选推荐）",
                    subtitle = if (isFoldable) {
                        "零读取屏幕内容（仅区分普通应用 / 系统桌面 / 多任务），支持按应用规则与外屏切换防错乱"
                    } else {
                        "零读取屏幕内容（仅区分普通应用 / 系统桌面 / 多任务），支持按应用自定义规则与桌面切换防错乱"
                    },
                    granted = accessibilityEnabled,
                    onGrant = onRequestAccessibilityGuard,
                    actionLabel = "去开启"
                )
                if (!accessibilityEnabled) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "侧载安装若提示「受限设置」，先点右侧打开应用详情 → 右上角更多 → 允许受限设置",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f).padding(end = 8.dp)
                        )
                        OutlinedButton(
                            onClick = onOpenAppDetails,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("应用详情", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionJumpRow(
    title: String,
    subtitle: String,
    buttonLabel: String,
    onClick: () -> Unit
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
                imageVector = Icons.Default.Settings,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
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
        Spacer(modifier = Modifier.width(8.dp))
        OutlinedButton(onClick = onClick) {
            Text(buttonLabel)
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    onGrant: () -> Unit,
    actionLabel: String = "去授权"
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
                Text(actionLabel)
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
