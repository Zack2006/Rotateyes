// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.rotation

import dev.rotateyes.core.display.DisplayGeometry
import dev.rotateyes.core.model.ScreenOrientation

internal enum class RuleStatus {
    NONE, PENDING, MATCHED, WRONG_DIRECTION, BACKEND_MISMATCH, MISSING_PERMISSION,
    OUT_OF_SCOPE, GRAVITY, SYSTEM, MASTER, KEEP_CURRENT, ROTATEYES, INACTIVE
}

/** Last result only. Never persist foreground packages or derive state from localized text. */
internal data class RuleTrace(val packageName: String, val status: RuleStatus, val details: String)

/** A requested USER_ROTATION or an attached window is not proof that the display rotated. */
internal data class FixedRotationCheck(
    val packageName: String,
    val target: ScreenOrientation,
    val geometry: DisplayGeometry,
    val settings: SystemRotationSnapshot,
    val canOverlay: Boolean,
    val overlayMatches: Boolean,
    val overlayStatus: String
) {
    private val displayMatches get() = geometry.currentOrientation == target
    private val systemMatches get() = !settings.canWrite ||
        (settings.accelerometerRotation == 0 && settings.userRotation == target.surfaceRotation)

    val status: RuleStatus get() = when {
        !settings.canWrite && !canOverlay -> RuleStatus.MISSING_PERMISSION
        !displayMatches -> RuleStatus.WRONG_DIRECTION
        !systemMatches || (canOverlay && !overlayMatches) -> RuleStatus.BACKEND_MISMATCH
        else -> RuleStatus.MATCHED
    }

    val needsRepair get() = status == RuleStatus.WRONG_DIRECTION || status == RuleStatus.BACKEND_MISMATCH

    fun summary(): String = buildString {
        append(packageName).append(" · ").append(geometry.foldProfile.labelZh)
        append("\n目标 ").append(target.shortLabelForDisplay(geometry.isNaturalLandscape))
        append(" · 实际 ").append(geometry.currentOrientation.shortLabelForDisplay(geometry.isNaturalLandscape))
        append(" · ").append(when {
            !settings.canWrite && !canOverlay -> "缺少方向控制权限"
            !displayMatches -> "屏幕方向未匹配"
            !systemMatches -> "系统锁定值被改写"
            canOverlay && !overlayMatches -> "悬浮窗未就绪"
            else -> "方向已匹配"
        })
        append("\n")
        if (settings.canWrite) {
            append("AUTO=").append(settings.accelerometerRotation ?: "?")
            append(" · USER=").append(settings.userRotation ?: "?")
        } else append("无系统写权限")
        append(" · ").append(when {
            !canOverlay -> "无悬浮窗权限"
            overlayMatches -> "悬浮窗已挂载"
            else -> overlayStatus
        })
    }
}
