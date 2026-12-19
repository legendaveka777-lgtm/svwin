package su.svwin.ui.servers

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import su.svwin.R
import su.svwin.data.AndroidId
import su.svwin.data.AppSettings
import su.svwin.data.HwidMode
import su.svwin.data.ImportInbox
import su.svwin.data.ImportPayload
import su.svwin.data.LoadedSubscription
import su.svwin.data.OutboundEndpoint
import su.svwin.data.ShareLinkBuilder
import su.svwin.data.SubscriptionIdentity
import su.svwin.data.SubscriptionLoadResult
import su.svwin.data.SubscriptionOutbound
import su.svwin.data.SubscriptionState
import su.svwin.data.SubscriptionUrl
import su.svwin.svwinApp
import su.svwin.ui.qr.QrImages
import su.svwin.ui.connect.canResetConnectionState
import su.svwin.vpn.HealthState
import su.svwin.vpn.VpnState

class ServersViewModel(application: Application) : AndroidViewModel(application) {

    private val stores = application.svwinApp
    private val settingsRepository = stores.settingsRepository
    private val subscriptionRepository = stores.subscriptionRepository
    private val pingController = PingController(viewModelScope)
    private var pingedSignature: String? = null

    val state: StateFlow<SubscriptionState> = stores.subscription

    /** UI settings this screen reads (compact list). */
    val settings: StateFlow<AppSettings> = stores.settings

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    val pings: StateFlow<Map<String, PingState>> = pingController.states
    val pingRunning: StateFlow<Boolean> = pingController.running
    val pingUnavailable: StateFlow<Boolean> = pingController.unavailable

    private val _onlyAvailable = MutableStateFlow(false)
    val onlyAvailable: StateFlow<Boolean> = _onlyAvailable.asStateFlow()

    private val _sortByPing = MutableStateFlow(false)
    val sortByPing: StateFlow<Boolean> = _sortByPing.asStateFlow()

    private val _collapsedGroups = MutableStateFlow<Set<String>>(emptySet())
    val collapsedGroups: StateFlow<Set<String>> = _collapsedGroups.asStateFlow()

    private val _importDialog = MutableStateFlow(ImportDialogState())
    val importDialog: StateFlow<ImportDialogState> = _importDialog.asStateFlow()

    private val _exportDialog = MutableStateFlow<ExportDialogState?>(null)
    val exportDialog: StateFlow<ExportDialogState?> = _exportDialog.asStateFlow()

    private val dialogController = SubscriptionDialogController(
        scope = viewModelScope,
        loader = { rawUrl -> loadInput(rawUrl) },
        saver = { url, subscription, rawJson ->
            saveSubscription(url, subscription, rawJson)
        },
    )

    val dialog: StateFlow<SubscriptionDialogState> = dialogController.state

    init {
        // A deep link received by MainActivity waits here until the Servers
        // screen exists; it only prefills the dialog, never loads on its own.
        viewModelScope.launch {
            ImportInbox.pending.collect { text ->
                if (text != null) {
                    ImportInbox.consume()
                    dialogController.open(text)
                }
            }
        }
    }

    fun refresh() {
        if (_loading.value) return
        _loading.value = true
        _error.value = null
        viewModelScope.launch {
            try {
                // Read the store first: the StateFlow initial value is empty
                // on the first frame and must not be taken for "no subscription".
                val savedUrl = subscriptionRepository.state.first().url
                if (savedUrl == null) {
                    openDialog()
                    return@launch
                }
                when (val outcome = loadInput(savedUrl)) {
                    is SubscriptionLoadOutcome.Loaded -> {
                        val saveError = saveSubscription(
                            savedUrl,
                            outcome.subscription,
                            outcome.rawJson,
                        )
                        if (saveError != null) _error.value = saveError
                    }

                    is SubscriptionLoadOutcome.Failed -> _error.value = outcome.message
                }
            } finally {
                _loading.value = false
            }
        }
    }

    fun select(tag: String) {
        viewModelScope.launch { subscriptionRepository.select(tag) }
    }

    /** Probes every server of the loaded subscription (bounded parallelism). */
    fun testPing() {
        val servers = state.value.selectableOutbounds
        pingedSignature = pingSignature(servers)
        pingController.test(servers)
    }

    /**
     * Automatic run when the list changes: only the selected server, so
     * opening the screen never probes all 43 servers. The rest is measured by
     * the «Тест пинга» button and by the ping filters.
     */
    fun testPingIfNeeded() {
        val servers = state.value.selectableOutbounds
        if (servers.isEmpty()) return
        val targets = pingTargets(servers, state.value.selectedTag, PingTrigger.AUTO)
        if (targets.isEmpty()) return
        val signature = pingSignature(targets)
        if (signature != pingedSignature) {
            pingedSignature = signature
            pingController.test(targets)
        }
    }

    /** Stops probing when the screen leaves the composition. */
    fun cancelPing() {
        pingedSignature = null
        pingController.cancel()
    }

    fun toggleOnlyAvailable() {
        val next = !_onlyAvailable.value
        _onlyAvailable.update { next }
        // Filtering by latency needs every row measured, not just the selected.
        if (next) testPing()
    }

    fun toggleSortByPing() {
        val next = !_sortByPing.value
        _sortByPing.update { next }
        if (next) testPing()
    }

    fun toggleGroup(title: String) {
        _collapsedGroups.update { toggleCollapsed(it, title) }
    }

    fun openDialog() {
        // «+» adds a new subscription: an empty field, never the saved URL
        // with its ready preview (that was an edit dialog in disguise, D7).
        dialogController.open(null)
    }

    fun dismissDialog() {
        dialogController.dismiss()
    }

    fun onUrlChange(value: String) {
        dialogController.onUrlChange(value)
    }

    fun loadFromDialog() {
        dialogController.load()
    }

    fun saveDialog() {
        dialogController.save()
    }

    fun dismissError() {
        _error.value = null
    }

    // --- QR / clipboard import and export -----------------------------------

    fun openImportDialog() {
        _importDialog.value = ImportDialogState(visible = true)
    }

    fun dismissImportDialog() {
        _importDialog.value = ImportDialogState()
    }

    fun onImportTextChange(value: String) {
        _importDialog.update { it.copy(text = value, error = null) }
    }

    /** Decodes a camera photo or gallery image on IO. */
    fun onImportImage(uri: Uri) {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { QrImages.decode(getApplication(), uri) }.getOrNull()
            }
            _importDialog.update {
                if (text.isNullOrEmpty()) {
                    it.copy(error = getApplication<Application>().getString(R.string.import_qr_not_found))
                } else {
                    it.copy(text = text, error = null)
                }
            }
        }
    }

    /** Confirms the scanned text and opens the subscription dialog prefilled. */
    fun confirmImport() {
        val text = _importDialog.value.text.trim()
        if (text.isEmpty()) {
            _importDialog.update {
                it.copy(error = getApplication<Application>().getString(R.string.import_error_empty))
            }
            return
        }
        _importDialog.value = ImportDialogState()
        dialogController.open(text)
    }

    fun openExportDialog() {
        val current = state.value
        val selected = current.selected
        _exportDialog.value = ExportDialogState(
            subscriptionUrl = current.url?.takeIf(SubscriptionUrl::isRemote),
            serverName = selected?.name?.takeIf { it.isNotEmpty() } ?: selected?.tag,
            serverLink = ShareLinkBuilder.fromOutbound(selected?.raw),
        )
    }

    fun dismissExportDialog() {
        _exportDialog.value = null
    }

    /**
     * Classifies dialog input: an https URL is fetched, share links are
     * parsed offline. Nothing is saved here; the preview still needs the
     * user's confirmation.
     */
    private suspend fun loadInput(raw: String): SubscriptionLoadOutcome {
        val app = getApplication<Application>()
        return when (val payload = ImportPayload.parse(raw)) {
            is ImportPayload.SubscriptionUrls -> {
                if (payload.urls.size != 1) {
                    SubscriptionLoadOutcome.Failed(
                        app.getString(R.string.import_error_multiple_urls),
                    )
                } else {
                    when (val validation = SubscriptionUrl.validate(payload.urls.single())) {
                        is SubscriptionUrl.Validation.Valid -> loadForPreview(validation.url)
                        is SubscriptionUrl.Validation.Invalid -> SubscriptionLoadOutcome.Failed(
                            app.getString(urlErrorRes(validation.reason)),
                        )
                    }
                }
            }

            is ImportPayload.ShareLinks -> loadForPreview(payload.text)

            is ImportPayload.Mixed -> SubscriptionLoadOutcome.Failed(
                app.getString(R.string.import_error_mixed),
            )

            ImportPayload.Empty -> SubscriptionLoadOutcome.Failed(
                app.getString(R.string.import_error_empty),
            )

            is ImportPayload.Invalid -> SubscriptionLoadOutcome.Failed(
                app.getString(importErrorRes(payload.reason)),
            )
        }
    }

    private fun importErrorRes(reason: ImportPayload.Reason): Int = when (reason) {
        ImportPayload.Reason.EMPTY -> R.string.import_error_empty
        ImportPayload.Reason.TOO_LARGE -> R.string.import_error_too_large
        ImportPayload.Reason.TOO_MANY -> R.string.import_error_too_many
        ImportPayload.Reason.MALFORMED_URL -> R.string.import_error_malformed
        ImportPayload.Reason.UNSUPPORTED -> R.string.import_error_unsupported
    }

    private suspend fun loadForPreview(url: String): SubscriptionLoadOutcome {
        val app = getApplication<Application>()
        val settings = settingsRepository.settings.first()
        val androidId = if (settings.hwidMode == HwidMode.AUTO) AndroidId.read(app) else null
        val identity = SubscriptionIdentity.build(
            settings,
            androidId,
            SubscriptionIdentity.Device.from(app),
        )
            ?: return SubscriptionLoadOutcome.Failed(
                app.getString(R.string.error_android_id_unavailable),
            )
        return when (val result = subscriptionRepository.load(url, identity)) {
            is SubscriptionLoadResult.Success -> {
                if (SubscriptionWarnings.isHtmlPageInsteadOfSubscription(result.subscription)) {
                    // A web page parsed as a subscription: say what happened
                    // instead of previewing zero servers with raw HTML (D1).
                    SubscriptionLoadOutcome.Failed(
                        app.getString(R.string.subscription_error_html),
                    )
                } else {
                    SubscriptionLoadOutcome.Loaded(
                        subscription = result.subscription,
                        rawJson = result.rawJson,
                    )
                }
            }

            is SubscriptionLoadResult.Failure -> SubscriptionLoadOutcome.Failed(
                result.error.localizedMessage(app),
            )
        }
    }

    /** Persists a confirmed subscription and picks a first server if none is chosen. */
    private suspend fun saveSubscription(
        url: String,
        subscription: LoadedSubscription,
        rawJson: String,
    ): String? {
        val app = getApplication<Application>()
        val error = subscriptionRepository.save(url, subscription, rawJson)
        if (error != null) return error.localizedMessage(app)
        // The previous connection error names servers of the old subscription:
        // it and its diagnostics are stale now (D2).
        if (canResetConnectionState(VpnState.status.value)) {
            VpnState.error.value = null
            VpnState.health.value = HealthState()
        }
        if (subscriptionRepository.state.first().selectedTag == null) {
            subscription.outbounds
                // Share-link entries have no raw record and cannot be used in config-v1.
                .firstOrNull { it.tag.isNotEmpty() && it.raw != null }
                ?.let { subscriptionRepository.select(it.tag) }
        }
        return null
    }

    private fun urlErrorRes(reason: SubscriptionUrl.Reason): Int = when (reason) {
        SubscriptionUrl.Reason.EMPTY -> R.string.subscription_url_error_empty
        SubscriptionUrl.Reason.NOT_HTTPS -> R.string.subscription_url_error_https
        SubscriptionUrl.Reason.NO_HOST -> R.string.subscription_url_error_host
    }

    private fun pingSignature(servers: List<SubscriptionOutbound>): String =
        servers.joinToString("|") { "${it.tag}@${OutboundEndpoint.format(it.raw)}" }

    override fun onCleared() {
        pingController.cancel()
        super.onCleared()
    }
}
