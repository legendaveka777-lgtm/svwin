package su.svwin.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.R

class VpnQuickControlsTest {

    @Test
    fun toggleStopsEveryLiveOrPendingTunnel() {
        assertEquals(VpnToggle.DISCONNECT, vpnToggle(VpnStatus.CONNECTED))
        assertEquals(VpnToggle.DISCONNECT, vpnToggle(VpnStatus.CONNECTING))
        assertEquals(VpnToggle.DISCONNECT, vpnToggle(VpnStatus.CHECKING))
    }

    @Test
    fun toggleStartsFromIdleAndError() {
        assertEquals(VpnToggle.CONNECT, vpnToggle(VpnStatus.DISCONNECTED))
        assertEquals(VpnToggle.CONNECT, vpnToggle(VpnStatus.ERROR))
    }

    @Test
    fun tileClickRequestsPermissionOnlyWhenStarting() {
        assertEquals(TileClick.REQUEST_PERMISSION, tileClick(VpnStatus.DISCONNECTED, true))
        assertEquals(TileClick.REQUEST_PERMISSION, tileClick(VpnStatus.ERROR, true))
        assertEquals(TileClick.CONNECT, tileClick(VpnStatus.DISCONNECTED, false))
        assertEquals(TileClick.CONNECT, tileClick(VpnStatus.ERROR, false))
    }

    @Test
    fun tileClickAlwaysStopsALiveTunnelEvenWithoutPermission() {
        assertEquals(TileClick.DISCONNECT, tileClick(VpnStatus.CONNECTED, false))
        assertEquals(TileClick.DISCONNECT, tileClick(VpnStatus.CONNECTING, true))
        assertEquals(TileClick.DISCONNECT, tileClick(VpnStatus.CHECKING, true))
    }

    @Test
    fun tileConsentIgnoresIntentsFromOtherEntryPoints() {
        // Ordinary launches and deep links must never start a connection:
        // only the tile's own extra completes a consent+connect request.
        assertEquals(TileConsentAction.NONE, tileConsentAction(false, true))
        assertEquals(TileConsentAction.NONE, tileConsentAction(false, false))
    }

    @Test
    fun tileConsentAsksForPermissionOnlyWhenPrepareStillNeeded() {
        assertEquals(
            TileConsentAction.REQUEST_PERMISSION,
            tileConsentAction(true, prepareNeeded = true),
        )
        // Consent granted between the tile tap and the activity start:
        // connect now instead of showing a dialog that can never appear.
        assertEquals(
            TileConsentAction.CONNECT_NOW,
            tileConsentAction(true, prepareNeeded = false),
        )
    }

    @Test
    fun tileVisualMarksLiveAndPendingStatesActive() {
        assertTrue(tileVisual(VpnStatus.CONNECTED).active)
        assertTrue(tileVisual(VpnStatus.CONNECTING).active)
        assertTrue(tileVisual(VpnStatus.CHECKING).active)
        assertFalse(tileVisual(VpnStatus.DISCONNECTED).active)
        assertFalse(tileVisual(VpnStatus.ERROR).active)
    }

    @Test
    fun tileVisualUsesDistinctIconsForOffErrorAndOn() {
        val off = tileVisual(VpnStatus.DISCONNECTED).icon
        val error = tileVisual(VpnStatus.ERROR).icon
        val on = tileVisual(VpnStatus.CONNECTED).icon
        assertEquals(R.drawable.ic_vpn_off, off)
        assertEquals(R.drawable.ic_vpn_error, error)
        assertEquals(R.drawable.ic_vpn, on)
        assertNotEquals(off, error)
    }

    @Test
    fun tileVisualSubtitleMatchesStatus() {
        assertEquals(R.string.status_disconnected, tileVisual(VpnStatus.DISCONNECTED).subtitle)
        assertEquals(R.string.status_connecting, tileVisual(VpnStatus.CONNECTING).subtitle)
        assertEquals(R.string.status_checking, tileVisual(VpnStatus.CHECKING).subtitle)
        assertEquals(R.string.status_connected, tileVisual(VpnStatus.CONNECTED).subtitle)
        assertEquals(R.string.status_error, tileVisual(VpnStatus.ERROR).subtitle)
    }

    @Test
    fun widgetToggleLabelFollowsStatus() {
        assertEquals(R.string.connect_action_connect, widgetVisual(VpnStatus.DISCONNECTED).actionLabel)
        assertEquals(R.string.connect_action_cancel, widgetVisual(VpnStatus.CONNECTING).actionLabel)
        assertEquals(R.string.connect_action_cancel, widgetVisual(VpnStatus.CHECKING).actionLabel)
        assertEquals(R.string.connect_action_disconnect, widgetVisual(VpnStatus.CONNECTED).actionLabel)
        assertEquals(R.string.connect_action_retry, widgetVisual(VpnStatus.ERROR).actionLabel)
    }

    @Test
    fun widgetActionMatchesToggle() {
        VpnStatus.entries.forEach { status ->
            assertEquals(vpnToggle(status), widgetVisual(status).action)
        }
    }

    @Test
    fun statusColorsAreDistinctPerState() {
        val connected = statusColor(VpnStatus.CONNECTED)
        val pending = statusColor(VpnStatus.CONNECTING)
        val error = statusColor(VpnStatus.ERROR)
        val off = statusColor(VpnStatus.DISCONNECTED)
        assertEquals(setOf(connected, pending, error, off).size, 4)
        assertEquals(pending, statusColor(VpnStatus.CHECKING))
    }
}
