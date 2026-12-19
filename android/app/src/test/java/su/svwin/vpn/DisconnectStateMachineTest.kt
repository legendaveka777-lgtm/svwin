package su.svwin.vpn

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DisconnectStateMachineTest {

    private val status = MutableStateFlow(VpnStatus.CONNECTED)
    private val error = MutableStateFlow<String?>(null)

    private fun machine(sendStop: () -> Unit = {}) = DisconnectStateMachine(
        status = status,
        error = error,
        sendStop = sendStop,
        timeoutMessage = "stop timeout",
    )

    @Test
    fun staysConnectedUntilTheServiceConfirms() = runTest {
        val machine = machine()

        machine.requestStop(this)

        assertEquals(VpnStatus.CONNECTED, status.value)
        assertNull(error.value)

        // Only the service may publish the stopped state.
        status.value = VpnStatus.DISCONNECTED
        advanceUntilIdle()

        assertEquals(VpnStatus.DISCONNECTED, status.value)
        assertNull(error.value)
    }

    @Test
    fun timeoutKeepsTheLastKnownStatusAndReportsAnError() = runTest {
        val machine = machine()

        machine.requestStop(this, timeoutMs = 1_000)
        advanceUntilIdle()

        assertEquals(VpnStatus.CONNECTED, status.value)
        assertEquals("stop timeout", error.value)
    }

    @Test
    fun undeliverableStopIsReportedNotSwallowed() = runTest {
        val machine = machine(sendStop = { throw IllegalStateException("service unavailable") })

        machine.requestStop(this)

        assertEquals(VpnStatus.CONNECTED, status.value)
        assertEquals("service unavailable", error.value)
    }

    @Test
    fun serviceErrorIsNotOverwrittenByTheTimeout() = runTest {
        val machine = machine()

        machine.requestStop(this, timeoutMs = 1_000)
        error.value = "VPN permission revoked"
        advanceUntilIdle()

        assertEquals("VPN permission revoked", error.value)
    }

    @Test
    fun newRequestClearsThePreviousError() = runTest {
        error.value = "old failure"
        val machine = machine()

        machine.requestStop(this)

        assertNull(error.value)
        advanceUntilIdle()
    }
}
