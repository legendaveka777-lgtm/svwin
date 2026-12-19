package su.svwin.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import su.svwin.data.AppSettings
import su.svwin.data.ServerWhitelist
import su.svwin.data.SubscriptionOutbound
import su.svwin.data.SubscriptionState
import su.svwin.data.whitelistPools

/** Which measurement phase an [AutoProgress] belongs to. */
enum class AutoPhase {
    /** Pinging every server. */
    PING,

    /** Measuring the download speed of the top ping candidates. */
    SPEED,
}

/** Progress of a full-auto probe run: [done] of [total] servers measured. */
data class AutoProgress(
    val done: Int,
    val total: Int,
    val phase: AutoPhase = AutoPhase.PING,
) {
    /** Fraction measured, for a progress bar; 0 when there is nothing to count. */
    val fraction: Float get() = if (total <= 0) 0f else done.toFloat() / total.toFloat()
}

/** Outcome of one full-auto run: the server to start with and how it was chosen. */
data class AutoChoice(
    /** Tag of the server to connect to. */
    val tag: String,
    /**
     * True when no probe answered and [tag] is the stored selection (or the
     * first server) instead of a measured fastest one.
     */
    val usedFallback: Boolean,
)

/**
 * Port of the full-auto server selection.
 *
 * The probe pipeline (ping, speed cache, Thompson bandit) lives in the UI
 * layer next to the native probes; this interface lets the VPN layer - the
 * service, the Quick Settings tile and the widget - run exactly the same
 * scenario as the Connect screen without depending on that layer.
 */
fun interface AutoServerPicker {
    /**
     * Probes [servers] and returns the chosen one, or `null` when nothing
     * could be chosen. [onProgress] reports the measurement progress.
     */
    suspend fun pick(
        servers: List<SubscriptionOutbound>,
        selectedTag: String?,
        considerSpeed: Boolean,
        networkKey: String,
        onProgress: (AutoProgress) -> Unit,
    ): AutoChoice?
}

/**
 * Entry point shared by every connect path: the Connect screen, the Quick
 * Settings tile and the widget all end up in [VpnSession.connect], which runs
 * the selection through [installed].
 *
 * The picker is installed once per process by the application (the UI layer
 * owns the native probe implementation). A missing picker, a disabled setting,
 * a single server or no network all mean "no override": the caller starts the
 * stored selection immediately, which is the pre-auto-mode behaviour.
 */
object AutoSelector {

    /**
     * Hard cap of one probe run. The picker cuts itself at its own soft budget
     * (at most 60 s, see `autoProbeBudgetMs` in the UI layer) so it can return
     * the best measured server; this guard only catches a picker that ignores
     * its budget or a native call stuck past its timeout. A run cut here falls
     * back to the stored server. 90 s = 60 s budget + the worst overrun of the
     * blocking native calls (a cancelled probe can only stop between calls).
     *
     * A whitelist-last-resort attempt calls the picker twice (normal pool,
     * then whitelist). The second phase starts only after every normal probe
     * failed, and a failed phase measures no speed, so both fit the cap.
     */
    const val TIMEOUT_MS = 90_000L

    @Volatile
    private var picker: AutoServerPicker? = null

    /** Installs (or clears with `null`) the process-wide picker. */
    fun install(value: AutoServerPicker?) {
        picker = value
    }

    /** The installed picker, for callers that need to know whether auto can run. */
    val installed: AutoServerPicker? get() = picker

    /**
     * Chooses a server for one connect attempt, or `null` when the stored
     * selection should be used as is.
     *
     * Whitelist servers (see [ServerWhitelist]) are the last resort: the
     * normal servers run the full pipeline first, and the whitelist pool is
     * probed only when no normal server answered - the provider puts hard
     * limits on those servers. This holds on every network, cellular
     * included. An explicitly selected whitelist server is honoured and its
     * pool is probed instead, so a manual choice is never blocked.
     *
     * The run is skipped without probing when full auto is off, there is at
     * most one server, the device has no internet network, or no picker was
     * installed: probing without a network would only burn the probe
     * timeouts before the same fallback.
     */
    suspend fun choose(
        settings: AppSettings,
        subscription: SubscriptionState,
        networkAvailable: Boolean,
        networkKey: String,
        onProgress: (AutoProgress) -> Unit = {},
    ): AutoChoice? {
        if (!settings.autoModeFull) return null
        val servers = subscription.selectableOutbounds
        if (servers.size <= 1) return null
        if (!networkAvailable) return null
        val picker = picker ?: return null
        val pools = settings.whitelistPools(servers)
        return try {
            withTimeoutOrNull(TIMEOUT_MS) {
                chooseFromPools(
                    picker = picker,
                    pools = pools,
                    selectedTag = subscription.selectedTag,
                    considerSpeed = settings.autoModeConsiderSpeed,
                    networkKey = networkKey,
                    onProgress = onProgress,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: RuntimeException) {
            // A broken probe is an optimization failure, never a connect
            // failure: fall back to the stored server.
            null
        } catch (error: LinkageError) {
            // Native probe missing from this build: same fallback.
            null
        }
    }

    /**
     * Two-pool selection: normal servers first, whitelist only when they did
     * not answer. Runs inside the [TIMEOUT_MS] guard of [choose].
     *
     * The whitelist pool is also used alone when the subscription has no
     * normal servers at all, and when the stored selection is itself a
     * whitelist server (the user asked for it explicitly).
     */
    private suspend fun chooseFromPools(
        picker: AutoServerPicker,
        pools: ServerWhitelist.Pools,
        selectedTag: String?,
        considerSpeed: Boolean,
        networkKey: String,
        onProgress: (AutoProgress) -> Unit,
    ): AutoChoice? {
        suspend fun pick(servers: List<SubscriptionOutbound>): AutoChoice? =
            picker.pick(
                servers = servers,
                selectedTag = selectedTag,
                considerSpeed = considerSpeed,
                networkKey = networkKey,
                onProgress = onProgress,
            )

        if (pools.whitelist.any { it.tag == selectedTag }) return pick(pools.whitelist)
        if (pools.normal.isEmpty()) return pick(pools.whitelist)
        val normal = pick(pools.normal)
        if (normal != null && !normal.usedFallback) return normal
        if (pools.whitelist.isEmpty()) return normal
        val lastResort = pick(pools.whitelist)
        return when {
            lastResort == null -> normal
            !lastResort.usedFallback -> lastResort
            // Nothing answered anywhere: keep the pre-whitelist fallback
            // instead of spending a limited server on an unverified guess.
            else -> normal ?: lastResort
        }
    }
}
