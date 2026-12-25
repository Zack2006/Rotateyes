// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.BuildConfig
import dev.rotateyes.app.AppContainer
import dev.rotateyes.core.model.AnatomyLandmarks
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.OrientationScoreCard
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ScreenOrientation
import dev.rotateyes.core.model.ServiceState
import dev.rotateyes.service.LauncherGuardAccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.ByteBuffer

@Composable
fun DebugDiagnosticScreen(
    modifier: Modifier,
    container: AppContainer,
    cameraGranted: Boolean,
    onRequestCamera: () -> Unit
) {
    val state by container.stateMachine.state.collectAsStateWithLifecycle()
    val passThroughActive by container.stateMachine.isGravityPassThroughActive.collectAsStateWithLifecycle()
    val lastReport by container.stateMachine.lastReport.collectAsStateWithLifecycle()
    val accessibilityLive by LauncherGuardAccessibilityService.isRunning.collectAsStateWithLifecycle()
    val lastWindowDiag by LauncherGuardAccessibilityService.lastWindowDiagnostic.collectAsStateWithLifecycle()
    val recoveryTrace by container.recoveryTrace.collectAsStateWithLifecycle()
    val ruleTrace by container.ruleTrace.collectAsStateWithLifecycle()
    val capturingDebug by container.stateMachine.isDebugCaptureRunning.collectAsStateWithLifecycle()
    val busy = capturingDebug || state == ServiceState.CAPTURING || state == ServiceState.INFERRING
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current

    var diagRefreshTick by remember { mutableIntStateOf(0) }

    val frontCameras = rememberFrontCameras(container, cameraGranted, lastReport?.timestampMs to diagRefreshTick)
    val displayGeo = remember(lastReport?.timestampMs, diagRefreshTick) {
        container.currentDisplayGeometry()
    }
    val formFactor = remember(displayGeo, diagRefreshTick) {
        container.currentDeviceFormFactor(displayGeo)
    }
    val isFoldable = formFactor == dev.rotateyes.core.model.DeviceFormFactor.FOLDABLE
    val sysRotSnapshot = remember(lastReport?.timestampMs, diagRefreshTick) {
        container.readSystemRotationSnapshot()
    }
    val backendLabel = remember(lastReport?.timestampMs, diagRefreshTick, passThroughActive) {
        container.currentActiveBackendLabel()
    }
    val sensorDiag = remember(state, lastReport?.timestampMs, diagRefreshTick) {
        container.currentSensorDiagnosticSummary()
    }
    val hyperOsPopup = remember(diagRefreshTick) {
        dev.rotateyes.service.OemBackgroundStartHelper.isHyperOsBackgroundPopupAllowed(context)
    }

    // Automatically scrub and free any RAM-only diagnostic preview image when leaving this tab
    DisposableEffect(Unit) {
        onDispose {
            container.stateMachine.clearDebugPreview()
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 800.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "真机诊断（V${BuildConfig.VERSION_NAME}）",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            // Strict RAM-only privacy & zero-persistence deletion guarantee card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "仅驻内存 · 零落盘",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                    Text(
                        text = "预览图显示期间禁止截屏；离开页面、退至后台、重新抓拍或点击销毁时立即清除。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }

            // Live Display Geometry & Rotation Controller Diagnostics
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "实时状态与旋转通道",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        OutlinedButton(
                            onClick = { diagRefreshTick++ },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("刷新", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    MetricLine(
                        "设备形态",
                        "${formFactor.labelZh}" +
                            (if (isFoldable) " · ${displayGeo.foldProfile.labelZh}" else "") +
                            " · ${if (displayGeo.isNaturalLandscape) "自然横屏" else "自然竖屏"}"
                    )
                    MetricLine(
                        "逻辑尺寸",
                        "${displayGeo.widthPx}×${displayGeo.heightPx} · sw${displayGeo.smallestWidthDp.toInt()}dp"
                    )
                    MetricLine(
                        "当前方向",
                        "${displayGeo.currentOrientation.labelForDisplay(displayGeo.isNaturalLandscape)} (rot=${displayGeo.currentOrientation.surfaceRotation})"
                    )
                    MetricLine("姿态传感器", sensorDiag)
                    MetricLine(
                        "系统旋转",
                        "AUTO=${sysRotSnapshot.accelerometerRotation ?: "?"} · USER=${sysRotSnapshot.userRotation ?: "?"} · 写权限=${if (sysRotSnapshot.canWrite) "✓" else "✗"}"
                    )
                    MetricLine("接管通道", backendLabel)
                    MetricLine("同向放行", if (passThroughActive) "放行中" else "未放行")
                    MetricLine("窗口无障碍", if (accessibilityLive) "运行中 · $lastWindowDiag" else "未开启")
                    MetricLine("应用规则", "${ruleTrace} · ${container.overlayController.lastOverlayStatus}")
                    if (hyperOsPopup != null) {
                        MetricLine("后台弹出界面", if (hyperOsPopup) "已允许（澎湃 OS）" else "未允许（重启无法无感拉起）")
                    }
                    MetricLine("自启诊断", recoveryTrace)

                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "直测方向通道：",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    ScreenOrientation.entries.forEach { target ->
                        OutlinedButton(
                            onClick = {
                                container.applyDiagnosticOrientation(target)
                                scope.launch {
                                    delay(350L)
                                    diagRefreshTick++
                                }
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp)
                        ) {
                            Text("${target.degrees}°", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            container.yieldDiagnosticRotation()
                            scope.launch {
                                delay(250L)
                                diagRefreshTick++
                            }
                        },
                        modifier = Modifier.weight(1.2f),
                        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp)
                    ) {
                        Text("交还", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }

        // Front-camera hardware status
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = if (isFoldable) {
                        "前摄硬件状态（当前：${displayGeo.foldProfile.labelZh}）"
                    } else {
                        "前摄硬件状态"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                if (frontCameras.isEmpty()) {
                    Text(
                        text = "未发现可用前置摄像头",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    frontCameras.forEach { cam ->
                        val status = if (cam.isAvailable) "空闲可用" else "不可用/占用中"
                        Text(
                            text = "• 前摄 #${cam.id} · 安装角 ${cam.sensorOrientationDeg}° · $status",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }

        if (!cameraGranted) {
            Button(onClick = onRequestCamera, modifier = Modifier.fillMaxWidth()) {
                Text("先授予相机权限")
            }
        } else {
            Button(
                onClick = {
                    container.stateMachine.clearDebugPreview()
                    container.runDebugCapture()
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (busy) "抓拍与三模型四向识别中..." else "立即单次抓拍并诊断")
            }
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
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "内存预览帧（${imgW}×${imgH}，未落盘）",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            OutlinedButton(
                                onClick = { container.stateMachine.clearDebugPreview() }
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = null)
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("立即销毁预览帧", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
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
                                    bitmap = bitmap.asImageBitmap(),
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
                                                style = Stroke(width = 3.5f)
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
                                                strokeWidth = 5f
                                            )
                                            drawCircle(color = Color(0xFFEF4444), radius = 7f, center = re)
                                            drawCircle(color = Color(0xFF3B82F6), radius = 7f, center = le)
                                            drawCircle(color = Color(0xFFFACC15), radius = 6f, center = nose)
                                            drawCircle(color = Color(0xFFE879F9), radius = 6f, center = rm)
                                            drawCircle(color = Color(0xFFE879F9), radius = 6f, center = lm)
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
                                                strokeWidth = 4f
                                            )
                                            drawCircle(color = Color(0xFF10B981), radius = 9f, center = fh)
                                            drawCircle(color = Color(0xFFF97316), radius = 9f, center = ch)
                                            drawCircle(color = Color(0xFF14B8A6), radius = 7f, center = rEar)
                                            drawCircle(color = Color(0xFF14B8A6), radius = 7f, center = lEar)
                                            drawCircle(color = Color(0xFFF43F5E), radius = 6f, center = lip)
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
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

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("诊断指标", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    MetricLine("判定结论", report.decisionSummary)
                    MetricLine("触发来源", report.triggerReason.labelZh)
                    MetricLine(
                        "使用屏幕 / 前摄",
                        "${report.displayProfile.labelZh} / " +
                            if (report.cameraId.isNotBlank()) "前摄 #${report.cameraId}" else "默认前摄"
                    )
                    MetricLine("前摄 SENSOR_ORIENTATION", "${report.sensorOrientationDeg}°")
                    MetricLine("Camera2 抓拍耗时", "${report.captureMs} ms")
                    MetricLine("三模型四向推理总耗时", "${report.inferMs} ms（${report.totalPasses} 轮）")
                    MetricLine("画面平均亮度 (Y)", "${"%.1f".format(report.meanLuma)} / 255")
                    MetricLine("暗光二段增强", if (report.usedLowLightBoost) "已触发" else "未触发")
                    MetricLine("半脸/边缘局部补全", if (report.usedPartialFaceExpansion) "已启用（Pass 3 镜像补全）" else "未触发（常规直出）")
                    when (val o = report.outcome) {
                        is ProbeOutcome.FaceMatched -> {
                            MetricLine(
                                "胜出方向 / 旋转角",
                                "${o.orientation.labelForDisplay(displayGeo.isNaturalLandscape)} / ${o.cwRotateDeg}°"
                            )
                            MetricLine("综合分 / 领先180°优势", "${"%.3f".format(o.fusedScore)} / +${"%.3f".format(o.marginVsOpposite)}")
                            MetricLine("残余歪头角 (Roll)", "${"%.2f".format(o.residualRollDeg)}°")
                        }
                        is ProbeOutcome.InRollDeadzone -> {
                            MetricLine(
                                "死区候选方向",
                                "${o.candidateOrientation.labelForDisplay(displayGeo.isNaturalLandscape)} / ${o.cwRotateDeg}°"
                            )
                            MetricLine("残余歪头角 (Roll)", "${"%.2f".format(o.residualRollDeg)}°")
                        }
                        is ProbeOutcome.Ambiguous180 -> {
                            MetricLine(
                                "正反冲突防护",
                                "${o.bestOrientation.shortLabel}(${"%.2f".format(o.bestFusedScore)}) vs ${o.oppositeOrientation.shortLabel}(${"%.2f".format(o.oppositeFusedScore)})"
                            )
                        }
                        is ProbeOutcome.DisallowedOrientation -> {
                            MetricLine("检测方向（已禁）", "${o.detectedOrientation.labelZh} (${"%.2f".format(o.fusedScore)})")
                        }
                        is ProbeOutcome.NoFaceFound -> {
                            MetricLine("检测结果", if (o.isDark) "暗光无人脸" else "未检测到人脸")
                        }
                        is ProbeOutcome.Skipped -> MetricLine("跳过原因", o.reason)
                        is ProbeOutcome.Failed -> MetricLine("错误信息", o.error)
                    }
                }
            }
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
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "四方向三模型对比得分（防 180° 倒置）",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("方向", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1.3f))
                Text("YuNet", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(0.9f))
                Text("Blaze", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(0.9f))
                Text("Mesh", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1.0f))
                Text("综合", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(0.9f))
            }
            HorizontalDivider()
            scores.forEach { card ->
                val isWin = card.orientation == winningOrientation
                val color = if (isWin) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                val weight = if (isWin) FontWeight.Bold else FontWeight.Normal
                val meshStr = if (card.meshLogit <= -40f) {
                    "--"
                } else {
                    "${"%+.1f".format(card.meshLogit)}${if (card.anatomyOrderValid) "✓" else "✗"}"
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        text = (if (isWin) "★ " else "   ") + card.orientation.shortLabelForDisplay(isNaturalLandscape),
                        style = MaterialTheme.typography.bodySmall,
                        color = color,
                        fontWeight = weight,
                        modifier = Modifier.weight(1.3f)
                    )
                    Text(
                        text = "%.2f".format(card.yunetScore),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = color,
                        fontWeight = weight,
                        modifier = Modifier.weight(0.9f)
                    )
                    Text(
                        text = "%.2f".format(card.blazeScore),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = color,
                        fontWeight = weight,
                        modifier = Modifier.weight(0.9f)
                    )
                    Text(
                        text = meshStr,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = color,
                        fontWeight = weight,
                        modifier = Modifier.weight(1.0f)
                    )
                    Text(
                        text = "%.2f".format(card.fusedScore),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = color,
                        fontWeight = weight,
                        modifier = Modifier.weight(0.9f)
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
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
            fontWeight = FontWeight.Medium
        )
    }
}
