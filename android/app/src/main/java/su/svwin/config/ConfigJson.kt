package su.svwin.config

import org.json.JSONArray
import org.json.JSONObject
import su.svwin.data.AppSettings
import su.svwin.data.DnsQueryStrategy
import su.svwin.data.HwidMode
import su.svwin.data.SubscriptionOutbound

/**
 * Builds the `config-v1` payload passed to `NativeCore.startVpn`
 * ([contracts/jni.md]).
 */
object ConfigJson {

    /**
     * Minimal config: one direct outbound, no routing rules.
     *
     * @throws IllegalArgumentException when [hwid] is not safe to send.
     */
    fun minimal(
        hwid: String,
        mode: HwidMode,
        ipv6: Boolean = false,
        dns: List<String> = listOf(AppSettings.FALLBACK_DNS),
        mtu: Int = AppSettings.DEFAULT_MTU,
        dnsQueryStrategy: DnsQueryStrategy = DnsQueryStrategy.AUTO,
    ): String = build(
        hwid = hwid,
        mode = mode,
        outbounds = JSONArray().put(
            JSONObject()
                .put("tag", "direct")
                .put("protocol", "freedom")
                .put("settings", JSONObject()),
        ),
        ipv6 = ipv6,
        dns = dns,
        mtu = mtu,
        lanBypass = false,
        dnsQueryStrategy = dnsQueryStrategy,
    )

    /**
     * Config for the chosen subscription server: its `raw` Xray outbound
     * record, with the final (deduplicated) tag, plus the routing and DNS
     * sections.
     *
     * [ipv6] decides whether the tunnel announces IPv6: with `false` the
     * resolver answers no AAAA records and the VPN assigns no IPv6 address,
     * so apps use IPv4 immediately. [dns] are the upstream resolvers (plain
     * IP or DoH URL) and [mtu] the TUN MTU the native stack must match.
     * [lanBypass] routes private destinations directly instead of through
     * the proxy.
     *
     * Falls back to [minimal] when [outbound] is `null` or has no raw record.
     *
     * @throws IllegalArgumentException when [hwid] is not safe to send.
     */
    fun forServer(
        hwid: String,
        mode: HwidMode,
        outbound: SubscriptionOutbound?,
        ipv6: Boolean = false,
        dns: List<String> = listOf(AppSettings.FALLBACK_DNS),
        mtu: Int = AppSettings.DEFAULT_MTU,
        lanBypass: Boolean = false,
        dnsQueryStrategy: DnsQueryStrategy = DnsQueryStrategy.AUTO,
        muxEnabled: Boolean = false,
        muxConcurrency: Int = AppSettings.DEFAULT_MUX_CONCURRENCY,
    ): String {
        val raw = outbound?.raw
            ?: return minimal(hwid, mode, ipv6, dns, mtu, dnsQueryStrategy)
        val entry = JSONObject(raw.toString())
        if (outbound.tag.isNotEmpty()) entry.put("tag", outbound.tag)
        // The client owns the mux decision: the user setting wins over a
        // subscription record, so "off" really means one stream per connection.
        entry.put(
            "mux",
            JSONObject()
                .put("enabled", muxEnabled)
                .put(
                    "concurrency",
                    AppSettings.normalizeMuxConcurrency(muxConcurrency),
                ),
        )
        return build(
            hwid = hwid,
            mode = mode,
            outbounds = JSONArray().put(entry),
            ipv6 = ipv6,
            dns = dns,
            mtu = mtu,
            lanBypass = lanBypass,
            dnsQueryStrategy = dnsQueryStrategy,
        )
    }

    /** Fallback used when the service is started without an explicit config. */
    fun default(): String = minimal("1", HwidMode.CUSTOM)

    private fun build(
        hwid: String,
        mode: HwidMode,
        outbounds: JSONArray,
        ipv6: Boolean,
        dns: List<String>,
        mtu: Int,
        lanBypass: Boolean,
        dnsQueryStrategy: DnsQueryStrategy,
    ): String {
        // Preset is sent verbatim like svwin-identity::resolve; custom is trimmed there.
        val normalized = when (mode) {
            HwidMode.PRESET -> hwid.takeIf { Hwid.validate(it) is Hwid.Validation.Valid }
            HwidMode.AUTO, HwidMode.CUSTOM -> Hwid.normalize(hwid)
        } ?: throw IllegalArgumentException("HWID пустой или содержит недопустимые символы")
        val identity = JSONObject()
            .put("hwid", normalized)
            .put(
                "mode",
                when (mode) {
                    HwidMode.AUTO -> "auto"
                    HwidMode.CUSTOM -> "custom"
                    HwidMode.PRESET -> "preset"
                },
            )
        val rules = JSONArray()
        if (lanBypass) {
            val directTag = lanDirectTag(outbounds)
            outbounds.put(
                JSONObject()
                    .put("tag", directTag)
                    .put("protocol", "freedom")
                    .put("settings", JSONObject()),
            )
            rules.put(
                JSONObject()
                    .put("ip", JSONArray().apply { LAN_CIDRS.forEach(::put) })
                    .put("outboundTag", directTag),
            )
        }
        val servers = JSONArray().apply {
            (dns.ifEmpty { listOf(AppSettings.FALLBACK_DNS) }).forEach(::put)
        }
        val dnsObject = JSONObject().put("servers", servers)
        dnsQueryStrategy.configValue?.let { dnsObject.put("queryStrategy", it) }
        return JSONObject()
            .put("api_version", API_VERSION)
            .put("ipv6", ipv6)
            .put("mtu", AppSettings.normalizeMtu(mtu))
            .put("outbounds", outbounds)
            .put("dns", dnsObject)
            .put("routing", JSONObject().put("rules", rules))
            .put("identity", identity)
            .toString()
    }

    /** Reserved tag of the LAN-bypass outbound, suffixed only on a collision. */
    private fun lanDirectTag(outbounds: JSONArray): String {
        val used = buildSet {
            for (index in 0 until outbounds.length()) {
                outbounds.optJSONObject(index)?.optString("tag")?.takeIf(String::isNotEmpty)
                    ?.let(::add)
            }
        }
        var tag = LAN_DIRECT_TAG
        var suffix = 2
        while (tag in used) {
            tag = "$LAN_DIRECT_TAG-$suffix"
            suffix += 1
        }
        return tag
    }

    private const val API_VERSION = 1
    private const val LAN_DIRECT_TAG = "lan-direct"

    /** Private, link-local and CGNAT ranges: never sent through the proxy. */
    private val LAN_CIDRS = listOf(
        "10.0.0.0/8",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "169.254.0.0/16",
        "100.64.0.0/10",
        "fe80::/10",
        "fc00::/7",
    )
}
