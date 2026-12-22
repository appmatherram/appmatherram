package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

object MatherramBrandConfig {
    const val COMPANY_NAME = "MATHERRAM"
    const val MODULE_NAME = "Almacén y recepciones"
    const val REPORT_FOOTER = "MATHERRAM · Control de almacén"
}

object MatherramSpacing {
    val xxs = 4.dp
    val xs = 8.dp
    val sm = 12.dp
    val md = 16.dp
    val lg = 20.dp
    val xl = 28.dp
    val minTouchTarget = 48.dp
}

val MatherramShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

private val MatherramLightColorScheme = lightColorScheme(
    primary = MatherramPalette.BrandRed,
    onPrimary = MatherramPalette.LightSurface,
    primaryContainer = MatherramPalette.BrandRedTint,
    onPrimaryContainer = MatherramPalette.BrandRedDeep,
    secondary = MatherramPalette.SoftBlack,
    onSecondary = MatherramPalette.LightSurface,
    secondaryContainer = MatherramPalette.LightSurfaceSubtle,
    onSecondaryContainer = MatherramPalette.LightTextPrimary,
    tertiary = MatherramPalette.BrandRedDark,
    onTertiary = MatherramPalette.LightSurface,
    background = MatherramPalette.LightBackground,
    onBackground = MatherramPalette.LightTextPrimary,
    surface = MatherramPalette.LightSurface,
    onSurface = MatherramPalette.LightTextPrimary,
    surfaceVariant = MatherramPalette.LightSurfaceSubtle,
    onSurfaceVariant = MatherramPalette.LightTextSecondary,
    outline = MatherramPalette.LightBorderStrong,
    outlineVariant = MatherramPalette.LightBorder,
    error = MatherramPalette.LightIncident,
    onError = MatherramPalette.LightSurface,
    errorContainer = MatherramPalette.LightIncidentSurface,
    onErrorContainer = MatherramPalette.LightIncident,
)

private val MatherramDarkColorScheme = darkColorScheme(
    primary = MatherramPalette.BrandRed,
    onPrimary = MatherramPalette.LightSurface,
    primaryContainer = MatherramPalette.BrandRedDarkSurface,
    onPrimaryContainer = MatherramPalette.LightSurface,
    secondary = MatherramPalette.DarkTextPrimary,
    onSecondary = MatherramPalette.DarkBackground,
    secondaryContainer = MatherramPalette.DarkSurfaceSubtle,
    onSecondaryContainer = MatherramPalette.DarkTextPrimary,
    tertiary = MatherramPalette.DarkTextSecondary,
    onTertiary = MatherramPalette.DarkBackground,
    background = MatherramPalette.DarkBackground,
    onBackground = MatherramPalette.DarkTextPrimary,
    surface = MatherramPalette.DarkSurface,
    onSurface = MatherramPalette.DarkTextPrimary,
    surfaceVariant = MatherramPalette.DarkSurfaceSubtle,
    onSurfaceVariant = MatherramPalette.DarkTextSecondary,
    outline = MatherramPalette.DarkBorderStrong,
    outlineVariant = MatherramPalette.DarkBorder,
    error = MatherramPalette.DarkIncident,
    onError = MatherramPalette.DarkBackground,
    errorContainer = MatherramPalette.DarkIncidentSurface,
    onErrorContainer = MatherramPalette.DarkIncident,
)

val LocalMatherramColors = staticCompositionLocalOf { LightExtendedColors }
val LocalMatherramOperationalTypography = staticCompositionLocalOf { MatherramOperationalTypography() }

object MatherramTheme {
    val colors: MatherramExtendedColors
        @Composable
        @ReadOnlyComposable
        get() = LocalMatherramColors.current

    val opTypography: MatherramOperationalTypography
        @Composable
        @ReadOnlyComposable
        get() = LocalMatherramOperationalTypography.current
}

/**
 * Tema oficial de MATHERRAM.
 */
@Composable
fun MatherramAppTheme(
    darkTheme: Boolean,
    reducedMotion: Boolean = isSystemReducedMotion(LocalContext.current),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) MatherramDarkColorScheme else MatherramLightColorScheme
    val extendedColors = if (darkTheme) DarkExtendedColors else LightExtendedColors

    CompositionLocalProvider(
        LocalMatherramColors provides extendedColors,
        LocalMatherramOperationalTypography provides MatherramOperationalTypography(),
        LocalReducedMotion provides reducedMotion,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = MatherramTypography,
            shapes = MatherramShapes,
            content = content,
        )
    }
}
