package com.example.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * Sistema cromático moderno MATHERRAM:
 * Rojo institucional como acento preciso sobre lienzos neutros suaves y tarjetas limpias.
 */
object MatherramPalette {
    // Marca MATHERRAM
    val BrandRed = Color(0xFFC90E11)
    val BrandBannerRed = Color(0xFFD61316)
    val BrandRedDark = Color(0xFFA30B0D)
    val BrandRedDeep = Color(0xFF79090B)
    val BrandRedTint = Color(0xFFFDF0F0)
    val BrandRedDarkSurface = Color(0xFF2D1416)
    val BrandRedDarkText = Color(0xFFFF6B6B)

    // Modo claro (slate suave + blanco nítido con contraste claro)
    val SoftBlack = Color(0xFF14171F)
    val LightTextPrimary = Color(0xFF14171F)
    val LightTextSecondary = Color(0xFF474E5E)
    val LightTextTertiary = Color(0xFF6B7280)
    val LightBorder = Color(0xFFDCE0EA)
    val LightBorderStrong = Color(0xFFB6BECE)
    val LightSurfaceSubtle = Color(0xFFEAEFF6)
    val LightBackground = Color(0xFFF6F7FA)
    val LightSurface = Color(0xFFFFFFFF)

    // Modo oscuro (obsidiana profunda + elevación sutil)
    val DarkBackground = Color(0xFF0C0E13)
    val DarkSurface = Color(0xFF151820)
    val DarkSurfaceSubtle = Color(0xFF1E222D)
    val DarkTextPrimary = Color(0xFFF3F5F8)
    val DarkTextSecondary = Color(0xFFA1A8B8)
    val DarkTextTertiary = Color(0xFF8E96A8)
    val DarkBorder = Color(0xFF272C38)
    val DarkBorderStrong = Color(0xFF394050)

    // Semánticos claros
    val LightSuccess = Color(0xFF15804E)
    val LightSuccessSurface = Color(0xFFEAF7F0)
    val LightIncident = Color(0xFFC0292B)
    val LightIncidentSurface = Color(0xFFFDEEEE)
    val LightWarning = Color(0xFF9A5B04)
    val LightWarningSurface = Color(0xFFFFF5E4)
    val LightPending = Color(0xFF5C6473)
    val LightPendingSurface = Color(0xFFF0F2F6)

    // Semánticos oscuros
    val DarkSuccess = Color(0xFF38C984)
    val DarkSuccessSurface = Color(0xFF122C20)
    val DarkIncident = Color(0xFFF46B65)
    val DarkIncidentSurface = Color(0xFF341819)
    val DarkWarning = Color(0xFFF5A524)
    val DarkWarningSurface = Color(0xFF33240F)
    val DarkPending = Color(0xFF9AA3B5)
    val DarkPendingSurface = Color(0xFF212632)
}

@Immutable
data class MatherramExtendedColors(
    val brandRed: Color,
    val brandBannerRed: Color,
    val brandRedDark: Color,
    val brandRedDeep: Color,
    val brandRedTint: Color,
    val brandRedText: Color,
    val onBrandRed: Color,
    val softBlack: Color,
    val onSoftBlack: Color,
    val surfaceSubtle: Color,
    val divider: Color,
    val borderStrong: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val statusCorrect: Color,
    val statusCorrectSurface: Color,
    val statusIncident: Color,
    val statusIncidentSurface: Color,
    val statusPending: Color,
    val statusPendingSurface: Color,
    val statusReview: Color,
    val statusReviewSurface: Color,
    val isDark: Boolean,
)

val LightExtendedColors = MatherramExtendedColors(
    brandRed = MatherramPalette.BrandRed,
    brandBannerRed = MatherramPalette.BrandBannerRed,
    brandRedDark = MatherramPalette.BrandRedDark,
    brandRedDeep = MatherramPalette.BrandRedDeep,
    brandRedTint = MatherramPalette.BrandRedTint,
    brandRedText = MatherramPalette.BrandRed,
    onBrandRed = MatherramPalette.LightSurface,
    softBlack = MatherramPalette.SoftBlack,
    onSoftBlack = MatherramPalette.LightSurface,
    surfaceSubtle = MatherramPalette.LightSurfaceSubtle,
    divider = MatherramPalette.LightBorder,
    borderStrong = MatherramPalette.LightBorderStrong,
    textPrimary = MatherramPalette.LightTextPrimary,
    textSecondary = MatherramPalette.LightTextSecondary,
    textTertiary = MatherramPalette.LightTextTertiary,
    statusCorrect = MatherramPalette.LightSuccess,
    statusCorrectSurface = MatherramPalette.LightSuccessSurface,
    statusIncident = MatherramPalette.LightIncident,
    statusIncidentSurface = MatherramPalette.LightIncidentSurface,
    statusPending = MatherramPalette.LightPending,
    statusPendingSurface = MatherramPalette.LightPendingSurface,
    statusReview = MatherramPalette.LightWarning,
    statusReviewSurface = MatherramPalette.LightWarningSurface,
    isDark = false,
)

val DarkExtendedColors = MatherramExtendedColors(
    brandRed = MatherramPalette.BrandRed,
    brandBannerRed = MatherramPalette.BrandBannerRed,
    brandRedDark = MatherramPalette.BrandRedDark,
    brandRedDeep = MatherramPalette.BrandRedDeep,
    brandRedTint = MatherramPalette.BrandRedDarkSurface,
    brandRedText = MatherramPalette.BrandRedDarkText,
    onBrandRed = MatherramPalette.LightSurface,
    softBlack = MatherramPalette.DarkTextPrimary,
    onSoftBlack = MatherramPalette.DarkBackground,
    surfaceSubtle = MatherramPalette.DarkSurfaceSubtle,
    divider = MatherramPalette.DarkBorder,
    borderStrong = MatherramPalette.DarkBorderStrong,
    textPrimary = MatherramPalette.DarkTextPrimary,
    textSecondary = MatherramPalette.DarkTextSecondary,
    textTertiary = MatherramPalette.DarkTextTertiary,
    statusCorrect = MatherramPalette.DarkSuccess,
    statusCorrectSurface = MatherramPalette.DarkSuccessSurface,
    statusIncident = MatherramPalette.DarkIncident,
    statusIncidentSurface = MatherramPalette.DarkIncidentSurface,
    statusPending = MatherramPalette.DarkPending,
    statusPendingSurface = MatherramPalette.DarkPendingSurface,
    statusReview = MatherramPalette.DarkWarning,
    statusReviewSurface = MatherramPalette.DarkWarningSurface,
    isDark = true,
)
