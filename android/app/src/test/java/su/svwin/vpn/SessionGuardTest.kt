package su.svwin.vpn

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Session ownership: a token of an older VPN session must never release the
 * TUN or publish state of the newer one, and the check must be atomic with the
 * start of that newer session (§4.1 /  §2.4).
 */
class SessionGuardTest {

    /**
     * Token 0 is the default of an uninitialised field: it must never own the
     * service, even before the first session exists (the generation starts at
     * zero).
     */
    @Test
    fun nothingIsCurrentBeforeTheFirstSession() {
        val guard = SessionGuard()

        assertFalse(guard.isCurrent(0))
        assertNull(guard.ifCurrent(0) { error("no session owns the service") })
    }

    @Test
    fun aNewSessionInvalidatesTheOlderOne() {
        val guard = SessionGuard()
        val first = guard.begin()
        val second = guard.begin()

        assertFalse(guard.isCurrent(first))
        assertTrue(guard.isCurrent(second))
        assertTrue("tokens are distinct", first != second)
    }

    @Test
    fun endOnlyEndsItsOwnSession() {
        val guard = SessionGuard()
        val first = guard.begin()
        val second = guard.begin()

        guard.end(first)
        assertTrue("a stale end must not end its successor", guard.isCurrent(second))

        guard.end(second)
        assertFalse(guard.isCurrent(second))
    }

    @Test
    fun invalidateEndsTheCurrentSessionAndTheNextBeginOpensAFreshOne() {
        val guard = SessionGuard()
        val session = guard.begin()

        guard.invalidate()
        assertFalse(guard.isCurrent(session))

        val next = guard.begin()
        assertTrue(guard.isCurrent(next))
        assertFalse(guard.isCurrent(session))
    }

    /**
     * The reported scenario: the old health loop (cancelled, but parked in the
     * non-cancellable native probe) reaches its release after the main thread
     * already published the new session. The release must be skipped - with an
     * unconditional release it would close the new TUN and stop the service
     * with the new startId.
     */
    @Test
    fun aLateReleaseOfTheOldSessionCannotFreeTheNewOne() {
        val guard = SessionGuard()
        val old = guard.begin()
        val new = guard.begin()
        val events = mutableListOf<String>()

        val released = guard.ifCurrent(old) { events += "old release" }
        guard.ifCurrent(new) { events += "new apply" }

        assertNull("the stale release must not run", released)
        assertEquals(listOf("new apply"), events)
    }

    /** State publications of the old loop are the same race as its release. */
    @Test
    fun aLateStateUpdateOfTheOldSessionIsNotApplied() {
        val guard = SessionGuard()
        val old = guard.begin()
        guard.begin()

        val applied = guard.ifCurrent(old) { "CONNECTED" }

        assertNull(applied)
    }

    /** `fail()` calls `fail()` from inside another guarded block: reentrancy. */
    @Test
    fun guardedActionsCanNest() {
        val guard = SessionGuard()
        val session = guard.begin()
        var inner = 0

        guard.ifCurrent(session) {
            guard.ifCurrent(session) { inner++ }
        }

        assertEquals(1, inner)
    }

    /**
     * The oracle of the atomicity, not just of the token check: an action that
     * passed the check and is still running must finish before a new session
     * can start. With a check-then-act implementation (the check done outside
     * the lock around the action) the new session starts in the middle and
     * the order below flips.
     */
    @Test
    fun aNewSessionWaitsForTheRunningActionOfTheOldOne() {
        val guard = SessionGuard()
        val session = guard.begin()
        val inAction = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val order = CopyOnWriteArrayList<String>()
        val actor = Thread {
            guard.ifCurrent(session) {
                inAction.countDown()
                proceed.await(5, TimeUnit.SECONDS)
                order += "old action"
            }
        }
        actor.start()
        assertTrue(inAction.await(5, TimeUnit.SECONDS))
        val starter = Thread {
            guard.begin()
            order += "new session"
        }
        starter.start()
        // Give the new session the chance to overtake a non-atomic check.
        Thread.sleep(100)
        proceed.countDown()
        actor.join(5_000)
        starter.join(5_000)

        assertEquals(listOf("old action", "new session"), order)
    }
}
