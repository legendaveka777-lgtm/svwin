package su.svwin.data

import org.json.JSONArray
import org.json.JSONObject

/** A `host:port` pair extracted from an outbound record. Port is `0` when unknown. */
data class HostPort(val host: String, val port: Int) {
    /** `host:port`, with an IPv6 host bracketed. */
    override fun toString(): String {
        val displayHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return if (port > 0) "$displayHost:$port" else displayHost
    }
}

/**
 * Extracts a human-readable `host:port` endpoint from a subscription
 * outbound's raw JSON record.
 *
 * The raw entry is an Xray-style outbound (`settings.servers`,
 * `settings.vnext`, WireGuard `peers[].endpoint`, …), so the lookup is
 * tolerant and protocol-agnostic. Returns `null` when nothing usable is
 * present (for example a `direct` outbound).
 */
object OutboundEndpoint {

    fun format(raw: JSONObject?): String? = hostPort(raw)?.toString()

    /**
     * Host and port for a latency probe. `null` when the record carries no
     * address; [HostPort.port] may be `0` when only a host is known.
     */
    fun hostPort(raw: JSONObject?): HostPort? {
        if (raw == null) return null
        val settings = raw.optJSONObject("settings")
        return settings?.let { fromSettings(it) }
            ?: raw.hostPort("address", "port")
            ?: raw.hostPort("server", "port")
            ?: raw.endpoint()?.let(::parseEndpoint)
    }

    private fun fromSettings(settings: JSONObject): HostPort? =
        settings.firstObject("servers")?.hostPort("address", "port")
            ?: settings.firstObject("servers")?.hostPort("server", "port")
            ?: settings.firstObject("vnext")?.hostPort("address", "port")
            ?: settings.hostPort("address", "port")
            ?: settings.firstObject("peers")?.endpoint()?.let(::parseEndpoint)
            ?: settings.endpoint()?.let(::parseEndpoint)

    private fun JSONObject.firstObject(name: String): JSONObject? {
        val array: JSONArray = optJSONArray(name) ?: return null
        if (array.length() == 0) return null
        return array.optJSONObject(0)
    }

    private fun JSONObject.hostPort(hostKey: String, portKey: String): HostPort? {
        if (!has(hostKey) || isNull(hostKey)) return null
        val host = optString(hostKey).trim().takeIf { it.isNotEmpty() } ?: return null
        val port = if (has(portKey) && !isNull(portKey)) optInt(portKey, 0) else 0
        return HostPort(host, port)
    }

    private fun JSONObject.endpoint(): String? {
        if (!has("endpoint") || isNull("endpoint")) return null
        return optString("endpoint").trim().takeIf { it.isNotEmpty() }
    }
}

/**
 * Splits `host`, `host:port`, `[v6]` or `[v6]:port` into a [HostPort].
 * An unbracketed IPv6 address has no reliable port separator, so it is kept
 * whole with port `0`.
 */
internal fun parseEndpoint(endpoint: String): HostPort? {
    val value = endpoint.trim()
    if (value.isEmpty()) return null
    if (value.startsWith("[")) {
        val end = value.indexOf(']')
        if (end > 0) {
            val host = value.substring(1, end)
            val port = value.substring(end + 1).removePrefix(":").toIntOrNull() ?: 0
            return HostPort(host, port)
        }
    }
    val firstColon = value.indexOf(':')
    val lastColon = value.lastIndexOf(':')
    if (firstColon > 0 && firstColon == lastColon) {
        val port = value.substring(lastColon + 1).toIntOrNull()
        if (port != null) return HostPort(value.substring(0, lastColon), port)
    }
    return HostPort(value, 0)
}
