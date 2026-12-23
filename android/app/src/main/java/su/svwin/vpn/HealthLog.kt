package su.svwin.vpn

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.update
import su.svwin.diagnostics.DiagnosticsRepository

/**
 * Structured connection-health log: one line per event with the event name,
 * server tag, attempt, error and wall-clock time.
 *
 * Every line goes to three places:
 * - logcat under the stable `SvWin` tag (`adb logcat -s SvWin`), in release
 *   builds too - the field complaint was that our process logged nothing;
 * - the diagnostics ring buffer, so it is part of the shareable report;
 * - [VpnState.health], which the Connect screen renders.
 *
 * Server tags are short identifiers, not subscription URLs, UUIDs or HWID;
 * error texts come from the bounded I/O descriptions in [ProbeResult].
 */
object HealthLog {
    const val TAG: String = "SvWin"

    /** How many recent lines are kept for the UI card. */
    private const val MAX_EVENTS = 12

    /**
     * Whether planned server switches (rotation, planned restart/reconnect)
     * are recorded. Off by default: a switch is not an error. Set from the
     * stored setting by the service and the session before they log.
     */
    @Volatile
    var logServerSwitches: Boolean = false

    fun event(
        event: String,
        server: String? = null,
        attempt: Int? = null,
        error: String? = null,
        servers: Int? = null,
        latencyMs: Long? = null,
        planned: Boolean = false,
    ) {
        // Planned switches are noisy and read like failures ("error="): keep
        // them out of logcat, the report and the card unless asked for.
        if (planned && !logServerSwitches) return
        val line = buildString {
            append(event)
            server?.let { append(" server=").append(it) }
            attempt?.let { append(" attempt=").append(it) }
            servers?.let { append(" servers=").append(it) }
            latencyMs?.let { append(" ms=").append(it) }
            error?.let { append(" error=").append(it.replace('\n', ' ').take(500)) }
            append(" at=").append(clock())
        }
        Log.i(TAG, line)
        DiagnosticsRepository.record("health", line)
        VpnState.health.update { state ->
            state.copy(events = (state.events + line).takeLast(MAX_EVENTS))
        }
    }

    private fun clock(): String =
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
}
