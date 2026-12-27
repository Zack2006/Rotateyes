// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.app.AppContainer
import dev.rotateyes.core.display.AdaptiveContentPolicy
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.AppScreenRules
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.rotation.RuleStatus
import dev.rotateyes.service.LauncherGuardAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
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
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
    val appContext = LocalContext.current.applicationContext
    val keyboardController = LocalSoftwareKeyboardController.current
    val settings by container.settings.collectAsStateWithLifecycle()
    val accessibilityLive by LauncherGuardAccessibilityService.isRunning.collectAsStateWithLifecycle()
    val catalog by container.catalog.collectAsStateWithLifecycle()
    val installedApps = catalog.apps
    val loadingApps by container.launchableAppsLoading.collectAsStateWithLifecycle()
    val loadFailed by container.launchableAppsFailed.collectAsStateWithLifecycle()

    val geometry = remember(LocalConfiguration.current) { container.currentDisplayGeometry() }
    val hasRotationPerm = permissions.writeSettingsGranted || permissions.overlayGranted
    val formFactor = remember(geometry) { container.currentDeviceFormFactor(geometry) }
    val isFoldable = formFactor == DeviceFormFactor.FOLDABLE
    val iconPx = with(LocalDensity.current) { 40.dp.roundToPx().coerceIn(72, 160) }

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var onlyConfigured by rememberSaveable { mutableStateOf(false) }
    var editingPackage by rememberSaveable { mutableStateOf<String?>(null) }
    var editingLabel by rememberSaveable { mutableStateOf("") }
    var editingLaunchable by rememberSaveable { mutableStateOf(true) }
    var savingRule by remember { mutableStateOf(false) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val iconCache = catalog.icons
    val gridState = rememberLazyGridState()

    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        container.ensureLaunchableAppsLoaded()
    }

    LaunchedEffect(gridState.isScrollInProgress) {
        if (gridState.isScrollInProgress) {
            keyboardController?.hide()
        }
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
    val summaries = remember(rules, geometry.foldProfile, isFoldable, lang) {
        rules.mapValues { (_, entry) -> entry.localizedSummary(isFoldable, geometry.foldProfile, lang) }
    }
    val index = remember(installedApps, summaries, strings.rulesUnlaunchableLabel) {
        RuleAppIndex(installedApps, summaries.keys, summaries, strings.rulesUnlaunchableLabel)
    }
    val filteredApps = remember(index, searchQuery, onlyConfigured) {
        index.filter(searchQuery, onlyConfigured)
    }
    // Only surface raw package names for ambiguous duplicate app names, unlaunchable entries, or package queries.
    val duplicateLabels = remember(installedApps) {
        val counts = HashMap<String, Int>(installedApps.size)
        for (app in installedApps) {
            counts[app.normalizedLabel] = (counts[app.normalizedLabel] ?: 0) + 1
        }
        counts.filterValues { it > 1 }.keys
    }
    val trimmedQuery = searchQuery.trim().lowercase()

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        val fontScale = LocalDensity.current.fontScale
        val columns = AdaptiveContentPolicy.ruleColumns(maxWidth.value, fontScale)
        val wideToolbar = AdaptiveContentPolicy.useWideRuleToolbar(maxWidth.value, fontScale)
        val maxContentWidth = if (columns >= 3) 1140.dp else 960.dp

        val searchField: @Composable (Modifier) -> Unit = { fieldModifier ->
            Surface(
                modifier = fieldModifier,
                shape = RotateyesDesign.PillShape,
                color = RotateyesDesign.cardSurfaceColor(),
                border = RotateyesDesign.hairlineBorder()
            ) {
                TextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        disabledContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        disabledIndicatorColor = Color.Transparent
                    ),
                    placeholder = {
                        Text(
                            text = strings.rulesSearchPlaceholder,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = strings.rulesClearSearchA11y
                                )
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboardController?.hide() })
                )
            }
        }

        val chipColors = FilterChipDefaults.filterChipColors(
            containerColor = RotateyesDesign.cardSurfaceColor(),
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
        )
        val filterChips: @Composable () -> Unit = {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = !onlyConfigured,
                    onClick = { onlyConfigured = false },
                    colors = chipColors,
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = !onlyConfigured,
                        borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
                        selectedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
                    ),
                    label = {
                        Text(
                            text = strings.rulesFilterAll(index.size),
                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                )
                FilterChip(
                    selected = onlyConfigured,
                    onClick = { onlyConfigured = true },
                    colors = chipColors,
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = onlyConfigured,
                        borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
                        selectedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
                    ),
                    label = {
                        Text(
                            text = strings.rulesFilterConfigured(configuredCount),
                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                )
                if (configuredCount > 0) {
                    TextButton(
                        onClick = { confirmClear = true },
                        enabled = container.hasLoadedSettings
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = strings.rulesClearAllBtn,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }

        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(columns),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .widthIn(max = maxContentWidth)
                .fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (showPermissions) {
                item(key = "header_permissions", span = { GridItemSpan(maxLineSpan) }) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        RecentRuleBanner(
                            container = container,
                            installedApps = installedApps,
                            onOpenDiagnostics = onOpenDiagnostics,
                            bottomSpacing = 10.dp
                        )
                        Surface(
                            shape = RotateyesDesign.CardShape,
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                            border = RotateyesDesign.hairlineBorder(error = true)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = when {
                                        !accessibilityLive && permissions.accessibilityGuardEnabled ->
                                            strings.rulesPermA11yDisconnected
                                        !accessibilityLive -> strings.rulesPermA11yOff
                                        !hasRotationPerm -> strings.rulesPermNoRotation
                                        needsOverlayForRules -> strings.rulesPermNeedsOverlay
                                        needsGravityPermission -> strings.rulesPermNeedsGravity
                                        else -> strings.rulesPermNeedsCamera
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (!accessibilityLive) {
                                        FilledTonalButton(onClick = onRequestAccessibilityGuard) {
                                            Text(
                                                if (permissions.accessibilityGuardEnabled) strings.permReconnectBtn
                                                else strings.rulesBtnEnableA11y
                                            )
                                        }
                                        if (!permissions.accessibilityGuardEnabled) {
                                            OutlinedButton(onClick = onOpenAppDetails) {
                                                Text(strings.rulesBtnRestrictedSettings)
                                            }
                                        }
                                    } else {
                                        if (needsOverlayForRules || (!hasRotationPerm && !needsGravityPermission)) {
                                            FilledTonalButton(onClick = onRequestOverlay) {
                                                Text(strings.rulesBtnGrantOverlay)
                                            }
                                        }
                                        if (!hasRotationPerm || needsGravityPermission) {
                                            FilledTonalButton(onClick = onRequestWriteSettings) {
                                                Text(strings.rulesBtnWriteSettings)
                                            }
                                        }
                                    }
                                    if (needsCameraPermission) {
                                        FilledTonalButton(onClick = onRequestCamera) {
                                            Text(strings.rulesBtnGrantCamera)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "header_toolbar", span = { GridItemSpan(maxLineSpan) }) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (!showPermissions) {
                        RecentRuleBanner(
                            container = container,
                            installedApps = installedApps,
                            onOpenDiagnostics = onOpenDiagnostics,
                            bottomSpacing = 10.dp
                        )
                    }
                    ResponsiveToolbarLayout(
                        sideBySide = wideToolbar,
                        horizontalGap = 12.dp,
                        verticalGap = 10.dp,
                        modifier = Modifier.fillMaxWidth(),
                        search = { searchField(Modifier.fillMaxWidth()) },
                        chips = { filterChips() }
                    )
                }
            }

            if (loadFailed && !loadingApps) {
                item(key = "state_failure", span = { GridItemSpan(maxLineSpan) }) {
                    OutlinedButton(
                        onClick = { container.reloadLaunchableApps() },
                        border = RotateyesDesign.hairlineBorder(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(strings.rulesLoadFailedRetry)
                    }
                }
            }
            if (loadingApps && installedApps.isEmpty()) {
                item(key = "state_loading", span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 56.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.5.dp)
                    }
                }
            } else if (filteredApps.isEmpty()) {
                item(key = "state_empty", span = { GridItemSpan(maxLineSpan) }) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        shape = RotateyesDesign.CardShape,
                        color = RotateyesDesign.cardSurfaceColor(),
                        border = RotateyesDesign.hairlineBorder()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = if (onlyConfigured && configuredCount == 0) {
                                    strings.rulesEmptyNoneConfigured
                                } else {
                                    strings.rulesEmptyNoMatches
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (searchQuery.isNotBlank()) {
                                    FilledTonalButton(onClick = { searchQuery = "" }) {
                                        Text(strings.rulesEmptyClearSearchBtn)
                                    }
                                }
                                if (onlyConfigured) {
                                    OutlinedButton(
                                        onClick = { onlyConfigured = false },
                                        border = RotateyesDesign.hairlineBorder()
                                    ) {
                                        Text(strings.rulesEmptyShowAllBtn)
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                items(
                    items = filteredApps,
                    key = { it.packageName },
                    contentType = { "app_rule_row" }
                ) { app ->
                    val showPackageName = !app.launchable ||
                        app.normalizedLabel in duplicateLabels ||
                        (trimmedQuery.isNotEmpty() && !app.normalizedLabel.contains(trimmedQuery))
                    AppRuleRow(
                        app = app,
                        iconCache = iconCache,
                        iconPx = iconPx,
                        summary = summaries[app.packageName],
                        showPackageName = showPackageName,
                        onClick = {
                            if (!container.hasLoadedSettings) {
                                Toast.makeText(appContext, strings.rulesNotLoadedToast, Toast.LENGTH_SHORT).show()
                                return@AppRuleRow
                            }
                            keyboardController?.hide()
                            editingPackage = app.packageName
                            editingLabel = app.label
                            editingLaunchable = app.launchable
                            savingRule = false
                        }
                    )
                }
                item(key = "footer_spacer", span = { GridItemSpan(maxLineSpan) }) {
                    Spacer(modifier = Modifier.height(14.dp))
                }
            }
        }
    }

    if (confirmClear && configuredCount > 0) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            shape = RotateyesDesign.DialogShape,
            containerColor = RotateyesDesign.cardSurfaceColor(),
            title = { Text(strings.rulesClearDialogTitle, style = MaterialTheme.typography.titleLarge) },
            text = { Text(strings.rulesClearDialogBody(configuredCount), style = MaterialTheme.typography.bodyMedium) },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(strings.rulesCancelBtn) } },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    container.clearAllPerAppRulesAndApply {
                        Toast.makeText(appContext, strings.rulesClearedToast, Toast.LENGTH_SHORT).show()
                    }
                }) {
                    Text(strings.rulesClearDialogConfirm, color = MaterialTheme.colorScheme.error)
                }
            }
        )
    }

    editingPackage?.let { packageName ->
        val targetApp = RuleApp(packageName, editingLabel, launchable = editingLaunchable)
        val initialRules = rules[packageName] ?: AppScreenRules()
        AppRulePickerDialog(
            app = targetApp,
            initialRules = initialRules,
            isFoldable = isFoldable,
            geometry = geometry,
            saving = savingRule,
            suggestOverlay = !permissions.overlayGranted,
            writeSettingsGranted = permissions.writeSettingsGranted,
            cameraGranted = permissions.cameraGranted,
            onRequestCamera = onRequestCamera,
            onRequestWriteSettings = onRequestWriteSettings,
            onRequestOverlay = onRequestOverlay,
            onSaveRule = { selected ->
                if (savingRule) return@AppRulePickerDialog
                savingRule = true
                // Atomic per-screen patch so editing one screen never clobbers a concurrent change on the other.
                val outerPatch = selected.outer.takeIf { it != initialRules.outer }
                val innerPatch = selected.inner.takeIf { it != initialRules.inner }
                if (outerPatch == null && innerPatch == null) {
                    savingRule = false
                    editingPackage = null
                    return@AppRulePickerDialog
                }
                container.patchPerAppRuleAndApply(
                    packageName = packageName,
                    outer = outerPatch,
                    inner = innerPatch,
                    onCommitted = {
                        savingRule = false
                        editingPackage = null
                        val message = if (selected.configured) {
                            strings.rulesSavedToast(
                                targetApp.label,
                                selected.localizedSummary(isFoldable, geometry.foldProfile, lang)
                            )
                        } else {
                            strings.rulesDeletedToast(targetApp.label)
                        }
                        Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
                    },
                    onFailure = {
                        savingRule = false
                    }
                )
            },
            onDismiss = {
                if (!savingRule) editingPackage = null
            }
        )
    }
}

/** Isolates live [AppContainer.ruleTrace] emissions so background window events never recompose the grid. */
@Composable
private fun RecentRuleBanner(
    container: AppContainer,
    installedApps: List<RuleApp>,
    onOpenDiagnostics: () -> Unit,
    bottomSpacing: androidx.compose.ui.unit.Dp = 0.dp
) {
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
    val ruleTrace by container.ruleTrace.collectAsStateWithLifecycle()
    val latest = remember(ruleTrace.packageName, ruleTrace.status, installedApps, lang) {
        RecentRuleResult.fromLocalized(ruleTrace, installedApps, lang)
    } ?: return

    val isIssue = latest.showDiagnostics
    val actionMod = if (isIssue) {
        Modifier
            .clip(RotateyesDesign.InnerCardShape)
            .clickable(role = Role.Button, onClick = onOpenDiagnostics)
    } else {
        Modifier
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Surface(
            modifier = Modifier.fillMaxWidth().then(actionMod),
            shape = RotateyesDesign.InnerCardShape,
            color = if (isIssue) {
                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
            } else {
                RotateyesDesign.cardSurfaceColor()
            },
            border = RotateyesDesign.hairlineBorder(error = isIssue)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (isIssue || latest.status == RuleStatus.MATCHED) {
                    Icon(
                        imageVector = if (isIssue) Icons.Default.Warning else Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = if (isIssue) MaterialTheme.colorScheme.error else RotateyesDesign.activeIndicatorColor(),
                        modifier = Modifier.size(18.dp)
                    )
                }
                Text(
                    text = latest.app,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (isIssue) "${latest.outcome}${strings.rulesRecentGoDiagSuffix}" else latest.outcome,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isIssue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (bottomSpacing > 0.dp) {
            Spacer(modifier = Modifier.height(bottomSpacing))
        }
    }
}

@Composable
private fun AppRuleRow(
    app: RuleApp,
    iconCache: LruCache<String, ImageBitmap>,
    iconPx: Int,
    summary: String?,
    showPackageName: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val appContext = LocalContext.current.applicationContext
    val iconKey = remember(app.packageName, iconPx) { "${app.packageName}:$iconPx" }
    var icon by remember(iconKey, iconCache, app.launchable) {
        mutableStateOf(if (app.launchable) iconCache.get(iconKey) else null)
    }
    LaunchedEffect(iconKey, iconCache, app.launchable) {
        if (!app.launchable || icon != null) return@LaunchedEffect
        val loaded = withContext(IconDecodeDispatcher) {
            iconCache.get(iconKey)?.let { return@withContext it }
            val drawable = runCatching {
                appContext.packageManager.getApplicationIcon(app.packageName)
            }.getOrNull() ?: return@withContext null
            ensureActive()
            runCatching { drawableToSmallBitmap(drawable, iconPx).asImageBitmap() }.getOrNull()
        }
        if (loaded != null) {
            iconCache.put(iconKey, loaded)
            icon = loaded
        }
    }
    val isCustom = summary != null
    Surface(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp),
        shape = RotateyesDesign.AppRowShape,
        color = RotateyesDesign.cardSurfaceColor(),
        border = RotateyesDesign.hairlineBorder(accent = isCustom)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val bitmap = icon
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = null,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(11.dp))
                )
            } else if (!app.launchable) {
                Surface(
                    modifier = Modifier.size(40.dp),
                    shape = RoundedCornerShape(11.dp),
                    color = RotateyesDesign.recessedSurfaceColor()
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
                    modifier = Modifier.size(40.dp),
                    shape = RoundedCornerShape(11.dp),
                    color = RotateyesDesign.recessedSurfaceColor()
                ) {}
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = app.label,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (showPackageName) {
                    Text(
                        text = app.packageName,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (summary != null) {
                    Surface(
                        shape = RoundedCornerShape(7.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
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

@Composable
private fun AppRulePickerDialog(
    app: RuleApp,
    initialRules: AppScreenRules,
    isFoldable: Boolean,
    geometry: DisplayGeometry,
    saving: Boolean,
    suggestOverlay: Boolean,
    writeSettingsGranted: Boolean,
    cameraGranted: Boolean,
    onRequestCamera: () -> Unit,
    onRequestWriteSettings: () -> Unit,
    onRequestOverlay: () -> Unit,
    onSaveRule: (AppScreenRules) -> Unit,
    onDismiss: () -> Unit
) {
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
    var draft by rememberSaveable(app.packageName, initialRules, stateSaver = screenDraftSaver) {
        mutableStateOf(ScreenRuleDraft.fromStored(initialRules, geometry.foldProfile))
    }
    val selection = draft.selected
    val confirmed = draft.confirmed(initialRules, isFoldable)
    val deleting = confirmed != null && !confirmed.configured
    val removedScreen = when {
        confirmed == null || deleting || !isFoldable -> null
        initialRules.outer != AppRotationRule.DEFAULT && confirmed.outer == AppRotationRule.DEFAULT -> strings.rulesOuterShort
        initialRules.inner != AppRotationRule.DEFAULT && confirmed.inner == AppRotationRule.DEFAULT -> strings.rulesInnerShort
        else -> null
    }
    val outerHasRule = draft.outer.rule != null && draft.outer.rule != AppRotationRule.DEFAULT
    val innerHasRule = draft.inner.rule != null && draft.inner.rule != AppRotationRule.DEFAULT

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RotateyesDesign.DialogShape,
        containerColor = RotateyesDesign.cardSurfaceColor(),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = app.label,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = app.packageName,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (isFoldable) {
                    FoldScreenTabs(
                        current = draft.editing,
                        outerConfigured = outerHasRule,
                        innerConfigured = innerHasRule,
                        onChange = { draft = draft.copy(editing = it) }
                    )
                }
                RuleModeSegments(
                    options = RuleMode.entries,
                    current = selection.mode,
                    label = { it.localizedLabel(lang) },
                    onChange = { draft = draft.update(selection.copy(mode = it)) }
                )

                when (selection.mode) {
                    RuleMode.DYNAMIC -> Column(
                        modifier = Modifier.selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        RuleSelection.dynamicChoices.forEach { rule ->
                            RuleRadioOption(
                                label = rule.localizedShortLabel(lang),
                                selected = selection.dynamic == rule
                            ) {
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
                        strings.rulesDeleteAllConfirmHint
                    } else {
                        strings.rulesDeleteSingleConfirmHint
                    }
                } else {
                    selection.localizedPreview(if (isFoldable) draft.editing else null, lang)
                }
                if (message.isNotBlank()) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (isFoldable && draft.other.rule == null) {
                    Text(
                        text = if (draft.editingInner) strings.rulesCompleteOuterHint else strings.rulesCompleteInnerHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (removedScreen != null) {
                    Text(
                        text = strings.rulesScreenRemoveHint(removedScreen),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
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
                    FilledTonalButton(onClick = onRequestCamera) { Text(strings.rulesBtnGrantCamera) }
                }
                if (needsRuleOverlay) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = strings.rulesOverlayRequiredDialogHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        FilledTonalButton(onClick = onRequestOverlay) {
                            Text(strings.rulesBtnGrantOverlay)
                        }
                    }
                } else if (needsInnerGravityPerm) {
                    FilledTonalButton(onClick = onRequestWriteSettings) {
                        Text(strings.rulesWriteSettingsRecommendedBtn)
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) {
                Text(strings.rulesCancelBtn)
            }
        },
        confirmButton = {
            if (confirmed != null && deleting) {
                TextButton(
                    onClick = { onSaveRule(confirmed) },
                    enabled = !saving
                ) {
                    Text(
                        text = if (saving) strings.rulesSavingBtn else strings.rulesDeleteRuleBtn,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            } else {
                Button(
                    onClick = { confirmed?.let(onSaveRule) },
                    enabled = confirmed != null && !saving
                ) {
                    Text(if (saving) strings.rulesSavingBtn else strings.rulesSaveBtn)
                }
            }
        }
    )
}

@Composable
private fun FoldScreenTabs(
    current: DisplayFoldProfile,
    outerConfigured: Boolean,
    innerConfigured: Boolean,
    onChange: (DisplayFoldProfile) -> Unit
) {
    val strings = LocalStrings.current
    val tabs = listOf(
        Triple(DisplayFoldProfile.OUTER_OR_SLAB, strings.rulesOuterTab, outerConfigured),
        Triple(DisplayFoldProfile.INNER_UNFOLDED, strings.rulesInnerTab, innerConfigured)
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectableGroup()
    ) {
        tabs.forEach { (profile, title, configured) ->
            val selected = profile == current
            Box(
                modifier = Modifier
                    .weight(1f)
                    .selectable(selected, role = Role.Tab) { onChange(profile) }
                    .heightIn(min = 48.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (configured) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary)
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(if (selected) 2.5.dp else 1.dp)
                        .background(
                            if (selected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                        )
                )
            }
        }
    }
}

@Composable
private fun <T> RuleModeSegments(
    options: List<T>,
    current: T?,
    label: (T) -> String,
    onChange: (T) -> Unit
) {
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
            options.forEach { option ->
                val selected = option == current
                val bg by animateColorAsState(
                    targetValue = if (selected) RotateyesDesign.segmentedThumbColor() else Color.Transparent,
                    animationSpec = tween(160),
                    label = "rule_seg_bg"
                )
                val fg by animateColorAsState(
                    targetValue = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    animationSpec = tween(160),
                    label = "rule_seg_fg"
                )
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RotateyesDesign.OptionShape)
                        .selectable(selected, role = Role.RadioButton) { onChange(option) },
                    shape = RotateyesDesign.OptionShape,
                    color = bg,
                    border = if (selected) RotateyesDesign.hairlineBorder(accent = true, alpha = 0.35f) else null
                ) {
                    Box(
                        modifier = Modifier.heightIn(min = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label(option),
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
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
private fun FixedDirectionChoices(rule: AppRotationRule?, onSelect: (AppRotationRule) -> Unit) {
    val strings = LocalStrings.current
    val fixedChoices = remember(strings) {
        listOf(
            AppRotationRule.FORCE_PORTRAIT to strings.rulesFixedPortrait,
            AppRotationRule.FORCE_REVERSE_PORTRAIT to strings.rulesFixedReversePortrait,
            AppRotationRule.FORCE_LANDSCAPE_LEFT to strings.rulesFixedLandscapeLeft,
            AppRotationRule.FORCE_LANDSCAPE_RIGHT to strings.rulesFixedLandscapeRight
        )
    }
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val minCardWidth = maxOf(60.dp, (46 * LocalConfiguration.current.fontScale).dp)
        val columns = if (maxWidth >= minCardWidth * 4 + 18.dp) 4 else 2
        Column(
            modifier = Modifier.selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            fixedChoices.chunked(columns).forEach { choices ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
    val bg by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.58f) else Color.Transparent,
        animationSpec = tween(160),
        label = "rule_radio_bg"
    )
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RotateyesDesign.OptionShape)
            .selectable(selected, role = Role.RadioButton, onClick = onClick),
        shape = RotateyesDesign.OptionShape,
        color = bg
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent),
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
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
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
    val containerColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primaryContainer else RotateyesDesign.recessedSurfaceColor(),
        animationSpec = tween(160),
        label = "fixed_dir_bg"
    )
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
            .clip(RotateyesDesign.OptionShape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        shape = RotateyesDesign.OptionShape,
        color = containerColor,
        border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 10.dp),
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
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Clean vector schematic of a modern punch-hole slab smartphone rotated to one of the 4
 * Android [ScreenOrientation] states.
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

        val inset = 2.5.dp.toPx()
        drawRoundRect(
            color = screenFillColor,
            topLeft = Offset(left + inset, top + inset),
            size = Size(bodyW - inset * 2f, bodyH - inset * 2f),
            cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
        )

        drawRoundRect(
            color = frameColor,
            topLeft = Offset(left, top),
            size = Size(bodyW, bodyH),
            cornerRadius = corner,
            style = Stroke(width = 1.8.dp.toPx())
        )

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

@Composable
private fun ResponsiveToolbarLayout(
    sideBySide: Boolean,
    horizontalGap: Dp,
    verticalGap: Dp,
    modifier: Modifier = Modifier,
    search: @Composable () -> Unit,
    chips: @Composable () -> Unit
) {
    Layout(
        content = {
            Box { search() }
            Box { chips() }
        },
        modifier = modifier
    ) { measurables, constraints ->
        val maxW = constraints.maxWidth
        val hGap = horizontalGap.roundToPx()
        val vGap = verticalGap.roundToPx()
        if (sideBySide && maxW != Constraints.Infinity) {
            val chipsPlaceable = measurables[1].measure(
                Constraints(minWidth = 0, maxWidth = maxW, minHeight = 0, maxHeight = constraints.maxHeight)
            )
            val searchW = (maxW - chipsPlaceable.width - hGap).coerceAtLeast(0)
            val searchPlaceable = measurables[0].measure(
                Constraints(minWidth = searchW, maxWidth = searchW, minHeight = 0, maxHeight = constraints.maxHeight)
            )
            val h = maxOf(searchPlaceable.height, chipsPlaceable.height)
                .coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(maxW, h) {
                searchPlaceable.placeRelative(0, (h - searchPlaceable.height) / 2)
                chipsPlaceable.placeRelative(searchW + hGap, (h - chipsPlaceable.height) / 2)
            }
        } else {
            val searchPlaceable = measurables[0].measure(
                Constraints(minWidth = constraints.minWidth, maxWidth = maxW, minHeight = 0, maxHeight = constraints.maxHeight)
            )
            val chipsPlaceable = measurables[1].measure(
                Constraints(minWidth = 0, maxWidth = maxW, minHeight = 0, maxHeight = constraints.maxHeight)
            )
            val w = maxOf(searchPlaceable.width, chipsPlaceable.width).coerceIn(constraints.minWidth, maxW)
            val h = (searchPlaceable.height + vGap + chipsPlaceable.height)
                .coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(w, h) {
                searchPlaceable.placeRelative(0, 0)
                chipsPlaceable.placeRelative(0, searchPlaceable.height + vGap)
            }
        }
    }
}

private fun drawableToSmallBitmap(drawable: Drawable, sizePx: Int): Bitmap {
    if (drawable is BitmapDrawable) {
        val source = drawable.bitmap
        if (source != null && !source.isRecycled && source.width > 0 && source.height > 0 &&
            source.width <= sizePx && source.height <= sizePx &&
            source.allocationByteCount <= source.width * source.height * 4
        ) {
            return source
        }
    }
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    drawable.setBounds(0, 0, sizePx, sizePx)
    drawable.draw(canvas)
    return bmp
}
