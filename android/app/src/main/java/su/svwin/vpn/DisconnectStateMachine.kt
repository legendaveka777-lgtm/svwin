package su.svwin.vpn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates a user-requested disconnect with the VPN service's authoritative
 * [status].
 *
 * The UI never marks the tunnel as stopped by itself: [requestStop] only sends
 * the stop action and waits for [SvWinVpnService] to publish
 * [VpnStatus.DISCONNECTED] (or [VpnStatus.ERROR]) through the shared state.
 * Until then the last known status stays visible, because the tunnel may still
 * be up. A stop intent that cannot be delivered, or a service that never
 * confirms, is reported through [error] instead of being silently dropped.
 */
class DisconnectStateMachine(
    private val status: StateFlow<VpnStatus>,
    private val error: MutableStateFlow<String?>,
    private val sendStop: () -> Unit,
    private val timeoutMessage: String,
) {

    private var waitJob: Job? = null

    /**
     * Sends the stop action and waits up to [timeoutMs] for the service to
     * confirm. [status] is only ever changed by the service.
     */
    fun requestStop(scope: CoroutineScope, timeoutMs: Long = DEFAULT_TIMEOUT_MS) {
        waitJob?.cancel()
        error.value = null
        try {
            sendStop()
        } catch (failure: RuntimeException) {
            error.value = failure.message ?: timeoutMessage
            return
        }
        waitJob = scope.launch {
            val confirmed = withTimeoutOrNull(timeoutMs) {
                status.first { it == VpnStatus.DISCONNECTED || it == VpnStatus.ERROR }
            }
            if (confirmed == null && error.value == null) {
                // Keep a more specific error published by the service.
                error.value = timeoutMessage
            }
        }
    }

    /** Cancels the pending confirmation wait, e.g. when the screen goes away. */
    fun cancel() {
        waitJob?.cancel()
        waitJob = null
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000L
    }
}
