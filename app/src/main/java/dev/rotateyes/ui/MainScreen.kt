// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import android.content.res.Configuration
import android.os.Build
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.BuildConfig
import dev.rotateyes.R
import dev.rotateyes.app.AppContainer
import dev.rotateyes.core.display.AdaptiveNavigationPolicy
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.CameraBusyPolicy
import dev.rotateyes.core.model.DarkEnhancementMode
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.FrontCameraInfo
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.PowerSaveModePolicy
import dev.rotateyes.core.model.SensitivityProfile
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.core.model.TriggerReason
import dev.rotateyes.service.LauncherGuardAccessibilityService
import dev.rotateyes.service.OemBackgroundStartHelper
import dev.rotateyes.service.SmartRotateService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

enum class AppTab { CONTROL, RULES, DEBUG }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RotateyesAppScaffold(
    container: AppContainer,
    permissions: PermissionSnapshot,
    selectedTab: AppTab,
    preventDebugScreenshots: Boolean = false,
    onTogglePreventDebugScreenshots: (Boolean) -> Unit = {},
    onSelectTab: (AppTab) -> Unit,
    onRefreshPermissions: () -> Unit,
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
    onOpenAppNotificationSettings: () -> Unit,
    onRequestAccessibilityGuard: () -> Unit,
    onOpenAppDetails: () -> Unit
) {
    val readFailed by container.settingsRepository.readFailed.collectAsStateWithLifecycle()
    val tabState = rememberSaveableStateHolder()

    val appsIcon: @Composable () -> Unit = {
        Icon(painter = painterResource(R.drawable.ic_nav_apps), contentDescription = null)
    }

    val tabContent: @Composable (Modifier) -> Unit = { contentModifier ->
        when (selectedTab) {
            AppTab.CONTROL -> MainControlScreen(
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
                onOpenAppNotificationSettings = onOpenAppNotificationSettings,
                onRequestAccessibilityGuard = onRequestAccessibilityGuard,
                onOpenAppDetails = onOpenAppDetails
            )
            AppTab.RULES -> AppRulesScreen(
                modifier = contentModifier,
                onRequestCamera = onRequestCamera,
                onOpenDiagnostics = { onSelectTab(AppTab.DEBUG) },
                container = container,
                permissions = permissions,
                onRequestAccessibilityGuard = onRequestAccessibilityGuard,
                onRequestWriteSettings = onRequestWriteSettings,
                onRequestOverlay = onRequestOverlay,
                onOpenAppDetails = onOpenAppDetails
            )
            AppTab.DEBUG -> DebugDiagnosticScreen(
                modifier = contentModifier,
                container = container,
                permissions = permissions,
                onRefreshPermissions = onRefreshPermissions,
                onRequestCamera = onRequestCamera
            )
        }
    }

    val contentBody: @Composable (Modifier) -> Unit = { modifier ->
        tabState.SaveableStateProvider(selectedTab.name) { tabContent(modifier) }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val widthDp = maxWidth.value
        val heightDp = maxHeight.value
        val useNavigationRail = AdaptiveNavigationPolicy.shouldUseNavigationRail(
            widthDp = widthDp,
            heightDp = heightDp,
            portraitWindow = LocalConfiguration.current.orientation == Configuration.ORIENTATION_PORTRAIT
        )
        val compactLandscape = AdaptiveNavigationPolicy.isCompactHeightLandscape(
            widthDp = widthDp,
            heightDp = heightDp
        )

        // Keep a single scaffold and state provider as the navigation changes sides.
        Row(modifier = Modifier.fillMaxSize()) {
            if (useNavigationRail) {
                NavigationRail(
                    modifier = Modifier.fillMaxHeight(),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start)
                ) {
                    val itemGap = if (compactLandscape) 4.dp else 8.dp
                    Column(
                        modifier = Modifier
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        if (heightDp >= 390f) {
                            Surface(
                                modifier = Modifier
                                    .padding(top = if (compactLandscape) 6.dp else 10.dp)
                                    .size(if (compactLandscape) 36.dp else 42.dp),
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_tile_rotateyes),
                                        contentDescription = "Rotateyes",
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(if (compactLandscape) 20.dp else 22.dp)
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(if (compactLandscape) 6.dp else 12.dp))
                        NavigationRailItem(
                            selected = selectedTab == AppTab.CONTROL,
                            onClick = { onSelectTab(AppTab.CONTROL) },
                            icon = { Icon(Icons.Default.Home, contentDescription = null) },
                            label = { Text("控制", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                        Spacer(modifier = Modifier.height(itemGap))
                        NavigationRailItem(
                            selected = selectedTab == AppTab.RULES,
                            onClick = { onSelectTab(AppTab.RULES) },
                            icon = appsIcon,
                            label = { Text("应用规则", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                        Spacer(modifier = Modifier.height(itemGap))
                        NavigationRailItem(
                            selected = selectedTab == AppTab.DEBUG,
                            onClick = { onSelectTab(AppTab.DEBUG) },
                            icon = { Icon(painter = painterResource(R.drawable.ic_nav_diagnostics), contentDescription = null) },
                            label = { Text("诊断", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                    }
                }
            }
            val horizontal = if (useNavigationRail) WindowInsetsSides.End else WindowInsetsSides.Horizontal
            Scaffold(
                modifier = Modifier.weight(1f),
                containerColor = MaterialTheme.colorScheme.surface,
                contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + horizontal),
                topBar = {
                    RotateyesContextualTopBar(
                        selectedTab = selectedTab,
                        readFailed = readFailed,
                        compactLandscape = compactLandscape,
                        showBrandEmblem = !useNavigationRail,
                        windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + horizontal),
                        preventDebugScreenshots = preventDebugScreenshots,
                        onTogglePreventDebugScreenshots = onTogglePreventDebugScreenshots
                    )
                },
                bottomBar = {
                    if (!useNavigationRail) {
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
                        ) {
                            NavigationBarItem(
                                selected = selectedTab == AppTab.CONTROL,
                                onClick = { onSelectTab(AppTab.CONTROL) },
                                icon = { Icon(Icons.Default.Home, contentDescription = null) },
                                label = { Text("控制", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            )
                            NavigationBarItem(
                                selected = selectedTab == AppTab.RULES,
                                onClick = { onSelectTab(AppTab.RULES) },
                                icon = appsIcon,
                                label = { Text("应用规则", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            )
                            NavigationBarItem(
                                selected = selectedTab == AppTab.DEBUG,
                                onClick = { onSelectTab(AppTab.DEBUG) },
                                icon = { Icon(painter = painterResource(R.drawable.ic_nav_diagnostics), contentDescription = null) },
                                label = { Text("诊断", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            )
                        }
                    }
                }
            ) { innerPadding ->
                contentBody(Modifier.fillMaxSize().padding(innerPadding))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RotateyesContextualTopBar(
    selectedTab: AppTab,
    readFailed: Boolean,
    compactLandscape: Boolean,
    showBrandEmblem: Boolean,
    windowInsets: WindowInsets,
    preventDebugScreenshots: Boolean,
    onTogglePreventDebugScreenshots: (Boolean) -> Unit
) {
    val titleText = when (selectedTab) {
        AppTab.CONTROL -> "Rotateyes"
        AppTab.RULES -> "应用规则"
        AppTab.DEBUG -> "真机诊断"
    }
    val subtitleText = when {
        readFailed -> "设置读取失败，正在重试"
        selectedTab == AppTab.CONTROL -> "本地离线人脸旋转 · 零联网权限"
        selectedTab == AppTab.RULES -> "强制覆盖应用横竖屏 · 独立于总开关"
        else -> "仅驻内存 · 零落盘 · 切页或退后台即清零"
    }
    val subtitleColor = if (readFailed) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    val debugScreenshotAction: @Composable () -> Unit = {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .padding(end = 12.dp)
                .heightIn(min = 48.dp)
                .toggleable(
                    value = preventDebugScreenshots,
                    role = Role.Switch,
                    onValueChange = onTogglePreventDebugScreenshots
                )
                .padding(horizontal = 4.dp)
        ) {
            Text(
                text = "防截屏",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false
            )
            Switch(
                checked = preventDebugScreenshots,
                onCheckedChange = null
            )
        }
    }

    if (compactLandscape) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(windowInsets)
                    .heightIn(min = 48.dp)
                    .padding(start = 16.dp, end = if (selectedTab == AppTab.DEBUG) 4.dp else 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
                if (selectedTab == AppTab.DEBUG) {
                    // Let the version badge yield space before the screenshot switch.
                    Box(Modifier.weight(1f)) { VersionPillBadge() }
                } else {
                    Text(
                        text = subtitleText,
                        style = MaterialTheme.typography.labelSmall,
                        color = subtitleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (selectedTab == AppTab.DEBUG) {
                    debugScreenshotAction()
                }
            }
        }
    } else {
        TopAppBar(
            windowInsets = windowInsets,
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface,
                scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer
            ),
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (showBrandEmblem && selectedTab == AppTab.CONTROL) {
                        Surface(
                            modifier = Modifier.size(34.dp),
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_tile_rotateyes),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = titleText,
                                style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp),
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                            if (selectedTab == AppTab.DEBUG) {
                                VersionPillBadge()
                            }
                        }
                        Text(
                            text = subtitleText,
                            style = MaterialTheme.typography.labelSmall,
                            color = subtitleColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            },
            actions = {
                if (selectedTab == AppTab.DEBUG) {
                    debugScreenshotAction()
                }
            }
        )
    }
}

@Composable
private fun VersionPillBadge() {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Text(
            text = "V${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

// Camera2 metadata may require several binder calls. Query off the UI thread, and
// refresh on a hardware/permission change or explicit diagnostic refresh, not every FSM state.
@Composable
internal fun rememberFrontCameras(
    container: AppContainer,
    permissions: PermissionSnapshot,
    refreshKey: Any?
): List<FrontCameraInfo> {
    // Avoid enumerating twice while the initial permission snapshot is loading.
    // Cameras visible without a grant must remain selectable before first use.
    if (!permissions.loaded) return emptyList()
    var cameras by remember(container, permissions.cameraGranted) { mutableStateOf(emptyList<FrontCameraInfo>()) }
    LaunchedEffect(container, permissions.cameraGranted, refreshKey) {
        cameras = withContext(Dispatchers.IO) { container.cameraAvailabilityTracker.listFrontCameras() }
    }
    return cameras
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MasterControlCard(
    container: AppContainer,
    settings: AppSettings,
    displayGeometry: DisplayGeometry,
    isFoldable: Boolean,
    accessibilityLive: Boolean,
    permissionsLoaded: Boolean,
    canStart: Boolean,
    missingForStart: List<String>,
    onToggleService: (Boolean) -> Unit,
    onRequestAddQuickSettingsTile: () -> Unit
) {
    // Isolate live FSM flows here so posture/probe updates never recompose the settings cards below.
    val context = LocalContext.current
    val serviceState by container.stateMachine.state.collectAsStateWithLifecycle()
    val powerState by container.effectivePowerSaveState.collectAsStateWithLifecycle()
    val currentOrientation by container.stateMachine.currentOrientation.collectAsStateWithLifecycle()
    val isYielded by container.stateMachine.isYieldedToSystem.collectAsStateWithLifecycle()
    val isPassThroughActive by container.stateMachine.isGravityPassThroughActive.collectAsStateWithLifecycle()
    val activeOverride by container.stateMachine.activeForegroundOverride.collectAsStateWithLifecycle()

    val serviceReady = serviceState != ServiceState.STOPPED && serviceState != ServiceState.DEGRADED
    val isRunning = serviceReady && powerState.effectiveSettings.serviceDesiredEnabled
    val switchEnabled = settings.serviceDesiredEnabled || canStart
    val displayProfile = displayGeometry.foldProfile

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isRunning) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            }
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .toggleable(
                        value = settings.serviceDesiredEnabled,
                        enabled = switchEnabled,
                        role = Role.Switch,
                        onValueChange = onToggleService
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = when {
                            isRunning -> "全局智能旋转已开启"
                            powerState.isPausedByPowerSave -> "全局智能旋转（省电已暂停）"
                            settings.serviceDesiredEnabled -> "全局智能旋转待恢复"
                            else -> "全局智能旋转已关闭"
                        },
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
                        text = when {
                            isRunning && powerState.isDowngradedToEcoByPowerSave ->
                                "${screenPrefix}${serviceState.labelZh} · $controlStatus · 省电临时 1档能效"
                            isRunning -> "${screenPrefix}${serviceState.labelZh} · $controlStatus"
                            powerState.isPausedByPowerSave ->
                                "退出系统省电模式后自动恢复（原设置：${settings.sensitivityProfile.labelZh}）"
                            settings.serviceDesiredEnabled && canStart ->
                                "服务未运行，可点击下方重新启动"
                            settings.serviceDesiredEnabled ->
                                "服务未运行，请先检查下方所需权限"
                            settings.hasFaceRules && canStart && serviceReady && accessibilityLive ->
                                "仅在指定应用和屏幕上识别人脸"
                            settings.hasFaceRules && canStart && accessibilityLive ->
                                "按应用识别未运行，可点击下方重新启动"
                            settings.hasFaceRules -> "按应用识别未就绪，请检查权限"
                            settings.perAppRules.isNotEmpty() && accessibilityLive -> "已配置的应用仍按各自规则旋转"
                            else -> "${screenPrefix}$controlStatus"
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Switch(
                    checked = settings.serviceDesiredEnabled,
                    enabled = switchEnabled,
                    onCheckedChange = null
                )
            }

            if (permissionsLoaded && !canStart) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "请在下方开启${missingForStart.joinToString("和")}权限",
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
                } else if (settings.serviceDesiredEnabled && !powerState.isPausedByPowerSave && canStart) {
                    FilledTonalButton(
                        onClick = { onToggleService(true) }
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("重新启动")
                    }
                } else if (!settings.serviceDesiredEnabled && settings.hasFaceRules &&
                    !serviceReady && canStart && accessibilityLive
                ) {
                    FilledTonalButton(
                        onClick = {
                            SmartRotateService.startFromForeground(context, restoreOnly = true)
                        }
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("重新启动")
                    }
                }
                OutlinedButton(onClick = onRequestAddQuickSettingsTile) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("添加控制中心开关")
                }
            }
        }
    }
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
    onOpenAppNotificationSettings: () -> Unit,
    onRequestAccessibilityGuard: () -> Unit,
    onOpenAppDetails: () -> Unit
) {
    val settings by container.settings.collectAsStateWithLifecycle()
    val powerState by container.effectivePowerSaveState.collectAsStateWithLifecycle()
    val accessibilityLive by LauncherGuardAccessibilityService.isRunning.collectAsStateWithLifecycle()
    val serviceRunning by remember(container) {
        container.stateMachine.state
            .map { it != ServiceState.STOPPED && it != ServiceState.DEGRADED }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = container.isServiceActive())

    val displayGeometry = remember(LocalConfiguration.current) {
        container.currentDisplayGeometry()
    }
    val displayProfile = displayGeometry.foldProfile
    val formFactor = remember(displayGeometry) {
        container.currentDeviceFormFactor(displayGeometry)
    }
    val isFoldable = formFactor == DeviceFormFactor.FOLDABLE
    val isTablet = formFactor == DeviceFormFactor.TABLET

    val rotationPermReady = settings.outerRotationEngine.hasRotationPermission(
        displayGeometry.isLargeScreen, permissions.writeSettingsGranted, permissions.overlayGranted
    )
    val canStart = permissions.cameraGranted && rotationPermReady
    val rotationPermission = if (displayGeometry.isLargeScreen ||
        settings.outerRotationEngine == OuterRotationEngine.SYSTEM_COHERENT
    ) "修改系统设置" else "悬浮窗"
    val missingForStart = listOfNotNull(
        "相机".takeUnless { permissions.cameraGranted },
        rotationPermission.takeUnless { rotationPermReady }
    )

    val primaryColumnCards: @Composable () -> Unit = {
        MasterControlCard(
            container = container,
            settings = settings,
            displayGeometry = displayGeometry,
            isFoldable = isFoldable,
            accessibilityLive = accessibilityLive,
            permissionsLoaded = permissions.loaded,
            canStart = canStart,
            missingForStart = missingForStart,
            onToggleService = onToggleService,
            onRequestAddQuickSettingsTile = onRequestAddQuickSettingsTile
        )

        PermissionsCard(
            settings = settings,
            permissions = permissions,
            missingForStart = missingForStart,
            accessibilityLive = accessibilityLive,
            isFoldable = isFoldable,
            isTablet = isTablet,
            isLargeScreen = displayGeometry.isLargeScreen,
            onRequestCamera = onRequestCamera,
            onRequestWriteSettings = onRequestWriteSettings,
            onRequestOverlay = onRequestOverlay,
            onRequestAccessibilityGuard = onRequestAccessibilityGuard,
            onOpenAppDetails = onOpenAppDetails
        )

        ResponseCard(
            profile = settings.sensitivityProfile,
            pitchNudgeEnabled = settings.pitchNudgeEnabled,
            isDowngradedToEcoByPowerSave = powerState.isDowngradedToEcoByPowerSave,
            onSelectProfile = { container.saveSetting { setSensitivityProfile(it) } },
            onToggleNudge = { container.saveSetting { setPitchNudgeEnabled(it) } }
        )
    }

    val secondaryColumnCards: @Composable () -> Unit = {
        SettingsGroup(
            title = if (isFoldable) "内外屏与桌面" else "旋转与桌面",
            summary = settings.rotationSummary(formFactor)
        ) {
            // Unfolded inner-screen / tablet section (hidden on standard slab phones)
                if (isFoldable || isTablet) {
                    Text(
                        text = if (isFoldable) "展开内屏" else "桌面与多任务",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Column(modifier = Modifier.selectableGroup()) {
                        InnerLauncherPolicy.entries.forEach { innerPolicy ->
                            PolicyOption(
                                label = innerPolicy.labelZh,
                                description = innerPolicy.descZh,
                                selected = settings.innerLauncherPolicy == innerPolicy,
                                onSelect = { container.saveSetting { setInnerLauncherPolicy(innerPolicy) } }
                            )
                        }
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
                    Column(modifier = Modifier.selectableGroup()) {
                        OuterRotationEngine.entries.forEach { engine ->
                            PolicyOption(
                                label = engine.labelZh,
                                description = engine.descZh,
                                selected = settings.outerRotationEngine == engine,
                                onSelect = { container.saveSetting { setOuterRotationEngine(engine) } }
                            )
                        }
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
                    Column(modifier = Modifier.selectableGroup()) {
                        OuterLauncherRecentsPolicy.entries.forEach { policy ->
                            PolicyOption(
                                label = policy.labelZh,
                                description = policy.descZh,
                                selected = settings.outerLauncherPolicy == policy,
                                onSelect = { container.saveSetting { setOuterLauncherPolicy(policy) } }
                            )
                        }
                    }

                    HorizontalDivider()
                }

                SettingToggleRow(
                    title = "视频自动全屏协同",
                    subtitle = "人脸与重力方向一致时，允许视频应用自动切换全屏",
                    checked = settings.gravityAlignedPassThroughEnabled,
                    onCheckedChange = { enabled ->
                        container.saveSetting { setGravityAlignedPassThroughEnabled(enabled) }
                    }
                )
            }

            SettingsGroup(
                title = "相机占用与识别失败",
                summary = settings.fallbackSummary()
            ) {
                Text(
                    text = "前摄被占用时",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Column(modifier = Modifier.selectableGroup()) {
                    CameraBusyPolicy.entries.forEach { busyPolicy ->
                        PolicyOption(
                            label = busyPolicy.labelZh,
                            description = busyPolicy.descZh,
                            selected = settings.cameraBusyPolicy == busyPolicy,
                            onSelect = { container.saveSetting { setCameraBusyPolicy(busyPolicy) } }
                        )
                    }
                }

                HorizontalDivider()

                Text(
                    text = "暗光或无人脸时",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Column(modifier = Modifier.selectableGroup()) {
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

            val isPreTiramisu = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
            val serviceActiveOrEnabled = serviceRunning || settings.serviceDesiredEnabled
            val missingNotifications = settings.statusNotificationEnabled && !permissions.notificationsGranted
            val showMinimalChannelGuide = serviceActiveOrEnabled &&
                !settings.statusNotificationEnabled &&
                !permissions.minimalNotifChannelHidden
            SettingsGroup(
                title = "省电联动、后台与通知",
                summary = when {
                    permissions.loaded && missingNotifications -> "实时状态通知需要通知权限"
                    permissions.loaded && showMinimalChannelGuide && !isPreTiramisu ->
                        "系统仍显示前台占位通知 · 点此隐藏"
                    permissions.loaded && showMinimalChannelGuide ->
                        "可隐藏系统前台占位通知 · 省电时${settings.powerSaveModePolicy.shortLabel}"
                    permissions.hyperOsBackgroundPopupAllowed == false -> "自动恢复需允许后台弹出界面"
                    powerState.isPausedByPowerSave -> "系统省电模式生效中 · 已暂停全局识别"
                    powerState.isDowngradedToEcoByPowerSave -> "系统省电模式生效中 · 已临时切至 1档能效"
                    settings.statusNotificationEnabled -> "实时状态通知已开启 · 省电时${settings.powerSaveModePolicy.shortLabel}"
                    else -> "省电时${settings.powerSaveModePolicy.shortLabel} · 自启动与通知"
                },
                needsAttention = permissions.loaded &&
                    (missingNotifications || (showMinimalChannelGuide && !isPreTiramisu))
            ) {
                Text(
                    text = if (powerState.isSystemPowerSaveMode) "系统省电模式联动（当前省电模式已开启）" else "系统省电模式联动",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Column(modifier = Modifier.selectableGroup()) {
                    PowerSaveModePolicy.entries.forEach { policy ->
                        PolicyOption(
                            label = policy.labelZh,
                            description = policy.descZh,
                            selected = settings.powerSaveModePolicy == policy,
                            onSelect = { container.saveSetting { setPowerSaveModePolicy(policy) } }
                        )
                    }
                }

                HorizontalDivider()

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingToggleRow(
                        title = "实时状态通知",
                        subtitle = when {
                            missingNotifications -> "请在下方开启通知权限"
                            settings.statusNotificationEnabled ->
                                "在通知栏显示实时判定、快捷校准按钮及恢复提醒"
                            permissions.minimalNotifChannelHidden ->
                                "已关闭，通知栏零打扰"
                            else ->
                                "关闭后不推送状态详情，仅保留系统前台服务所需占位通道"
                        },
                        checked = settings.statusNotificationEnabled,
                        onCheckedChange = { enabled ->
                            container.saveSetting { setStatusNotificationEnabled(enabled) }
                            if (enabled && !permissions.notificationsGranted) {
                                onRequestNotifications()
                            }
                        }
                    )
                    if (permissions.loaded && showMinimalChannelGuide) {
                        val guideContainer = if (isPreTiramisu) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.errorContainer
                        }
                        val guideContent = if (isPreTiramisu) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onErrorContainer
                        }
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = guideContainer
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "隐藏系统前台占位通知",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = guideContent
                                )
                                Text(
                                    text = if (isPreTiramisu) {
                                        "Android 10–12 默认开启应用通知，前台服务运行期间系统会在通知栏展示「Rotateyes 运行中」。关闭「后台服务占位」通道或关闭本应用通知即可永久隐藏，不影响后台运行。"
                                    } else {
                                        "当前已开启本应用通知权限，Android 会为前台相机服务展示「Rotateyes 运行中」占位卡片。关闭「后台服务占位」通道或关闭本应用通知即可永久隐藏，不影响后台运行。"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = guideContent
                                )
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    FilledTonalButton(
                                        onClick = onHideMinimalNotification,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Text("关闭占位通道", style = MaterialTheme.typography.labelSmall)
                                    }
                                    OutlinedButton(
                                        onClick = onOpenAppNotificationSettings,
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Text("关闭应用通知", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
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

                HorizontalDivider()
                if (settings.statusNotificationEnabled) {
                    PermissionRow(
                        title = "通知权限（实时状态必需）",
                        subtitle = "用于实时状态通知与异常恢复提醒",
                        granted = permissions.notificationsGranted,
                        onGrant = onRequestNotifications
                    )
                } else if (!showMinimalChannelGuide) {
                    PermissionRow(
                        title = if (permissions.minimalNotifChannelHidden) {
                            "系统通知（已静默 · 推荐）"
                        } else {
                            "系统通知设置"
                        },
                        subtitle = if (permissions.minimalNotifChannelHidden) {
                            "通知栏零打扰，前台服务仍正常运行"
                        } else {
                            "服务运行时如需隐藏通知栏占位卡片，可关闭「后台服务占位」通道"
                        },
                        actionLabel = "去设置",
                        onGrant = onOpenAppNotificationSettings
                    )
                }

                PermissionRow(
                    title = "忽略电池优化（可选）",
                    subtitle = "若后台服务经常中断，可在「所有应用」中找到 Rotateyes，选择不优化",
                    granted = permissions.ignoringBatteryOptimizations,
                    onGrant = onRequestBatteryExemption
                )

                PermissionRow(
                    title = "后台自启动",
                    subtitle = "允许重启或深度省电后由系统唤醒本应用",
                    actionLabel = "去设置",
                    onGrant = onRequestAutoStart
                )

                if (OemBackgroundStartHelper.isXiaomiOrHyperOs()) {
                    val popupAllowed = permissions.hyperOsBackgroundPopupAllowed
                    if (popupAllowed != null) {
                        PermissionRow(
                            title = "后台弹出界面（澎湃 OS）",
                            subtitle = "允许重启或退出深度省电后无感拉起核心服务",
                            granted = popupAllowed,
                            onGrant = onRequestBackgroundPopup,
                            actionLabel = "去开启"
                        )
                    } else {
                        PermissionRow(
                            title = "后台弹出界面（澎湃 OS）",
                            subtitle = "在权限管理中允许后台弹出界面，便于重启后自动拉起",
                            actionLabel = "去设置",
                            onGrant = onRequestBackgroundPopup
                        )
                    }
                }
            }

            SettingsGroup(
                title = "更多设置",
                summary = if (isTablet) "躺卧复核、暗光增强与解锁校准" else "躺卧复核、暗光增强、解锁校准与倒置"
            ) {
                SettingToggleRow(
                    title = "躺卧与临界复核",
                    subtitle = when (settings.sensitivityProfile.confirmMode) {
                        dev.rotateyes.core.model.ConfirmMode.NONE -> "当前档位已关闭二次复核"
                        dev.rotateyes.core.model.ConfirmMode.BORDERLINE_ONLY ->
                            "1档仅在角度极度歪斜时补拍单次确认，日常清晰识别不重复开相机"
                        dev.rotateyes.core.model.ConfirmMode.HIGH_RISK_ONLY ->
                            "仅在仰躺、侧躺冲突或歪头临界角时复核，坐姿清晰转屏只拍一帧"
                        dev.rotateyes.core.model.ConfirmMode.FULL ->
                            "大角度转动及躺卧后均延迟复核一次，防止首拍未稳"
                    },
                    enabled = settings.sensitivityProfile.allowConfirmRecheck,
                    checked = settings.postSettleRecheckEnabled && settings.sensitivityProfile.allowConfirmRecheck,
                    onCheckedChange = { container.saveSetting { setPostSettleRecheckEnabled(it) } }
                )

                HorizontalDivider()

                Text(
                    text = "暗光识别增强",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Column(modifier = Modifier.selectableGroup()) {
                    DarkEnhancementMode.entries.forEach { mode ->
                        PolicyOption(
                            label = mode.labelZh,
                            description = mode.descZh,
                            selected = settings.darkEnhancementMode == mode,
                            onSelect = { container.saveSetting { setDarkEnhancementMode(mode) } }
                        )
                    }
                }

                HorizontalDivider()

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

                val frontCameras = rememberFrontCameras(container, permissions, displayProfile)
                val hasCameraPreference = settings.preferredInnerCameraId.isNotBlank() ||
                    settings.preferredOuterCameraId.isNotBlank()
                if (permissions.loaded && (isFoldable || frontCameras.size >= 2 || hasCameraPreference)) {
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

    val scroll = rememberScrollState()
    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        val twoColumnDashboard = maxWidth >= 700.dp
        val spacing = if (twoColumnDashboard) 12.dp else 10.dp
        val maxContentWidth = if (twoColumnDashboard) 1080.dp else 720.dp
        // Keep scroll position and expanded SettingsGroup state in the exact same composition slots
        // across single/two-column width transitions without FlowRow intrinsic queries.
        Column(
            modifier = Modifier
                .widthIn(max = maxContentWidth)
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(horizontal = 16.dp, vertical = spacing)
        ) {
            ResponsiveTwoColumnLayout(
                twoColumns = twoColumnDashboard,
                columnSpacing = 12.dp,
                rowSpacing = spacing,
                modifier = Modifier.fillMaxWidth(),
                first = {
                    Column(verticalArrangement = Arrangement.spacedBy(spacing)) {
                        primaryColumnCards()
                    }
                },
                second = {
                    Column(verticalArrangement = Arrangement.spacedBy(spacing)) {
                        secondaryColumnCards()
                    }
                }
            )
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun ResponsiveTwoColumnLayout(
    twoColumns: Boolean,
    columnSpacing: Dp,
    rowSpacing: Dp,
    modifier: Modifier = Modifier,
    first: @Composable () -> Unit,
    second: @Composable () -> Unit
) {
    Layout(
        content = {
            first()
            second()
        },
        modifier = modifier
    ) { measurables, constraints ->
        val colGapPx = columnSpacing.roundToPx()
        val rowGapPx = rowSpacing.roundToPx()
        val maxW = constraints.maxWidth
        if (twoColumns && measurables.size == 2 && maxW != Constraints.Infinity) {
            val colW = ((maxW - colGapPx) / 2).coerceAtLeast(0)
            val childConstraints = Constraints(
                minWidth = colW,
                maxWidth = colW,
                minHeight = 0,
                maxHeight = constraints.maxHeight
            )
            val left = measurables[0].measure(childConstraints)
            val right = measurables[1].measure(childConstraints)
            val totalHeight = maxOf(left.height, right.height).coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(maxW, totalHeight) {
                left.placeRelative(0, 0)
                right.placeRelative(colW + colGapPx, 0)
            }
        } else {
            val childConstraints = Constraints(
                minWidth = constraints.minWidth,
                maxWidth = maxW,
                minHeight = 0,
                maxHeight = constraints.maxHeight
            )
            val placeables = measurables.map { it.measure(childConstraints) }
            val totalWidth = placeables.maxOfOrNull { it.width }?.coerceIn(constraints.minWidth, maxW) ?: constraints.minWidth
            val totalHeight = (placeables.sumOf { it.height } + rowGapPx * (placeables.size - 1).coerceAtLeast(0))
                .coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(totalWidth, totalHeight) {
                var y = 0
                placeables.forEachIndexed { idx, placeable ->
                    placeable.placeRelative(0, y)
                    y += placeable.height
                    if (idx < placeables.lastIndex) y += rowGapPx
                }
            }
        }
    }
}

private fun AppSettings.rotationSummary(formFactor: DeviceFormFactor): String {
    val inner = when (innerLauncherPolicy) {
        InnerLauncherPolicy.ALLOW_ROTATE -> "桌面自由旋转"
        InnerLauncherPolicy.LOCK_NATURAL -> "桌面与多任务回正"
    }
    val outer = when (outerRotationEngine) {
        OuterRotationEngine.SYSTEM_COHERENT -> "系统旋转"
        OuterRotationEngine.OVERLAY_APP_ONLY -> "悬浮窗锁定"
    }
    val launcher = when (outerLauncherPolicy) {
        OuterLauncherRecentsPolicy.COHERENT_NATIVE -> "桌面原生竖屏"
        OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY -> "仅桌面锁定竖屏"
        OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS -> "桌面与多任务锁定竖屏"
        OuterLauncherRecentsPolicy.NO_PROTECTION -> "桌面跟随识别"
    }
    return when (formFactor) {
        DeviceFormFactor.FOLDABLE -> "内屏$inner · 外屏$outer，$launcher"
        DeviceFormFactor.TABLET -> inner
        DeviceFormFactor.SLAB_PHONE -> "$outer · $launcher"
    }
}

private fun AppSettings.fallbackSummary(): String {
    val busy = when (cameraBusyPolicy) {
        CameraBusyPolicy.YIELD_TO_SYSTEM -> "交给系统"
        CameraBusyPolicy.KEEP_LAST_ORIENTATION -> "保持方向"
    }
    val failed = when (fallbackPolicy) {
        FallbackPolicy.YIELD_TO_SYSTEM -> "交给系统"
        FallbackPolicy.KEEP_CURRENT -> "保持方向"
        FallbackPolicy.FALLBACK_TO_GRAVITY -> "跟随重力"
    }
    return "占用时$busy · 识别失败时$failed"
}

@Composable
private fun SettingsGroup(
    title: String,
    summary: String,
    needsAttention: Boolean = false,
    content: @Composable () -> Unit
) {
    var expanded by rememberSaveable { mutableStateOf(needsAttention) }
    LaunchedEffect(needsAttention) {
        if (needsAttention) expanded = true
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .clickable(role = Role.Button, onClickLabel = if (expanded) "收起" else "展开") {
                    expanded = !expanded
                }
                .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (needsAttention) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                painter = painterResource(if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more),
                contentDescription = null
            )
        }
        if (expanded) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                HorizontalDivider()
                content()
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResponseCard(
    profile: SensitivityProfile,
    pitchNudgeEnabled: Boolean,
    isDowngradedToEcoByPowerSave: Boolean,
    onSelectProfile: (SensitivityProfile) -> Unit,
    onToggleNudge: (Boolean) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("响应灵敏度", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            val fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
            FlowRow(
                modifier = Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                maxItemsInEachRow = if (fontScale >= 1.5f) 3 else Int.MAX_VALUE
            ) {
                SensitivityProfile.entries.forEach { tier ->
                    val selected = tier == profile
                    Surface(
                        modifier = Modifier.weight(1f).widthIn(min = 42.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest
                    ) {
                        Box(
                            modifier = Modifier.selectable(selected, role = Role.RadioButton) {
                                if (!selected) onSelectProfile(tier)
                            }.heightIn(min = 48.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = tier.shortLabel,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
            Text(
                text = "${profile.level} 档 · ${profile.descZh}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (isDowngradedToEcoByPowerSave) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Text(
                        text = "系统省电模式开启中：当前临时运行于 1档 · 极致能效，退出省电后自动恢复为 ${profile.labelZh}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
            }
            HorizontalDivider()
            SettingToggleRow(
                title = "顶一下校准",
                subtitle = "方向不对时，把屏幕上沿朝脸快速轻顶一下。",
                checked = pitchNudgeEnabled,
                onCheckedChange = onToggleNudge
            )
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CameraChoiceRow(
    cameras: List<FrontCameraInfo>,
    selectedId: String,
    onSelect: (String) -> Unit
) {
    if (selectedId.isNotBlank() && cameras.none { it.id == selectedId }) {
        Text("未找到前摄 #$selectedId，暂时自动选择", style = MaterialTheme.typography.bodySmall)
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val options = listOf("" to "自动") + cameras.map { it.id to "前摄 #${it.id}" }
        options.forEach { (id, label) ->
            val isSelected = selectedId == id
            val semMod = Modifier.semantics { selected = isSelected }
            if (isSelected) {
                FilledTonalButton(
                    onClick = { onSelect(id) },
                    modifier = semMod
                ) {
                    Text(label, style = MaterialTheme.typography.labelSmall)
                }
            } else {
                OutlinedButton(
                    onClick = { onSelect(id) },
                    modifier = semMod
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
    missingForStart: List<String>,
    accessibilityLive: Boolean,
    isFoldable: Boolean,
    isTablet: Boolean,
    isLargeScreen: Boolean,
    onRequestCamera: () -> Unit,
    onRequestWriteSettings: () -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestAccessibilityGuard: () -> Unit,
    onOpenAppDetails: () -> Unit
) {
    val needsOuterGuard = !isTablet && (
        settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY ||
            settings.outerLauncherPolicy == OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY ||
            settings.outerLauncherPolicy == OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS
        )
    val needsInnerGuard = (isFoldable || isTablet) && settings.innerLauncherPolicy == InnerLauncherPolicy.LOCK_NATURAL
    val needsAccessibility = !accessibilityLive && (
        permissions.accessibilityGuardEnabled || settings.perAppRules.isNotEmpty() || needsOuterGuard || needsInnerGuard
        )
    val hasActiveAppRules = settings.perAppRules.values.any { rules ->
        if (isFoldable) rules.outer != AppRotationRule.DEFAULT || rules.inner != AppRotationRule.DEFAULT
        else if (isTablet) rules.inner != AppRotationRule.DEFAULT
        else rules.outer != AppRotationRule.DEFAULT
    }
    val gaps = missingForStart + listOfNotNull(
        "窗口感知无障碍".takeIf { needsAccessibility },
        "外屏悬浮窗".takeIf {
            isFoldable && isLargeScreen && settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY &&
                !permissions.overlayGranted
        },
        "应用规则悬浮窗".takeIf {
            hasActiveAppRules && !permissions.overlayGranted &&
                !(settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY && !isLargeScreen) &&
                !(isFoldable && isLargeScreen && settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY)
        }
    )
    SettingsGroup(
        title = "权限设置",
        summary = when {
            !permissions.loaded -> "正在检查权限状态…"
            gaps.isNotEmpty() -> "待开启 · ${gaps.joinToString("、")}"
            !accessibilityLive -> "智能旋转已就绪 · 应用规则需开启无障碍"
            else -> "智能旋转与应用规则已就绪"
        },
        needsAttention = permissions.loaded && gaps.isNotEmpty()
    ) {
        PermissionRow(
            title = "相机权限（智能旋转必需）",
            subtitle = "校准时短暂使用前摄，在本机识别人脸方向",
            granted = permissions.cameraGranted,
            onGrant = onRequestCamera
        )

        val usesOverlay = settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY
        PermissionRow(
            title = if (!usesOverlay || isLargeScreen) "修改系统设置（必需）" else "修改系统设置（推荐）",
            subtitle = "让系统按识别结果旋转屏幕",
            granted = permissions.writeSettingsGranted,
            onGrant = onRequestWriteSettings
        )

        if (!isTablet || hasActiveAppRules) {
            PermissionRow(
                title = "悬浮窗权限" + when {
                    usesOverlay && !isTablet -> if (isFoldable) "（外屏必需）" else "（当前模式必需）"
                    hasActiveAppRules -> "（应用规则强控必需）"
                    else -> "（可选）"
                },
                subtitle = "用于按应用规则强行覆盖应用自身方向限制，回桌面自动撤除",
                granted = permissions.overlayGranted,
                onGrant = onRequestOverlay
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PermissionRow(
                title = "窗口感知无障碍（应用规则必需）",
                subtitle = if (permissions.accessibilityGuardEnabled) {
                    "服务尚未连接，请在系统设置中重新开关"
                } else {
                    "在本机根据包名和窗口事件区分应用、桌面与多任务"
                },
                granted = accessibilityLive,
                onGrant = onRequestAccessibilityGuard,
                actionLabel = if (permissions.accessibilityGuardEnabled) "重新连接" else "去开启"
            )
            if (!accessibilityLive) {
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

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean? = null,
    onGrant: () -> Unit,
    actionLabel: String = "去授权"
) {
    val description: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = when (granted) {
                    true -> Icons.Default.CheckCircle
                    false -> Icons.Default.Warning
                    null -> Icons.Default.Settings
                },
                contentDescription = if (granted == true) "已授权" else null,
                tint = if (granted == false) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column {
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                if (granted != true) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
    if (granted == true) {
        description(Modifier.fillMaxWidth())
        return
    }
    AdaptiveTrailingRow(
        stackBelowWidth = (136 + 96 * LocalConfiguration.current.fontScale).dp,
        modifier = Modifier.fillMaxWidth(),
        leading = { description(Modifier.fillMaxWidth()) },
        trailing = { OutlinedButton(onClick = onGrant) { Text(actionLabel) } }
    )
}

@Composable
private fun AdaptiveTrailingRow(
    stackBelowWidth: Dp,
    horizontalGap: Dp = 8.dp,
    verticalGap: Dp = 4.dp,
    modifier: Modifier = Modifier,
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit
) {
    Layout(
        content = {
            Box { leading() }
            Box { trailing() }
        },
        modifier = modifier
    ) { measurables, constraints ->
        val maxW = constraints.maxWidth
        val hGap = horizontalGap.roundToPx()
        val vGap = verticalGap.roundToPx()
        val stackThreshold = stackBelowWidth.roundToPx()
        val loose = Constraints(minWidth = 0, maxWidth = maxW, minHeight = 0, maxHeight = constraints.maxHeight)
        if (maxW != Constraints.Infinity && maxW < stackThreshold) {
            val top = measurables[0].measure(
                Constraints(minWidth = maxW, maxWidth = maxW, minHeight = 0, maxHeight = constraints.maxHeight)
            )
            val bottom = measurables[1].measure(loose)
            val h = (top.height + vGap + bottom.height).coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(maxW, h) {
                top.placeRelative(0, 0)
                bottom.placeRelative((maxW - bottom.width).coerceAtLeast(0), top.height + vGap)
            }
        } else {
            val right = measurables[1].measure(loose)
            val leftMaxW = if (maxW == Constraints.Infinity) {
                Constraints.Infinity
            } else {
                (maxW - right.width - hGap).coerceAtLeast(0)
            }
            val leftMinW = if (maxW == Constraints.Infinity) 0 else leftMaxW
            val left = measurables[0].measure(
                Constraints(minWidth = leftMinW, maxWidth = leftMaxW, minHeight = 0, maxHeight = constraints.maxHeight)
            )
            val w = if (maxW == Constraints.Infinity) left.width + hGap + right.width else maxW
            val h = maxOf(left.height, right.height).coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(w, h) {
                left.placeRelative(0, (h - left.height) / 2)
                right.placeRelative((w - right.width).coerceAtLeast(0), (h - right.height) / 2)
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
            .heightIn(min = 48.dp).padding(vertical = 6.dp),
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
        ).heightIn(min = 48.dp),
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
