package su.svwin.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Whitelist classification used by auto selection, the server list and the
 * failover plan. The names are the real shapes of a provider subscription:
 * whitelist servers carry the white flag, normal ones do not.
 */
class ServerWhitelistTest {

    private fun server(
        tag: String,
        name: String? = null,
        raw: JSONObject? = null,
    ) = SubscriptionOutbound(tag = tag, protocol = "vless", raw = raw, name = name)

    @Test
    fun defaultMarkerFindsTheWhiteFlagInTheVisibleName() {
        val markers = ServerWhitelist.parse(ServerWhitelist.DEFAULT_MARKER)
        val whitelist = server("wl-ru", "🇷🇺🏳️ 1 - Россия 21.09/200.00 GB")
        val normal = server("de", "🇩🇪 Германия")

        assertTrue(ServerWhitelist.matches(whitelist, markers))
        assertFalse(ServerWhitelist.matches(normal, markers))
    }

    @Test
    fun flagWithoutTheVariationSelectorStillMatches() {
        // 🏳 is U+1F3F3 alone, 🏳️ is U+1F3F3 + U+FE0F: the same flag, and the
        // keyboard or a subscription may give either form.
        val plainFlag = server("wl", "🏳 Россия")
        val emojiFlag = server("wl2", "🏳️ Нидерланды")

        assertTrue(
            ServerWhitelist.matches(plainFlag, ServerWhitelist.parse("🏳️")),
        )
        assertTrue(
            ServerWhitelist.matches(emojiFlag, ServerWhitelist.parse("🏳")),
        )
    }

    @Test
    fun matchingIgnoresCase() {
        val markers = ServerWhitelist.parse("whitelist")

        assertTrue(
            ServerWhitelist.matches(server("a", "WHITELIST 1 - Германия"), markers),
        )
        assertTrue(ServerWhitelist.matches(server("b", "Whitelist Node"), markers))
        assertFalse(ServerWhitelist.matches(server("c", "Германия"), markers))
    }

    @Test
    fun severalMarkersAreSeparatedByCommas() {
        val markers = ServerWhitelist.parse(" белый список, whitelist , wl, ")

        assertEquals(listOf("белый список", "whitelist", "wl"), markers)
        assertTrue(ServerWhitelist.matches(server("a", "Сервер WL 2"), markers))
        assertTrue(ServerWhitelist.matches(server("b", "Белый список 1"), markers))
    }

    @Test
    fun aSymbolMarkerWorks() {
        val markers = ServerWhitelist.parse("★")

        assertTrue(ServerWhitelist.matches(server("a", "★ Москва"), markers))
        assertFalse(ServerWhitelist.matches(server("b", "Москва"), markers))
    }

    @Test
    fun theTagIsMatchedWhenThereIsNoDisplayName() {
        val markers = ServerWhitelist.parse("wl")

        assertTrue(ServerWhitelist.matches(server("WL-1"), markers))
    }

    @Test
    fun theRawOutboundJsonIsNeverSearched() {
        // The raw record carries addresses and secrets; a marker there must
        // not classify the server (the visible name says it is a normal one).
        val raw = JSONObject(
            """{"name":"🏳️ hidden","settings":{"vnext":[{"address":"wl.example.com","port":443}]}}""",
        )
        val server = server("normal", "🇩🇪 Германия", raw)

        assertFalse(
            ServerWhitelist.matches(server, ServerWhitelist.parse("🏳️")),
        )
    }

    @Test
    fun anEmptyMarkerClassifiesNothing() {
        val servers = listOf(server("a", "🏳️ Россия"), server("b", "Германия"))

        val pools = ServerWhitelist.split(servers, marker = " , ", lastResort = true)

        assertEquals(servers, pools.normal)
        assertTrue(pools.whitelist.isEmpty())
    }

    @Test
    fun theDisabledToggleKeepsEveryServerNormal() {
        val servers = listOf(server("a", "🏳️ Россия"), server("b", "Германия"))

        val pools = ServerWhitelist.split(servers, marker = "🏳️", lastResort = false)

        assertEquals(servers, pools.normal)
        assertTrue(pools.whitelist.isEmpty())
    }

    @Test
    fun splitKeepsTheSubscriptionOrderInsideEachPool() {
        val servers = listOf(
            server("n1", "🇩🇪 Германия"),
            server("w1", "🇷🇺🏳️ 1 - Россия"),
            server("n2", "🇵🇱 Польша | Gemini"),
            server("w2", "🇳🇱🏳️ 1.1 - Нидерланды"),
        )

        val pools = ServerWhitelist.split(servers, "🏳️", lastResort = true)

        assertEquals(listOf("n1", "n2"), pools.normal.map { it.tag })
        assertEquals(listOf("w1", "w2"), pools.whitelist.map { it.tag })
    }

    @Test
    fun settingsDriveTheSplitAndTheMarkers() {
        val servers = listOf(server("n", "Германия"), server("w", "🏳️ Россия"))

        val on = AppSettings(whitelistMarker = "🏳️", whitelistLastResort = true)
        assertEquals(listOf("w"), on.whitelistPools(servers).whitelist.map { it.tag })
        // Markers are returned normalized: 🏳️ keeps no presentation selector.
        assertEquals(listOf("🏳"), on.whitelistMarkers())

        val off = on.copy(whitelistLastResort = false)
        assertTrue(off.whitelistPools(servers).whitelist.isEmpty())
        assertTrue(off.lastResortMarkers().isEmpty())
        // The marker still classifies for the list badges when the auto
        // policy is off: the switch only changes auto selection.
        assertEquals(listOf("🏳"), off.whitelistMarkers())
    }
}
