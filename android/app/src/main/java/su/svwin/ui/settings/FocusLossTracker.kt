package su.svwin.ui.settings

/**
 * Invokes [onFocusLost] only on a focused -> unfocused transition.
 *
 * `Modifier.onFocusChanged` fires on attach and on every modifier update with
 * `Inactive`, which must not be treated as a focus loss: flushing then would
 * write the initial default before the stored value is seeded.
 */
class FocusLossTracker(private val onFocusLost: () -> Unit) {

    private var wasFocused = false

    fun onFocusChanged(isFocused: Boolean) {
        if (wasFocused && !isFocused) {
            onFocusLost()
        }
        wasFocused = isFocused
    }
}
