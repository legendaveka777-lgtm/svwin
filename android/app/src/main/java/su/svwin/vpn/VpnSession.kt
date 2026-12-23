package su.svwin.vpn

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import su.svwin.R
import su.svwin.config.ConfigJson
import su.svwin.data.AndroidId
import su.svwin.data.AppSettings
import su.svwin.data.HwidMode
import su.svwin.data.Ipv6CapabilityCache
import su.svwin.data.Ipv6Mode
import su.svwin.data.LogLevel
import su.svwin.data.OutboundEndpoint
import su.svwin.data.SettingsRepository
import su.svwin.data.SubscriptionOutbound
import su.svwin.data.SubscriptionRepository
import su.svwin.data.SubscriptionState
import su.svwin.data.lastResortMarkers
import su.svwin.diagnostics.DiagnosticsRepository
import su.svwin.svwinApp
import su.svwin.ui.connect.AutoBandit

/**
 * Starts and stops the tunnel outside the Connect screen: the Quick Settings
 * tile and the home-screen widget use the same preparation path as
 * [su.svwin.ui.connect.ConnectViewModel], so the selected server, settings and
 * the failover plan cannot drift between the entry points.
 *
 * [VpnState] stays owned by [SvWinVpnService]; this only requests the start
 * and reports preparation failures the same way the screen does.
 */
object VpnSession {

    /** Guards the window between a tap and the service publishing CONNECTING. */
    private val starting = AtomicBoolean(false)

    /**
     * Generation of the current connect attempt. A disconnect (or a newer
     * attempt) bumps it, so a probe run that finishes late cannot start a
     * tunnel the user already cancelled. The final check and the service
     * command it guards are one critical section (see [StartGate]).
     */
    private val gate = StartGate()

    /** A tunnel is up or being established; another start would race it. */
    fun isBusy(status: VpnStatus = VpnState.status.value): Boolean =
        starting.get() ||
            status == VpnStatus.CONNECTING ||
            status == VpnStatus.CHECKING ||
            status == VpnStatus.CONNECTED

    /** Asks the service to stop; the service publishes the resulting state. */
    fun disconnect(context: Context) {
        // Cancels a pending start that is still probing or about to start:
        // the generation bump and the STOP are one critical section, so a
        // start that passed the check either already reached the service
        // (this STOP then cancels it) or never will.
        gate.cancel {
            try {
                context.startService(
                    Intent(context, SvWinVpnService::class.java)
                        .setAction(SvWinVpnService.ACTION_STOP),
                )
            } catch (error: RuntimeException) {
                VpnState.error.value =
                    error.message ?: context.getString(R.string.error_vpn_service_start)
            }
        }
    }

    /**
     * Builds the start intent for the selected server and starts the service.
     *
     * [pingMsFor] orders the failover tail when the user chose
     * [ServerOrder.PING]; the selected server always stays first.
     *
     * [selectedTagOverride] names the server to start with instead of the
     * stored selection (full auto mode, after its probe run chose the
     * fastest server); `null` keeps the stored selection. The stored
     * selection itself is never rewritten here.
     *
     * @return true when the service start was requested.
     */
    suspend fun connect(
        context: Context,
        pingMsFor: (SubscriptionOutbound) -> Long? = { null },
        selectedTagOverride: String? = null,
    ): Boolean {
        if (!starting.compareAndSet(false, true)) return false
        val generation = gate.nextAttempt()
        try {
            val status = VpnState.status.value
            if (status == VpnStatus.CONNECTING ||
                status == VpnStatus.CHECKING ||
                status == VpnStatus.CONNECTED
            ) {
                return false
            }
            VpnState.error.value = null
            val settingsRepository = SettingsRepository(context)
            val settings = settingsRepository.settings.first()
            HealthLog.logServerSwitches = settings.logServerSwitches
            val hwid = when (settings.hwidMode) {
                HwidMode.CUSTOM -> settings.hwidValue
                HwidMode.AUTO -> AndroidId.read(context)
                HwidMode.PRESET -> settings.presetHwidValue
            }
            if (hwid == null) {
                fail(context, context.getString(R.string.error_android_id_unavailable))
                return false
            }
            val subscriptionsState = SubscriptionRepository(context).subscriptions.first()
            val subscriptionState = subscriptionsState.combined
            if (subscriptionsState.records.isNotEmpty() && !subscriptionsState.hasEnabled) {
                fail(context, context.getString(R.string.error_no_enabled_subscription))
                return false
            }
            // The same auto scenario runs for every entry point: the tile and
            // the widget reach this method, not the Connect screen.
            val autoChoice = if (selectedTagOverride == null) {
                autoSelect(context, settings, subscriptionState, generation)
            } else {
                null
            }
            if (generation != gate.current()) {
                // Cancelled while probing: the disconnect owns the state now.
                if (VpnState.status.value == VpnStatus.CHECKING) {
                    VpnState.status.value = VpnStatus.DISCONNECTED
                }
                return false
            }
            val server = when {
                selectedTagOverride != null -> subscriptionState.selectableOutbounds.firstOrNull {
                    it.tag == selectedTagOverride
                }

                autoChoice != null -> subscriptionState.selectableOutbounds.firstOrNull {
                    it.tag == autoChoice.tag &&
                        (autoChoice.subscriptionId == null ||
                            it.subscriptionId == autoChoice.subscriptionId)
                }

                else -> subscriptionState.selected
            }
            if (server == null) {
                fail(context, context.getString(R.string.error_no_server_selected))
                return false
            }
            if (server.raw == null) {
                fail(context, context.getString(R.string.error_selected_server_unsupported))
                return false
            }
            // One IPv6 decision for the whole session: the TUN addressing,
            // the core DNS flag and every plan entry must agree, otherwise
            // AAAA answers would reach apps that have no IPv6 address. An
            // unknown or stale server stays IPv4-only (::/0 is still
            // captured); the service refreshes the cache while connected.
            val ipv6 = ipv6Enabled(settings, server, settingsRepository)
            // Automatic MTU: the link the tunnel will run over and the
            // encapsulation overhead of this outbound decide the TUN size.
            // Resolved once here and carried in the intent, so the service,
            // the config payload and the failover plan cannot disagree.
            // Reading the link MTU is a series of ConnectivityManager binder
            // calls: never on the caller's (usually main) thread.
            val linkMtu = withContext(Dispatchers.IO) { NetworkMtu(context).linkMtu() }
            val mtu = TunnelMtu.estimate(
                mode = settings.mtuMode,
                manualMtu = settings.mtu,
                networkMtu = linkMtu,
                traits = MtuTraits.of(server.raw, server.protocol),
            )
            // Config JSON for the selected server and the whole failover plan
            // is CPU-heavy string work: keep it off the caller's thread.
            val dns = settings.effectiveDns(SystemDns.servers(context))
            val split = splitTunnelExtras(settings)
            val config = try {
                withContext(Dispatchers.Default) {
                    ConfigJson.forServer(
                        hwid = hwid,
                        mode = settings.hwidMode,
                        outbound = server,
                        ipv6 = ipv6,
                        dns = dns,
                        mtu = mtu.mtu,
                        lanBypass = settings.lanBypass,
                        dnsQueryStrategy = settings.dnsQueryStrategy,
                        muxEnabled = settings.muxEnabled,
                        muxConcurrency = settings.muxConcurrency,
                    )
                }
            } catch (invalid: IllegalArgumentException) {
                fail(context, context.getString(R.string.error_hwid_invalid))
                return false
            }
            val plan = try {
                withContext(Dispatchers.Default) {
                    failoverPlan(
                        state = subscriptionState,
                        selected = server,
                        hwid = hwid,
                        settings = settings,
                        dns = dns,
                        mtu = mtu.mtu,
                        ipv6 = ipv6,
                        pingMsFor = pingMsFor,
                        bandit = runCatching { context.svwinApp.autoBandit }.getOrNull(),
                    )
                }
            } catch (invalid: IllegalArgumentException) {
                fail(context, context.getString(R.string.error_hwid_invalid))
                return false
            }
            val intent = Intent(context, SvWinVpnService::class.java)
                .setAction(SvWinVpnService.ACTION_START)
                .putExtra(SvWinVpnService.EXTRA_CONFIG_JSON, config)
                .putExtra(SvWinVpnService.EXTRA_SERVERS_JSON, plan)
                .putExtra(SvWinVpnService.EXTRA_IPV6, ipv6)
                .putExtra(SvWinVpnService.EXTRA_IPV6_MODE, settings.ipv6Mode.name)
                .putExtra(SvWinVpnService.EXTRA_HEALTH_CHECK, settings.healthCheck)
                .putExtra(SvWinVpnService.EXTRA_WATCHDOG, settings.watchdog)
                .putExtra(SvWinVpnService.EXTRA_MTU, mtu.mtu)
                .putExtra(SvWinVpnService.EXTRA_MTU_MODE, mtu.mode.name)
                .putExtra(SvWinVpnService.EXTRA_MTU_OVERHEAD, mtu.overhead)
                .putExtra(SvWinVpnService.EXTRA_MTU_NETWORK, mtu.networkMtu ?: 0)
                .putExtra(SvWinVpnService.EXTRA_CHECK_TIMEOUT_SECONDS, settings.checkTimeoutSeconds)
                .putExtra(SvWinVpnService.EXTRA_MAX_ATTEMPTS, settings.maxAttempts)
                .putExtra(SvWinVpnService.EXTRA_KEEPALIVE_SECONDS, settings.keepaliveSeconds)
                .putExtra(SvWinVpnService.EXTRA_ROUTING_MODE, split.routingMode)
                .putStringArrayListExtra(
                    SvWinVpnService.EXTRA_SELECTED_APPS,
                    ArrayList(split.selectedApps),
                )
            // A cancelled caller (Connect screen «Отмена») must not start the
            // service after a probe finished in the same tick.
            currentCoroutineContext().ensureActive()
            // The last generation check and the start are one critical
            // section: a disconnect either wins here (no start is sent) or
            // its STOP follows this start in the service.
            var startError: RuntimeException? = null
            val started = gate.startIfCurrent(generation) {
                try {
                    ContextCompat.startForegroundService(context, intent)
                    true
                } catch (error: RuntimeException) {
                    startError = error
                    false
                }
            }
            if (startError != null) {
                fail(
                    context,
                    startError?.message ?: context.getString(R.string.error_vpn_service_start),
                )
            }
            return started == true
        } finally {
            starting.set(false)
        }
    }

    /**
     * Runs the full-auto selection for one attempt and returns the chosen
     * tag, or `null` to keep the stored selection.
     *
     * The probe phase is published as [VpnStatus.CHECKING] (the Quick Settings
     * tile then shows «Проверка…») with [VpnState.autoProgress]. No network, no
     * installed picker, a picker hanging past the hard cap or a crashing probe
     * all degrade to the stored server, which is the pre-auto-mode behaviour;
     * a run that merely ran out of its soft budget returns the best server
     * measured so far instead.
     */
    private suspend fun autoSelect(
        context: Context,
        settings: AppSettings,
        subscription: SubscriptionState,
        generation: Long,
    ): AutoChoice? {
        if (!settings.autoModeFull) return null
        if (subscription.selectableOutbounds.size <= 1) return null
        val previous = VpnState.status.value
        if (previous != VpnStatus.DISCONNECTED && previous != VpnStatus.ERROR) return null
        val network = networkState(context)
        if (network == NetworkState.UNAVAILABLE) {
            DiagnosticsRepository.record(
                "connect",
                "auto mode skipped: no network, using stored server",
                level = LogLevel.WARN,
            )
            return null
        }
        // A network that exists but is not validated (captive portal, mobile
        // whitelist) gets only the provider's whitelist pool, not a full sweep.
        val restricted = network == NetworkState.RESTRICTED
        VpnState.autoFallback.value = false
        VpnState.status.value = VpnStatus.CHECKING
        var chosen: AutoChoice? = null
        try {
            val choice = AutoSelector.choose(
                settings = settings,
                subscription = subscription,
                networkAvailable = true,
                networkKey = currentNetworkKey(context),
                networkRestricted = restricted,
                mobileNetwork = isCellularNetwork(context),
            ) { progress ->
                if (generation == gate.current()) {
                    VpnState.autoProgress.value = progress.copy(restricted = restricted)
                }
            }
            if (choice != null) {
                // A fallback choice is the stored server, not a measured one:
                // overriding with it would replace a manual selection with the
                // first server of the list. Keep the stored selection and only
                // warn.
                VpnState.autoFallback.value = choice.usedFallback
                if (!choice.usedFallback) chosen = choice
                DiagnosticsRepository.record(
                    "connect",
                    "auto mode: ${if (choice.usedFallback) "fallback to" else "selected"} " +
                        choice.tag,
                )
            }
        } finally {
            VpnState.autoProgress.value = null
            // A successful choice keeps CHECKING until the service publishes
            // CONNECTING; every other exit returns to the state before the run.
            if (chosen == null &&
                generation == gate.current() &&
                VpnState.status.value == VpnStatus.CHECKING
            ) {
                VpnState.status.value = previous
            }
        }
        return chosen
    }

    /**
     * Ordered failover plan: selected server first, the rest sorted by ping
     * when [ServerOrder.PING] is chosen (unmeasured servers last), then by the
     * bandit's preference inside each whitelist group. The bandit order never
     * lifts a whitelist server above a normal one and never moves the selected
     * server.
     */
    private fun failoverPlan(
        state: SubscriptionState,
        selected: SubscriptionOutbound,
        hwid: String,
        settings: AppSettings,
        dns: List<String>,
        mtu: Int,
        ipv6: Boolean,
        pingMsFor: (SubscriptionOutbound) -> Long?,
        bandit: AutoBandit? = null,
    ): String {
        val candidates = failoverCandidates(selected, state.selectableOutbounds)
        val banditOrder = bandit
            ?.preferred(candidates.map { it.tag })
            .orEmpty()
        val ordered = orderFailoverPlan(
            candidates = candidates,
            order = settings.serverOrder,
            whitelistMarkers = settings.lastResortMarkers(),
            pingMsFor = pingMsFor,
            banditOrder = banditOrder,
        )
        val servers = ordered.map { outbound ->
            HealthServer(
                tag = outbound.tag,
                name = outbound.name,
                config = ConfigJson.forServer(
                    hwid = hwid,
                    mode = settings.hwidMode,
                    outbound = outbound,
                    ipv6 = ipv6,
                    dns = dns,
                    mtu = mtu,
                    lanBypass = settings.lanBypass,
                    dnsQueryStrategy = settings.dnsQueryStrategy,
                    muxEnabled = settings.muxEnabled,
                    muxConcurrency = settings.muxConcurrency,
                ),
            )
        }
        return HealthServer.encode(servers)
    }

    private fun fail(context: Context, message: String) {
        VpnState.status.value = VpnStatus.ERROR
        VpnState.error.value = message
        DiagnosticsRepository.record("connect", "failed: $message", level = LogLevel.ERROR)
    }
}

/**
 * IPv6 decision of one session: the user mode plus the cached per-server
 * probe result ([Ipv6CapabilityCache.resolve]). [Ipv6Mode.AUTO] announces
 * IPv6 only for a fresh successful probe; an unknown or stale server stays
 * IPv4-only, which is always safe because `::/0` is still routed into the
 * TUN. The service refreshes the cache in the background meanwhile.
 *
 * The cache key is the server endpoint, the same key the service writes its
 * probe result under ([recordIpv6Probe]): a server that answered the IPv6
 * probe is remembered here, not just logged.
 */
internal suspend fun ipv6Enabled(
    settings: AppSettings,
    server: SubscriptionOutbound,
    repository: SettingsRepository,
    nowMs: Long = System.currentTimeMillis(),
): Boolean {
    val endpoint = OutboundEndpoint.hostPort(server.raw)
    val cached = endpoint?.let {
        repository.ipv6Capability(Ipv6CapabilityCache.key(it))
    }
    return Ipv6CapabilityCache.resolve(settings.ipv6Mode, cached, nowMs)
}
