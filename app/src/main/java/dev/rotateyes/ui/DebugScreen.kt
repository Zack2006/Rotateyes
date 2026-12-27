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
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.app.AppContainer
import dev.rotateyes.camera.formatHalRotateAndCropLabel
import dev.rotateyes.core.display.AdaptiveContentPolicy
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

/**
 * First-principles, zero-layout-shift diagnostic cockpit:
 * - Every live readout owns a fixed-slot, fixed-height, single-line tabular cell so streaming
 *   sensor/state changes never cause wrapping, popping chips, or vertical layout jitter.
 * - Deduplicates repeated orientation/sensor fields across cards: primary cockpit captures 100%
 *   of visual + posture + system-state evidence in one clean screenshot; verbose logs and channel
 *   tools sit cleanly below the fold.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DebugDiagnosticScreen(
    modifier: Modifier,
    container: AppContainer,
    permissions: PermissionSnapshot,
    onRefreshPermissions: () -> Unit,
    onRequestCamera: () -> Unit
) {
    val frozenSnapshot = container.frozenDiagnostic.collectAsStateWithLifecycle().value
    val liveState by container.stateMachine.state.collectAsStateWithLifecycle()
    val settings by container.settings.collectAsStateWithLifecycle()
    val powerState by container.effectivePowerSaveState.collectAsStateWithLifecycle()
    val currentOrientation = frozenSnapshot?.currentOrientation
        ?: container.stateMachine.currentOrientation.collectAsStateWithLifecycle().value
    val activeOverride = frozenSnapshot?.activeOverride
        ?: container.stateMachine.activeForegroundOverride.collectAsStateWithLifecycle().value
    val passThroughActive = frozenSnapshot?.passThroughActive
        ?: container.stateMachine.isGravityPassThroughActive.collectAsStateWithLifecycle().value
    val report = if (frozenSnapshot != null) frozenSnapshot.report
        else container.stateMachine.lastReport.collectAsStateWithLifecycle().value
    val accessibilityLive = frozenSnapshot?.accessibilityLive
        ?: LauncherGuardAccessibilityService.isRunning.collectAsStateWithLifecycle().value
    val a11yPowerMode = frozenSnapshot?.powerEfficiency?.a11yMode
        ?: LauncherGuardAccessibilityService.powerMode.collectAsStateWithLifecycle().value
    val lastWindowDiag = frozenSnapshot?.lastWindowDiag
        ?: LauncherGuardAccessibilityService.lastWindowDiagnostic.collectAsStateWithLifecycle().value
    val recoveryTrace = frozenSnapshot?.recoveryTrace ?: container.recoveryTrace.collectAsStateWithLifecycle().value
    val ruleTraceDetails = frozenSnapshot?.ruleTraceDetails
        ?: container.ruleTrace.collectAsStateWithLifecycle().value.details
    val capturingDebug by container.stateMachine.isDebugCaptureRunning.collectAsStateWithLifecycle()
    val busy = capturingDebug || liveState == ServiceState.CAPTURING || liveState == ServiceState.INFERRING
    val isFrozen = frozenSnapshot != null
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

    val serviceState = frozenSnapshot?.serviceState ?: liveState
    val frontCameras = frozenSnapshot?.frontCameras
        ?: rememberFrontCameras(container, permissions, configuration to diagRefreshTick)
    val displayGeo = frozenSnapshot?.displayGeometry ?: remember(
        configuration, currentOrientation, report?.timestampMs, diagRefreshTick
    ) { container.currentDisplayGeometry() }
    val formFactor = frozenSnapshot?.formFactor ?: remember(displayGeo, diagRefreshTick) {
        container.currentDeviceFormFactor(displayGeo)
    }
    val isTrackingCameraAvailability = frozenSnapshot?.cameraTracking ?: remember(liveState, diagRefreshTick) {
        container.cameraAvailabilityTracker.isTrackingAvailability
    }

    // Only the HUD and sensor details read these states. Equal readings leave the entire
    // composition idle. The observer stops when the page is frozen or not visible.
    var livePosture by remember(container) { mutableStateOf(container.stateMachine.currentLivePostureTelemetry()) }
    var livePower by remember(container) { mutableStateOf(container.currentPowerEfficiencySnapshot()) }
    var liveSensorDiag by remember(container) { mutableStateOf(container.currentSensorDiagnosticSummary()) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(
        owner, isFrozen, serviceState, activeOverride, currentOrientation,
        a11yPowerMode, report?.timestampMs, diagRefreshTick, capturingDebug
    ) {
        if (isFrozen) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                livePosture = container.stateMachine.currentLivePostureTelemetry()
                livePower = container.currentPowerEfficiencySnapshot()
                liveSensorDiag = container.currentSensorDiagnosticSummary()
                // No time-varying readings remain once the stopped session releases its models.
                if (serviceState == ServiceState.STOPPED && !capturingDebug && !livePower.modelsResident) {
                    return@repeatOnLifecycle
                }
                delay(450L)
            }
        }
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
        isFrozen,
        configuration,
        currentOrientation,
        activeOverride,
        report?.timestampMs,
        diagRefreshTick,
        passThroughActive
    ) {
        if (isFrozen) return@LaunchedEffect
        val (snap, backend) = withContext(Dispatchers.IO) {
            container.readSystemRotationSnapshot() to container.currentActiveBackendLabel()
        }
        liveSysRotSnapshot = snap
        liveBackendLabel = backend
    }
    val livePowerSummary = when {
        !powerState.isSystemPowerSaveMode ->
            "未开启系统省电 · 策略：${settings.powerSaveModePolicy.shortLabel}"
        powerState.isPausedByPowerSave ->
            "系统省电生效中 · 已暂停全局（原：${settings.sensitivityProfile.shortLabel}）"
        powerState.isDowngradedToEcoByPowerSave ->
            "系统省电生效中 · 临时1档能效（原：${settings.sensitivityProfile.shortLabel}）"
        else ->
            "系统省电生效中 · ${settings.powerSaveModePolicy.shortLabel}"
    }

    val sysRotSnapshot = frozenSnapshot?.sysRotSnapshot ?: liveSysRotSnapshot
    val backendLabel = frozenSnapshot?.backendLabel ?: liveBackendLabel
    val powerSummary = frozenSnapshot?.powerSummary ?: livePowerSummary
    val isPowerSaveActive = frozenSnapshot?.isPowerSaveActive ?: powerState.isSystemPowerSaveMode
    val isFoldable = formFactor == DeviceFormFactor.FOLDABLE
    val isTablet = formFactor == DeviceFormFactor.TABLET
    val hyperOsPopup = if (frozenSnapshot != null) frozenSnapshot.backgroundPopupAllowed
        else permissions.hyperOsBackgroundPopupAllowed
    val cameraPermission = if (frozenSnapshot != null) frozenSnapshot.cameraPermission
        else permissions.cameraGranted.takeIf { permissions.loaded }
    val overlayGranted = frozenSnapshot?.overlayGranted ?: permissions.overlayGranted
    val overlayNeeded = frozenSnapshot?.overlayNeeded ?: remember(isFoldable, isTablet, settings) {
        (!isTablet && settings.outerRotationEngine == OuterRotationEngine.OVERLAY_APP_ONLY) ||
            settings.perAppRules.values.any { rules ->
                if (isFoldable) rules.outer != AppRotationRule.DEFAULT || rules.inner != AppRotationRule.DEFAULT
                else if (isTablet) rules.inner != AppRotationRule.DEFAULT
                else rules.outer != AppRotationRule.DEFAULT
            }
    }

    val captureFreezeSnapshot: () -> Unit = {
        val nowLabel = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val freshPosture = container.stateMachine.currentLivePostureTelemetry()
        val freshGeo = container.currentDisplayGeometry()
        container.freezeDiagnostics(
            AppContainer.FrozenDiagnosticSnapshot(
                frozenAtLabel = nowLabel,
                serviceState = liveState,
                currentOrientation = currentOrientation,
                displayGeometry = freshGeo,
                formFactor = container.currentDeviceFormFactor(freshGeo),
                sysRotSnapshot = liveSysRotSnapshot,
                backendLabel = liveBackendLabel,
                passThroughActive = passThroughActive,
                activeOverride = activeOverride,
                postureTelemetry = freshPosture,
                sensorDiag = container.currentSensorDiagnosticSummary(),
                sceneTag = classifyPostureShort(freshPosture, freshGeo.currentOrientation),
                powerSummary = livePowerSummary,
                isPowerSaveActive = powerState.isSystemPowerSaveMode,
                accessibilityLive = accessibilityLive,
                lastWindowDiag = lastWindowDiag,
                ruleTraceDetails = ruleTraceDetails,
                powerEfficiency = container.currentPowerEfficiencySnapshot(),
                recoveryTrace = recoveryTrace,
                frontCameras = frontCameras,
                cameraTracking = isTrackingCameraAvailability,
                cameraPermission = cameraPermission,
                overlayGranted = overlayGranted,
                overlayNeeded = overlayNeeded,
                backgroundPopupAllowed = hyperOsPopup,
                report = report
            )
        )
    }

    val cardShape = RoundedCornerShape(16.dp)
    val cardColors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    )

    val actionBarBlock: @Composable () -> Unit = {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth.value < 276f * LocalDensity.current.fontScale
            val captureButton: @Composable (Modifier) -> Unit = { btnModifier ->
                if (!permissions.cameraGranted) {
                    Button(
                        onClick = onRequestCamera,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = btnModifier.heightIn(min = 48.dp)
                    ) {
                        Text(
                            text = "先授予相机权限",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    Button(
                        onClick = {
                            container.stateMachine.clearDebugPreview()
                            container.runDebugCapture()
                        },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = btnModifier.heightIn(min = 48.dp)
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
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            val freezeButton: @Composable (Modifier) -> Unit = { btnModifier ->
                Surface(
                    modifier = btnModifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(22.dp),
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
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 12.dp),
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
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (stacked) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    captureButton(Modifier.fillMaxWidth())
                    freezeButton(Modifier.fillMaxWidth())
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    captureButton(Modifier.weight(1.25f))
                    freezeButton(Modifier.weight(1f))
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
                    text = "已冻结 ${frozenSnapshot!!.frozenAtLabel} 快照 · 旋转屏幕保留，切页 / 退后台 / 锁屏或重拍自动清空",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
        }
    }

    val postureAndPowerHudCard: @Composable () -> Unit = {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = cardShape,
            colors = cardColors
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                // Keep refresh reachable when larger fonts compete with the section title.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 36.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "实时姿态与能效",
                        modifier = Modifier.weight(1f),
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                    StatusBadge(
                        text = if (isFrozen) "冻结 ${frozenSnapshot!!.frozenAtLabel}" else serviceState.labelZh,
                        monospace = isFrozen,
                        containerColor = if (isFrozen) {
                            MaterialTheme.colorScheme.tertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                        },
                        contentColor = if (isFrozen) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        }
                    )
                    if (!isFrozen) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .clickable(role = Role.Button) {
                                    onRefreshPermissions()
                                    diagRefreshTick++
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Text(
                                        text = "刷新",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    } else {
                        Text(
                            text = "只读快照",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                val posture = frozenSnapshot?.postureTelemetry ?: livePosture
                val powerEff = frozenSnapshot?.powerEfficiency ?: livePower
                val screenShort = compactOriLabel(displayGeo.currentOrientation, displayGeo.isNaturalLandscape)
                val gravityShort = if (posture.isFlat) {
                    "平放"
                } else {
                    posture.proposedGravity?.let { compactOriLabel(it, displayGeo.isNaturalLandscape) } ?: "--"
                }
                val tiltHeadingText = if (posture.isFlat) {
                    "平放桌面"
                } else {
                    val tilt = "%2.0f°".format(Locale.US, posture.tiltFromCurrentDeg)
                    val ccw = if (posture.gravityCcwDeg.isFinite()) "%03d°".format(Locale.US, posture.gravityCcwDeg.toInt()) else "---°"
                    "偏$tilt · $ccw"
                }
                val postureScene = frozenSnapshot?.sceneTag ?: classifyPostureShort(posture, displayGeo.currentOrientation)
                val pitchShortText = "uZ${"%+.2f".format(Locale.US, posture.unitZ)} · $postureScene"

                // Row 2 of Fixed 3x3 HUD: System Settings & Control/Guard Status
                val controlSlot: Triple<String, Color, Color> = when {
                    activeOverride != EffectiveForegroundOverride.None -> Triple(
                        shortOverrideLabel(activeOverride, displayGeo.isNaturalLandscape),
                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
                        MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    passThroughActive -> Triple(
                        "同向放行",
                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
                        MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    posture.hasAppliedControl -> Triple(
                        "人脸护锁",
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                        MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    serviceState == ServiceState.STOPPED -> Triple(
                        "服务未开",
                        MaterialTheme.colorScheme.surface,
                        MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    else -> Triple(
                        "系统托管",
                        MaterialTheme.colorScheme.surface,
                        MaterialTheme.colorScheme.onSurface
                    )
                }

                val guardSlot: Triple<String, Color, Color> = when {
                    posture.uprightRescueTarget != null -> Triple(
                        "自救 ${"%.1f".format(Locale.US, posture.uprightRescueElapsedMs / 1000f)}s",
                        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.85f),
                        MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    posture.inDarkBackoff -> Triple(
                        "退避 ${"%.1f".format(Locale.US, posture.darkBackoffRemainingMs / 1000f)}s",
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                        MaterialTheme.colorScheme.onErrorContainer
                    )
                    posture.lowConfidenceRescueArmed -> Triple(
                        "自救待命",
                        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.70f),
                        MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    isPowerSaveActive -> Triple(
                        "省电联动",
                        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.70f),
                        MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    else -> Triple(
                        "正常待机",
                        MaterialTheme.colorScheme.surface,
                        MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                val writeMark = if (sysRotSnapshot.canWrite) "写✓" else "写✗"
                val sysRotValue = "A=${sysRotSnapshot.accelerometerRotation ?: "?"} · U=${sysRotSnapshot.userRotation ?: "?"}"

                // Row 3 of Fixed 3x3 HUD: Live OEM Power Efficiency (Sensor Hub L1/L2, Camera Opens, A11y/ML)
                val sensorTierValue = when (powerEff.sensorTier) {
                    dev.rotateyes.sensor.SensorPowerTier.L1_ACCEL_CRUISE ->
                        "L1休眠 ${powerEff.l1CruisePercent}%"
                    dev.rotateyes.sensor.SensorPowerTier.L2_ACTIVE_6DOF ->
                        "L2全速 ${powerEff.l1CruisePercent}%"
                    dev.rotateyes.sensor.SensorPowerTier.OFF ->
                        if (serviceState == ServiceState.STOPPED) "未启动" else "暂停断传"
                }
                val sensorTierBg = when (powerEff.sensorTier) {
                    dev.rotateyes.sensor.SensorPowerTier.L1_ACCEL_CRUISE ->
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                    else -> MaterialTheme.colorScheme.surface
                }
                val sensorTierFg = when (powerEff.sensorTier) {
                    dev.rotateyes.sensor.SensorPowerTier.L1_ACCEL_CRUISE ->
                        MaterialTheme.colorScheme.onPrimaryContainer
                    dev.rotateyes.sensor.SensorPowerTier.OFF ->
                        MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.onSurface
                }
                val camOpensValue = "${powerEff.sessionCameraOpens}次 · 补${powerEff.sessionDarkBursts}"
                val a11yMlValue = "${powerEff.a11yMode.shortLabelZh} · ${if (powerEff.modelsResident) "热" else "释"}"

                val defaultBg = MaterialTheme.colorScheme.surface
                val defaultFg = MaterialTheme.colorScheme.onSurface
                val hudCells = listOf(
                    HudCellSpec(
                        label = "屏幕 / 重力",
                        value = "$screenShort / $gravityShort",
                        containerColor = defaultBg,
                        valueColor = if (!posture.isFlat && posture.proposedGravity != null && posture.proposedGravity != displayGeo.currentOrientation) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            defaultFg
                        }
                    ),
                    HudCellSpec("偏角 / 航向", tiltHeadingText, defaultBg, defaultFg),
                    HudCellSpec("俯仰 / 姿态", pitchShortText, defaultBg, defaultFg),
                    HudCellSpec(
                        label = "系统 ($writeMark)",
                        value = sysRotValue,
                        containerColor = defaultBg,
                        valueColor = if (sysRotSnapshot.canWrite) defaultFg else MaterialTheme.colorScheme.error
                    ),
                    HudCellSpec("控制状态", controlSlot.first, controlSlot.second, controlSlot.third),
                    HudCellSpec("护锁 / 兜底", guardSlot.first, guardSlot.second, guardSlot.third),
                    HudCellSpec("传感 / 休眠占比", sensorTierValue, sensorTierBg, sensorTierFg),
                    HudCellSpec("本次自动开镜", camOpensValue, defaultBg, defaultFg),
                    HudCellSpec("无障碍 / 模型", a11yMlValue, defaultBg, defaultFg)
                )

                // Deterministic equal-width Row chunks guarantee zero row-wrap jitter as live telemetry
                // strings change length (unlike FlowRow weighted items which wrap on untruncated intrinsics).
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val columns = AdaptiveContentPolicy.diagnosticColumns(maxWidth.value, LocalDensity.current.fontScale)
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        hudCells.chunked(columns).forEach { rowCells ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                rowCells.forEach { cell ->
                                    FixedHudCell(
                                        label = cell.label,
                                        value = cell.value,
                                        containerColor = cell.containerColor,
                                        valueColor = cell.valueColor,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                repeat(columns - rowCells.size) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }

                // Row 4: Fixed single-line static device & policy summary (never wraps)
                val staticSummary = buildString {
                    append(formFactor.labelZh)
                    if (isFoldable) append(displayGeo.foldProfile.labelZh)
                    append(if (displayGeo.isNaturalLandscape) "(自然横)" else "(自然竖)")
                    append(" ${displayGeo.widthPx}×${displayGeo.heightPx}")
                    append(" · ${posture.sensitivityProfile.level}档${posture.sensitivityProfile.shortLabel}")
                    append(" · ${shortFallbackLabel(posture.fallbackPolicy)}")
                    append(" · ${shortDarkModeLabel(posture.darkEnhancementMode)}")
                    if (currentOrientation != displayGeo.currentOrientation) {
                        append(" · FSM=${compactOriLabel(currentOrientation, displayGeo.isNaturalLandscape)}")
                    }
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f)
                ) {
                    Text(
                        text = staticSummary,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }

    val visualProbeCard: @Composable () -> Unit = {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = cardShape,
            colors = cardColors
        ) {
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
                        text = "最近识别与四向仲裁",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.weight(1f)
                    )
                    if (report != null) {
                        val timeStr = remember(report.timestampMs) {
                            SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(report.timestampMs))
                        }
                        val latencyStr = buildString {
                            append(timeStr)
                            append(" · ")
                            report.probeElapsedMs?.let { append("总${it}/") }
                            append("拍${report.captureMs}/推${report.inferMs}ms")
                        }
                        Text(
                            text = latencyStr,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                if (report == null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface
                    ) {
                        Text(
                            text = "尚无抓拍记录。点击「立即诊断抓拍」（只读预览，不改变屏幕方向）或转动手机触发一次识别，此处将显示画面、参数与四向三模型得分。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                } else {
                    val isFailedOutcome = report.outcome is ProbeOutcome.Failed
                    val isMatchedOutcome = report.outcome is ProbeOutcome.FaceMatched
                    val bannerBg = when {
                        isFailedOutcome -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
                        isMatchedOutcome -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.58f)
                        else -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.58f)
                    }
                    val bannerAccent = when {
                        isFailedOutcome -> MaterialTheme.colorScheme.error
                        isMatchedOutcome -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSecondaryContainer
                    }

                    val verdictSubline = buildString {
                        append(report.triggerReason.labelZh)
                        append(" · ")
                        append(compactOriLabel(report.previousOrientation, displayGeo.isNaturalLandscape))
                        append("→")
                        append(compactOriLabel(report.appliedOrientation, displayGeo.isNaturalLandscape))
                        if (report.yieldedToSystem) append("(交还)")
                        append(" · Y=${"%.1f".format(Locale.US, report.meanLuma)}")
                        append(" · ${report.totalPasses}轮")
                        if (report.usedPartialFaceExpansion) append(" · Pass3")
                    }

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = bannerBg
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
                                },
                                minLines = 2,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = verdictSubline,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                                fontFamily = FontFamily.Monospace,
                                color = bannerAccent.copy(alpha = 0.92f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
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
                    val hasPreview = hasPreviewPixels(report.debugRgbaBytes, report.debugWidth, report.debugHeight)

                    val onClearPreview: () -> Unit = {
                        if (isFrozen) container.clearFrozenPreview()
                        container.stateMachine.clearDebugPreview()
                    }

                    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                        val availableWidth = maxWidth
                        val wideCardLayout = availableWidth >= 540.dp
                        if (wideCardLayout) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                if (hasPreview) {
                                    Column(
                                        modifier = Modifier.weight(0.42f),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        FixedPreviewBox(
                                            report = report,
                                            boxHeight = 224.dp,
                                            onClearPreview = onClearPreview,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        LandmarkLegendLine()
                                    }
                                }
                                Column(
                                    modifier = Modifier.weight(0.58f),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (report.orientationScores.isNotEmpty()) {
                                        FourWayScoreboardTable(
                                            scores = report.orientationScores,
                                            winningOrientation = winningOrientation,
                                            isNaturalLandscape = displayGeo.isNaturalLandscape
                                        )
                                    }
                                    SwissSpecTable(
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
                                if (hasPreview && availableWidth >= 300.dp) {
                                    // Flush 168dp preview + 5x33dp Swiss spec table: pixel-exact alignment, zero jitter!
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.Top
                                    ) {
                                        FixedPreviewBox(
                                            report = report,
                                            boxHeight = 168.dp,
                                            onClearPreview = onClearPreview,
                                            modifier = Modifier.weight(0.42f)
                                        )
                                        SwissSpecTable(
                                            report = report,
                                            isNaturalLandscape = displayGeo.isNaturalLandscape,
                                            rowHeight = 33.dp,
                                            modifier = Modifier.weight(0.58f)
                                        )
                                    }
                                    LandmarkLegendLine()
                                } else {
                                    if (hasPreview) {
                                        FixedPreviewBox(
                                            report = report,
                                            boxHeight = 180.dp,
                                            onClearPreview = onClearPreview,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        LandmarkLegendLine()
                                    }
                                    SwissSpecTable(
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
    }

    val directChannelAndCameraCard: @Composable () -> Unit = {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = cardShape,
            colors = cardColors
        ) {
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
                        StatusBadge(text = "当前：${displayGeo.foldProfile.labelZh}")
                    }
                }

                DirectOrientationControls(
                    currentOrientation = displayGeo.currentOrientation,
                    onSelectOrientation = { target ->
                        container.applyDiagnosticOrientation(target)
                        if (!isFrozen) scheduleDiagRefresh(350L)
                    },
                    onYield = {
                        container.yieldDiagnosticRotation()
                        if (!isFrozen) scheduleDiagRefresh(250L)
                    }
                )

                SubtleDivider()

                if (frontCameras.isEmpty()) {
                    Text(
                        text = when {
                            cameraPermission == null -> "正在读取前摄权限..."
                            !cameraPermission -> "请先允许相机权限以检测前置摄像头"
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
                            val badgeBg = when {
                                !isTrackingCameraAvailability -> MaterialTheme.colorScheme.surfaceVariant
                                cam.isAvailable -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                                else -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.75f)
                            }
                            val badgeFg = when {
                                !isTrackingCameraAvailability -> MaterialTheme.colorScheme.onSurfaceVariant
                                cam.isAvailable -> MaterialTheme.colorScheme.onPrimaryContainer
                                else -> MaterialTheme.colorScheme.onErrorContainer
                            }
                            Surface(
                                shape = RoundedCornerShape(9.dp),
                                color = MaterialTheme.colorScheme.surface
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
                                    StatusBadge(
                                        text = statusLabel,
                                        containerColor = badgeBg,
                                        contentColor = badgeFg
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val tracesAndPermissionsCard: @Composable () -> Unit = {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = cardShape,
            colors = cardColors
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Text(
                    text = "通道、权限与原始追踪",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface
                ) {
                    Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
                        FlatKeyValueRow("接管通道", backendLabel)
                        SubtleDivider()
                        FlatKeyValueRow(
                            label = "悬浮窗权限",
                            value = when {
                                overlayGranted -> "已允许"
                                overlayNeeded -> "未允许（规则/强锁必需）"
                                else -> "未允许（原生通道无需）"
                            },
                            valueColor = when {
                                overlayGranted -> MaterialTheme.colorScheme.onSurface
                                overlayNeeded -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        if (hyperOsPopup != null) {
                            SubtleDivider()
                            FlatKeyValueRow(
                                label = "澎湃后台弹出",
                                value = if (hyperOsPopup) "已允许" else "未允许（重启无法静默拉起）",
                                valueColor = if (hyperOsPopup) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.error
                                }
                            )
                        }
                        SubtleDivider()
                        FlatKeyValueRow(
                            label = "无障碍窗口",
                            value = if (accessibilityLive) "${a11yPowerMode.shortLabelZh} · $lastWindowDiag" else "未开启"
                        )
                        SubtleDivider()
                        FlatKeyValueRow(
                            label = "省电联动",
                            value = powerSummary,
                            valueColor = if (isPowerSaveActive) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                    }
                }

                DiagnosticBlock(label = "传感流与休眠明细", value = frozenSnapshot?.sensorDiag ?: liveSensorDiag)
                DiagnosticBlock(label = "最近应用规则", value = ruleTraceDetails)
                DiagnosticBlock(label = "自启与恢复诊断", value = recoveryTrace, monospace = false)
            }
        }
    }

    val scroll = rememberScrollState()
    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        val twoPaneCockpit = maxWidth >= 680.dp
        if (twoPaneCockpit) {
            Column(
                modifier = Modifier
                    .widthIn(max = 1160.dp)
                    .fillMaxSize()
                    .verticalScroll(scroll)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Column(
                        modifier = Modifier.weight(0.46f),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        actionBarBlock()
                        postureAndPowerHudCard()
                        directChannelAndCameraCard()
                    }
                    Column(
                        modifier = Modifier.weight(0.54f),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        visualProbeCard()
                        tracesAndPermissionsCard()
                        GitHubAttributionFooter()
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .widthIn(max = 720.dp)
                    .fillMaxSize()
                    .verticalScroll(scroll)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                actionBarBlock()
                postureAndPowerHudCard()
                visualProbeCard()
                directChannelAndCameraCard()
                tracesAndPermissionsCard()
                GitHubAttributionFooter()
            }
        }
    }
}

private fun compactOriLabel(ori: ScreenOrientation, isNaturalLandscape: Boolean): String = if (!isNaturalLandscape) {
    when (ori) {
        ScreenOrientation.PORTRAIT -> "竖0°"
        ScreenOrientation.LANDSCAPE -> "左横90°"
        ScreenOrientation.REVERSE_PORTRAIT -> "倒180°"
        ScreenOrientation.REVERSE_LANDSCAPE -> "右横270°"
    }
} else {
    when (ori) {
        ScreenOrientation.PORTRAIT -> "横0°"
        ScreenOrientation.LANDSCAPE -> "竖90°"
        ScreenOrientation.REVERSE_PORTRAIT -> "反横180°"
        ScreenOrientation.REVERSE_LANDSCAPE -> "竖270°"
    }
}

private fun classifyPostureShort(
    posture: LivePostureTelemetry,
    displayOrientation: ScreenOrientation
): String = when {
    posture.isFlat -> "平放"
    posture.unitZ.isFinite() && posture.unitZ < -0.28f -> "卧床"
    posture.proposedGravity != null &&
        posture.proposedGravity != displayOrientation &&
        posture.hasAppliedControl -> "侧躺"
    posture.proposedGravity != null &&
        posture.proposedGravity == displayOrientation &&
        posture.tiltFromCurrentDeg <= 18f -> "直立"
    posture.isMoving -> "移动"
    else -> "倾斜"
}

private fun shortOverrideLabel(
    override: EffectiveForegroundOverride,
    isNaturalLandscape: Boolean
): String = when (override) {
    EffectiveForegroundOverride.None -> ""
    EffectiveForegroundOverride.LauncherWithdrawOverlayOnly -> "桌面连贯"
    EffectiveForegroundOverride.LauncherNaturalLock -> "桌面锁0°"
    EffectiveForegroundOverride.SystemNative -> "按应用待命"
    EffectiveForegroundOverride.ForceSystemControl -> "依系统控制"
    EffectiveForegroundOverride.ForceSystemAutoRotate -> "依重力传感"
    EffectiveForegroundOverride.LockCurrent -> "规则锁当前"
    is EffectiveForegroundOverride.ForceFixed -> "固定${compactOriLabel(override.orientation, isNaturalLandscape)}"
}

private fun shortFallbackLabel(policy: FallbackPolicy): String = when (policy) {
    FallbackPolicy.YIELD_TO_SYSTEM -> "交还系统"
    FallbackPolicy.KEEP_CURRENT -> "保持原向"
    FallbackPolicy.FALLBACK_TO_GRAVITY -> "跟随重力"
}

private fun shortDarkModeLabel(mode: DarkEnhancementMode): String = when (mode) {
    DarkEnhancementMode.DEEP_RESCUE -> "暗光深度"
    DarkEnhancementMode.LIGHT_BOOST_ONLY -> "暗光轻量"
    DarkEnhancementMode.OFF -> "暗光关闭"
}

private data class HudCellSpec(
    val label: String,
    val value: String,
    val containerColor: Color,
    val valueColor: Color
)

@Composable
private fun FixedHudCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    valueColor: Color = MaterialTheme.colorScheme.onSurface
) {
    // Convert the actual line height through Density (non-linear on Android 14+).
    val lineHeight = MaterialTheme.typography.labelSmall.lineHeight
    val slotHeight = with(LocalDensity.current) { maxOf(44.dp, lineHeight.toDp() * 2 + 10.dp) }
    Surface(
        modifier = modifier.height(slotHeight),
        shape = RoundedCornerShape(10.dp),
        color = containerColor
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 7.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = valueColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun hasPreviewPixels(bytes: ByteArray?, width: Int, height: Int): Boolean =
    bytes != null && width > 0 && height > 0 && width.toLong() * height * 4 == bytes.size.toLong()

/** A render copy may be abandoned before a lifecycle observer is installed. */
private class PreviewPixels(width: Int, height: Int, rgba: ByteArray) : RememberObserver {
    private val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private var cleared = false
    val image = try {
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
        bitmap.asImageBitmap()
    } catch (failure: Throwable) {
        clear()
        throw failure
    }

    fun clear() {
        if (cleared) return
        bitmap.eraseColor(android.graphics.Color.TRANSPARENT)
        cleared = true
    }

    override fun onRemembered() = Unit
    override fun onForgotten() = clear()
    override fun onAbandoned() = clear()
}

@Composable
private fun FixedPreviewBox(
    report: ProbeReport,
    boxHeight: Dp,
    onClearPreview: () -> Unit,
    modifier: Modifier = Modifier
) {
    val rgba = report.debugRgbaBytes ?: return
    val imgW = report.debugWidth
    val imgH = report.debugHeight
    if (!hasPreviewPixels(rgba, imgW, imgH)) return

    val pixels = remember(rgba, imgW, imgH) { PreviewPixels(imgW, imgH, rgba) }
    LifecycleStartEffect(pixels) {
        onStopOrDispose { pixels.clear() }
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

    Box(
        modifier = modifier
            .height(boxHeight)
            .clip(RoundedCornerShape(10.dp))
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(vertical = 2.dp),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier.aspectRatio(imgW.toFloat() / imgH.toFloat()),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    bitmap = pixels.image,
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
                            drawCircle(color = Color(0xFFEF4444), radius = 2.5.dp.toPx(), center = re)
                            drawCircle(color = Color(0xFF3B82F6), radius = 2.5.dp.toPx(), center = le)
                            drawCircle(color = Color(0xFFFACC15), radius = 2.1.dp.toPx(), center = nose)
                            drawCircle(color = Color(0xFFE879F9), radius = 2.1.dp.toPx(), center = rm)
                            drawCircle(color = Color(0xFFE879F9), radius = 2.1.dp.toPx(), center = lm)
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
                            drawCircle(color = Color(0xFF10B981), radius = 3.0.dp.toPx(), center = fh)
                            drawCircle(color = Color(0xFFF97316), radius = 3.0.dp.toPx(), center = ch)
                            drawCircle(color = Color(0xFF14B8A6), radius = 2.4.dp.toPx(), center = rEar)
                            drawCircle(color = Color(0xFF14B8A6), radius = 2.4.dp.toPx(), center = lEar)
                            drawCircle(color = Color(0xFFF43F5E), radius = 2.1.dp.toPx(), center = lip)
                        }
                    }
                }
            }
        }

        // Top-right translucent delete pill (clean tap target, never shifts layout)
        Surface(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(5.dp),
            shape = RoundedCornerShape(7.dp),
            color = Color.Black.copy(alpha = 0.62f)
        ) {
            Row(
                modifier = Modifier
                    .clickable(role = Role.Button, onClick = onClearPreview)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = "销毁预览帧",
                    tint = Color(0xFFFCA5A5),
                    modifier = Modifier.size(12.dp)
                )
                Text(
                    text = "销毁",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = Color.White,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        // Bottom-left compact frame dimension badge
        Surface(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(5.dp),
            shape = RoundedCornerShape(6.dp),
            color = Color.Black.copy(alpha = 0.62f)
        ) {
            val badgeText = buildString {
                append("${imgW}×${imgH}")
                report.debugCwRotateDeg?.let { append(" · ${it}°") }
            }
            Text(
                text = badgeText,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                fontFamily = FontFamily.Monospace,
                color = Color.White.copy(alpha = 0.92f),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
            )
        }
    }
}

@Composable
private fun LandmarkLegendLine() {
    Text(
        text = "图例：绿框=人脸 · 绿轴=额→下巴 · 红/蓝=双眼 · 青=耳 · 粉=唇",
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun SwissSpecTable(
    report: ProbeReport,
    isNaturalLandscape: Boolean,
    modifier: Modifier = Modifier,
    rowHeight: Dp = 31.dp
) {
    val viewStr = buildString {
        val ori = report.debugOrientation
        if (ori != null) {
            append(compactOriLabel(ori, isNaturalLandscape))
            report.debugCwRotateDeg?.let { append(" (旋${it}°)") }
        } else {
            append("--")
        }
    }
    val camStr = buildString {
        append(report.displayProfile.labelZh)
        append("#")
        append(report.cameraId.ifBlank { "?" })
        append(" ")
        if (report.rawSensorOrientationDeg != report.sensorOrientationDeg) {
            append("${report.sensorOrientationDeg}°(原${report.rawSensorOrientationDeg}°)")
        } else {
            append("${report.sensorOrientationDeg}°")
        }
    }
    val halLabel = formatHalRotateAndCropLabel(report.halRotateAndCropMode)
    val frameHalStr = buildList {
        if (report.captureWidth > 0 && report.captureHeight > 0) {
            add("${report.captureWidth}×${report.captureHeight}")
        }
        if (halLabel != null) add("HAL=$halLabel")
        if (!report.activePhysicalCameraId.isNullOrBlank() && report.activePhysicalCameraId != report.cameraId) {
            add("物#${report.activePhysicalCameraId}")
        }
    }.joinToString(" ").ifEmpty { "--" }

    val darkStageStr = when {
        report.usedDarkRescue -> {
            val hit = if (report.outcome is ProbeOutcome.FaceMatched) "深度命中" else "深度未中(初扫)"
            when {
                !report.darkBurstAttempted -> if (report.darkRescueFrames > 0) "$hit·单帧" else "$hit·中断"
                report.darkRescueFrames == 0 -> "$hit·0帧"
                else -> buildString {
                    append("$hit·${report.darkRescueFrames}帧")
                    report.darkRescueIso?.let { append(" ISO$it") }
                }
            }
        }
        report.usedLowLightBoost -> "轻量提亮"
        report.outcome is ProbeOutcome.FaceMatched -> "常规直出"
        else -> "未触发"
    }

    val outcomeStr = when (val o = report.outcome) {
        is ProbeOutcome.FaceMatched ->
            "综${"%.2f".format(Locale.US, o.fusedScore)} Δ+${"%.2f".format(Locale.US, o.marginVsOpposite)} R${"%+.0f".format(Locale.US, o.residualRollDeg)}°"
        is ProbeOutcome.InRollDeadzone ->
            "死区 ${compactOriLabel(o.candidateOrientation, isNaturalLandscape)} R${"%+.0f".format(Locale.US, o.residualRollDeg)}°"
        is ProbeOutcome.Ambiguous180 ->
            "冲突 ${"%.2f".format(Locale.US, o.bestFusedScore)}/${"%.2f".format(Locale.US, o.oppositeFusedScore)}"
        is ProbeOutcome.DisallowedOrientation ->
            "禁 ${compactOriLabel(o.detectedOrientation, isNaturalLandscape)} (${"%.2f".format(Locale.US, o.fusedScore)})"
        is ProbeOutcome.NoFaceFound -> if (o.isDark) "暗光无人脸" else "未检出人脸"
        is ProbeOutcome.Skipped -> "跳过"
        is ProbeOutcome.Failed -> "抓拍失败"
    }

    val rows = listOf(
        "视角" to viewStr,
        "镜头" to camStr,
        "画幅" to frameHalStr,
        "增强" to darkStageStr,
        "结果" to outcomeStr
    )

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            rows.forEachIndexed { idx, (label, value) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = rowHeight)
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        text = value,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (idx < rows.lastIndex) {
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                    )
                }
            }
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
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "四向三模型得分",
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
                // 276dp fits all 6 columns cleanly without horizontal scroll on 360dp cover screens.
                val minTableWidth = (276f * fontScale).dp
                val needsScroll = maxWidth < minTableWidth

                val tableContent: @Composable (Modifier) -> Unit = { tableModifier ->
                    Column(
                        modifier = tableModifier,
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 3.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "方向",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .weight(1.36f)
                                    .padding(start = 13.dp)
                            )
                            ScoreHeaderCell("YuNet", Modifier.weight(0.76f))
                            ScoreHeaderCell("Blaze", Modifier.weight(0.76f))
                            ScoreHeaderCell("Mesh", Modifier.weight(0.96f))
                            ScoreHeaderCell("Roll", Modifier.weight(0.74f))
                            ScoreHeaderCell("综合", Modifier.weight(0.72f))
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
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 27.dp),
                                shape = RoundedCornerShape(6.dp),
                                color = if (isWin) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.48f)
                                } else {
                                    Color.Transparent
                                }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(horizontal = 3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        modifier = Modifier.weight(1.36f),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier.width(11.dp),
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
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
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
                                        modifier = Modifier.weight(0.76f)
                                    )
                                    ScoreValueCell(
                                        text = "%.2f".format(Locale.US, card.blazeScore),
                                        color = rowColor,
                                        fontWeight = weight,
                                        modifier = Modifier.weight(0.76f)
                                    )
                                    ScoreValueCell(
                                        text = meshStr,
                                        color = if (meshMissing && !isWin) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            rowColor
                                        },
                                        fontWeight = weight,
                                        modifier = Modifier.weight(0.96f)
                                    )
                                    ScoreValueCell(
                                        text = rollStr,
                                        color = if (rollStr == "--" && !isWin) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            rowColor
                                        },
                                        fontWeight = weight,
                                        modifier = Modifier.weight(0.74f)
                                    )
                                    ScoreValueCell(
                                        text = "%.2f".format(Locale.US, card.fusedScore),
                                        color = rowColor,
                                        fontWeight = if (isWin) FontWeight.Bold else FontWeight.Medium,
                                        modifier = Modifier.weight(0.72f)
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
private fun StatusBadge(
    text: String,
    modifier: Modifier = Modifier,
    monospace: Boolean = false,
    containerColor: Color = MaterialTheme.colorScheme.surfaceVariant,
    contentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(6.dp),
        color = containerColor
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            fontWeight = FontWeight.Medium,
            color = contentColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun FlatKeyValueRow(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false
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
                StatusBadge(text = "GPL-3.0", monospace = true)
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
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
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
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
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
                .heightIn(min = 48.dp)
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
