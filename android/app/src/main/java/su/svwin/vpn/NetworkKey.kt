package su.svwin.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import su.svwin.data.networkCacheKey

/**
 * Identity of the underlying network for the auto-mode speed cache: the
 * system network handle when available, else the transport set. Evaluated
 * before connecting, while the active network is still the physical link
 * (not this app's own TUN). Any failure degrades to a key that simply never
 * hits a foreign measurement.
 */
fun currentNetworkKey(context: Context): String {
    val manager = context.getSystemService(ConnectivityManager::class.java)
        ?: return networkCacheKey(null, emptyList())
    val network = manager.activeNetwork ?: return networkCacheKey(null, emptyList())
    val caps = manager.getNetworkCapabilities(network)
    val transports = buildList {
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("wifi")
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("cellular")
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ethernet")
    }
    val handle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        network.networkHandle
    } else {
        null
    }
    return networkCacheKey(handle, transports)
}

/**
 * Whether a network that can reach the internet is currently active.
 *
 * Auto mode skips its probe run otherwise: every probe would only time out
 * before the same fallback to the stored server.
 */
fun hasInternetNetwork(context: Context): Boolean {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
    val network = manager.activeNetwork ?: return false
    val caps = manager.getNetworkCapabilities(network) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}
