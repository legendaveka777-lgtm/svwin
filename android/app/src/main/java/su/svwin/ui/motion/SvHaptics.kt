package su.svwin.ui.motion

import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView

/** Shortest gap between two haptic pulses, so a fast tap stream stays quiet. */
const val SV_HAPTIC_THROTTLE_MS = 40L

/**
 * Pure throttle decision: emit when nothing was emitted yet, or when the
 * last pulse is at least [throttleMs] old.
 */
internal fun shouldEmitHaptic(
    now: Long,
    lastEmittedAt: Long?,
    throttleMs: Long = SV_HAPTIC_THROTTLE_MS,
): Boolean = lastEmittedAt == null || now - lastEmittedAt >= throttleMs

/**
 * The app's haptic vocabulary, backed by the platform's view feedback.
 *
 * No permission is needed and every call is best-effort: a device without a
 * vibrator, a user who disabled touch feedback, or an old API level simply
 * feels nothing. Constants from API 30 are only read behind a version check;
 * the lower levels fall back to constants that have existed since API 1–21.
 */
class SvHaptics internal constructor(private val view: View) {
    private var lastEmittedAt: Long? = null

    /** Light touch: a tap on a pressable surface. */
    fun tap() = emit(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.GESTURE_END
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        },
    )

    /** A choice changed: chip, server row, toggle. */
    fun select() = emit(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CLOCK_TICK
        } else {
            HapticFeedbackConstants.KEYBOARD_TAP
        },
    )

    /** An operation finished well: subscription loaded, connected. */
    fun success() = emit(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.LONG_PRESS
        },
    )

    /** An operation failed: keep it distinct from [success] on every API. */
    fun error() = emit(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        },
    )

    private fun emit(constant: Int) {
        val now = SystemClock.uptimeMillis()
        if (!shouldEmitHaptic(now, lastEmittedAt)) return
        lastEmittedAt = now
        try {
            view.performHapticFeedback(constant)
        } catch (_: Throwable) {
            // Haptics are decoration: never let them break an interaction.
        }
    }
}

/** The shared [SvHaptics] of the current view. */
@Composable
fun rememberSvHaptics(): SvHaptics {
    val view = LocalView.current
    return remember(view) { SvHaptics(view) }
}
