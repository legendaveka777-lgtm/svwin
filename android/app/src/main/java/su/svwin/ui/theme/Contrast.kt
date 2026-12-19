package su.svwin.ui.theme

import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** WCAG 2.1 minimum contrast for normal-size text (AA). */
const val WCAG_AA_TEXT = 4.5

/** WCAG 2.1 minimum contrast for large text and UI components (AA). */
const val WCAG_AA_LARGE = 3.0

/**
 * WCAG 2.1 relative luminance of an sRGB color, 0 (black) to 1 (white).
 *
 * Compose [Color] channels are sRGB-encoded floats, so each channel is
 * linearized before weighting. Colors are treated as opaque: alpha is not part
 * of the luminance formula.
 */
fun relativeLuminance(color: Color): Double {
    fun linear(channel: Float): Double {
        val value = channel.toDouble()
        return if (value <= 0.03928) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * linear(color.red) +
        0.7152 * linear(color.green) +
        0.0722 * linear(color.blue)
}

/**
 * WCAG 2.1 contrast ratio between two opaque colors: 1 (identical) to 21
 * (black on white). The order of the arguments does not matter.
 */
fun contrastRatio(first: Color, second: Color): Double {
    val a = relativeLuminance(first)
    val b = relativeLuminance(second)
    return (max(a, b) + 0.05) / (min(a, b) + 0.05)
}
