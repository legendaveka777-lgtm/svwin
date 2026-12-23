package su.svwin.ui.servers

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import su.svwin.core.NativeCore

/** Default download volume of one speed probe: 256 KiB per sample. */
const val SPEED_BYTES_DEFAULT = 256 * 1024

/** Samples per speed probe; the first one is a discarded warmup. */
const val SPEED_SAMPLES = 3

/** Leading samples that pay DNS/TLS/slow-start and are never shown. */
const val SPEED_WARMUP_SAMPLES = 1

/** Fewest usable samples after the warmup before any rate is shown. */
const val SPEED_MIN_SAMPLES = 2

/**
 * Median of [values], ignoring non-finite and non-positive entries: a single
 * outlier (a stalled read, a burst) cannot move it like a mean would.
 */
fun medianSpeed(values: List<Double>): Double? {
    val sorted = values.filter { it.isFinite() && it > 0.0 }.sorted()
    if (sorted.isEmpty()) return null
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 1) {
        sorted[middle]
    } else {
        (sorted[middle - 1] + sorted[middle]) / 2.0
    }
}

/**
 * [SpeedProbe] that turns one noisy native measurement into an honest one:
 * it runs [samples] probes, drops the first [warmup] (handshake and slow
 * start), and reports the median of the rest.
 *
 * It returns `null` - "no speed yet" - when fewer than [minSamples] probes
 * measured: a short body on a high-RTT link can read several times below the
 * real rate, and showing it would be worse than showing nothing. The caller
 * keeps the ping ranking in that case.
 */
class SampledSpeedProbe(
    private val delegate: SpeedProbe,
    private val samples: Int = SPEED_SAMPLES,
    private val warmup: Int = SPEED_WARMUP_SAMPLES,
    private val minSamples: Int = SPEED_MIN_SAMPLES,
) : SpeedProbe {
    init {
        require(samples > warmup) { "samples must exceed the warmup" }
        require(minSamples >= 1 && samples - warmup >= minSamples) {
            "need room for $minSamples samples after $warmup warmup"
        }
    }

    override suspend fun speed(raw: JSONObject?, bytes: Int): Double? {
        if (raw == null) return null
        val attempts = ArrayList<Double?>(samples)
        repeat(samples) {
            attempts += try {
                delegate.speed(raw, bytes)?.takeIf { it.isFinite() && it > 0.0 }
            } catch (error: CancellationException) {
                throw error
            } catch (error: RuntimeException) {
                null
            }
        }
        val measured = attempts.drop(warmup).filterNotNull()
        if (measured.size < minSamples) return null
        return medianSpeed(measured)
    }
}

/** How long a measured speed stays reusable for the same server+network. */
const val SPEED_CACHE_TTL_MS = 10 * 60 * 1000L

/**
 * At most this many speed probes run at once (top candidates only).
 * One: parallel downloads share the link and each reports less than the
 * server could carry, so the measured numbers were not comparable.
 */
const val SPEED_MAX_PARALLEL = 1

/** Budget of one native speed probe (connect + download). */
const val SPEED_TIMEOUT_MS = 5_000L

/**
 * Measures the download throughput of one server through its outbound, in
 * megabits per second, or `null` when no measurement was possible.
 * Injectable so the auto-mode selector is testable without JNI.
 */
fun interface SpeedProbe {
    suspend fun speed(raw: JSONObject?, bytes: Int): Double?
}

/**
 * Speed probe backed by `NativeCore.speedProbe` (and `speedProbeBatch`
 * for whole-list callers).
 *
 * The native symbols may be absent from the shipped `.so` (older core
 * build): that surfaces as [LinkageError] and is reported as "no
 * measurement" instead of crashing, so auto mode falls back to the ping
 * ranking. Cancellation is always rethrown.
 */
object NativeSpeedProbe : SpeedProbe {
    override suspend fun speed(raw: JSONObject?, bytes: Int): Double? {
        if (raw == null) return null
        return withContext(Dispatchers.IO) {
            try {
                speedFromNative(NativeCore.speedProbe(raw.toString(), bytes, SPEED_TIMEOUT_MS))
            } catch (error: CancellationException) {
                throw error
            } catch (error: LinkageError) {
                null
            } catch (error: RuntimeException) {
                null
            }
        }
    }

    /**
     * Batch measurement of `(tag, raw outbound)` candidates through
     * `NativeCore.speedProbeBatch` (at most three probes in parallel in
     * the core). Returns tag -> Mbps for candidates that measured,
     * `null` values for the rest; an empty map when the native batch is
     * unavailable. The auto-mode selector uses single probes instead so
     * it can report per-candidate progress and honour cancellation
     * between candidates.
     */
    suspend fun speedBatch(
        candidates: List<Pair<String, JSONObject>>,
        bytes: Int = SPEED_BYTES_DEFAULT,
    ): Map<String, Double?> = withContext(Dispatchers.IO) {
        try {
            val array = JSONArray()
            candidates.forEach { (tag, raw) ->
                array.put(JSONObject().put("tag", tag).put("outbound", raw))
            }
            speedBatchFromNative(
                NativeCore.speedProbeBatch(array.toString(), bytes, SPEED_TIMEOUT_MS),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: LinkageError) {
            emptyMap()
        } catch (error: RuntimeException) {
            emptyMap()
        }
    }
}

/**
 * Maps `speedProbe` JSON (`{mbps, bytes, elapsed_ms, error, error_kind}`)
 * to a measured rate: `-1`, a missing field or a malformed document mean
 * "no measurement".
 */
fun speedFromNative(json: String): Double? {
    val report = runCatching { JSONObject(json) }.getOrNull() ?: return null
    if (!report.has("mbps")) return null
    val mbps = report.optDouble("mbps", -1.0)
    return mbps.takeIf { it >= 0.0 && it.isFinite() }
}

/**
 * Maps `speedProbeBatch` JSON (array of per-tag reports) to
 * tag -> Mbps, with `null` for candidates that did not measure.
 * A malformed document gives an empty map.
 */
fun speedBatchFromNative(json: String): Map<String, Double?> {
    val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyMap()
    val result = LinkedHashMap<String, Double?>(array.length())
    for (index in 0 until array.length()) {
        val item = array.optJSONObject(index) ?: continue
        val tag = item.optString("tag")
        if (tag.isEmpty()) continue
        val mbps = item.optDouble("mbps", -1.0)
        result[tag] = mbps.takeIf { it >= 0.0 && it.isFinite() }
    }
    return result
}

/** Cache key of one server's speed on one network: [serverKey] is [pingKey]. */
fun speedCacheKey(serverKey: String, networkKey: String): String = "$serverKey|$networkKey"

/**
 * Short-lived cache of measured speeds, keyed by server+network
 * ([speedCacheKey]): a reconnect within [ttlMs] reuses the measurement
 * instead of downloading another 512 KiB per candidate. Entries expire
 * lazily on access; the map only ever holds probe candidates.
 */
class SpeedCache(
    private val ttlMs: Long = SPEED_CACHE_TTL_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private data class Entry(val mbps: Double, val measuredAtMs: Long)

    private val entries = ConcurrentHashMap<String, Entry>()

    /** Cached rate for [key], or `null` when missing or older than the TTL. */
    fun get(key: String): Double? {
        val entry = entries[key] ?: return null
        if (clock() - entry.measuredAtMs > ttlMs) {
            entries.remove(key, entry)
            return null
        }
        return entry.mbps
    }

    /** Stores one measurement; non-positive or non-finite rates are ignored. */
    fun put(key: String, mbps: Double) {
        if (mbps.isFinite() && mbps > 0.0) {
            entries[key] = Entry(mbps, clock())
        }
    }

    fun clear() {
        entries.clear()
    }

    fun size(): Int = entries.size
}

/**
 * Last measured speed per server ([pingKey]), shown in the server lists.
 * Process-wide because both server lists (Connect sheet and Servers tab)
 * read it while only the auto-mode run writes it.
 *
 * Each entry keeps the network it was measured on and when: a rate from
 * another network (or older than [TTL_MS]) is not this server's speed here.
 * The plain [speeds] flow stays the UI contract; [speedsFor] applies the
 * network filter and TTL for callers that rank with the number.
 */
object ServerSpeedStore {

    /** How long a stored speed stays usable: the same window as [SpeedCache]. */
    const val TTL_MS = SPEED_CACHE_TTL_MS

    private data class Entry(
        val mbps: Double,
        /** `null` for the legacy [record] that did not know its network. */
        val networkKey: String?,
        val measuredAtMs: Long,
    )

    private val entries = MutableStateFlow<Map<String, Entry>>(emptyMap())
    private val _speeds = MutableStateFlow<Map<String, Double>>(emptyMap())

    /** Latest measured Mbps per server key; empty until an auto run measures. */
    val speeds: StateFlow<Map<String, Double>> = _speeds.asStateFlow()

    /**
     * Merges one selector run's measurements (additive, never removes) on
     * an unknown network, stamped with the current time.
     */
    fun record(measured: Map<String, Double>) {
        record(measured, networkKey = null, nowMs = System.currentTimeMillis())
    }

    /**
     * Merges measurements taken on [networkKey] at [nowMs]. Expired entries
     * are dropped on the way, so the map only ever grows with fresh data.
     */
    @Synchronized
    fun record(measured: Map<String, Double>, networkKey: String?, nowMs: Long) {
        val usable = measured.filterValues { it.isFinite() && it >= 0.0 }
        if (usable.isEmpty()) return
        val updated = entries.value.filterValues { nowMs - it.measuredAtMs <= TTL_MS }
            .toMutableMap()
        usable.forEach { (key, mbps) -> updated[key] = Entry(mbps, networkKey, nowMs) }
        entries.value = updated
        _speeds.value = updated.mapValues { it.value.mbps }
    }

    /**
     * Stored speeds usable on [networkKey] at [nowMs]: entries of another
     * network and entries past [TTL_MS] are left out. Entries recorded
     * without a network ([record]) are kept for every network.
     */
    fun speedsFor(networkKey: String?, nowMs: Long = System.currentTimeMillis()): Map<String, Double> =
        entries.value.mapNotNull { (key, entry) ->
            val fresh = nowMs - entry.measuredAtMs <= TTL_MS
            val sameNetwork = networkKey == null ||
                entry.networkKey == null ||
                entry.networkKey == networkKey
            if (fresh && sameNetwork) key to entry.mbps else null
        }.toMap()

    /** Drops every stored speed (used by tests and subscription resets). */
    @Synchronized
    fun reset() {
        entries.value = emptyMap()
        _speeds.value = emptyMap()
    }
}

/** Formats a measured rate for a server row: one decimal, stable dot. */
fun formatSpeedMbps(mbps: Double): String = String.format(Locale.US, "%.1f", mbps)
