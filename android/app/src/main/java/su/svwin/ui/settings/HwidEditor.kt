package su.svwin.ui.settings

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import su.svwin.data.AppSettings

/**
 * Draft state behind the HWID text field.
 *
 * Every keystroke updates [value] synchronously, so the text field never
 * computes the next character from a lagging DataStore round-trip (which
 * would drop characters and jump the cursor). Disk writes are debounced;
 * [flush] persists immediately on focus loss or `onStop`.
 *
 * [seed] applies the stored value only until the user edits the field, so a
 * late read from DataStore can never overwrite a user's draft or a value that
 * was already flushed. A failed write leaves the draft intact and raises
 * [saveFailed] instead of crashing the caller.
 */
class HwidEditor(
    private val scope: CoroutineScope,
    private val persist: suspend (String) -> Unit,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    initialValue: String = AppSettings.DEFAULT_HWID,
) {

    private val _value = MutableStateFlow(initialValue)
    val value: StateFlow<String> = _value.asStateFlow()

    private val _saveFailed = MutableStateFlow(false)
    val saveFailed: StateFlow<Boolean> = _saveFailed.asStateFlow()

    private var pending: Job? = null
    private var edited = false

    /** Applies the stored value as long as the user has not edited the field. */
    fun seed(stored: String) {
        if (!edited) {
            _value.value = stored
        }
    }

    fun onValueChange(newValue: String) {
        edited = true
        _value.value = newValue
        schedule(delayMs = debounceMs)
    }

    /**
     * Applies [newValue] as the draft and persists it immediately, bypassing
     * the debounce. Used by explicit "save" actions (the HWID dialog) where
     * the value must be stored before the screen can go away.
     */
    fun commit(newValue: String) {
        edited = true
        _value.value = newValue
        schedule(delayMs = 0L)
    }

    /**
     * Persists the current draft immediately (focus loss, `onStop`).
     * A no-op before the first edit: a spurious focus callback must not write
     * the initial default over the stored value.
     */
    fun flush() {
        if (!edited) return
        schedule(delayMs = 0L)
    }

    fun dismissSaveError() {
        _saveFailed.value = false
    }

    private fun schedule(delayMs: Long) {
        pending?.cancel()
        pending = scope.launch {
            if (delayMs > 0) delay(delayMs)
            persistLatest()
            pending = null
        }
    }

    private suspend fun persistLatest() {
        try {
            persist(_value.value)
            _saveFailed.value = false
        } catch (error: IOException) {
            // Handled in the UI (error banner); keep the draft for a retry.
            _saveFailed.value = true
        }
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 500L
    }
}
