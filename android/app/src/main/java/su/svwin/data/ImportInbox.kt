package su.svwin.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide hand-off of an import received from a deep link.
 *
 * [MainActivity] writes the raw payload, the Servers screen consumes it and
 * opens the confirmation dialog. Nothing is imported automatically: the user
 * still presses «Загрузить» in the dialog.
 */
object ImportInbox {

    private val _pending = MutableStateFlow<String?>(null)
    val pending: StateFlow<String?> = _pending.asStateFlow()

    /** Offers [text] (a URL or share link) to the next Servers screen. */
    fun offer(text: String) {
        _pending.value = text.trim().takeIf { it.isNotEmpty() }
    }

    /** Returns and clears the pending payload. */
    fun consume(): String? {
        val value = _pending.value
        _pending.value = null
        return value
    }
}
