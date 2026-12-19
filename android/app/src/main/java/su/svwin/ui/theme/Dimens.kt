package su.svwin.ui.theme

import androidx.compose.ui.unit.dp

/**
 * Spacing scale on a 4 dp grid (§3.3).
 *
 * Screens and shared components use these tokens instead of ad-hoc dp values,
 * so margins, card padding and list gaps stay consistent across the app.
 */
object SvSpacing {
    val xxs = 2.dp
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
    val xxxl = 48.dp

    /** Horizontal screen margin. */
    val screen = lg

    /** Padding inside cards and sheets. */
    val card = lg

    /** Gap between sections. */
    val section = xl

    /** Gap between list items. */
    val listItem = sm
}

/**
 * Corner radii (§3.4).
 *
 * [card] is the expressive 24 dp used by every tonal card; smaller surfaces
 * use [field] or [chip]. [full] is a percentage for pills and the connect
 * button so the shape follows the size morph.
 */
object SvRadius {
    val badge = 4.dp
    val chip = 8.dp
    val field = 12.dp
    val button = 12.dp
    val card = 24.dp
    val sheet = 28.dp
    const val full = 50
}

/** Sizes shared by rows, icons and touch targets (§3.5). */
object SvSize {
    /** Minimum accessible touch target. */
    val minTouch = 48.dp
    val iconSmall = 20.dp
    val icon = 24.dp
    val iconLarge = 32.dp
    val iconConnect = 40.dp
    val statusDot = 10.dp
    val badgeDot = 8.dp
}
