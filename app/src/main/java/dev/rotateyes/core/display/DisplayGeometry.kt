package dev.rotateyes.core.display

import dev.rotateyes.core.camera.FoldableCameraSelector
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.LauncherRotationPolicy
import dev.rotateyes.core.model.ScreenOrientation

/**
 * Pure-Kotlin snapshot of the active logical display's physical geometry, natural orientation
 * (portrait-natural vs landscape-natural such as Xiaomi 18 Fold 2364x1672 inner screen),
 * Android large-screen breakpoint (smallestWidthDp >= 600dp where Android 12L-17 enables
 * ignore-orientation-request), and fold profile.
 */
data class DisplayGeometry(
    val widthPx: Int,
    val heightPx: Int,
    val density: Float,
    val naturalWidthPx: Int,
    val naturalHeightPx: Int,
    val currentOrientation: ScreenOrientation,
    val foldProfile: DisplayFoldProfile,
    val smallestWidthDp: Float,
    val isLargeScreen: Boolean,
    val isNaturalLandscape: Boolean
) {
    /**
     * Maps a [ScreenOrientation] (relative to the display's natural ROTATION_0) into the exact
     * Android [android.content.pm.ActivityInfo.SCREEN_ORIENTATION_*] constant matching AOSP
     * DisplayRotation.configure(naturalWidth, naturalHeight).
     *
     * Constants match android.content.pm.ActivityInfo verbatim so this stays 100% JVM-testable:
     * - SCREEN_ORIENTATION_LANDSCAPE = 0
     * - SCREEN_ORIENTATION_PORTRAIT = 1
     * - SCREEN_ORIENTATION_REVERSE_LANDSCAPE = 8
     * - SCREEN_ORIENTATION_REVERSE_PORTRAIT = 9
     */
    fun toActivityOrientation(target: ScreenOrientation): Int {
        return if (!isNaturalLandscape) {
            when (target) {
                ScreenOrientation.PORTRAIT -> ACTIVITY_ORIENTATION_PORTRAIT
                ScreenOrientation.LANDSCAPE -> ACTIVITY_ORIENTATION_LANDSCAPE
                ScreenOrientation.REVERSE_PORTRAIT -> ACTIVITY_ORIENTATION_REVERSE_PORTRAIT
                ScreenOrientation.REVERSE_LANDSCAPE -> ACTIVITY_ORIENTATION_REVERSE_LANDSCAPE
            }
        } else {
            // AOSP DisplayRotation (width > height):
            // ROTATION_0   = mLandscapeRotation   (SCREEN_ORIENTATION_LANDSCAPE)
            // ROTATION_90  = mUpsideDownRotation  (SCREEN_ORIENTATION_REVERSE_PORTRAIT)
            // ROTATION_180 = mSeascapeRotation    (SCREEN_ORIENTATION_REVERSE_LANDSCAPE)
            // ROTATION_270 = mPortraitRotation    (SCREEN_ORIENTATION_PORTRAIT)
            when (target) {
                ScreenOrientation.PORTRAIT -> ACTIVITY_ORIENTATION_LANDSCAPE
                ScreenOrientation.LANDSCAPE -> ACTIVITY_ORIENTATION_REVERSE_PORTRAIT
                ScreenOrientation.REVERSE_PORTRAIT -> ACTIVITY_ORIENTATION_REVERSE_LANDSCAPE
                ScreenOrientation.REVERSE_LANDSCAPE -> ACTIVITY_ORIENTATION_PORTRAIT
            }
        }
    }

    /**
     * Whether 180° (Surface.ROTATION_180) should be permitted during 4-way visual arbitration.
     * On landscape-natural screens (e.g. Xiaomi 18 Fold unfolded 2364x1672), ROTATION_180 is
     * normal reverse-landscape rather than upside-down portrait; and unfolded inner screens
     * natively support all 4 orientations.
     */
    fun shouldAllowRotation180(allowReversePortraitSetting: Boolean): Boolean {
        return allowReversePortraitSetting ||
            isNaturalLandscape ||
            foldProfile == DisplayFoldProfile.INNER_UNFOLDED
    }

    companion object {
        const val ACTIVITY_ORIENTATION_LANDSCAPE = 0
        const val ACTIVITY_ORIENTATION_PORTRAIT = 1
        const val ACTIVITY_ORIENTATION_REVERSE_LANDSCAPE = 8
        const val ACTIVITY_ORIENTATION_REVERSE_PORTRAIT = 9
        const val LARGE_SCREEN_SW_DP = 600f

        fun fromMetrics(
            widthPx: Int,
            heightPx: Int,
            density: Float,
            surfaceRotation: Int
        ): DisplayGeometry {
            val orientation = ScreenOrientation.fromSurfaceRotation(surfaceRotation)
            val safeDensity = if (density > 0f) density else 1f
            val isSidewaysFromNatural = orientation == ScreenOrientation.LANDSCAPE ||
                orientation == ScreenOrientation.REVERSE_LANDSCAPE
            val natW = if (isSidewaysFromNatural) heightPx else widthPx
            val natH = if (isSidewaysFromNatural) widthPx else heightPx
            val minPx = minOf(widthPx, heightPx).coerceAtLeast(0).toFloat()
            val swDp = minPx / safeDensity
            val profile = FoldableCameraSelector.classifyDisplayProfile(widthPx, heightPx, safeDensity)
            return DisplayGeometry(
                widthPx = widthPx,
                heightPx = heightPx,
                density = safeDensity,
                naturalWidthPx = natW,
                naturalHeightPx = natH,
                currentOrientation = orientation,
                foldProfile = profile,
                smallestWidthDp = swDp,
                isLargeScreen = swDp >= LARGE_SCREEN_SW_DP,
                isNaturalLandscape = natW > natH
            )
        }
    }
}

enum class WindowCategory {
    HOME_OR_RECENTS,
    NORMAL_APP,
    IGNORE
}

/**
 * Pure-Kotlin launcher / recents foreground window classifier and protection policy helper.
 */
object LauncherGuardPolicy {

    /**
     * Decides whether Home Screen / Recents multitasking should be protected from sideways/upside-down
     * forced rotation under the user's [policy] and current [foldProfile].
     */
    fun shouldGuardLauncher(
        policy: LauncherRotationPolicy,
        foldProfile: DisplayFoldProfile
    ): Boolean = when (policy) {
        LauncherRotationPolicy.RESPECT_SYSTEM_AUTO -> foldProfile == DisplayFoldProfile.OUTER_OR_SLAB
        LauncherRotationPolicy.ALWAYS_LOCK_NATURAL -> true
        LauncherRotationPolicy.ALLOW_FOLLOW_FACE -> false
    }

    /**
     * Classifies an Android Accessibility window event using ONLY package name, class name,
     * and optional system event announcement text (zero screen view-tree reading).
     */
    fun classifyWindow(
        packageName: String?,
        className: String?,
        homePackages: Set<String>,
        eventHintText: String? = null
    ): WindowCategory {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty()) return WindowCategory.IGNORE
        val cls = className?.trim().orEmpty()
        val clsLower = cls.lowercase()
        val pkgLower = pkg.lowercase()
        val hintLower = eventHintText?.trim().orEmpty().lowercase()

        // Ignore our own invisible trampoline and IMEs/keyboards
        if (cls.contains("ForegroundTrampolineActivity")) return WindowCategory.IGNORE
        if (clsLower.contains("inputmethod") ||
            clsLower.contains("softinput") ||
            pkgLower.contains("inputmethod") ||
            pkgLower.contains(".ime") ||
            pkgLower.contains("gboard") ||
            pkgLower.contains("sogou.input") ||
            pkgLower.contains("baidu.input") ||
            pkgLower.contains("iflytek.input")
        ) {
            return WindowCategory.IGNORE
        }

        // Default system Home launcher (on HyperOS/MIUI `com.miui.home` hosts BOTH Home and Recents;
        // check BEFORE PopupWindow filtering because OEM Recents overlays sometimes use PopupWindow/FrameLayout)
        if (pkg in homePackages) {
            if (clsLower.contains("toast") || clsLower.contains("volume")) {
                return WindowCategory.IGNORE
            }
            return WindowCategory.HOME_OR_RECENTS
        }

        // SystemUI: ignore status bar / notification shade / quick settings, EXCEPT Recents / Overview
        if (pkg == "com.android.systemui") {
            val isRecentsHint = clsLower.contains("recents") ||
                clsLower.contains("overview") ||
                clsLower.contains("taskstack") ||
                clsLower.contains("taskview") ||
                hintLower.contains("最近任务") ||
                hintLower.contains("多任务") ||
                hintLower.contains("recents") ||
                hintLower.contains("overview")
            return if (isRecentsHint) {
                WindowCategory.HOME_OR_RECENTS
            } else {
                WindowCategory.IGNORE
            }
        }

        // Explicit OEM standalone Recents / Overview activities outside default Home package
        if (clsLower.contains("recentsactivity") ||
            clsLower.contains("recentsview") ||
            clsLower.contains("fallbackrecents") ||
            clsLower.contains("overviewactivity") ||
            clsLower.contains("taskstackview")
        ) {
            return WindowCategory.HOME_OR_RECENTS
        }

        // Ignore transient overlays, volume sliders, toasts, and framework chooser dialogs
        if (clsLower.contains("toast") ||
            clsLower.contains("volume") ||
            clsLower.contains("popupwindow") ||
            pkg == "android" ||
            pkg == "com.android.permissioncontroller"
        ) {
            return WindowCategory.IGNORE
        }

        return WindowCategory.NORMAL_APP
    }

    /**
     * Resolves the effective rotation override for the active foreground window by combining
     * explicit per-app custom rules with the global Launcher/Recents protection policy.
     *
     * Explicit per-app rules always take precedence over default Launcher protection;
     * [AppRotationRule.DEFAULT] defers to the global AI switch (with Launcher protection when on Home/Recents).
     */
    fun resolveForegroundOverride(
        rule: AppRotationRule,
        isHomeOrRecents: Boolean,
        launcherPolicy: LauncherRotationPolicy,
        foldProfile: DisplayFoldProfile
    ): EffectiveForegroundOverride {
        return when (rule) {
            AppRotationRule.FOLLOW_ROTATEYES -> EffectiveForegroundOverride.None
            AppRotationRule.SYSTEM_NATIVE -> EffectiveForegroundOverride.SystemNative
            AppRotationRule.SYSTEM_AUTO_ROTATE -> EffectiveForegroundOverride.ForceSystemAutoRotate
            AppRotationRule.LOCK_CURRENT -> EffectiveForegroundOverride.LockCurrent
            AppRotationRule.FORCE_PORTRAIT -> EffectiveForegroundOverride.ForceFixed(ScreenOrientation.PORTRAIT)
            AppRotationRule.FORCE_LANDSCAPE_LEFT -> EffectiveForegroundOverride.ForceFixed(ScreenOrientation.LANDSCAPE)
            AppRotationRule.FORCE_REVERSE_PORTRAIT -> EffectiveForegroundOverride.ForceFixed(ScreenOrientation.REVERSE_PORTRAIT)
            AppRotationRule.FORCE_LANDSCAPE_RIGHT -> EffectiveForegroundOverride.ForceFixed(ScreenOrientation.REVERSE_LANDSCAPE)
            AppRotationRule.DEFAULT -> {
                if (isHomeOrRecents && shouldGuardLauncher(launcherPolicy, foldProfile)) {
                    EffectiveForegroundOverride.LauncherNaturalLock
                } else {
                    EffectiveForegroundOverride.None
                }
            }
        }
    }
}

sealed class EffectiveForegroundOverride {
    /** No custom override; let Rotateyes AI (when running) or native OS (when stopped) govern. */
    data object None : EffectiveForegroundOverride()

    /** Guard portrait-only Home/Recents by withdrawing overlay & holding natural 0°. */
    data object LauncherNaturalLock : EffectiveForegroundOverride()

    /** Whitelist skip: yield completely to Android's native auto-rotate / lock toggle. */
    data object SystemNative : EffectiveForegroundOverride()

    /** Temporarily force Android accelerometer auto-rotate ON while inside this app. */
    data object ForceSystemAutoRotate : EffectiveForegroundOverride()

    /** Freeze whatever live display orientation was active when entering this app. */
    data object LockCurrent : EffectiveForegroundOverride()

    /** Force a specific orientation (0°/90°/180°/270°) regardless of face AI or gyroscope. */
    data class ForceFixed(val orientation: ScreenOrientation) : EffectiveForegroundOverride()

    fun suspendsFaceProbes(): Boolean = when (this) {
        None, LauncherNaturalLock -> false
        SystemNative, ForceSystemAutoRotate, LockCurrent, is ForceFixed -> true
    }

    fun shortLabelZh(): String = when (this) {
        None -> ""
        LauncherNaturalLock -> "桌面防乱序"
        SystemNative -> "应用白名单(听系统)"
        ForceSystemAutoRotate -> "应用规则(听陀螺仪)"
        LockCurrent -> "应用规则(纯锁定)"
        is ForceFixed -> "应用规则(${orientation.shortLabel})"
    }
}

/**
 * Lightweight zero-dependency persistence codec for per-app rules (`package=RULE_NAME` per line).
 */
object PerAppRuleCodec {
    fun encode(rules: Map<String, AppRotationRule>): String {
        if (rules.isEmpty()) return ""
        return rules.entries
            .filter { it.key.isNotBlank() && it.value != AppRotationRule.DEFAULT }
            .sortedBy { it.key }
            .joinToString("\n") { (pkg, rule) -> "$pkg=${rule.name}" }
    }

    fun decode(raw: String?): Map<String, AppRotationRule> {
        if (raw.isNullOrBlank()) return emptyMap()
        val result = LinkedHashMap<String, AppRotationRule>()
        for (line in raw.lineSequence()) {
            val idx = line.indexOf('=')
            if (idx <= 0 || idx >= line.length - 1) continue
            val pkg = line.substring(0, idx).trim()
            val rule = AppRotationRule.fromNameOrDefault(line.substring(idx + 1).trim())
            if (pkg.isNotEmpty() && rule != AppRotationRule.DEFAULT) {
                result[pkg] = rule
            }
        }
        return result
    }
}
