package su.svwin.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle

/** M3 type scale (§3.2); system sans in the MVP. */
val SvTypography = Typography()

/**
 * Tabular figures for numbers that refresh in place (timer, ping, traffic),
 * so the text does not jump between frames.
 */
fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = "tnum")
