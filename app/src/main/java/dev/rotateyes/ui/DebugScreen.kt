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
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.filled.Close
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
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.BuildConfig
import dev.rotateyes.app.AppContainer
import dev.rotateyes.camera.formatHalRotateAndCropLabel
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.fsm.LivePostureTelemetry
import dev.rotateyes.core.model.AnatomyLandmarks
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DarkEnhancementMode
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.FallbackPolicy
import dev.rotateyes.core.model.OrientationScoreCard
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ProbeReport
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.asin

@OptIn(ExperimentalLayoutApi::class)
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
    val liveState by container.stateMachine.state.collectAsStateWithLifecycle()
    val settings by container.settings.collectAsStateWithLifecycle()
    val powerState by container.effectivePowerSaveState.collectAsStateWithLifecycle()
    val liveCurrentOrientation by container.stateMachine.currentOrientation.collectAsStateWithLifecycle()
    val liveActiveOverride by container.stateMachine.activeForegroundOverride.collectAsStateWithLifecycle()
    val livePassThroughActive by container.stateMachine.isGravityPassThroughActive.collectAsStateWithLifecycle()
    val liveReport by container.stateMachine.lastReport.collectAsStateWithLifecycle()
    val frozenSnapshot by container.frozenDiagnostic.collectAsStateWithLifecycle()
    val liveAccessibility by LauncherGuardAccessibilityService.isRunning.collectAsStateWithLifecycle()
    val liveLastWindowDiag by LauncherGuardAccessibilityService.lastWindowDiagnostic.collectAsStateWithLifecycle()
    val recoveryTrace by container.recoveryTrace.collectAsStateWithLifecycle()
    val liveRuleTrace by container.ruleTrace.collectAsStateWithLifecycle()
    val capturingDebug by container.stateMachine.isDebugCaptureRunning.collectAsStateWithLifecycle()
    val busy = capturingDebug || liveState == ServiceState.CAPTURING || liveState == ServiceState.INFERRING
    val isFrozen = frozenSnapshot != null
    val scope = rememberCoroutineScope()
    val configuration = LocalConfiguration.current

    var diagRefreshTick by remember { mutableIntStateOf(0) }
    var livePostureTick by remember { mutableIntStateOf(0) }
    var pendingDiagRefreshJob by remember { mutableStateOf<Job?>(null) }
    val scheduleDiagRefresh: (Long) -> Unit = { waitMs ->
        pendingDiagRefreshJob?.cancel()
        pendingDiagRefreshJob = scope.launch {
            delay(waitMs)
            diagRefreshTick++
        }
    }

    // Smoothly poll RAM-only posture & sensor telemetry while viewing live diagnostics (stops automatically when frozen or off-screen).
    LaunchedEffect(isFrozen) {
        if (isFrozen) return@LaunchedEffect
        while (true) {
            delay(450L)
            livePostureTick++
        }
    }

    val frontCameras = rememberFrontCameras(container, permissions, configuration to diagRefreshTick)
    val liveDisplayGeo = remember(configuration, liveCurrentOrientation, liveReport?.timestampMs, diagRefreshTick) {
        container.currentDisplayGeometry()
    }
    val liveFormFactor = remember(liveDisplayGeo, diagRefreshTick) {
        container.currentDeviceFormFactor(liveDisplayGeo)
    }
    val isTrackingCameraAvailability = remember(liveState, diagRefreshTick) {
        container.cameraAvailabilityTracker.isTrackingAvailability
    }

    var liveSysRotSnapshot by remember {
        mutableStateOf(
            SystemRotationSnapshot(
                canWrite = permissions.writeSettingsGranted,
                accelerometerRotation = null,
                userRotation = null
            )
        )
    }
    var liveBackendLabel by remember { mutableStateOf("读取中...") }
    LaunchedEffect(
        configuration,
        liveCurrentOrientation,
        liveActiveOverride,
        liveReport?.timestampMs,
        diagRefreshTick,
        livePassThroughActive
    ) {
        val (snap, backend) = withContext(Dispatchers.IO) {
            container.readSystemRotationSnapshot() to container.currentActiveBackendLabel()
        }
        liveSysRotSnapshot = snap
        liveBackendLabel = backend
    }
    val liveSensorDiag = remember(liveState, liveActiveOverride, liveReport?.timestampMs, diagRefreshTick, livePostureTick) {
        container.currentSensorDiagnosticSummary()
    }
    val livePosture = remember(liveState, liveCurrentOrientation, liveReport?.timestampMs, diagRefreshTick, livePostureTick) {
        container.stateMachine.currentLivePostureTelemetry()
    }
    val livePowerSummary = when {
        !powerState.isSystemPowerSaveMode ->
            "未开启系统省电 · 策略：${settings.powerSaveModePolicy.shortLabel}"
        powerState.isPausedByPowerSave ->
            "系统省电中 · 已暂停全局（原：${settings.sensitivityProfile.shortLabel}）"
        powerState.isDowngradedToEcoByPowerSave ->
            "系统省电中 · 临时1档能效（原：${settings.sensitivityProfile.shortLabel}）"
        else ->
            "系统省电中 · ${settings.powerSaveModePolicy.shortLabel}"
    }

    // Bind every visual element cleanly to either the frozen RAM snapshot or the live streams.
    val displayGeo = frozenSnapshot?.displayGeometry ?: liveDisplayGeo
    val formFactor = frozenSnapshot?.formFactor ?: liveFormFactor
    val serviceState = frozenSnapshot?.serviceState ?: liveState
    val currentOrientation = frozenSnapshot?.currentOrientation ?: liveCurrentOrientation
    val sysRotSnapshot = frozenSnapshot?.sysRotSnapshot ?: liveSysRotSnapshot
    val backendLabel = frozenSnapshot?.backendLabel ?: liveBackendLabel
    val passThroughActive = frozenSnapshot?.passThroughActive ?: livePassThroughActive
    val activeOverride = frozenSnapshot?.activeOverride ?: liveActiveOverride
    val posture = frozenSnapshot?.postureTelemetry ?: livePosture
    val sensorDiag = frozenSnapshot?.sensorDiag ?: liveSensorDiag
    val powerSummary = frozenSnapshot?.powerSummary ?: livePowerSummary
    val isPowerSaveActive = frozenSnapshot?.isPowerSaveActive ?: powerState.isSystemPowerSaveMode
    val accessibilityLive = frozenSnapshot?.accessibilityLive ?: liveAccessibility
    val lastWindowDiag = frozenSnapshot?.lastWindowDiag ?: liveLastWindowDiag
    val ruleTraceDetails = frozenSnapshot?.ruleTraceDetails ?: liveRuleTrace.details
    val report = if (frozenSnapshot != null) frozenSnapshot!!.report else liveReport

    val isFoldable = formFactor == DeviceFormFactor.FOLDABLE
    val isTablet = formFactor == DeviceFormFactor.TABLET
    val hyperOsPopup = permissions.hyperOsBackgroundPopupAllowed

    val captureFreezeSnapshot: () -> Unit = {
        val nowLabel = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val freshPosture = container.stateMachine.currentLivePostureTelemetry()
        val freshGeo = container.currentDisplayGeometry()
        container.freezeDiagnostics(
            AppContainer.FrozenDiagnosticSnapshot(
                frozenAtLabel = nowLabel,
                serviceState = liveState,
                currentOrientation = liveCurrentOrientation,
                displayGeometry = freshGeo,
                formFactor = container.currentDeviceFormFactor(freshGeo),
                sysRotSnapshot = liveSysRotSnapshot,
                backendLabel = liveBackendLabel,
                passThroughActive = livePassThroughActive,
                activeOverride = liveActiveOverride,
                postureTelemetry = freshPosture,
                sensorDiag = container.currentSensorDiagnosticSummary(),
                sceneTag = classifyPostureTag(freshPosture, freshGeo.currentOrientation),
                powerSummary = livePowerSummary,
                isPowerSaveActive = powerState.isSystemPowerSaveMode,
                accessibilityLive = liveAccessibility,
                lastWindowDiag = liveLastWindowDiag,
                ruleTraceDetails = liveRuleTrace.details,
                report = liveReport
            )
        )
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 880.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Row 1: Ultra-compact header + RAM-only privacy badge + anti-screenshot switch + refresh
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "真机诊断",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
                TinyChip(
                    text = "V${BuildConfig.VERSION_NAME}",
                    monospace = true
                )
                TinyChip(
                    text = "仅驻内存·零落盘",
                    icon = Icons.Default.Lock,
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                )
                Spacer(modifier = Modifier.weight(1f))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                ) {
                    Row(
                        modifier = Modifier
                            .clickable(role = Role.Switch) {
                                onTogglePreventDebugScreenshots(!preventDebugScreenshots)
                            }
                            .padding(start = 8.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "防截屏",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false
                        )
                        Switch(
                            checked = preventDebugScreenshots,
                            onCheckedChange = onTogglePreventDebugScreenshots
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                ) {
                    Box(
                        modifier = Modifier
                            .clickable(role = Role.Button) {
                                onRefreshPermissions()
                                diagRefreshTick++
                                livePostureTick++
                            }
                            .size(34.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "刷新诊断状态",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            // Row 2: Dual Action Bar — Single-shot Capture + RAM-Only Freeze Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!permissions.cameraGranted) {
                    Button(
                        onClick = onRequestCamera,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier
                            .weight(1.25f)
                            .heightIn(min = 42.dp)
                    ) {
                        Text("先授予相机权限", maxLines = 1, softWrap = false)
                    }
                } else {
                    Button(
                        onClick = {
                            container.stateMachine.clearDebugPreview()
                            container.runDebugCapture()
                        },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier
                            .weight(1.25f)
                            .heightIn(min = 42.dp)
                    ) {
                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        Text(
                            text = if (busy) "三模型识别中..." else "立即诊断抓拍",
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 42.dp),
                    shape = RoundedCornerShape(20.dp),
                    color = if (isFrozen) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.85f)
                    },
                    border = BorderStroke(
                        1.dp,
                        if (isFrozen) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.outlineVariant
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .clickable(role = Role.Button) {
                                if (isFrozen) container.unfreezeDiagnostics() else captureFreezeSnapshot()
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = if (isFrozen) Icons.Default.Close else Icons.Default.Lock,
                            contentDescription = null,
                            tint = if (isFrozen) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (isFrozen) "解除冻结" else "冻结当前页",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isFrozen) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            if (isFrozen) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f))
                ) {
                    Text(
                        text = "已冻结 ${frozenSnapshot!!.frozenAtLabel} 快照（仅驻内存，旋转屏幕保留；切页 / 退后台 / 锁屏或重新抓拍自动清空）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            // =========================================================================
            // HERO CARD: Unified Single-Screenshot Diagnostic Cockpit
            // =========================================================================
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Header + Live/Frozen status
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "诊断快照总览",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        TinyChip(
                            text = if (isFrozen) "冻结 ${frozenSnapshot!!.frozenAtLabel}" else "实时",
                            monospace = isFrozen,
                            containerColor = if (isFrozen) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                            },
                            contentColor = if (isFrozen) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            }
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        if (report != null) {
                            val timeStr = remember(report.timestampMs) {
                                SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(report.timestampMs))
                            }
                            Text(
                                text = "帧 $timeStr",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    // Strip A: Compact System / Screen / Policy / Guard Chips
                    val postureTag = frozenSnapshot?.sceneTag ?: classifyPostureTag(posture, displayGeo.currentOrientation)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val screenTag = buildString {
                            append(formFactor.labelZh)
                            if (isFoldable) append("·${displayGeo.foldProfile.labelZh}")
                            append("·${if (displayGeo.isNaturalLandscape) "自然横" else "自然竖"}")
                            append(" ${displayGeo.widthPx}×${displayGeo.heightPx}")
                        }
                        TinyChip(text = screenTag, monospace = true)
                        TinyChip(
                            text = "屏 ${displayGeo.currentOrientation.shortLabelForDisplay(displayGeo.isNaturalLandscape)}(r=${displayGeo.currentOrientation.surfaceRotation}) · ${serviceState.labelZh}",
                            monospace = true,
                            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        TinyChip(
                            text = "AUTO=${sysRotSnapshot.accelerometerRotation ?: "?"} USER=${sysRotSnapshot.userRotation ?: "?"} 写${if (sysRotSnapshot.canWrite) "✓" else "✗"}",
                            monospace = true
                        )
                        TinyChip(
                            text = "${posture.sensitivityProfile.level}档${posture.sensitivityProfile.shortLabel} · ${shortFallbackLabel(posture.fallbackPolicy)} · ${shortDarkModeLabel(posture.darkEnhancementMode)}"
                        )
                        if (posture.hasAppliedControl) {
                            TinyChip(
                                text = "人脸护锁中",
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        if (passThroughActive) {
                            TinyChip(
                                text = "同向放行",
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                        if (posture.inDarkBackoff) {
                            TinyChip(
                                text = "暗光退避 ${"%.1f".format(Locale.US, posture.darkBackoffRemainingMs / 1000f)}s",
                                monospace = true,
                                containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                                contentColor = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                        if (posture.uprightRescueTarget != null) {
                            TinyChip(
                                text = "直立自救 ${posture.uprightRescueTarget.shortLabelForDisplay(displayGeo.isNaturalLandscape)} ${posture.uprightRescueElapsedMs}ms",
                                monospace = true,
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        } else if (posture.lowConfidenceRescueArmed) {
                            TinyChip(
                                text = "零相机自救待命",
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f),
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                        if (activeOverride != EffectiveForegroundOverride.None) {
                            TinyChip(
                                text = activeOverride.shortLabelZh(displayGeo.isNaturalLandscape),
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                        if (isPowerSaveActive) {
                            TinyChip(
                                text = "省电联动生效",
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                    }

                    // Strip B: Compact 2x2 Posture & Channel Telemetry Mini-Grid
                    val gravityText = if (posture.isFlat) {
                        "平放桌面"
                    } else {
                        val prop = posture.proposedGravity?.shortLabelForDisplay(displayGeo.isNaturalLandscape) ?: "--"
                        val ccw = if (posture.gravityCcwDeg.isFinite()) "${posture.gravityCcwDeg.toInt()}°" else "--"
                        "$prop · 偏当前 ${"%.0f".format(Locale.US, posture.tiltFromCurrentDeg)}° (航$ccw)"
                    }
                    val pitchDeg = if (posture.unitZ.isFinite()) {
                        Math.toDegrees(asin(posture.unitZ.coerceIn(-1f, 1f).toDouble())).toInt()
                    } else 0
                    val pitchText = "uZ=${"%+.2f".format(Locale.US, posture.unitZ)} (仰${pitchDeg}°) · $postureTag"

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        CompactMetricTile(
                            label = "重力方向 / 偏角",
                            value = gravityText,
                            modifier = Modifier.weight(1f)
                        )
                        CompactMetricTile(
                            label = "俯仰 / 姿态判别",
                            value = pitchText,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        CompactMetricTile(
                            label = "旋转通道 / 状态",
                            value = "$backendLabel · FSM=${currentOrientation.shortLabelForDisplay(displayGeo.isNaturalLandscape)}",
                            modifier = Modifier.weight(1f)
                        )
                        CompactMetricTile(
                            label = "传感流",
                            value = sensorDiag,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // Strip C: Latest Probe Report — Conclusion + Preview + Scoreboard + Telemetry
                    if (report == null) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f)
                        ) {
                            Text(
                                text = "尚无抓拍记录。点击上方「立即诊断抓拍」（仅诊断不改屏）或触发一次姿态旋转后，此处将完整展示预览帧、四向三模型得分与耗时明细。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    } else {
                        SubtleDivider()

                        val isFailedOutcome = report.outcome is ProbeOutcome.Failed
                        val isMatchedOutcome = report.outcome is ProbeOutcome.FaceMatched
                        val bannerContainer = when {
                            isFailedOutcome -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
                            isMatchedOutcome -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            else -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                        }
                        val bannerLabelColor = when {
                            isFailedOutcome -> MaterialTheme.colorScheme.error
                            isMatchedOutcome -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSecondaryContainer
                        }

                        val timingCompact = buildString {
                            append(report.triggerReason.labelZh)
                            append(" · ")
                            append(report.previousOrientation.shortLabelForDisplay(displayGeo.isNaturalLandscape))
                            append("→")
                            append(report.appliedOrientation.shortLabelForDisplay(displayGeo.isNaturalLandscape))
                            if (report.yieldedToSystem) append("(交还系统)")
                            report.proposedGravityOrientation?.let {
                                append(" · 重力")
                                append(it.shortLabelForDisplay(displayGeo.isNaturalLandscape))
                            }
                            append(" · ")
                            report.probeElapsedMs?.let { append("总${it}ms/") }
                            append("拍${report.captureMs}ms/推${report.inferMs}ms(${report.totalPasses}轮)")
                        }

                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = bannerContainer
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = report.decisionSummary,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (isFailedOutcome) {
                                        MaterialTheme.colorScheme.onErrorContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                                Text(
                                    text = timingCompact,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = bannerLabelColor.copy(alpha = 0.92f)
                                )
                            }
                        }

                        val winningOrientation: ScreenOrientation? = when (val o = report.outcome) {
                            is ProbeOutcome.FaceMatched -> o.orientation
                            is ProbeOutcome.InRollDeadzone -> o.candidateOrientation
                            is ProbeOutcome.Ambiguous180 -> o.bestOrientation
                            is ProbeOutcome.DisallowedOrientation -> o.detectedOrientation
                            else -> null
                        }
                        val hasPreview = report.debugRgbaBytes != null &&
                            report.debugWidth > 0 &&
                            report.debugHeight > 0 &&
                            report.debugRgbaBytes.size == report.debugWidth * report.debugHeight * 4

                        val onClearPreview: () -> Unit = {
                            if (isFrozen) container.clearFrozenPreview()
                            container.stateMachine.clearDebugPreview()
                        }

                        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                            val availableWidth = maxWidth
                            val wideLayout = availableWidth >= 560.dp
                            if (wideLayout) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    if (hasPreview) {
                                        PreviewFramePanel(
                                            report = report,
                                            isNaturalLandscape = displayGeo.isNaturalLandscape,
                                            maxImageHeightDp = 248,
                                            onClearPreview = onClearPreview,
                                            modifier = Modifier.weight(0.95f)
                                        )
                                    }
                                    Column(
                                        modifier = Modifier.weight(1.25f),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        if (report.orientationScores.isNotEmpty()) {
                                            FourWayScoreboardTable(
                                                scores = report.orientationScores,
                                                winningOrientation = winningOrientation,
                                                isNaturalLandscape = displayGeo.isNaturalLandscape
                                            )
                                        }
                                        CompactReportDetailsGrid(
                                            report = report,
                                            isNaturalLandscape = displayGeo.isNaturalLandscape
                                        )
                                    }
                                }
                            } else {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (hasPreview && availableWidth >= 320.dp) {
                                        // Side-by-side compact portrait preview + key capture/outcome telemetry
                                        // eliminates dead black margins so 1 single screenshot captures everything!
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.Top
                                        ) {
                                            PreviewFramePanel(
                                                report = report,
                                                isNaturalLandscape = displayGeo.isNaturalLandscape,
                                                maxImageHeightDp = 196,
                                                showLegend = false,
                                                onClearPreview = onClearPreview,
                                                modifier = Modifier.weight(0.46f)
                                            )
                                            CompactReportDetailsGrid(
                                                report = report,
                                                isNaturalLandscape = displayGeo.isNaturalLandscape,
                                                singleColumn = true,
                                                modifier = Modifier.weight(0.54f)
                                            )
                                        }
                                        Text(
                                            text = "图例：翠绿=额头 · 橙=下巴 · 绿轴=正立 · 青绿=耳 · 红/蓝=双眼 · 粉=唇",
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    } else {
                                        if (hasPreview) {
                                            PreviewFramePanel(
                                                report = report,
                                                isNaturalLandscape = displayGeo.isNaturalLandscape,
                                                maxImageHeightDp = 200,
                                                onClearPreview = onClearPreview,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                        CompactReportDetailsGrid(
                                            report = report,
                                            isNaturalLandscape = displayGeo.isNaturalLandscape
                                        )
                                    }

                                    if (report.orientationScores.isNotEmpty()) {
                                        FourWayScoreboardTable(
                                            scores = report.orientationScores,
                                            winningOrientation = winningOrientation,
                                            isNaturalLandscape = displayGeo.isNaturalLandscape
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // =========================================================================
            // CARD 2: Direct Orientation Channel Test & Front-Camera Hardware
            // =========================================================================
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "直测方向通道与前摄硬件",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        if (isFoldable) {
                            TinyChip(text = "当前：${displayGeo.foldProfile.labelZh}")
                        }
                    }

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

                    SubtleDivider()

                    if (frontCameras.isEmpty()) {
                        Text(
                            text = when {
                                !permissions.loaded -> "正在读取前摄权限..."
                                !permissions.cameraGranted -> "请先允许相机权限以检测前置摄像头"
                                else -> "未发现可用前置摄像头"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            frontCameras.forEach { cam ->
                                val statusLabel = when {
                                    !isTrackingCameraAvailability -> "未监听"
                                    cam.isAvailable -> "空闲"
                                    else -> "占用"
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
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = "前摄 #${cam.id} · ${cam.sensorOrientationDeg}°",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Medium
                                        )
                                        TinyChip(
                                            text = statusLabel,
                                            containerColor = badgeContainer,
                                            contentColor = badgeText
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // =========================================================================
            // CARD 3: Permissions, Window Observer, App Rules & Recovery Trace
            // =========================================================================
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Text(
                        text = "权限、窗口与规则追踪",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )

                    val overlayGranted = permissions.overlayGranted
                    val hasActiveAppRules = settings.perAppRules.values.any { rules ->
                        if (isFoldable) rules.outer != AppRotationRule.DEFAULT || rules.inner != AppRotationRule.DEFAULT
                        else if (isTablet) rules.inner != AppRotationRule.DEFAULT
                        else rules.outer != AppRotationRule.DEFAULT
                    }
                    val overlayNeeded = (!isTablet && settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY) ||
                        hasActiveAppRules

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        TinyChip(
                            text = when {
                                overlayGranted -> "悬浮窗 ✓"
                                overlayNeeded -> "悬浮窗 ✗(必需)"
                                else -> "悬浮窗 未开(原生无需)"
                            },
                            containerColor = when {
                                overlayGranted -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                overlayNeeded -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.75f)
                                else -> MaterialTheme.colorScheme.surfaceVariant
                            },
                            contentColor = when {
                                overlayGranted -> MaterialTheme.colorScheme.onPrimaryContainer
                                overlayNeeded -> MaterialTheme.colorScheme.onErrorContainer
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        if (hyperOsPopup != null) {
                            TinyChip(
                                text = if (hyperOsPopup) "澎湃后台弹出 ✓" else "澎湃后台弹出 ✗",
                                containerColor = if (hyperOsPopup) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                } else {
                                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.75f)
                                },
                                contentColor = if (hyperOsPopup) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onErrorContainer
                                }
                            )
                        }
                        TinyChip(
                            text = if (accessibilityLive) "无障碍窗口 ✓" else "无障碍窗口 ✗",
                            containerColor = if (accessibilityLive) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            contentColor = if (accessibilityLive) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        TinyChip(text = "sw${displayGeo.smallestWidthDp.toInt()}dp", monospace = true)
                    }

                    MetricLine(
                        label = "省电联动",
                        value = powerSummary,
                        valueColor = if (isPowerSaveActive) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                    )
                    if (accessibilityLive) {
                        MetricLine(label = "前台窗口", value = lastWindowDiag)
                    }
                    DiagnosticBlock(label = "最近应用规则", value = ruleTraceDetails)
                    DiagnosticBlock(label = "自启与恢复诊断", value = recoveryTrace, monospace = false)
                }
            }

            GitHubAttributionFooter()
        }
    }
}

private fun classifyPostureTag(
    posture: LivePostureTelemetry,
    displayOrientation: ScreenOrientation
): String = when {
    posture.isFlat -> "平放桌面"
    posture.unitZ.isFinite() && posture.unitZ < -0.28f -> "卧床仰视"
    posture.proposedGravity != null &&
        posture.proposedGravity != displayOrientation &&
        posture.hasAppliedControl -> "侧躺/错向护锁"
    posture.proposedGravity != null &&
        posture.proposedGravity == displayOrientation &&
        posture.tiltFromCurrentDeg <= 18f -> "直立对正"
    posture.isMoving -> "移动中"
    else -> "倾斜手持"
}

private fun shortFallbackLabel(policy: FallbackPolicy): String = when (policy) {
    FallbackPolicy.YIELD_TO_SYSTEM -> "回退:交还系统"
    FallbackPolicy.KEEP_CURRENT -> "回退:保持原向"
    FallbackPolicy.FALLBACK_TO_GRAVITY -> "回退:跟重力"
}

private fun shortDarkModeLabel(mode: DarkEnhancementMode): String = when (mode) {
    DarkEnhancementMode.DEEP_RESCUE -> "暗光:深度"
    DarkEnhancementMode.LIGHT_BOOST_ONLY -> "暗光:轻量"
    DarkEnhancementMode.OFF -> "暗光:关闭"
}

@Composable
private fun PreviewFramePanel(
    report: ProbeReport,
    isNaturalLandscape: Boolean,
    maxImageHeightDp: Int,
    onClearPreview: () -> Unit,
    modifier: Modifier = Modifier,
    showLegend: Boolean = true
) {
    val rgba = report.debugRgbaBytes ?: return
    val imgW = report.debugWidth
    val imgH = report.debugHeight
    if (imgW <= 0 || imgH <= 0 || rgba.size != imgW * imgH * 4) return

    val bitmap = remember(rgba, imgW, imgH) {
        Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888).apply {
            copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
        }
    }
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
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

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            val previewOri = report.debugOrientation?.shortLabelForDisplay(isNaturalLandscape)
            val meta = buildString {
                append("${imgW}×${imgH}")
                if (previewOri != null && report.debugCwRotateDeg != null) {
                    append(" $previewOri/${report.debugCwRotateDeg}°")
                }
            }
            Text(
                text = meta,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Surface(
                shape = RoundedCornerShape(7.dp),
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
            ) {
                Row(
                    modifier = Modifier
                        .clickable(role = Role.Button, onClick = onClearPreview)
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = "销毁预览帧",
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(12.dp)
                    )
                    Text(
                        text = "销毁",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .heightIn(max = maxImageHeightDp.dp)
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
                                strokeWidth = 1.8.dp.toPx()
                            )
                            drawCircle(color = Color(0xFFEF4444), radius = 2.6.dp.toPx(), center = re)
                            drawCircle(color = Color(0xFF3B82F6), radius = 2.6.dp.toPx(), center = le)
                            drawCircle(color = Color(0xFFFACC15), radius = 2.2.dp.toPx(), center = nose)
                            drawCircle(color = Color(0xFFE879F9), radius = 2.2.dp.toPx(), center = rm)
                            drawCircle(color = Color(0xFFE879F9), radius = 2.2.dp.toPx(), center = lm)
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
                                strokeWidth = 1.6.dp.toPx()
                            )
                            drawCircle(color = Color(0xFF10B981), radius = 3.2.dp.toPx(), center = fh)
                            drawCircle(color = Color(0xFFF97316), radius = 3.2.dp.toPx(), center = ch)
                            drawCircle(color = Color(0xFF14B8A6), radius = 2.6.dp.toPx(), center = rEar)
                            drawCircle(color = Color(0xFF14B8A6), radius = 2.6.dp.toPx(), center = lEar)
                            drawCircle(color = Color(0xFFF43F5E), radius = 2.2.dp.toPx(), center = lip)
                        }
                    }
                }
            }
        }

        if (showLegend) {
            Text(
                text = "翠绿=额头 · 橙=下巴 · 绿轴=正立 · 青绿=耳 · 红/蓝=双眼 · 粉=唇",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun CompactReportDetailsGrid(
    report: ProbeReport,
    isNaturalLandscape: Boolean,
    modifier: Modifier = Modifier,
    singleColumn: Boolean = false
) {
    val camStr = buildString {
        append(report.displayProfile.labelZh)
        append(" #")
        append(report.cameraId.ifBlank { "?" })
        append(" · ")
        if (report.rawSensorOrientationDeg != report.sensorOrientationDeg) {
            append("${report.sensorOrientationDeg}°(原${report.rawSensorOrientationDeg}°)")
        } else {
            append("${report.sensorOrientationDeg}°")
        }
    }
    val halLabel = formatHalRotateAndCropLabel(report.halRotateAndCropMode)
    val captureMeta = buildList {
        if (report.captureWidth > 0 && report.captureHeight > 0) {
            add("${report.captureWidth}×${report.captureHeight}")
        }
        if (halLabel != null) add("HAL=$halLabel")
        if (!report.activePhysicalCameraId.isNullOrBlank() && report.activePhysicalCameraId != report.cameraId) {
            add("物#${report.activePhysicalCameraId}")
        }
    }.joinToString(" · ").ifEmpty { "--" }

    val darkStageStr = when {
        report.usedDarkRescue -> {
            val hitPrefix = if (report.outcome is ProbeOutcome.FaceMatched) "深度命中" else "深度未中(示初扫)"
            when {
                !report.darkBurstAttempted ->
                    if (report.darkRescueFrames > 0) "$hitPrefix · 单帧增强" else "$hitPrefix · 单帧中断"
                else -> buildString {
                    append(hitPrefix)
                    if (report.darkRescueFrames == 0) {
                        append(" · 补拍0帧")
                    } else {
                        append(" · ${report.darkRescueFrames}帧融合")
                    }
                    report.darkRescueExposureMs?.let { append(" ${"%.0f".format(Locale.US, it)}ms") }
                    report.darkRescueIso?.let { append(" ISO$it") }
                }
            }
        }
        report.usedLowLightBoost -> "轻量提亮"
        report.outcome is ProbeOutcome.FaceMatched -> "常规直出"
        else -> "未触发"
    }
    val lumaAndPartialStr = "Y=${"%.1f".format(Locale.US, report.meanLuma)} · " +
        if (report.usedPartialFaceExpansion) "Pass3补全✓" else "整帧直出"

    val outcomeDetail = when (val o = report.outcome) {
        is ProbeOutcome.FaceMatched ->
            "胜 ${o.orientation.shortLabelForDisplay(isNaturalLandscape)}(旋${o.cwRotateDeg}°) · 综${"%.2f".format(Locale.US, o.fusedScore)} Δ+${"%.2f".format(Locale.US, o.marginVsOpposite)} · Roll ${"%+.1f".format(Locale.US, o.residualRollDeg)}°"
        is ProbeOutcome.InRollDeadzone ->
            "死区 ${o.candidateOrientation.shortLabelForDisplay(isNaturalLandscape)}(旋${o.cwRotateDeg}°) · Roll ${"%+.1f".format(Locale.US, o.residualRollDeg)}°"
        is ProbeOutcome.Ambiguous180 ->
            "正反冲突 ${o.bestOrientation.shortLabelForDisplay(isNaturalLandscape)}(${"%.2f".format(Locale.US, o.bestFusedScore)}) vs ${o.oppositeOrientation.shortLabelForDisplay(isNaturalLandscape)}(${"%.2f".format(Locale.US, o.oppositeFusedScore)})"
        is ProbeOutcome.DisallowedOrientation ->
            "已禁方向 ${o.detectedOrientation.shortLabelForDisplay(isNaturalLandscape)} (${"%.2f".format(Locale.US, o.fusedScore)})"
        is ProbeOutcome.NoFaceFound ->
            if (o.isDark) "暗光无人脸" else "未检测到人脸"
        is ProbeOutcome.Skipped -> "跳过：${o.reason}"
        is ProbeOutcome.Failed -> "失败：${o.error}"
    }

    val items = listOf(
        "前摄 / 安装角" to camStr,
        "画幅 / HAL" to captureMeta,
        "亮度 / 补全" to lumaAndPartialStr,
        "暗光增强" to darkStageStr,
        "判定明细" to outcomeDetail
    )

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        if (singleColumn) {
            items.forEach { (k, v) ->
                CompactMetricTile(label = k, value = v, modifier = Modifier.fillMaxWidth())
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CompactMetricTile(label = items[0].first, value = items[0].second, modifier = Modifier.weight(1f))
                CompactMetricTile(label = items[1].first, value = items[1].second, modifier = Modifier.weight(1f))
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CompactMetricTile(label = items[2].first, value = items[2].second, modifier = Modifier.weight(1f))
                CompactMetricTile(label = items[3].first, value = items[3].second, modifier = Modifier.weight(1f))
            }
            CompactMetricTile(label = items[4].first, value = items[4].second, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun FourWayScoreboardTable(
    scores: List<OrientationScoreCard>,
    winningOrientation: ScreenOrientation?,
    isNaturalLandscape: Boolean
) {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "四向三模型对比得分",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "含歪头角 Roll° · 防 180° 倒置",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val minTableWidth = (318f * fontScale).dp
                val needsScroll = maxWidth < minTableWidth

                val tableContent: @Composable (Modifier) -> Unit = { tableModifier ->
                    Column(
                        modifier = tableModifier,
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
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
                                    .weight(1.42f)
                                    .padding(start = 14.dp)
                            )
                            ScoreHeaderCell("YuNet", Modifier.weight(0.75f))
                            ScoreHeaderCell("Blaze", Modifier.weight(0.75f))
                            ScoreHeaderCell("Mesh", Modifier.weight(0.95f))
                            ScoreHeaderCell("Roll", Modifier.weight(0.75f))
                            ScoreHeaderCell("综合", Modifier.weight(0.70f))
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
                            val rollStr = card.rollDeg
                                ?.takeIf { it.isFinite() }
                                ?.let { "${"%+.0f".format(Locale.US, it)}°" }
                                ?: "--"
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(7.dp),
                                color = if (isWin) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.48f)
                                } else {
                                    Color.Transparent
                                }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 4.dp, vertical = 5.dp),
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        modifier = Modifier.weight(1.42f),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier.width(12.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (isWin) {
                                                Icon(
                                                    imageVector = Icons.Default.Star,
                                                    contentDescription = "胜出方向",
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(11.dp)
                                                )
                                            }
                                        }
                                        Text(
                                            text = card.orientation.shortLabelForDisplay(isNaturalLandscape),
                                            style = MaterialTheme.typography.labelSmall,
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
                                        modifier = Modifier.weight(0.75f)
                                    )
                                    ScoreValueCell(
                                        text = "%.2f".format(Locale.US, card.blazeScore),
                                        color = rowColor,
                                        fontWeight = weight,
                                        modifier = Modifier.weight(0.75f)
                                    )
                                    ScoreValueCell(
                                        text = meshStr,
                                        color = if (meshMissing && !isWin) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            rowColor
                                        },
                                        fontWeight = weight,
                                        modifier = Modifier.weight(0.95f)
                                    )
                                    ScoreValueCell(
                                        text = rollStr,
                                        color = if (rollStr == "--" && !isWin) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            rowColor
                                        },
                                        fontWeight = weight,
                                        modifier = Modifier.weight(0.75f)
                                    )
                                    ScoreValueCell(
                                        text = "%.2f".format(Locale.US, card.fusedScore),
                                        color = rowColor,
                                        fontWeight = if (isWin) FontWeight.Bold else FontWeight.Medium,
                                        modifier = Modifier.weight(0.70f)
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
private fun CompactMetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(9.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TinyChip(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    monospace: Boolean = false,
    containerColor: Color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
    contentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(6.dp),
        color = containerColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(11.dp)
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                fontWeight = FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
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
            .padding(top = 2.dp, bottom = 10.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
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
                TinyChip(text = "GPL-3.0", monospace = true)
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClick = openRepo),
                shape = RoundedCornerShape(8.dp),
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
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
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
        style = MaterialTheme.typography.labelSmall,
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
        shape = RoundedCornerShape(9.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Box(
            modifier = Modifier
                .clickable(role = Role.Button, onClick = onClick)
                .heightIn(min = 36.dp)
                .padding(horizontal = 8.dp, vertical = 6.dp),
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
            horizontalArrangement = Arrangement.spacedBy(10.dp),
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
        shape = RoundedCornerShape(9.dp),
        color = containerColor
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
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
