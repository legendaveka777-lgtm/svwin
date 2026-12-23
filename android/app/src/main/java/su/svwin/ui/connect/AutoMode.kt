package su.svwin.ui.connect

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import su.svwin.data.OutboundEndpoint
import su.svwin.data.SubscriptionOutbound
import su.svwin.ui.servers.NativePingProbe
import su.svwin.ui.servers.NativeSpeedProbe
import su.svwin.ui.servers.PingFailure
import su.svwin.ui.servers.PingPool
import su.svwin.ui.servers.PingProbe
import su.svwin.ui.servers.PingState
import su.svwin.ui.servers.PingTarget
import su.svwin.ui.servers.SPEED_BYTES_DEFAULT
import su.svwin.ui.servers.SPEED_MAX_PARALLEL
import su.svwin.ui.servers.SPEED_TIMEOUT_MS
import su.svwin.ui.servers.SampledSpeedProbe
import su.svwin.ui.servers.ServerRating
import su.svwin.ui.servers.ServerSpeedStore
import su.svwin.ui.servers.SPEED_SAMPLES
import su.svwin.ui.servers.SpeedCache
import su.svwin.ui.servers.SpeedProbe
import su.svwin.ui.servers.TcpProbe
import su.svwin.ui.servers.mergePingResult
import su.svwin.ui.servers.pingKey
import su.svwin.ui.servers.pingStateFor
import su.svwin.ui.servers.speedCacheKey
import su.svwin.vpn.AutoChoice
import su.svwin.vpn.AutoPhase
import su.svwin.vpn.AutoProgress
import su.svwin.vpn.AutoServerPicker

/** Which measurement phase an [AutoModeProgress] belongs to. */
enum class AutoModePhase {
    /** Pinging every server. */
    PING,

    /** Measuring the download speed of the top ping candidates. */
    SPEED,
}

/** Progress of a full-auto probe run: [done] of [total] servers measured. */
data class AutoModeProgress(
    val done: Int,
    val total: Int,
    val phase: AutoModePhase = AutoModePhase.PING,
    /**
     * True when the underlying network is not validated (a captive portal or
     * a mobile link that only allows some destinations): the run then only
     * tries the provider's whitelist servers instead of the whole list.
     */
    val restricted: Boolean = false,
) {
    /** Fraction measured, for a progress bar; 0 when there is nothing to count. */
    val fraction: Float get() = if (total <= 0) 0f else done.toFloat() / total.toFloat()
}

/** How many best-rated servers get a speed measurement in full auto mode. */
const val AUTO_SPEED_TOP_CANDIDATES = 2

/**
 * How many bandit-ranked keys the native sampler orders per draw. The
 * bandit only orders the sweep ([banditCandidates]); every server is still
 * probed, so a server the sampler dropped cannot silently fall out.
 */
const val AUTO_BANDIT_TOP_CANDIDATES = 3

/** Slack over the computed probe time: scheduling, progress, a slow first dial. */
const val AUTO_PROBE_MARGIN_MS = 8_000L

/**
 * Worst case of the speed phase: [AUTO_SPEED_TOP_CANDIDATES] candidates,
 * measured one after another ([SPEED_MAX_PARALLEL]), each a full sampled
 * series ([SPEED_SAMPLES] samples at [SPEED_TIMEOUT_MS]).
 */
const val AUTO_SPEED_PHASE_BUDGET_MS = AUTO_SPEED_TOP_CANDIDATES * SPEED_SAMPLES * SPEED_TIMEOUT_MS

/**
 * A full-auto run is never given more than this. Past it the measured part is
 * used: a shorter, complete answer beats waiting for the last wave.
 */
const val AUTO_PROBE_BUDGET_MAX_MS = 60_000L

/**
 * Soft budget of one full-auto run over [serverCount] servers: the pipeline's
 * own worst case - one wave of [PingPool.MAX_PARALLEL] servers per batch, each
 * at most TCP plus real timeout, the speed phase when enabled - plus a margin.
 *
 * 39 servers with speed: 3 waves x 8 s + 10 s + 8 s = 42 s. The previous flat
 * 30 s guard was shorter than the pipeline's worst case (34 s), so it could cut
 * a run that was still making progress and discard every measured result.
 * Beyond [AUTO_PROBE_BUDGET_MAX_MS] the run is cut on purpose and the best
 * measured server is used; the servers that did not finish stay unmeasured.
 */
fun autoProbeBudgetMs(serverCount: Int, considerSpeed: Boolean): Long {
    val count = serverCount.coerceAtLeast(1)
    val waves = (count + PingPool.MAX_PARALLEL - 1) / PingPool.MAX_PARALLEL
    // One server costs its TCP warmup series plus one real probe.
    val ping = waves.toLong() *
        (PingPool.TCP_TIMEOUT_MS * PingPool.TCP_ATTEMPTS + PingPool.REAL_TIMEOUT_MS)
    val speed = if (considerSpeed) AUTO_SPEED_PHASE_BUDGET_MS else 0L
    return (ping + speed + AUTO_PROBE_MARGIN_MS).coerceAtMost(AUTO_PROBE_BUDGET_MAX_MS)
}

/**
 * Outcome of choosing a server for one connect attempt.
 *
 * [usedFallback] is true when no probe answered and [server] is the manually
 * selected server (or the first one) instead of a measured fastest one.
 * [results] holds the final merged probe state per server ([pingKey]); when a
 * run was cut by its budget it holds only the measured servers - the rest are
 * unmeasured and absent.
 */
data class AutoModeSelection(
    val server: SubscriptionOutbound,
    val usedFallback: Boolean,
    val results: Map<String, PingState>,
    /**
     * Last measured speeds ([pingKey] -> Mbps) of the candidates that got
     * one in this run, cache hits included; empty when speed was off or
     * every measurement failed.
     */
    val speeds: Map<String, Double> = emptyMap(),
)

/** One answered server with its rating, for the shared ranking. */
private data class RatedServer(
    val index: Int,
    val server: SubscriptionOutbound,
    val state: PingState.Ok,
    val rating: ServerRating,
)

/**
 * Rates every answered server. A cached speed is only attached to a real
 * answer: a TCP-only server did not carry traffic, so a rate measured for it
 * (or cached from another run) must never lift it over a working server.
 */
private fun ratedServers(
    servers: List<SubscriptionOutbound>,
    results: Map<String, PingState>,
    speeds: Map<String, Double>,
): List<RatedServer> = servers.withIndex().mapNotNull { (index, server) ->
    (pingStateFor(server, results) as? PingState.Ok)?.let { state ->
        val speed = if (state.isReal) speedFor(server, speeds) else null
        RatedServer(index, server, state, ServerRating.compute(state, speed))
    }
}

/**
 * Ranking shared by the ping pick, the speed candidates and the speed-aware
 * choice: [ServerRating.compareForRanking] - a real answer (the tunnel
 * opened) before a TCP-only one, then the higher score, the lower server RTT,
 * the list order.
 */
private val ratingComparator = Comparator<RatedServer> { left, right ->
    ServerRating.compareForRanking(
        left.rating.score, left.state.isReal, left.rating.rttMs, left.index,
        right.rating.score, right.state.isReal, right.rating.rttMs, right.index,
    )
}

/** Measured speed of [server] (`null` when absent or not a usable rate). */
private fun speedFor(server: SubscriptionOutbound, speeds: Map<String, Double>): Double? =
    (speeds[pingKey(server)] ?: speeds[server.tag])
        ?.takeIf { it.isFinite() && it >= 0.0 }

/**
 * The [limit] best-rated servers (same ranking as [pickBestServer]): the
 * candidates that earn a speed measurement in full auto mode. Servers
 * without a ping answer are never candidates.
 */
fun topPingCandidates(
    servers: List<SubscriptionOutbound>,
    results: Map<String, PingState>,
    limit: Int = AUTO_SPEED_TOP_CANDIDATES,
): List<SubscriptionOutbound> {
    if (limit <= 0) return emptyList()
    return ratedServers(servers, results, emptyMap())
        .sortedWith(ratingComparator)
        .take(limit)
        .map { it.server }
}

/**
 * Picks the best server from measured [results] by [ServerRating].
 *
 * Every answered server is rated with [ServerRating.compute] - the speed of
 * [speeds] only for real answers - and the best one wins by
 * [ServerRating.compareForRanking]: real before TCP-only, higher score, lower
 * RTT, list order. A TCP-only server therefore never wins over a real answer,
 * even with a cached speed; speed only breaks ties between real answers.
 *
 * Failed, unavailable, in-flight and unmeasured servers never win; when
 * nothing answered, [selectedTag] (or the first server) is returned with
 * `usedFallback = true`. Empty input gives `null`. [results] may be partial
 * (a run cut by its budget): a server with no entry is unmeasured and never
 * wins.
 */
fun pickBestServer(
    servers: List<SubscriptionOutbound>,
    results: Map<String, PingState>,
    selectedTag: String?,
    speeds: Map<String, Double> = emptyMap(),
): AutoModeSelection? {
    if (servers.isEmpty()) return null
    val best = ratedServers(servers, results, speeds).minWithOrNull(ratingComparator)
    if (best != null) {
        return AutoModeSelection(best.server, usedFallback = false, results = results, speeds = speeds)
    }
    val fallback = servers.firstOrNull { it.tag == selectedTag } ?: servers.first()
    return AutoModeSelection(fallback, usedFallback = true, results = results, speeds = speeds)
}

/**
 * Probes every server of a subscription (TCP baseline plus the real probe,
 * bounded by [PingPool.MAX_PARALLEL] like the server list; the native probes
 * keep their 3 s / 5 s budgets) and picks the fastest one with
 * [pickBestServer].
 *
 * With `considerSpeed` the [AUTO_SPEED_TOP_CANDIDATES] best-rated servers
 * additionally get a download measurement ([speedProbe], at most
 * [speedParallel] in flight, cached for ten minutes per server+network in
 * [speedCache]); the final pick still ranks by [ServerRating], where the
 * speed weighs into the score of real answers. When every speed measurement
 * fails the ping rating stands; the speeds measured either way are returned
 * in the selection for the server list.
 *
 * The [bandit] never narrows the sweep: it only orders it (warm: sampled
 * order, cold: deterministic preference with cooling servers last). Every
 * server is probed, so a server the sampler dropped cannot silently fall out
 * of the check. Every probe outcome is fed back into the bandit.
 *
 * Servers without an endpoint fail immediately without a probe. A probe
 * that throws is reported as a failure for that server only, never aborting
 * the whole run. Cancellation is rethrown: cancelling the caller aborts the
 * run and no server is picked.
 */
class AutoServerSelector(
    private val probe: PingProbe = NativePingProbe,
    private val tcpProbe: TcpProbe? = NativePingProbe,
    private val parallel: Int = PingPool.MAX_PARALLEL,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val speedProbe: SpeedProbe = SampledSpeedProbe(NativeSpeedProbe),
    private val speedCache: SpeedCache = SpeedCache(),
    private val speedBytes: Int = SPEED_BYTES_DEFAULT,
    private val speedParallel: Int = SPEED_MAX_PARALLEL,
    private val bandit: AutoBandit? = null,
) {
    init {
        require(speedParallel > 0) { "speedParallel must be positive" }
    }

    /** Drops cached download speeds and learned posteriors. */
    fun reset() {
        speedCache.clear()
        bandit?.reset()
    }

    /**
     * Runs the probe over [servers] and returns the chosen server, or
     * `null` when the list is empty. [onProgress] is called with
     * 0/probed-count up front (server without an endpoint counted at
     * once), after every finished server and once more with the measured
     * count before returning; with [considerSpeed] a second
     * [AutoModePhase.SPEED] series (done of the candidate count) follows for
     * the speed phase. [networkKey] partitions the speed cache (see
     * [su.svwin.data.networkCacheKey]).
     *
     * [budgetMs] bounds the whole run (default [autoProbeBudgetMs]): when it
     * expires the probes still in flight are cancelled and the best server
     * among the measured ones is returned with `usedFallback = false`
     * instead of losing the whole run. Servers that did not finish are left
     * out of the result map (unmeasured). The speed phase gets at most half
     * of the budget, the ping phase the rest, so a slow ping sweep cannot
     * starve the speed measurement.
     */
    suspend fun select(
        servers: List<SubscriptionOutbound>,
        selectedTag: String?,
        considerSpeed: Boolean = false,
        networkKey: String = "unknown",
        budgetMs: Long = autoProbeBudgetMs(servers.size, considerSpeed),
        onProgress: (AutoModeProgress) -> Unit = {},
    ): AutoModeSelection? {
        if (servers.isEmpty()) return null
        val candidates = banditCandidates(servers)
        val total = candidates.size
        val targets = LinkedHashMap<String, PingTarget>(candidates.size)
        val results = ConcurrentHashMap<String, PingState>()
        var withoutEndpoint = 0
        candidates.forEach { server ->
            val endpoint = OutboundEndpoint.hostPort(server.raw)
            if (endpoint == null || endpoint.port <= 0) {
                results[pingKey(server)] = PingState.Failed(PingFailure.NO_ENDPOINT)
                withoutEndpoint++
            } else {
                val key = pingKey(server)
                targets.putIfAbsent(
                    key,
                    PingTarget(key, server.tag, endpoint.host, endpoint.port, server.raw),
                )
            }
        }
        val done = AtomicInteger(withoutEndpoint)
        onProgress(AutoModeProgress(done.get(), total))
        // Split the budget up front (no wall clock: the split is deterministic
        // and works under virtual time in tests). The speed phase is one
        // sampled series per candidate (SampledSpeedProbe) bounded by
        // SPEED_TIMEOUT_MS plus a hair of margin (the timeout event is
        // scheduled before the probes' own delays at the same instant); the
        // ping sweep gets everything else. A speed series cut by the budget
        // yields no speed, and the ping ranking stands - never a half sample.
        // The speed phase reserves its own worst case (two candidates, one
        // at a time) but never more than half the run, so a slow ping sweep
        // and a slow speed series each keep a share.
        val speedBudget =
            if (considerSpeed) minOf(AUTO_SPEED_PHASE_BUDGET_MS + 2_000L, budgetMs / 2) else 0L
        val pingBudget = (budgetMs - speedBudget).coerceAtLeast(1L)
        if (targets.isNotEmpty()) {
            val countingProbe = PingProbe { host, port, raw ->
                val result = try {
                    probe.ping(host, port, raw)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: RuntimeException) {
                    PingState.Failed(PingFailure.ERROR)
                }
                // The real probe ending is the server being done: the TCP
                // baseline ran before it inside the same permit.
                val finished = done.incrementAndGet()
                onProgress(AutoModeProgress(finished.coerceAtMost(total), total))
                result
            }
            val guardedTcp = tcpProbe?.let { tcp ->
                TcpProbe { host, port ->
                    try {
                        tcp.tcp(host, port)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: RuntimeException) {
                        PingState.Failed(PingFailure.ERROR)
                    }
                }
            }
            // On expiry the pool is cancelled; every result already merged in
            // `results` stays, and the unfinished servers stay absent.
            withTimeoutOrNull(pingBudget) {
                PingPool(
                    probe = countingProbe,
                    tcpProbe = guardedTcp,
                    parallel = parallel,
                    dispatcher = dispatcher,
                ).run(targets.values.toList()) { key, state ->
                    results.merge(key, state) { previous, next -> mergePingResult(previous, next) }
                }
            }
        }
        // Honest closing count: the full total only when every target finished.
        onProgress(AutoModeProgress(done.get().coerceAtMost(total), total))
        val speeds = if (considerSpeed) {
            measureSpeeds(candidates, results, networkKey, speedBudget, onProgress)
        } else {
            emptyMap()
        }
        recordOutcomes(candidates, results, speeds)
        return pickBestServer(servers, results, selectedTag, speeds)
    }

    /**
     * Servers this run probes, in the order it probes them. Every server is
     * probed - the bandit only orders the sweep (warm: Thompson-sampled order
     * first, then the deterministic preference; cold: the preference alone,
     * cooling servers last). Servers without an endpoint carry no usable
     * signal and are never ranked; they keep their place at the end.
     */
    private fun banditCandidates(servers: List<SubscriptionOutbound>): List<SubscriptionOutbound> {
        val bandit = bandit ?: return servers
        val probeable = servers.filter { server ->
            val endpoint = OutboundEndpoint.hostPort(server.raw)
            endpoint != null && endpoint.port > 0
        }
        if (probeable.isEmpty()) return servers
        val keys = probeable.map { pingKey(it) }
        val ranking = bandit.rank(keys)
        // A cold posterior must not override the ping/speed ranking, but a
        // cooldown is deterministic evidence: the cooling servers go last
        // instead of being retried first.
        val order = if (ranking.cold) {
            bandit.preferred(keys)
        } else {
            (ranking.order + bandit.preferred(keys)).distinct()
        }
        val position = order.withIndex().associate { (index, key) -> key to index }
        return servers.sortedBy { position[pingKey(it)] ?: Int.MAX_VALUE }
    }

    /**
     * Feeds this run's probe outcomes into the bandit (success with the
     * measured speed/RTT, failure without): the next selection starts from
     * the updated posterior.
     */
    private fun recordOutcomes(
        candidates: List<SubscriptionOutbound>,
        results: Map<String, PingState>,
        speeds: Map<String, Double>,
    ) {
        val bandit = bandit ?: return
        // Evidence that tunneling works from this network at all. Without it a
        // failure is not the server's fault (no internet, operator blocking
        // every tunnel) and recording it would cool every arm down, then make
        // the next run retry all of them as the "last resort": a probe storm.
        val anyRealAnswer = results.values.any { it is PingState.Ok && it.isReal }
        candidates.forEach { server ->
            val key = pingKey(server)
            when (val state = results[key]) {
                is PingState.Ok -> when {
                    state.isReal -> bandit.record(key, true, speeds[key], state.ms.toDouble())
                    // TCP answered but the tunnel did not open: unusable as a
                    // VPN server, even though the row keeps a baseline.
                    anyRealAnswer &&
                        (state.realFailure == PingFailure.TIMEOUT ||
                            state.realFailure == PingFailure.ERROR) ->
                        bandit.record(key, false, null, null)
                    else -> Unit
                }
                is PingState.Failed -> if (anyRealAnswer) {
                    bandit.record(key, false, null, null)
                }
                else -> Unit
            }
        }
    }

    /**
     * Measures the top ping candidates (cache first, then [speedProbe]
     * bounded by [speedParallel]) for at most [budgetMs] and returns
     * pingKey -> Mbps for the ones that measured. A crashing probe counts as
     * "no measurement" for that candidate only; cancellation aborts the whole
     * run. When the budget expires the probes in flight are cancelled and the
     * partial map is returned: a measured speed is still usable.
     */
    private suspend fun measureSpeeds(
        servers: List<SubscriptionOutbound>,
        results: Map<String, PingState>,
        networkKey: String,
        budgetMs: Long,
        onProgress: (AutoModeProgress) -> Unit,
    ): Map<String, Double> {
        val candidates = topPingCandidates(servers, results)
        if (candidates.isEmpty()) return emptyMap()
        val measured = ConcurrentHashMap<String, Double>()
        val pending = ArrayList<SubscriptionOutbound>(candidates.size)
        candidates.forEach { server ->
            val key = pingKey(server)
            val cached = speedCache.get(speedCacheKey(key, networkKey))
            if (cached != null) {
                measured[key] = cached
            } else {
                pending += server
            }
        }
        val done = AtomicInteger(measured.size)
        if (measured.isNotEmpty()) {
            onProgress(
                AutoModeProgress(done.get(), candidates.size, AutoModePhase.SPEED),
            )
        }
        if (pending.isNotEmpty()) {
            // Partial speeds survive the cut: `measured` is filled as results
            // arrive and read after the timeout cancels the rest.
            val timedOut = withTimeoutOrNull(budgetMs) {
                coroutineScope {
                    val semaphore = Semaphore(speedParallel)
                    pending.map { server ->
                        async(dispatcher) {
                            semaphore.withPermit {
                                currentCoroutineContext().ensureActive()
                                val mbps = try {
                                    speedProbe.speed(server.raw, speedBytes)
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: RuntimeException) {
                                    null
                                }
                                if (mbps != null && mbps.isFinite() && mbps >= 0.0) {
                                    val key = pingKey(server)
                                    speedCache.put(speedCacheKey(key, networkKey), mbps)
                                    measured[key] = mbps
                                }
                                val finished = done.incrementAndGet()
                                onProgress(
                                    AutoModeProgress(
                                        finished.coerceAtMost(candidates.size),
                                        candidates.size,
                                        AutoModePhase.SPEED,
                                    ),
                                )
                            }
                        }
                    }.awaitAll()
                }
            } == null
            if (timedOut) {
                onProgress(
                    AutoModeProgress(measured.size, candidates.size, AutoModePhase.SPEED),
                )
            }
        }
        return measured.toMap()
    }
}

/**
 * [AutoServerPicker] backed by [AutoServerSelector]: the VPN layer (tile,
 * widget, Connect screen) runs the same probe/cache/bandit pipeline and
 * receives only the chosen tag. Measured speeds are published to
 * [ServerSpeedStore] so the server lists show them whichever entry point
 * started the connection.
 */
class ProbeAutoServerPicker(
    private val selector: AutoServerSelector,
) : AutoServerPicker {

    override suspend fun pick(
        servers: List<SubscriptionOutbound>,
        selectedTag: String?,
        considerSpeed: Boolean,
        networkKey: String,
        onProgress: (AutoProgress) -> Unit,
    ): AutoChoice? {
        val selection = selector.select(
            servers = servers,
            selectedTag = selectedTag,
            considerSpeed = considerSpeed,
            networkKey = networkKey,
            onProgress = { progress ->
                onProgress(
                    AutoProgress(
                        done = progress.done,
                        total = progress.total,
                        phase = when (progress.phase) {
                            AutoModePhase.PING -> AutoPhase.PING
                            AutoModePhase.SPEED -> AutoPhase.SPEED
                        },
                    ),
                )
            },
        ) ?: return null
        ServerSpeedStore.record(
            measured = selection.speeds,
            networkKey = networkKey,
            nowMs = System.currentTimeMillis(),
        )
        val chosen = selection.results[pingKey(selection.server)]
        return AutoChoice(
            tag = selection.server.tag,
            usedFallback = selection.usedFallback,
            realAnswer = (chosen as? PingState.Ok)?.isReal == true,
            subscriptionId = selection.server.subscriptionId,
        )
    }

    override fun reset() {
        selector.reset()
    }
}
