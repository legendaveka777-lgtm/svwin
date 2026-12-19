package su.svwin.ui.servers

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import su.svwin.data.SubscriptionOutbound

class ServerDisplayParserTest {

    @Test
    fun parsesEmojiFlagAndStripsItFromName() {
        val display = ServerDisplayParser.parse("🇳🇱 Amsterdam 1", "vless", null)

        assertEquals("🇳🇱", display.flag)
        assertEquals("Amsterdam 1", display.name)
        assertEquals("VLESS", display.protocol)
    }

    @Test
    fun prefersRawNameOverTag() {
        val raw = JSONObject("""{"name":"Germany Frankfurt"}""")

        val display = ServerDisplayParser.parse("DE-1", "trojan", raw)

        assertEquals("Germany Frankfurt", display.name)
        assertEquals("🇩🇪", display.flag)
    }

    @Test
    fun derivesFlagFromUppercaseIsoToken() {
        val display = ServerDisplayParser.parse("US-New York", "vmess", null)

        assertEquals("🇺🇸", display.flag)
    }

    @Test
    fun ignoresLowercaseWordThatLooksLikeIsoCode() {
        // "in" is an English word here, not India.
        val display = ServerDisplayParser.parse("Fast in Europe", "shadowsocks", null)

        assertNull(display.flag)
        assertEquals("Fast in Europe", display.name)
    }

    @Test
    fun fallsBackToTagWhenRawNameIsBlank() {
        val display = ServerDisplayParser.parse("Node A", "vless", JSONObject("""{"name":"  "}"""))

        assertEquals("Node A", display.name)
    }

    @Test
    fun prefersModelNameOverRawName() {
        val outbound = SubscriptionOutbound(
            tag = "DE-1",
            protocol = "vless",
            raw = JSONObject("""{"name":"Raw name"}"""),
            name = "Germany 1",
        )

        val display = ServerDisplayParser.parse(outbound)

        assertEquals("Germany 1", display.name)
        assertEquals("🇩🇪", display.flag)
    }

    @Test
    fun flagForNormalizesUkToGb() {
        assertEquals("🇬🇧", CountryFlags.flagFor("UK"))
    }
}
