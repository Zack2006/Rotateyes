// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.app.AppContainer
import dev.rotateyes.core.display.AdaptiveNavigationPolicy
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
import dev.rotateyes.service.OemBackgroundStartHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
    onRequestBackgroundPopup: () -> Unit,
    onHideMinimalNotification: () -> Unit,
    onRequestAccessibilityGuard: () -> Unit,
    onOpenAppDetails: () -> Unit
) {
    val settings by container.settings.collectAsStateWithLifecycle()
    val readFailed by container.settingsRepository.readFailed.collectAsStateWithLifecycle()
    val tabState = rememberSaveableStateHolder()
    val customRuleCount = settings.perAppRules.size
    val rulesLabel = if (customRuleCount > 0) "应用规则($customRuleCount)" else "应用规则"

    val tabContent: @Composable (Modifier) -> Unit = { contentModifier ->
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
                onRequestBackgroundPopup = onRequestBackgroundPopup,
                onHideMinimalNotification = onHideMinimalNotification,
                onRequestAccessibilityGuard = onRequestAccessibilityGuard,
                onOpenAppDetails = onOpenAppDetails
            )
            2 -> AppRulesScreen(
                modifier = contentModifier,
                container = container,
                permissions = permissions,
                onRequestAccessibilityGuard = onRequestAccessibilityGuard,
                onRequestWriteSettings = onRequestWriteSettings,
                onRequestOverlay = onRequestOverlay,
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

    val contentBody: @Composable (Modifier) -> Unit = { modifier ->
        tabState.SaveableStateProvider(selectedTab) { tabContent(modifier) }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        // Aspect-ratio-aware foldable & large-screen navigation:
        // - Horizontal / Landscape wide screen (e.g. 860x608dp) or nearly-square big foldable -> Left NavigationRail
        // - Vertical / Portrait wide foldable (e.g. 608x860dp), compact outer screen, or split screen -> Bottom NavigationBar
        val useNavigationRail = AdaptiveNavigationPolicy.shouldUseNavigationRail(
            widthDp = maxWidth.value,
            heightDp = maxHeight.value
        )
        val topBarSubtitle = if (readFailed) "设置读取失败，正在重试" else "本地离线人脸旋转 · 零联网权限"
        val subtitleColor = if (readFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant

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
                        icon = { Icon(Icons.Default.Home, contentDescription = "控制") },
                        label = { Text("控制") }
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
                        icon = { Icon(Icons.Default.BugReport, contentDescription = "诊断") },
                        label = { Text("诊断") }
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
                                        color = subtitleColor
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
                                    color = subtitleColor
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
                            icon = { Icon(Icons.Default.Home, contentDescription = "控制") },
                            label = { Text("控制") }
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
                            icon = { Icon(Icons.Default.BugReport, contentDescription = "诊断") },
                            label = { Text("诊断") }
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

// Camera2 metadata may require several binder calls. Query off the UI thread, and
// refresh on a hardware/permission change or explicit diagnostic refresh, not every FSM state.
@Composable
internal fun rememberFrontCameras(
    container: AppContainer,
    cameraGranted: Boolean,
    refreshKey: Any?
): List<FrontCameraInfo> {
    var cameras by remember(container, cameraGranted) { mutableStateOf(emptyList<FrontCameraInfo>()) }
    LaunchedEffect(container, cameraGranted, refreshKey) {
        cameras = withContext(Dispatchers.IO) { container.cameraAvailabilityTracker.listFrontCameras() }
    }
    return cameras
}

@OptIn(ExperimentalLayoutApi::class)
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
    onRequestBackgroundPopup: () -> Unit,
    onHideMinimalNotification: () -> Unit,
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

    val accessibilityEnabled = permissions.accessibilityGuardEnabled || accessibilityLive

    val displayGeometry = remember(LocalConfiguration.current, currentOrientation) {
        container.currentDisplayGeometry()
    }
    val displayProfile = displayGeometry.foldProfile
    val frontCameras = rememberFrontCameras(container, permissions.cameraGranted, displayProfile)
    val formFactor = remember(displayGeometry) {
        container.currentDeviceFormFactor(displayGeometry)
    }
    val isFoldable = formFactor == DeviceFormFactor.FOLDABLE
    val isTablet = formFactor == DeviceFormFactor.TABLET

    val isRunning = serviceState != ServiceState.STOPPED && serviceState != ServiceState.DEGRADED
    val rotationPermReady = settings.outerRotationEngine.hasRotationPermission(
        displayGeometry.isLargeScreen, permissions.writeSettingsGranted, permissions.overlayGranted
    )
    val canStart = permissions.cameraGranted && rotationPermReady

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 800.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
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
                                text = if (isRunning) "智能旋转已开启" else "智能旋转已关闭",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            val shownOrientation = if (isRunning) currentOrientation else displayGeometry.currentOrientation
                            val controlStatus = activeOverride.controlLabel(
                                shownOrientation, displayGeometry.isNaturalLandscape, isYielded, isPassThroughActive
                            )
                            val screenPrefix = if (isFoldable) "${displayProfile.labelZh} · " else ""
                            Text(
                                text = "${screenPrefix}${serviceState.labelZh} · $controlStatus",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(
                            checked = isRunning,
                            enabled = isRunning || canStart,
                            onCheckedChange = { checked -> onToggleService(checked) }
                        )
                    }

                    if (!canStart) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = if (isRunning) "当前模式缺少权限，请补充授权或切换旋转通道"
                                else "请先在下方授予相机与旋转权限",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    FlowRow(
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
                            Text("添加控制中心开关")
                        }
                    }

                    lastReport?.let { report ->
                        Spacer(modifier = Modifier.height(10.dp))
                        HorizontalDivider()
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "${report.triggerReason.labelZh}：${report.decisionSummary}",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                        val camInfo = if (report.cameraId.isNotBlank()) "前摄#${report.cameraId} · " else ""
                        Text(
                            text = "${camInfo}${report.captureMs}ms 抓拍 · ${report.inferMs}ms 识别 · 亮度 ${"%.0f".format(report.meanLuma)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Permissions checklist (hides long subtitles automatically once granted)
            PermissionsCard(
                settings = settings,
                permissions = permissions,
                accessibilityEnabled = accessibilityEnabled,
                isFoldable = isFoldable,
                isTablet = isTablet,
                isLargeScreen = displayGeometry.isLargeScreen,
                onRequestCamera = onRequestCamera,
                onRequestNotifications = onRequestNotifications,
                onRequestWriteSettings = onRequestWriteSettings,
                onRequestOverlay = onRequestOverlay,
                onRequestBatteryExemption = onRequestBatteryExemption,
                onRequestAutoStart = onRequestAutoStart,
                onRequestBackgroundPopup = onRequestBackgroundPopup,
                onRequestAccessibilityGuard = onRequestAccessibilityGuard,
                onOpenAppDetails = onOpenAppDetails
            )

            // Rotation & Desktop/Recents strategy card (auto-tailored to Foldable / Tablet / Slab)
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = when (formFactor) {
                            DeviceFormFactor.FOLDABLE -> "内外屏旋转策略"
                            DeviceFormFactor.TABLET -> "大屏旋转策略"
                            DeviceFormFactor.SLAB_PHONE -> "旋转与桌面策略"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )

                    // Unfolded inner-screen / tablet section (hidden on standard slab phones)
                    if (isFoldable || isTablet) {
                        Text(
                            text = if (isFoldable) "展开内屏" else "桌面与多任务",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        InnerLauncherPolicy.entries.forEach { innerPolicy ->
                            PolicyOption(
                                label = innerPolicy.labelZh,
                                description = innerPolicy.descZh,
                                selected = settings.innerLauncherPolicy == innerPolicy,
                                onSelect = { container.saveSetting { setInnerLauncherPolicy(innerPolicy) } }
                            )
                        }
                        HorizontalDivider()
                    }

                    // Compact-screen engine & Desktop/Recents section (hidden on tablets)
                    if (!isTablet) {
                        Text(
                            text = if (isFoldable) "外屏旋转通道" else "旋转通道",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        OuterRotationEngine.entries.forEach { engine ->
                            PolicyOption(
                                label = engine.labelZh,
                                description = engine.descZh,
                                selected = settings.outerRotationEngine == engine,
                                onSelect = { container.saveSetting { setOuterRotationEngine(engine) } }
                            )
                        }
                        if (settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY && !permissions.writeSettingsGranted) {
                            Text(
                                text = if (displayGeometry.isLargeScreen) "当前大屏需要「修改系统设置」权限"
                                    else "建议同时授予「修改系统设置」以保证过渡连贯",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        HorizontalDivider()

                        Text(
                            text = if (isFoldable) "外屏桌面与多任务" else "桌面与多任务",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        val needsA11yUrgently = settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY ||
                            settings.outerLauncherPolicy == OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY ||
                            settings.outerLauncherPolicy == OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS
                        if (!accessibilityEnabled) {
                            Text(
                                text = if (needsA11yUrgently) {
                                    "当前选项需要开启无障碍才能区分桌面与多任务"
                                } else {
                                    "开启无障碍后支持按应用规则与精确返回保护"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (needsA11yUrgently) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilledTonalButton(
                                    onClick = onRequestAccessibilityGuard,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                ) {
                                    Text("开启无障碍", style = MaterialTheme.typography.labelSmall)
                                }
                                OutlinedButton(
                                    onClick = onOpenAppDetails,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text("受限设置", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                        OuterLauncherRecentsPolicy.entries.forEach { policy ->
                            PolicyOption(
                                label = policy.labelZh,
                                description = policy.descZh,
                                selected = settings.outerLauncherPolicy == policy,
                                onSelect = { container.saveSetting { setOuterLauncherPolicy(policy) } }
                            )
                        }

                        HorizontalDivider()
                    }

                    SettingToggleRow(
                        title = "视频自动全屏协同",
                        subtitle = "人脸与重力同向时放行原生旋转，支持 B站等横屏自动全屏；倾斜即预锁防误转",
                        checked = settings.gravityAlignedPassThroughEnabled,
                        onCheckedChange = { enabled ->
                            container.saveSetting { setGravityAlignedPassThroughEnabled(enabled) }
                        }
                    )
                }
            }

            // Sensitivity, camera-busy & dark fallback card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("灵敏度与避让", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                    var draftProfile by remember { mutableStateOf<SensitivityProfile?>(null) }
                    val profile = draftProfile ?: settings.sensitivityProfile
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "响应灵敏度",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "${profile.level}档 · ${profile.shortLabel}",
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
                                draftProfile = SensitivityProfile.fromLevel(round(raw).toInt())
                            },
                            onValueChangeFinished = {
                                val target = draftProfile
                                draftProfile = null
                                if (target != null && target != settings.sensitivityProfile) {
                                    container.saveSetting { setSensitivityProfile(target) }
                                }
                            },
                            valueRange = 1f..4f,
                            steps = 2,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            SensitivityProfile.entries.forEach { tier ->
                                val selected = tier == profile
                                if (selected) {
                                    FilledTonalButton(
                                        onClick = { container.saveSetting { setSensitivityProfile(tier) } },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 6.dp)
                                    ) {
                                        Text("${tier.level}档", style = MaterialTheme.typography.labelSmall)
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { container.saveSetting { setSensitivityProfile(tier) } },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 6.dp)
                                    ) {
                                        Text("${tier.level}档", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }

                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = if (settings.pitchNudgeEnabled) {
                                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f)
                                }
                            )
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .toggleable(
                                        value = settings.pitchNudgeEnabled,
                                        role = Role.Switch,
                                        onValueChange = { enabled ->
                                            container.saveSetting { setPitchNudgeEnabled(enabled) }
                                        }
                                    )
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "快捷重识手势 · 顶一下校准",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Switch(
                                        checked = settings.pitchNudgeEnabled,
                                        onCheckedChange = null
                                    )
                                }
                                Text(
                                    text = if (settings.pitchNudgeEnabled) {
                                        "认错方向时，任意握姿将屏幕上方快速向人脸轻顶一下（俯仰轴点动），全档位含省电档均会立刻触发一次校准。"
                                    } else {
                                        "已关闭「顶一下」特别动作加强，保留原有的常规 3D 姿态与俯仰动态识别。"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (settings.pitchNudgeEnabled) {
                                    Text(
                                        text = "当前 ${profile.level}档 判定：幅度 ≥${profile.nudgeMinAngleDeg.toInt()}° · 速度 ≥${profile.nudgeMinPeakSpeedDegPerSec.toInt()}°/s · 偏轴 ≤${profile.nudgeMaxOffAxisDeg.toInt()}°",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider()

                    Text(
                        text = "前摄被占用时",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    CameraBusyPolicy.entries.forEach { busyPolicy ->
                        PolicyOption(
                            label = busyPolicy.labelZh,
                            description = busyPolicy.descZh,
                            selected = settings.cameraBusyPolicy == busyPolicy,
                            onSelect = { container.saveSetting { setCameraBusyPolicy(busyPolicy) } }
                        )
                    }

                    HorizontalDivider()

                    Text(
                        text = "暗光或无人脸时",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    FallbackPolicy.entries.forEach { policy ->
                        PolicyOption(
                            label = policy.labelZh,
                            description = policy.descZh,
                            selected = settings.fallbackPolicy == policy,
                            onSelect = { container.saveSetting { setFallbackPolicy(policy) } }
                        )
                    }
                }
            }

            // System & auxiliary switches card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "更多选项",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )

                    SettingToggleRow(
                        title = "躺卧二次复核",
                        subtitle = if (settings.sensitivityProfile.allowConfirmRecheck) {
                            "大角度躺下后延迟复核一次，防止首拍未躺稳"
                        } else {
                            "1档省电模式下自动关闭"
                        },
                        enabled = settings.sensitivityProfile.allowConfirmRecheck,
                        checked = settings.postSettleRecheckEnabled && settings.sensitivityProfile.allowConfirmRecheck,
                        onCheckedChange = { container.saveSetting { setPostSettleRecheckEnabled(it) } }
                    )

                    SettingToggleRow(
                        title = "暗光提亮增强",
                        subtitle = "低亮度环境自动增亮补检",
                        checked = settings.lowLightBoostEnabled,
                        onCheckedChange = { container.saveSetting { setLowLightBoostEnabled(it) } }
                    )

                    SettingToggleRow(
                        title = "解锁自动校准",
                        subtitle = "亮屏解锁后自动校验一次方向",
                        checked = settings.recheckOnUnlock,
                        onCheckedChange = { container.saveSetting { setRecheckOnUnlock(it) } }
                    )

                    if (!isTablet) {
                        SettingToggleRow(
                            title = if (isFoldable) "允许外屏 180° 倒置" else "允许 180° 倒置",
                            subtitle = if (isFoldable) "内屏已自动支持四向旋转" else "允许手机倒拿时上下翻转",
                            checked = settings.allowReversePortrait,
                            onCheckedChange = { container.saveSetting { setAllowReversePortrait(it) } }
                        )
                    }

                    HorizontalDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SettingToggleRow(
                            title = "实时状态通知",
                            subtitle = when {
                                settings.statusNotificationEnabled && !permissions.notificationsGranted ->
                                    "通知权限尚未授予，请在权限清单中开启"
                                settings.statusNotificationEnabled ->
                                    "在通知栏显示实时判定与快捷校准按钮"
                                permissions.minimalNotifChannelHidden ->
                                    "已彻底隐藏（静默运行中，无常驻通知）"
                                else ->
                                    "已关闭详细通知；Android 要求前台服务保留占位通知，点下方关闭单通道即可彻底隐藏"
                            },
                            checked = settings.statusNotificationEnabled,
                            onCheckedChange = { enabled ->
                                container.saveSetting { setStatusNotificationEnabled(enabled) }
                                if (enabled && !permissions.notificationsGranted) {
                                    onRequestNotifications()
                                }
                            }
                        )
                        if (!settings.statusNotificationEnabled && !permissions.minimalNotifChannelHidden) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                OutlinedButton(
                                    onClick = onHideMinimalNotification,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                ) {
                                    Text("隐藏常驻占位通知", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }

                    SettingToggleRow(
                        title = "隐藏后台任务卡片",
                        subtitle = "退回桌面后不在最近任务中显示本应用",
                        checked = settings.excludeFromRecentsEnabled,
                        onCheckedChange = { enabled ->
                            container.saveSetting { setExcludeFromRecentsEnabled(enabled) }
                        }
                    )

                    val hasCameraPreference = settings.preferredInnerCameraId.isNotBlank() ||
                        settings.preferredOuterCameraId.isNotBlank()
                    if (isFoldable || frontCameras.size >= 2 || hasCameraPreference) {
                        HorizontalDivider()
                        FoldableCameraSection(
                            frontCameras = frontCameras,
                            currentProfile = displayProfile,
                            isFoldable = isFoldable,
                            settings = settings,
                            onSelectOuter = { id -> container.saveSetting { setPreferredOuterCameraId(id) } },
                            onSelectInner = { id -> container.saveSetting { setPreferredInnerCameraId(id) } }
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
            text = if (isFoldable) "折叠屏前摄镜头" else "前摄镜头选择",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
        val summary = if (frontCameras.isEmpty()) {
            "未检测到前置摄像头"
        } else {
            val ids = frontCameras.joinToString(" · ") { "#${it.id}(${it.sensorOrientationDeg}°)" }
            if (isFoldable) "当前${currentProfile.labelZh} · 镜头 $ids" else "镜头 $ids"
        }
        Text(
            text = summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // Tablets also use INNER_UNFOLDED in the camera selector. Show its actual
        // preference, and keep the reset button available if the pinned lens disappears.
        if ((isFoldable || currentProfile == DisplayFoldProfile.INNER_UNFOLDED) &&
            (frontCameras.size >= 2 || settings.preferredInnerCameraId.isNotBlank())
        ) {
            if (isFoldable) Text("展开内屏前摄", style = MaterialTheme.typography.labelMedium)
            CameraChoiceRow(
                cameras = frontCameras,
                selectedId = settings.preferredInnerCameraId,
                onSelect = onSelectInner
            )
        }
        if ((isFoldable || currentProfile == DisplayFoldProfile.OUTER_OR_SLAB) &&
            (frontCameras.size >= 2 || settings.preferredOuterCameraId.isNotBlank())
        ) {
            if (isFoldable) Text("折叠外屏前摄", style = MaterialTheme.typography.labelMedium)
            CameraChoiceRow(
                cameras = frontCameras,
                selectedId = settings.preferredOuterCameraId,
                onSelect = onSelectOuter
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
    if (selectedId.isNotBlank() && cameras.none { it.id == selectedId }) {
        Text("未找到前摄 #$selectedId，暂时自动选择", style = MaterialTheme.typography.bodySmall)
    }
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
    isLargeScreen: Boolean,
    onRequestCamera: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestWriteSettings: () -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onRequestAutoStart: () -> Unit,
    onRequestBackgroundPopup: () -> Unit,
    onRequestAccessibilityGuard: () -> Unit,
    onOpenAppDetails: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("权限清单", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

            PermissionRow(
                title = "相机权限（必需）",
                subtitle = "仅停稳后瞬时抓拍 1 帧，用完即关",
                granted = permissions.cameraGranted,
                onGrant = onRequestCamera
            )

            val usesOverlay = settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY
            PermissionRow(
                title = if (!usesOverlay || isLargeScreen) "修改系统设置（必需）" else "修改系统设置（推荐）",
                subtitle = "控制系统屏幕方向，零悬浮窗防重叠",
                granted = permissions.writeSettingsGranted,
                onGrant = onRequestWriteSettings
            )

            if (!isTablet) {
                PermissionRow(
                    title = "悬浮窗权限" +
                        if (usesOverlay) (if (isFoldable) "（外屏必需）" else "（当前模式必需）") else "（可选）",
                    subtitle = "用于强锁固定方向游戏，回桌面自动撤除",
                    granted = permissions.overlayGranted,
                    onGrant = onRequestOverlay
                )
            }

            PermissionRow(
                title = "通知权限（可选）",
                subtitle = "不需要常驻通知可不授予；仅用于实时状态与重启恢复提醒",
                granted = permissions.notificationsGranted,
                onGrant = onRequestNotifications
            )

            PermissionRow(
                title = "忽略电池优化（可选）",
                subtitle = "若后台服务经常中断，可在「所有应用」中找到 Rotateyes，选择不优化",
                granted = permissions.ignoringBatteryOptimizations,
                onGrant = onRequestBatteryExemption
            )

            ActionJumpRow(
                title = "后台自启动（防杀推荐）",
                subtitle = "允许重启或深度省电后由系统唤醒本应用",
                buttonLabel = "去设置",
                onClick = onRequestAutoStart
            )

            if (OemBackgroundStartHelper.isXiaomiOrHyperOs()) {
                val popupAllowed = permissions.hyperOsBackgroundPopupAllowed
                if (popupAllowed != null) {
                    PermissionRow(
                        title = "后台弹出界面（澎湃 OS 自启必需）",
                        subtitle = "允许重启或退出深度省电后无感拉起核心服务",
                        granted = popupAllowed,
                        onGrant = onRequestBackgroundPopup,
                        actionLabel = "去开启"
                    )
                } else {
                    ActionJumpRow(
                        title = "后台弹出界面（澎湃 OS 自启必需）",
                        subtitle = "在权限管理中允许后台弹出界面，便于重启后自动拉起",
                        buttonLabel = "去设置",
                        onClick = onRequestBackgroundPopup
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                PermissionRow(
                    title = "窗口感知无障碍（推荐）",
                    subtitle = "在本机根据包名和窗口事件区分应用、桌面与多任务",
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
                            text = "提示「受限设置」请先在应用详情右上角允许",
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
                if (!granted) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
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
private fun PolicyOption(
    label: String,
    description: String,
    selected: Boolean,
    onSelect: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(modifier = Modifier.padding(start = 12.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = onCheckedChange
        ),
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
        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}
