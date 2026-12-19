package su.svwin.vpn

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import su.svwin.R

/** What a tap on the Quick Settings tile or the widget toggle does. */
enum class VpnToggle {
    CONNECT,
    DISCONNECT,
}

/**
 * Toggle for [status]: an established or pending tunnel is stopped (the
 * pending attempt is cancelled), everything else starts a new one.
 */
fun vpnToggle(status: VpnStatus): VpnToggle = when (status) {
    VpnStatus.DISCONNECTED, VpnStatus.ERROR -> VpnToggle.CONNECT
    VpnStatus.CONNECTING, VpnStatus.CHECKING, VpnStatus.CONNECTED -> VpnToggle.DISCONNECT
}

/** Tile click, including the one-time system VPN consent request. */
enum class TileClick {
    CONNECT,
    DISCONNECT,
    REQUEST_PERMISSION,
}

/**
 * Extra the Quick Settings tile puts on the intent that opens the app when
 * VPN consent is still missing: the tile tap meant "connect", so the app
 * completes that request (consent first, then connect) instead of only
 * showing the Connect screen like the widget does.
 */
const val TILE_VPN_CONSENT_EXTRA = "su.svwin.extra.TILE_VPN_CONSENT"

/** What the app does with a tile-triggered consent+connect request. */
enum class TileConsentAction {
    /** The intent did not come from the tile: nothing to do. */
    NONE,

    /** Consent is missing: show the system dialog via the activity launcher. */
    REQUEST_PERMISSION,

    /** Consent already granted: connect right away. */
    CONNECT_NOW,
}

fun tileConsentAction(extraPresent: Boolean, prepareNeeded: Boolean): TileConsentAction = when {
    !extraPresent -> TileConsentAction.NONE
    prepareNeeded -> TileConsentAction.REQUEST_PERMISSION
    else -> TileConsentAction.CONNECT_NOW
}

fun tileClick(status: VpnStatus, needsPermission: Boolean): TileClick = when {
    vpnToggle(status) == VpnToggle.DISCONNECT -> TileClick.DISCONNECT
    needsPermission -> TileClick.REQUEST_PERMISSION
    else -> TileClick.CONNECT
}

/** Icon and subtitle the tile shows for a status. */
data class TileVisual(
    val active: Boolean,
    @DrawableRes val icon: Int,
    @StringRes val subtitle: Int,
)

fun tileVisual(status: VpnStatus): TileVisual = when (status) {
    VpnStatus.DISCONNECTED ->
        TileVisual(active = false, icon = R.drawable.ic_vpn_off, subtitle = R.string.status_disconnected)
    VpnStatus.CONNECTING ->
        TileVisual(active = true, icon = R.drawable.ic_vpn, subtitle = R.string.status_connecting)
    VpnStatus.CHECKING ->
        TileVisual(active = true, icon = R.drawable.ic_vpn, subtitle = R.string.status_checking)
    VpnStatus.CONNECTED ->
        TileVisual(active = true, icon = R.drawable.ic_vpn, subtitle = R.string.status_connected)
    VpnStatus.ERROR ->
        TileVisual(active = false, icon = R.drawable.ic_vpn_error, subtitle = R.string.status_error)
}

/** ARGB color of the widget status dot, independent of the app theme. */
fun statusColor(status: VpnStatus): Long = when (status) {
    VpnStatus.CONNECTED -> 0xFF2E7D32
    VpnStatus.CONNECTING, VpnStatus.CHECKING -> 0xFFB26A00
    VpnStatus.ERROR -> 0xFFB3261E
    VpnStatus.DISCONNECTED -> 0xFF6B7280
}

/** Status line, toggle label and toggle direction of the home-screen widget. */
data class WidgetVisual(
    @StringRes val statusText: Int,
    @StringRes val actionLabel: Int,
    val action: VpnToggle,
)

fun widgetVisual(status: VpnStatus): WidgetVisual = when (status) {
    VpnStatus.DISCONNECTED -> WidgetVisual(
        statusText = R.string.status_disconnected,
        actionLabel = R.string.connect_action_connect,
        action = VpnToggle.CONNECT,
    )
    VpnStatus.CONNECTING -> WidgetVisual(
        statusText = R.string.status_connecting,
        actionLabel = R.string.connect_action_cancel,
        action = VpnToggle.DISCONNECT,
    )
    VpnStatus.CHECKING -> WidgetVisual(
        statusText = R.string.status_checking,
        actionLabel = R.string.connect_action_cancel,
        action = VpnToggle.DISCONNECT,
    )
    VpnStatus.CONNECTED -> WidgetVisual(
        statusText = R.string.status_connected,
        actionLabel = R.string.connect_action_disconnect,
        action = VpnToggle.DISCONNECT,
    )
    VpnStatus.ERROR -> WidgetVisual(
        statusText = R.string.status_error,
        actionLabel = R.string.connect_action_retry,
        action = VpnToggle.CONNECT,
    )
}
