// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.BuildConfig
import dev.rotateyes.app.AppContainer
import dev.rotateyes.camera.formatHalRotateAndCropLabel
import dev.rotateyes.core.model.AnatomyLandmarks
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.OrientationScoreCard
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.rotation.SystemRotationSnapshot
import dev.rotateyes.service.LauncherGuardAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.util.Locale

@Composable
fun DebugDiagnosticScreen(
    modifier: Modifier,
    container: AppContainer,
    permissions: PermissionSnapshot,
    preventDebugScreenshots: Boolean = false,
    onTogglePreventDebugScreenshots: (Boolean) -> Unit = {},
    onRefreshPermissions: () -> Unit,
    onRequestCamera: () -> Unit
) {
    val state by container.stateMachine.state.collectAsStateWithLifecycle()
    val settings by container.settings.collectAsStateWithLifecycle()
    val powerState by container.effectivePowerSaveState.collectAsStateWithLifecycle()
    val currentOrientation by container.stateMachine.currentOrientation.collectAsStateWithLifecycle()
    val activeOverride by container.stateMachine.activeForegroundOverride.collectAsStateWithLifecycle()
    val passThroughActive by container.stateMachine.isGravityPassThroughActive.collectAsStateWithLifecycle()
    val lastReport by container.stateMachine.lastReport.collectAsStateWithLifecycle()
    val accessibilityLive by LauncherGuardAccessibilityService.isRunning.collectAsStateWithLifecycle()
    val lastWindowDiag by LauncherGuardAccessibilityService.lastWindowDiagnostic.collectAsStateWithLifecycle()
    val recoveryTrace by container.recoveryTrace.collectAsStateWithLifecycle()
    val ruleTrace by container.ruleTrace.collectAsStateWithLifecycle()
    val capturingDebug by container.stateMachine.isDebugCaptureRunning.collectAsStateWithLifecycle()
    val busy = capturingDebug || state == ServiceState.CAPTURING || state == ServiceState.INFERRING
    val scope = rememberCoroutineScope()
    val configuration = LocalConfiguration.current

    var diagRefreshTick by remember { mutableIntStateOf(0) }
    var pendingDiagRefreshJob by remember { mutableStateOf<Job?>(null) }
    val scheduleDiagRefresh: (Long) -> Unit = { waitMs ->
        pendingDiagRefreshJob?.cancel()
        pendingDiagRefreshJob = scope.launch {
            delay(waitMs)
            diagRefreshTick++
        }
    }

    val frontCameras = rememberFrontCameras(container, permissions, configuration to diagRefreshTick)
    val displayGeo = remember(configuration, currentOrientation, lastReport?.timestampMs, diagRefreshTick) {
        container.currentDisplayGeometry()
    }
    val formFactor = remember(displayGeo, diagRefreshTick) {
        container.currentDeviceFormFactor(displayGeo)
    }
    val isFoldable = formFactor == DeviceFormFactor.FOLDABLE
    val isTablet = formFactor == DeviceFormFactor.TABLET
    val isTrackingCameraAvailability = remember(state, diagRefreshTick) {
        container.cameraAvailabilityTracker.isTrackingAvailability
    }

    var sysRotSnapshot by remember {
        mutableStateOf(
            SystemRotationSnapshot(
                canWrite = permissions.writeSettingsGranted,
                accelerometerRotation = null,
                userRotation = null
            )
        )
    }
    var backendLabel by remember { mutableStateOf("读取中...") }
    LaunchedEffect(configuration, currentOrientation, activeOverride, lastReport?.timestampMs, diagRefreshTick, passThroughActive) {
        val (snap, backend) = withContext(Dispatchers.IO) {
            container.readSystemRotationSnapshot() to container.currentActiveBackendLabel()
        }
        sysRotSnapshot = snap
        backendLabel = backend
    }
    val sensorDiag = remember(state, activeOverride, lastReport?.timestampMs, diagRefreshTick) {
        container.currentSensorDiagnosticSummary()
    }
    val hyperOsPopup = permissions.hyperOsBackgroundPopupAllowed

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
            // Compact screen header with version badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "真机诊断",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Text(
                        text = "V${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            // Strict RAM-only privacy & zero-persistence deletion guarantee banner
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(16.dp)
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "仅驻内存 · 零落盘",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Text(
                            text = if (preventDebugScreenshots) {
                                "已开启防截屏保护；离开页面、退至后台、重新抓拍或点击销毁时立即清除预览帧。"
                            } else {
                                "预览帧仅驻内存，离开页面、退至后台或销毁时立即清除；默认允许截屏以便反馈问题。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.88f)
                        )
                    }
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "防截屏",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Switch(
                            checked = preventDebugScreenshots,
                            onCheckedChange = onTogglePreventDebugScreenshots
                        )
                    }
                }
            }

            // Live Display Geometry & Rotation Controller Diagnostics
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "实时状态与旋转通道",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        CompactActionButton(
                            label = "刷新",
                            icon = Icons.Default.Refresh,
                            onClick = {
                                onRefreshPermissions()
                                diagRefreshTick++
                            }
                        )
                    }

                    // Subsection 1: Display & Sensors
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        SectionSubheader("屏幕与传感器")
                        MetricLine(
                            label = "设备形态",
                            value = "${formFactor.labelZh}" +
                                (if (isFoldable) " · ${displayGeo.foldProfile.labelZh}" else "") +
                                " · ${if (displayGeo.isNaturalLandscape) "自然横屏" else "自然竖屏"}"
                        )
                        MetricLine(
                            label = "逻辑尺寸",
                            value = "${displayGeo.widthPx}×${displayGeo.heightPx} · sw${displayGeo.smallestWidthDp.toInt()}dp"
                        )
                        MetricLine(
                            label = "当前方向",
                            value = "${displayGeo.currentOrientation.labelForDisplay(displayGeo.isNaturalLandscape)} (rot=${displayGeo.currentOrientation.surfaceRotation})"
                        )
                        DiagnosticBlock(
                            label = "姿态传感器",
                            value = sensorDiag
                        )
                        val powerSummary = when {
                            !powerState.isSystemPowerSaveMode ->
                                "未开启系统省电 · 策略：${settings.powerSaveModePolicy.shortLabel}"
                            powerState.isPausedByPowerSave ->
                                "系统省电生效中 · 已暂停全局（原设置：${settings.sensitivityProfile.labelZh}）"
                            powerState.isDowngradedToEcoByPowerSave ->
                                "系统省电生效中 · 临时 1档 · 极致能效（原设置：${settings.sensitivityProfile.labelZh}）"
                            else ->
                                "系统省电生效中 · ${settings.powerSaveModePolicy.shortLabel}"
                        }
                        MetricLine(
                            label = "省电联动",
                            value = powerSummary,
                            valueColor = if (powerState.isSystemPowerSaveMode) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                    }

                    SubtleDivider()

                    // Subsection 2: Rotation Channel & App Rules
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        SectionSubheader("旋转通道与规则")
                        MetricLine(
                            label = "系统旋转",
                            value = "AUTO=${sysRotSnapshot.accelerometerRotation ?: "?"} · USER=${sysRotSnapshot.userRotation ?: "?"} · 写权限=${if (sysRotSnapshot.canWrite) "✓" else "✗"}"
                        )
                        MetricLine(label = "接管通道", value = backendLabel)
                        MetricLine(
                            label = "同向放行",
                            value = if (passThroughActive) "放行中" else "未放行",
                            valueColor = if (passThroughActive) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                        MetricLine(
                            label = "窗口无障碍",
                            value = if (accessibilityLive) "运行中 · $lastWindowDiag" else "未开启"
                        )
                        DiagnosticBlock(
                            label = "最近应用规则",
                            value = ruleTrace.details
                        )
                    }

                    SubtleDivider()

                    // Subsection 3: Auto-start & Permissions
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        SectionSubheader("自启与权限")
                        val overlayGranted = permissions.overlayGranted
                        val hasActiveAppRules = settings.perAppRules.values.any { rules ->
                            if (isFoldable) rules.outer != AppRotationRule.DEFAULT || rules.inner != AppRotationRule.DEFAULT
                            else if (isTablet) rules.inner != AppRotationRule.DEFAULT
                            else rules.outer != AppRotationRule.DEFAULT
                        }
                        val overlayNeeded = (!isTablet && settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY) ||
                            hasActiveAppRules
                        MetricLine(
                            label = "悬浮窗权限",
                            value = when {
                                overlayGranted -> "已允许（应用规则强控可用）"
                                overlayNeeded -> "未允许（应用规则与强锁模式需要此权限）"
                                else -> "未允许（当前原生通道无需此权限）"
                            },
                            valueColor = when {
                                overlayGranted -> MaterialTheme.colorScheme.onSurface
                                overlayNeeded -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        if (hyperOsPopup != null) {
                            MetricLine(
                                label = "后台弹出界面",
                                value = if (hyperOsPopup) "已允许（澎湃 OS）" else "未允许（重启无法无感拉起）",
                                valueColor = if (hyperOsPopup) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.error
                                }
                            )
                        }
                        DiagnosticBlock(
                            label = "自启诊断",
                            value = recoveryTrace,
                            monospace = false
                        )
                    }

                    SubtleDivider()

                    // Subsection 4: Direct Channel Test Controls
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SectionSubheader("直测方向通道")
                        DirectOrientationControls(
                            currentOrientation = displayGeo.currentOrientation,
                            onSelectOrientation = { target ->
                                container.applyDiagnosticOrientation(target)
                                scheduleDiagRefresh(350L)
                            },
                            onYield = {
                                container.yieldDiagnosticRotation()
                                scheduleDiagRefresh(250L)
                            }
                        )
                    }
                }
            }

            // Front-camera hardware status
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "前摄硬件状态",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        if (isFoldable) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                            ) {
                                Text(
                                    text = "当前：${displayGeo.foldProfile.labelZh}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    if (frontCameras.isEmpty()) {
                        Text(
                            text = when {
                                !permissions.loaded -> "正在读取权限"
                                !permissions.cameraGranted -> "请先允许相机权限"
                                else -> "未发现可用前置摄像头"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            frontCameras.forEach { cam ->
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Text(
                                            text = "前摄 #${cam.id} · 安装角 ${cam.sensorOrientationDeg}°",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier.weight(1f)
                                        )
                                        val statusLabel = when {
                                            !isTrackingCameraAvailability -> "未监听占用"
                                            cam.isAvailable -> "空闲可用"
                                            else -> "不可用/占用中"
                                        }
                                        val badgeContainer = when {
                                            !isTrackingCameraAvailability -> MaterialTheme.colorScheme.surfaceVariant
                                            cam.isAvailable -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                                            else -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.75f)
                                        }
                                        val badgeText = when {
                                            !isTrackingCameraAvailability -> MaterialTheme.colorScheme.onSurfaceVariant
                                            cam.isAvailable -> MaterialTheme.colorScheme.onPrimaryContainer
                                            else -> MaterialTheme.colorScheme.onErrorContainer
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = badgeContainer
                                        ) {
                                            Text(
                                                text = statusLabel,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Medium,
                                                color = badgeText,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (!permissions.cameraGranted) {
                Button(
                    onClick = onRequestCamera,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                ) {
                    Text("先授予相机权限")
                }
            } else {
                Button(
                    onClick = {
                        container.stateMachine.clearDebugPreview()
                        container.runDebugCapture()
                    },
                    enabled = !busy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text(if (busy) "抓拍与三模型四向识别中..." else "立即单次抓拍并诊断")
                }
                Text(
                    text = "注：此处仅作单次抓拍与算法诊断预览，不会改变当前屏幕方向；如需手动切屏请使用上方「直测方向通道」。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            val report = lastReport
            if (report != null) {
                val rgba = report.debugRgbaBytes
                val imgW = report.debugWidth
                val imgH = report.debugHeight
                val winningOrientation: ScreenOrientation? = when (val o = report.outcome) {
                    is ProbeOutcome.FaceMatched -> o.orientation
                    is ProbeOutcome.InRollDeadzone -> o.candidateOrientation
                    is ProbeOutcome.Ambiguous180 -> o.bestOrientation
                    is ProbeOutcome.DisallowedOrientation -> o.detectedOrientation
                    else -> null
                }

                if (rgba != null && imgW > 0 && imgH > 0 && rgba.size == imgW * imgH * 4) {
                    val bitmap = remember(rgba, imgW, imgH) {
                        Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888).apply {
                            copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
                        }
                    }
                    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
                    // Compose keeps its own ARGB copy. Clearing the report byte array alone
                    // leaves this bitmap alive while lifecycle-aware collection is stopped.
                    LifecycleStartEffect(bitmap) {
                        onStopOrDispose { bitmap.eraseColor(android.graphics.Color.TRANSPARENT) }
                    }
                    val detection: FaceDetection? = when (val o = report.outcome) {
                        is ProbeOutcome.FaceMatched -> o.detection
                        is ProbeOutcome.InRollDeadzone -> o.detection
                        else -> null
                    }
                    val anatomy: AnatomyLandmarks? = when (val o = report.outcome) {
                        is ProbeOutcome.FaceMatched -> o.anatomy
                        is ProbeOutcome.InRollDeadzone -> o.anatomy
                        else -> null
                    }

                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = "内存预览帧",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                    val previewOrientationLabel = report.debugOrientation
                                        ?.labelForDisplay(displayGeo.isNaturalLandscape)
                                    val previewMeta = buildString {
                                        append("${imgW}×${imgH}")
                                        if (previewOrientationLabel != null && report.debugCwRotateDeg != null) {
                                            append(" · 视角 ")
                                            append(previewOrientationLabel)
                                            append("（旋 ")
                                            append(report.debugCwRotateDeg)
                                            append("°）")
                                        }
                                        append(" · 未落盘")
                                    }
                                    Text(
                                        text = previewMeta,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                CompactActionButton(
                                    label = "立即销毁预览帧",
                                    icon = Icons.Default.Delete,
                                    onClick = { container.stateMachine.clearDebugPreview() },
                                    isDestructive = true
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color.Black),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .heightIn(max = 360.dp)
                                        .aspectRatio(imgW.toFloat() / imgH.toFloat()),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Image(
                                        bitmap = imageBitmap,
                                        contentDescription = "抓拍调试帧",
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.FillBounds
                                    )
                                    if (detection != null || anatomy != null) {
                                        Canvas(modifier = Modifier.fillMaxSize()) {
                                            val sx = size.width / imgW.toFloat()
                                            val sy = size.height / imgH.toFloat()

                                            if (detection != null) {
                                                drawRect(
                                                    color = Color(0xFF22C55E),
                                                    topLeft = Offset(detection.x * sx, detection.y * sy),
                                                    size = Size(detection.width * sx, detection.height * sy),
                                                    style = Stroke(width = 1.5.dp.toPx())
                                                )

                                                val re = Offset(detection.rightEye.x * sx, detection.rightEye.y * sy)
                                                val le = Offset(detection.leftEye.x * sx, detection.leftEye.y * sy)
                                                val nose = Offset(detection.nose.x * sx, detection.nose.y * sy)
                                                val rm = Offset(detection.rightMouth.x * sx, detection.rightMouth.y * sy)
                                                val lm = Offset(detection.leftMouth.x * sx, detection.leftMouth.y * sy)

                                                drawLine(
                                                    color = Color(0xFF38BDF8),
                                                    start = re,
                                                    end = le,
                                                    strokeWidth = 2.dp.toPx()
                                                )
                                                drawCircle(color = Color(0xFFEF4444), radius = 3.dp.toPx(), center = re)
                                                drawCircle(color = Color(0xFF3B82F6), radius = 3.dp.toPx(), center = le)
                                                drawCircle(color = Color(0xFFFACC15), radius = 2.5.dp.toPx(), center = nose)
                                                drawCircle(color = Color(0xFFE879F9), radius = 2.5.dp.toPx(), center = rm)
                                                drawCircle(color = Color(0xFFE879F9), radius = 2.5.dp.toPx(), center = lm)
                                            }

                                            if (anatomy != null) {
                                                val fh = Offset(anatomy.forehead.x * sx, anatomy.forehead.y * sy)
                                                val ch = Offset(anatomy.chin.x * sx, anatomy.chin.y * sy)
                                                val rEar = Offset(anatomy.rightEar.x * sx, anatomy.rightEar.y * sy)
                                                val lEar = Offset(anatomy.leftEar.x * sx, anatomy.leftEar.y * sy)
                                                val lip = Offset(
                                                    ((anatomy.upperLip.x + anatomy.lowerLip.x) * 0.5f) * sx,
                                                    ((anatomy.upperLip.y + anatomy.lowerLip.y) * 0.5f) * sy
                                                )

                                                drawLine(
                                                    color = Color(0xFF10B981),
                                                    start = ch,
                                                    end = fh,
                                                    strokeWidth = 1.8.dp.toPx()
                                                )
                                                drawCircle(color = Color(0xFF10B981), radius = 3.8.dp.toPx(), center = fh)
                                                drawCircle(color = Color(0xFFF97316), radius = 3.8.dp.toPx(), center = ch)
                                                drawCircle(color = Color(0xFF14B8A6), radius = 3.dp.toPx(), center = rEar)
                                                drawCircle(color = Color(0xFF14B8A6), radius = 3.dp.toPx(), center = lEar)
                                                drawCircle(color = Color(0xFFF43F5E), radius = 2.5.dp.toPx(), center = lip)
                                            }
                                        }
                                    }
                                }
                            }
                            Text(
                                text = "翠绿大点=额头 · 橙色大点=下巴 · 绿轴=正立方向 · 青绿点=双耳廓 · 红/蓝=双眼 · 粉/紫=嘴唇",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                if (report.orientationScores.isNotEmpty()) {
                    FourWayScoreboardCard(
                        scores = report.orientationScores,
                        winningOrientation = winningOrientation,
                        isNaturalLandscape = displayGeo.isNaturalLandscape
                    )
                }

                // Diagnostic metrics card with prominent conclusion banner & grouped rows
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "诊断指标",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )

                        val isFailedOutcome = report.outcome is ProbeOutcome.Failed
                        DiagnosticBlock(
                            label = "判定结论",
                            value = report.decisionSummary,
                            containerColor = if (isFailedOutcome) {
                                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
                            } else {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            },
                            labelColor = if (isFailedOutcome) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            valueColor = if (isFailedOutcome) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            monospace = false
                        )

                        // Group 1: Capture & Hardware
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            SectionSubheader("抓拍与设备")
                            MetricLine("触发来源", report.triggerReason.labelZh)
                            MetricLine(
                                "使用屏幕 / 前摄",
                                "${report.displayProfile.labelZh} / " +
                                    if (report.cameraId.isNotBlank()) "前摄 #${report.cameraId}" else "默认前摄"
                            )
                            val sensorOriText = if (report.rawSensorOrientationDeg != report.sensorOrientationDeg) {
                                "有效 ${report.sensorOrientationDeg}°（原始 ${report.rawSensorOrientationDeg}°）"
                            } else {
                                "${report.sensorOrientationDeg}°"
                            }
                            MetricLine("前摄 SENSOR_ORIENTATION", sensorOriText)
                            val halLabel = formatHalRotateAndCropLabel(report.halRotateAndCropMode)
                            val captureMeta = buildList {
                                if (report.captureWidth > 0 && report.captureHeight > 0) {
                                    add("${report.captureWidth}×${report.captureHeight}")
                                }
                                if (halLabel != null) {
                                    add("HAL=$halLabel")
                                }
                                if (!report.activePhysicalCameraId.isNullOrBlank() &&
                                    report.activePhysicalCameraId != report.cameraId
                                ) {
                                    add("物理 #${report.activePhysicalCameraId}")
                                }
                            }.joinToString(" · ")
                            if (captureMeta.isNotEmpty()) {
                                MetricLine("抓拍画幅 / HAL 状态", captureMeta)
                            }
                            report.probeElapsedMs?.let { MetricLine("识别请求到决策", "$it ms") }
                            MetricLine("Camera2 抓拍耗时", "${report.captureMs} ms")
                        }

                        SubtleDivider()

                        // Group 2: Inference & Image Quality
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            SectionSubheader("推理与画面")
                            MetricLine("本帧推理耗时", "${report.inferMs} ms（${report.totalPasses} 轮）")
                            MetricLine("画面平均亮度 (Y)", "${"%.1f".format(Locale.US, report.meanLuma)} / 255")
                            val darkEnhancementLabel = when {
                                report.usedDarkRescue -> when {
                                    !report.darkBurstAttempted ->
                                        if (report.darkRescueFrames > 0) "深度兜底 · 单帧增强" else "深度兜底 · 单帧未完成"
                                    else -> buildString {
                                        if (report.darkRescueFrames == 0) {
                                            append("深度兜底 · 补拍未取得可用帧")
                                            if (report.usedPartialFaceExpansion) append("，已用原图补全")
                                        } else {
                                            append(if (report.darkRescueFrames > 1) "深度兜底 · 多帧融合（" else "深度兜底 · 补拍（")
                                            append(report.darkRescueFrames)
                                            append(" 帧）")
                                        }
                                        report.darkRescueExposureMs?.let {
                                            append(" · 最长曝光 ")
                                            append("%.1f".format(Locale.US, it))
                                            append("ms")
                                        }
                                        report.darkRescueIso?.let {
                                            append(" · 最高 ISO ")
                                            append(it)
                                        }
                                    }
                                }
                                report.usedLowLightBoost -> "轻量提亮已触发"
                                report.outcome is ProbeOutcome.FaceMatched -> "未触发（常规已命中）"
                                else -> "未触发 / 未启用"
                            }
                            MetricLine("暗光识别增强", darkEnhancementLabel)
                            MetricLine(
                                "半脸/边缘局部补全",
                                if (report.usedPartialFaceExpansion) "已启用（Pass 3 局部补全）" else "未触发（常规直出）"
                            )
                        }

                        SubtleDivider()

                        // Group 3: Outcome Details
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            SectionSubheader("判定明细")
                            when (val o = report.outcome) {
                                is ProbeOutcome.FaceMatched -> {
                                    MetricLine(
                                        "胜出方向 / 旋转角",
                                        "${o.orientation.labelForDisplay(displayGeo.isNaturalLandscape)} / ${o.cwRotateDeg}°"
                                    )
                                    MetricLine(
                                        "综合分 / 领先180°优势",
                                        "${"%.3f".format(Locale.US, o.fusedScore)} / +${"%.3f".format(Locale.US, o.marginVsOpposite)}"
                                    )
                                    MetricLine("残余歪头角 (Roll)", "${"%.2f".format(Locale.US, o.residualRollDeg)}°")
                                }
                                is ProbeOutcome.InRollDeadzone -> {
                                    MetricLine(
                                        "死区候选方向",
                                        "${o.candidateOrientation.labelForDisplay(displayGeo.isNaturalLandscape)} / ${o.cwRotateDeg}°"
                                    )
                                    MetricLine("残余歪头角 (Roll)", "${"%.2f".format(Locale.US, o.residualRollDeg)}°")
                                }
                                is ProbeOutcome.Ambiguous180 -> {
                                    MetricLine(
                                        "正反冲突防护",
                                        "${o.bestOrientation.shortLabelForDisplay(displayGeo.isNaturalLandscape)}(${"%.2f".format(Locale.US, o.bestFusedScore)}) vs ${o.oppositeOrientation.shortLabelForDisplay(displayGeo.isNaturalLandscape)}(${"%.2f".format(Locale.US, o.oppositeFusedScore)})"
                                    )
                                }
                                is ProbeOutcome.DisallowedOrientation -> {
                                    MetricLine(
                                        "检测方向（已禁）",
                                        "${o.detectedOrientation.labelForDisplay(displayGeo.isNaturalLandscape)} (${"%.2f".format(Locale.US, o.fusedScore)})"
                                    )
                                }
                                is ProbeOutcome.NoFaceFound -> {
                                    MetricLine("检测结果", if (o.isDark) "暗光无人脸" else "未检测到人脸")
                                }
                                is ProbeOutcome.Skipped -> {
                                    DiagnosticBlock(
                                        label = "跳过原因",
                                        value = o.reason,
                                        monospace = false
                                    )
                                }
                                is ProbeOutcome.Failed -> {
                                    DiagnosticBlock(
                                        label = "错误信息",
                                        value = o.error,
                                        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                                        labelColor = MaterialTheme.colorScheme.error,
                                        valueColor = MaterialTheme.colorScheme.onErrorContainer,
                                        monospace = false
                                    )
                                }
                            }
                        }
                    }
                }
            }

            GitHubAttributionFooter()
        }
    }
}

private const val GITHUB_REPO_URL = "https://github.com/Zack2006/Rotateyes"

@Composable
private fun GitHubAttributionFooter() {
    val context = LocalContext.current
    val openRepo: () -> Unit = {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_REPO_URL))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure {
            Toast.makeText(context, "未找到可用浏览器，请复制链接后访问", Toast.LENGTH_SHORT).show()
        }
    }
    val copyRepo: () -> Unit = {
        runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("Rotateyes GitHub", GITHUB_REPO_URL))
            Toast.makeText(context, "已复制 GitHub 仓库链接", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(context, "复制失败，请手动查看链接", Toast.LENGTH_SHORT).show()
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 12.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Rotateyes · 作者：Zack",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f)
                ) {
                    Text(
                        text = "GPL-3.0",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button, onClick = openRepo),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
            ) {
                Text(
                    text = GITHUB_REPO_URL,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                    textDecoration = TextDecoration.Underline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DirectionChannelButton(
                    label = "复制链接",
                    active = false,
                    isSecondaryAction = true,
                    monospace = false,
                    onClick = copyRepo,
                    modifier = Modifier.weight(1f)
                )
                DirectionChannelButton(
                    label = "打开仓库",
                    active = true,
                    monospace = false,
                    onClick = openRepo,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun FourWayScoreboardCard(
    scores: List<OrientationScoreCard>,
    winningOrientation: ScreenOrientation?,
    isNaturalLandscape: Boolean
) {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "四方向三模型对比得分",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                ) {
                    Text(
                        text = "防 180° 倒置",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            }

            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val minTableWidth = (292f * fontScale).dp
                val needsScroll = maxWidth < minTableWidth

                val tableContent: @Composable (Modifier) -> Unit = { tableModifier ->
                    Column(
                        modifier = tableModifier,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "方向",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .weight(1.55f)
                                    .padding(start = 18.dp)
                            )
                            ScoreHeaderCell("YuNet", Modifier.weight(0.85f))
                            ScoreHeaderCell("Blaze", Modifier.weight(0.85f))
                            ScoreHeaderCell("Mesh", Modifier.weight(1.05f))
                            ScoreHeaderCell("综合", Modifier.weight(0.75f))
                        }
                        SubtleDivider()
                        scores.forEach { card ->
                            val isWin = card.orientation == winningOrientation
                            val rowColor = if (isWin) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                            val weight = if (isWin) FontWeight.Bold else FontWeight.Normal
                            val meshMissing = card.meshLogit <= -40f
                            val meshStr = if (meshMissing) {
                                "--"
                            } else {
                                "${"%+.1f".format(Locale.US, card.meshLogit)}${if (card.anatomyOrderValid) "✓" else "✗"}"
                            }
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                color = if (isWin) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                } else {
                                    Color.Transparent
                                }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 8.dp, vertical = 7.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        modifier = Modifier.weight(1.55f),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier.width(14.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (isWin) {
                                                Icon(
                                                    imageVector = Icons.Default.Star,
                                                    contentDescription = "胜出方向",
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(13.dp)
                                                )
                                            }
                                        }
                                        Text(
                                            text = card.orientation.shortLabelForDisplay(isNaturalLandscape),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = rowColor,
                                            fontWeight = weight,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    ScoreValueCell(
                                        text = "%.2f".format(Locale.US, card.yunetScore),
                                        color = rowColor,
                                        fontWeight = weight,
                                        modifier = Modifier.weight(0.85f)
                                    )
                                    ScoreValueCell(
                                        text = "%.2f".format(Locale.US, card.blazeScore),
                                        color = rowColor,
                                        fontWeight = weight,
                                        modifier = Modifier.weight(0.85f)
                                    )
                                    ScoreValueCell(
                                        text = meshStr,
                                        color = if (meshMissing && !isWin) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            rowColor
                                        },
                                        fontWeight = weight,
                                        modifier = Modifier.weight(1.05f)
                                    )
                                    ScoreValueCell(
                                        text = "%.2f".format(Locale.US, card.fusedScore),
                                        color = rowColor,
                                        fontWeight = if (isWin) FontWeight.Bold else FontWeight.Medium,
                                        modifier = Modifier.weight(0.75f)
                                    )
                                }
                            }
                        }
                    }
                }

                if (needsScroll) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                    ) {
                        tableContent(Modifier.width(minTableWidth))
                    }
                } else {
                    tableContent(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun ScoreHeaderCell(label: String, modifier: Modifier) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.End,
        maxLines = 1,
        softWrap = false,
        modifier = modifier
    )
}

@Composable
private fun ScoreValueCell(
    text: String,
    color: Color,
    fontWeight: FontWeight,
    modifier: Modifier
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace,
        color = color,
        fontWeight = fontWeight,
        textAlign = TextAlign.End,
        maxLines = 1,
        softWrap = false,
        modifier = modifier
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DirectOrientationControls(
    currentOrientation: ScreenOrientation,
    onSelectOrientation: (ScreenOrientation) -> Unit,
    onYield: () -> Unit
) {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val effectiveWidthDp = maxWidth.value / fontScale
        when {
            effectiveWidthDp >= 300f -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ScreenOrientation.entries.forEach { target ->
                        DirectionChannelButton(
                            label = "${target.degrees}°",
                            active = target == currentOrientation,
                            monospace = true,
                            onClick = { onSelectOrientation(target) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    DirectionChannelButton(
                        label = "交还",
                        active = false,
                        isSecondaryAction = true,
                        monospace = false,
                        onClick = onYield,
                        modifier = Modifier.weight(1.15f)
                    )
                }
            }
            effectiveWidthDp >= 210f -> {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ScreenOrientation.entries.forEach { target ->
                            DirectionChannelButton(
                                label = "${target.degrees}°",
                                active = target == currentOrientation,
                                monospace = true,
                                onClick = { onSelectOrientation(target) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    DirectionChannelButton(
                        label = "交还",
                        active = false,
                        isSecondaryAction = true,
                        monospace = false,
                        onClick = onYield,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            else -> {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ScreenOrientation.entries.forEach { target ->
                        DirectionChannelButton(
                            label = "${target.degrees}°",
                            active = target == currentOrientation,
                            monospace = true,
                            onClick = { onSelectOrientation(target) },
                            modifier = Modifier.widthIn(min = 64.dp)
                        )
                    }
                    DirectionChannelButton(
                        label = "交还",
                        active = false,
                        isSecondaryAction = true,
                        monospace = false,
                        onClick = onYield,
                        modifier = Modifier.widthIn(min = 64.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun DirectionChannelButton(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isSecondaryAction: Boolean = false,
    monospace: Boolean = true
) {
    val containerColor = when {
        active -> MaterialTheme.colorScheme.primaryContainer
        isSecondaryAction -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.8f)
        else -> MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
    }
    val contentColor = when {
        active -> MaterialTheme.colorScheme.onPrimaryContainer
        isSecondaryAction -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val borderColor = when {
        active -> MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
        isSecondaryAction -> MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Box(
            modifier = Modifier
                .clickable(role = Role.Button, onClick = onClick)
                .heightIn(min = 38.dp)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                fontWeight = if (active || isSecondaryAction) FontWeight.SemiBold else FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun CompactActionButton(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isDestructive: Boolean = false
) {
    val containerColor = if (isDestructive) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
    } else {
        MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
    }
    val contentColor = if (isDestructive) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val borderColor = if (isDestructive) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.35f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier
                .clickable(role = Role.Button, onClick = onClick)
                .heightIn(min = 34.dp)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(15.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun SectionSubheader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary
    )
}

@Composable
private fun SubtleDivider() {
    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    )
}

@Composable
private fun MetricLine(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface
) {
    val fontScale = LocalDensity.current.fontScale
    val shouldStack = value.contains('\n') || (fontScale >= 1.35f && label.length + value.length > 22)
    if (shouldStack) {
        DiagnosticBlock(
            label = label,
            value = value,
            valueColor = valueColor
        )
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                color = valueColor,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun DiagnosticBlock(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
    labelColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
    monospace: Boolean = true
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = containerColor
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = labelColor
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                fontWeight = FontWeight.Medium,
                color = valueColor
            )
        }
    }
}
