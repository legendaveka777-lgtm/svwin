package su.svwin.vpn

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InteractivityGateTest {

    @Test
    fun awaitingParksUntilTheScreenComesBack() = runTest {
        val gate = InteractivityGate(initial = false)
        var resumed = false
        val job = launch {
            gate.awaitInteractive()
            resumed = true
        }
        runCurrent()
        assertFalse("a screen-off gate must park the watchdog", resumed)

        gate.update(true)
        runCurrent()

        assertTrue(resumed)
        job.join()
    }

    @Test
    fun anInteractiveGateReturnsImmediately() = runTest {
        val gate = InteractivityGate()
        // No update, no timeout: when the screen is on this must not suspend.
        gate.awaitInteractive()
        assertTrue(gate.interactive.value)
    }

    @Test
    fun dozeParksItAgain() = runTest {
        val gate = InteractivityGate()
        gate.update(false)
        var resumed = false
        val job = launch {
            gate.awaitInteractive()
            resumed = true
        }
        runCurrent()
        assertFalse(resumed)
        gate.update(true)
        runCurrent()
        assertTrue(resumed)
        job.join()
    }
}
