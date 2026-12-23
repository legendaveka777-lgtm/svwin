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
 * Whether the active network is cellular (mobile data). Auto mode uses it to
 * decide whether the provider's whitelist servers should be probed together
 * with the normal ones ([su.svwin.data.AppSettings.whitelistOnMobile]).
 *
 * A missing ConnectivityManager or any failure to read the capabilities is
 * reported as `false`: the normal pool-first behaviour is the safe default.
 */
fun isCellularNetwork(context: Context): Boolean = try {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val network = manager?.activeNetwork
    val caps = network?.let { manager.getNetworkCapabilities(it) }
    caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
} catch (error: RuntimeException) {
    false
}

/**
 * How much the underlying network can be trusted before a probe run.
 *
 * [RESTRICTED] is the mobile-whitelist / captive-portal case: a network exists
 * and claims internet access, but the system could not validate it. A full
 * probe sweep there only burns timeouts - the provider's whitelist servers are
 * the ones that may work.
 */
enum class NetworkState {
    UNAVAILABLE,
    RESTRICTED,
    VALIDATED,
}

/**
 * Classification from the capability flags: pure so the policy is unit
 * tested without a ConnectivityManager.
 */
fun networkStateOf(
    hasInternet: Boolean,
    validated: Boolean,
    captivePortal: Boolean = false,
): NetworkState = when {
    !hasInternet -> NetworkState.UNAVAILABLE
    validated && !captivePortal -> NetworkState.VALIDATED
    else -> NetworkState.RESTRICTED
}

/**
 * State of the active network. A missing ConnectivityManager cannot be judged
 * and stays [NetworkState.VALIDATED] (the pre-existing behaviour: probe).
 */
fun networkState(context: Context): NetworkState {
    val manager = context.getSystemService(ConnectivityManager::class.java)
        ?: return NetworkState.VALIDATED
    val network = manager.activeNetwork ?: return NetworkState.UNAVAILABLE
    val caps = manager.getNetworkCapabilities(network) ?: return NetworkState.UNAVAILABLE
    return networkStateOf(
        hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        captivePortal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
    )
}
