package su.svwin.vpn

import android.content.Context
import android.content.Intent
import su.svwin.data.AppSettings
import su.svwin.data.RoutingMode

/**
 * Package lists handed to `VpnService.Builder`: at most one of them is ever
 * non-empty, because the builder rejects mixing allowed and disallowed apps.
 * Empty lists mean "no per-app filter": every app goes through the tunnel.
 */
data class SplitTunnelPlan(
    val allowed: List<String> = emptyList(),
    val disallowed: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = allowed.isEmpty() && disallowed.isEmpty()
}

/**
 * Maps the routing mode and the persisted selection onto builder lists.
 *
 * - [RoutingMode.ALL] routes every app: no builder calls.
 * - [RoutingMode.SELECTED_APPS] allows only the selected apps. With no usable
 *   selection the plan falls back to all apps: an empty allow list cannot be
 *   expressed and must not black out the whole device.
 * - [RoutingMode.EXCEPT_SELECTED] disallows the selected apps; nothing
 *   selected is the same as [RoutingMode.ALL].
 *
 * [installed] is the set of packages the system actually knows (the builder
 * throws `NameNotFoundException` for the others), and [selfPackage] is this
 * VPN app: the system rejects it in both lists and its own traffic never
 * enters its tunnel anyway.
 */
fun splitTunnelPlan(
    mode: RoutingMode,
    selected: Set<String>,
    installed: Set<String>,
    selfPackage: String,
): SplitTunnelPlan {
    val usable = selected.filter { it in installed && it != selfPackage }.sorted()
    return when (mode) {
        RoutingMode.ALL -> SplitTunnelPlan()
        RoutingMode.SELECTED_APPS -> SplitTunnelPlan(allowed = usable)
        RoutingMode.EXCEPT_SELECTED -> SplitTunnelPlan(disallowed = usable)
    }
}

/**
 * Per-app routing extras of a start intent. Every connect path (Connect
 * screen, Quick Settings tile, widget) builds its intent through
 * [VpnSession.connect], so the TUN of a tile-started session gets exactly the
 * persisted filter instead of silently routing every app.
 */
data class SplitTunnelExtras(
    val routingMode: String,
    val selectedApps: List<String>,
)

/** Snapshot of the persisted per-app filter for one start intent. */
fun splitTunnelExtras(settings: AppSettings): SplitTunnelExtras =
    SplitTunnelExtras(
        routingMode = settings.routingMode.name,
        selectedApps = settings.selectedApps.sorted(),
    )

/**
 * Applies a changed per-app selection to a running tunnel: a TUN keeps the
 * allowed list it was built with, so the service rebuilds it from [settings].
 * Nothing happens while disconnected - the next connect reads the store.
 */
fun restartTunnelForSplitTunnel(context: Context, settings: AppSettings) {
    val status = VpnState.status.value
    if (status != VpnStatus.CONNECTED && status != VpnStatus.CHECKING) return
    context.startService(
        Intent(context, SvWinVpnService::class.java)
            .setAction(SvWinVpnService.ACTION_RESTART)
            .putExtra(SvWinVpnService.EXTRA_ROUTING_MODE, settings.routingMode.name)
            .putStringArrayListExtra(
                SvWinVpnService.EXTRA_SELECTED_APPS,
                ArrayList(settings.selectedApps),
            ),
    )
}
