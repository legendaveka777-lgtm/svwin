package su.svwin.ui.connect

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import su.svwin.R
import su.svwin.core.NativeCore
import su.svwin.data.AppSettings
import su.svwin.diagnostics.DiagnosticsRepository
import su.svwin.data.LogLevel
import su.svwin.data.OutboundEndpoint
import su.svwin.data.SubscriptionOutbound
import su.svwin.data.SubscriptionState
import su.svwin.data.SubscriptionsState
import su.svwin.svwinApp
import su.svwin.ui.servers.PingController
import su.svwin.ui.servers.PingState
import su.svwin.ui.servers.PingTrigger
import su.svwin.ui.servers.ServerSpeedStore
import su.svwin.ui.servers.pingStateFor
import su.svwin.ui.servers.pingTargets
import su.svwin.ui.servers.toggleCollapsed
import su.svwin.vpn.AutoPhase
import su.svwin.vpn.DisconnectStateMachine
import su.svwin.vpn.HealthState
import su.svwin.vpn.NetworkState
import su.svwin.vpn.SvWinVpnService
import su.svwin.vpn.currentNetworkKey
import su.svwin.vpn.networkState
import su.svwin.vpn.VpnSession
import su.svwin.vpn.VpnState
import su.svwin.vpn.VpnStatus

/** How often a visible, not-connected screen re-measures its server. */
const val PING_REFRESH_INTERVAL_MS = 60_000L

/**
 * Whether the periodic re-measure runs: only while the screen is visible,
 * the tunnel is not connected and a network exists. Pure so the policy is
 * unit tested without a ViewModel.
 */
fun shouldRefreshPings(
    visible: Boolean,
    connected: Boolean,
    networkAvailable: Boolean,
): Boolean = visible && !connected && networkAvailable

class ConnectViewModel(application: Application) : AndroidViewModel(application) {

    private val stores = application.svwinApp
    private val settingsRepository = stores.settingsRepository
    private val subscriptionRepository = stores.subscriptionRepository
    private val meter = TrafficMeter()
    private val pingController = PingController(viewModelScope)
    private var connectJob: Job? = null
    private var lastStatsAt = 0L
    private var pingedSignature: String? = null
    private var screenVisible = false
    private var refreshJob: Job? = null
    private val disconnectMachine = DisconnectStateMachine(
        status = VpnState.status,
        error = VpnState.error,
        sendStop = {
            application.startService(
                Intent(application, SvWinVpnService::class.java)
                    .setAction(SvWinVpnService.ACTION_STOP),
            )
        },
        timeoutMessage = application.getString(R.string.error_vpn_stop_timeout),
    )

    /**
     * Optimistic «connecting» until the service reports a status: the button
     * reacts on the tap, not after the start intent has been built and the
     * service has processed it. The shared [VpnState] stays owned by the
     * service; this only overrides the visible state while the start is in
     * flight.
     */
    private val _pendingConnect = MutableStateFlow(false)

    /**
     * Full-auto probe progress published by [VpnSession] in [VpnState]: the
     * same run happens whichever entry point (this screen, the Quick Settings
     * tile, the widget) started the connection. `null` outside that phase;
     * the «Отмена» button cancels the job, so cancelling mid-probe simply
     * never starts the tunnel.
     */
    val autoModeProgress: StateFlow<AutoModeProgress?> = VpnState.autoProgress
        .map { progress ->
            progress?.let {
                AutoModeProgress(
                    done = it.done,
                    total = it.total,
                    phase = when (it.phase) {
                        AutoPhase.PING -> AutoModePhase.PING
                        AutoPhase.SPEED -> AutoModePhase.SPEED
                    },
                    restricted = it.restricted,
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * True after a full-auto run in which no server answered: the tunnel
     * still starts, on the selected (or first) server, and the screen warns
     * about it until dismissed.
     */
    val autoModeFallbackWarning: StateFlow<Boolean> = VpnState.autoFallback

    fun dismissAutoModeFallbackWarning() {
        VpnState.autoFallback.value = false
    }

    val status: StateFlow<VpnStatus> = combine(VpnState.status, _pendingConnect) { actual, pending ->
        if (pending && actual == VpnStatus.DISCONNECTED) VpnStatus.CONNECTING else actual
    }.stateIn(viewModelScope, SharingStarted.Eagerly, VpnState.status.value)

    val error = VpnState.error
    val health = VpnState.health
    val stats = MutableStateFlow<VpnStats?>(null)
    val statsError = MutableStateFlow<String?>(null)
    val traffic = MutableStateFlow(TrafficSpeed())

    /** Live rx+tx of the tunnel; feeds the remaining-allowance display. */
    val sessionBytes: StateFlow<Long> = stats
        .map { it?.sessionBytes ?: 0L }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0L)
    /** Shared process-wide subscription state: one parse for every screen. */
    val subscription: StateFlow<SubscriptionState> = stores.subscription

    /** Every saved subscription plus the active one (quick picker, subscription row). */
    val subscriptions: StateFlow<SubscriptionsState> = stores.subscriptions

    /** Settings the Connect screen reads directly (speed row, MTU, ...). */
    val settings: StateFlow<AppSettings> = stores.settings

    // Happ-like server sheet state.
    val pings: StateFlow<Map<String, PingState>> = pingController.states

    /** Last measured download speeds per server, shown in the server list. */
    val speeds: StateFlow<Map<String, Double>> = ServerSpeedStore.speeds
    val pingRunning: StateFlow<Boolean> = pingController.running
    val pingUnavailable: StateFlow<Boolean> = pingController.unavailable

    private val _onlyAvailable = MutableStateFlow(false)
    val onlyAvailable: StateFlow<Boolean> = _onlyAvailable.asStateFlow()

    private val _sortByPing = MutableStateFlow(false)
    val sortByPing: StateFlow<Boolean> = _sortByPing.asStateFlow()

    private val _collapsedGroups = MutableStateFlow<Set<String>>(emptySet())
    val collapsedGroups: StateFlow<Set<String>> = _collapsedGroups.asStateFlow()

    private val _panelExpanded = MutableStateFlow(true)
    val panelExpanded: StateFlow<Boolean> = _panelExpanded.asStateFlow()

    init {
        // Stats belong to a live tunnel only; drop them whenever the service
        // reports anything else, instead of keeping values from a dead session.
        viewModelScope.launch {
            VpnState.status.collect { current ->
                // CHECKING is still our own start (auto-mode probing), so the
                // optimistic state survives until the service answers with a
                // real tunnel state or the attempt ends.
                if (current != VpnStatus.DISCONNECTED && current != VpnStatus.CHECKING) {
                    _pendingConnect.value = false
                }
                if (current != VpnStatus.CONNECTED) resetSession()
            }
        }
        // A new subscription makes the previous connection error and its
        // diagnostics stale: they name servers that no longer exist (D2).
        viewModelScope.launch {
            var previous: String? = null
            subscription.collect { current ->
                val key = connectionSubscriptionKey(current)
                if (previous == null) {
                    // The StateFlow starts with a synthetic empty value; the
                    // first real subscription is the baseline, not a change.
                    if (current != SubscriptionState()) previous = key
                    return@collect
                }
                if (shouldResetConnectionState(previous, key, VpnState.status.value)) {
                    VpnState.error.value = null
                    VpnState.health.value = HealthState()
                }
                previous = key
            }
        }
    }

    fun connect() {
        val context = getApplication<Application>()
        // Defense in depth: the button is disabled without a usable server,
        // but a stale caller must never start a tunnel with no selection.
        // A pending start counts as busy too, so a double tap cannot start
        // two services before the first status arrives.
        if (_pendingConnect.value || VpnSession.isBusy()) return
        VpnState.error.value = null
        VpnState.autoFallback.value = false
        _pendingConnect.value = true
        connectJob = viewModelScope.launch {
            try {
                // Auto mode is part of the shared VpnSession path: the tile
                // and the widget run it too, and its progress is published
                // through VpnState instead of local state.
                val started = VpnSession.connect(
                    context,
                    pingMsFor = { outbound ->
                        (pingStateFor(outbound, pingController.states.value) as? PingState.Ok)?.rttMs
                    },
                )
                if (started) resetSession() else _pendingConnect.value = false
            } catch (cancelled: CancellationException) {
                // The user cancelled while the start was still being prepared.
                _pendingConnect.value = false
                throw cancelled
            }
        }
    }

    /**
     * Asks the service to stop and waits for its confirmation. The UI state is
     * not switched to "disconnected" here: only the service closing the TUN
     * makes that true.
     */
    fun disconnect() {
        // A start that is still being prepared never reached the service:
        // cancel it instead of racing it with a stop intent.
        val pending = connectJob
        if (pending != null && pending.isActive) {
            pending.cancel()
            _pendingConnect.value = false
        }
        connectJob = null
        disconnectMachine.requestStop(viewModelScope)
    }

    /** Chooses a server of [subscriptionId] and focuses that subscription. */
    fun select(subscriptionId: String?, tag: String) {
        viewModelScope.launch {
            val id = subscriptionId ?: subscriptions.value.active?.id ?: return@launch
            subscriptionRepository.activateServer(id, tag)
        }
    }

    /** Makes [subscriptionId] active and chooses [tag] inside it, atomically. */
    fun activateServer(subscriptionId: String, tag: String) {
        viewModelScope.launch { subscriptionRepository.activateServer(subscriptionId, tag) }
    }

    /** Probes every server of the loaded subscription (bounded parallelism). */
    fun testPing() {
        val servers = subscription.value.selectableOutbounds
        pingedSignature = pingSignature(servers)
        pingController.test(servers)
    }

    /**
     * Automatic run when the list changes: only the selected server, so
     * opening the sheet never probes all 43 servers. The rest is measured by
     * the «Тест пинга» button and by the ping filters.
     */
    fun testPingIfNeeded() {
        if (networkState(getApplication()) == NetworkState.UNAVAILABLE) return
        val servers = subscription.value.selectableOutbounds
        if (servers.isEmpty()) return
        val targets = pingTargets(servers, subscription.value.selectedTag, PingTrigger.AUTO)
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
     * ([PING_REFRESH_INTERVAL_MS]): a server that rotted while the screen sat
     * idle gets a fresh number instead of a stale one. Leaving the screen or
     * connecting stops the ticker; coming back checks immediately (the
     * signature check makes that a no-op when the data is still fresh).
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

    fun togglePanel() {
        _panelExpanded.update { !it }
    }

    fun onPermissionDenied() {
        VpnState.status.value = VpnStatus.ERROR
        VpnState.error.value = getApplication<Application>().getString(R.string.error_vpn_permission_denied)
        DiagnosticsRepository.record("connect", "VPN permission denied", level = LogLevel.WARN)
    }

    fun dismissError() {
        VpnState.error.value = null
        val status = VpnState.status.value
        if (status == VpnStatus.ERROR) {
            // «Закрыть» hides the diagnostics card too: leaving it behind
            // trapped the user in an error screen with a technical log (D3).
            VpnState.health.value = HealthState()
            VpnState.status.value = statusAfterErrorDismiss(status)
        }
    }

    /** Reads and parses stats off the main thread; called once per second while connected. */
    suspend fun refreshStats() {
        val handle = VpnState.handle.value
        if (handle == 0L) return
        val app = getApplication<Application>()
        val result = withContext(Dispatchers.IO) {
            try {
                StatsParser.parse(NativeCore.stats(handle))
            } catch (error: CancellationException) {
                throw error
            } catch (error: RuntimeException) {
                StatsParseResult.Invalid(
                    error.message ?: app.getString(R.string.error_stats_call_failed),
                )
            } catch (error: LinkageError) {
                // UnsatisfiedLinkError, or NoClassDefFoundError after a failed init.
                StatsParseResult.Invalid(
                    app.getString(R.string.error_native_unavailable_detail, error.message.orEmpty()),
                )
            }
        }
        when (result) {
            is StatsParseResult.Parsed -> {
                stats.value = result.stats
                statsError.value = null
                val now = SystemClock.elapsedRealtime()
                val elapsed = if (lastStatsAt == 0L) 0L else now - lastStatsAt
                lastStatsAt = now
                traffic.value = meter.update(result.stats.rxBytes, result.stats.txBytes, elapsed)
            }

            is StatsParseResult.Invalid -> statsError.value = result.reason
        }
    }

    override fun onCleared() {
        stopRefreshLoop()
        disconnectMachine.cancel()
        pingController.cancel()
        super.onCleared()
    }

    private fun resetSession() {
        stats.value = null
        statsError.value = null
        traffic.value = TrafficSpeed()
        lastStatsAt = 0L
        meter.reset()
    }

    /**
     * Identity of one ping run: the network it ran on plus every server.
     * A changed network (wifi -> cellular) invalidates the cached results,
     * because a latency measured on another link says nothing about this one.
     */
    private fun pingSignature(servers: List<SubscriptionOutbound>): String =
        currentNetworkKey(getApplication()) + "|" +
            servers.joinToString("|") { "${it.tag}@${OutboundEndpoint.format(it.raw)}" }

    private fun fail(message: String) {
        VpnState.status.value = VpnStatus.ERROR
        VpnState.error.value = message
        DiagnosticsRepository.record("connect", "failed: $message", level = LogLevel.ERROR)
    }
}
