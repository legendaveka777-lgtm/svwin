package su.svwin.ui.connect

import org.json.JSONException
import org.json.JSONObject

/** Snapshot of `NativeCore.stats` ([contracts/jni.md]). */
data class VpnStats(
    val rxBytes: Long,
    val txBytes: Long,
    val uptimeMs: Long,
    val activeConnections: Int,
) {
    /**
     * Total bytes of the session (rx + tx), saturating at [Long.MAX_VALUE]:
     * both counters arrive as `u64` and may individually sit at the edge.
     */
    val sessionBytes: Long
        get() = if (rxBytes > Long.MAX_VALUE - txBytes) Long.MAX_VALUE else rxBytes + txBytes
}

sealed interface StatsParseResult {
    data class Parsed(val stats: VpnStats) : StatsParseResult

    data class Invalid(val reason: String) : StatsParseResult
}

/**
 * Parses the stats JSON produced by the native core.
 *
 * The payload is untrusted input from the JNI boundary, so every field must be
 * an integer in the unsigned range of its contract type. Numbers are validated
 * through their decimal text: `java.lang.Number.longValue()` silently wraps on
 * overflow, which would turn a u64 value above `Long.MAX_VALUE` into a bogus
 * (possibly positive) count.
 */
object StatsParser {
    fun parse(json: String?): StatsParseResult {
        if (json.isNullOrBlank()) {
            return StatsParseResult.Invalid("пустой ответ stats")
        }
        return try {
            val source = JSONObject(json)
            StatsParseResult.Parsed(
                VpnStats(
                    rxBytes = source.requireUnsignedLong("rx_bytes"),
                    txBytes = source.requireUnsignedLong("tx_bytes"),
                    uptimeMs = source.requireUnsignedLong("uptime_ms"),
                    activeConnections = source.requireUnsignedInt("active_connections"),
                ),
            )
        } catch (error: JSONException) {
            StatsParseResult.Invalid(error.message ?: "некорректный JSON stats")
        }
    }

    private fun JSONObject.requireUnsignedLong(name: String): Long {
        val value = get(name)
        if (value !is Number) {
            throw JSONException("$name: ожидалось число")
        }
        val parsed = value.toString().toLongOrNull()
            ?: throw JSONException("$name: значение вне диапазона u64")
        if (parsed < 0) {
            throw JSONException("$name: значение не может быть отрицательным")
        }
        return parsed
    }

    private fun JSONObject.requireUnsignedInt(name: String): Int {
        val parsed = requireUnsignedLong(name)
        if (parsed > Int.MAX_VALUE) {
            throw JSONException("$name: значение вне диапазона u32")
        }
        return parsed.toInt()
    }
}
