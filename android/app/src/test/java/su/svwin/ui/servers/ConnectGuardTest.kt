package su.svwin.ui.servers

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.SubscriptionOutbound
import su.svwin.vpn.VpnStatus

class ConnectGuardTest {

    private val usable = SubscriptionOutbound("A", "vless", JSONObject("""{"tag":"A"}"""))
    private val shareLink = SubscriptionOutbound("B", "vless", null)

    @Test
    fun disabledWithoutSelection() {
        val guard = connectGuard(null, VpnStatus.DISCONNECTED)

        assertFalse(guard.enabled)
        assertEquals(ConnectBlockReason.NO_SERVER, guard.block)
    }

    @Test
    fun disabledForShareLinkServer() {
        val guard = connectGuard(shareLink, VpnStatus.DISCONNECTED)

        assertFalse(guard.enabled)
        assertEquals(ConnectBlockReason.UNSUPPORTED_SERVER, guard.block)
    }

    @Test
    fun disabledWhileConnecting() {
        val guard = connectGuard(usable, VpnStatus.CONNECTING)

        assertFalse(guard.enabled)
        assertEquals(ConnectBlockReason.CONNECTING, guard.block)
    }

    @Test
    fun disabledWhileHealthChecking() {
        val guard = connectGuard(usable, VpnStatus.CHECKING)

        assertFalse(guard.enabled)
        assertEquals(ConnectBlockReason.CONNECTING, guard.block)
    }

    @Test
    fun enabledWithUsableServer() {
        assertTrue(connectGuard(usable, VpnStatus.DISCONNECTED).enabled)
    }

    @Test
    fun errorStateStaysRetryable() {
        assertTrue(connectGuard(usable, VpnStatus.ERROR).enabled)
    }

    @Test
    fun connectedStateIsNotConnectable() {
        val guard = connectGuard(usable, VpnStatus.CONNECTED)

        assertFalse(guard.enabled)
        assertEquals(ConnectBlockReason.ALREADY_CONNECTED, guard.block)
    }

    @Test
    fun connectedStateIsNotConnectableWithoutSelection() {
        assertFalse(connectGuard(null, VpnStatus.CONNECTED).enabled)
    }
}
