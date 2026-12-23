package su.svwin.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import su.svwin.data.AppSettings
import su.svwin.data.ServerWhitelist
import su.svwin.data.SubscriptionOutbound
import su.svwin.data.SubscriptionState
import su.svwin.data.whitelistPools
import su.svwin.ui.connect.autoProbeBudgetMs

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
    /**
     * True when the network is not validated (captive portal or a mobile link
     * that only reaches some destinations): only the provider's whitelist
     * servers are tried, and the UI should say so.
     */
    val restricted: Boolean = false,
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
    /**
     * True when the chosen server answered the full outbound handshake and
     * an HTTP request through the tunnel - not just a TCP handshake. A
     * TCP-only answer is not usable as a VPN server, so the whitelist pool is
     * tried when the normal pool only has those.
     */
    val realAnswer: Boolean = true,
    /**
     * Subscription that owns [tag], when the probed list came from several.
     * Tags are unique only within one subscription, so the caller matches on
     * both this id and the tag.
     */
    val subscriptionId: String? = null,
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

    /** Forgets cached speeds and learned posteriors (subscription replaced). */
    fun reset() {}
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
     * Hard cap of one probe run. Every pool run is bounded on its own (see
     * [normalBudgetMs]/[whitelistBudgetMs]); this guard catches a picker that
     * ignores its budget or a native call stuck past its timeout. A run cut
     * here falls back to the stored server.
     *
     * Two pool runs (normal, then whitelist) share it: the normal pool gets at
     * most [AUTO_NORMAL_BUDGET_MAX_MS], the whitelist the rest minus a margin,
     * so both fit even in the worst case. The ordinary single-pool run stays
     * under 60 s (`autoProbeBudgetMs`).
     */
    const val TIMEOUT_MS = 120_000L

    /** Most of [TIMEOUT_MS] one normal-pool run may take. */
    const val AUTO_NORMAL_BUDGET_MAX_MS = 45_000L

    /** Least the whitelist pool gets, even when the normal run overran. */
    const val AUTO_WHITELIST_MIN_BUDGET_MS = 15_000L

    /** Room left for cancellation, progress and the service start after both pools. */
    const val AUTO_BUDGET_MARGIN_MS = 5_000L

    /** Budget of the normal pool: its own estimate, capped. */
    fun normalBudgetMs(serverCount: Int, considerSpeed: Boolean): Long =
        minOf(autoProbeBudgetMs(serverCount, considerSpeed), AUTO_NORMAL_BUDGET_MAX_MS)

    /**
     * Budget of the whitelist pool after a normal run that reserved
     * [normalBudgetMs]. The worst case is reserved (not the time actually
     * spent), so the two runs always fit [TIMEOUT_MS] deterministically.
     */
    fun whitelistBudgetMs(normalBudgetMs: Long): Long =
        (TIMEOUT_MS - normalBudgetMs - AUTO_BUDGET_MARGIN_MS)
            .coerceAtLeast(AUTO_WHITELIST_MIN_BUDGET_MS)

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
     * limits on those servers. On a cellular network with
     * [AppSettings.whitelistOnMobile] that order is dropped and both pools run
     * as one: mobile operators usually block everything but the whitelist, so
     * waiting for the normal sweep to fail wastes the budget. An explicitly
     * selected whitelist server is honoured and its pool is probed instead,
     * so a manual choice is never blocked.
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
        /**
         * The network exists but is not validated (captive portal, mobile
         * link with a whitelist): probe only the provider's whitelist pool
         * instead of burning the whole list's timeouts.
         */
        networkRestricted: Boolean = false,
        /** The active link is cellular ([isCellularNetwork]). */
        mobileNetwork: Boolean = false,
        onProgress: (AutoProgress) -> Unit = {},
    ): AutoChoice? {
        if (!settings.autoModeFull) return null
        val servers = subscription.selectableOutbounds
        if (servers.size <= 1) return null
        if (!networkAvailable) return null
        val picker = picker ?: return null
        val pools = settings.whitelistPools(servers)
        val selectedTag = subscription.selectedTag
        val considerSpeed = settings.autoModeConsiderSpeed
        return try {
            withTimeoutOrNull(TIMEOUT_MS) {
                when {
                    networkRestricted -> if (mobileNetwork && settings.whitelistOnMobile) {
                        // The user asked mobile networks to try every server:
                        // on a restricted link the whitelist is included, and
                        // only a real answer is allowed to replace the choice.
                        pickWithBudget(
                            picker = picker,
                            servers = pools.combined(),
                            selectedTag = selectedTag,
                            considerSpeed = considerSpeed,
                            networkKey = networkKey,
                            budgetMs = autoProbeBudgetMs(pools.combined().size, considerSpeed),
                            onProgress = onProgress,
                        )?.takeIf { !it.usedFallback && it.realAnswer }
                    } else {
                        pickRestricted(
                            picker = picker,
                            whitelist = pools.whitelist,
                            selectedTag = selectedTag,
                            networkKey = networkKey,
                            onProgress = onProgress,
                        )
                    }

                    // Mobile with the toggle on: the whitelist is not a last
                    // resort - every server competes in one run.
                    mobileNetwork && settings.whitelistOnMobile -> pickWithBudget(
                        picker = picker,
                        servers = pools.combined(),
                        selectedTag = selectedTag,
                        considerSpeed = considerSpeed,
                        networkKey = networkKey,
                        budgetMs = autoProbeBudgetMs(pools.combined().size, considerSpeed),
                        onProgress = onProgress,
                    )

                    else -> chooseFromPools(
                        picker = picker,
                        pools = pools,
                        selectedTag = selectedTag,
                        considerSpeed = considerSpeed,
                        networkKey = networkKey,
                        onProgress = onProgress,
                    )
                }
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
     * One pool run bounded by [budgetMs]. Runs inside the [TIMEOUT_MS] guard
     * of [choose], so a pool that hangs cannot eat the other pool's time.
     */
    private suspend fun pickWithBudget(
        picker: AutoServerPicker,
        servers: List<SubscriptionOutbound>,
        selectedTag: String?,
        considerSpeed: Boolean,
        networkKey: String,
        budgetMs: Long,
        onProgress: (AutoProgress) -> Unit,
    ): AutoChoice? {
        if (servers.isEmpty()) return null
        return withTimeoutOrNull(budgetMs) {
            picker.pick(
                servers = servers,
                selectedTag = selectedTag,
                considerSpeed = considerSpeed,
                networkKey = networkKey,
                onProgress = onProgress,
            )
        }
    }

    /**
     * Restricted network (captive portal, operator whitelist): only the
     * provider's whitelist servers are reachable. A TCP-only or fallback answer
     * is not usable there, so it is reported as "nothing" and the stored
     * server is kept instead of being replaced by a dead one.
     */
    private suspend fun pickRestricted(
        picker: AutoServerPicker,
        whitelist: List<SubscriptionOutbound>,
        selectedTag: String?,
        networkKey: String,
        onProgress: (AutoProgress) -> Unit,
    ): AutoChoice? {
        if (whitelist.isEmpty()) return null
        val choice = pickWithBudget(
            picker = picker,
            servers = whitelist,
            selectedTag = selectedTag,
            // Limited servers: no speed downloads.
            considerSpeed = false,
            networkKey = networkKey,
            budgetMs = autoProbeBudgetMs(whitelist.size, considerSpeed = false),
            onProgress = onProgress,
        )
        return choice?.takeIf { !it.usedFallback && it.realAnswer }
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
        if (pools.whitelist.any { it.tag == selectedTag }) {
            return pickWithBudget(
                picker, pools.whitelist, selectedTag, considerSpeed, networkKey,
                autoProbeBudgetMs(pools.whitelist.size, considerSpeed), onProgress,
            )
        }
        if (pools.normal.isEmpty()) {
            return pickWithBudget(
                picker, pools.whitelist, selectedTag, considerSpeed, networkKey,
                autoProbeBudgetMs(pools.whitelist.size, considerSpeed), onProgress,
            )
        }
        val normalBudget = normalBudgetMs(pools.normal.size, considerSpeed)
        val normal = pickWithBudget(
            picker, pools.normal, selectedTag, considerSpeed, networkKey,
            normalBudget, onProgress,
        )
        // A TCP-only answer is not a working VPN server: the whitelist pool
        // is exactly for networks where the normal ones cannot pass traffic,
        // so it must be tried then too, not only on a total probe failure.
        if (normal != null && normal.realAnswer && !normal.usedFallback) return normal
        if (pools.whitelist.isEmpty()) return normal
        val lastResort = pickWithBudget(
            picker, pools.whitelist, selectedTag, considerSpeed, networkKey,
            whitelistBudgetMs(normalBudget), onProgress,
        )
        // Best first: real before TCP-only, measured before fallback.
        return listOfNotNull(normal, lastResort)
            .filter { !it.usedFallback }
            .maxByOrNull { if (it.realAnswer) 1 else 0 }
            // Nothing measured anywhere: keep the pre-whitelist fallback
            // instead of spending a limited server on an unverified guess.
            ?: normal
            ?: lastResort
    }
}
