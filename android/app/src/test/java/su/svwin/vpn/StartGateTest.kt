package su.svwin.vpn

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartGateTest {

    @Test
    fun newerAttemptInvalidatesOlderOne() {
        val gate = StartGate()
        val first = gate.nextAttempt()
        val second = gate.nextAttempt()
        assertNull(gate.startIfCurrent(first) { error("stale attempt started") })
        assertEquals(true, gate.startIfCurrent(second) { true })
    }

    @Test
    fun cancelledAttemptNeverStarts() {
        val gate = StartGate()
        val attempt = gate.nextAttempt()
        val calls = CopyOnWriteArrayList<String>()
        gate.cancel { calls += "STOP" }
        assertNull(gate.startIfCurrent(attempt) { calls += "START"; true })
        assertEquals(listOf("STOP"), calls)
    }

    @Test
    fun startedAttemptIsStoppedAfterwards() {
        val gate = StartGate()
        val attempt = gate.nextAttempt()
        val calls = CopyOnWriteArrayList<String>()
        assertEquals(true, gate.startIfCurrent(attempt) { calls += "START"; true })
        gate.cancel { calls += "STOP" }
        assertEquals(listOf("START", "STOP"), calls)
    }

    /**
     * The counterexample: a disconnect between the generation check and the
     * service start must not leave START after STOP. Without the shared lock
     * the stop slips in while the start is still deciding and the order
     * becomes STOP, START.
     */
    @Test
    fun startNeverReachesTheServiceAfterTheStopOfTheSameTap() {
        val gate = StartGate()
        val attempt = gate.nextAttempt()
        val calls = CopyOnWriteArrayList<String>()
        val inStart = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val starter = Thread {
            gate.startIfCurrent(attempt) {
                inStart.countDown()
                proceed.await(5, TimeUnit.SECONDS)
                calls += "START"
                true
            }
        }
        starter.start()
        assertTrue(inStart.await(5, TimeUnit.SECONDS))
        val stopper = Thread { gate.cancel { calls += "STOP" } }
        stopper.start()
        // Give the stop the chance to overtake an unsynchronised start.
        Thread.sleep(100)
        proceed.countDown()
        starter.join(5000)
        stopper.join(5000)
        assertEquals(listOf("START", "STOP"), calls)
    }
}
