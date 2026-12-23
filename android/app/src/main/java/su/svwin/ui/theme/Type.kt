package su.svwin.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em

/**
 * M3 type scale tuned for the Aurora Glass look: tighter display tracking,
 * heavier headings and confident labels while keeping the system font and
 * every Material slot intact.
 */
val SvTypography: Typography = Typography().let { base ->
    base.copy(
        displayLarge = base.displayLarge.copy(
            fontWeight = FontWeight.Black,
            letterSpacing = (-0.04).em,
        ),
        displayMedium = base.displayMedium.copy(
            fontWeight = FontWeight.Black,
            letterSpacing = (-0.03).em,
        ),
        displaySmall = base.displaySmall.copy(
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = (-0.02).em,
        ),
        headlineLarge = base.headlineLarge.copy(
            fontWeight = FontWeight.Black,
            letterSpacing = (-0.03).em,
        ),
        headlineMedium = base.headlineMedium.copy(
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = (-0.02).em,
        ),
        headlineSmall = base.headlineSmall.copy(
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.015).em,
        ),
        titleLarge = base.titleLarge.copy(
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.01).em,
        ),
        titleMedium = base.titleMedium.copy(
            fontWeight = FontWeight.SemiBold,
        ),
        titleSmall = base.titleSmall.copy(
            fontWeight = FontWeight.SemiBold,
        ),
        labelLarge = base.labelLarge.copy(
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.01.em,
        ),
        labelMedium = base.labelMedium.copy(
            fontWeight = FontWeight.SemiBold,
        ),
        labelSmall = base.labelSmall.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.02.em,
        ),
    )
}

/**
 * Tabular figures for numbers that refresh in place (timer, ping, traffic),
 * so the text does not jump between frames.
 */
fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = "tnum")
