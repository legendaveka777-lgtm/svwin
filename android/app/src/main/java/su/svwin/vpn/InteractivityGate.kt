package su.svwin.vpn

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * Screen/Doze state of the device as an awaitable flag.
 *
 * The health watchdog must not run while the screen is off: a probe on a
 * sleeping radio is meaningless and its 5 s tick would keep waking the
 * process for the whole night. Instead of polling `PowerManager` every few
 * seconds, the service updates this gate from the screen/idle broadcasts and
 * the watchdog suspends on it - a parked coroutine costs no wakeups at all.
 */
class InteractivityGate(initial: Boolean = true) {

    private val _interactive = MutableStateFlow(initial)

    /** True while the screen is on and the device is not in Doze. */
    val interactive: StateFlow<Boolean> = _interactive.asStateFlow()

    /** Records a new screen/Doze state (from a broadcast or a direct read). */
    fun update(value: Boolean) {
        _interactive.value = value
    }

    /** Returns at once when interactive, otherwise suspends until the screen is back. */
    suspend fun awaitInteractive() {
        interactive.first { it }
    }
}
