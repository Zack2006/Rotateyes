package dev.rotateyes.core.display

import dev.rotateyes.core.camera.FoldableCameraSelector
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.LauncherRotationPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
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
    /** System Home launcher desktop workspace (outer screen desktop must NEVER corrupt into landscape). */
    HOME_DESKTOP,

    /** System Recents / Overview multitasking switcher (must stay animation-coherent with prior app). */
    RECENTS_OVERVIEW,

    /** Regular foreground app window. */
    NORMAL_APP,

    /** Transient overlays, IME keyboard, volume slider, notification shade, toasts. */
    IGNORE;

    fun isHomeOrRecents(): Boolean = this == HOME_DESKTOP || this == RECENTS_OVERVIEW
}

/**
 * Pure-Kotlin foreground window classifier and Inner/Outer Desktop & Recents policy resolver.
 */
object LauncherGuardPolicy {

    /**
     * Backward-compatible helper for legacy policy checks.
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
     * Classifies an Android Accessibility window event into [WindowCategory.HOME_DESKTOP],
     * [WindowCategory.RECENTS_OVERVIEW], [WindowCategory.NORMAL_APP], or [WindowCategory.IGNORE]
     * using ONLY package name, class name, and optional system announcement text (zero view-tree access).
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

        val isExplicitRecentsClass = clsLower.contains("recents") ||
            clsLower.contains("overview") ||
            clsLower.contains("taskstack") ||
            clsLower.contains("taskview")
        val isRecentsHintText = hintLower.contains("最近任务") ||
            hintLower.contains("多任务") ||
            hintLower.contains("recents") ||
            hintLower.contains("overview")

        // 1. Default system Home launcher (on HyperOS/MIUI `com.miui.home` hosts BOTH Home and Recents)
        if (pkg in homePackages) {
            if (clsLower.contains("toast") || clsLower.contains("volume")) {
                return WindowCategory.IGNORE
            }
            if (isExplicitRecentsClass || isRecentsHintText) {
                return WindowCategory.RECENTS_OVERVIEW
            }
            return WindowCategory.HOME_DESKTOP
        }

        // 2. SystemUI: ignore status bar / notification shade / quick settings, EXCEPT Recents / Overview
        if (pkg == "com.android.systemui") {
            return if (isExplicitRecentsClass || isRecentsHintText) {
                WindowCategory.RECENTS_OVERVIEW
            } else {
                WindowCategory.IGNORE
            }
        }

        // 3. Explicit OEM standalone Recents / Overview activities outside default Home package
        if (clsLower.contains("recentsactivity") ||
            clsLower.contains("recentsview") ||
            clsLower.contains("fallbackrecents") ||
            clsLower.contains("overviewactivity") ||
            clsLower.contains("taskstackview")
        ) {
            return WindowCategory.RECENTS_OVERVIEW
        }

        // 4. Ignore transient overlays, volume sliders, toasts, and framework chooser dialogs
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
     * Resolves the effective rotation override for the active foreground window by combining:
     * 1. Explicit per-app custom rules (highest precedence),
     * 2. Separated [InnerLauncherPolicy] (unfolded large screen >=600dp) vs
     *    [OuterLauncherRecentsPolicy] (folded cover screen / slab phone),
     * 3. Distinct handling for [WindowCategory.HOME_DESKTOP] vs [WindowCategory.RECENTS_OVERVIEW].
     */
    fun resolveForegroundOverride(
        rule: AppRotationRule,
        windowCategory: WindowCategory,
        outerPolicy: OuterLauncherRecentsPolicy,
        innerPolicy: InnerLauncherPolicy,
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
                if (!windowCategory.isHomeOrRecents()) {
                    EffectiveForegroundOverride.None
                } else if (foldProfile == DisplayFoldProfile.INNER_UNFOLDED) {
                    when (innerPolicy) {
                        InnerLauncherPolicy.ALLOW_ROTATE -> EffectiveForegroundOverride.None
                        InnerLauncherPolicy.LOCK_NATURAL -> EffectiveForegroundOverride.LauncherNaturalLock
                    }
                } else {
                    when (outerPolicy) {
                        OuterLauncherRecentsPolicy.COHERENT_NATIVE ->
                            EffectiveForegroundOverride.LauncherWithdrawOverlayOnly
                        OuterLauncherRecentsPolicy.LOCK_DESKTOP_ONLY -> {
                            if (windowCategory == WindowCategory.HOME_DESKTOP) {
                                EffectiveForegroundOverride.LauncherNaturalLock
                            } else {
                                EffectiveForegroundOverride.LauncherWithdrawOverlayOnly
                            }
                        }
                        OuterLauncherRecentsPolicy.LOCK_DESKTOP_AND_RECENTS ->
                            EffectiveForegroundOverride.LauncherNaturalLock
                        OuterLauncherRecentsPolicy.NO_PROTECTION ->
                            EffectiveForegroundOverride.None
                    }
                }
            }
        }
    }
}

sealed class EffectiveForegroundOverride {
    /** No custom override; let Rotateyes AI (when running) or native OS (when stopped) govern. */
    data object None : EffectiveForegroundOverride()

    /**
     * Withdraws any Layer-1 overlay immediately while keeping `USER_ROTATION` coherent with the
     * previous foreground app so native Recents (landscape/portrait) and native outer-screen
     * "Landscape App -> Portrait Home" reverse animations stay 100% glitch-free.
     */
    data object LauncherWithdrawOverlayOnly : EffectiveForegroundOverride()

    /** Withdraws any Layer-1 overlay AND forces `USER_ROTATION = 0 / AUTO = 0` upright natural 0°. */
    data object LauncherNaturalLock : EffectiveForegroundOverride()

    /** Whitelist skip: yield completely to Android's native auto-rotate / lock toggle. */
    data object SystemNative : EffectiveForegroundOverride()

    /** Temporarily force Android accelerometer auto-rotate ON while inside this app. */
    data object ForceSystemAutoRotate : EffectiveForegroundOverride()

    /** Freeze whatever live display orientation was active when entering this app. */
    data object LockCurrent : EffectiveForegroundOverride()

    /** Force a specific orientation (0°/90°/180°/270°) regardless of face AI or gyroscope. */
    data class ForceFixed(val orientation: ScreenOrientation) : EffectiveForegroundOverride()

    fun isLauncherGuard(): Boolean = this == LauncherNaturalLock || this == LauncherWithdrawOverlayOnly

    fun suspendsFaceProbes(): Boolean = when (this) {
        None, LauncherNaturalLock, LauncherWithdrawOverlayOnly -> false
        SystemNative, ForceSystemAutoRotate, LockCurrent, is ForceFixed -> true
    }

    fun shortLabelZh(): String = when (this) {
        None -> ""
        LauncherWithdrawOverlayOnly -> "桌面/多任务连贯保护"
        LauncherNaturalLock -> "桌面防乱序(锁0°)"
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

/**
 * Aspect-ratio-aware Android Material 3 adaptive navigation policy for foldables, tablets, and phones.
 *
 * - Compact windows (`widthDp < 600dp`, outer cover screen / slab portrait / narrow split-screen):
 *   ALWAYS Bottom NavigationBar.
 * - Tall / Portrait wide foldables & tablets (e.g. Xiaomi 18 Fold unfolded vertically `608×860dp`,
 *   `w/h = 0.71 < 0.92`): Bottom NavigationBar so tall vertical screens keep full width.
 * - Landscape / Horizontal wide screens (e.g. Xiaomi 18 Fold unfolded horizontally `860×608dp`,
 *   `w/h = 1.41`, or slab landscape `>= 600dp`) and nearly-square big foldables (`w/h >= 0.92`):
 *   Left NavigationRail matching Google Play / Android large-screen canonical layouts.
 */
object AdaptiveNavigationPolicy {
    private const val RAIL_MIN_WIDTH_DP = 600f
    private const val RAIL_MIN_ASPECT_RATIO = 0.92f

    fun shouldUseNavigationRail(widthDp: Float, heightDp: Float): Boolean {
        if (widthDp < RAIL_MIN_WIDTH_DP || heightDp <= 0f) return false
        return (widthDp / heightDp) >= RAIL_MIN_ASPECT_RATIO
    }
}
