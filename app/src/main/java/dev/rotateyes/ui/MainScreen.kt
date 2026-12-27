// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import android.content.res.Configuration
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailDefaults
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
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
import dev.rotateyes.core.model.AppLanguage
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppSettings
import dev.rotateyes.core.model.CameraBusyPolicy
import dev.rotateyes.core.model.ConfirmMode
import dev.rotateyes.core.model.DarkEnhancementMode
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.FrontCameraInfo
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.PowerSaveModePolicy
import dev.rotateyes.core.model.ScreenOrientation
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
    onSelectLanguage: (AppLanguage) -> Unit = {},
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
    val strings = LocalStrings.current
    val readFailed by container.settingsRepository.readFailed.collectAsStateWithLifecycle()
    val tabState = rememberSaveableStateHolder()

    val appsIcon: @Composable () -> Unit = {
        Icon(painter = painterResource(R.drawable.ic_nav_apps), contentDescription = null)
    }
    val navBarItemColors = NavigationBarItemDefaults.colors(
        selectedIconColor = MaterialTheme.colorScheme.primary,
        selectedTextColor = MaterialTheme.colorScheme.primary,
        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
    )
    val navRailItemColors = NavigationRailItemDefaults.colors(
        selectedIconColor = MaterialTheme.colorScheme.primary,
        selectedTextColor = MaterialTheme.colorScheme.primary,
        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
    )

    val tabContent: @Composable (Modifier) -> Unit = { contentModifier ->
        when (selectedTab) {
            AppTab.CONTROL -> MainControlScreen(
                modifier = contentModifier,
                container = container,
                permissions = permissions,
                onSelectLanguage = onSelectLanguage,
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

        Row(modifier = Modifier.fillMaxSize()) {
            if (useNavigationRail) {
                NavigationRail(
                    modifier = Modifier.fillMaxHeight(),
                    containerColor = RotateyesDesign.cardSurfaceColor(),
                    windowInsets = NavigationRailDefaults.windowInsets
                ) {
                    val itemGap = if (compactLandscape) 4.dp else 10.dp
                    Column(
                        modifier = Modifier
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        if (heightDp >= 390f) {
                            BrandMarkBadge(
                                size = if (compactLandscape) 34.dp else 40.dp,
                                modifier = Modifier.padding(top = if (compactLandscape) 6.dp else 12.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(if (compactLandscape) 8.dp else 16.dp))
                        NavigationRailItem(
                            selected = selectedTab == AppTab.CONTROL,
                            onClick = { onSelectTab(AppTab.CONTROL) },
                            colors = navRailItemColors,
                            icon = { Icon(Icons.Default.Home, contentDescription = null) },
                            label = { Text(strings.navControl, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                        Spacer(modifier = Modifier.height(itemGap))
                        NavigationRailItem(
                            selected = selectedTab == AppTab.RULES,
                            onClick = { onSelectTab(AppTab.RULES) },
                            colors = navRailItemColors,
                            icon = appsIcon,
                            label = { Text(strings.navRules, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                        Spacer(modifier = Modifier.height(itemGap))
                        NavigationRailItem(
                            selected = selectedTab == AppTab.DEBUG,
                            onClick = { onSelectTab(AppTab.DEBUG) },
                            colors = navRailItemColors,
                            icon = { Icon(painter = painterResource(R.drawable.ic_nav_diagnostics), contentDescription = null) },
                            label = { Text(strings.navDiagnostics, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                    }
                }
                VerticalDivider(
                    thickness = 0.75.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
                )
            }
            val horizontal = if (useNavigationRail) WindowInsetsSides.End else WindowInsetsSides.Horizontal
            Scaffold(
                modifier = Modifier.weight(1f),
                containerColor = MaterialTheme.colorScheme.background,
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
                        Column(modifier = Modifier.fillMaxWidth()) {
                            HorizontalDivider(
                                thickness = 0.75.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
                            )
                            NavigationBar(
                                containerColor = RotateyesDesign.cardSurfaceColor(),
                                tonalElevation = 0.dp,
                                windowInsets = NavigationBarDefaults.windowInsets
                            ) {
                                NavigationBarItem(
                                    selected = selectedTab == AppTab.CONTROL,
                                    onClick = { onSelectTab(AppTab.CONTROL) },
                                    colors = navBarItemColors,
                                    icon = { Icon(Icons.Default.Home, contentDescription = null) },
                                    label = { Text(strings.navControl, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                )
                                NavigationBarItem(
                                    selected = selectedTab == AppTab.RULES,
                                    onClick = { onSelectTab(AppTab.RULES) },
                                    colors = navBarItemColors,
                                    icon = appsIcon,
                                    label = { Text(strings.navRules, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                )
                                NavigationBarItem(
                                    selected = selectedTab == AppTab.DEBUG,
                                    onClick = { onSelectTab(AppTab.DEBUG) },
                                    colors = navBarItemColors,
                                    icon = { Icon(painter = painterResource(R.drawable.ic_nav_diagnostics), contentDescription = null) },
                                    label = { Text(strings.navDiagnostics, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                )
                            }
                        }
                    }
                }
            ) { innerPadding ->
                contentBody(Modifier.fillMaxSize().padding(innerPadding))
            }
        }
    }
}

@Composable
private fun BrandMarkBadge(
    size: Dp,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.size(size),
        shape = RoundedCornerShape(size * 0.30f),
        color = MaterialTheme.colorScheme.primaryContainer,
        border = RotateyesDesign.hairlineBorder(accent = true, alpha = 0.22f)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                painter = painterResource(R.drawable.ic_tile_rotateyes),
                contentDescription = "Rotateyes",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(size * 0.56f)
            )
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
    val strings = LocalStrings.current
    val titleText = when (selectedTab) {
        AppTab.CONTROL -> strings.topBarControlTitle
        AppTab.RULES -> strings.topBarRulesTitle
        AppTab.DEBUG -> strings.topBarDebugTitle
    }

    val debugScreenshotAction: @Composable () -> Unit = {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .padding(end = 12.dp)
                .heightIn(min = 48.dp)
                .clip(RotateyesDesign.PillShape)
                .toggleable(
                    value = preventDebugScreenshots,
                    role = Role.Switch,
                    onValueChange = onTogglePreventDebugScreenshots
                )
                .padding(horizontal = 6.dp)
        ) {
            Text(
                text = strings.topBarAntiScreenshot,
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

    val offlineTrustPill: @Composable () -> Unit = {
        Surface(
            modifier = Modifier.padding(end = 16.dp),
            shape = RotateyesDesign.PillShape,
            color = RotateyesDesign.recessedSurfaceColor()
        ) {
            Text(
                text = strings.topBarOfflinePill,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }
    }

    if (compactLandscape) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Surface(
                color = MaterialTheme.colorScheme.background,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(windowInsets)
                        .heightIn(min = 48.dp)
                        .padding(start = 16.dp, end = if (selectedTab == AppTab.DEBUG) 4.dp else 0.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = titleText,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        softWrap = false
                    )
                    if (readFailed) {
                        Text(
                            text = strings.topBarSettingsReadFailed,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    } else if (selectedTab == AppTab.DEBUG) {
                        Box(Modifier.weight(1f)) { VersionPillBadge() }
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                    if (selectedTab == AppTab.DEBUG) {
                        debugScreenshotAction()
                    } else if (selectedTab == AppTab.CONTROL) {
                        offlineTrustPill()
                    }
                }
            }
            HorizontalDivider(
                thickness = 0.75.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
            )
        }
    } else {
        TopAppBar(
            windowInsets = windowInsets,
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background,
                scrolledContainerColor = RotateyesDesign.cardSurfaceColor()
            ),
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (showBrandEmblem && selectedTab == AppTab.CONTROL) {
                        BrandMarkBadge(size = 32.dp)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = titleText,
                                modifier = Modifier.weight(1f, fill = false),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                softWrap = false
                            )
                            if (selectedTab == AppTab.DEBUG) {
                                VersionPillBadge()
                            }
                        }
                        if (readFailed) {
                            Text(
                                text = strings.topBarSettingsReadFailed,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        } else if (selectedTab == AppTab.DEBUG) {
                            Text(
                                text = strings.topBarDebugPrivacyNote,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            },
            actions = {
                when (selectedTab) {
                    AppTab.CONTROL -> offlineTrustPill()
                    AppTab.DEBUG -> debugScreenshotAction()
                    AppTab.RULES -> Unit
                }
            }
        )
    }
}

@Composable
private fun VersionPillBadge() {
    Surface(
        shape = RoundedCornerShape(7.dp),
        color = RotateyesDesign.recessedSurfaceColor(),
        border = RotateyesDesign.hairlineBorder()
    ) {
        Text(
            text = "v${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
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
): List<FrontCameraInfo>? {
    if (!permissions.loaded) return null
    var cameras by remember(container, permissions.cameraGranted) { mutableStateOf<List<FrontCameraInfo>?>(null) }
    LaunchedEffect(container, permissions.cameraGranted, refreshKey) {
        cameras = withContext(Dispatchers.IO) { container.cameraAvailabilityTracker.listFrontCameras() }
    }
    return cameras
}

/**
 * Quiet, precision optical orientation badge (zero idle animation cost — animates via spring
 * strictly when actual screen orientation changes).
 */
@Composable
private fun OpticalOrientationDial(
    orientation: ScreenOrientation,
    isRunning: Boolean,
    isProbing: Boolean,
    modifier: Modifier = Modifier
) {
    // Shortest-path continuous rotation so 270° -> 0° turns +90° instead of -270°.
    var accumulatedDeg by remember { mutableFloatStateOf(orientation.degrees.toFloat()) }
    LaunchedEffect(orientation) {
        val target = orientation.degrees.toFloat()
        var delta = (target - accumulatedDeg) % 360f
        if (delta > 180f) delta -= 360f
        if (delta < -180f) delta += 360f
        accumulatedDeg += delta
    }
    val animatedDeg by animateFloatAsState(
        targetValue = accumulatedDeg,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "orientation_dial_deg"
    )
    val ringColor by animateColorAsState(
        targetValue = when {
            isProbing -> MaterialTheme.colorScheme.primary
            isRunning -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
            else -> MaterialTheme.colorScheme.outlineVariant
        },
        animationSpec = tween(220),
        label = "orientation_dial_ring"
    )
    val frameColor by animateColorAsState(
        targetValue = if (isRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = tween(220),
        label = "orientation_dial_frame"
    )
    val wellBg = if (isRunning) {
        RotateyesDesign.cardSurfaceColor()
    } else {
        RotateyesDesign.recessedSurfaceColor()
    }

    Box(
        modifier = modifier
            .size(46.dp)
            .clip(CircleShape)
            .background(wellBg),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = 1.5.dp.toPx()
            drawCircle(
                color = ringColor,
                radius = (size.minDimension - strokePx) / 2f,
                style = Stroke(width = strokePx)
            )
            // Negative angle because Android Surface rotation is CCW while Canvas.rotate is CW.
            rotate(degrees = -animatedDeg) {
                val phoneW = size.width * 0.34f
                val phoneH = size.height * 0.50f
                val left = (size.width - phoneW) / 2f
                val top = (size.height - phoneH) / 2f
                drawRoundRect(
                    color = frameColor,
                    topLeft = Offset(left, top),
                    size = Size(phoneW, phoneH),
                    cornerRadius = CornerRadius(3.5.dp.toPx(), 3.5.dp.toPx()),
                    style = Stroke(width = 1.6.dp.toPx())
                )
                // Top camera dot indicating physical top edge of the device
                drawCircle(
                    color = frameColor,
                    radius = 1.8.dp.toPx(),
                    center = Offset(size.width / 2f, top + 4.dp.toPx())
                )
            }
        }
    }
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
    canStartGlobal: Boolean,
    canStartRules: Boolean,
    missingForStart: List<String>,
    onToggleService: (Boolean) -> Unit,
    onRequestAddQuickSettingsTile: () -> Unit
) {
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    // Isolate live FSM flows here so posture/probe updates never recompose settings cards below.
    val serviceState by container.stateMachine.state.collectAsStateWithLifecycle()
    val powerState by container.effectivePowerSaveState.collectAsStateWithLifecycle()
    val currentOrientation by container.stateMachine.currentOrientation.collectAsStateWithLifecycle()
    val isYielded by container.stateMachine.isYieldedToSystem.collectAsStateWithLifecycle()
    val isPassThroughActive by container.stateMachine.isGravityPassThroughActive.collectAsStateWithLifecycle()
    val activeOverride by container.stateMachine.activeForegroundOverride.collectAsStateWithLifecycle()

    val serviceReady = serviceState != ServiceState.STOPPED && serviceState != ServiceState.DEGRADED
    val isRunning = serviceReady && powerState.effectiveSettings.serviceDesiredEnabled
    val isProbing = serviceState == ServiceState.CAPTURING || serviceState == ServiceState.INFERRING
    val switchEnabled = settings.serviceDesiredEnabled || canStartGlobal
    val displayProfile = displayGeometry.foldProfile

    val cardBg by animateColorAsState(
        targetValue = if (isRunning) {
            RotateyesDesign.heroActiveSurfaceColor()
        } else {
            RotateyesDesign.cardSurfaceColor()
        },
        animationSpec = tween(220),
        label = "hero_card_bg"
    )

    val pillLabel: String
    val pillDotColor: Color
    val pillBg: Color
    val pillFg: Color
    when {
        isRunning -> {
            pillLabel = strings.heroPillRunning
            pillDotColor = RotateyesDesign.activeIndicatorColor()
            pillBg = RotateyesDesign.heroElevatedPillColor()
            pillFg = MaterialTheme.colorScheme.onSurface
        }
        powerState.isPausedByPowerSave -> {
            pillLabel = strings.heroPillPowerSave
            pillDotColor = MaterialTheme.colorScheme.tertiary
            pillBg = MaterialTheme.colorScheme.tertiaryContainer
            pillFg = MaterialTheme.colorScheme.onTertiaryContainer
        }
        !settings.serviceDesiredEnabled && settings.hasFaceRules && serviceReady && accessibilityLive -> {
            pillLabel = strings.heroPillStandby
            pillDotColor = MaterialTheme.colorScheme.primary
            pillBg = MaterialTheme.colorScheme.primaryContainer
            pillFg = MaterialTheme.colorScheme.onPrimaryContainer
        }
        else -> {
            pillLabel = strings.heroPillOff
            pillDotColor = MaterialTheme.colorScheme.outline
            pillBg = RotateyesDesign.recessedSurfaceColor()
            pillFg = MaterialTheme.colorScheme.onSurfaceVariant
        }
    }

    val shownOrientation = if (isRunning) currentOrientation else displayGeometry.currentOrientation
    val controlStatus = activeOverride.localizedControlLabel(
        shownOrientation,
        displayGeometry.isNaturalLandscape,
        isYielded,
        isPassThroughActive,
        lang
    )

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RotateyesDesign.HeroShape,
        color = cardBg,
        border = RotateyesDesign.hairlineBorder(accent = isRunning)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Top row: optical orientation dial + title/status pill + master switch
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clip(RotateyesDesign.OptionShape)
                    .toggleable(
                        value = settings.serviceDesiredEnabled,
                        enabled = switchEnabled,
                        role = Role.Switch,
                        onValueChange = { next ->
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onToggleService(next)
                        }
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                OpticalOrientationDial(
                    orientation = shownOrientation,
                    isRunning = isRunning,
                    isProbing = isProbing
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Surface(
                        shape = RotateyesDesign.PillShape,
                        color = pillBg
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(pillDotColor)
                            )
                            Text(
                                text = if (isRunning) {
                                    "$pillLabel · ${serviceState.localizedLabel(lang)}"
                                } else {
                                    pillLabel
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = pillFg,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Text(
                        text = when {
                            isRunning -> strings.heroTitleRunning
                            powerState.isPausedByPowerSave -> strings.heroTitlePowerSavePaused
                            settings.serviceDesiredEnabled -> strings.heroTitlePendingRecovery
                            else -> strings.heroTitleOff
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(
                    checked = settings.serviceDesiredEnabled,
                    enabled = switchEnabled,
                    onCheckedChange = null
                )
            }

            // Secondary status / glanceable chips
            val statusDetail: String? = when {
                isRunning -> null
                powerState.isPausedByPowerSave ->
                    strings.heroSubtitlePowerSavePaused(settings.sensitivityProfile.localizedLabel(lang))
                settings.serviceDesiredEnabled && canStartGlobal -> strings.heroSubtitleNeedRestart
                settings.serviceDesiredEnabled -> strings.heroSubtitleNeedPerm
                settings.hasFaceRules && canStartRules && serviceReady && accessibilityLive ->
                    strings.heroSubtitleRulesRunning
                settings.hasFaceRules && canStartRules && accessibilityLive ->
                    strings.heroSubtitleRulesNeedRestart
                settings.hasFaceRules -> strings.heroSubtitleRulesNotReady
                settings.perAppRules.isNotEmpty() && accessibilityLive -> strings.heroSubtitlePerAppActive
                else -> null
            }

            if (statusDetail != null) {
                Text(
                    text = statusDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (isFoldable) {
                        HeroMetaChip(text = displayProfile.localizedLabel(lang))
                    }
                    HeroMetaChip(text = controlStatus, emphasized = isRunning)
                    if (isRunning && powerState.isDowngradedToEcoByPowerSave) {
                        HeroMetaChip(text = strings.heroEcoDowngradeTag, tertiary = true)
                    } else if (isRunning) {
                        HeroMetaChip(text = settings.sensitivityProfile.localizedLabel(lang))
                    }
                }
            }

            if (permissionsLoaded && !canStartGlobal && missingForStart.isNotEmpty()) {
                Surface(
                    shape = RotateyesDesign.OptionShape,
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
                ) {
                    Text(
                        text = strings.heroMissingPermissions(missingForStart.joinToString(strings.permJoinSeparator)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            // Action strip
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (isRunning) {
                    FilledTonalButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            container.stateMachine.triggerManualProbe(
                                reason = TriggerReason.MANUAL_TILE,
                                bypassCooldown = true
                            )
                        },
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(strings.heroCalibrateNow, maxLines = 1, softWrap = false)
                    }
                } else if (settings.serviceDesiredEnabled && !powerState.isPausedByPowerSave && canStartGlobal) {
                    FilledTonalButton(
                        onClick = { onToggleService(true) },
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(strings.heroRestart, maxLines = 1, softWrap = false)
                    }
                } else if (!settings.serviceDesiredEnabled && settings.hasFaceRules &&
                    !serviceReady && canStartRules && accessibilityLive
                ) {
                    FilledTonalButton(
                        onClick = {
                            SmartRotateService.startFromForeground(context, restoreOnly = true)
                        },
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(strings.heroRestart, maxLines = 1, softWrap = false)
                    }
                }
                OutlinedButton(
                    onClick = onRequestAddQuickSettingsTile,
                    border = RotateyesDesign.hairlineBorder(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(strings.heroAddQsTile, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
private fun HeroMetaChip(
    text: String,
    emphasized: Boolean = false,
    tertiary: Boolean = false
) {
    val bg = when {
        tertiary -> MaterialTheme.colorScheme.tertiaryContainer
        emphasized -> RotateyesDesign.heroElevatedPillColor()
        else -> RotateyesDesign.recessedSurfaceColor()
    }
    val fg = when {
        tertiary -> MaterialTheme.colorScheme.onTertiaryContainer
        emphasized -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(9.dp),
        color = bg
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MainControlScreen(
    modifier: Modifier,
    container: AppContainer,
    permissions: PermissionSnapshot,
    onSelectLanguage: (AppLanguage) -> Unit,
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
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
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
        displayGeometry.isLargeScreen,
        permissions.writeSettingsGranted,
        permissions.overlayGranted
    )
    // Separate readiness for GLOBAL vs RULES-only mode (Issue #1 Item #10a)
    val canStartGlobal = permissions.cameraGranted && rotationPermReady
    val canStartRules = permissions.cameraGranted &&
        (permissions.overlayGranted || permissions.writeSettingsGranted)
    val rotationPermission = if (displayGeometry.isLargeScreen ||
        settings.outerRotationEngine == OuterRotationEngine.SYSTEM_COHERENT
    ) strings.permGapWriteSettings else strings.permGapOverlay
    val missingForStart = listOfNotNull(
        strings.permGapCamera.takeUnless { permissions.cameraGranted },
        rotationPermission.takeUnless { rotationPermReady }
    )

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
    val permissionGaps = missingForStart + listOfNotNull(
        strings.permGapA11y.takeIf { needsAccessibility },
        strings.permGapOuterOverlay.takeIf {
            isFoldable && displayGeometry.isLargeScreen &&
                settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY &&
                !permissions.overlayGranted
        },
        strings.permGapRulesOverlay.takeIf {
            hasActiveAppRules && !permissions.overlayGranted &&
                !(settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY && !displayGeometry.isLargeScreen) &&
                !(isFoldable && displayGeometry.isLargeScreen &&
                    settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY)
        }
    )
    val promotePermissions = permissions.loaded && permissionGaps.isNotEmpty()

    val permissionsSection: @Composable () -> Unit = {
        PermissionsCard(
            settings = settings,
            permissions = permissions,
            gaps = permissionGaps,
            hasActiveAppRules = hasActiveAppRules,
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
    }

    val responseSection: @Composable () -> Unit = {
        ResponseCard(
            profile = settings.sensitivityProfile,
            pitchNudgeEnabled = settings.pitchNudgeEnabled,
            isDowngradedToEcoByPowerSave = powerState.isDowngradedToEcoByPowerSave,
            onSelectProfile = { container.saveSetting { setSensitivityProfile(it) } },
            onToggleNudge = { container.saveSetting { setPitchNudgeEnabled(it) } }
        )
    }

    val primaryColumnCards: @Composable () -> Unit = {
        MasterControlCard(
            container = container,
            settings = settings,
            displayGeometry = displayGeometry,
            isFoldable = isFoldable,
            accessibilityLive = accessibilityLive,
            permissionsLoaded = permissions.loaded,
            canStartGlobal = canStartGlobal,
            canStartRules = canStartRules,
            missingForStart = missingForStart,
            onToggleService = onToggleService,
            onRequestAddQuickSettingsTile = onRequestAddQuickSettingsTile
        )

        // Avoid cold-start card swap for configured users: only promote Permissions once loaded with actual gaps.
        if (promotePermissions) {
            permissionsSection()
            responseSection()
        } else {
            responseSection()
            permissionsSection()
        }
    }

    val secondaryColumnCards: @Composable () -> Unit = {
        SettingsGroup(
            title = if (isFoldable) strings.displayGroupFoldableTitle else strings.displayGroupStandardTitle,
            summary = settings.localizedRotationSummary(formFactor, lang),
            iconRes = R.drawable.ic_section_display
        ) {
            if (isFoldable || isTablet) {
                SectionOverline(if (isFoldable) strings.innerScreenSection else strings.desktopAndRecentsSection)
                Column(
                    modifier = Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    InnerLauncherPolicy.entries.forEach { innerPolicy ->
                        PolicyOption(
                            label = innerPolicy.localizedLabel(lang),
                            description = innerPolicy.localizedDesc(lang),
                            selected = settings.innerLauncherPolicy == innerPolicy,
                            onSelect = { container.saveSetting { setInnerLauncherPolicy(innerPolicy) } }
                        )
                    }
                }
                SectionDivider()
            }

            if (!isTablet) {
                SectionOverline(
                    if (isFoldable) strings.outerEngineFoldableSection else strings.outerEngineStandardSection
                )
                Column(
                    modifier = Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    OuterRotationEngine.entries.forEach { engine ->
                        PolicyOption(
                            label = engine.localizedLabel(lang),
                            description = engine.localizedDesc(lang),
                            selected = settings.outerRotationEngine == engine,
                            onSelect = { container.saveSetting { setOuterRotationEngine(engine) } }
                        )
                    }
                }
                if (settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY &&
                    !permissions.writeSettingsGranted
                ) {
                    Text(
                        text = if (displayGeometry.isLargeScreen) strings.overlayWriteWarnLarge
                        else strings.overlayWriteWarnCompact,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }

                SectionDivider()

                SectionOverline(
                    if (isFoldable) strings.outerLauncherFoldableSection else strings.outerLauncherStandardSection
                )
                Column(
                    modifier = Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    OuterLauncherRecentsPolicy.entries.forEach { policy ->
                        PolicyOption(
                            label = policy.localizedLabel(lang),
                            description = policy.localizedDesc(lang),
                            selected = settings.outerLauncherPolicy == policy,
                            onSelect = { container.saveSetting { setOuterLauncherPolicy(policy) } }
                        )
                    }
                }

                SectionDivider()
            }

            SettingToggleRow(
                title = strings.videoPassThroughTitle,
                subtitle = strings.videoPassThroughSubtitle,
                checked = settings.gravityAlignedPassThroughEnabled,
                onCheckedChange = { enabled ->
                    container.saveSetting { setGravityAlignedPassThroughEnabled(enabled) }
                }
            )
        }

        SettingsGroup(
            title = strings.cameraGroupTitle,
            summary = settings.localizedFallbackSummary(lang),
            iconRes = R.drawable.ic_section_camera
        ) {
            SectionOverline(strings.cameraBusySection)
            Column(
                modifier = Modifier.selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                CameraBusyPolicy.entries.forEach { busyPolicy ->
                    PolicyOption(
                        label = busyPolicy.localizedLabel(lang),
                        description = busyPolicy.localizedDesc(lang),
                        selected = settings.cameraBusyPolicy == busyPolicy,
                        onSelect = { container.saveSetting { setCameraBusyPolicy(busyPolicy) } }
                    )
                }
            }

            SectionDivider()

            SectionOverline(strings.darkFallbackSection)
            Column(
                modifier = Modifier.selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FallbackPolicy.entries.forEach { policy ->
                    PolicyOption(
                        label = policy.localizedLabel(lang),
                        description = policy.localizedDesc(lang),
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
        val powerShort = settings.powerSaveModePolicy.localizedShortLabel(lang)
        SettingsGroup(
            title = strings.powerGroupTitle,
            summary = when {
                permissions.loaded && missingNotifications -> strings.powerSummaryMissingNotif
                permissions.loaded && showMinimalChannelGuide && !isPreTiramisu ->
                    strings.powerSummaryHidePlaceholderTap
                permissions.loaded && showMinimalChannelGuide ->
                    strings.powerSummaryHidePlaceholder(powerShort)
                permissions.hyperOsBackgroundPopupAllowed == false -> strings.powerSummaryHyperOsPopup
                powerState.isPausedByPowerSave -> strings.powerSummaryPaused
                powerState.isDowngradedToEcoByPowerSave -> strings.powerSummaryDowngraded
                settings.statusNotificationEnabled -> strings.powerSummaryStatusNotifOn(powerShort)
                else -> strings.powerSummaryDefault(powerShort)
            },
            iconRes = R.drawable.ic_section_power,
            needsAttention = permissions.loaded &&
                (missingNotifications || (showMinimalChannelGuide && !isPreTiramisu))
        ) {
            SectionOverline(
                if (powerState.isSystemPowerSaveMode) strings.powerSaveSectionActive
                else strings.powerSaveSectionIdle
            )
            Column(
                modifier = Modifier.selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                PowerSaveModePolicy.entries.forEach { policy ->
                    PolicyOption(
                        label = policy.localizedLabel(lang),
                        description = policy.localizedDesc(lang),
                        selected = settings.powerSaveModePolicy == policy,
                        onSelect = { container.saveSetting { setPowerSaveModePolicy(policy) } }
                    )
                }
            }

            SectionDivider()

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingToggleRow(
                    title = strings.statusNotifTitle,
                    subtitle = when {
                        missingNotifications -> strings.statusNotifMissingPerm
                        settings.statusNotificationEnabled -> strings.statusNotifEnabledDesc
                        permissions.minimalNotifChannelHidden -> strings.statusNotifSilentDesc
                        else -> strings.statusNotifDisabledDesc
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
                        shape = RotateyesDesign.InnerCardShape,
                        color = guideContainer
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = strings.hidePlaceholderTitle,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = guideContent
                            )
                            Text(
                                text = if (isPreTiramisu) strings.hidePlaceholderPre13Body
                                else strings.hidePlaceholderPost13Body,
                                style = MaterialTheme.typography.bodySmall,
                                color = guideContent
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                FilledTonalButton(
                                    onClick = onHideMinimalNotification,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text(strings.hidePlaceholderChannelBtn, style = MaterialTheme.typography.labelSmall)
                                }
                                OutlinedButton(
                                    onClick = onOpenAppNotificationSettings,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text(strings.hidePlaceholderAppBtn, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }

            SettingToggleRow(
                title = strings.hideRecentsTitle,
                subtitle = strings.hideRecentsSubtitle,
                checked = settings.excludeFromRecentsEnabled,
                onCheckedChange = { enabled ->
                    container.saveSetting { setExcludeFromRecentsEnabled(enabled) }
                }
            )

            SectionDivider()

            if (settings.statusNotificationEnabled) {
                PermissionRow(
                    title = strings.notifPermTitle,
                    badge = strings.permBadgeRequired,
                    subtitle = strings.notifPermSubtitle,
                    granted = permissions.notificationsGranted,
                    onGrant = onRequestNotifications
                )
            } else if (!showMinimalChannelGuide) {
                PermissionRow(
                    title = if (permissions.minimalNotifChannelHidden) {
                        strings.notifSystemSilentTitle
                    } else {
                        strings.notifSystemTitle
                    },
                    badge = if (permissions.minimalNotifChannelHidden) strings.permBadgeRecommended else null,
                    subtitle = if (permissions.minimalNotifChannelHidden) {
                        strings.notifSystemSilentDesc
                    } else {
                        strings.notifSystemDesc
                    },
                    actionLabel = strings.permGoSettingsBtn,
                    onGrant = onOpenAppNotificationSettings
                )
            }

            PermissionRow(
                title = strings.batteryOptTitle,
                badge = strings.permBadgeOptional,
                subtitle = strings.batteryOptDesc,
                granted = permissions.ignoringBatteryOptimizations,
                onGrant = onRequestBatteryExemption
            )

            PermissionRow(
                title = strings.autoStartTitle,
                subtitle = strings.autoStartDesc,
                actionLabel = strings.permGoSettingsBtn,
                onGrant = onRequestAutoStart
            )

            if (OemBackgroundStartHelper.isXiaomiOrHyperOs()) {
                val popupAllowed = permissions.hyperOsBackgroundPopupAllowed
                if (popupAllowed != null) {
                    PermissionRow(
                        title = strings.hyperOsPopupTitle,
                        badge = strings.permBadgeRecommended,
                        subtitle = strings.hyperOsPopupDescKnown,
                        granted = popupAllowed,
                        onGrant = onRequestBackgroundPopup,
                        actionLabel = strings.permEnableBtn
                    )
                } else {
                    PermissionRow(
                        title = strings.hyperOsPopupTitle,
                        subtitle = strings.hyperOsPopupDescUnknown,
                        actionLabel = strings.permGoSettingsBtn,
                        onGrant = onRequestBackgroundPopup
                    )
                }
            }
        }

        SettingsGroup(
            title = strings.moreGroupTitle,
            summary = if (isTablet) strings.moreGroupSummaryTablet else strings.moreGroupSummaryPhone,
            iconRes = R.drawable.ic_section_tune
        ) {
            SectionOverline(strings.languageSectionTitle)
            LanguageSegmentedSwitch(
                selected = settings.appLanguage,
                onSelect = onSelectLanguage
            )

            SectionDivider()

            val effectiveProfile = powerState.effectiveSettings.sensitivityProfile
            SettingToggleRow(
                title = strings.recheckTitle,
                subtitle = when (effectiveProfile.confirmMode) {
                    ConfirmMode.NONE -> strings.recheckDescNone
                    ConfirmMode.BORDERLINE_ONLY -> strings.recheckDescBorderline
                    ConfirmMode.HIGH_RISK_ONLY -> strings.recheckDescHighRisk
                    ConfirmMode.FULL -> strings.recheckDescFull
                },
                enabled = effectiveProfile.allowConfirmRecheck,
                checked = settings.postSettleRecheckEnabled && effectiveProfile.allowConfirmRecheck,
                onCheckedChange = { container.saveSetting { setPostSettleRecheckEnabled(it) } }
            )

            SectionDivider()

            SectionOverline(strings.darkEnhancementSection)
            Column(
                modifier = Modifier.selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                DarkEnhancementMode.entries.forEach { mode ->
                    PolicyOption(
                        label = mode.localizedLabel(lang),
                        description = mode.localizedDesc(lang),
                        selected = settings.darkEnhancementMode == mode,
                        onSelect = { container.saveSetting { setDarkEnhancementMode(mode) } }
                    )
                }
            }

            SectionDivider()

            SettingToggleRow(
                title = strings.unlockRecheckTitle,
                subtitle = strings.unlockRecheckSubtitle,
                checked = settings.recheckOnUnlock,
                onCheckedChange = { container.saveSetting { setRecheckOnUnlock(it) } }
            )

            if (!(isTablet && displayGeometry.isNaturalLandscape)) {
                SettingToggleRow(
                    title = if (isFoldable) strings.reversePortraitFoldableTitle else strings.reversePortraitStandardTitle,
                    subtitle = if (isFoldable) strings.reversePortraitFoldableSubtitle else strings.reversePortraitStandardSubtitle,
                    checked = settings.allowReversePortrait,
                    onCheckedChange = { container.saveSetting { setAllowReversePortrait(it) } }
                )
            }

            val frontCameras = rememberFrontCameras(container, permissions, displayProfile).orEmpty()
            val hasCameraPreference = settings.preferredInnerCameraId.isNotBlank() ||
                settings.preferredOuterCameraId.isNotBlank()
            if (permissions.loaded && (isFoldable || frontCameras.size >= 2 || hasCameraPreference)) {
                SectionDivider()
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
    val fontScale = LocalConfiguration.current.fontScale
    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        val twoColumnDashboard = maxWidth >= 700.dp && maxWidth.value >= 560f * fontScale
        val spacing = if (twoColumnDashboard) 14.dp else 12.dp
        val maxContentWidth = if (twoColumnDashboard) 1080.dp else 720.dp
        Column(
            modifier = Modifier
                .widthIn(max = maxContentWidth)
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(horizontal = 16.dp, vertical = spacing)
        ) {
            ResponsiveTwoColumnLayout(
                twoColumns = twoColumnDashboard,
                columnSpacing = 14.dp,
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
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun LanguageSegmentedSwitch(
    selected: AppLanguage,
    onSelect: (AppLanguage) -> Unit
) {
    val strings = LocalStrings.current
    val haptic = LocalHapticFeedback.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RotateyesDesign.InnerCardShape,
        color = RotateyesDesign.segmentedTrackColor()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            AppLanguage.entries.forEach { option ->
                val isSelected = option == selected
                val bg by animateColorAsState(
                    targetValue = if (isSelected) RotateyesDesign.segmentedThumbColor() else Color.Transparent,
                    animationSpec = tween(180),
                    label = "lang_pill_bg"
                )
                val fg by animateColorAsState(
                    targetValue = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    animationSpec = tween(180),
                    label = "lang_pill_fg"
                )
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RotateyesDesign.OptionShape)
                        .selectable(isSelected, role = Role.RadioButton) {
                            if (!isSelected) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelect(option)
                            }
                        },
                    shape = RotateyesDesign.OptionShape,
                    color = bg,
                    border = if (isSelected) RotateyesDesign.hairlineBorder(accent = true, alpha = 0.35f) else null
                ) {
                    Box(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = option.endonymLabel(strings),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = fg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionOverline(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 2.dp, bottom = 2.dp)
    )
}

@Composable
private fun SectionDivider() {
    HorizontalDivider(
        thickness = 0.75.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    )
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

@Composable
private fun SettingsGroup(
    title: String,
    summary: String,
    @DrawableRes iconRes: Int,
    needsAttention: Boolean = false,
    content: @Composable () -> Unit
) {
    val strings = LocalStrings.current
    var expanded by rememberSaveable { mutableStateOf(needsAttention) }
    LaunchedEffect(needsAttention) {
        if (needsAttention) expanded = true
    }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(200),
        label = "settings_chevron_rot"
    )

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RotateyesDesign.CardShape,
        color = RotateyesDesign.cardSurfaceColor(),
        border = RotateyesDesign.hairlineBorder(error = needsAttention)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        role = Role.Button,
                        onClickLabel = if (expanded) strings.collapseLabel else strings.expandLabel
                    ) { expanded = !expanded }
                    .semantics {
                        stateDescription = if (expanded) strings.expandedState else strings.collapsedState
                    }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    modifier = Modifier.size(36.dp),
                    shape = RoundedCornerShape(11.dp),
                    color = if (needsAttention) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        RotateyesDesign.recessedSurfaceColor()
                    }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(iconRes),
                            contentDescription = null,
                            tint = if (needsAttention) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (needsAttention) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    painter = painterResource(R.drawable.ic_expand_more),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(20.dp)
                        .rotate(chevronRotation)
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(animationSpec = tween(210)) + fadeIn(animationSpec = tween(160)),
                exit = shrinkVertically(animationSpec = tween(180)) + fadeOut(animationSpec = tween(120))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SectionDivider()
                    content()
                }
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
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
    val haptic = LocalHapticFeedback.current
    val fontScale = LocalDensity.current.fontScale

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RotateyesDesign.CardShape,
        color = RotateyesDesign.cardSurfaceColor(),
        border = RotateyesDesign.hairlineBorder()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = strings.responseTitle,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Surface(
                    shape = RotateyesDesign.PillShape,
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = profile.localizedLabel(lang),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                    )
                }
            }

            // Sculpted recessed 5-tier selector track with elevated tactile thumb
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RotateyesDesign.InnerCardShape,
                color = RotateyesDesign.segmentedTrackColor()
            ) {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectableGroup()
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    maxItemsInEachRow = if (fontScale >= 1.5f) 3 else Int.MAX_VALUE
                ) {
                    SensitivityProfile.entries.forEach { tier ->
                        val selected = tier == profile
                        val segBg by animateColorAsState(
                            targetValue = if (selected) RotateyesDesign.segmentedThumbColor() else Color.Transparent,
                            animationSpec = tween(180),
                            label = "tier_bg"
                        )
                        val segTitleFg by animateColorAsState(
                            targetValue = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            animationSpec = tween(180),
                            label = "tier_fg"
                        )
                        val segNumFg by animateColorAsState(
                            targetValue = if (selected) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                            },
                            animationSpec = tween(180),
                            label = "tier_num_fg"
                        )
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .widthIn(min = 48.dp)
                                .clip(RotateyesDesign.OptionShape)
                                .selectable(selected, role = Role.RadioButton) {
                                    if (!selected) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSelectProfile(tier)
                                    }
                                },
                            shape = RotateyesDesign.OptionShape,
                            color = segBg,
                            border = if (selected) RotateyesDesign.hairlineBorder(accent = true, alpha = 0.42f) else null
                        ) {
                            Column(
                                modifier = Modifier
                                    .heightIn(min = 50.dp)
                                    .padding(horizontal = 3.dp, vertical = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    text = "${tier.level}",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 10.sp,
                                        fontFeatureSettings = "tnum"
                                    ),
                                    fontWeight = FontWeight.SemiBold,
                                    color = segNumFg,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                Text(
                                    text = tier.localizedShortLabel(lang),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    color = segTitleFg,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            Text(
                text = profile.localizedDesc(lang),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (isDowngradedToEcoByPowerSave) {
                Surface(
                    shape = RotateyesDesign.OptionShape,
                    color = MaterialTheme.colorScheme.tertiaryContainer
                ) {
                    Text(
                        text = strings.responsePowerSaveBanner(profile.localizedLabel(lang)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            SectionDivider()

            SettingToggleRow(
                title = strings.nudgeTitle,
                subtitle = strings.nudgeSubtitle,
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
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionOverline(
            if (isFoldable) strings.cameraSelectFoldableTitle else strings.cameraSelectStandardTitle
        )
        val summary = if (frontCameras.isEmpty()) {
            strings.cameraSelectNoneFound
        } else {
            val ids = frontCameras.joinToString(" · ") { "#${it.id}(${it.sensorOrientationDeg}°)" }
            if (isFoldable) {
                strings.cameraSelectSummaryFoldable(currentProfile.localizedLabel(lang), ids)
            } else {
                strings.cameraSelectSummaryStandard(ids)
            }
        }
        Text(
            text = summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if ((isFoldable || currentProfile == DisplayFoldProfile.INNER_UNFOLDED) &&
            (frontCameras.size >= 2 || settings.preferredInnerCameraId.isNotBlank())
        ) {
            if (isFoldable) {
                Text(strings.cameraSelectInnerLabel, style = MaterialTheme.typography.labelMedium)
            }
            CameraChoiceRow(
                cameras = frontCameras,
                selectedId = settings.preferredInnerCameraId,
                onSelect = onSelectInner
            )
        }
        if ((isFoldable || currentProfile == DisplayFoldProfile.OUTER_OR_SLAB) &&
            (frontCameras.size >= 2 || settings.preferredOuterCameraId.isNotBlank())
        ) {
            if (isFoldable) {
                Text(strings.cameraSelectOuterLabel, style = MaterialTheme.typography.labelMedium)
            }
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
    val strings = LocalStrings.current
    if (selectedId.isNotBlank() && cameras.none { it.id == selectedId }) {
        Text(
            text = strings.cameraSelectMissingPin(selectedId),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        val options = listOf("" to strings.cameraAutoOption) +
            cameras.map { it.id to strings.cameraLensOption(it.id) }
        options.forEach { (id, label) ->
            val isSelected = selectedId == id
            val semMod = Modifier.semantics { selected = isSelected }
            if (isSelected) {
                FilledTonalButton(
                    onClick = { onSelect(id) },
                    modifier = semMod,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(label, style = MaterialTheme.typography.labelMedium)
                }
            } else {
                OutlinedButton(
                    onClick = { onSelect(id) },
                    modifier = semMod,
                    border = RotateyesDesign.hairlineBorder(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(label, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun PermissionsCard(
    settings: AppSettings,
    permissions: PermissionSnapshot,
    gaps: List<String>,
    hasActiveAppRules: Boolean,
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
    val strings = LocalStrings.current
    SettingsGroup(
        title = strings.permSectionTitle,
        summary = when {
            !permissions.loaded -> strings.permChecking
            gaps.isNotEmpty() -> "${strings.permPendingPrefix} · ${gaps.joinToString(strings.permJoinSeparator)}"
            !accessibilityLive -> strings.permReadyNoA11y
            else -> strings.permAllReady
        },
        iconRes = R.drawable.ic_section_permissions,
        needsAttention = permissions.loaded && gaps.isNotEmpty()
    ) {
        PermissionRow(
            title = strings.permCameraTitle,
            badge = strings.permBadgeRequired,
            subtitle = strings.permCameraDesc,
            granted = permissions.cameraGranted,
            onGrant = onRequestCamera
        )

        val usesOverlay = settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY
        PermissionRow(
            title = strings.permWriteSettingsTitle,
            badge = if (!usesOverlay || isLargeScreen) strings.permBadgeRequired else strings.permBadgeRecommended,
            subtitle = strings.permWriteSettingsDesc,
            granted = permissions.writeSettingsGranted,
            onGrant = onRequestWriteSettings
        )

        if (!isTablet || hasActiveAppRules) {
            PermissionRow(
                title = strings.permOverlayTitle,
                badge = when {
                    usesOverlay && !isTablet -> if (isFoldable) strings.permBadgeOuterRequired else strings.permBadgeRequired
                    hasActiveAppRules -> strings.permBadgeRulesRequired
                    else -> strings.permBadgeOptional
                },
                subtitle = strings.permOverlayDesc,
                granted = permissions.overlayGranted,
                onGrant = onRequestOverlay
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PermissionRow(
                title = strings.permA11yTitle,
                badge = strings.permBadgeRulesRequired,
                subtitle = if (permissions.accessibilityGuardEnabled) {
                    strings.permA11yDisconnectedDesc
                } else {
                    strings.permA11yDesc
                },
                granted = accessibilityLive,
                onGrant = onRequestAccessibilityGuard,
                actionLabel = if (permissions.accessibilityGuardEnabled) {
                    strings.permReconnectBtn
                } else {
                    strings.permEnableBtn
                }
            )
            if (!accessibilityLive) {
                Surface(
                    shape = RotateyesDesign.OptionShape,
                    color = RotateyesDesign.recessedSurfaceColor()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = strings.permRestrictedSettingsHint,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f).padding(end = 8.dp)
                        )
                        OutlinedButton(
                            onClick = onOpenAppDetails,
                            border = RotateyesDesign.hairlineBorder(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(strings.permAppDetailsBtn, style = MaterialTheme.typography.labelSmall)
                        }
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
    badge: String? = null,
    granted: Boolean? = null,
    onGrant: () -> Unit,
    actionLabel: String? = null
) {
    val strings = LocalStrings.current
    val resolvedAction = actionLabel ?: strings.permGrantBtn
    val description: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = when (granted) {
                    true -> Icons.Default.CheckCircle
                    false -> Icons.Default.Warning
                    null -> Icons.Default.Settings
                },
                contentDescription = if (granted == true) strings.permGrantedA11y else null,
                tint = when (granted) {
                    true -> RotateyesDesign.activeIndicatorColor()
                    false -> MaterialTheme.colorScheme.error
                    null -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f, fill = false),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (badge != null) {
                        val isRequired = badge == strings.permBadgeRequired ||
                            badge == strings.permBadgeOuterRequired ||
                            badge == strings.permBadgeRulesRequired
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = when {
                                granted == true -> RotateyesDesign.recessedSurfaceColor()
                                isRequired -> MaterialTheme.colorScheme.primaryContainer
                                else -> RotateyesDesign.recessedSurfaceColor()
                            }
                        ) {
                            Text(
                                text = badge,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = when {
                                    granted == true -> MaterialTheme.colorScheme.onSurfaceVariant
                                    isRequired -> MaterialTheme.colorScheme.onPrimaryContainer
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                if (granted != true) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
    if (granted == true) {
        description(Modifier.fillMaxWidth().padding(vertical = 2.dp))
        return
    }
    AdaptiveTrailingRow(
        stackBelowWidth = (136 + 96 * LocalConfiguration.current.fontScale).dp,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        leading = { description(Modifier.fillMaxWidth()) },
        trailing = {
            OutlinedButton(
                onClick = onGrant,
                border = RotateyesDesign.hairlineBorder(),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
            ) {
                Text(resolvedAction, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
            }
        }
    )
}

@Composable
private fun AdaptiveTrailingRow(
    stackBelowWidth: Dp,
    horizontalGap: Dp = 10.dp,
    verticalGap: Dp = 6.dp,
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
    val bg by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.58f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(160),
        label = "policy_opt_bg"
    )
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RotateyesDesign.OptionShape)
            .selectable(selected, role = Role.RadioButton, onClick = onSelect),
        shape = RotateyesDesign.OptionShape,
        color = bg,
        border = if (selected) RotateyesDesign.hairlineBorder(accent = true, alpha = 0.30f) else null
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(
                        if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (selected) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(13.dp)
                    )
                } else {
                    Surface(
                        modifier = Modifier.size(18.dp),
                        shape = CircleShape,
                        color = Color.Transparent,
                        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outline)
                    ) {}
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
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
        modifier = Modifier
            .fillMaxWidth()
            .clip(RotateyesDesign.OptionShape)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange
            )
            .heightIn(min = 50.dp)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}
