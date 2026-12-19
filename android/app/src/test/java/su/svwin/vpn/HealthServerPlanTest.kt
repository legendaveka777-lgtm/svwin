package su.svwin.vpn

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.ServerOrder
import su.svwin.data.SubscriptionOutbound

class HealthServerPlanTest {

    private val a = HealthServer(tag = "A", name = "Нидерланды 1", config = """{"api_version":1}""")
    private val b = HealthServer(tag = "B", name = null, config = """{"api_version":1}""")

    private fun outbound(tag: String, raw: Boolean = true) = SubscriptionOutbound(
        tag = tag,
        protocol = "vless",
        raw = if (raw) JSONObject().put("tag", tag) else null,
    )

    @Test
    fun encodeDecodeRoundTripKeepsOrderAndNames() {
        val decoded = HealthServer.decode(HealthServer.encode(listOf(a, b)))

        assertEquals(listOf(a, b), decoded)
        assertEquals("B", decoded[1].displayName)
    }

    @Test
    fun decodeSkipsMalformedEntries() {
        val raw = """[
            {"tag":"A","config":"{}"},
            {"tag":"","config":"{}"},
            {"tag":"C"},
            {"config":"{}"},
            {"tag":"D","name":"","config":"{}"}
        ]"""

        val decoded = HealthServer.decode(raw)

        assertEquals(listOf("A", "D"), decoded.map { it.tag })
        assertEquals(null, decoded[1].name)
    }

    @Test
    fun decodeToleratesGarbage() {
        assertTrue(HealthServer.decode(null).isEmpty())
        assertTrue(HealthServer.decode("").isEmpty())
        assertTrue(HealthServer.decode("not json").isEmpty())
        assertTrue(HealthServer.decode("""{"tag":"A"}""").isEmpty())
    }

    @Test
    fun failoverCandidatesKeepTheSelectedServerFirst() {
        val selected = outbound("B")
        val all = listOf(outbound("A"), selected, outbound("C", raw = false), outbound("D"))

        assertEquals(listOf("B", "A", "D"), failoverCandidates(selected, all).map { it.tag })
    }

    @Test
    fun failoverCandidatesAreCapped() {
        val selected = outbound("A")
        val all = (1..10).map { outbound("s$it") }

        assertEquals(3, failoverCandidates(selected, all, max = 3).size)
    }

    @Test
    fun failoverCandidatesOfALoneServerContainOnlyIt() {
        val selected = outbound("A")

        assertEquals(listOf("A"), failoverCandidates(selected, listOf(selected)).map { it.tag })
    }

    @Test
    fun failoverPlanKeepsWhitelistServersAfterNormalOnes() {
        val selected = outbound("S")
        val all = listOf(
            outbound("N1"),
            outbound("WL-1"),
            outbound("N2"),
            outbound("WL-2"),
        )
        val candidates = failoverCandidates(selected, all)

        val ordered = orderFailoverPlan(candidates, ServerOrder.LIST, listOf("wl")) { null }

        // Selected first, then every normal server, the whitelist only after.
        assertEquals(
            listOf("S", "N1", "N2", "WL-1", "WL-2"),
            ordered.map { it.tag },
        )
    }

    @Test
    fun pingOrderSortsInsideTheGroupsButNeverLiftsTheWhitelist() {
        val selected = outbound("S")
        val all = listOf(outbound("N-slow"), outbound("WL-fast"), outbound("N-fast"))
        val candidates = failoverCandidates(selected, all)
        val ping = mapOf("N-slow" to 300L, "WL-fast" to 10L, "N-fast" to 50L)

        val ordered = orderFailoverPlan(candidates, ServerOrder.PING, listOf("wl")) {
            ping[it.tag]
        }

        assertEquals(listOf("S", "N-fast", "N-slow", "WL-fast"), ordered.map { it.tag })
    }

    @Test
    fun emptyMarkersKeepTheOldFailoverOrder() {
        val selected = outbound("S")
        val all = listOf(outbound("WL-1"), outbound("N1"))
        val candidates = failoverCandidates(selected, all)

        val ordered = orderFailoverPlan(candidates, ServerOrder.LIST, emptyList()) { null }

        assertEquals(listOf("S", "WL-1", "N1"), ordered.map { it.tag })
    }

    @Test
    fun banditOrderReordersInsideGroupsButNeverLiftsTheWhitelist() {
        val selected = outbound("S")
        val all = listOf(
            outbound("N1"),
            outbound("WL-1"),
            outbound("N2"),
            outbound("WL-2"),
        )
        val candidates = failoverCandidates(selected, all)

        val ordered = orderFailoverPlan(
            candidates = candidates,
            order = ServerOrder.LIST,
            whitelistMarkers = listOf("wl"),
            pingMsFor = { null },
            // The bandit prefers a whitelist server over everything: the
            // selected server and the whitelist grouping still win.
            banditOrder = listOf("WL-2", "S", "N2", "WL-1", "N1"),
        )

        assertEquals(listOf("S", "N2", "N1", "WL-2", "WL-1"), ordered.map { it.tag })
    }

    @Test
    fun banditOrderKeepsPingOrderForUnrankedServers() {
        val selected = outbound("S")
        val all = listOf(outbound("N-slow"), outbound("N-fast"), outbound("N-mid"))
        val candidates = failoverCandidates(selected, all)
        val ping = mapOf("N-slow" to 300L, "N-fast" to 10L, "N-mid" to 50L)

        val ordered = orderFailoverPlan(
            candidates = candidates,
            order = ServerOrder.PING,
            whitelistMarkers = emptyList(),
            pingMsFor = { ping[it.tag] },
            banditOrder = listOf("N-slow"),
        )

        // N-slow is ranked first by the bandit, the unranked keep ping order.
        assertEquals(listOf("S", "N-slow", "N-fast", "N-mid"), ordered.map { it.tag })
    }
}
