package su.svwin.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Debounce of the network-callback burst with a registration token: a
 * callback that races the monitor's stop must not rebind the tunnel that
 * replaced it.
 */
class NetworkCheckDebouncerTest {

    private val queue = ArrayDeque<Runnable>()
    private var fired = 0
    private lateinit var debouncer: NetworkCheckDebouncer

    private fun newDebouncer(onPost: () -> Unit = {}) {
        debouncer = NetworkCheckDebouncer(
            remove = { callback -> queue.remove(callback) },
            post = { callback, _ ->
                onPost()
                queue.addLast(callback)
            },
            onCheck = { fired++ },
        )
    }

    @Test
    fun aBurstIsCoalescedIntoOneCheck() {
        newDebouncer()
        debouncer.start()

        repeat(4) { debouncer.schedule() }

        assertEquals(1, queue.size)
        queue.forEach(Runnable::run)
        assertEquals(1, fired)
    }

    @Test
    fun stopDropsThePendingCheck() {
        newDebouncer()
        debouncer.start()
        debouncer.schedule()

        debouncer.stop()

        assertTrue(queue.isEmpty())
    }

    @Test
    fun aCallbackAfterStopSchedulesNothing() {
        newDebouncer()
        debouncer.start()
        debouncer.stop()

        debouncer.schedule()

        assertTrue(queue.isEmpty())
    }

    /**
     * The callback thread passes the registration check and is preempted; the
     * main thread stops the monitor and removes the (not yet posted) check;
     * the callback resumes and posts. The posted check must do nothing: with
     * the old unconditional `Runnable { onCheck() }` it rebinds a monitor that
     * was already stopped - and with it, the tunnel it was watching.
     */
    @Test
    fun aCheckPostedWhileStoppingDoesNotRun() {
        newDebouncer(onPost = { debouncer.stop() })
        debouncer.start()

        debouncer.schedule()
        queue.forEach(Runnable::run)

        assertEquals(0, fired)
    }
}
