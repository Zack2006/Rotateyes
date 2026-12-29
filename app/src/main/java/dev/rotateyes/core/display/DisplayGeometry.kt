// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.display

import dev.rotateyes.core.camera.FoldableCameraSelector
import dev.rotateyes.core.model.AppRotationRule
import dev.rotateyes.core.model.DeviceFormFactor
import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.InnerLauncherPolicy
import dev.rotateyes.core.model.OuterLauncherRecentsPolicy
import dev.rotateyes.core.model.RuleScreenScope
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
     * Resolves the forced [android.content.pm.ActivityInfo.SCREEN_ORIENTATION_*] constant matching
     * Android's Control Center rotation state:
     * - AUTO=1 (Auto-Rotate ON)  -> [ACTIVITY_ORIENTATION_FULL_SENSOR] (all 4 gravity directions)
     * - AUTO=0 (Locked to angle) -> exact [toActivityOrientation] for `userRotation`
     * - Unreadable fallback      -> [ACTIVITY_ORIENTATION_FULL_USER]
     */
    fun resolveSystemControlOrientation(
        accelerometerRotation: Int?,
        userRotation: Int?
    ): Int = when (accelerometerRotation) {
        1 -> ACTIVITY_ORIENTATION_FULL_SENSOR
        0 -> toActivityOrientation(ScreenOrientation.fromSurfaceRotation(userRotation ?: 0))
        else -> ACTIVITY_ORIENTATION_FULL_USER
    }

    /**
     * Semantic upright portrait surface rotation for this display:
     * - Portrait-natural (slab, cover, portrait-natural inner screen like 1672x2364): `ROTATION_0`.
     * - Landscape-natural (wide inner screen like 2364x1672, landscape tablet): `ROTATION_270`.
     */
    val naturalUprightPortrait: ScreenOrientation
        get() = naturalUprightPortrait(isNaturalLandscape)

    /**
     * Semantic upside-down portrait surface rotation (charging port on top, status bar inverted):
     * - Portrait-natural displays: `ROTATION_180` (`ScreenOrientation.REVERSE_PORTRAIT`).
     * - Landscape-natural displays: `ROTATION_90` (`ScreenOrientation.LANDSCAPE`).
     */
    val upsideDownPortrait: ScreenOrientation
        get() = upsideDownPortrait(isNaturalLandscape)

    /**
     * Unified large-screen channel check eliminating split-brain between `isLargeScreen` (600dp)
     * and `foldProfile == INNER_UNFOLDED` (500–550dp under enlarged display scaling).
     */
    val usesLargeScreenRotationChannel: Boolean
        get() = isLargeScreen || foldProfile == DisplayFoldProfile.INNER_UNFOLDED

    /**
     * Returns the single orientation disallowed when [allowReversePortraitSetting] is false,
     * or `null` when all 4 orientations are permitted.
     * Always permits normal reverse-landscape (`ROTATION_180`) on landscape-natural displays while
     * consistently governing semantic upside-down portrait on BOTH outer and inner screens.
     */
    fun disallowedOrientation(allowReversePortraitSetting: Boolean): ScreenOrientation? =
        if (allowReversePortraitSetting) null else upsideDownPortrait

    fun isOrientationAllowed(
        orientation: ScreenOrientation,
        allowReversePortraitSetting: Boolean
    ): Boolean = allowReversePortraitSetting || orientation != upsideDownPortrait

    /**
     * Whether raw `Surface.ROTATION_180` is permitted during arbitration and gravity snapping.
     * - On landscape-natural screens (`2364×1672`), `ROTATION_180` is normal reverse-landscape
     *   and is always allowed.
     * - On portrait-natural screens (slab, cover, AND portrait-natural inner screens like
     *   `1672×2364`), `ROTATION_180` IS upside-down portrait and must strictly honor
     *   [allowReversePortraitSetting] instead of being silently forced on.
     */
    fun shouldAllowRotation180(allowReversePortraitSetting: Boolean): Boolean {
        return allowReversePortraitSetting || isNaturalLandscape
    }

    val naturalWidthDp: Float get() = naturalWidthPx / density
    val naturalHeightDp: Float get() = naturalHeightPx / density

    /**
     * Canonical panel-swap detector shared across [dev.rotateyes.app.AppContainer] and
     * [dev.rotateyes.service.SmartRotateService]. Distinguishes real physical panel swaps
     * (foldable cover <-> inner screen) from same-panel resolution changes (e.g. WQHD+ 1440x3200
     * <-> FHD+ 1080x2400) where raw pixels shift by >150px while dp geometry stays identical.
     */
    fun isPanelSwap(other: DisplayGeometry, deltaDp: Float = PANEL_SWAP_DELTA_DP): Boolean {
        if (foldProfile != other.foldProfile || isNaturalLandscape != other.isNaturalLandscape) return true
        if (naturalWidthPx == other.naturalWidthPx && naturalHeightPx == other.naturalHeightPx) return false
        return kotlin.math.abs(naturalWidthDp - other.naturalWidthDp) >= deltaDp ||
            kotlin.math.abs(naturalHeightDp - other.naturalHeightDp) >= deltaDp
    }

    companion object {
        const val PANEL_SWAP_DELTA_DP = 80f
        const val ACTIVITY_ORIENTATION_LANDSCAPE = 0
        const val ACTIVITY_ORIENTATION_PORTRAIT = 1
        const val ACTIVITY_ORIENTATION_REVERSE_LANDSCAPE = 8
        const val ACTIVITY_ORIENTATION_REVERSE_PORTRAIT = 9
        const val ACTIVITY_ORIENTATION_FULL_SENSOR = 10
        const val ACTIVITY_ORIENTATION_FULL_USER = 13
        const val LARGE_SCREEN_SW_DP = 600f

        fun naturalUprightPortrait(isNaturalLandscape: Boolean): ScreenOrientation =
            if (isNaturalLandscape) ScreenOrientation.REVERSE_LANDSCAPE else ScreenOrientation.PORTRAIT

        fun upsideDownPortrait(isNaturalLandscape: Boolean): ScreenOrientation =
            if (isNaturalLandscape) ScreenOrientation.LANDSCAPE else ScreenOrientation.REVERSE_PORTRAIT

        fun disallowedOrientation(
            allowReversePortraitSetting: Boolean,
            isNaturalLandscape: Boolean
        ): ScreenOrientation? = if (allowReversePortraitSetting) null else upsideDownPortrait(isNaturalLandscape)

        /**
         * Maps a semantic user-configured fixed direction ([AppRotationRule.FORCE_PORTRAIT],
         * [AppRotationRule.FORCE_LANDSCAPE_LEFT], [AppRotationRule.FORCE_REVERSE_PORTRAIT],
         * [AppRotationRule.FORCE_LANDSCAPE_RIGHT]) to the exact [ScreenOrientation] (Surface.ROTATION_*)
         * for the active display's natural orientation.
         *
         * Exact mathematical inverse of [toActivityOrientation]:
         * - Portrait-natural screens (slab phones, outer cover screens, square foldables):
         *   PORTRAIT->0°, LANDSCAPE_LEFT->90°, REVERSE_PORTRAIT->180°, LANDSCAPE_RIGHT->270°.
         * - Landscape-natural screens (e.g. Xiaomi 18 Fold unfolded 2364x1672, landscape tablets):
         *   LANDSCAPE_LEFT->0° (natural wide), LANDSCAPE_RIGHT->180° (reverse wide),
         *   PORTRAIT->270° (upright vertical), REVERSE_PORTRAIT->90° (inverted vertical).
         */
        fun resolveSemanticFixedOrientation(
            rule: AppRotationRule,
            isNaturalLandscape: Boolean
        ): ScreenOrientation? = if (!isNaturalLandscape) {
            when (rule) {
                AppRotationRule.FORCE_PORTRAIT -> ScreenOrientation.PORTRAIT
                AppRotationRule.FORCE_LANDSCAPE_LEFT -> ScreenOrientation.LANDSCAPE
                AppRotationRule.FORCE_REVERSE_PORTRAIT -> ScreenOrientation.REVERSE_PORTRAIT
                AppRotationRule.FORCE_LANDSCAPE_RIGHT -> ScreenOrientation.REVERSE_LANDSCAPE
                else -> null
            }
        } else {
            when (rule) {
                AppRotationRule.FORCE_LANDSCAPE_LEFT -> ScreenOrientation.PORTRAIT
                AppRotationRule.FORCE_REVERSE_PORTRAIT -> ScreenOrientation.LANDSCAPE
                AppRotationRule.FORCE_LANDSCAPE_RIGHT -> ScreenOrientation.REVERSE_PORTRAIT
                AppRotationRule.FORCE_PORTRAIT -> ScreenOrientation.REVERSE_LANDSCAPE
                else -> null
            }
        }

        fun fromMetrics(
            widthPx: Int,
            heightPx: Int,
            density: Float,
            surfaceRotation: Int,
            physicalWidthPx: Int = 0,
            physicalHeightPx: Int = 0
        ): DisplayGeometry {
            val orientation = ScreenOrientation.fromSurfaceRotation(surfaceRotation)
            val safeDensity = if (density > 0f) density else 1f
            val isSidewaysFromNatural = orientation == ScreenOrientation.LANDSCAPE ||
                orientation == ScreenOrientation.REVERSE_LANDSCAPE
            // When Display.Mode reports invariant physical natural pixels matching the active
            // panel's dimensions (same unordered pair), use them directly so torn rotation vs
            // getRealMetrics IPC reads mid-animation can never fabricate a natural-orientation flip.
            val physicalMatchesMetrics = physicalWidthPx > 0 && physicalHeightPx > 0 &&
                ((physicalWidthPx == widthPx && physicalHeightPx == heightPx) ||
                    (physicalWidthPx == heightPx && physicalHeightPx == widthPx))
            val natW = if (physicalMatchesMetrics) {
                physicalWidthPx
            } else if (isSidewaysFromNatural) {
                heightPx
            } else {
                widthPx
            }
            val natH = if (physicalMatchesMetrics) {
                physicalHeightPx
            } else if (isSidewaysFromNatural) {
                widthPx
            } else {
                heightPx
            }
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

/**
 * Pure-Kotlin hardware form-factor classifier so non-foldable slab phones never see redundant
 * inner/outer foldable menus, while all foldables (including when launched folded on cover screen)
 * automatically enable foldable options.
 */
object DeviceFormFactorDetector {
    fun classify(
        hasHingeFeature: Boolean,
        hasHingeSensor: Boolean,
        hasObservedFoldTransition: Boolean,
        currentGeometry: DisplayGeometry
    ): DeviceFormFactor = when {
        hasHingeFeature || hasHingeSensor || hasObservedFoldTransition -> DeviceFormFactor.FOLDABLE
        currentGeometry.isLargeScreen || currentGeometry.foldProfile == DisplayFoldProfile.INNER_UNFOLDED ->
            DeviceFormFactor.TABLET
        else -> DeviceFormFactor.SLAB_PHONE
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

    internal fun isRecentsClass(lower: String): Boolean =
        lower.contains("recents") || lower.contains("overview") ||
            lower.contains("taskstack") || lower.contains("taskview")

    internal fun isRecentsHint(lower: String): Boolean =
        lower.contains("最近任务") || lower.contains("多任务") ||
            lower.contains("recents") || lower.contains("overview")

    private val permissionPackages = setOf(
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.lbe.security.miui"
    )
    private val gameToolPackages = setOf(
        "com.miui.securitycenter", "com.miui.gamebooster", "com.miui.securityadd"
    )

    /**
     * Classify by package, class and optional launcher/SystemUI announcement only.
     * Preserve the exact package spelling for rule lookup (e.g. mixed-case game IDs).
     */
    fun classifyWindow(
        packageName: String?,
        className: String?,
        homePackages: Set<String>,
        eventHintText: String? = null
    ): WindowCategory {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == "android") return WindowCategory.IGNORE
        val cls = className?.trim().orEmpty().lowercase()
        val simple = cls.substringAfterLast('.')
        val lower = pkg.lowercase()

        // Package-wide substring checks such as ".ime" and "volume" used to
        // swallow unrelated game IDs and real activities (e.g. VolumeActivity).
        if (simple == "foregroundtrampolineactivity" ||
            cls.startsWith("android.inputmethodservice.") ||
            simple == "softinputwindow" || simple.endsWith("inputmethodservice") ||
            lower.contains(".inputmethod.") || lower.endsWith(".inputmethod") ||
            lower.endsWith(".ime") || lower.contains(".ime.") ||
            lower.contains("sogou.input") || lower.contains("baidu.input") ||
            lower.contains("iflytek.input") || lower.endsWith(".gboard") ||
            lower == "com.tencent.wetype" || lower == "com.samsung.android.honeyboard" ||
            lower == "com.touchtype.swiftkey" ||
            simple.startsWith("toast") && !simple.endsWith("activity") ||
            simple.contains("volumedialog") || simple.contains("volumepanel")
        ) return WindowCategory.IGNORE

        if (pkg in permissionPackages && (!simple.endsWith("activity") ||
                simple.contains("grantpermission") || simple.contains("requestpermission") ||
                simple.contains("permissiondialog"))
        ) return WindowCategory.IGNORE

        // HyperOS Game Turbo opens sidebars, floating toolboxes, and transparent
        // overlay activities during gameplay. Keep full Security/Game Center activities.
        if (pkg in gameToolPackages && (!simple.endsWith("activity") ||
                simple.contains("float") || simple.contains("overlay") ||
                simple.contains("sidebar") || simple.contains("toolbox") ||
                simple.contains("gamebox") || simple.contains("transparent") ||
                simple.contains("dialog") || simple.contains("grantpermission"))
        ) return WindowCategory.IGNORE

        val systemUi = pkg == "com.android.systemui"
        if (systemUi || pkg in homePackages) {
            if (systemUi && (cls.contains("notificationshade") || cls.contains("statusbar") ||
                    cls.contains("keyguard") || cls.contains("quicksettings"))
            ) return WindowCategory.IGNORE
            if (isRecentsClass(cls) || isRecentsHint(eventHintText.orEmpty().lowercase())) {
                return WindowCategory.RECENTS_OVERVIEW
            }
            return if (systemUi) WindowCategory.IGNORE else WindowCategory.HOME_DESKTOP
        }

        // An app may legitimately name its own page OverviewActivity. Only OEM
        // launcher/Quickstep components can be standalone system task switchers.
        if ((lower.startsWith("com.android.") || lower.startsWith("com.miui.") ||
                lower.endsWith(".quickstep") || lower.endsWith(".launcher") ||
                lower.endsWith(".recents")) && isRecentsClass(simple)
        ) return WindowCategory.RECENTS_OVERVIEW

        if (cls.contains("popupwindow") ||
            cls.contains("freeformcaption") ||
            cls.contains("miui.freeform") ||
            simple.contains("pipmenu") ||
            simple.contains("pipwindow") ||
            simple.contains("pipactivity") ||
            simple.contains("bubblebar") ||
            simple.contains("floatball") ||
            simple.contains("sidebardock")
        ) return WindowCategory.IGNORE
        return WindowCategory.NORMAL_APP
    }

    /**
     * Resolves the effective rotation override for the active foreground window by combining:
     * 1. Explicit per-app custom rules filtered by Scheme A [ruleScope] (outer/inner/both) and
     *    semantic orientation mapping for landscape-natural screens ([isNaturalLandscape]),
     * 2. Separated [InnerLauncherPolicy] (unfolded large screen >=600dp) vs
     *    [OuterLauncherRecentsPolicy] (folded cover screen / slab phone),
     * 3. Distinct handling for [WindowCategory.HOME_DESKTOP] vs [WindowCategory.RECENTS_OVERVIEW].
     */
    fun resolveForegroundOverride(
        rule: AppRotationRule,
        windowCategory: WindowCategory,
        outerPolicy: OuterLauncherRecentsPolicy,
        innerPolicy: InnerLauncherPolicy,
        foldProfile: DisplayFoldProfile,
        ruleScope: RuleScreenScope = RuleScreenScope.BOTH,
        isNaturalLandscape: Boolean = false
    ): EffectiveForegroundOverride {
        val effectiveRule = if (rule != AppRotationRule.DEFAULT && !ruleScope.matches(foldProfile)) {
            AppRotationRule.DEFAULT
        } else {
            rule
        }
        return when (effectiveRule) {
            AppRotationRule.FOLLOW_ROTATEYES -> EffectiveForegroundOverride.None
            AppRotationRule.SYSTEM_NATIVE -> EffectiveForegroundOverride.ForceSystemControl
            AppRotationRule.SYSTEM_AUTO_ROTATE -> EffectiveForegroundOverride.ForceSystemAutoRotate
            AppRotationRule.LOCK_CURRENT -> EffectiveForegroundOverride.LockCurrent
            AppRotationRule.FORCE_PORTRAIT,
            AppRotationRule.FORCE_LANDSCAPE_LEFT,
            AppRotationRule.FORCE_REVERSE_PORTRAIT,
            AppRotationRule.FORCE_LANDSCAPE_RIGHT -> {
                val target = DisplayGeometry.resolveSemanticFixedOrientation(effectiveRule, isNaturalLandscape)
                    ?: ScreenOrientation.PORTRAIT
                EffectiveForegroundOverride.ForceFixed(target)
            }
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

    /** Passive standby yield (unconfigured app in rules-only mode or unavailable face rule): never attaches an overlay. */
    data object SystemNative : EffectiveForegroundOverride()

    /** Explicit per-app rule: enforce Android Control Center's live auto-rotate or locked angle via 1x1 overlay. */
    data object ForceSystemControl : EffectiveForegroundOverride()

    /** Explicit per-app rule: enforce gravity-sensor 4-way auto-rotation via FULL_SENSOR 1x1 overlay + AUTO=1. */
    data object ForceSystemAutoRotate : EffectiveForegroundOverride()

    /** Freeze whatever live display orientation was active when entering this app. */
    data object LockCurrent : EffectiveForegroundOverride()

    /** Force a specific orientation (0°/90°/180°/270°) regardless of face AI or gravity sensor. */
    data class ForceFixed(val orientation: ScreenOrientation) : EffectiveForegroundOverride()

    fun isLauncherGuard(): Boolean = this == LauncherNaturalLock || this == LauncherWithdrawOverlayOnly

    fun suspendsFaceProbes(): Boolean = when (this) {
        None, LauncherNaturalLock, LauncherWithdrawOverlayOnly -> false
        SystemNative, ForceSystemControl, ForceSystemAutoRotate, LockCurrent, is ForceFixed -> true
    }

    /** One source for the dashboard, notification and Quick Settings tile. */
    fun controlLabel(
        orientation: ScreenOrientation,
        isNaturalLandscape: Boolean,
        yielded: Boolean,
        passThrough: Boolean
    ): String = when {
        this != None -> shortLabelZh(isNaturalLandscape)
        yielded -> "系统接管"
        passThrough -> "${orientation.shortLabelForDisplay(isNaturalLandscape)} · 原生放行"
        else -> orientation.shortLabelForDisplay(isNaturalLandscape)
    }

    fun shortLabelZh(isNaturalLandscape: Boolean = false): String = when (this) {
        None -> ""
        LauncherWithdrawOverlayOnly -> "桌面/多任务连贯保护"
        LauncherNaturalLock -> "桌面防乱序(锁0°)"
        SystemNative -> "按应用待命"
        ForceSystemControl -> "依据系统控制中心"
        ForceSystemAutoRotate -> "依据重力传感器"
        LockCurrent -> "应用规则(纯锁定)"
        is ForceFixed -> "应用规则(${orientation.shortLabelForDisplay(isNaturalLandscape)})"
    }
}

/**
 * Lightweight zero-dependency persistence codec for per-app rules & Scheme A screen scopes.
 *
 * Wire format per line (100% backwards-compatible with V0.4–V0.6.1):
 * - `package=RULE_NAME` when scope is [RuleScreenScope.BOTH]
 * - `package=RULE_NAME@OUTER_ONLY` or `package=RULE_NAME@INNER_ONLY` when scope-restricted
 */
object PerAppRuleCodec {
    internal fun validKey(pkg: String): Boolean =
        pkg.isNotBlank() && pkg.none { it.isWhitespace() || it == '=' || it == '@' }

    fun encode(rules: Map<String, AppRotationRule>): String =
        encodeWithScopes(rules, emptyMap())

    fun encodeWithScopes(
        rules: Map<String, AppRotationRule>,
        scopes: Map<String, RuleScreenScope>
    ): String {
        if (rules.isEmpty()) return ""
        return rules.entries
            .filter { validKey(it.key) && it.value != AppRotationRule.DEFAULT }
            .sortedBy { it.key }
            .joinToString("\n") { (pkg, rule) ->
                val scope = scopes[pkg] ?: RuleScreenScope.BOTH
                if (scope == RuleScreenScope.BOTH) {
                    "$pkg=${rule.name}"
                } else {
                    "$pkg=${rule.name}@${scope.name}"
                }
            }
    }

    fun decode(raw: String?): Map<String, AppRotationRule> =
        decodeWithScopes(raw).first

    fun decodeWithScopes(raw: String?): Pair<Map<String, AppRotationRule>, Map<String, RuleScreenScope>> {
        if (raw.isNullOrBlank()) return emptyMap<String, AppRotationRule>() to emptyMap()
        val rules = LinkedHashMap<String, AppRotationRule>()
        val scopes = LinkedHashMap<String, RuleScreenScope>()
        for (line in raw.lineSequence()) {
            val eqIdx = line.indexOf('=')
            if (eqIdx <= 0 || eqIdx >= line.length - 1) continue
            val pkg = line.substring(0, eqIdx).trim()
            val rhs = line.substring(eqIdx + 1).trim()
            val atIdx = rhs.indexOf('@')
            val rule = AppRotationRule.fromNameOrDefault(rhs.substringBefore('@').trim())
            // Only a legacy unscoped line implies BOTH. Never widen an unknown explicit scope.
            val scope = if (atIdx < 0) {
                RuleScreenScope.BOTH
            } else {
                val name = rhs.substring(atIdx + 1).trim()
                RuleScreenScope.entries.firstOrNull { it.name == name } ?: continue
            }
            if (validKey(pkg) && rule != AppRotationRule.DEFAULT) {
                rules[pkg] = rule
                if (scope != RuleScreenScope.BOTH) {
                    scopes[pkg] = scope
                } else {
                    scopes.remove(pkg)
                }
            }
        }
        return rules to scopes
    }
}

/**
 * Aspect-ratio-aware Android Material 3 adaptive navigation policy for foldables, tablets, and phones.
 *
 * Designed cleanly across all 4 foldable states (improving on apps that leave a bottom bar on
 * landscape cover screens):
 * - Portrait cover screen (`425×622dp`, ratio `0.68`) & portrait slab (`393×873dp`): Bottom NavigationBar.
 * - Portrait unfolded inner screen (`608×860dp`, ratio `0.71`) & portrait tablet: Bottom NavigationBar
 *   so tall vertical screens preserve full card width.
 * - Landscape unfolded inner screen (`860×608dp`, ratio `1.41`), square big foldable (unless the window reports portrait),
 *   AND landscape outer cover / slab screen (`widthDp >= 480dp && w/h >= 1.15`, e.g. `540–622×370–425dp`):
 *   Left NavigationRail so horizontal screens never lose precious vertical height to a bottom dock.
 * - Narrow vertical split-screen half (`widthDp < 480dp`): Bottom NavigationBar.
 */
object AdaptiveNavigationPolicy {
    private const val RAIL_MIN_WIDE_WIDTH_DP = 600f
    private const val RAIL_MIN_WIDE_ASPECT_RATIO = 0.92f
    private const val RAIL_MIN_LANDSCAPE_WIDTH_DP = 480f
    private const val RAIL_MIN_LANDSCAPE_ASPECT_RATIO = 1.15f
    private const val COMPACT_LANDSCAPE_MAX_HEIGHT_DP = 500f

    fun shouldUseNavigationRail(
        widthDp: Float,
        heightDp: Float,
        portraitWindow: Boolean = false
    ): Boolean {
        if (!widthDp.isFinite() || !heightDp.isFinite() || heightDp <= 0f || widthDp <= 0f) return false
        // The 0.92 fallback tolerates insets on near-square horizontal windows. An explicit
        // portrait window takes precedence there, even on the same unfolded panel.
        if (portraitWindow && widthDp < heightDp) return false
        val ratio = widthDp / heightDp
        if (widthDp >= RAIL_MIN_WIDE_WIDTH_DP && ratio >= RAIL_MIN_WIDE_ASPECT_RATIO) return true
        return widthDp >= RAIL_MIN_LANDSCAPE_WIDTH_DP && ratio >= RAIL_MIN_LANDSCAPE_ASPECT_RATIO
    }

    /** True on short-height landscape cover/slab screens where a compact top bar maximizes vertical space. */
    fun isCompactHeightLandscape(widthDp: Float, heightDp: Float): Boolean =
        shouldUseNavigationRail(widthDp, heightDp) && heightDp < COMPACT_LANDSCAPE_MAX_HEIGHT_DP
}

internal object AdaptiveContentPolicy {
    /** The search field and package cards must keep usable space after font scaling. */
    fun ruleColumns(widthDp: Float, fontScale: Float): Int = when {
        widthDp >= 960f && widthDp >= 660f * fontScale -> 3
        widthDp >= 520f && widthDp >= 440f * fontScale -> 2
        else -> 1
    }

    fun useWideRuleToolbar(widthDp: Float, fontScale: Float): Boolean =
        widthDp >= 600f && widthDp >= 520f * fontScale

    /** Account for the fixed inner padding and 6dp gutters independently of text size. */
    fun diagnosticColumns(widthDp: Float, fontScale: Float): Int {
        val cell = 14f + 72f * fontScale.coerceAtLeast(1f)
        return when {
            widthDp >= 3 * cell + 12 -> 3
            widthDp >= 2 * cell + 6 -> 2
            else -> 1
        }
    }
}
