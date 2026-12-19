package su.svwin.ui.connect

import su.svwin.data.SubscriptionState
import su.svwin.vpn.VpnStatus

/**
 * Identity of the subscription a connection error belongs to. A saved URL,
 * a refreshed document or a new timestamp makes the previous attempt stale.
 */
fun connectionSubscriptionKey(state: SubscriptionState): String = buildString {
    append(state.url.orEmpty())
    append('|').append(state.loaded?.identity.orEmpty())
    append('|').append(state.updatedAt ?: 0L)
}

/**
 * Whether old connection error/diagnostics must be dropped because the
 * subscription changed (D2). Never while an attempt is live or a tunnel is
 * connected: that state still describes something real.
 */
fun shouldResetConnectionState(
    previousKey: String?,
    currentKey: String,
    status: VpnStatus,
): Boolean = previousKey != null &&
    previousKey != currentKey &&
    canResetConnectionState(status)

/** No live attempt and no tunnel: UI-owned connection state may be replaced. */
fun canResetConnectionState(status: VpnStatus): Boolean =
    status == VpnStatus.DISCONNECTED || status == VpnStatus.ERROR

/** Status after the user dismisses an error: no tunnel is running any more. */
fun statusAfterErrorDismiss(status: VpnStatus): VpnStatus =
    if (status == VpnStatus.ERROR) VpnStatus.DISCONNECTED else status
