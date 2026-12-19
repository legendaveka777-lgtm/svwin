package su.svwin.data

import java.security.MessageDigest
import org.json.JSONObject

/** Last IPv6-egress probe result of one server endpoint. */
data class Ipv6Capability(
    /** Whether the server could reach the IPv6 probe target. */
    val ok: Boolean,
    /** Wall-clock time of the probe, [System.currentTimeMillis] scale. */
    val checkedAtMs: Long,
)

/**
 * Per-server IPv6 capability cache and the policy that turns it into the
 * tunnel decision.
 *
 * The IPv6 egress depends on the server, not on the device: one server
 * carries IPv6, the next answers RST. A probe is therefore cached under a
 * stable hash of the server endpoint for [TTL_MS], so every connection does
 * not pay for it and a server that changes its behaviour is re-checked after
 * the TTL.
 *
 * The cached value is only a hint: [resolve] is the single place that maps
 * the user setting and the cache to "announce IPv6 in this tunnel". A missing
 * or stale entry resolves to IPv4-only, which is always safe (the TUN still
 * captures `::/0`, so nothing leaks; apps just get no IPv6 address and no
 * AAAA answers and fall back to IPv4 immediately).
 */
object Ipv6CapabilityCache {

    /** How long one probe result is trusted: 6 hours. */
    const val TTL_MS: Long = 6 * 60 * 60 * 1000L

    /** Entries kept in the persisted cache (oldest are dropped). */
    const val MAX_ENTRIES: Int = 32

    /** Hex characters of the endpoint hash used as the cache key. */
    private const val KEY_LENGTH = 16

    /**
     * Stable cache key of an endpoint: the first [KEY_LENGTH] hex characters
     * of SHA-256 over `host:port` (host lower-cased, so a DNS name keeps one
     * key regardless of the record's casing).
     */
    fun key(endpoint: HostPort): String {
        val value = "${endpoint.host.trim().lowercase()}:${endpoint.port}"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return buildString(KEY_LENGTH) {
            for (byte in digest) {
                if (length >= KEY_LENGTH) break
                append(HEX[(byte.toInt() shr 4) and 0xF])
                append(HEX[byte.toInt() and 0xF])
            }
        }
    }

    /** Whether [capability] is still inside its TTL at [nowMs]. */
    fun isFresh(capability: Ipv6Capability, nowMs: Long): Boolean {
        val age = nowMs - capability.checkedAtMs
        // A negative age means the clock moved backwards: re-probe rather
        // than trust a timestamp from the future.
        return age >= 0 && age < TTL_MS
    }

    /**
     * The tunnel decision for one server: explicit modes win, [Ipv6Mode.AUTO]
     * enables IPv6 only for a fresh successful probe.
     */
    fun resolve(mode: Ipv6Mode, cached: Ipv6Capability?, nowMs: Long): Boolean = when (mode) {
        Ipv6Mode.ON -> true
        Ipv6Mode.OFF -> false
        Ipv6Mode.AUTO -> cached != null && isFresh(cached, nowMs) && cached.ok
    }

    /** Parses the persisted map; a malformed document is an empty cache. */
    fun decode(raw: String?): Map<String, Ipv6Capability> {
        if (raw.isNullOrBlank()) return emptyMap()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        return buildMap {
            for (key in root.keys()) {
                val entry = root.optJSONObject(key) ?: continue
                if (!entry.has("ok") || !entry.has("at")) continue
                put(
                    key,
                    Ipv6Capability(
                        ok = entry.optBoolean("ok", false),
                        checkedAtMs = entry.optLong("at", 0L),
                    ),
                )
            }
        }
    }

    /** Serializes the cache, keeping only the [MAX_ENTRIES] newest entries. */
    fun encode(entries: Map<String, Ipv6Capability>): String {
        val newest = entries.entries
            .sortedByDescending { it.value.checkedAtMs }
            .take(MAX_ENTRIES)
        val root = JSONObject()
        for ((key, capability) in newest) {
            root.put(
                key,
                JSONObject()
                    .put("ok", capability.ok)
                    .put("at", capability.checkedAtMs),
            )
        }
        return root.toString()
    }

    private const val HEX = "0123456789abcdef"
}
