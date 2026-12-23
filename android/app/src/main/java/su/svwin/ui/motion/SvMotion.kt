package su.svwin.ui.motion

import android.provider.Settings
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.unit.Dp

/**
 * The app's single motion vocabulary.
 *
 * Spatial specs move or resize something on screen (a sphere morphing into a
 * pill, a sheet sliding in); effects specs change color or alpha only. Keeping
 * them here means every screen springs the same way instead of each one
 * inventing its own stiffness.
 *
 * `*Dp` variants exist because `animateDpAsState` needs a `SpringSpec<Dp>`,
 * not the `SpringSpec<Float>` that `animateFloatAsState` and fades take.
 */
object SvMotion {
    /** Small spatial change: press feedback, icon shifts. */
    val spatialFast: SpringSpec<Float> = spring(
        dampingRatio = 0.9f,
        stiffness = 1400f,
    )

    /** Default spatial change: card and sheet entry, layout moves. */
    val spatialDefault: SpringSpec<Float> = spring(
        dampingRatio = 0.85f,
        stiffness = 700f,
    )

    /** Large spatial change: full-screen transitions, the connect sphere. */
    val spatialSlow: SpringSpec<Float> = spring(
        dampingRatio = 0.8f,
        stiffness = 300f,
    )

    /** Small effect change: color/alpha of a chip or a border. */
    val effectsFast: SpringSpec<Float> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessHigh,
    )

    /** Default effect change: cross-fades between states. */
    val effectsDefault: SpringSpec<Float> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 1600f,
    )

    /** How far a pressed surface shrinks. Subtle on purpose: 4 %. */
    val pressScale: Float = 0.96f

    /**
     * Duration used instead of a spring when the system animation scale is
     * off. Zero means the end state appears immediately: reduced motion
     * removes motion, it does not slow it down.
     */
    val reducedMotionDurationMs: Int = 0

    /** Same feel as [spatialFast], typed for `animateDpAsState`. */
    val spatialFastDp: SpringSpec<Dp> = spring(dampingRatio = 0.9f, stiffness = 1400f)

    /** Same feel as [spatialDefault], typed for `animateDpAsState`. */
    val spatialDefaultDp: SpringSpec<Dp> = spring(dampingRatio = 0.85f, stiffness = 700f)

    /** Same feel as [spatialSlow], typed for `animateDpAsState`. */
    val spatialSlowDp: SpringSpec<Dp> = spring(dampingRatio = 0.8f, stiffness = 300f)
}

/**
 * Pure decision behind [rememberReducedMotion]: an animation scale of zero
 * (or less) means the user asked the system to remove animations.
 */
fun isReducedMotion(animatorDurationScale: Float): Boolean = animatorDurationScale <= 0f

/**
 * Whether the user turned animations off in the system settings.
 *
 * Reads `Settings.Global.ANIMATOR_DURATION_SCALE` once per composition and
 * falls back to `false` when the setting is missing or unreadable, so a
 * restricted profile or a preview never crashes the UI.
 */
@Composable
fun rememberReducedMotion(): Boolean {
    if (LocalInspectionMode.current) return false
    val context = LocalContext.current
    return remember(context) {
        try {
            val scale = Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            )
            isReducedMotion(scale)
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * [this] spec, or an instant tween when reduced motion is on. Use it at the
 * call site: `spec = SvMotion.spatialFast.withReducedMotion(reduced)`.
 */
fun <T> AnimationSpec<T>.withReducedMotion(reduced: Boolean): AnimationSpec<T> =
    if (reduced) tween(durationMillis = SvMotion.reducedMotionDurationMs) else this
