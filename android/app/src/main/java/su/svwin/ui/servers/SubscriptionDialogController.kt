package su.svwin.ui.servers

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import su.svwin.data.LoadedSubscription

/** Result of a preview load, as seen by the dialog. */
sealed interface SubscriptionLoadOutcome {
    data class Loaded(
        val subscription: LoadedSubscription,
        val rawJson: String,
    ) : SubscriptionLoadOutcome

    data class Failed(val message: String) : SubscriptionLoadOutcome
}

/** A loaded subscription waiting for the user's confirmation. */
data class SubscriptionPreview(
    val subscription: LoadedSubscription,
    val rawJson: String,
)

/** UI state of the add/edit subscription dialog. */
data class SubscriptionDialogState(
    val visible: Boolean = false,
    val url: String = "",
    val loading: Boolean = false,
    val error: String? = null,
    val preview: SubscriptionPreview? = null,
)

/**
 * Dialog state machine with an in-flight load/save job.
 *
 * Loading only previews: nothing is persisted until [save]. [dismiss]
 * cancels the running job, so a cancelled load never replaces the saved URL
 * or shows its preview afterwards.
 */
class SubscriptionDialogController(
    private val scope: CoroutineScope,
    private val loader: suspend (String) -> SubscriptionLoadOutcome,
    private val saver: suspend (String, LoadedSubscription, String) -> String?,
) {

    private val _state = MutableStateFlow(SubscriptionDialogState())
    val state: StateFlow<SubscriptionDialogState> = _state.asStateFlow()

    private var job: Job? = null
    private var generation = 0

    /** Opens the dialog prefilled with the saved URL, if any. */
    fun open(savedUrl: String?) {
        job?.cancel()
        generation++
        _state.value = SubscriptionDialogState(visible = true, url = savedUrl.orEmpty())
    }

    /** Fills the URL field once the saved URL is known, without clobbering typing. */
    fun prefillUrl(savedUrl: String) {
        _state.update {
            if (it.visible && it.url.isEmpty()) it.copy(url = savedUrl) else it
        }
    }

    /** Closes the dialog and cancels a running load/save. */
    fun dismiss() {
        job?.cancel()
        generation++
        _state.value = SubscriptionDialogState()
    }

    /** Editing the URL invalidates the preview: the button returns to «Загрузить». */
    fun onUrlChange(value: String) {
        _state.update { it.copy(url = value, error = null, preview = null) }
    }

    fun load() {
        if (_state.value.loading) return
        val requested = _state.value.url.trim()
        job?.cancel()
        val token = ++generation
        job = scope.launch {
            _state.update { it.copy(loading = true, error = null, preview = null) }
            try {
                when (val outcome = loader(requested)) {
                    is SubscriptionLoadOutcome.Loaded -> {
                        ensureActive()
                        _state.update {
                            if (it.url.trim() == requested) {
                                it.copy(
                                    preview = SubscriptionPreview(
                                        subscription = outcome.subscription,
                                        rawJson = outcome.rawJson,
                                    ),
                                )
                            } else {
                                it
                            }
                        }
                    }

                    is SubscriptionLoadOutcome.Failed -> {
                        ensureActive()
                        _state.update { it.copy(error = outcome.message) }
                    }
                }
            } finally {
                _state.update { if (generation == token) it.copy(loading = false) else it }
            }
        }
    }

    /** Persists the previewed subscription; closes the dialog on success. */
    fun save() {
        val current = _state.value
        val preview = current.preview ?: return
        if (current.loading) return
        job?.cancel()
        val token = ++generation
        job = scope.launch {
            _state.update { it.copy(loading = true, error = null) }
            try {
                val error = saver(current.url.trim(), preview.subscription, preview.rawJson)
                ensureActive()
                if (error == null) {
                    _state.value = SubscriptionDialogState()
                } else {
                    _state.update { it.copy(error = error) }
                }
            } finally {
                _state.update { if (generation == token) it.copy(loading = false) else it }
            }
        }
    }
}
