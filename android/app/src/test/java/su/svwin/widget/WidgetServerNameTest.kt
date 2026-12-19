package su.svwin.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import su.svwin.data.LoadedSubscription
import su.svwin.data.SubscriptionOutbound
import su.svwin.data.SubscriptionState
import su.svwin.vpn.VpnStatus

class WidgetServerNameTest {

    @Test
    fun activeServerWinsWhileATunnelExists() {
        assertEquals(
            "active",
            widgetServerName(VpnStatus.CONNECTED, activeServer = "active", selectedServer = "selected"),
        )
        assertEquals(
            "active",
            widgetServerName(VpnStatus.CONNECTING, activeServer = "active", selectedServer = "selected"),
        )
        assertEquals(
            "active",
            widgetServerName(VpnStatus.CHECKING, activeServer = "active", selectedServer = "selected"),
        )
    }

    @Test
    fun selectionWinsWhenIdleOrFailed() {
        assertEquals(
            "selected",
            widgetServerName(VpnStatus.DISCONNECTED, activeServer = "stale", selectedServer = "selected"),
        )
        assertEquals(
            "selected",
            widgetServerName(VpnStatus.ERROR, activeServer = "stale", selectedServer = "selected"),
        )
    }

    @Test
    fun missingActiveServerFallsBackToSelection() {
        assertEquals("selected", widgetServerName(VpnStatus.CONNECTED, null, "selected"))
    }

    @Test
    fun staleActiveServerIsHiddenWhenIdle() {
        assertNull(widgetServerName(VpnStatus.DISCONNECTED, "stale", null))
        assertNull(widgetServerName(VpnStatus.DISCONNECTED, null, null))
    }

    @Test
    fun selectedServerUsesTheDisplayNameAndFallsBackToTheTag() {
        val named = SubscriptionOutbound(tag = "tag-1", protocol = "vless", name = "Amsterdam 1")
        val unnamed = SubscriptionOutbound(tag = "🇸🇪 Швеция", protocol = "vless", name = " ")
        fun state(selected: String?) = SubscriptionState(
            loaded = LoadedSubscription(outbounds = listOf(named, unnamed)),
            selectedTag = selected,
        )

        // The widget reads this from the already parsed process-wide state:
        // no Keystore decryption and no subscription parse per redraw.
        assertEquals("Amsterdam 1", selectedServerName(state("tag-1")))
        assertEquals("🇸🇪 Швеция", selectedServerName(state("🇸🇪 Швеция")))
        assertNull(selectedServerName(state("gone")))
        assertNull(selectedServerName(SubscriptionState()))
    }
}
