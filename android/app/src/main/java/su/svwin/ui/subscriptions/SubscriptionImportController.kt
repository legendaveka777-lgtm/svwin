package su.svwin.ui.subscriptions

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import su.svwin.data.LoadedSubscription
import su.svwin.ui.servers.SubscriptionLoadOutcome
import su.svwin.ui.servers.SubscriptionPreview

/** Steps of the add-subscription wizard (B05). */
enum class SubscriptionImportStep { URL, REVIEW, DONE }

/** UI state of the add-subscription wizard. */
data class SubscriptionImportState(
    val visible: Boolean = false,
    val step: SubscriptionImportStep = SubscriptionImportStep.URL,
    val url: String = "",
    val loading: Boolean = false,
    val error: String? = null,
    val preview: SubscriptionPreview? = null,
    val savedTitle: String? = null,
    val savedServerCount: Int = 0,
) {
    /** 1-based step number for [su.svwin.ui.components.SvStepProgress]. */
    val stepNumber: Int get() = step.ordinal + 1
}

/**
 * Three-step state machine behind the import wizard.
 *
 * Loading only previews: nothing is persisted until [save]. Every operation
 * runs in a single cancellable job, and [dismiss] bumps a generation counter
 * so a late result can never reopen the wizard or replace a newer one.
 */
class SubscriptionImportController(
    private val scope: CoroutineScope,
    private val loader: suspend (String) -> SubscriptionLoadOutcome,
    private val saver: suspend (String, LoadedSubscription, String) -> String?,
) {

    private val _state = MutableStateFlow(SubscriptionImportState())
    val state: StateFlow<SubscriptionImportState> = _state.asStateFlow()

    private var job: Job? = null
    private var generation = 0

    /** Opens the wizard at step 1, optionally prefilled from a QR/deep link. */
    fun open(prefill: String? = null) {
        job?.cancel()
        generation++
        _state.value = SubscriptionImportState(
            visible = true,
            url = prefill?.trim().orEmpty(),
        )
    }

    /** Closes the wizard and cancels a running load/save. */
    fun dismiss() {
        job?.cancel()
        generation++
        _state.value = SubscriptionImportState()
    }

    /** Editing the URL invalidates the preview: the next action is [load]. */
    fun onUrlChange(value: String) {
        _state.update { it.copy(url = value, error = null, preview = null) }
    }

    /** Loads a preview for the typed URL; success moves to step 2. */
    fun load() {
        val current = _state.value
        if (current.loading || current.url.isBlank()) return
        val requested = current.url.trim()
        job?.cancel()
        val token = ++generation
        job = scope.launch {
            _state.update { it.copy(loading = true, error = null) }
            try {
                when (val outcome = loader(requested)) {
                    is SubscriptionLoadOutcome.Loaded -> {
                        ensureActive()
                        _state.update {
                            if (it.url.trim() == requested) {
                                it.copy(
                                    step = SubscriptionImportStep.REVIEW,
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

    /** Retries the load from the review step. */
    fun retry() = load()

    /** Goes back to step 1 keeping the URL for correction. */
    fun editUrl() {
        job?.cancel()
        generation++
        _state.update {
            it.copy(
                step = SubscriptionImportStep.URL,
                loading = false,
                error = null,
                preview = null,
            )
        }
    }

    /** Persists the preview; success moves to step 3, a failure stays on step 2. */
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
                _state.update {
                    if (error == null) {
                        it.copy(
                            step = SubscriptionImportStep.DONE,
                            savedTitle = preview.subscription.meta.title,
                            savedServerCount = preview.subscription.outbounds
                                .count { outbound -> outbound.tag.isNotEmpty() },
                        )
                    } else {
                        it.copy(error = error)
                    }
                }
            } finally {
                _state.update { if (generation == token) it.copy(loading = false) else it }
            }
        }
    }

    /**
     * Back press: review returns to the URL step, every other step closes.
     * Returns whether the event was handled (always true while visible).
     */
    fun back(): Boolean {
        val current = _state.value
        if (!current.visible) return false
        if (current.loading) return true
        when (current.step) {
            SubscriptionImportStep.REVIEW -> editUrl()
            SubscriptionImportStep.URL, SubscriptionImportStep.DONE -> dismiss()
        }
        return true
    }
}
