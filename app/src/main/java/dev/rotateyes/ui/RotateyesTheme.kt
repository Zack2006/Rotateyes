// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val LocalDarkTheme = staticCompositionLocalOf { false }

/**
 * Rotateyes signature dual-theme system:
 * - Light: "Optical Alabaster & Precision Ink" — gallery-calm canvas (#F5F6F8), crisp elevated
 *   pure-white cards (#FFFFFF), graphite secondary ink, architectural hairlines, and a single
 *   disciplined Optical Sapphire accent (#1A56DB).
 * - Dark: "Anodized Obsidian & Ceramic Slate" — OLED-calm deep slate canvas (#0B0D10),
 *   machined charcoal surfaces (#14171D), subtle specular borders (#242A35), and luminous
 *   Glacier Sapphire accent (#6CA6FF).
 *
 * Intentionally avoids raw wallpaper color extraction so contrast, optical hierarchy, and
 * instrument-grade trustworthiness never degrade into muddy or low-contrast tints.
 */
object RotateyesDesign {
    val HeroShape = RoundedCornerShape(24.dp)
    val CardShape = RoundedCornerShape(20.dp)
    val TelemetryCardShape = RoundedCornerShape(20.dp)
    val AppRowShape = RoundedCornerShape(16.dp)
    val InnerCardShape = RoundedCornerShape(14.dp)
    val OptionShape = RoundedCornerShape(12.dp)
    val PillShape = RoundedCornerShape(999.dp)
    val DialogShape = RoundedCornerShape(24.dp)

    /** Tiny live-status dot color (active service only, never decorative). */
    @Composable
    fun activeIndicatorColor(): Color =
        if (LocalDarkTheme.current) Color(0xFF34D399) else Color(0xFF16A34A)

    /** Elevated card fill: pure crisp white on cool alabaster in light; anodized charcoal in dark. */
    @Composable
    fun cardSurfaceColor(): Color = MaterialTheme.colorScheme.surfaceContainerLowest

    /** Subtle recessed fill inside cards (HUD cells, code blocks, passive wells). */
    @Composable
    fun recessedSurfaceColor(): Color = MaterialTheme.colorScheme.surfaceContainerLow

    /** Recessed channel track for segmented switches (always darker than parent card in both themes). */
    @Composable
    fun segmentedTrackColor(): Color =
        if (LocalDarkTheme.current) Color(0xFF0E1117) else Color(0xFFF0F2F6)

    /** Elevated active thumb inside segmented switches (always lighter/lifted above track and card). */
    @Composable
    fun segmentedThumbColor(): Color =
        if (LocalDarkTheme.current) Color(0xFF222834) else Color(0xFFFFFFFF)

    /** Subtle hero active tint: calm ice-sapphire (light) / deep anodized marine (dark). */
    @Composable
    fun heroActiveSurfaceColor(): Color =
        if (LocalDarkTheme.current) Color(0xFF111D30) else Color(0xFFEEF4FF)

    /** Lifted status pill / meta chip inside active hero surface with clean luminance separation. */
    @Composable
    fun heroElevatedPillColor(): Color =
        if (LocalDarkTheme.current) Color(0xFF1E2A3F) else Color(0xFFFFFFFF)

    @Composable
    fun hairlineBorder(
        accent: Boolean = false,
        error: Boolean = false,
        alpha: Float? = null
    ): BorderStroke {
        val scheme = MaterialTheme.colorScheme
        val isDark = LocalDarkTheme.current
        val color = when {
            error -> scheme.error.copy(alpha = alpha ?: if (isDark) 0.45f else 0.34f)
            accent -> scheme.primary.copy(alpha = alpha ?: if (isDark) 0.38f else 0.28f)
            else -> scheme.outlineVariant.copy(alpha = alpha ?: if (isDark) 0.65f else 0.72f)
        }
        return BorderStroke(if (accent) 1.dp else 0.75.dp, color)
    }
}

private val OpticalLightColorScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF1A56DB),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE7EFFD),
    onPrimaryContainer = Color(0xFF0E2F7A),
    secondary = Color(0xFF475569),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE8EDF4),
    onSecondaryContainer = Color(0xFF1E293B),
    tertiary = Color(0xFF4338CA),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFEAE8FF),
    onTertiaryContainer = Color(0xFF1E1B4B),
    error = Color(0xFFC81E1E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFDE8E8),
    onErrorContainer = Color(0xFF771D1D),
    background = Color(0xFFF5F6F8),
    onBackground = Color(0xFF111318),
    surface = Color(0xFFF5F6F8),
    onSurface = Color(0xFF111318),
    surfaceVariant = Color(0xFFEAECEF),
    onSurfaceVariant = Color(0xFF5A616E),
    outline = Color(0xFF8C94A3),
    outlineVariant = Color(0xFFE0E4EC),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF0F2F6),
    surfaceContainer = Color(0xFFEAECEF),
    surfaceContainerHigh = Color(0xFFE3E7EE),
    surfaceContainerHighest = Color(0xFFDCE1EA)
)

private val OpticalDarkColorScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFF6CA6FF),
    onPrimary = Color(0xFF07234D),
    primaryContainer = Color(0xFF152A4D),
    onPrimaryContainer = Color(0xFFD4E4FF),
    secondary = Color(0xFF9AA8BC),
    onSecondary = Color(0xFF172130),
    secondaryContainer = Color(0xFF212936),
    onSecondaryContainer = Color(0xFFD6DFEB),
    tertiary = Color(0xFFA5B4FC),
    onTertiary = Color(0xFF1E1B4B),
    tertiaryContainer = Color(0xFF1E2240),
    onTertiaryContainer = Color(0xFFE0E7FF),
    error = Color(0xFFF87171),
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF3F1518),
    onErrorContainer = Color(0xFFFECACA),
    background = Color(0xFF0B0D10),
    onBackground = Color(0xFFF0F2F6),
    surface = Color(0xFF0B0D10),
    onSurface = Color(0xFFF0F2F6),
    surfaceVariant = Color(0xFF1F242E),
    onSurfaceVariant = Color(0xFF939BA8),
    outline = Color(0xFF5D6675),
    outlineVariant = Color(0xFF242A35),
    surfaceContainerLowest = Color(0xFF14171D),
    surfaceContainerLow = Color(0xFF191D25),
    surfaceContainer = Color(0xFF1E232C),
    surfaceContainerHigh = Color(0xFF242A35),
    surfaceContainerHighest = Color(0xFF2C3340)
)

private val RotateyesTypography = Typography(
    headlineSmall = TextStyle(
        fontSize = 22.sp,
        lineHeight = 29.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.3).sp
    ),
    titleLarge = TextStyle(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.25).sp
    ),
    titleMedium = TextStyle(
        fontSize = 15.5.sp,
        lineHeight = 21.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.1).sp
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp
    ),
    bodyLarge = TextStyle(
        fontSize = 15.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal
    ),
    bodySmall = TextStyle(
        fontSize = 12.5.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Normal
    ),
    labelLarge = TextStyle(
        fontSize = 13.5.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.05.sp
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.15.sp
    )
)

private val RotateyesShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun RotateyesTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) OpticalDarkColorScheme else OpticalLightColorScheme
    CompositionLocalProvider(LocalDarkTheme provides darkTheme) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = RotateyesTypography,
            shapes = RotateyesShapes,
            content = content
        )
    }
}
