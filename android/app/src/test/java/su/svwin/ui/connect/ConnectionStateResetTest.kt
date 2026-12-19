package su.svwin.ui.connect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.LoadedSubscription
import su.svwin.data.SubscriptionState
import su.svwin.vpn.VpnStatus

class ConnectionStateResetTest {

    private fun state(url: String = "https://panel.example/sub", updatedAt: Long = 1L) =
        SubscriptionState(
            url = url,
            loaded = LoadedSubscription(identity = "identity"),
            updatedAt = updatedAt,
        )

    @Test
    fun keyChangesWhenTheSubscriptionUrlChanges() {
        assertNotEquals(
            connectionSubscriptionKey(state(url = "https://a")),
            connectionSubscriptionKey(state(url = "https://b")),
        )
    }

    @Test
    fun keyChangesWhenTheSavedDocumentIsRefreshed() {
        assertNotEquals(
            connectionSubscriptionKey(state(updatedAt = 1L)),
            connectionSubscriptionKey(state(updatedAt = 2L)),
        )
    }

    @Test
    fun keyIsStableForTheSameSavedSubscription() {
        assertEquals(
            connectionSubscriptionKey(state()),
            connectionSubscriptionKey(state()),
        )
    }

    @Test
    fun firstEmissionNeverResets() {
        assertFalse(
            shouldResetConnectionState(null, connectionSubscriptionKey(state()), VpnStatus.ERROR),
        )
    }

    @Test
    fun changedSubscriptionResetsAStaleError() {
        assertTrue(
            shouldResetConnectionState("old", "new", VpnStatus.ERROR),
        )
        assertTrue(
            shouldResetConnectionState("old", "new", VpnStatus.DISCONNECTED),
        )
    }

    @Test
    fun liveAttemptAndConnectedTunnelKeepTheirState() {
        assertFalse(shouldResetConnectionState("old", "new", VpnStatus.CONNECTING))
        assertFalse(shouldResetConnectionState("old", "new", VpnStatus.CHECKING))
        assertFalse(shouldResetConnectionState("old", "new", VpnStatus.CONNECTED))
    }

    @Test
    fun onlyIdleStatusesAllowAReset() {
        assertTrue(canResetConnectionState(VpnStatus.DISCONNECTED))
        assertTrue(canResetConnectionState(VpnStatus.ERROR))
        assertFalse(canResetConnectionState(VpnStatus.CONNECTING))
        assertFalse(canResetConnectionState(VpnStatus.CHECKING))
        assertFalse(canResetConnectionState(VpnStatus.CONNECTED))
    }

    @Test
    fun dismissingAnErrorReturnsToDisconnected() {
        assertEquals(VpnStatus.DISCONNECTED, statusAfterErrorDismiss(VpnStatus.ERROR))
        assertEquals(VpnStatus.CONNECTED, statusAfterErrorDismiss(VpnStatus.CONNECTED))
    }
}
