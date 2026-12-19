package su.svwin.vpn

/**
 * Addresses and routes of the TUN device handed to [SvWinVpnService].
 *
 * IPv6 is always routed into the TUN: an unrouted family would leave the
 * tunnel over the real interface and leak the app's traffic around the VPN.
 * Whether the tunnel also announces an IPv6 address is a separate switch:
 * without it the kernel has no IPv6 source address, so an app's IPv6 attempt
 * fails with `ENETUNREACH` immediately and it falls back to IPv4 instead of
 * waiting on an IPv6 path the selected server may not have.
 */
internal data class TunnelAddressing(
    val ipv4Address: String,
    val ipv4Prefix: Int,
    /** `null` when the tunnel is IPv4-only. */
    val ipv6Address: String?,
    val ipv6Prefix: Int,
    val dns: String,
    val routes: List<Route>,
) {
    data class Route(val address: String, val prefix: Int)

    companion object {
        const val ADDRESS_V4 = "10.0.0.2"
        const val PREFIX_V4 = 24
        const val ADDRESS_V6 = "fd00::2"
        const val PREFIX_V6 = 64
        const val DNS = "10.0.0.1"

        fun forMode(ipv6: Boolean): TunnelAddressing = TunnelAddressing(
            ipv4Address = ADDRESS_V4,
            ipv4Prefix = PREFIX_V4,
            ipv6Address = if (ipv6) ADDRESS_V6 else null,
            ipv6Prefix = PREFIX_V6,
            dns = DNS,
            routes = listOf(
                Route("0.0.0.0", 0),
                // Always captured, even in IPv4-only mode: blackholed instead
                // of leaking ().
                Route("::", 0),
            ),
        )
    }
}
