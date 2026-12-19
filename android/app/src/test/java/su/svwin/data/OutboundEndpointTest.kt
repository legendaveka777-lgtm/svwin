package su.svwin.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OutboundEndpointTest {

    private fun raw(json: String) = JSONObject(json)

    @Test
    fun readsVlessVnextEndpoint() {
        val raw = raw(
            """{"protocol":"vless","settings":{"vnext":[{"address":"de.example.com","port":443}]}}""",
        )

        assertEquals("de.example.com:443", OutboundEndpoint.format(raw))
    }

    @Test
    fun readsShadowsocksServerEndpoint() {
        val raw = raw("""{"settings":{"servers":[{"address":"1.2.3.4","port":8388}]}}""")

        assertEquals("1.2.3.4:8388", OutboundEndpoint.format(raw))
    }

    @Test
    fun readsWireguardPeerEndpoint() {
        val raw = raw("""{"settings":{"peers":[{"endpoint":"wg.example.com:51820"}]}}""")

        assertEquals("wg.example.com:51820", OutboundEndpoint.format(raw))
    }

    @Test
    fun bracketsIpv6Hosts() {
        val raw = raw("""{"settings":{"servers":[{"address":"::1","port":443}]}}""")

        assertEquals("[::1]:443", OutboundEndpoint.format(raw))
    }

    @Test
    fun returnsNullWithoutEndpoint() {
        assertNull(OutboundEndpoint.format(null))
        assertNull(OutboundEndpoint.format(raw("""{"protocol":"direct","settings":{}}""")))
    }

    @Test
    fun extractsHostPortForPing() {
        val raw = raw("""{"settings":{"vnext":[{"address":"de.example.com","port":443}]}}""")

        assertEquals(HostPort("de.example.com", 443), OutboundEndpoint.hostPort(raw))
    }

    @Test
    fun splitsWireguardEndpointIntoHostAndPort() {
        val raw = raw("""{"settings":{"peers":[{"endpoint":"wg.example.com:51820"}]}}""")

        assertEquals(HostPort("wg.example.com", 51820), OutboundEndpoint.hostPort(raw))
    }

    @Test
    fun parsesBracketedIpv6Endpoint() {
        assertEquals(HostPort("::1", 443), parseEndpoint("[::1]:443"))
        assertEquals(HostPort("::1", 0), parseEndpoint("::1"))
    }

    @Test
    fun hostPortIsNullWithoutAddress() {
        assertNull(OutboundEndpoint.hostPort(null))
        assertNull(OutboundEndpoint.hostPort(raw("""{"protocol":"direct","settings":{}}""")))
    }
}
