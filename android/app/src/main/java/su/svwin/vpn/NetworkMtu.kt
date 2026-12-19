package su.svwin.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper

/** Kind of the physical link the tunnel runs over, in preference order. */
enum class LinkTransport(val priority: Int) {
    WIFI(3),
    ETHERNET(2),
    CELLULAR(1),
    OTHER(0),
}

/** One network as seen by [NetworkMtu]: its MTU and whether it can be used. */
data class LinkCandidate(
    val mtu: Int?,
    val transport: LinkTransport,
    val internet: Boolean = true,
    val vpn: Boolean = false,
)

/**
 * Reads the MTU of the link the tunnel runs over.
 *
 * The VPN's own TUN is skipped: once the service is up it *is* the default
 * network, and its MTU is the value this class is about to compute, not the
 * path MTU. Among the remaining networks the Wi-Fi/Ethernet link wins over
 * cellular, matching how Android picks an underlying network.
 */
class NetworkMtu(context: Context) {

    private val manager: ConnectivityManager? =
        context.getSystemService(ConnectivityManager::class.java)

    /** Link MTU; `null` when the system cannot tell (airplane mode, no net). */
    fun linkMtu(): Int? {
        val current = manager ?: return null
        val candidates = current.allNetworks.mapNotNull { network ->
            val caps = current.getNetworkCapabilities(network) ?: return@mapNotNull null
            val link = current.getLinkProperties(network) ?: return@mapNotNull null
            LinkCandidate(
                // LinkProperties.getMtu is API 29+; older systems report
                // "unknown", which falls back to the 1500 default.
                mtu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    link.mtu.takeIf { it > 0 }
                } else {
                    null
                },
                transport = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> LinkTransport.WIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ->
                        LinkTransport.ETHERNET
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                        LinkTransport.CELLULAR
                    else -> LinkTransport.OTHER
                },
                internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
            )
        }
        return selectMtu(candidates)
    }

    companion object {
        /** Best usable MTU of [candidates]; pure so the choice is unit-tested. */
        fun selectMtu(candidates: List<LinkCandidate>): Int? = candidates.asSequence()
            .filter { !it.vpn && it.internet && (it.mtu ?: 0) > 0 }
            .sortedWith(
                compareByDescending<LinkCandidate> { it.transport.priority }
                    .thenByDescending { it.mtu },
            )
            .firstOrNull()
            ?.mtu
    }
}

/**
 * Watches the default network of the device and reports every change of the
 * underlying link (Wi-Fi <-> cellular, new MTU, network lost). The callback
 * runs on the main thread, so the service can rebuild the tunnel from it
 * without its own dispatching.
 *
 * Only available from API 24 ([VpnService] minimum), where
 * `registerDefaultNetworkCallback` exists.
 */
class NetworkMtuMonitor(
    context: Context,
    onChange: () -> Unit,
) {
    private val manager: ConnectivityManager? =
        context.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var registered = false
    private val debounce = NetworkCheckDebouncer(
        remove = { callback -> handler.removeCallbacks(callback) },
        post = { callback, delayMs -> handler.postDelayed(callback, delayMs) },
        onCheck = onChange,
    )

    /**
     * The system calls the callback on a binder thread. Coalesce a burst of
     * notifications into one main-thread check: one transition fires several
     * callbacks (available / capabilities / link properties) within
     * milliseconds. Measured on the AVD: a connect burst spans 15-70 ms, while
     * two real transitions (airplane off, link switch) are seconds apart, so
     * the debounce window only merges the callbacks of one event. Each check
     * rebinds the native sockets and drops the pooled tunnels, hence the
     * window rather than one check per callback.
     */
    private fun schedule() = debounce.schedule()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) = schedule()

        override fun onLost(network: android.net.Network) = schedule()

        override fun onLinkPropertiesChanged(
            network: android.net.Network,
            linkProperties: android.net.LinkProperties,
        ) = schedule()

        override fun onCapabilitiesChanged(
            network: android.net.Network,
            networkCapabilities: NetworkCapabilities,
        ) = schedule()
    }

    fun start() {
        val current = manager ?: return
        if (registered) return
        registered = true
        // Active before registering: a callback delivered immediately is kept.
        debounce.start()
        try {
            // The Handler overload is API 26+; callbacks are re-posted to the
            // main thread above, so the plain API 24 registration is enough.
            current.registerDefaultNetworkCallback(callback)
        } catch (error: RuntimeException) {
            registered = false
            debounce.stop()
            // The system may refuse the callback (permission revoked, too many
            // registrations); the tunnel keeps the MTU it started with.
            HealthLog.event("mtu-monitor-failed", error = error.message)
        }
    }

    fun stop() {
        // A check already queued for the main thread belongs to the stopped
        // monitor: left in place it would fire against the next tunnel.
        debounce.stop()
        val current = manager ?: return
        if (!registered) return
        registered = false
        try {
            current.unregisterNetworkCallback(callback)
        } catch (error: RuntimeException) {
            HealthLog.event("mtu-monitor-stop-failed", error = error.message)
        }
    }
}

/**
 * Debounce of the network-callback burst with a registration token.
 *
 * The callback runs on a binder thread while [stop] runs on the main thread:
 * the callback can pass its check and post its check after [stop] removed the
 * pending one. The posted check therefore belongs to a registration and does
 * nothing when it runs after [stop] - a stopped monitor must never rebind the
 * tunnel that replaced it. The queue is injected, so this interleaving is
 * reproduced deterministically in a unit test.
 */
internal class NetworkCheckDebouncer(
    private val remove: (Runnable) -> Unit,
    private val post: (Runnable, Long) -> Unit,
    private val onCheck: () -> Unit,
) {
    /** Registration state: written on the main thread, read by callbacks. */
    @Volatile
    private var active = false

    private val check = Runnable { if (active) onCheck() }

    fun start() {
        active = true
    }

    fun stop() {
        active = false
        remove(check)
    }

    fun schedule() {
        if (!active) return
        remove(check)
        post(check, DEBOUNCE_MS)
    }

    companion object {
        /** Merge window of one transition's callback burst (measured 15-70 ms). */
        const val DEBOUNCE_MS = 500L
    }
}
