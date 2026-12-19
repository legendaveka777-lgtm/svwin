package su.svwin.vpn

import kotlinx.coroutines.flow.MutableStateFlow

/** Connection state shown on the Connect screen. */
enum class VpnStatus {
    DISCONNECTED,
    CONNECTING,

    /**
     * The tunnel is up but a failover is in progress: the previous server
     * stopped answering and the next attempt is being checked. Never used for
     * the first connection - that reports [CONNECTED] as soon as the core
     * starts.
     */
    CHECKING,
    CONNECTED,
    ERROR,
}

/**
 * Health summary of the current (or last) tunnel attempt: which server is
 * being tried, how many attempts are left and how the last check ended.
 *
 * [events] keeps the most recent structured lines for the diagnostics card;
 * every line also goes to logcat (tag `SvWin`) and to the shareable report.
 */
data class HealthState(
    val serverTag: String? = null,
    val serverName: String? = null,
    val attempt: Int = 0,
    val maxAttempts: Int = 0,
    val checking: Boolean = false,
    val lastOk: Boolean? = null,
    val lastLatencyMs: Long? = null,
    val lastDetail: String? = null,
    /** TUN MTU of the current attempt (automatic or manual). */
    val mtu: Int? = null,
    val checks: Int = 0,
    val failures: Int = 0,
    /** IPv6-egress probes finished in this session and how many succeeded. */
    val ipv6Probes: Int = 0,
    val ipv6Ok: Int = 0,
    val updatedAt: Long = 0L,
    val events: List<String> = emptyList(),
)

/**
 * Process-wide state shared between [SvWinVpnService] and the UI.
 *
 * [SvWinVpnService] owns the tunnel lifecycle and is the only writer of
 * [status], [handle] and [health]: the UI derives what it shows from these
 * values instead of switching to "disconnected" optimistically. [error] may
 * also be set by the UI for failures that happen before the service is
 * involved (for example when VPN permission is denied).
 */
object VpnState {
    val status = MutableStateFlow(VpnStatus.DISCONNECTED)

    /** Native core handle; `0` when no tunnel is running (also between failover attempts). */
    val handle = MutableStateFlow(0L)

    /** Human-readable reason for the last failure, `null` when none. */
    val error = MutableStateFlow<String?>(null)

    /** Server/failover/diagnostics state of the current attempt. */
    val health = MutableStateFlow(HealthState())

    /**
     * Progress of a full-auto probe run; `null` outside one. Written by
     * [VpnSession] before the service exists, so the Connect screen and the
     * Quick Settings tile show the same «checking» phase for every entry
     * point (the tile only renders [status]).
     */
    val autoProgress = MutableStateFlow<AutoProgress?>(null)

    /**
     * True when the last full-auto run measured nothing and connected to the
     * stored server instead; the Connect screen warns until dismissed.
     */
    val autoFallback = MutableStateFlow(false)
}
