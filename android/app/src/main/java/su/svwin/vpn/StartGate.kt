package su.svwin.vpn

/**
 * Serialises the generation check of a connect attempt with the service
 * command it guards.
 *
 * [startIfCurrent] and [cancel] run under the same lock, so only two
 * interleavings are possible: the start was sent first and the following stop
 * cancels it in the service, or the stop was sent first and the start is
 * dropped. A start can never reach the service after the stop of the same tap.
 */
internal class StartGate {

    private val lock = Any()

    /** Newest attempt generation; only touched under [lock]. */
    private var generation = 0L

    /** Opens a new attempt; every older attempt is stale from now on. */
    fun nextAttempt(): Long = synchronized(lock) { ++generation }

    /** Generation of the newest attempt. */
    fun current(): Long = synchronized(lock) { generation }

    /**
     * Runs [start] only when [attempt] is still the newest one, atomically
     * with [cancel]. Returns [start]'s result, or `null` when the attempt was
     * cancelled first.
     */
    fun <T> startIfCurrent(attempt: Long, start: () -> T): T? = synchronized(lock) {
        if (generation == attempt) start() else null
    }

    /** Invalidates pending attempts and runs [stop] before releasing the lock. */
    fun cancel(stop: () -> Unit) {
        synchronized(lock) {
            generation++
            stop()
        }
    }
}
