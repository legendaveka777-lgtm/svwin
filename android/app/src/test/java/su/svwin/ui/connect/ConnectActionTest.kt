package su.svwin.ui.connect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import su.svwin.vpn.VpnStatus

class ConnectActionTest {

    @Test
    fun mapsEveryStatusToItsButtonAction() {
        assertEquals(ConnectAction.CONNECT, connectAction(VpnStatus.DISCONNECTED))
        assertEquals(ConnectAction.CANCEL, connectAction(VpnStatus.CONNECTING))
        assertEquals(ConnectAction.CANCEL, connectAction(VpnStatus.CHECKING))
        assertEquals(ConnectAction.DISCONNECT, connectAction(VpnStatus.CONNECTED))
        assertEquals(ConnectAction.RETRY, connectAction(VpnStatus.ERROR))
    }

    @Test
    fun everyActionHasADistinctLabel() {
        val labels = ConnectAction.entries.map { connectActionLabelRes(it) }
        labels.forEach { assertNotEquals(0, it) }
        assertEquals(ConnectAction.entries.size, labels.toSet().size)
    }
}
