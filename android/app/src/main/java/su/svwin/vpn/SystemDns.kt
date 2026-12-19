package su.svwin.vpn

import android.content.Context
import android.net.ConnectivityManager

/**
 * DNS servers of the network the device is currently on, used by
 * [su.svwin.data.DnsMode.SYSTEM].
 *
 * Read from the active network's link properties: a VPN app that captures all
 * traffic still has to send its own upstream queries somewhere, and the
 * system resolvers are what "system DNS" means. Returns an empty list when
 * nothing is available (the settings layer then falls back to a public
 * resolver).
 */
object SystemDns {
    fun servers(context: Context): List<String> {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val network = manager.activeNetwork ?: return emptyList()
        val link = manager.getLinkProperties(network) ?: return emptyList()
        return link.dnsServers.mapNotNull { address ->
            // Scope ids (fe80::1%wlan0) are not valid config-v1 server strings.
            address.hostAddress?.substringBefore('%')?.takeIf { it.isNotBlank() }
        }
            // An always-on VPN can make the tunnel itself the active network:
            // using its own resolver as upstream would loop forever.
            .filterNot { it == TunnelAddressing.DNS }
    }
}
