package su.svwin.vpn

/**
 * Collapses a burst of network-change notifications into one run at a time.
 *
 * Android delivers several callbacks for one transition (`onAvailable`,
 * `onCapabilitiesChanged`, `onLinkPropertiesChanged`, ...), and each run
 * rebinds the native sockets and drops the pooled tunnels. Overlapping runs
 * are pure churn: measured on the AVD, one connect produced five rebinds in
 * 21 ms and the later ones dropped the tunnel the health probe had just used.
 *
 * [request] starts a run only when none is in flight; requests that arrive
 * meanwhile are remembered as one pending rerun. [complete] ends the run and
 * tells the caller whether it must run once more. Every run owns a token: a
 * late [release] (the `finally` of a run that already drained) can never free
 * the slot of a newer series. The rule is pure and synchronized, so it is
 * unit-tested without a device.
 */
internal class NetworkChangeCoalescer {

    private var running = false
    private var pending = false

    /** Identifies the run that currently owns the slot; bumped on start. */
    private var generation = 0L

    /**
     * Starts a run and returns its token, or `null` when a run is already in
     * flight (the request is then merged into its trailing rerun).
     */
    @Synchronized
    fun request(): Long? {
        if (running) {
            pending = true
            return null
        }
        running = true
        return ++generation
    }

    /**
     * Ends one run of [token]. True when at least one request arrived
     * meanwhile: the caller runs once more and the pending requests collapse
     * into it. The slot stays taken until that rerun finishes, so no other
     * run can start in between. A token that is no longer current changes
     * nothing.
     */
    @Synchronized
    fun complete(token: Long): Boolean {
        if (token != generation) return false
        if (pending) {
            pending = false
            return true
        }
        running = false
        return false
    }

    /**
     * Frees the slot after an abnormal end (cancellation, failure) of the run
     * identified by [token]: the pending requests are dropped, the next
     * request starts a fresh run. Without it a crashed run would leave the
     * slot taken forever and every later network change would be merged into
     * nothing. Ignored when a newer run already owns the slot - the late
     * `finally` of a drained run must not clobber the next series.
     */
    @Synchronized
    fun release(token: Long) {
        if (token != generation) return
        running = false
        pending = false
    }
}
