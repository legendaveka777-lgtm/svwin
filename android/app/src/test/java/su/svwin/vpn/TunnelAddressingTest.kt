package su.svwin.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelAddressingTest {

    @Test
    fun ipv4OnlyModeHasNoIpv6AddressButStillCapturesIpv6() {
        val addressing = TunnelAddressing.forMode(ipv6 = false)

        assertNull("apps must get no IPv6 source address", addressing.ipv6Address)
        assertTrue(
            "::/0 must stay routed into the TUN or IPv6 would leak around the VPN",
            addressing.routes.contains(TunnelAddressing.Route("::", 0)),
        )
        assertTrue(addressing.routes.contains(TunnelAddressing.Route("0.0.0.0", 0)))
        assertEquals("10.0.0.2", addressing.ipv4Address)
        assertEquals("10.0.0.1", addressing.dns)
    }

    @Test
    fun ipv6ModeAnnouncesTheTunnelAddress() {
        val addressing = TunnelAddressing.forMode(ipv6 = true)

        assertEquals("fd00::2", addressing.ipv6Address)
        assertEquals(64, addressing.ipv6Prefix)
        assertTrue(addressing.routes.contains(TunnelAddressing.Route("::", 0)))
    }
}
