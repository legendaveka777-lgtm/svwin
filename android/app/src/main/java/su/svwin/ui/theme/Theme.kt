package su.svwin.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import su.svwin.data.ThemeMode

internal val LightColorScheme = lightColorScheme(
    primary = LightPrimary,
    onPrimary = LightOnPrimary,
    primaryContainer = LightPrimaryContainer,
    onPrimaryContainer = LightOnPrimaryContainer,
    secondary = LightSecondary,
    onSecondary = LightOnSecondary,
    secondaryContainer = LightSecondaryContainer,
    onSecondaryContainer = LightOnSecondaryContainer,
    tertiary = LightTertiary,
    onTertiary = LightOnTertiary,
    tertiaryContainer = LightTertiaryContainer,
    onTertiaryContainer = LightOnTertiaryContainer,
    background = LightBackground,
    onBackground = LightOnBackground,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightOnSurfaceVariant,
    outline = LightOutline,
    outlineVariant = LightOutlineVariant,
    error = LightError,
    onError = LightOnError,
    errorContainer = LightErrorContainer,
    onErrorContainer = LightOnErrorContainer,
    surfaceDim = LightSurfaceDim,
    surfaceBright = LightSurfaceBright,
    surfaceContainerLowest = LightSurfaceContainerLowest,
    surfaceContainerLow = LightSurfaceContainerLow,
    surfaceContainer = LightSurfaceContainer,
    surfaceContainerHigh = LightSurfaceContainerHigh,
    surfaceContainerHighest = LightSurfaceContainerHighest,
)

internal val DarkColorScheme = darkColorScheme(
    primary = DarkPrimary,
    onPrimary = DarkOnPrimary,
    primaryContainer = DarkPrimaryContainer,
    onPrimaryContainer = DarkOnPrimaryContainer,
    secondary = DarkSecondary,
    onSecondary = DarkOnSecondary,
    secondaryContainer = DarkSecondaryContainer,
    onSecondaryContainer = DarkOnSecondaryContainer,
    tertiary = DarkTertiary,
    onTertiary = DarkOnTertiary,
    tertiaryContainer = DarkTertiaryContainer,
    onTertiaryContainer = DarkOnTertiaryContainer,
    background = DarkBackground,
    onBackground = DarkOnBackground,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkOnSurfaceVariant,
    outline = DarkOutline,
    outlineVariant = DarkOutlineVariant,
    error = DarkError,
    onError = DarkOnError,
    errorContainer = DarkErrorContainer,
    onErrorContainer = DarkOnErrorContainer,
    surfaceDim = DarkSurfaceDim,
    surfaceBright = DarkSurfaceBright,
    surfaceContainerLowest = DarkSurfaceContainerLowest,
    surfaceContainerLow = DarkSurfaceContainerLow,
    surfaceContainer = DarkSurfaceContainer,
    surfaceContainerHigh = DarkSurfaceContainerHigh,
    surfaceContainerHighest = DarkSurfaceContainerHighest,
)

/**
 * Dark palette with a true-black background and surface: OLED pixels switch
 * off, containers stay slightly elevated so cards remain distinguishable.
 * Everything else (text, accents, error colors) is the dark palette, which
 * already meets WCAG AA on black.
 */
internal val AmoledColorScheme = DarkColorScheme.copy(
    background = AmoledBackground,
    surface = AmoledSurface,
    surfaceDim = AmoledBackground,
    surfaceContainerLowest = AmoledSurfaceContainerLowest,
    surfaceContainerLow = AmoledSurfaceContainerLow,
    surfaceContainer = AmoledSurfaceContainer,
    surfaceContainerHigh = AmoledSurfaceContainerHigh,
    surfaceContainerHighest = AmoledSurfaceContainerHighest,
    surfaceVariant = AmoledSurfaceVariant,
    outlineVariant = AmoledOutlineVariant,
)

/**
 * VPN state colors that M3 does not have (success/warning/neutral).
 * Always paired with an icon and text, never the only carrier of meaning.
 */
@Immutable
data class SvStatusColors(
    val success: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val neutral: Color,
)

internal val LightStatusColors = SvStatusColors(
    success = Color(0xFF0A6B42),
    successContainer = Color(0xFFC6F7DC),
    onSuccessContainer = Color(0xFF002114),
    warning = Color(0xFF8A5300),
    warningContainer = Color(0xFFFFE2B8),
    onWarningContainer = Color(0xFF2B1700),
    neutral = Color(0xFF556178),
)

internal val DarkStatusColors = SvStatusColors(
    success = Color(0xFF7AF2BD),
    successContainer = Color(0xFF0B3A2A),
    onSuccessContainer = Color(0xFFC9FFE2),
    warning = Color(0xFFFFC46B),
    warningContainer = Color(0xFF4A2E00),
    onWarningContainer = Color(0xFFFFE0B2),
    neutral = Color(0xFFA9BADB),
)

val LocalSvStatusColors = staticCompositionLocalOf { LightStatusColors }

/** Aurora Glass accents: provided by [SvWinTheme], usable in every screen. */
val LocalSvBrand = staticCompositionLocalOf { LightBrandColors }

/** Semantic Aurora Glass tokens: provided by [SvWinTheme]. */
val LocalSvAurora = staticCompositionLocalOf { LightAuroraColors }

@Composable
fun SvWinTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val darkTheme = isDarkTheme(themeMode, systemDark)
    val amoled = isAmoledTheme(themeMode)
    val supportsDynamicColor = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val colorScheme = when {
        // AMOLED is an explicit choice for true black: it wins over a dynamic
        // palette, which would paint a non-black background.
        amoled -> AmoledColorScheme

        dynamicColor && supportsDynamicColor -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }

        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }
    val brand = when {
        amoled -> AmoledBrandColors
        darkTheme -> DarkBrandColors
        else -> LightBrandColors
    }
    val aurora = when {
        amoled -> AmoledAuroraColors
        darkTheme -> DarkAuroraColors
        else -> LightAuroraColors
    }
    CompositionLocalProvider(
        LocalSvStatusColors provides if (darkTheme) DarkStatusColors else LightStatusColors,
        LocalSvBrand provides brand,
        LocalSvAurora provides aurora,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = SvTypography,
            content = content,
        )
    }
}
