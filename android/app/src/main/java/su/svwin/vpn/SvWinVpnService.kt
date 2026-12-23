package su.svwin.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import su.svwin.MainActivity
import su.svwin.R
import su.svwin.core.NativeCore
import su.svwin.data.AppSettings
import su.svwin.data.Ipv6Mode
import su.svwin.data.LogLevel
import su.svwin.data.MtuMode
import su.svwin.data.RoutingMode
import su.svwin.diagnostics.DiagnosticsRepository
import su.svwin.svwinApp
import su.svwin.ui.connect.AutoBandit

/**
 * Foreground `VpnService` that owns the TUN descriptor and the connection
 * health of the tunnel.
 *
 * Ownership follows `contracts/jni.md` rule 1: Rust reads and writes the fd,
 * Java closes it. The native core starts on the first server and
 * [VpnStatus.CONNECTED] is published at once - the tunnel exists as soon as
 * the core does. Health checks never delay that status: the optional probe
 * (see [ConnectionProbe]) and the watchdog run in the background, and only a
 * failure they report starts the rotation to the next servers of the plan,
 * up to [MAX_ATTEMPTS] per cycle. The checks are suspended while the screen is
 * off or the device is in Doze.
 *
 * The probe and the watchdog are user settings ([ConnectionHealthOptions],
 * intent extras [EXTRA_HEALTH_CHECK] / [EXTRA_WATCHDOG]). The probe is off by
 * default; with it off the watchdog falls back to the traffic counters.
 */
class SvWinVpnService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var healthJob: Job? = null

    /**
     * Guards [handle] and [activeServer] between the main thread and the
     * health loop, and every write of [tunnel] (publish and release). Reads of
     * [tunnel] that do not need the lock are safe because the field itself is
     * [Volatile].
     */
    private val lock = Any()

    @Volatile
    private var tunnel: ParcelFileDescriptor? = null
    private var handle: Long = 0L
    private var activeServer: HealthServer? = null
    private var rotation: ServerRotation? = null
    private var probe: TunnelProbe? = null

    /** Background IPv6-egress probes; `null` unless the mode is [Ipv6Mode.AUTO]. */
    @Volatile
    private var ipv6Probes: Ipv6ProbeCoordinator? = null

    /** Cache writes of the IPv6 probes; only touched off the main thread. */
    private val settingsRepository by lazy { applicationContext.svwinApp.settingsRepository }

    /**
     * Shared bandit of the process: every failed attempt cools the server down
     * and every answered one clears it, so the failover plan (ordered by the
     * same posterior in [VpnSession]) stops preferring a server that just died.
     * Absent only outside the real application (unit tests).
     */
    private val bandit: AutoBandit? get() = runCatching { svwinApp.autoBandit }.getOrNull()

    /** Last start intent, kept so [ACTION_RESTART] can rebuild the tunnel. */
    private var lastStartIntent: Intent? = null

    /**
     * Last `startId` delivered by the system. Service-level stops go through
     * `stopSelf(lastStartId)` so a start request that arrived meanwhile is not
     * discarded with the service (Android stops all pending starts on a plain
     * `stopSelf()`); a newer request is handled by its own command instead.
     * The health loop does not read this field: it stops with the startId of
     * its own [HealthSession]. Written on the main thread.
     */
    @Volatile
    private var lastStartId: Int = 0

    /**
     * Ownership of the current session. The health loop carries the token it
     * was started with and runs every shared mutation through it, so a loop of
     * an older session - cancelled, but parked in the non-cancellable probe -
     * can neither release the newer TUN nor overwrite its state (§4.1,
     *  §2.4).
     */
    private val sessions = SessionGuard()

    /**
     * Identity of one tunnel session: its [token] in [sessions] and the
     * startId of the command that created it. The health loop carries this
     * object, so it never reads these values from the fields of a newer
     * session; stopping with [startId] also never consumes a newer start
     * request (the `stopSelf(int)` contract).
     */
    private data class HealthSession(val token: Long, val startId: Int)

    /** Runs [block] only while this session still owns the service. */
    private fun <T> HealthSession.ifActive(block: () -> T): T? =
        sessions.ifCurrent(token, block)

    /** Probe period of the watchdog, from the keepalive setting. */
    private var watchdogIntervalMs: Long = AppSettings.DEFAULT_KEEPALIVE * 1000L

    /**
     * Screen/Doze state for the watchdog: it parks while the screen is off
     * instead of waking up every 5 s, and resumes when the screen is back.
     */
    private val interactivity = InteractivityGate()

    /** Keeps [interactivity] in sync with the screen and Doze broadcasts. */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            val power = getSystemService(PowerManager::class.java) ?: return
            interactivity.update(power.isInteractive && !power.isDeviceIdleMode)
        }
    }

    /** How the current TUN MTU was chosen and what it was computed from. */
    private var mtuMode = MtuMode.MANUAL
    private var mtuOverhead = 0
    private var activeMtu = AppSettings.DEFAULT_MTU

    /**
     * Watches the default network for the  fast path: every change
     * triggers a native rebind first (both MTU modes), and only a
     * significant automatic-MTU move or a failed rebind restarts.
     */
    private var netMonitor: NetworkMtuMonitor? = null

    /**
     * One network-change run at a time: Android reports several callbacks per
     * transition, and every run rebinds the native sockets and drops the
     * pooled tunnels, so overlapping runs only churn.
     */
    private val netChange = NetworkChangeCoalescer()

    override fun onCreate() {
        super.onCreate()
        // The service may be restarted without the activity; TLS from the
        // core still needs the platform verifier initialized. A missing .so
        // (unsupported ABI) or a failed verifier init must not crash service
        // creation: later native calls already report "unavailable".
        try {
            NativeCore.initPlatformTls(applicationContext)
        } catch (error: LinkageError) {
            DiagnosticsRepository.record(
                "vpn",
                "native TLS unavailable: ${error.javaClass.simpleName}",
                level = LogLevel.WARN,
            )
        } catch (error: RuntimeException) {
            DiagnosticsRepository.record(
                "vpn",
                "native TLS init failed: ${error.message ?: error.javaClass.simpleName}",
                level = LogLevel.WARN,
            )
        }
        DiagnosticsRepository.record("vpn", "service created")
        createNotificationChannel()
        registerScreenReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_START -> startTunnel(intent)
            ACTION_STOP -> stopTunnel(VpnStatus.DISCONNECTED)
            ACTION_RESTART -> restartTunnel(intent)
            else -> {
                // The system may start an always-on VPN without an action; there
                // is no configuration source for that yet. Never tear down a
                // tunnel that is already established.
                if (tunnel == null) stopSelf(lastStartId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        // Ends the session first: nothing its health loop still runs may
        // release or republish after this point.
        sessions.invalidate()
        DiagnosticsRepository.record("vpn", "permission revoked by the system", level = LogLevel.WARN)
        HealthLog.event("revoked")
        healthJob?.cancel()
        releaseTunnel()
        VpnState.health.update { it.copy(checking = false) }
        VpnState.status.value = VpnStatus.ERROR
        VpnState.error.value = getString(R.string.error_vpn_permission_revoked)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        sessions.invalidate()
        healthJob?.cancel()
        healthJob = null
        releaseTunnel()
        unregisterScreenReceiver()
        stopForeground(STOP_FOREGROUND_REMOVE)
        val status = VpnState.status.value
        if (status == VpnStatus.CONNECTED ||
            status == VpnStatus.CONNECTING ||
            status == VpnStatus.CHECKING
        ) {
            VpnState.status.value = VpnStatus.DISCONNECTED
        }
        VpnState.health.update { it.copy(checking = false) }
        DiagnosticsRepository.record("vpn", "service destroyed: status=${VpnState.status.value}")
        scope.cancel()
        super.onDestroy()
    }

    private fun startTunnel(intent: Intent) {
        // Already resolved by the caller: TUN addressing, core DNS flag and
        // this extra all come from the same Ipv6CapabilityCache.resolve.
        val ipv6 = intent.getBooleanExtra(EXTRA_IPV6, false)
        val ipv6Mode = Ipv6Mode.fromStorage(intent.getStringExtra(EXTRA_IPV6_MODE))
        if (tunnel != null) return
        // The new session is opened before anything is published: an action
        // of the old loop that still runs finishes first, and none can start
        // after it, so the release of the old session cannot touch this one.
        val session = HealthSession(sessions.begin(), lastStartId)
        lastStartIntent = intent
        DiagnosticsRepository.record("vpn", "connect requested")
        VpnState.status.value = VpnStatus.CONNECTING
        VpnState.error.value = null
        VpnState.health.value = HealthState()
        // The probe refreshes the per-server cache for the next connection;
        // it runs in the background and is never awaited by the health loop.
        ipv6Probes = if (ipv6Mode == Ipv6Mode.AUTO) {
            Ipv6ProbeCoordinator(scope, NativeIpv6Probe()) { server, result, countInSession ->
                recordIpv6Probe(settingsRepository, server, result, countInSession = countInSession)
            }
        } else {
            null
        }
        val tunnelOptions = TunnelOptions.fromExtras(
            mtu = intent.getIntExtra(EXTRA_MTU, 0).takeIf { it > 0 },
            checkTimeoutSeconds = intent.getIntExtra(EXTRA_CHECK_TIMEOUT_SECONDS, 0)
                .takeIf { it > 0 },
            maxAttempts = intent.getIntExtra(EXTRA_MAX_ATTEMPTS, 0).takeIf { it > 0 },
            keepaliveSeconds = intent.getIntExtra(EXTRA_KEEPALIVE_SECONDS, 0)
                .takeIf { it > 0 },
            mtuMode = intent.getStringExtra(EXTRA_MTU_MODE),
            mtuOverhead = intent.getIntExtra(EXTRA_MTU_OVERHEAD, 0),
            networkMtu = intent.getIntExtra(EXTRA_MTU_NETWORK, 0),
        )
        mtuMode = tunnelOptions.mtuMode
        mtuOverhead = tunnelOptions.mtuOverhead
        activeMtu = tunnelOptions.mtu
        watchdogIntervalMs = tunnelOptions.keepaliveMs
        val routingMode = RoutingMode.fromStorage(intent.getStringExtra(EXTRA_ROUTING_MODE))
        val selectedApps = intent.getStringArrayListExtra(EXTRA_SELECTED_APPS)?.toSet().orEmpty()
        try {
            startForegroundCompat(buildNotification(getString(R.string.notification_connecting)))
            val descriptor = establishTunnel(ipv6, tunnelOptions.mtu, routingMode, selectedApps)
                ?: throw IllegalStateException(getString(R.string.error_no_vpn_permission))
            // Published under the lock releaseTunnel uses: a release that races
            // this start is ordered before or after the publish, never inside
            // it, and the volatile field makes the descriptor visible to the
            // health loop and the network callback without locking a read.
            synchronized(lock) { tunnel = descriptor }
            publishMtu(tunnelOptions)
            startNetMonitor(session)
            val plan = planFrom(intent)
            if (plan.isEmpty()) throw IllegalStateException(getString(R.string.error_no_server_selected))
            rotation = ServerRotation(plan, maxAttempts = tunnelOptions.maxAttempts)
            val options = ConnectionHealthOptions.fromExtras(
                healthCheck = intent.getBooleanExtra(EXTRA_HEALTH_CHECK, true),
                watchdog = intent.getBooleanExtra(EXTRA_WATCHDOG, true),
            )
            probe = if (options.checkConnection) {
                ConnectionProbe(
                    protect = { socket -> protect(socket) },
                    connectTimeoutMs = tunnelOptions.checkTimeoutMs.toInt(),
                    readTimeoutMs = tunnelOptions.checkTimeoutMs.toInt(),
                )
            } else {
                null
            }
            HealthLog.event(
                "plan",
                server = plan.first().tag,
                servers = plan.size,
                error = if (options.checkConnection) null else "probe disabled",
            )
            launchHealthLoop(options, session)
        } catch (error: RuntimeException) {
            fail(session, error.message ?: error.javaClass.simpleName)
        } catch (error: LinkageError) {
            // Covers UnsatisfiedLinkError and the NoClassDefFoundError that the
            // JVM raises on later accesses after a failed NativeCore init.
            fail(session, getString(R.string.error_native_unavailable_detail, error.message.orEmpty()))
        }
    }

    /**
     * Reports the MTU of this tunnel: an `mtu-auto` event when it was derived
     * from the network, and the value on the health card either way.
     */
    private fun publishMtu(options: TunnelOptions) {
        VpnState.health.update { it.copy(mtu = options.mtu) }
        if (options.mtuMode != MtuMode.AUTO) return
        HealthLog.event(
            "mtu-auto",
            error = "network=${options.networkMtu ?: "unknown"} " +
                "overhead=${options.mtuOverhead} mtu=${options.mtu}",
        )
    }

    /** Watches the underlying network for the whole life of the tunnel. */
    private fun startNetMonitor(session: HealthSession) {
        netMonitor?.stop()
        netMonitor = NetworkMtuMonitor(this) { onNetworkChanged(session) }.also { it.start() }
    }

    /**
     * Default network changed (Wi-Fi <-> cellular or a new link MTU).
     *
     * Fast path first (): ask the live native core to reopen its
     * pooled physical sockets in place — the TUN, the stack and the
     * VpnService itself survive, TLS/VLESS resumption caches included.
     * Only when the rebind fails, or the automatic MTU moved by more
     * than [TunnelMtu.RESTART_THRESHOLD] (an MTU change needs a new
     * TUN), fall back to the full restart. Runs on the service scope:
     * the rebind call binds sockets, so it stays off the main thread;
     * the restart branch returns to the main thread it used to run on.
     */
    private fun onNetworkChanged(session: HealthSession) {
        if (tunnel == null) return
        // A callback already queued when the monitor was stopped belongs to
        // the session that registered it; the new session has its own monitor.
        if (!sessions.isCurrent(session.token)) return
        val run = netChange.request() ?: return
        scope.launch {
            try {
                // A burst that arrived during a run is handled once more, not
                // once per callback; the loop keeps the slot until drained.
                do {
                    // A restart replaced this session: the new one handles its
                    // own transitions, so the old run stops instead of
                    // applying a decision computed from the old MTU.
                    if (!sessions.isCurrent(session.token)) break
                    handleNetworkChanged(session)
                } while (netChange.complete(run))
            } finally {
                // Cancellation or a failure must not leave the slot taken:
                // every later network change would be merged into nothing.
                // Token-scoped: after a clean drain this is a no-op and cannot
                // drop a series that started meanwhile.
                netChange.release(run)
            }
        }
    }

    /** The work of one network-change run; see [onNetworkChanged]. */
    private suspend fun handleNetworkChanged(session: HealthSession) {
        val link = NetworkMtu(this@SvWinVpnService).linkMtu()
        val nextMtu = NetChangePolicy.nextMtu(
            mode = mtuMode,
            currentMtu = activeMtu,
            networkMtu = link,
            overhead = mtuOverhead,
        )
        val started = SystemClock.elapsedRealtime()
        val report = rebindNative(link ?: 0)
        val elapsed = SystemClock.elapsedRealtime() - started
        val action = NetChangePolicy.decide(
            mode = mtuMode,
            currentMtu = activeMtu,
            nextMtu = nextMtu,
            rebindOk = report != null,
        )
        HealthLog.event(
            "netchange",
            error = "action=${action.name} elapsed_ms=$elapsed network=${link ?: 0} " +
                "mtu=$activeMtu->$nextMtu report=${report ?: "failed"}",
            planned = true,
        )
        DiagnosticsRepository.record(
            "netchange",
            "network change: action=$action elapsed=${elapsed}ms networkMtu=$link " +
                "mtu=$activeMtu->$nextMtu rebind=${report != null}",
        )
        if (action == NetChangePolicy.Action.RESTART) {
            withContext(Dispatchers.Main) {
                if (tunnel == null) return@withContext
                // The session may have been replaced while the rebind ran:
                // applying this run's MTU would overwrite the fresh decision
                // of the new session with numbers of the old link.
                if (!sessions.isCurrent(session.token)) return@withContext
                val previous = lastStartIntent ?: return@withContext
                restartTunnel(
                    Intent(previous)
                        .putExtra(EXTRA_MTU, nextMtu)
                        .putExtra(EXTRA_MTU_MODE, mtuMode.name)
                        .putExtra(EXTRA_MTU_OVERHEAD, mtuOverhead)
                        .putExtra(EXTRA_MTU_NETWORK, link ?: 0),
                )
            }
        }
    }

    /** Runs the native rebind on the live handle; `null` on any failure. */
    private fun rebindNative(networkMtu: Int): String? {
        val current = synchronized(lock) { handle }
        if (current == 0L) return null
        return try {
            NativeCore.rebind(current, networkMtu)
        } catch (error: RuntimeException) {
            HealthLog.event(
                "netchange-rebind-failed",
                error = error.message ?: error.javaClass.simpleName,
                planned = true,
            )
            null
        } catch (error: LinkageError) {
            // Shipped .so predates rebind: the caller restarts instead.
            HealthLog.event(
                "netchange-rebind-failed",
                error = error.message ?: error.javaClass.simpleName,
                planned = true,
            )
            null
        }
    }

    /**
     * Ordered servers of the intent; a single-server payload stays supported.
     *
     * An intent with neither a plan nor a config is an empty start, not a
     * request for the minimal direct config: `ConfigJson.default()` is a
     * `freedom` outbound, so connecting with it would show a "connected" VPN
     * that protects nothing. The caller turns the empty list into an error.
     */
    private fun planFrom(intent: Intent): List<HealthServer> {
        val plan = HealthServer.decode(intent.getStringExtra(EXTRA_SERVERS_JSON))
        if (plan.isNotEmpty()) return plan
        val config = intent.getStringExtra(EXTRA_CONFIG_JSON) ?: return emptyList()
        return listOf(HealthServer(tag = FALLBACK_TAG, name = null, config = config))
    }

    /**
     * Runs the health steps after the TUN is established.
     *
     * [HealthStep.CONNECT_FIRST] is a hard first step: the first server is
     * started and CONNECTED is published immediately. The probe and the
     * watchdog run afterwards, and their failure - never the start itself -
     * is what starts the rotation.
     */
    private fun launchHealthLoop(options: ConnectionHealthOptions, session: HealthSession) {
        healthJob?.cancel()
        healthJob = scope.launch {
            val steps = options.startSteps()
            if (!connectFast(session, options)) return@launch
            for (step in steps.drop(1)) {
                when (step) {
                    HealthStep.BACKGROUND_PROBE -> if (!verifyInBackground(session)) return@launch
                    HealthStep.PROBE_WATCHDOG -> {
                        monitor(session)
                        return@launch
                    }

                    HealthStep.TRAFFIC_WATCHDOG -> {
                        trafficWatchdog(session)
                        return@launch
                    }

                    // Handled above: the fast start is not repeated.
                    HealthStep.CONNECT_FIRST -> Unit
                }
            }
        }
    }

    /**
     * Fast start: the native core starts on the first server of the plan and
     * the service reports [VpnStatus.CONNECTED] right away, without waiting for
     * any probe. Only a failure to start the core is an error - there is no
     * tunnel to claim.
     *
     * Runs as one guarded block: either the whole start happens while this
     * session still owns the service, or none of it does.
     */
    private fun connectFast(session: HealthSession, options: ConnectionHealthOptions): Boolean =
        session.ifActive {
            val server = rotation?.plan()?.firstOrNull()
            if (server == null) {
                fail(session, getString(R.string.error_no_server_selected))
                return@ifActive false
            }
            activeServer = server
            if (!startNative(server)) {
                bandit?.record(server.tag, false, null, null)
                fail(session, getString(R.string.error_servers_unreachable))
                return@ifActive false
            }
            ipv6Probes?.request(server)
            publishConnectedFast(server, options.checkConnection)
            true
        } ?: false

    private fun publishConnectedFast(server: HealthServer, checkConnection: Boolean) {
        // A live start clears any cooldown; it adds no outcome (a neutral
        // "it works" would dilute the speed signal of a good arm).
        bandit?.record(server.tag, true, null, null)
        VpnState.status.value = attemptStatus(fastStart = true)
        VpnState.error.value = null
        VpnState.health.update {
            it.copy(
                serverTag = server.tag,
                serverName = server.name,
                attempt = 1,
                maxAttempts = 1,
                checking = false,
                // Not proven yet: the background probe may still fail.
                lastOk = null,
                lastLatencyMs = null,
                lastDetail = if (checkConnection) {
                    null
                } else {
                    getString(R.string.health_probe_disabled)
                },
                updatedAt = System.currentTimeMillis(),
            )
        }
        HealthLog.event(
            "connected",
            server = server.tag,
            attempt = 1,
            error = if (checkConnection) null else "probe disabled",
        )
        updateNotification(getString(R.string.notification_connected_server, server.displayName))
    }

    /**
     * One background probe of the live tunnel; the reported status is already
     * CONNECTED, so this never delays the user. A failed probe starts the
     * bounded rotation: the next servers of the plan are tried, at most
     * [ServerRotation.attemptsPerCycle] per cycle, and the tunnel is
     * re-established on the first one that answers.
     *
     * @return false when the service is stopping or the rotation is exhausted.
     */
    private suspend fun verifyInBackground(session: HealthSession): Boolean {
        // The status is already CONNECTED: this wait is invisible to the user.
        awaitVpnDefault()
        if (!sessions.isCurrent(session.token)) return false
        val server = activeServer ?: return false
        val currentProbe = probe ?: return true
        val before = counters()
        val result = currentProbe.probe(server)
        // The probe blocks in socket I/O and ignores cancellation: a stop
        // that happened meanwhile must not let this coroutine publish its
        // result (or start a rotation) on a tunnel that is already gone.
        currentCoroutineContext().ensureActive()
        if (healthDecision(result.ok) == HealthDecision.STAY) {
            publishProbeResult(session, server, result)
            return sessions.isCurrent(session.token)
        }
        HealthLog.event("probe-failed", server = server.tag, error = result.detail, planned = true)
        val applied = session.ifActive {
            recordFailure(server, attempt = 1, result.detail + counterDelta(before, counters()))
            rotation?.onConnectionLost(server)
            true
        } ?: return false
        return applied && rotate(session)
    }

    /** Runs one bounded failover cycle; false when every attempt failed. */
    private suspend fun rotate(session: HealthSession): Boolean {
        val outcome = runCycle(session) ?: return false
        return when (outcome) {
            is HealthOutcome.Connected -> {
                publishConnected(session, outcome)
                true
            }

            is HealthOutcome.Exhausted -> {
                failAll(session, outcome.attempts)
                false
            }
        }
    }

    /** Health card update of a successful background probe. */
    private fun publishProbeResult(
        session: HealthSession,
        server: HealthServer,
        result: ProbeResult,
    ) = session.ifActive {
        bandit?.record(server.tag, true, null, result.latencyMs.toDouble())
        if (!result.endToEnd) {
            HealthLog.event(
                "tunnel-unverified",
                server = server.tag,
                error = "outbound answered, through-tunnel probe did not",
            )
        }
        VpnState.health.update {
            it.copy(
                lastOk = true,
                lastLatencyMs = result.latencyMs,
                lastDetail = if (result.endToEnd) null else "локальный путь не подтверждён",
                checks = it.checks + 1,
                updatedAt = System.currentTimeMillis(),
            )
        }
        HealthLog.event("probe-ok", server = server.tag, error = result.detail)
    }

    /**
     * Watchdog without the probe: compares stack counters every interval and
     * re-establishes the native tunnel on the same server when a connection is
     * active but no byte moved (see [trafficWatchdogAction]). If the server
     * cannot be restarted, the bounded rotation takes over. Idle tunnels are
     * left alone.
     */
    private suspend fun trafficWatchdog(session: HealthSession) {
        var previous = counters()
        while (currentCoroutineContext().isActive) {
            if (awaitWatchdogInterval()) {
                // The device slept: the counters of the parked window say
                // nothing about a stall now, so start a fresh baseline.
                previous = counters()
                continue
            }
            // A stop that landed right after the last tick must not reconnect
            // the native tunnel (or exhaust the rotation into ERROR).
            currentCoroutineContext().ensureActive()
            if (!sessions.isCurrent(session.token)) return
            val current = counters()
            if (trafficWatchdogAction(previous, current) == WatchdogAction.RECONNECT) {
                val server = activeServer ?: return
                HealthLog.event("watchdog-traffic-stall", server = server.tag)
                val restarted = session.ifActive { startNative(server) } ?: return
                if (restarted) {
                    session.ifActive { publishConnectedFast(server, checkConnection = false) }
                } else {
                    // The stalled server cannot even be restarted: rotate.
                    session.ifActive { rotation?.onConnectionLost(server) }
                    val next = startNextOfCycle(session)
                    if (next == null) {
                        failAll(session, rotation?.attemptsPerCycle ?: 1)
                        return
                    }
                    session.ifActive { publishConnectedFast(next, checkConnection = false) }
                }
                previous = counters()
            } else {
                previous = current
            }
        }
    }

    /**
     * Fallback rotation without a probe: try the next servers of the cycle and
     * take the first one whose core starts. Used when a stalled server cannot
     * be restarted; `null` means every attempt failed or the session ended.
     */
    private fun startNextOfCycle(session: HealthSession): HealthServer? =
        session.ifActive {
            val cycle = rotation?.let(::HealthCycle) ?: return@ifActive null
            var started: HealthServer? = null
            for ((index, server) in cycle.attempts.withIndex()) {
                activeServer = server
                if (startNative(server)) {
                    ipv6Probes?.request(server)
                    started = server
                    break
                }
                recordFailure(server, index + 1, "native start failed")
            }
            started
        }

    /**
     * Wait-probe loop of a connected tunnel: on every watchdog period the
     * tunnel is probed; a failure starts the rotation and the next server is
     * watched the same way.
     */
    private suspend fun monitor(session: HealthSession) {
        while (currentCoroutineContext().isActive) {
            if (!watchdog(session)) return
            val failed = activeServer ?: return
            session.ifActive { rotation?.onConnectionLost(failed) }
            if (!rotate(session)) return
        }
    }

    /** Tries the next servers of the rotation until one passes the probe. */
    private suspend fun runCycle(session: HealthSession): HealthOutcome? {
        val currentRotation = rotation ?: return HealthOutcome.Exhausted(0)
        val cycle = HealthCycle(currentRotation)
        val currentProbe = probe ?: return cycle.onExhausted()
        for ((index, server) in cycle.attempts.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (!sessions.isCurrent(session.token)) return null
            val started = session.ifActive {
                activeServer = server
                publishAttempt(server, index + 1, cycle.attempts.size)
                HealthLog.event("attempt", server = server.tag, attempt = index + 1, planned = true)
                if (!startNative(server)) {
                    recordFailure(server, index + 1, "native start failed")
                    false
                } else {
                    // In parallel with the health check: never awaited here.
                    ipv6Probes?.request(server)
                    VpnState.status.value = attemptStatus(fastStart = false)
                    updateNotification(getString(R.string.notification_checking, server.displayName))
                    true
                }
            } ?: return null
            if (!started) continue
            val before = counters()
            val result = currentProbe.probe(server)
            // Without this a probe that finishes after a stop would still
            // publish CONNECTED over the DISCONNECTED the stop just set.
            currentCoroutineContext().ensureActive()
            if (!sessions.isCurrent(session.token)) return null
            if (result.ok) {
                return cycle.onSuccess(index, result.latencyMs, result.endToEnd)
            }
            session.ifActive {
                recordFailure(server, index + 1, result.detail + counterDelta(before, counters()))
            }
        }
        // A cancelled cycle (service restart) must not tear down the tunnel
        // that replaced it.
        currentCoroutineContext().ensureActive()
        if (!sessions.isCurrent(session.token)) return null
        return cycle.onExhausted()
    }

    /** Stack counters of one instant, used to explain a failed probe. */
    private fun counters(): TunnelCounters? = synchronized(lock) {
        val current = handle
        if (current == 0L) return null
        try {
            parseTunnelCounters(NativeCore.stats(current))
        } catch (error: RuntimeException) {
            null
        } catch (error: LinkageError) {
            null
        }
    }

    /**
     * ` rx=… tx=… conns=…` between two counter reads: tells "the tunnel never
     * saw the packets" (0/0) apart from "the relay accepted but nothing came
     * back" (rx>0, tx=0) in the field report.
     */
    private fun counterDelta(before: TunnelCounters?, after: TunnelCounters?): String {
        if (before == null || after == null) return ""
        return " rx=${after.rx - before.rx} tx=${after.tx - before.tx} conns=${after.active}"
    }

    /**
     * Watches a connected tunnel. Returns `true` when the connection must be
     * re-established (probe failed), `false` when the service is stopping.
     *
     * Every [watchdogIntervalMs] the tunnel is probed end to end: a
     * successful probe *is* successful traffic, so a link that stays silent
     * for that long but still answers is left alone, while one that stopped
     * carrying anything is rotated. Byte counters are not used as the signal -
     * the stack itself emits packets (SYN-ACKs, DNS replies) even when the
     * outbound is dead, which would mask exactly the failure this watchdog
     * exists for.
     *
     * Screen-off and Doze pause the timer: the radio is asleep, silence is
     * not a failure.
     */
    private suspend fun watchdog(session: HealthSession): Boolean {
        while (currentCoroutineContext().isActive) {
            awaitWatchdogInterval()
            if (!sessions.isCurrent(session.token)) return false
            val currentProbe = probe ?: return false
            val server = activeServer ?: return false
            HealthLog.event("watchdog-probe", server = server.tag)
            val result = currentProbe.probe(server)
            // The blocking probe is not cancellable: do not report or rotate
            // when the service was stopped while it ran.
            currentCoroutineContext().ensureActive()
            val failed = session.ifActive {
                if (result.ok) {
                    bandit?.record(server.tag, true, null, result.latencyMs.toDouble())
                    if (!result.endToEnd) {
                        HealthLog.event(
                            "tunnel-unverified",
                            server = server.tag,
                            error = "outbound answered, through-tunnel probe did not",
                        )
                    }
                    VpnState.health.update {
                        it.copy(
                            lastOk = true,
                            lastLatencyMs = result.latencyMs,
                            lastDetail = if (result.endToEnd) null else "локальный путь не подтверждён",
                            checks = it.checks + 1,
                            updatedAt = System.currentTimeMillis(),
                        )
                    }
                    HealthLog.event("watchdog-ok", server = server.tag, error = result.detail)
                    false
                } else {
                    HealthLog.event("watchdog-failed", server = server.tag, error = result.detail)
                    VpnState.health.update {
                        it.copy(
                            lastOk = false,
                            lastDetail = result.detail,
                            failures = it.failures + 1,
                            updatedAt = System.currentTimeMillis(),
                        )
                    }
                    // The rotation publishes CHECKING itself, with a real attempt.
                    true
                }
            } ?: return false
            if (failed) return true
        }
        return false
    }

    /** Starts the native tunnel for [server], replacing the previous instance. */
    private fun startNative(server: HealthServer): Boolean = synchronized(lock) {
        val descriptor = tunnel ?: return false
        stopNativeLocked()
        return try {
            val newHandle = NativeCore.startVpn(descriptor.fd, withGeoData(server.config), this)
            if (newHandle == 0L) {
                HealthLog.event("start-failed", server = server.tag, error = "core returned handle 0")
                false
            } else {
                handle = newHandle
                VpnState.handle.value = newHandle
                HealthLog.event("started", server = server.tag)
                true
            }
        } catch (error: RuntimeException) {
            HealthLog.event(
                "start-failed",
                server = server.tag,
                error = error.message ?: error.javaClass.simpleName,
            )
            false
        } catch (error: LinkageError) {
            HealthLog.event(
                "start-failed",
                server = server.tag,
                error = error.message ?: error.javaClass.simpleName,
            )
            false
        }
    }

    /**
     * Adds the local geo database paths to [config] when the files exist.
     *
     * The core reads `geoip.dat`/`geosite.dat` lazily from these paths and
     * `geoip:`/`geosite:` rules never match without them. Files live in
     * `filesDir/geo` (updatable outside the UI); assets bundled in the APK are
     * copied there once. A missing file is not an error: the other one still
     * loads and the app falls back to the rules that do not need it.
     */
    private fun withGeoData(config: String): String {
        val dir = File(filesDir, GEO_DIR)
        copyGeoAssets(dir)
        val geoip = File(dir, GEOIP_FILE)
        val geosite = File(dir, GEOSITE_FILE)
        if (!geoip.exists() && !geosite.exists()) return config
        return try {
            val root = JSONObject(config)
            val geo = JSONObject()
            if (geoip.exists()) geo.put("geoip", geoip.absolutePath)
            if (geosite.exists()) geo.put("geosite", geosite.absolutePath)
            root.put("geo", geo).toString()
        } catch (error: JSONException) {
            HealthLog.event("geo-config-failed", error = error.message)
            config
        }
    }

    /** Copies bundled geo databases into [dir] once; absent assets are fine. */
    private fun copyGeoAssets(dir: File) {
        for (name in listOf(GEOIP_FILE, GEOSITE_FILE)) {
            val target = File(dir, name)
            if (target.exists()) continue
            try {
                assets.open("$GEO_DIR/$name").use { input ->
                    dir.mkdirs()
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (_: IOException) {
                // Not bundled: an externally provided file can appear later.
            }
        }
    }

    private fun stopNativeLocked() {
        val current = handle
        handle = 0L
        VpnState.handle.value = 0L
        if (current == 0L) return
        try {
            NativeCore.stop(current)
        } catch (error: RuntimeException) {
            HealthLog.event("stop-failed", error = error.message ?: error.javaClass.simpleName)
        } catch (error: LinkageError) {
            HealthLog.event("stop-failed", error = error.message ?: error.javaClass.simpleName)
        }
    }

    private fun publishAttempt(server: HealthServer, attempt: Int, maxAttempts: Int) {
        VpnState.health.update {
            it.copy(
                serverTag = server.tag,
                serverName = server.name,
                attempt = attempt,
                maxAttempts = maxAttempts,
                checking = true,
                updatedAt = System.currentTimeMillis(),
            )
        }
    }

    private fun publishConnected(session: HealthSession, outcome: HealthOutcome.Connected) {
        session.ifActive {
            bandit?.record(
                outcome.server.tag,
                true,
                null,
                outcome.latencyMs.toDouble(),
            )
            VpnState.status.value = VpnStatus.CONNECTED
            VpnState.error.value = null
            if (!outcome.endToEnd) {
                HealthLog.event(
                    "tunnel-unverified",
                    server = outcome.server.tag,
                    error = "outbound answered, through-tunnel probe did not",
                )
            }
            VpnState.health.update {
                it.copy(
                    serverTag = outcome.server.tag,
                    serverName = outcome.server.name,
                    attempt = outcome.attempt,
                    checking = false,
                    lastOk = true,
                    lastLatencyMs = outcome.latencyMs,
                    lastDetail = if (outcome.endToEnd) null else "локальный путь не подтверждён",
                    checks = it.checks + 1,
                    updatedAt = System.currentTimeMillis(),
                )
            }
            HealthLog.event(
                "connected",
                server = outcome.server.tag,
                attempt = outcome.attempt,
                error = null,
            )
            updateNotification(getString(R.string.notification_connected_server, outcome.server.displayName))
        }
    }

    private fun recordFailure(server: HealthServer, attempt: Int, reason: String) {
        // Failed attempt of this server: the posterior drops and the arm cools
        // down (bounded, retried after the TTL - never a ban).
        bandit?.record(server.tag, false, null, null)
        VpnState.health.update {
            it.copy(
                serverTag = server.tag,
                serverName = server.name,
                attempt = attempt,
                checking = false,
                lastOk = false,
                lastLatencyMs = null,
                lastDetail = reason,
                failures = it.failures + 1,
                updatedAt = System.currentTimeMillis(),
            )
        }
        HealthLog.event("check-failed", server = server.tag, attempt = attempt, error = reason, planned = true)
    }

    /** Every server of the cycle failed: publish an error and drop the tunnel. */
    private fun failAll(session: HealthSession, attempts: Int) {
        session.ifActive {
            HealthLog.event("exhausted", attempt = attempts, error = "no server answered")
            VpnState.health.update {
                it.copy(checking = false, lastOk = false, updatedAt = System.currentTimeMillis())
            }
            VpnState.error.value = getString(R.string.error_servers_unreachable)
            VpnState.status.value = VpnStatus.ERROR
            releaseTunnel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            // The startId of this session, not the newest one: a START that
            // arrived meanwhile is handled by its own command.
            stopSelf(session.startId)
            sessions.end(session.token)
        }
    }

    /**
     * Waits until the VPN is this app's default network, at most
     * [VPN_READY_TIMEOUT_MS]. Proceeding after the timeout is deliberate: the
     * probe itself reports the real failure, and a slow system must not turn
     * a working server into a false negative.
     */
    private suspend fun awaitVpnDefault() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val deadline = SystemClock.elapsedRealtime() + VPN_READY_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val capabilities = manager.getNetworkCapabilities(manager.activeNetwork)
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return
            delay(VPN_READY_POLL_MS)
        }
        HealthLog.event("vpn-not-default")
    }

    /**
     * Sleeps one watchdog period while the device is interactive and parks
     * on [interactivity] while it is not: screen-off time is neither counted
     * nor woken up every 5 s.
     *
     * Returns true when the device slept during the wait: the caller must
     * not compare counters across that gap (an idle-but-open connection
     * would look like a stall).
     */
    private suspend fun awaitWatchdogInterval(): Boolean {
        var waited = 0L
        var parked = false
        while (waited < watchdogIntervalMs) {
            if (!interactivity.interactive.value) parked = true
            interactivity.awaitInteractive()
            delay(WATCHDOG_TICK_MS)
            if (interactivity.interactive.value) waited += WATCHDOG_TICK_MS
        }
        return parked
    }

    /**
     * Starts following the screen/Doze broadcasts. A failure keeps the gate
     * at "interactive": the watchdog then behaves like before (5 s polling)
     * instead of never running.
     */
    private fun registerScreenReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        try {
            registerReceiver(screenReceiver, filter)
            val power = getSystemService(PowerManager::class.java)
            interactivity.update(
                power?.isInteractive != false && power?.isDeviceIdleMode != true,
            )
        } catch (error: RuntimeException) {
            HealthLog.event("screen-receiver-failed", error = error.message)
        }
    }

    private fun unregisterScreenReceiver() {
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: IllegalArgumentException) {
            // Never registered (the registration failed): nothing to undo.
        }
    }

    private fun establishTunnel(
        ipv6: Boolean,
        mtu: Int,
        routingMode: RoutingMode,
        selectedApps: Set<String>,
    ): ParcelFileDescriptor? {
        val addressing = TunnelAddressing.forMode(ipv6)
        val builder = Builder()
            .setSession("SvWin")
            .setMtu(mtu)
            .addAddress(addressing.ipv4Address, addressing.ipv4Prefix)
            .addDnsServer(addressing.dns)
        addressing.ipv6Address?.let { builder.addAddress(it, addressing.ipv6Prefix) }
        addressing.routes.forEach { builder.addRoute(it.address, it.prefix) }
        applySplitTunnel(builder, routingMode, selectedApps)
        return builder.establish()
    }

    /**
     * Adds the per-app filter to [builder] according to [mode].
     *
     * The plan is computed from the packages the system actually knows: a
     * selected app that was uninstalled would make the builder throw, and one
     * bad package must not take the whole tunnel down. Mixing allowed and
     * disallowed apps is an error in the builder, so only one list is used.
     */
    private fun applySplitTunnel(
        builder: Builder,
        mode: RoutingMode,
        selected: Set<String>,
    ) {
        val plan = splitTunnelPlan(
            mode = mode,
            selected = selected,
            installed = installedPackages(selected),
            selfPackage = packageName,
        )
        plan.allowed.forEach { app -> addApp(builder, app, allowed = true) }
        plan.disallowed.forEach { app -> addApp(builder, app, allowed = false) }
        if (!plan.isEmpty) {
            HealthLog.event(
                "split-tunnel",
                error = "mode=${mode.name} allowed=${plan.allowed.size} " +
                    "disallowed=${plan.disallowed.size}",
            )
        }
    }

    private fun addApp(builder: Builder, appPackage: String, allowed: Boolean) {
        try {
            if (allowed) builder.addAllowedApplication(appPackage) else
                builder.addDisallowedApplication(appPackage)
        } catch (error: PackageManager.NameNotFoundException) {
            HealthLog.event("split-app-missing", error = appPackage)
        } catch (error: IllegalArgumentException) {
            // The VPN app itself, or a package the system refuses.
            HealthLog.event("split-app-invalid", error = appPackage)
        }
    }

    /** Subset of [packages] that the package manager can resolve. */
    private fun installedPackages(packages: Set<String>): Set<String> =
        packages.filterTo(mutableSetOf()) { packageName ->
            try {
                packageManager.getApplicationInfo(packageName, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }

    private fun fail(session: HealthSession, message: String) {
        session.ifActive {
            Log.e(TAG, "не удалось запустить туннель: $message")
            DiagnosticsRepository.record("vpn", "connect failed: $message", level = LogLevel.ERROR)
            HealthLog.event("start-error", error = message)
            healthJob?.cancel()
            healthJob = null
            releaseTunnel()
            VpnState.error.value = message
            VpnState.status.value = VpnStatus.ERROR
            VpnState.health.update { it.copy(checking = false) }
            stopForeground(STOP_FOREGROUND_REMOVE)
            // The startId of this session, not the newest one: a START that
            // arrived meanwhile is handled by its own command.
            stopSelf(session.startId)
            sessions.end(session.token)
        }
    }

    /**
     * Rebuilds the tunnel from the last start intent: the native instance and
     * with it the DNS resolver cache are recreated. Used by the "clear DNS
     * cache" diagnostics action, which has no finer core hook.
     *
     * The restart intent may carry new per-app routing extras: the settings
     * screen sends them when the split-tunnel selection changes, so the TUN is
     * rebuilt with the new allowed/disallowed list instead of the stale one.
     */
    private fun restartTunnel(intent: Intent?) {
        // Ends the old session before anything is torn down: an action of its
        // loop that still runs (a probe tail) completes first, and none can
        // run after this point against the rebuilt tunnel.
        sessions.invalidate()
        val previous = lastStartIntent
        if (previous == null || tunnel == null) {
            stopSelf(lastStartId)
            return
        }
        val rebuilt = Intent(previous)
        intent?.getStringExtra(EXTRA_ROUTING_MODE)?.let { rebuilt.putExtra(EXTRA_ROUTING_MODE, it) }
        intent?.getStringArrayListExtra(EXTRA_SELECTED_APPS)?.let {
            rebuilt.putStringArrayListExtra(EXTRA_SELECTED_APPS, it)
        }
        // Automatic MTU passes the recomputed value through the same restart.
        if (intent?.hasExtra(EXTRA_MTU) == true) {
            rebuilt.putExtra(EXTRA_MTU, intent.getIntExtra(EXTRA_MTU, AppSettings.DEFAULT_MTU))
            intent.getStringExtra(EXTRA_MTU_MODE)?.let { rebuilt.putExtra(EXTRA_MTU_MODE, it) }
            rebuilt.putExtra(EXTRA_MTU_OVERHEAD, intent.getIntExtra(EXTRA_MTU_OVERHEAD, 0))
            rebuilt.putExtra(EXTRA_MTU_NETWORK, intent.getIntExtra(EXTRA_MTU_NETWORK, 0))
        }
        lastStartIntent = rebuilt
        DiagnosticsRepository.record("vpn", "tunnel restart requested")
        HealthLog.event("restart", planned = true)
        healthJob?.cancel()
        healthJob = null
        releaseTunnel()
        startTunnel(rebuilt)
    }

    private fun stopTunnel(finalStatus: VpnStatus) {
        // Ends the session first: a probe tail still running in its loop must
        // not publish ERROR/CONNECTED over the DISCONNECTED published below.
        sessions.invalidate()
        DiagnosticsRepository.record("vpn", "disconnect requested")
        HealthLog.event("disconnect", planned = true)
        healthJob?.cancel()
        healthJob = null
        releaseTunnel()
        VpnState.error.value = null
        VpnState.status.value = finalStatus
        VpnState.health.update { it.copy(checking = false) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    /** Stops the native instance and closes the TUN fd exactly once. */
    private fun releaseTunnel() {
        // The probe of this session may still be running in the native call:
        // close it so its result stops at the endpoint cache instead of being
        // counted into the next session.
        ipv6Probes?.close()
        ipv6Probes = null
        netMonitor?.stop()
        netMonitor = null
        synchronized(lock) {
            val descriptor = tunnel
            tunnel = null
            stopNativeLocked()
            if (descriptor != null) {
                try {
                    descriptor.close()
                } catch (error: IOException) {
                    Log.w(TAG, "closing TUN fd failed", error)
                }
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_vpn),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { setShowBadge(false) }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopTunnel = PendingIntent.getService(
            this,
            1,
            Intent(this, SvWinVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_svwin)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(R.drawable.ic_vpn, getString(R.string.notification_disconnect), stopTunnel)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        const val ACTION_START = "su.svwin.vpn.action.START"
        const val ACTION_STOP = "su.svwin.vpn.action.STOP"

        /** Rebuilds the running tunnel (and its DNS cache) from the last start. */
        const val ACTION_RESTART = "su.svwin.vpn.action.RESTART"
        const val EXTRA_CONFIG_JSON = "su.svwin.vpn.extra.CONFIG_JSON"
        const val EXTRA_IPV6 = "su.svwin.vpn.extra.IPV6"

        /** IPv6 mode name ([Ipv6Mode]); `AUTO` when absent. */
        const val EXTRA_IPV6_MODE = "su.svwin.vpn.extra.IPV6_MODE"

        /** Probe the tunnel before reporting connected; default `true`. */
        const val EXTRA_HEALTH_CHECK = "su.svwin.vpn.extra.HEALTH_CHECK"

        /** Watch a connected tunnel and re-establish it; default `true`. */
        const val EXTRA_WATCHDOG = "su.svwin.vpn.extra.WATCHDOG"

        /** TUN MTU; default 1500. */
        const val EXTRA_MTU = "su.svwin.vpn.extra.MTU"

        /** How [EXTRA_MTU] was chosen ([MtuMode]); `MANUAL` when absent. */
        const val EXTRA_MTU_MODE = "su.svwin.vpn.extra.MTU_MODE"

        /** Encapsulation overhead of the outbound used to derive [EXTRA_MTU]. */
        const val EXTRA_MTU_OVERHEAD = "su.svwin.vpn.extra.MTU_OVERHEAD"

        /** Link MTU the automatic value was derived from; `0` when unknown. */
        const val EXTRA_MTU_NETWORK = "su.svwin.vpn.extra.MTU_NETWORK"

        /** Probe connect/read timeout in seconds; default 5. */
        const val EXTRA_CHECK_TIMEOUT_SECONDS = "su.svwin.vpn.extra.CHECK_TIMEOUT_SECONDS"

        /** Servers tried per failover cycle; default 3. */
        const val EXTRA_MAX_ATTEMPTS = "su.svwin.vpn.extra.MAX_ATTEMPTS"

        /** Watchdog probe period in seconds; default 30. */
        const val EXTRA_KEEPALIVE_SECONDS = "su.svwin.vpn.extra.KEEPALIVE_SECONDS"

        /** Per-app routing mode name ([RoutingMode]); default `ALL`. */
        const val EXTRA_ROUTING_MODE = "su.svwin.vpn.extra.ROUTING_MODE"

        /** Selected package names for the per-app filter; default empty. */
        const val EXTRA_SELECTED_APPS = "su.svwin.vpn.extra.SELECTED_APPS"

        /** JSON array of `{tag, name, config}`: selected server first. */
        const val EXTRA_SERVERS_JSON = "su.svwin.vpn.extra.SERVERS_JSON"

        private const val TAG = "SvWinVpnService"
        private const val CHANNEL_ID = "svwin_vpn"
        private const val NOTIFICATION_ID = 1
        /** Where `geoip.dat`/`geosite.dat` are looked up (files dir and assets). */
        private const val GEO_DIR = "geo"
        private const val GEOIP_FILE = "geoip.dat"
        private const val GEOSITE_FILE = "geosite.dat"
        /** Tag used when the intent carries only [EXTRA_CONFIG_JSON]. */
        private const val FALLBACK_TAG = "selected"

        /** How often the watchdog looks at traffic and the screen state. */
        private const val WATCHDOG_TICK_MS = 5_000L
        /** How long a fresh TUN may take to become the app's default network. */
        private const val VPN_READY_TIMEOUT_MS = 3_000L
        private const val VPN_READY_POLL_MS = 100L
    }
}
