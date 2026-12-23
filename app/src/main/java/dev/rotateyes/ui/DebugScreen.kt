package dev.rotateyes.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.rotateyes.app.AppContainer
import dev.rotateyes.core.model.FaceDetection
import dev.rotateyes.core.model.ProbeOutcome
import dev.rotateyes.core.model.ServiceState
import java.nio.ByteBuffer

@Composable
fun DebugDiagnosticScreen(
    modifier: Modifier,
    container: AppContainer,
    cameraGranted: Boolean,
    onRequestCamera: () -> Unit
) {
    val state by container.stateMachine.state.collectAsStateWithLifecycle()
    val lastReport by container.stateMachine.lastReport.collectAsStateWithLifecycle()
    val busy = state == ServiceState.CAPTURING || state == ServiceState.INFERRING

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "真机视觉校准与性能诊断",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "点击下方按钮将执行一次完整的 Camera2 单帧抓拍 + ncnn YuNet 多方向离线探测，并叠加绘制检测到的双眼连线、5 点关键点与 Roll 角（仅驻留内存展示，不落盘）。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (!cameraGranted) {
            Button(onClick = onRequestCamera, modifier = Modifier.fillMaxWidth()) {
                Text("先授予相机权限")
            }
        } else {
            Button(
                onClick = { container.runDebugCapture() },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (busy) "抓拍与识别中..." else "立即单次抓拍并诊断")
            }
        }

        val report = lastReport
        if (report != null) {
            // Render captured low-res rotated frame + landmarks overlay if available
            val rgba = report.debugRgbaBytes
            val imgW = report.debugWidth
            val imgH = report.debugHeight
            if (rgba != null && imgW > 0 && imgH > 0 && rgba.size == imgW * imgH * 4) {
                val bitmap = remember(report.timestampMs, imgW, imgH) {
                    Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888).apply {
                        copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
                    }
                }
                val detection: FaceDetection? = when (val o = report.outcome) {
                    is ProbeOutcome.FaceMatched -> o.detection
                    is ProbeOutcome.InRollDeadzone -> o.detection
                    else -> null
                }

                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "命中候选帧（${imgW}×${imgH}，未镜像前摄输入）",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(imgW.toFloat() / imgH.toFloat())
                                .background(Color.Black),
                            contentAlignment = Alignment.Center
                        ) {
                            Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = "抓拍调试帧",
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.FillBounds
                            )
                            if (detection != null) {
                                Canvas(modifier = Modifier.fillMaxSize()) {
                                    val sx = size.width / imgW.toFloat()
                                    val sy = size.height / imgH.toFloat()

                                    // Face bounding box
                                    drawRect(
                                        color = Color(0xFF22C55E),
                                        topLeft = Offset(detection.x * sx, detection.y * sy),
                                        size = Size(detection.width * sx, detection.height * sy),
                                        style = Stroke(width = 4f)
                                    )

                                    val re = Offset(detection.rightEye.x * sx, detection.rightEye.y * sy)
                                    val le = Offset(detection.leftEye.x * sx, detection.leftEye.y * sy)
                                    val nose = Offset(detection.nose.x * sx, detection.nose.y * sy)
                                    val rm = Offset(detection.rightMouth.x * sx, detection.rightMouth.y * sy)
                                    val lm = Offset(detection.leftMouth.x * sx, detection.leftMouth.y * sy)

                                    // Eye-line vector (cyan)
                                    drawLine(
                                        color = Color(0xFF38BDF8),
                                        start = re,
                                        end = le,
                                        strokeWidth = 5f
                                    )
                                    // 5 landmarks: rightEye(red), leftEye(blue), nose(yellow), mouth(magenta)
                                    drawCircle(color = Color(0xFFEF4444), radius = 8f, center = re)
                                    drawCircle(color = Color(0xFF3B82F6), radius = 8f, center = le)
                                    drawCircle(color = Color(0xFFFACC15), radius = 7f, center = nose)
                                    drawCircle(color = Color(0xFFE879F9), radius = 7f, center = rm)
                                    drawCircle(color = Color(0xFFE879F9), radius = 7f, center = lm)
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "红点=右眼(图左) · 蓝点=左眼(图右) · 青线=双眼连线 · 黄点=鼻尖 · 紫点=嘴角",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Detailed telemetry card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("诊断指标", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    MetricLine("判定结论", report.decisionSummary)
                    MetricLine("触发来源", report.triggerReason.labelZh)
                    MetricLine("前摄 SENSOR_ORIENTATION", "${report.sensorOrientationDeg}°")
                    MetricLine("Camera2 抓拍耗时", "${report.captureMs} ms")
                    MetricLine("ncnn YuNet 推理耗时", "${report.inferMs} ms（共 ${report.totalPasses} 轮探测）")
                    MetricLine("画面平均亮度 (Y)", "${"%.1f".format(report.meanLuma)} / 255")
                    MetricLine("暗光二段增强", if (report.usedLowLightBoost) "已触发" else "未触发")
                    when (val o = report.outcome) {
                        is ProbeOutcome.FaceMatched -> {
                            MetricLine("命中方向 / 顺时针旋转", "${o.orientation.labelZh} / ${o.cwRotateDeg}°")
                            MetricLine("人脸置信度", "${"%.3f".format(o.detection.score)}")
                            MetricLine("残余歪头角 (Roll)", "${"%.2f".format(o.residualRollDeg)}°")
                        }
                        is ProbeOutcome.InRollDeadzone -> {
                            MetricLine("死区候选方向", "${o.candidateOrientation.labelZh} / ${o.cwRotateDeg}°")
                            MetricLine("残余歪头角 (Roll)", "${"%.2f".format(o.residualRollDeg)}°")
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
