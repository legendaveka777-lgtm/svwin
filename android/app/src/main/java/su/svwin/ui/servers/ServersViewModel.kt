package su.svwin.ui.servers

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
import su.svwin.data.SubscriptionRefreshPolicy
import su.svwin.data.SubscriptionState
import su.svwin.data.SubscriptionUrl
import su.svwin.data.SubscriptionsState
import su.svwin.svwinApp
import su.svwin.ui.connect.PING_REFRESH_INTERVAL_MS
import su.svwin.ui.connect.canResetConnectionState
import su.svwin.ui.connect.shouldRefreshPings
import su.svwin.ui.qr.QrImages
import su.svwin.ui.subscriptions.SubscriptionImportController
import su.svwin.ui.subscriptions.SubscriptionImportState
import su.svwin.vpn.AutoSelector
import su.svwin.vpn.HealthState
import su.svwin.vpn.NetworkState
import su.svwin.vpn.VpnState
import su.svwin.vpn.VpnStatus
import su.svwin.vpn.currentNetworkKey
import su.svwin.vpn.networkState

class ServersViewModel(application: Application) : AndroidViewModel(application) {

    private val stores = application.svwinApp
    private val settingsRepository = stores.settingsRepository
    private val subscriptionRepository = stores.subscriptionRepository
    private val pingController = PingController(viewModelScope)
    private var pingedSignature: String? = null
    private var screenVisible = false
    private var refreshJob: Job? = null

    /** Every saved subscription: the subscription cards read this. */
    val subscriptions: StateFlow<SubscriptionsState> = stores.subscriptions

    /** Active-subscription projection: the server list reads this. */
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

    /** Ids of subscriptions whose manual refresh runs right now. */
    private val _refreshingIds = MutableStateFlow<Set<String>>(emptySet())
    val refreshingIds: StateFlow<Set<String>> = _refreshingIds.asStateFlow()

    /** Per-subscription refresh error, keyed by subscription id. */
    private val _subscriptionErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val subscriptionErrors: StateFlow<Map<String, String>> = _subscriptionErrors.asStateFlow()

    private val importController = SubscriptionImportController(
        scope = viewModelScope,
        loader = { rawUrl -> loadInput(rawUrl) },
        saver = { url, subscription, rawJson ->
            persistSubscription(url, subscription, rawJson, existingId = null, makeActive = true)
        },
    )

    /** Add-subscription wizard: URL → review → done. */
    val importWizard: StateFlow<SubscriptionImportState> = importController.state

    init {
        // A deep link received by MainActivity waits here until the Servers
        // screen exists; it only prefills the wizard, never loads on its own.
        viewModelScope.launch {
            ImportInbox.pending.collect { text ->
                if (text != null) {
                    ImportInbox.consume()
                    importController.open(text)
                }
            }
        }
    }

    // --- Wizard --------------------------------------------------------------

    /** Opens the wizard; [prefill] comes from a QR scan or a deep link. */
    fun openImportWizard(prefill: String? = null) {
        importController.open(prefill)
    }

    fun dismissImportWizard() {
        importController.dismiss()
    }

    fun onWizardUrlChange(value: String) {
        importController.onUrlChange(value)
    }

    fun loadWizardPreview() {
        importController.load()
    }

    fun retryWizardPreview() {
        importController.retry()
    }

    fun editWizardUrl() {
        importController.editUrl()
    }

    fun saveWizard() {
        importController.save()
    }

    // --- Subscriptions -------------------------------------------------------

    /** Re-fetches one subscription and stores it into its own record. */
    fun refreshSubscription(id: String) {
        if (id in _refreshingIds.value) return
        _refreshingIds.update { it + id }
        _subscriptionErrors.update { it - id }
        _loading.value = true
        viewModelScope.launch {
            try {
                val record = subscriptionRepository.subscriptions.first()
                    .records.firstOrNull { it.id == id }
                val url = record?.url
                if (record == null || url == null) {
                    _subscriptionErrors.update {
                        it + (id to getApplication<Application>().getString(
                            R.string.subscription_storage_read_error,
                        ))
                    }
                    return@launch
                }
                val oldTags = record.selectableOutbounds.map { it.tag }.toSet()
                when (val outcome = loadForPreview(url)) {
                    is SubscriptionLoadOutcome.Loaded -> {
                        val saveError = persistSubscription(
                            url = url,
                            subscription = outcome.subscription,
                            rawJson = outcome.rawJson,
                            existingId = id,
                            makeActive = false,
                        )
                        if (saveError != null) {
                            _subscriptionErrors.update { it + (id to saveError) }
                            scheduleRefreshFailure(id, record.refreshFailures)
                        } else {
                            val fresh = subscriptionRepository.subscriptions.first()
                            val updated = fresh.records.firstOrNull { it.id == id }
                            val newTags = updated?.selectableOutbounds?.map { it.tag }?.toSet()
                            if (fresh.active?.id == id && oldTags != newTags) {
                                resetDerivedState()
                            }
                        }
                    }

                    is SubscriptionLoadOutcome.Failed -> {
                        _subscriptionErrors.update { it + (id to outcome.message) }
                        scheduleRefreshFailure(id, record.refreshFailures)
                    }
                }
            } finally {
                _refreshingIds.update { it - id }
                _loading.value = _refreshingIds.value.isNotEmpty()
            }
        }
    }

    /** Switches the active subscription, resetting stale selection state. */
    fun selectSubscription(id: String) {
        viewModelScope.launch {
            val previous = subscriptions.value.active?.id
            subscriptionRepository.selectSubscription(id)
            if (previous != id) {
                resetDerivedState()
                resetConnectionState()
            }
            val record = subscriptionRepository.subscriptions.first()
                .records.firstOrNull { it.id == id }
            if (record != null && record.selectedTag == null) {
                record.selectableOutbounds.firstOrNull { it.raw != null }
                    ?.let { subscriptionRepository.selectServer(id, it.tag) }
            }
        }
    }

    /** Deletes one subscription; removing the active one resets the caches. */
    fun removeSubscription(id: String) {
        viewModelScope.launch {
            val wasActive = subscriptions.value.active?.id == id
            if (subscriptionRepository.removeSubscription(id) && wasActive) {
                resetDerivedState()
                resetConnectionState()
            }
            _subscriptionErrors.update { it - id }
        }
    }

    /** Includes or excludes a subscription from the shared server list. */
    fun setEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch {
            subscriptionRepository.setEnabled(id, enabled)
            if (!enabled && subscriptions.value.activeId == id) {
                resetDerivedState()
                resetConnectionState()
            }
        }
    }

    /** Stores the chosen server of one subscription record. */
    fun selectServer(subscriptionId: String, tag: String) {
        viewModelScope.launch {
            subscriptionRepository.selectServer(subscriptionId, tag)
        }
    }

    // --- Active subscription / server list ----------------------------------

    fun refresh() {
        if (_loading.value) return
        _error.value = null
        viewModelScope.launch {
            // Read the store first: the StateFlow initial value is empty on
            // the first frame and must not be taken for "no subscription".
            val active = subscriptionRepository.subscriptions.first().active
            if (active == null) {
                openImportWizard()
            } else {
                refreshSubscription(active.id)
            }
        }
    }

    /**
     * Chooses a server of [subscriptionId] (the active record when `null`)
     * and focuses that subscription, so the connect paths see the choice.
     */
    fun select(subscriptionId: String?, tag: String) {
        viewModelScope.launch {
            val id = subscriptionId ?: subscriptions.value.active?.id ?: return@launch
            subscriptionRepository.activateServer(id, tag)
        }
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
        if (networkState(getApplication()) == NetworkState.UNAVAILABLE) return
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

    /**
     * Tracks whether the screen is on screen. While it is, and the tunnel is
     * not connected, the selected server is re-measured once a minute
     * ([PING_REFRESH_INTERVAL_MS]); leaving the screen or connecting stops the
     * ticker, coming back checks immediately when the data is stale.
     */
    fun setVisible(visible: Boolean) {
        screenVisible = visible
        if (!visible) {
            stopRefreshLoop()
            return
        }
        startRefreshLoop()
    }

    private fun startRefreshLoop() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            while (shouldRefreshNow()) {
                testPingIfNeeded()
                delay(PING_REFRESH_INTERVAL_MS)
            }
        }
    }

    private fun shouldRefreshNow(): Boolean = shouldRefreshPings(
        visible = screenVisible,
        connected = VpnState.status.value == VpnStatus.CONNECTED,
        networkAvailable = networkState(getApplication()) != NetworkState.UNAVAILABLE,
    )

    private fun stopRefreshLoop() {
        refreshJob?.cancel()
        refreshJob = null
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

    /** Confirms the scanned text and opens the wizard prefilled with it. */
    fun confirmImport() {
        val text = _importDialog.value.text.trim()
        if (text.isEmpty()) {
            _importDialog.update {
                it.copy(error = getApplication<Application>().getString(R.string.import_error_empty))
            }
            return
        }
        _importDialog.value = ImportDialogState()
        importController.open(text)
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

    // --- Loading and persistence --------------------------------------------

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

    /**
     * Persists one subscription and, for the wizard, makes it active, picks a
     * first usable server and invalidates the caches of the replaced one.
     * Returns a user-facing error, or `null` on success.
     */
    private suspend fun persistSubscription(
        url: String,
        subscription: LoadedSubscription,
        rawJson: String,
        existingId: String?,
        makeActive: Boolean,
    ): String? {
        val app = getApplication<Application>()
        val previousActiveUrl = subscriptions.value.active?.url
        val result = subscriptionRepository.save(
            url = url,
            subscription = subscription,
            rawJson = rawJson,
            existingId = existingId,
            makeActive = makeActive,
        )
        result.error?.let { return it.localizedMessage(app) }
        if (!makeActive) return null
        // A replaced subscription invalidates old speed samples, ping history
        // and bandit posteriors: auto mode must measure the new list fresh
        // instead of preferring a server that only scored well in the old one.
        if (previousActiveUrl != null && previousActiveUrl != url) {
            resetDerivedState()
        }
        // The previous connection error names servers of the old subscription:
        // it and its diagnostics are stale now (D2).
        resetConnectionState()
        val savedId = result.id
        if (savedId != null) {
            val saved = subscriptionRepository.subscriptions.first()
                .records.firstOrNull { it.id == savedId }
            if (saved?.selectedTag == null) {
                // Share-link entries have no raw record and cannot be used in config-v1.
                val first = subscription.outbounds
                    .firstOrNull { it.tag.isNotEmpty() && it.raw != null }
                if (first != null) {
                    subscriptionRepository.activateServer(savedId, first.tag)
                }
            }
        }
        return null
    }

    private suspend fun scheduleRefreshFailure(id: String, failures: Int) {
        val next = failures + 1
        subscriptionRepository.saveRefreshSchedule(
            subscriptionId = id,
            nextRefreshAtMillis = SubscriptionRefreshPolicy.nextAfterFailure(
                nowMillis = System.currentTimeMillis(),
                consecutiveFailures = next,
            ),
            consecutiveFailures = next,
        )
    }

    /** Speed samples and bandit posteriors of the previous list are stale. */
    private fun resetDerivedState() {
        ServerSpeedStore.reset()
        AutoSelector.installed?.reset()
    }

    private fun resetConnectionState() {
        if (canResetConnectionState(VpnState.status.value)) {
            VpnState.error.value = null
            VpnState.health.value = HealthState()
        }
    }

    private fun urlErrorRes(reason: SubscriptionUrl.Reason): Int = when (reason) {
        SubscriptionUrl.Reason.EMPTY -> R.string.subscription_url_error_empty
        SubscriptionUrl.Reason.NOT_HTTPS -> R.string.subscription_url_error_https
        SubscriptionUrl.Reason.NO_HOST -> R.string.subscription_url_error_host
    }

    /** Network + servers of one ping run; a changed network invalidates the cache. */
    private fun pingSignature(servers: List<SubscriptionOutbound>): String =
        currentNetworkKey(getApplication()) + "|" +
            servers.joinToString("|") { "${it.tag}@${OutboundEndpoint.format(it.raw)}" }

    override fun onCleared() {
        stopRefreshLoop()
        pingController.cancel()
        super.onCleared()
    }
}
