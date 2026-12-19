package su.svwin.vpn

/**
 * Monotonic ownership of the VPN session: which generation of the service
 * lifecycle may still release the TUN or publish state.
 *
 * The health loop runs on a background coroutine and its blocking probe cannot
 * be interrupted, so a stop/restart can leave a whole tail of the old loop
 * alive: it may still reach `releaseTunnel()` (closing the descriptor of the
 * session that replaced it) or `stopSelf(lastStartId)` (with the newer
 * startId) after the main thread already started the next session (§4.1,
 *  §2.4). Cancellation alone is not enough - it is only observed at the
 * next suspension point, and the window between the last `ensureActive()` and
 * a mutation is exactly the race.
 *
 * Every session gets a token from [begin]. The health loop keeps *its* token
 * and runs every shared mutation through [ifCurrent]: the check and the
 * mutation are one critical section with [begin]/[invalidate], so a newer
 * session either starts after the action finished or the action is skipped -
 * never in between. [end] ends only the calling session (a late failure must
 * not end its successor), [invalidate] ends whatever is current (stop,
 * restart, revoke, destroy).
 *
 * The lock is held only for short, non-suspending mutations; blocking probes
 * run outside it. No packet-path code uses this guard.
 */
internal class SessionGuard {

    /** Newest session generation; only touched under the instance monitor. */
    private var generation = 0L

    /**
     * Opens a new session and invalidates every older one. Returns its token;
     * tokens are opaque, only [isCurrent] interprets them.
     */
    @Synchronized
    fun begin(): Long = ++generation

    /** True while [token] is still the newest session; the default 0 never is. */
    @Synchronized
    fun isCurrent(token: Long): Boolean = token != 0L && token == generation

    /**
     * Runs [action] only when [token] is still the newest session, atomically
     * with [begin] and [invalidate]: a newer session cannot start between the
     * check and the action. Returns `null` when the action was skipped.
     *
     * [action] must be short and must not suspend - it runs under the guard's
     * monitor. Nested calls are allowed (the monitor is reentrant).
     */
    @Synchronized
    fun <T> ifCurrent(token: Long, action: () -> T): T? =
        if (token != 0L && token == generation) action() else null

    /**
     * Ends the session of [token] if it is still current; a late call after a
     * newer session started changes nothing.
     */
    @Synchronized
    fun end(token: Long) {
        if (token != 0L && token == generation) generation++
    }

    /** Ends the current session without a token (stop/restart/revoke/destroy). */
    @Synchronized
    fun invalidate() {
        generation++
    }
}
