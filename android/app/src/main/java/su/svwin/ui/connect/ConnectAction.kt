package su.svwin.ui.connect

import androidx.annotation.StringRes
import su.svwin.R
import su.svwin.vpn.VpnStatus

/** Action the single Connect button performs in a given [VpnStatus]. */
enum class ConnectAction {
    CONNECT,
    CANCEL,
    DISCONNECT,
    RETRY,
}

fun connectAction(status: VpnStatus): ConnectAction = when (status) {
    VpnStatus.DISCONNECTED -> ConnectAction.CONNECT
    VpnStatus.CONNECTING, VpnStatus.CHECKING -> ConnectAction.CANCEL
    VpnStatus.CONNECTED -> ConnectAction.DISCONNECT
    VpnStatus.ERROR -> ConnectAction.RETRY
}

@StringRes
fun connectActionLabelRes(action: ConnectAction): Int = when (action) {
    ConnectAction.CONNECT -> R.string.connect_action_connect
    ConnectAction.CANCEL -> R.string.connect_action_cancel
    ConnectAction.DISCONNECT -> R.string.connect_action_disconnect
    ConnectAction.RETRY -> R.string.connect_action_retry
}
