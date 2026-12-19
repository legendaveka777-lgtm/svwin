package su.svwin.vpn

import org.json.JSONException
import org.json.JSONObject
import su.svwin.data.AppSettings

/**
 * What the service does after the TUN is established, derived from the two
 * user settings. Pure so the mapping is unit-tested without a device.
 *
 * The start never waits for a check: the native core is started on the first
 * server and [VpnStatus.CONNECTED] is published at once (see [startSteps]).
 *
 * - [checkConnection] on: probe the tunnel once in the background; a failed
 *   probe starts the bounded server rotation.
 * - [checkConnection] off (default): no probe at all.
 * - [watchdog] on: keep watching a connected tunnel and re-establish it when
 *   it looks dead.
 */
data class ConnectionHealthOptions(
    val checkConnection: Boolean = false,
    val watchdog: Boolean = true,
) {
    val watchdogMode: WatchdogMode
        get() = when {
            !watchdog -> WatchdogMode.NONE
            checkConnection -> WatchdogMode.PROBE
            else -> WatchdogMode.TRAFFIC
        }

    companion object {
        fun from(settings: AppSettings): ConnectionHealthOptions = ConnectionHealthOptions(
            checkConnection = settings.healthCheck,
            watchdog = settings.watchdog,
        )

        /**
         * Intent mapping: a missing extra means the default (off), so an old
         * caller or a system restart keeps the fast start.
         */
        fun fromExtras(healthCheck: Boolean?, watchdog: Boolean?): ConnectionHealthOptions =
            ConnectionHealthOptions(
                checkConnection = healthCheck ?: false,
                watchdog = watchdog ?: true,
            )
    }
}

/** How a connected tunnel is watched. */
enum class WatchdogMode {
    /** Watchdog disabled: a connected tunnel is left alone. */
    NONE,

    /** Probe the tunnel end to end every interval (health check enabled). */
    PROBE,

    /**
     * Health check disabled: only the stack byte counters are available.
     * Weaker than [PROBE] and documented in [trafficWatchdogAction].
     */
    TRAFFIC,
}

/** One step of the health loop, in publication order. */
enum class HealthStep {
    /**
     * Start the core on the first server and publish CONNECTED at once. Never
     * preceded by a check: the user sees the tunnel as soon as it exists.
     */
    CONNECT_FIRST,

    /** Probe the live tunnel once, in the background; failure rotates servers. */
    BACKGROUND_PROBE,

    /** Traffic-only watchdog (probe disabled). */
    TRAFFIC_WATCHDOG,

    /** Periodic end-to-end probe of the connected tunnel. */
    PROBE_WATCHDOG,
}

/**
 * Steps the service executes after the TUN is established, in order.
 *
 * [HealthStep.CONNECT_FIRST] is always first, so a check can never delay the
 * first CONNECTED. The remaining steps only run in the background and never
 * change the reported status until a real failure starts the rotation.
 */
fun ConnectionHealthOptions.startSteps(): List<HealthStep> = buildList {
    add(HealthStep.CONNECT_FIRST)
    when {
        checkConnection -> {
            add(HealthStep.BACKGROUND_PROBE)
            if (watchdog) add(HealthStep.PROBE_WATCHDOG)
        }

        watchdog -> add(HealthStep.TRAFFIC_WATCHDOG)
    }
}

/**
 * First status an attempt publishes. The fast start reports CONNECTED; only a
 * rotation attempt after a detected failure may show CHECKING.
 */
fun attemptStatus(fastStart: Boolean): VpnStatus =
    if (fastStart) VpnStatus.CONNECTED else VpnStatus.CHECKING

/** What a health result does to the live server. */
enum class HealthDecision {
    /** The tunnel answered: keep the server. */
    STAY,

    /** The probe or watchdog failed: this is the only reason to rotate. */
    ROTATE,
}

/**
 * A healthy result never starts the rotation: the next servers are tried only
 * after the probe or the watchdog reported a failure.
 */
fun healthDecision(ok: Boolean): HealthDecision =
    if (ok) HealthDecision.STAY else HealthDecision.ROTATE

/** Stack counters at one instant, as read from the native stats. */
data class TunnelCounters(
    val rx: Long,
    val tx: Long,
    val active: Long,
)

/**
 * Parses the `{rx_bytes, tx_bytes, active_connections}` report of the native
 * stack; `null` when the report is not valid JSON.
 *
 * [JSONException] is not a [RuntimeException], so the old inline parse let a
 * malformed native report escape the health coroutine and crash the process
 * instead of just losing one counter sample.
 */
internal fun parseTunnelCounters(report: String): TunnelCounters? = try {
    val stats = JSONObject(report)
    TunnelCounters(
        rx = stats.optLong("rx_bytes", 0),
        tx = stats.optLong("tx_bytes", 0),
        active = stats.optLong("active_connections", 0),
    )
} catch (_: JSONException) {
    null
}

/** What the traffic-only watchdog does after comparing two counter reads. */
enum class WatchdogAction {
    NONE,
    RECONNECT,
}

/**
 * Traffic-only watchdog decision used when the connection probe is off.
 *
 * Chosen rule: reconnect only when the stack reports at least one active
 * connection and neither rx nor tx moved between two reads. That is a stuck
 * connection (the peer is waiting, nothing flows), not an idle tunnel. With
 * no active connections the tunnel is idle and is left alone, and a silent
 * failure while nothing is connected is not detected - without a probe there
 * is no honest way to tell it from idleness. Reconnecting reuses the same
 * server: without a probe there is no evidence that another one is better.
 */
fun trafficWatchdogAction(
    previous: TunnelCounters?,
    current: TunnelCounters?,
): WatchdogAction {
    if (previous == null || current == null) return WatchdogAction.NONE
    val stalled = current.active > 0 && current.rx == previous.rx && current.tx == previous.tx
    return if (stalled) WatchdogAction.RECONNECT else WatchdogAction.NONE
}
