package su.svwin.ui.servers

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import su.svwin.core.NativeCore
import su.svwin.data.OutboundEndpoint
import su.svwin.data.SubscriptionOutbound

/** One server to probe; [raw] is its normalized outbound JSON when known. */
data class PingTarget(
    /** Stable per-server key ([pingKey]); results are stored under it. */
    val key: String,
    /** Display/selection tag; aliased in the result map when it is unique. */
    val tag: String,
    val host: String,
    val port: Int,
    val raw: JSONObject? = null,
)

/** Probes one server; injectable so the pool is testable without JNI. */
fun interface PingProbe {
    suspend fun ping(host: String, port: Int, raw: JSONObject?): PingState
}

/**
 * Fast TCP baseline of one server. Shown while [PingProbe] is still opening
 * the outbound, so a row never stays empty for the whole real-probe budget.
 */
fun interface TcpProbe {
    suspend fun tcp(host: String, port: Int): PingState
}

/**
 * Real probe backed by `NativeCore.pingReal` (and `NativeCore.ping` when the
 * server has no outbound JSON).
 *
 * The native symbols may be absent from the shipped `.so` (older core build):
 * that surfaces as [LinkageError] and is reported as [PingState.Unavailable]
 * instead of crashing. Cancellation is always rethrown.
 */
object NativePingProbe : PingProbe, TcpProbe {
    override suspend fun ping(host: String, port: Int, raw: JSONObject?): PingState =
        withContext(Dispatchers.IO) {
            try {
                if (raw != null) {
                    try {
                        pingStateFromReal(
                            NativeCore.pingReal(
                                raw.toString(),
                                host,
                                port,
                                PingPool.REAL_TIMEOUT_MS,
                            ),
                        )
                    } catch (error: LinkageError) {
                        // Older core without `pingReal`: keep the TCP baseline.
                        pingStateFromNative(NativeCore.ping(host, port, PingPool.TCP_TIMEOUT_MS))
                    }
                } else {
                    pingStateFromNative(NativeCore.ping(host, port, PingPool.TCP_TIMEOUT_MS))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: LinkageError) {
                // UnsatisfiedLinkError or NoClassDefFoundError after a failed init.
                PingState.Unavailable
            } catch (error: RuntimeException) {
                PingState.Failed(PingFailure.ERROR)
            }
        }

    override suspend fun tcp(host: String, port: Int): PingState =
        withContext(Dispatchers.IO) {
            try {
                pingStateFromNative(NativeCore.ping(host, port, PingPool.TCP_TIMEOUT_MS))
            } catch (error: CancellationException) {
                throw error
            } catch (error: LinkageError) {
                PingState.Unavailable
            } catch (error: RuntimeException) {
                PingState.Failed(PingFailure.ERROR)
            }
        }
}

/**
 * Runs probes with at most [parallel] in flight and reports each result as
 * soon as it arrives.
 *
 * When [tcpProbe] is set, its answer is reported first (the TCP baseline) and
 * the full [probe] result follows; a failed baseline is not reported early,
 * because the real probe may still answer.
 */
class PingPool(
    private val probe: PingProbe = NativePingProbe,
    private val tcpProbe: TcpProbe? = null,
    private val parallel: Int = MAX_PARALLEL,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val tcpAttempts: Int = TCP_ATTEMPTS,
) {
    init {
        require(parallel > 0) { "parallel must be positive" }
        require(tcpAttempts > 0) { "tcpAttempts must be positive" }
    }

    suspend fun run(targets: List<PingTarget>, onResult: (String, PingState) -> Unit) =
        coroutineScope {
            val semaphore = Semaphore(parallel)
            targets.map { target ->
                async(dispatcher) {
                    semaphore.withPermit {
                        // Several handshakes, warmup dropped, median kept: one
                        // TCP sample is a noisy estimate of the server RTT and
                        // used to decide the «best» server on its own.
                        val baseline = tcpProbe?.let { tcp ->
                            aggregateTcpSamples(
                                List(tcpAttempts) { tcp.tcp(target.host, target.port) },
                            )
                        }
                        if (baseline is PingState.Ok) onResult(target.key, baseline)
                        val state = probe.ping(target.host, target.port, target.raw)
                        onResult(target.key, state)
                    }
                }
            }.awaitAll()
        }

    companion object {
        /**
         * Bounded load of the probe pool. The document in 
         * §5.4 only sets a lower bound; 16 gives the first answers to a
         * 43-server list after one wave instead of six.
         */
        const val MAX_PARALLEL = 16

        /** TCP handshakes per server; the first one is a discarded warmup. */
        const val TCP_ATTEMPTS = 3

        /**
         * Budget of the real probe. 5 s covers a TLS/REALITY handshake plus
         * the HTTP round trip on a high-RTT server.
         */
        const val REAL_TIMEOUT_MS = 5_000L

        /**
         * Budget of the TCP baseline shown while the real probe runs. A shy
         * server keeps the row honest: no answer, no latency.
         */
        const val TCP_TIMEOUT_MS = 3_000L

        /**
         * Budget of one whole run. Results that arrived are kept; probes still
         * in flight are cancelled so no row stays «Checking» forever.
         */
        const val MAX_RUN_MS = 30_000L
    }
}

/**
 * Servers a run probes. [AUTO] is the run the screens start on their own:
 * only the selected server, never the whole subscription. [USER] is the
 * «Тест пинга» button and the ping ordering filters, which need every row.
 */
enum class PingTrigger { AUTO, USER }

/** Targets of one ping run: the selected server on [PingTrigger.AUTO]. */
fun pingTargets(
    servers: List<SubscriptionOutbound>,
    selectedTag: String?,
    trigger: PingTrigger,
): List<SubscriptionOutbound> = when (trigger) {
    PingTrigger.AUTO -> servers.filter { it.tag == selectedTag }
    PingTrigger.USER -> servers
}

/**
 * A failed real probe never replaces a fresh TCP baseline: the outbound is
 * slow or unsupported, not necessarily unreachable, and the row keeps the
 * latency it already showed.
 */
fun mergePingResult(previous: PingState?, next: PingState): PingState =
    if (next is PingState.Failed && previous is PingState.Ok) previous else next

/** Median of [samples] (mean of the two middle values for an even count). */
fun medianLatency(samples: List<Long>): Long? {
    if (samples.isEmpty()) return null
    val sorted = samples.sorted()
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 1) {
        sorted[middle]
    } else {
        sorted[middle - 1] + (sorted[middle] - sorted[middle - 1]) / 2
    }
}

/**
 * One TCP answer from several handshakes: the first attempt is a warmup
 * (DNS resolution, route lookup) and is dropped, the rest is aggregated by
 * median. The answered values are kept in [PingState.Ok.tcpSamples] (jitter
 * for the rating) and the median is both [PingState.Ok.ms] and
 * [PingState.Ok.tcpMs]. When every attempt failed the last failure is kept, so
 * a timeout stays a timeout instead of becoming a generic error.
 */
fun aggregateTcpSamples(samples: List<PingState>): PingState {
    if (samples.isEmpty()) return PingState.Failed(PingFailure.ERROR)
    val answered = samples.drop(1)
        .filterIsInstance<PingState.Ok>()
        .ifEmpty { samples.filterIsInstance<PingState.Ok>() }
    if (answered.isEmpty()) {
        return samples.lastOrNull { it is PingState.Failed } ?: samples.last()
    }
    val latencies = answered.map { it.ms }
    val median = medianLatency(latencies) ?: answered.first().ms
    return PingState.Ok(
        ms = median,
        tcpMs = median,
        realFailure = PingFailure.NOT_PROBED,
        tcpSamples = latencies,
    )
}

/**
 * Ping state for a server list: runs [PingPool] over the outbounds, exposes
 * per-server results and cancels a previous run when a new one starts.
 *
 * Results are keyed by [pingKey] (tag plus endpoint), so two servers with the
 * same name from different subscriptions cannot steal each other's latency.
 * The plain tag is kept as an alias for callers that only know the tag, but
 * only while that tag names exactly one server.
 */
class PingController(
    private val scope: CoroutineScope,
    private val pool: PingPool = PingPool(
        probe = NativePingProbe,
        tcpProbe = NativePingProbe,
    ),
) {
    private val _states = MutableStateFlow<Map<String, PingState>>(emptyMap())
    val states: StateFlow<Map<String, PingState>> = _states.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _unavailable = MutableStateFlow(false)

    /** True when the native library has no `ping` symbol. */
    val unavailable: StateFlow<Boolean> = _unavailable.asStateFlow()

    private var job: Job? = null
    private var generation = 0

    /** Tag aliases written by the previous run; dropped when a new one starts. */
    private var aliasedTags: Set<String> = emptySet()

    /**
     * TCP baselines of the current run, by result key. A failed real probe
     * falls back to them instead of marking the server unavailable; cleared
     * when the run ends so an old answer can never mask a new failure.
     */
    private val tcpBaselines = ConcurrentHashMap<String, PingState.Ok>()

    fun test(servers: List<SubscriptionOutbound>) {
        val targets = LinkedHashMap<String, PingTarget>(servers.size)
        val withoutEndpoint = ArrayList<String>(servers.size)
        servers.forEach { server ->
            val endpoint = OutboundEndpoint.hostPort(server.raw)
            if (endpoint == null || endpoint.port <= 0) {
                withoutEndpoint += server.tag
            } else {
                val key = pingKey(server)
                targets.putIfAbsent(
                    key,
                    PingTarget(key, server.tag, endpoint.host, endpoint.port, server.raw),
                )
            }
        }
        val duplicated = servers.groupingBy { it.tag }.eachCount().filterValues { it > 1 }.keys
        val aliases = servers.map { it.tag }.toSet() - duplicated

        val token = ++generation
        job?.cancel()
        tcpBaselines.clear()
        _states.update { current ->
            // A cancelled run must not leave rows stuck in «Checking», and a
            // tag that now names several servers must not keep a stale alias.
            val cleaned = (current - aliasedTags).mapValues { (_, state) ->
                if (state == PingState.Checking) PingState.Idle else state
            }
            val checking = buildMap {
                targets.values.forEach { target ->
                    put(target.key, PingState.Checking)
                    if (target.tag in aliases) put(target.tag, PingState.Checking)
                }
            }
            cleaned +
                withoutEndpoint.associateWith { PingState.Failed(PingFailure.NO_ENDPOINT) } +
                checking
        }
        aliasedTags = aliases
        if (targets.isEmpty()) {
            _running.value = false
            return
        }
        _unavailable.value = false
        _running.value = true
        job = scope.launch {
            try {
                // One budget for the whole run: after it expires the already
                // published results stay and the rest is cancelled (the
                // finally below turns leftover «Checking» rows back to Idle).
                withTimeoutOrNull(PingPool.MAX_RUN_MS) {
                    pool.run(targets.values.toList()) { key, state ->
                        // Late results of a superseded run are dropped.
                        if (generation == token) {
                            publish(key, state, targets[key]?.tag, aliases)
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: RuntimeException) {
                // A crashed probe must not leave rows in «Checking» forever.
                if (generation == token) {
                    _states.update { current ->
                        current.mapValues { (_, state) ->
                            if (state == PingState.Checking) {
                                PingState.Failed(PingFailure.ERROR)
                            } else {
                                state
                            }
                        }
                    }
                }
            } finally {
                if (generation == token) {
                    _running.value = false
                    // Externally cancelled run: no probe is in flight any more.
                    _states.update { current ->
                        current.mapValues { (_, state) ->
                            if (state == PingState.Checking) PingState.Idle else state
                        }
                    }
                    tcpBaselines.clear()
                }
            }
        }
    }

    /**
     * Stores one arrival under its stable key (and tag alias) and remembers a
     * TCP baseline, so the real-probe failure can fall back to it.
     */
    private fun publish(key: String, state: PingState, tag: String?, aliases: Set<String>) {
        val names = if (tag != null && tag in aliases) listOf(key, tag) else listOf(key)
        val baseline = names.firstNotNullOfOrNull { tcpBaselines[it] }
        val resolved = mergePingResult(baseline, state)
        if (resolved is PingState.Ok && resolved.realFailure != null) {
            names.forEach { tcpBaselines[it] = resolved }
        }
        _states.update { current ->
            current + names.associateWith { resolved }
        }
        if (resolved == PingState.Unavailable) _unavailable.value = true
    }

    fun cancel() {
        generation++
        job?.cancel()
        job = null
        tcpBaselines.clear()
        _running.value = false
        _states.update { current ->
            current.mapValues { (_, state) ->
                if (state == PingState.Checking) PingState.Idle else state
            }
        }
    }

    fun reset() {
        cancel()
        _states.value = emptyMap()
        _unavailable.value = false
        aliasedTags = emptySet()
    }
}
