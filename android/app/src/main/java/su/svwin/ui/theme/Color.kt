package su.svwin.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

// Aurora Glass palette. Electric cyan/violet/lime accents on deep ink in the
// dark themes; airy milk-blue surfaces with saturated royal blue in light.

// Light
val LightPrimary = Color(0xFF1F4FE0)
val LightOnPrimary = Color(0xFFFFFFFF)
val LightPrimaryContainer = Color(0xFFD7E2FF)
val LightOnPrimaryContainer = Color(0xFF051A63)
val LightSecondary = Color(0xFF006C8A)
val LightOnSecondary = Color(0xFFFFFFFF)
val LightSecondaryContainer = Color(0xFFC4EEFF)
val LightOnSecondaryContainer = Color(0xFF00212E)
val LightTertiary = Color(0xFF446200)
val LightOnTertiary = Color(0xFFFFFFFF)
val LightTertiaryContainer = Color(0xFFDAFF9A)
val LightOnTertiaryContainer = Color(0xFF152600)
val LightBackground = Color(0xFFF2F7FF)
val LightOnBackground = Color(0xFF0A1224)
val LightSurface = Color(0xFFF8FBFF)
val LightOnSurface = Color(0xFF0A1224)
val LightSurfaceVariant = Color(0xFFE0E9F8)
val LightOnSurfaceVariant = Color(0xFF3F4F6B)
val LightOutline = Color(0xFF5F7194)
val LightOutlineVariant = Color(0xFFB9C8E0)
val LightError = Color(0xFFB3261E)
val LightOnError = Color(0xFFFFFFFF)
val LightErrorContainer = Color(0xFFFFDAD6)
val LightOnErrorContainer = Color(0xFF410002)
val LightSurfaceDim = Color(0xFFD9E3F5)
val LightSurfaceBright = Color(0xFFFFFFFF)
val LightSurfaceContainerLowest = Color(0xFFFFFFFF)
val LightSurfaceContainerLow = Color(0xFFF0F5FF)
val LightSurfaceContainer = Color(0xFFE8F0FE)
val LightSurfaceContainerHigh = Color(0xFFDFE9FB)
val LightSurfaceContainerHighest = Color(0xFFD4E1F6)

// Dark
val DarkPrimary = Color(0xFF7DE8FF)
val DarkOnPrimary = Color(0xFF002733)
val DarkPrimaryContainer = Color(0xFF0F4A73)
val DarkOnPrimaryContainer = Color(0xFFD6F6FF)
val DarkSecondary = Color(0xFFC7B6FF)
val DarkOnSecondary = Color(0xFF281C55)
val DarkSecondaryContainer = Color(0xFF3A2B7A)
val DarkOnSecondaryContainer = Color(0xFFEFE8FF)
val DarkTertiary = Color(0xFFC7FF6B)
val DarkOnTertiary = Color(0xFF1B3300)
val DarkTertiaryContainer = Color(0xFF304F00)
val DarkOnTertiaryContainer = Color(0xFFE6FFC2)
val DarkBackground = Color(0xFF060913)
val DarkOnBackground = Color(0xFFEFF5FF)
val DarkSurface = Color(0xFF060913)
val DarkOnSurface = Color(0xFFEFF5FF)
val DarkSurfaceVariant = Color(0xFF1A2742)
val DarkOnSurfaceVariant = Color(0xFFA9BADB)
val DarkOutline = Color(0xFF7F90B2)
val DarkOutlineVariant = Color(0xFF2E3E5E)
val DarkError = Color(0xFFFFB4AB)
val DarkOnError = Color(0xFF690005)
val DarkErrorContainer = Color(0xFF93000A)
val DarkOnErrorContainer = Color(0xFFFFDAD6)
val DarkSurfaceDim = Color(0xFF060913)
val DarkSurfaceBright = Color(0xFF243252)
val DarkSurfaceContainerLowest = Color(0xFF04070F)
val DarkSurfaceContainerLow = Color(0xFF0A1120)
val DarkSurfaceContainer = Color(0xFF0E1729)
val DarkSurfaceContainerHigh = Color(0xFF14203A)
val DarkSurfaceContainerHighest = Color(0xFF1B2A48)

// AMOLED: the same aurora accents on true black so OLED pixels switch off.
val AmoledBackground = Color(0xFF000000)
val AmoledSurface = Color(0xFF000000)
val AmoledSurfaceContainerLowest = Color(0xFF000000)
val AmoledSurfaceContainerLow = Color(0xFF060A13)
val AmoledSurfaceContainer = Color(0xFF0A111F)
val AmoledSurfaceContainerHigh = Color(0xFF101A2E)
val AmoledSurfaceContainerHighest = Color(0xFF17243E)
val AmoledSurfaceVariant = Color(0xFF18243C)
val AmoledOutlineVariant = Color(0xFF273653)

// Aurora accents used by the hero backdrop, connect orb and glass surfaces.
data class SvBrandColors(
    val auroraViolet: Color,
    val auroraBlue: Color,
    val auroraCyan: Color,
    val auroraLime: Color,
    val auroraMagenta: Color,
    val heroStart: Color,
    val heroEnd: Color,
    val glassHighlight: Color,
    val glassFill: Color,
    val glassShade: Color,
    val glassBorder: Color,
    val glassBorderStrong: Color,
    val orbContent: Color,
    val connectedGradient: List<Color>,
    val idleGradient: List<Color>,
    val connectingGradient: List<Color>,
    val errorGradient: List<Color>,
)

val LightBrandColors = SvBrandColors(
    auroraViolet = Color(0xFF6346FF),
    auroraBlue = Color(0xFF2E6BFF),
    auroraCyan = Color(0xFF00B8DE),
    auroraLime = Color(0xFF63B600),
    auroraMagenta = Color(0xFFD9369B),
    heroStart = Color(0xFFE7F0FF),
    heroEnd = Color(0xFFF8FBFF),
    glassHighlight = Color(0xF2FFFFFF),
    glassFill = Color(0xD9F7FAFF),
    glassShade = Color(0xC7EDF4FF),
    glassBorder = Color(0x80FFFFFF),
    glassBorderStrong = Color(0x99AFC5EC),
    orbContent = Color(0xFFFFFFFF),
    connectedGradient = listOf(Color(0xFF5DBB00), Color(0xFF009E7A), Color(0xFF007C9E)),
    idleGradient = listOf(Color(0xFF1F4FE0), Color(0xFF4B32E8), Color(0xFF006E93)),
    connectingGradient = listOf(Color(0xFF1F4FE0), Color(0xFF008CBF), Color(0xFF00A77E)),
    errorGradient = listOf(Color(0xFFB3261E), Color(0xFFB02A73), Color(0xFF7A1E9C)),
)

val DarkBrandColors = SvBrandColors(
    auroraViolet = Color(0xFF8B5CFF),
    auroraBlue = Color(0xFF3D8BFF),
    auroraCyan = Color(0xFF3EE6FF),
    auroraLime = Color(0xFFC8FF5A),
    auroraMagenta = Color(0xFFFF5CB8),
    heroStart = Color(0xFF0B1430),
    heroEnd = Color(0xFF060913),
    glassHighlight = Color(0xCC1B2B4A),
    glassFill = Color(0xB3101A2E),
    glassShade = Color(0xCC0A1222),
    glassBorder = Color(0x26FFFFFF),
    glassBorderStrong = Color(0x4D7DE8FF),
    orbContent = Color(0xFF031018),
    connectedGradient = listOf(Color(0xFFC8FF5A), Color(0xFF5AF0C0), Color(0xFF3EE6FF)),
    idleGradient = listOf(Color(0xFF3EE6FF), Color(0xFF3D8BFF), Color(0xFF8B5CFF)),
    connectingGradient = listOf(Color(0xFF3D8BFF), Color(0xFF69C8FF), Color(0xFFC8FF5A)),
    errorGradient = listOf(Color(0xFFFF7B8A), Color(0xFFFF5CB8), Color(0xFF8B5CFF)),
)

val AmoledBrandColors = DarkBrandColors.copy(
    heroStart = Color(0xFF050A18),
    heroEnd = Color(0xFF000000),
    glassHighlight = Color(0xCC121E34),
    glassFill = Color(0xB3080D17),
    glassShade = Color(0xCC04070D),
    glassBorder = Color(0x33FFFFFF),
    glassBorderStrong = Color(0x6683EBFF),
)

/**
 * Semantic Aurora Glass tokens: the small vocabulary screens and shared
 * components paint with, independent of the M3 scheme. One set per theme
 * (light, dark, AMOLED) so a surface never has to guess its own contrast.
 *
 * [error] and [success] are meant to be paired with an icon and text, never
 * to be the only carrier of meaning.
 */
@Immutable
data class SvAuroraColors(
    val background: Color,
    val surface: Color,
    val glassFill: Color,
    val glassBorder: Color,
    val auroraCyan: Color,
    val auroraViolet: Color,
    val auroraLime: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val error: Color,
    val success: Color,
)

val LightAuroraColors = SvAuroraColors(
    background = LightBackground,
    surface = LightSurface,
    glassFill = LightBrandColors.glassFill,
    glassBorder = LightBrandColors.glassBorder,
    auroraCyan = LightBrandColors.auroraCyan,
    auroraViolet = LightBrandColors.auroraViolet,
    auroraLime = LightBrandColors.auroraLime,
    textPrimary = LightOnBackground,
    textSecondary = LightOnSurfaceVariant,
    error = LightError,
    // Same value as SvStatusColors.success; kept literal so Color.kt never
    // reads Theme.kt (a cross-file class-init cycle would be a real hazard).
    success = Color(0xFF0A6B42),
)

val DarkAuroraColors = SvAuroraColors(
    background = DarkBackground,
    surface = DarkSurface,
    glassFill = DarkBrandColors.glassFill,
    glassBorder = DarkBrandColors.glassBorder,
    auroraCyan = DarkBrandColors.auroraCyan,
    auroraViolet = DarkBrandColors.auroraViolet,
    auroraLime = DarkBrandColors.auroraLime,
    textPrimary = DarkOnBackground,
    textSecondary = DarkOnSurfaceVariant,
    error = DarkError,
    // Same value as SvStatusColors.success (see the light set above).
    success = Color(0xFF7AF2BD),
)

val AmoledAuroraColors = DarkAuroraColors.copy(
    background = AmoledBackground,
    surface = AmoledSurface,
    glassFill = AmoledBrandColors.glassFill,
    glassBorder = AmoledBrandColors.glassBorder,
)
