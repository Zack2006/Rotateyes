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
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.Stable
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.rotateyes.BuildConfig
import dev.rotateyes.R
import dev.rotateyes.app.AppContainer
import dev.rotateyes.camera.formatHalRotateAndCropLabel
import dev.rotateyes.core.display.AdaptiveContentPolicy
import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.display.EffectiveForegroundOverride
import dev.rotateyes.core.fsm.LivePostureTelemetry
import dev.rotateyes.core.model.AnatomyLandmarks
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.FrontCameraInfo
import dev.rotateyes.core.model.OrientationScoreCard
import dev.rotateyes.core.model.OuterRotationEngine
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ProbeReport
import dev.rotateyes.core.model.ResolvedLanguage
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.rotation.SystemRotationSnapshot
import dev.rotateyes.sensor.SensorPowerTier
import dev.rotateyes.service.A11yPowerMode
import dev.rotateyes.service.LauncherGuardAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val DEBUG_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

@Immutable
private data class LiveDiagnosticSample(
    val posture: LivePostureTelemetry,
    val power: AppContainer.PowerEfficiencySnapshot,
    val sensorDiag: String
)

/**
 * Holds 450ms-polled telemetry in an isolated state object so only the HUD and trace cards
 * observe it — keeping [VisualProbeCard], [DirectChannelAndCameraCard], and [GitHubAttributionFooter]
 * completely idle during live sensor streaming. Splits [sensorDiag] so [TracesAndPermissionsCard]
 * skips recomposition whenever the formatted sensor summary string is unchanged.
 */
@Stable
private class LiveDiagnosticTelemetryHolder(initial: LiveDiagnosticSample) {
    var sample by mutableStateOf(initial)
    var sensorDiag by mutableStateOf(initial.sensorDiag)

    fun update(next: LiveDiagnosticSample) {
        sample = next
        if (sensorDiag != next.sensorDiag) {
            sensorDiag = next.sensorDiag
        }
    }
}

/**
 * Zero-layout-shift optical & posture diagnostic cockpit:
 * - Isolated 450ms telemetry scope prevents wasteful recomposition of preview bitmaps and controls.
 * - Fixed-height tabular cells (`tnum`) eliminate wrapping and vertical jitter while streaming.
 * - All probe labels interpret orientations with capture-time [ProbeReport.isNaturalLandscape].
 */
@Composable
fun DebugDiagnosticScreen(
    modifier: Modifier,
    container: AppContainer,
    permissions: PermissionSnapshot,
    onRefreshPermissions: () -> Unit,
    onRequestCamera: () -> Unit
) {
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
    val isEnglish = lang == ResolvedLanguage.EN
    val context = LocalContext.current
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
    val rawLastWindowDiag = frozenSnapshot?.lastWindowDiag
        ?: LauncherGuardAccessibilityService.lastWindowDiagnostic.collectAsStateWithLifecycle().value
    val rawRecoveryTrace = frozenSnapshot?.recoveryTrace
        ?: container.recoveryTrace.collectAsStateWithLifecycle().value
    val rawRuleTraceDetails = frozenSnapshot?.ruleTraceDetails
        ?: container.ruleTrace.collectAsStateWithLifecycle().value.details
    val lastWindowDiag = remember(rawLastWindowDiag, lang) { localizeBackendDiagnosticText(rawLastWindowDiag, lang) }
    val recoveryTrace = remember(rawRecoveryTrace, lang) { localizeBackendDiagnosticText(rawRecoveryTrace, lang) }
    val ruleTraceDetails = remember(rawRuleTraceDetails, lang) { localizeBackendDiagnosticText(rawRuleTraceDetails, lang) }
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
    val camAvailVersion by container.cameraAvailabilityTracker.availabilityVersion.collectAsStateWithLifecycle()
    val frontCameras: List<FrontCameraInfo>? = frozenSnapshot?.frontCameras
        ?: rememberFrontCameras(container, permissions, Triple(configuration, diagRefreshTick, camAvailVersion))
    val displayGeo = frozenSnapshot?.displayGeometry ?: remember(
        configuration, currentOrientation, report?.timestampMs, diagRefreshTick
    ) { container.currentDisplayGeometry() }
    val formFactor = frozenSnapshot?.formFactor ?: remember(displayGeo, diagRefreshTick) {
        container.currentDeviceFormFactor(displayGeo)
    }
    val isTrackingCameraAvailability = frozenSnapshot?.cameraTracking ?: remember(liveState, diagRefreshTick, camAvailVersion) {
        container.cameraAvailabilityTracker.isTrackingAvailability
    }

    val liveTelemetryHolder = remember(container) {
        LiveDiagnosticTelemetryHolder(
            LiveDiagnosticSample(
                posture = container.stateMachine.currentLivePostureTelemetry(),
                power = container.currentPowerEfficiencySnapshot(),
                sensorDiag = container.currentSensorDiagnosticSummary(english = isEnglish)
            )
        )
    }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(
        owner, isFrozen, serviceState, activeOverride, currentOrientation,
        a11yPowerMode, report?.timestampMs, diagRefreshTick, capturingDebug, lang
    ) {
        if (isFrozen) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val sample = LiveDiagnosticSample(
                    posture = container.stateMachine.currentLivePostureTelemetry(),
                    power = container.currentPowerEfficiencySnapshot(),
                    sensorDiag = container.currentSensorDiagnosticSummary(english = isEnglish)
                )
                liveTelemetryHolder.update(sample)
                if (serviceState == ServiceState.STOPPED && !capturingDebug && !sample.power.modelsResident) {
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
    var liveBackendLabel by remember { mutableStateOf("") }
    LaunchedEffect(
        isFrozen,
        configuration,
        currentOrientation,
        activeOverride,
        report?.timestampMs,
        diagRefreshTick,
        passThroughActive,
        lang
    ) {
        if (isFrozen) return@LaunchedEffect
        val (snap, backend) = withContext(Dispatchers.IO) {
            container.readSystemRotationSnapshot() to container.currentActiveBackendLabel(english = isEnglish)
        }
        liveSysRotSnapshot = snap
        liveBackendLabel = backend
    }

    val livePowerSummary = when {
        !powerState.isSystemPowerSaveMode ->
            strings.debugPowerSaveOff(settings.powerSaveModePolicy.localizedShortLabel(lang))
        powerState.isPausedByPowerSave ->
            strings.debugPowerSavePaused(settings.sensitivityProfile.localizedShortLabel(lang))
        powerState.isDowngradedToEcoByPowerSave ->
            strings.debugPowerSaveDowngraded(settings.sensitivityProfile.localizedShortLabel(lang))
        else ->
            strings.debugPowerSaveActive(settings.powerSaveModePolicy.localizedShortLabel(lang))
    }

    val sysRotSnapshot = frozenSnapshot?.sysRotSnapshot ?: liveSysRotSnapshot
    val backendLabel = (frozenSnapshot?.backendLabel ?: liveBackendLabel).ifEmpty { strings.debugReading }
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
        val nowLabel = LocalTime.now().format(DEBUG_TIME_FORMATTER)
        val coherentSample = LiveDiagnosticSample(
            posture = container.stateMachine.currentLivePostureTelemetry(),
            power = container.currentPowerEfficiencySnapshot(),
            sensorDiag = container.currentSensorDiagnosticSummary(english = isEnglish)
        )
        liveTelemetryHolder.update(coherentSample)
        val freshGeo = container.currentDisplayGeometry()
        container.freezeDiagnostics(
            AppContainer.FrozenDiagnosticSnapshot(
                frozenAtLabel = nowLabel,
                serviceState = liveState,
                currentOrientation = currentOrientation,
                displayGeometry = freshGeo,
                formFactor = container.currentDeviceFormFactor(freshGeo),
                sysRotSnapshot = liveSysRotSnapshot,
                backendLabel = liveBackendLabel.ifEmpty { strings.debugReading },
                passThroughActive = passThroughActive,
                activeOverride = activeOverride,
                postureTelemetry = coherentSample.posture,
                sensorDiag = coherentSample.sensorDiag,
                sceneTag = null,
                powerSummary = livePowerSummary,
                isPowerSaveActive = powerState.isSystemPowerSaveMode,
                accessibilityLive = accessibilityLive,
                lastWindowDiag = lastWindowDiag,
                ruleTraceDetails = ruleTraceDetails,
                powerEfficiency = coherentSample.power,
                recoveryTrace = recoveryTrace,
                frontCameras = frontCameras.orEmpty(),
                cameraTracking = isTrackingCameraAvailability,
                cameraPermission = cameraPermission,
                overlayGranted = overlayGranted,
                overlayNeeded = overlayNeeded,
                backgroundPopupAllowed = hyperOsPopup,
                report = report
            )
        )
    }

    val copyDiagnosticSummary: () -> Unit = {
        val sample = if (frozenSnapshot != null) {
            LiveDiagnosticSample(
                posture = frozenSnapshot.postureTelemetry,
                power = frozenSnapshot.powerEfficiency,
                sensorDiag = frozenSnapshot.sensorDiag
            )
        } else {
            liveTelemetryHolder.sample
        }
        val text = buildDiagnosticTextSummary(
            frozenAtLabel = frozenSnapshot?.frozenAtLabel,
            serviceState = serviceState,
            displayGeo = displayGeo,
            formFactor = formFactor,
            currentOrientation = currentOrientation,
            sysRotSnapshot = sysRotSnapshot,
            backendLabel = backendLabel,
            sample = sample,
            report = report
        )
        runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("Rotateyes Diagnostics", text))
            Toast.makeText(context, strings.debugCopiedSummaryToast, Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(context, strings.debugToastCopyFailed, Toast.LENGTH_SHORT).show()
        }
    }

    val actionBarBlock: @Composable () -> Unit = {
        DebugActionDeck(
            cameraGranted = permissions.cameraGranted,
            busy = busy,
            isFrozen = isFrozen,
            frozenAtLabel = frozenSnapshot?.frozenAtLabel,
            onRequestCamera = onRequestCamera,
            onCapture = {
                container.stateMachine.clearDebugPreview()
                container.runDebugCapture()
            },
            onToggleFreeze = {
                if (isFrozen) container.unfreezeDiagnostics() else captureFreezeSnapshot()
            },
            onCopySummary = copyDiagnosticSummary
        )
    }

    val postureAndPowerHudCard: @Composable () -> Unit = {
        PostureAndPowerHudCard(
            liveTelemetryHolder = liveTelemetryHolder,
            frozenSnapshot = frozenSnapshot,
            serviceState = serviceState,
            currentOrientation = currentOrientation,
            displayGeo = displayGeo,
            formFactor = formFactor,
            sysRotSnapshot = sysRotSnapshot,
            activeOverride = activeOverride,
            passThroughActive = passThroughActive,
            isPowerSaveActive = isPowerSaveActive,
            onRefresh = {
                onRefreshPermissions()
                diagRefreshTick++
            }
        )
    }

    val visualProbeCard: @Composable () -> Unit = {
        VisualProbeCard(
            report = report,
            onClearPreview = {
                if (isFrozen) container.clearFrozenPreview()
                container.stateMachine.clearDebugPreview()
            }
        )
    }

    val directChannelAndCameraCard: @Composable () -> Unit = {
        DirectChannelAndCameraCard(
            displayGeo = displayGeo,
            isFoldable = isFoldable,
            frontCameras = frontCameras,
            cameraPermission = cameraPermission,
            isTrackingCameraAvailability = isTrackingCameraAvailability,
            onSelectOrientation = { target ->
                container.applyDiagnosticOrientation(target)
                if (!isFrozen) scheduleDiagRefresh(350L)
            },
            onYield = {
                container.yieldDiagnosticRotation()
                if (!isFrozen) scheduleDiagRefresh(250L)
            }
        )
    }

    val tracesAndPermissionsCard: @Composable () -> Unit = {
        TracesAndPermissionsCard(
            liveTelemetryHolder = liveTelemetryHolder,
            frozenSensorDiag = frozenSnapshot?.sensorDiag,
            backendLabel = backendLabel,
            overlayGranted = overlayGranted,
            overlayNeeded = overlayNeeded,
            hyperOsPopup = hyperOsPopup,
            accessibilityLive = accessibilityLive,
            a11yPowerMode = a11yPowerMode,
            lastWindowDiag = lastWindowDiag,
            powerSummary = powerSummary,
            isPowerSaveActive = isPowerSaveActive,
            ruleTraceDetails = ruleTraceDetails,
            recoveryTrace = recoveryTrace
        )
    }

    val scroll = rememberScrollState()
    val fontScale = LocalConfiguration.current.fontScale
    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        val twoPaneCockpit = maxWidth >= 720.dp && maxWidth.value >= 560f * fontScale
        if (twoPaneCockpit) {
            Column(
                modifier = Modifier
                    .widthIn(max = 1160.dp)
                    .fillMaxSize()
                    .verticalScroll(scroll)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Column(
                        modifier = Modifier.weight(0.46f),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        actionBarBlock()
                        postureAndPowerHudCard()
                        directChannelAndCameraCard()
                    }
                    Column(
                        modifier = Modifier.weight(0.54f),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        visualProbeCard()
                        tracesAndPermissionsCard()
                        GitHubAttributionFooter()
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }
        } else {
            Column(
                modifier = Modifier
                    .widthIn(max = 720.dp)
                    .fillMaxSize()
                    .verticalScroll(scroll)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                actionBarBlock()
                postureAndPowerHudCard()
                visualProbeCard()
                directChannelAndCameraCard()
                tracesAndPermissionsCard()
                GitHubAttributionFooter()
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun DebugActionDeck(
    cameraGranted: Boolean,
    busy: Boolean,
    isFrozen: Boolean,
    frozenAtLabel: String?,
    onRequestCamera: () -> Unit,
    onCapture: () -> Unit,
    onToggleFreeze: () -> Unit,
    onCopySummary: () -> Unit
) {
    val strings = LocalStrings.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth.value < 310f * LocalDensity.current.fontScale
            val captureButton: @Composable (Modifier) -> Unit = { btnModifier ->
                if (!cameraGranted) {
                    Button(
                        onClick = onRequestCamera,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = btnModifier.heightIn(min = 48.dp)
                    ) {
                        Text(
                            text = strings.debugGrantCameraFirst,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    Button(
                        onClick = onCapture,
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = btnModifier.heightIn(min = 48.dp)
                    ) {
                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        Text(
                            text = if (busy) strings.debugProbing else strings.debugCaptureNow,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            val freezeButton: @Composable (Modifier) -> Unit = { btnModifier ->
                Surface(
                    modifier = btnModifier
                        .heightIn(min = 48.dp)
                        .clip(RotateyesDesign.PillShape)
                        .clickable(role = Role.Button, onClick = onToggleFreeze),
                    shape = RotateyesDesign.PillShape,
                    color = if (isFrozen) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        RotateyesDesign.cardSurfaceColor()
                    },
                    border = if (isFrozen) {
                        BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.55f))
                    } else {
                        RotateyesDesign.hairlineBorder()
                    }
                ) {
                    Row(
                        modifier = Modifier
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
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (isFrozen) strings.debugUnfreeze else strings.debugFreeze,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (isFrozen) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            val copyButton: @Composable (Modifier) -> Unit = { btnModifier ->
                Surface(
                    modifier = btnModifier
                        .heightIn(min = 48.dp)
                        .clip(RotateyesDesign.PillShape)
                        .clickable(role = Role.Button, onClick = onCopySummary),
                    shape = RotateyesDesign.PillShape,
                    color = RotateyesDesign.cardSurfaceColor(),
                    border = RotateyesDesign.hairlineBorder()
                ) {
                    Row(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_copy),
                            contentDescription = strings.debugCopySummary,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        if (stacked) {
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = strings.debugCopySummary,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            if (stacked) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    captureButton(Modifier.fillMaxWidth())
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        freezeButton(Modifier.weight(1f))
                        copyButton(Modifier.weight(1f))
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    captureButton(Modifier.weight(1.35f))
                    freezeButton(Modifier.weight(0.95f))
                    copyButton(Modifier.widthIn(min = 48.dp))
                }
            }
        }

        if (isFrozen && frozenAtLabel != null) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RotateyesDesign.OptionShape,
                color = MaterialTheme.colorScheme.tertiaryContainer
            ) {
                Text(
                    text = strings.debugFrozenBanner(frozenAtLabel),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun PostureAndPowerHudCard(
    liveTelemetryHolder: LiveDiagnosticTelemetryHolder,
    frozenSnapshot: AppContainer.FrozenDiagnosticSnapshot?,
    serviceState: ServiceState,
    currentOrientation: ScreenOrientation,
    displayGeo: DisplayGeometry,
    formFactor: DeviceFormFactor,
    sysRotSnapshot: SystemRotationSnapshot,
    activeOverride: EffectiveForegroundOverride,
    passThroughActive: Boolean,
    isPowerSaveActive: Boolean,
    onRefresh: () -> Unit
) {
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
    val isFrozen = frozenSnapshot != null
    val isFoldable = formFactor == DeviceFormFactor.FOLDABLE
    // Read 450ms telemetry ONLY inside this composable so sibling cards never recompose on tick.
    val liveSample = if (isFrozen) null else liveTelemetryHolder.sample
    val posture = frozenSnapshot?.postureTelemetry ?: liveSample!!.posture
    val powerEff = frozenSnapshot?.powerEfficiency ?: liveSample!!.power

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RotateyesDesign.TelemetryCardShape,
        color = RotateyesDesign.cardSurfaceColor(),
        border = RotateyesDesign.hairlineBorder()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = strings.debugHudTitle,
                    modifier = Modifier.weight(1f),
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    softWrap = false
                )
                StatusBadge(
                    text = if (isFrozen) {
                        strings.debugFrozenBadge(frozenSnapshot!!.frozenAtLabel)
                    } else {
                        serviceState.localizedLabel(lang)
                    },
                    monospace = isFrozen,
                    containerColor = if (isFrozen) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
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
                            .clip(RotateyesDesign.OptionShape)
                            .clickable(role = Role.Button, onClick = onRefresh),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            shape = RoundedCornerShape(9.dp),
                            color = RotateyesDesign.recessedSurfaceColor()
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
                                    text = strings.debugRefreshBtn,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                } else {
                    Text(
                        text = strings.debugReadOnlyTag,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }

            val screenShort = displayGeo.currentOrientation.localizedCompactLabel(displayGeo.isNaturalLandscape, lang)
            val gravityShort = if (posture.isFlat) {
                strings.debugFlatShort
            } else {
                posture.proposedGravity?.localizedCompactLabel(displayGeo.isNaturalLandscape, lang) ?: "--"
            }
            val tiltHeadingText = if (posture.isFlat) {
                strings.debugFlatTable
            } else {
                val tilt = "%2.0f°".format(Locale.US, posture.tiltFromCurrentDeg)
                val ccw = if (posture.gravityCcwDeg.isFinite()) "%03d°".format(Locale.US, posture.gravityCcwDeg.toInt()) else "---°"
                strings.debugTiltFormat(tilt, ccw)
            }
            val postureScene = classifyPostureShort(posture, displayGeo.currentOrientation, strings)
            val pitchShortText = "uZ${"%+.2f".format(Locale.US, posture.unitZ)} · $postureScene"

            val defaultBg = RotateyesDesign.recessedSurfaceColor()
            val defaultFg = MaterialTheme.colorScheme.onSurface

            val controlSlot: Triple<String, Color, Color> = when {
                activeOverride != EffectiveForegroundOverride.None -> Triple(
                    activeOverride.localizedCompactHudLabel(displayGeo.isNaturalLandscape, lang),
                    MaterialTheme.colorScheme.secondaryContainer,
                    MaterialTheme.colorScheme.onSecondaryContainer
                )
                passThroughActive -> Triple(
                    strings.debugCtrlPassThrough,
                    MaterialTheme.colorScheme.secondaryContainer,
                    MaterialTheme.colorScheme.onSecondaryContainer
                )
                posture.hasAppliedControl -> Triple(
                    strings.debugCtrlFaceGuard,
                    MaterialTheme.colorScheme.primaryContainer,
                    MaterialTheme.colorScheme.onPrimaryContainer
                )
                serviceState == ServiceState.STOPPED -> Triple(
                    strings.debugCtrlStopped,
                    defaultBg,
                    MaterialTheme.colorScheme.onSurfaceVariant
                )
                else -> Triple(strings.debugCtrlSystem, defaultBg, defaultFg)
            }

            val guardSlot: Triple<String, Color, Color> = when {
                posture.uprightRescueTarget != null -> Triple(
                    strings.debugGuardRescue("%.1f".format(Locale.US, posture.uprightRescueElapsedMs / 1000f)),
                    MaterialTheme.colorScheme.tertiaryContainer,
                    MaterialTheme.colorScheme.onTertiaryContainer
                )
                posture.inDarkBackoff -> Triple(
                    strings.debugGuardBackoff("%.1f".format(Locale.US, posture.darkBackoffRemainingMs / 1000f)),
                    MaterialTheme.colorScheme.errorContainer,
                    MaterialTheme.colorScheme.onErrorContainer
                )
                posture.lowConfidenceRescueArmed -> Triple(
                    strings.debugGuardArmed,
                    MaterialTheme.colorScheme.tertiaryContainer,
                    MaterialTheme.colorScheme.onTertiaryContainer
                )
                isPowerSaveActive -> Triple(
                    strings.debugGuardPowerSave,
                    MaterialTheme.colorScheme.tertiaryContainer,
                    MaterialTheme.colorScheme.onTertiaryContainer
                )
                else -> Triple(strings.debugGuardStandby, defaultBg, MaterialTheme.colorScheme.onSurfaceVariant)
            }

            val sysRotValue = "A=${sysRotSnapshot.accelerometerRotation ?: "?"} · U=${sysRotSnapshot.userRotation ?: "?"}"
            val sensorTierValue = when (powerEff.sensorTier) {
                SensorPowerTier.L1_ACCEL_CRUISE -> strings.debugSensorL1(powerEff.l1CruisePercent)
                SensorPowerTier.L2_ACTIVE_6DOF -> strings.debugSensorL2(powerEff.l1CruisePercent)
                SensorPowerTier.OFF -> if (serviceState == ServiceState.STOPPED) {
                    strings.debugSensorStopped
                } else {
                    strings.debugSensorSuspended
                }
            }
            val sensorTierBg = if (powerEff.sensorTier == SensorPowerTier.L1_ACCEL_CRUISE) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
            } else {
                defaultBg
            }
            val sensorTierFg = when (powerEff.sensorTier) {
                SensorPowerTier.L1_ACCEL_CRUISE -> MaterialTheme.colorScheme.onPrimaryContainer
                SensorPowerTier.OFF -> MaterialTheme.colorScheme.onSurfaceVariant
                else -> defaultFg
            }
            val camOpensValue = strings.debugCamOpensFormat(powerEff.sessionCameraOpens, powerEff.sessionDarkBursts)
            val a11yMlValue = "${powerEff.a11yMode.localizedShortLabel(lang)} · " +
                if (powerEff.modelsResident) strings.debugModelHot else strings.debugModelReleased

            val hudCells = listOf(
                HudCellSpec(
                    label = strings.debugHudScreenGravity,
                    value = "$screenShort / $gravityShort",
                    containerColor = defaultBg,
                    valueColor = if (!posture.isFlat && posture.proposedGravity != null &&
                        posture.proposedGravity != displayGeo.currentOrientation
                    ) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        defaultFg
                    }
                ),
                HudCellSpec(strings.debugHudTiltHeading, tiltHeadingText, defaultBg, defaultFg),
                HudCellSpec(strings.debugHudPitchPosture, pitchShortText, defaultBg, defaultFg),
                HudCellSpec(
                    label = strings.debugHudSystem(sysRotSnapshot.canWrite),
                    value = sysRotValue,
                    containerColor = defaultBg,
                    valueColor = if (sysRotSnapshot.canWrite) defaultFg else MaterialTheme.colorScheme.error
                ),
                HudCellSpec(strings.debugHudControl, controlSlot.first, controlSlot.second, controlSlot.third),
                HudCellSpec(strings.debugHudGuard, guardSlot.first, guardSlot.second, guardSlot.third),
                HudCellSpec(strings.debugHudSensorTier, sensorTierValue, sensorTierBg, sensorTierFg),
                HudCellSpec(strings.debugHudCameraOpens, camOpensValue, defaultBg, defaultFg),
                HudCellSpec(strings.debugHudA11yModels, a11yMlValue, defaultBg, defaultFg)
            )

            // Deterministic equal-width Row chunks guarantee zero row-wrap jitter during streaming.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val columns = AdaptiveContentPolicy.diagnosticColumns(maxWidth.value, LocalDensity.current.fontScale)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    hudCells.chunked(columns).forEach { rowCells ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(7.dp)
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

            val staticSummary = buildString {
                append(formFactor.localizedLabel(lang))
                if (isFoldable) {
                    append(" ")
                    append(displayGeo.foldProfile.localizedLabel(lang))
                }
                append(" (")
                append(if (displayGeo.isNaturalLandscape) strings.debugNaturalLandscapeTag else strings.debugNaturalPortraitTag)
                append(") ${displayGeo.widthPx}×${displayGeo.heightPx}")
                append(" · ${posture.sensitivityProfile.localizedLabel(lang)}")
                append(" · ${posture.fallbackPolicy.localizedShortLabel(lang)}")
                append(" · ${posture.darkEnhancementMode.localizedShortLabel(lang)}")
                if (currentOrientation != displayGeo.currentOrientation) {
                    append(" · FSM=${currentOrientation.localizedCompactLabel(displayGeo.isNaturalLandscape, lang)}")
                }
            }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = RotateyesDesign.recessedSurfaceColor()
            ) {
                Text(
                    text = staticSummary,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.5.sp,
                        fontFeatureSettings = "tnum"
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }
    }
}

@Composable
private fun VisualProbeCard(
    report: ProbeReport?,
    onClearPreview: () -> Unit
) {
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RotateyesDesign.TelemetryCardShape,
        color = RotateyesDesign.cardSurfaceColor(),
        border = RotateyesDesign.hairlineBorder()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = strings.debugProbeTitle,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (report != null) {
                    val timeStr = remember(report.timestampMs) {
                        Instant.ofEpochMilli(report.timestampMs)
                            .atZone(ZoneId.systemDefault())
                            .toLocalTime()
                            .format(DEBUG_TIME_FORMATTER)
                    }
                    val latencyStr = buildString {
                        append(timeStr)
                        append(" · ")
                        if (lang == ResolvedLanguage.ZH) {
                            report.probeElapsedMs?.let { append("总${it}/") }
                            append("拍${report.captureMs}/推${report.inferMs}ms")
                        } else {
                            report.probeElapsedMs?.let { append("${it}/") }
                            append("C${report.captureMs}/I${report.inferMs}ms")
                        }
                    }
                    Text(
                        text = latencyStr,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 10.5.sp,
                            fontFeatureSettings = "tnum"
                        ),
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
                    shape = RotateyesDesign.InnerCardShape,
                    color = RotateyesDesign.recessedSurfaceColor()
                ) {
                    Text(
                        text = strings.debugProbeEmptyHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            } else {
                // Strictly use capture-time isNaturalLandscape (Issue #1 Item #12).
                val captureNatLand = report.isNaturalLandscape
                val isFailedOutcome = report.outcome is ProbeOutcome.Failed
                val isMatchedOutcome = report.outcome is ProbeOutcome.FaceMatched
                val bannerBg = when {
                    isFailedOutcome -> MaterialTheme.colorScheme.errorContainer
                    isMatchedOutcome -> MaterialTheme.colorScheme.primaryContainer
                    else -> RotateyesDesign.recessedSurfaceColor()
                }
                val bannerAccent = when {
                    isFailedOutcome -> MaterialTheme.colorScheme.onErrorContainer
                    isMatchedOutcome -> MaterialTheme.colorScheme.onPrimaryContainer
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }

                val verdictSubline = buildString {
                    append(report.triggerReason.localizedLabel(lang))
                    append(" · ")
                    append(report.previousOrientation.localizedCompactLabel(captureNatLand, lang))
                    append("→")
                    append(report.appliedOrientation.localizedCompactLabel(captureNatLand, lang))
                    if (report.yieldedToSystem) append(strings.debugProbeYieldedTag)
                    append(" · Y=${"%.1f".format(Locale.US, report.meanLuma)}")
                    append(" · ${strings.debugProbePassesFormat(report.totalPasses)}")
                    if (report.usedPartialFaceExpansion) append(" · Pass3")
                }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RotateyesDesign.OptionShape,
                    color = bannerBg
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = report.localizedDecisionSummary(lang),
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
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 10.5.sp,
                                fontFeatureSettings = "tnum"
                            ),
                            color = bannerAccent.copy(alpha = 0.88f),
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

                val fontScale = LocalConfiguration.current.fontScale
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val availableWidth = maxWidth
                    val wideCardLayout = availableWidth >= 540.dp && availableWidth.value >= 540f * fontScale
                    if (wideCardLayout) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            if (hasPreview) {
                                Column(
                                    modifier = Modifier.weight(0.42f),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)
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
                                        isNaturalLandscape = captureNatLand
                                    )
                                }
                                SwissSpecTable(
                                    report = report,
                                    isNaturalLandscape = captureNatLand
                                )
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (hasPreview && availableWidth >= 300.dp && availableWidth.value >= 300f * fontScale) {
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
                                        isNaturalLandscape = captureNatLand,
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
                                    isNaturalLandscape = captureNatLand
                                )
                            }

                            if (report.orientationScores.isNotEmpty()) {
                                FourWayScoreboardTable(
                                    scores = report.orientationScores,
                                    winningOrientation = winningOrientation,
                                    isNaturalLandscape = captureNatLand
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DirectChannelAndCameraCard(
    displayGeo: DisplayGeometry,
    isFoldable: Boolean,
    frontCameras: List<FrontCameraInfo>?,
    cameraPermission: Boolean?,
    isTrackingCameraAvailability: Boolean,
    onSelectOrientation: (ScreenOrientation) -> Unit,
    onYield: () -> Unit
) {
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RotateyesDesign.TelemetryCardShape,
        color = RotateyesDesign.cardSurfaceColor(),
        border = RotateyesDesign.hairlineBorder()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = strings.debugChannelCardTitle,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (isFoldable) {
                    StatusBadge(
                        text = strings.debugCurrentPanel(displayGeo.foldProfile.localizedLabel(lang))
                    )
                }
            }

            DirectOrientationControls(
                currentOrientation = displayGeo.currentOrientation,
                onSelectOrientation = onSelectOrientation,
                onYield = onYield
            )

            SubtleDivider()

            when {
                cameraPermission == null || (cameraPermission && frontCameras == null) -> {
                    Text(
                        text = strings.debugCamPermLoading,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                !cameraPermission -> {
                    Text(
                        text = strings.debugCamPermMissing,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                frontCameras.isNullOrEmpty() -> {
                    Text(
                        text = strings.debugCamNoneFound,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                else -> {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        frontCameras.forEach { cam ->
                            val statusLabel = when {
                                !isTrackingCameraAvailability -> strings.debugCamUntracked
                                cam.isAvailable -> strings.debugCamIdle
                                else -> strings.debugCamBusy
                            }
                            val badgeBg = when {
                                !isTrackingCameraAvailability -> MaterialTheme.colorScheme.surfaceVariant
                                cam.isAvailable -> MaterialTheme.colorScheme.primaryContainer
                                else -> MaterialTheme.colorScheme.errorContainer
                            }
                            val badgeFg = when {
                                !isTrackingCameraAvailability -> MaterialTheme.colorScheme.onSurfaceVariant
                                cam.isAvailable -> MaterialTheme.colorScheme.onPrimaryContainer
                                else -> MaterialTheme.colorScheme.onErrorContainer
                            }
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = RotateyesDesign.recessedSurfaceColor()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = strings.debugCamChipPrefix(cam.id, cam.sensorOrientationDeg),
                                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface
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
}

@Composable
private fun TracesAndPermissionsCard(
    liveTelemetryHolder: LiveDiagnosticTelemetryHolder,
    frozenSensorDiag: String?,
    backendLabel: String,
    overlayGranted: Boolean,
    overlayNeeded: Boolean,
    hyperOsPopup: Boolean?,
    accessibilityLive: Boolean,
    a11yPowerMode: A11yPowerMode,
    lastWindowDiag: String,
    powerSummary: String,
    isPowerSaveActive: Boolean,
    ruleTraceDetails: String,
    recoveryTrace: String
) {
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
    val sensorDiag = frozenSensorDiag ?: liveTelemetryHolder.sensorDiag

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RotateyesDesign.TelemetryCardShape,
        color = RotateyesDesign.cardSurfaceColor(),
        border = RotateyesDesign.hairlineBorder()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = strings.debugTracesTitle,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RotateyesDesign.InnerCardShape,
                color = RotateyesDesign.recessedSurfaceColor()
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                    FlatKeyValueRow(strings.debugTraceBackend, backendLabel)
                    SubtleDivider()
                    FlatKeyValueRow(
                        label = strings.debugTraceOverlay,
                        value = when {
                            overlayGranted -> strings.debugTraceOverlayGranted
                            overlayNeeded -> strings.debugTraceOverlayMissingNeeded
                            else -> strings.debugTraceOverlayMissingOptional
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
                            label = strings.debugTraceHyperOsPopup,
                            value = if (hyperOsPopup) strings.debugTraceHyperOsAllowed else strings.debugTraceHyperOsDenied,
                            valueColor = if (hyperOsPopup) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.error
                            }
                        )
                    }
                    SubtleDivider()
                    FlatKeyValueRow(
                        label = strings.debugTraceA11yWindow,
                        value = if (accessibilityLive) {
                            "${a11yPowerMode.localizedShortLabel(lang)} · $lastWindowDiag"
                        } else {
                            strings.debugTraceA11yOff
                        }
                    )
                    SubtleDivider()
                    FlatKeyValueRow(
                        label = strings.debugTracePowerSave,
                        value = powerSummary,
                        valueColor = if (isPowerSaveActive) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                    )
                }
            }

            DiagnosticBlock(label = strings.debugTraceSensorStream, value = sensorDiag)
            DiagnosticBlock(label = strings.debugTraceRecentRule, value = ruleTraceDetails)
            DiagnosticBlock(label = strings.debugTraceRecovery, value = recoveryTrace, monospace = false)
        }
    }
}

private fun classifyPostureShort(
    posture: LivePostureTelemetry,
    displayOrientation: ScreenOrientation,
    strings: UiStrings
): String = when {
    posture.isFlat -> strings.debugFlatShort
    posture.unitZ.isFinite() && posture.unitZ < -0.28f -> strings.debugPostureLying
    posture.proposedGravity != null &&
        posture.proposedGravity != displayOrientation &&
        posture.hasAppliedControl -> strings.debugPostureSideLying
    posture.proposedGravity != null &&
        posture.proposedGravity == displayOrientation &&
        posture.tiltFromCurrentDeg <= 18f -> strings.debugPostureUpright
    posture.isMoving -> strings.debugPostureMoving
    else -> strings.debugPostureTilted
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
    containerColor: Color = RotateyesDesign.recessedSurfaceColor(),
    valueColor: Color = MaterialTheme.colorScheme.onSurface
) {
    val lineHeight = MaterialTheme.typography.labelSmall.lineHeight
    val slotHeight = with(LocalDensity.current) { maxOf(46.dp, lineHeight.toDp() * 2 + 12.dp) }
    Surface(
        modifier = modifier.height(slotHeight),
        shape = RoundedCornerShape(11.dp),
        color = containerColor
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp, vertical = 5.dp),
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
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 11.5.sp,
                    fontFeatureSettings = "tnum"
                ),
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
    val strings = LocalStrings.current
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
            .clip(RoundedCornerShape(13.dp))
            .background(Color(0xFF090B0E)),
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
                    contentDescription = strings.debugPreviewContentDesc,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.FillBounds
                )
                if (detection != null || anatomy != null) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val sx = size.width / imgW.toFloat()
                        val sy = size.height / imgH.toFloat()
                        val haloColor = Color.Black.copy(alpha = 0.72f)
                        val haloPad = 1.1.dp.toPx()

                        fun drawHaloDot(center: Offset, radiusDp: Float, fill: Color) {
                            val r = radiusDp.dp.toPx()
                            drawCircle(color = haloColor, radius = r + haloPad, center = center)
                            drawCircle(color = fill, radius = r, center = center)
                        }

                        if (detection != null) {
                            val topLeft = Offset(detection.x * sx, detection.y * sy)
                            val boxSize = Size(detection.width * sx, detection.height * sy)
                            drawRect(
                                color = haloColor,
                                topLeft = topLeft,
                                size = boxSize,
                                style = Stroke(width = 2.8.dp.toPx())
                            )
                            drawRect(
                                color = Color(0xFF22C55E),
                                topLeft = topLeft,
                                size = boxSize,
                                style = Stroke(width = 1.5.dp.toPx())
                            )

                            val re = Offset(detection.rightEye.x * sx, detection.rightEye.y * sy)
                            val le = Offset(detection.leftEye.x * sx, detection.leftEye.y * sy)
                            val nose = Offset(detection.nose.x * sx, detection.nose.y * sy)
                            val rm = Offset(detection.rightMouth.x * sx, detection.rightMouth.y * sy)
                            val lm = Offset(detection.leftMouth.x * sx, detection.leftMouth.y * sy)

                            drawLine(color = haloColor, start = re, end = le, strokeWidth = 3.2.dp.toPx())
                            drawLine(color = Color(0xFF60A5FA), start = re, end = le, strokeWidth = 1.7.dp.toPx())
                            drawHaloDot(re, 2.5f, Color(0xFFEF4444))
                            drawHaloDot(le, 2.5f, Color(0xFF3B82F6))
                            drawHaloDot(nose, 2.1f, Color(0xFFFACC15))
                            drawHaloDot(rm, 2.1f, Color(0xFFE879F9))
                            drawHaloDot(lm, 2.1f, Color(0xFFE879F9))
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

                            drawLine(color = haloColor, start = ch, end = fh, strokeWidth = 3.0.dp.toPx())
                            drawLine(color = Color(0xFF22C55E), start = ch, end = fh, strokeWidth = 1.6.dp.toPx())
                            drawHaloDot(fh, 3.0f, Color(0xFF22C55E))
                            drawHaloDot(ch, 3.0f, Color(0xFFF97316))
                            drawHaloDot(rEar, 2.4f, Color(0xFF38BDF8))
                            drawHaloDot(lEar, 2.4f, Color(0xFF38BDF8))
                            drawHaloDot(lip, 2.1f, Color(0xFFF43F5E))
                        }
                    }
                }
            }
        }

        // Full 48dp accessible hit target wrapping the compact translucent wipe pill.
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = strings.debugPreviewDestroyA11y,
                    onClick = onClearPreview
                )
                .padding(6.dp),
            contentAlignment = Alignment.TopEnd
        ) {
            Surface(
                shape = RoundedCornerShape(7.dp),
                color = Color.Black.copy(alpha = 0.68f)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = strings.debugPreviewDestroyA11y,
                        tint = Color(0xFFFCA5A5),
                        modifier = Modifier.size(12.dp)
                    )
                    Text(
                        text = strings.debugPreviewDestroyBtn,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = Color.White,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        Surface(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(6.dp),
            shape = RoundedCornerShape(6.dp),
            color = Color.Black.copy(alpha = 0.68f)
        ) {
            val badgeText = buildString {
                append("${imgW}×${imgH}")
                report.debugCwRotateDeg?.let { append(" · ${it}°") }
            }
            Text(
                text = badgeText,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 10.sp,
                    fontFeatureSettings = "tnum"
                ),
                fontFamily = FontFamily.Monospace,
                color = Color.White.copy(alpha = 0.92f),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
    }
}

@Composable
private fun LandmarkLegendLine() {
    Text(
        text = LocalStrings.current.debugLegend,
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
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
    val viewStr = buildString {
        val ori = report.debugOrientation
        if (ori != null) {
            append(ori.localizedCompactLabel(isNaturalLandscape, lang))
            report.debugCwRotateDeg?.let { append(" (${strings.debugSpecRotateTag(it)})") }
        } else {
            append("--")
        }
    }
    val camStr = buildString {
        append(report.displayProfile.localizedLabel(lang))
        append(" #")
        append(report.cameraId.ifBlank { "?" })
        append(" ")
        if (report.rawSensorOrientationDeg != report.sensorOrientationDeg) {
            append("${report.sensorOrientationDeg}°(${strings.debugSpecRawDegTag(report.rawSensorOrientationDeg)})")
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
            add(strings.debugSpecPhysicalTag(report.activePhysicalCameraId))
        }
    }.joinToString(" ").ifEmpty { "--" }

    val darkStageStr = when {
        report.usedDarkRescue -> {
            when {
                !report.darkBurstAttempted && report.darkRescueFrames > 0 -> strings.debugDark4A
                !report.darkBurstAttempted -> strings.debugDarkAborted
                report.darkRescueFrames <= 0 -> strings.debugDark4B(0, "")
                else -> {
                    val meta = buildString {
                        report.darkRescueExposureMs?.takeIf { it > 0f }?.let {
                            append(" ${"%.0f".format(Locale.US, it)}ms")
                        }
                        report.darkRescueIso?.takeIf { it > 0 }?.let {
                            append(" ISO$it")
                        }
                    }
                    strings.debugDark4B(report.darkRescueFrames, meta)
                }
            }
        }
        report.usedLowLightBoost -> strings.debugDarkLightBoost
        report.outcome is ProbeOutcome.FaceMatched -> strings.debugDarkNormal
        else -> strings.debugDarkNone
    }

    val outcomeStr = when (val o = report.outcome) {
        is ProbeOutcome.FaceMatched -> strings.debugOutcomeMatched(
            "%.2f".format(Locale.US, o.fusedScore),
            "%.2f".format(Locale.US, o.marginVsOpposite),
            "%+.0f".format(Locale.US, o.residualRollDeg)
        )
        is ProbeOutcome.InRollDeadzone -> strings.debugOutcomeDeadzone(
            o.candidateOrientation.localizedCompactLabel(isNaturalLandscape, lang),
            "%+.0f".format(Locale.US, o.residualRollDeg)
        )
        is ProbeOutcome.Ambiguous180 -> strings.debugOutcomeConflict(
            "%.2f".format(Locale.US, o.bestFusedScore),
            "%.2f".format(Locale.US, o.oppositeFusedScore)
        )
        is ProbeOutcome.DisallowedOrientation -> strings.debugOutcomeDisallowed(
            o.detectedOrientation.localizedCompactLabel(isNaturalLandscape, lang),
            "%.2f".format(Locale.US, o.fusedScore)
        )
        is ProbeOutcome.NoFaceFound -> if (o.isDark) strings.debugOutcomeNoFaceDark else strings.debugOutcomeNoFace
        is ProbeOutcome.Skipped -> strings.debugOutcomeSkipped
        is ProbeOutcome.Failed -> strings.debugOutcomeFailed
    }

    val rows = listOf(
        strings.debugSpecView to viewStr,
        strings.debugSpecLens to camStr,
        strings.debugSpecFrame to frameHalStr,
        strings.debugSpecEnhance to darkStageStr,
        strings.debugSpecResult to outcomeStr
    )

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = RotateyesDesign.recessedSurfaceColor()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            rows.forEachIndexed { idx, (label, value) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = rowHeight)
                        .padding(horizontal = 9.dp),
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
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 11.sp,
                            fontFeatureSettings = "tnum"
                        ),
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
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FourWayScoreboardTable(
    scores: List<OrientationScoreCard>,
    winningOrientation: ScreenOrientation?,
    isNaturalLandscape: Boolean
) {
    val strings = LocalStrings.current
    val lang = LocalAppLanguage.current
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = RotateyesDesign.recessedSurfaceColor()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = strings.debugScoreboardTitle,
                    modifier = Modifier.align(Alignment.CenterVertically),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = strings.debugScoreboardSubtitle,
                    modifier = Modifier.align(Alignment.CenterVertically),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val minTableWidth = (280f * fontScale).dp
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
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = strings.debugScoreColDir,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .weight(1.36f)
                                    .padding(start = 15.dp)
                            )
                            ScoreHeaderCell("YuNet", Modifier.weight(0.76f))
                            ScoreHeaderCell("Blaze", Modifier.weight(0.76f))
                            ScoreHeaderCell("Mesh", Modifier.weight(0.98f))
                            ScoreHeaderCell("Roll", Modifier.weight(0.74f))
                            ScoreHeaderCell(strings.debugScoreColFused, Modifier.weight(0.72f))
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
                            val meshInvalid = !meshMissing && !card.anatomyOrderValid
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
                                    .heightIn(min = 28.dp),
                                shape = RoundedCornerShape(7.dp),
                                color = if (isWin) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                                } else {
                                    Color.Transparent
                                }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(horizontal = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        modifier = Modifier.weight(1.36f),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier.width(12.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (isWin) {
                                                Icon(
                                                    imageVector = Icons.Default.CheckCircle,
                                                    contentDescription = strings.debugScoreWinnerA11y,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(12.dp)
                                                )
                                            }
                                        }
                                        Text(
                                            text = card.orientation.localizedCompactLabel(isNaturalLandscape, lang),
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontSize = 11.sp,
                                                fontFeatureSettings = "tnum"
                                            ),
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
                                        color = when {
                                            meshInvalid -> MaterialTheme.colorScheme.error
                                            meshMissing && !isWin -> MaterialTheme.colorScheme.onSurfaceVariant
                                            else -> rowColor
                                        },
                                        fontWeight = weight,
                                        modifier = Modifier.weight(0.98f)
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
    containerColor: Color = RotateyesDesign.recessedSurfaceColor(),
    contentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(7.dp),
        color = containerColor
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.5.sp,
                fontFeatureSettings = "tnum"
            ),
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            fontWeight = FontWeight.Medium,
            color = contentColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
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
            .padding(vertical = 7.dp),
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
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.Medium,
            color = valueColor,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f)
        )
    }
}

private const val GITHUB_REPO_URL = "https://github.com/Zack2006/Rotateyes"

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GitHubAttributionFooter() {
    val strings = LocalStrings.current
    val context = LocalContext.current
    val openRepo: () -> Unit = {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_REPO_URL))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure {
            Toast.makeText(context, strings.debugToastNoBrowser, Toast.LENGTH_SHORT).show()
        }
    }
    val copyRepo: () -> Unit = {
        runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("Rotateyes GitHub", GITHUB_REPO_URL))
            Toast.makeText(context, strings.debugToastCopiedRepo, Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(context, strings.debugToastCopyFailed, Toast.LENGTH_SHORT).show()
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp),
        shape = RotateyesDesign.TelemetryCardShape,
        color = RotateyesDesign.cardSurfaceColor(),
        border = RotateyesDesign.hairlineBorder()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = strings.debugFooterAuthor,
                    modifier = Modifier.align(Alignment.CenterVertically),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                StatusBadge(
                    text = strings.debugFooterTrustBadge,
                    modifier = Modifier.align(Alignment.CenterVertically)
                )
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button, onClick = openRepo),
                shape = RoundedCornerShape(10.dp),
                color = RotateyesDesign.recessedSurfaceColor()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Text(
                        text = GITHUB_REPO_URL,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = copyRepo,
                    border = RotateyesDesign.hairlineBorder(),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(strings.debugFooterCopyUrl, maxLines = 1, softWrap = false)
                }
                FilledTonalButton(
                    onClick = openRepo,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(strings.debugFooterOpenRepo, maxLines = 1, softWrap = false)
                }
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
        style = MaterialTheme.typography.labelSmall.copy(
            fontSize = 11.sp,
            fontFeatureSettings = "tnum"
        ),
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
    val strings = LocalStrings.current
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
                        label = strings.debugYieldBtn,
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
                        label = strings.debugYieldBtn,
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
                        label = strings.debugYieldBtn,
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
        isSecondaryAction -> MaterialTheme.colorScheme.secondaryContainer
        else -> RotateyesDesign.recessedSurfaceColor()
    }
    val contentColor = when {
        active -> MaterialTheme.colorScheme.onPrimaryContainer
        isSecondaryAction -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        border = if (active) RotateyesDesign.hairlineBorder(accent = true) else null
    ) {
        Box(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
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
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    )
}

@Composable
private fun DiagnosticBlock(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    containerColor: Color = RotateyesDesign.recessedSurfaceColor(),
    labelColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
    monospace: Boolean = true
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(11.dp),
        color = containerColor
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = labelColor
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                fontWeight = FontWeight.Medium,
                color = valueColor
            )
        }
    }
}

/** R8-safe stable outcome token for clipboard bug-report summaries (never relies on obfuscated simpleName). */
internal fun diagnosticOutcomeToken(outcome: ProbeOutcome): String = when (outcome) {
    is ProbeOutcome.FaceMatched -> "FaceMatched"
    is ProbeOutcome.InRollDeadzone -> "InRollDeadzone"
    is ProbeOutcome.Ambiguous180 -> "Ambiguous180"
    is ProbeOutcome.DisallowedOrientation -> "DisallowedOrientation"
    is ProbeOutcome.NoFaceFound -> if (outcome.isDark) "NoFaceFound(dark)" else "NoFaceFound"
    is ProbeOutcome.Skipped -> "Skipped"
    is ProbeOutcome.Failed -> "Failed"
}

/** Formats a text-only telemetry summary (zero pixels, zero PII) for clipboard bug reporting. */
private fun buildDiagnosticTextSummary(
    frozenAtLabel: String?,
    serviceState: ServiceState,
    displayGeo: DisplayGeometry,
    formFactor: DeviceFormFactor,
    currentOrientation: ScreenOrientation,
    sysRotSnapshot: SystemRotationSnapshot,
    backendLabel: String,
    sample: LiveDiagnosticSample,
    report: ProbeReport?
): String = buildString {
    appendLine("Rotateyes v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) Diagnostics")
    if (frozenAtLabel != null) appendLine("Snapshot: Frozen @ $frozenAtLabel")
    appendLine(
        "Device: ${formFactor.name} ${displayGeo.foldProfile.name} " +
            "${displayGeo.widthPx}x${displayGeo.heightPx} natLand=${displayGeo.isNaturalLandscape}"
    )
    appendLine(
        "State: ${serviceState.name} display=${displayGeo.currentOrientation.degrees}deg " +
            "fsm=${currentOrientation.degrees}deg sysA=${sysRotSnapshot.accelerometerRotation} " +
            "sysU=${sysRotSnapshot.userRotation} canWrite=${sysRotSnapshot.canWrite}"
    )
    appendLine("Channel: $backendLabel")
    appendLine(
        "Posture: flat=${sample.posture.isFlat} grav=${sample.posture.proposedGravity?.degrees} " +
            "tilt=${"%.1f".format(Locale.US, sample.posture.tiltFromCurrentDeg)}deg " +
            "uZ=${"%+.2f".format(Locale.US, sample.posture.unitZ)} " +
            "tier=${sample.posture.sensitivityProfile.name}"
    )
    appendLine(
        "Power: sensor=${sample.power.sensorTier.name} l1=${sample.power.l1CruisePercent}% " +
            "opens=${sample.power.sessionCameraOpens} darkBursts=${sample.power.sessionDarkBursts} " +
            "a11y=${sample.power.a11yMode.name} modelsHot=${sample.power.modelsResident}"
    )
    if (report != null) {
        appendLine(
            "LastProbe: trigger=${report.triggerReason.name} cam=#${report.cameraId} " +
                "sensor=${report.sensorOrientationDeg}deg(raw=${report.rawSensorOrientationDeg}) " +
                "natLand=${report.isNaturalLandscape} frame=${report.captureWidth}x${report.captureHeight} " +
                "hal=${formatHalRotateAndCropLabel(report.halRotateAndCropMode) ?: "none"} " +
                "luma=${"%.1f".format(Locale.US, report.meanLuma)} " +
                "cap=${report.captureMs}ms infer=${report.inferMs}ms total=${report.probeElapsedMs}ms"
        )
        appendLine("Verdict: ${diagnosticOutcomeToken(report.outcome)} prev=${report.previousOrientation.degrees} applied=${report.appliedOrientation.degrees}")
        if (report.orientationScores.isNotEmpty()) {
            val matrix = report.orientationScores.joinToString(" | ") { c ->
                "${c.orientation.degrees}deg:Y=${"%.2f".format(Locale.US, c.yunetScore)}" +
                    ",B=${"%.2f".format(Locale.US, c.blazeScore)}" +
                    ",M=${if (c.meshLogit <= -40f) "--" else "${"%+.1f".format(Locale.US, c.meshLogit)}${if (c.anatomyOrderValid) "ok" else "bad"}"}" +
                    ",F=${"%.2f".format(Locale.US, c.fusedScore)}"
            }
            appendLine("Matrix: $matrix")
        }
    }
}.trimEnd()
