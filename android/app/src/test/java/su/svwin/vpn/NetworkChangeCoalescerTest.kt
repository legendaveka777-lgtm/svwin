package su.svwin.vpn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Burst collapse of network-change runs: one rebind at a time, one trailing
 * rerun for everything that arrived meanwhile, and a run token that keeps a
 * late release from clobbering a newer series.
 */
class NetworkChangeCoalescerTest {

    @Test
    fun firstRequestStartsARun() {
        val coalescer = NetworkChangeCoalescer()
        assertNotNull(coalescer.request())
    }

    @Test
    fun requestsDuringARunCollapseIntoOneRerun() {
        val coalescer = NetworkChangeCoalescer()
        val run = coalescer.request()
        assertNotNull(run)
        // The rest of the burst: merged, not started.
        assertNull(coalescer.request())
        assertNull(coalescer.request())
        assertNull(coalescer.request())
        // One trailing run covers all of them.
        assertTrue(coalescer.complete(run!!))
        // The trailing run itself: nothing new arrived, so it ends cleanly.
        assertFalse(coalescer.complete(run))
    }

    @Test
    fun nothingArrivedMeansNoRerun() {
        val coalescer = NetworkChangeCoalescer()
        val run = coalescer.request()
        assertNotNull(run)
        assertFalse(coalescer.complete(run!!))
    }

    @Test
    fun releaseAfterAnAbnormalRunLetsTheNextRequestStart() {
        val coalescer = NetworkChangeCoalescer()
        val run = coalescer.request()
        assertNotNull(run)
        assertNull(coalescer.request())
        // The run was cancelled: its pending rerun is dropped with it.
        coalescer.release(run!!)
        assertNotNull(coalescer.request())
    }

    @Test
    fun aNewRequestAfterTheBurstStartsFresh() {
        val coalescer = NetworkChangeCoalescer()
        val run = coalescer.request()
        assertNotNull(run)
        assertNull(coalescer.request())
        assertTrue(coalescer.complete(run!!))
        assertFalse(coalescer.complete(run))
        // The next transition is not merged into the finished one.
        assertNotNull(coalescer.request())
    }

    /**
     * The service always releases in its `finally`. A release of a run that
     * already drained cleanly must not free the slot of the series that
     * started in between - two overlapping rebind runs are exactly the churn
     * the coalescer exists to prevent.
     */
    @Test
    fun aLateReleaseOfAnOldRunDoesNotClobberTheNewOne() {
        val coalescer = NetworkChangeCoalescer()
        val first = coalescer.request()
        assertNotNull(first)
        assertFalse(coalescer.complete(first!!))
        // A new transition started before the old coroutine reached its finally.
        val second = coalescer.request()
        assertNotNull(second)
        coalescer.release(first)
        // The second run still owns the slot: this request is merged into it.
        assertNull(coalescer.request())
        assertTrue(coalescer.complete(second!!))
    }

    /** A stale token must not end or free the run that replaced it either. */
    @Test
    fun staleTokensAreIgnoredByComplete() {
        val coalescer = NetworkChangeCoalescer()
        val first = coalescer.request()
        assertNotNull(first)
        assertFalse(coalescer.complete(first!!))
        val second = coalescer.request()
        assertNotNull(second)
        assertNull(coalescer.request())
        // Late complete of the old run: the pending rerun of the new one stays.
        assertFalse(coalescer.complete(first))
        assertTrue(coalescer.complete(second!!))
    }
}
