package su.svwin.ui.servers

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import su.svwin.data.ServerOrder
import su.svwin.data.SubscriptionOutbound

class ServerListModelTest {

    private val a = SubscriptionOutbound("A", "vless", JSONObject("""{"tag":"A"}"""))
    private val b = SubscriptionOutbound("B", "trojan", JSONObject("""{"tag":"B"}"""))
    private val c = SubscriptionOutbound("C", "shadowsocks", JSONObject("""{"tag":"C"}"""))
    private val pings = mapOf(
        "A" to PingState.Ok(120),
        "B" to PingState.Ok(30),
        "C" to PingState.Failed(PingFailure.TIMEOUT),
    )

    @Test
    fun sortsByPingAscendingAndUnknownLast() {
        val sorted = sortServersByPing(listOf(c, a, b), pings)

        assertEquals(listOf("B", "A", "C"), sorted.map { it.tag })
    }

    @Test
    fun sortsByServerRttNotByTunnelLatency() {
        // A has the worse through-tunnel number (200 vs 50) but the better
        // server RTT (10 vs 40): the stable number decides.
        val dual = mapOf(
            "A" to PingState.Ok(200, tcpMs = 10),
            "B" to PingState.Ok(50, tcpMs = 40),
        )

        val sorted = sortServersByPing(listOf(b, a), dual)

        assertEquals(listOf("A", "B"), sorted.map { it.tag })
    }

    @Test
    fun equalRttPrefersTheRealAnswerOverATcpOnlyFallback() {
        val states = mapOf(
            "A" to PingState.Ok(200, tcpMs = 30),
            "B" to PingState.Ok(30, realFailure = PingFailure.TIMEOUT),
        )

        val sorted = sortServersByPing(listOf(b, a), states)

        assertEquals(listOf("A", "B"), sorted.map { it.tag })
    }

    @Test
    fun aRealAnswerOutranksAFasterTcpOnlyOne() {
        // Real-first: B's TCP handshake answered in 30 ms, but only A got a
        // through-tunnel answer, so A ranks first despite the worse RTT.
        val states = mapOf(
            "A" to PingState.Ok(200, tcpMs = 90),
            "B" to PingState.Ok(30, realFailure = PingFailure.TIMEOUT),
        )

        assertEquals(listOf("A", "B"), sortServersByPing(listOf(a, b), states).map { it.tag })
    }

    @Test
    fun equalRatingKeepsTheInputOrder() {
        val states = mapOf("A" to PingState.Ok(50), "B" to PingState.Ok(50))

        assertEquals(listOf("B", "A"), sortServersByPing(listOf(b, a), states).map { it.tag })
        assertEquals(listOf("A", "B"), sortServersByPing(listOf(a, b), states).map { it.tag })
    }

    @Test
    fun okStateSplitsServerRttAndTunnelLatency() {
        val dual = PingState.Ok(969, tcpMs = 83)
        assertEquals(83L, dual.rttMs)
        assertEquals(969L, dual.tunnelMs)

        val tcpOnly = PingState.Ok(42, realFailure = PingFailure.TIMEOUT)
        assertEquals(42L, tcpOnly.rttMs)
        assertNull(tcpOnly.tunnelMs)

        // No TCP baseline: the real number is all we have, for both.
        val realOnly = PingState.Ok(120)
        assertEquals(120L, realOnly.rttMs)
        assertEquals(120L, realOnly.tunnelMs)
    }

    @Test
    fun tcpOnlyAnswerIsNeverLabelledAsReal() {
        assertEquals(PingChipLabel.TCP_ONLY, pingChipLabel(pingStateFromNative(42)))
        assertEquals(
            PingChipLabel.TCP_ONLY,
            pingChipLabel(PingState.Ok(30, realFailure = PingFailure.TIMEOUT)),
        )
        assertEquals(PingChipLabel.REAL, pingChipLabel(PingState.Ok(120)))
        assertEquals(
            PingChipLabel.REAL_WITH_TCP,
            pingChipLabel(PingState.Ok(120, tcpMs = 40)),
        )
    }

    @Test
    fun equalNamesWithDifferentEndpointsGetDifferentPingKeys() {
        val one = SubscriptionOutbound(
            "🇨🇦 Канада",
            "vless",
            JSONObject("""{"settings":{"vnext":[{"address":"a.example.com","port":443}]}}"""),
        )
        val two = SubscriptionOutbound(
            "🇨🇦 Канада",
            "vless",
            JSONObject("""{"settings":{"vnext":[{"address":"b.example.com","port":443}]}}"""),
        )
        val pings = mapOf(
            pingKey(one) to PingState.Ok(40),
            pingKey(two) to PingState.Failed(PingFailure.TIMEOUT),
        )

        assertNotEquals(pingKey(one), pingKey(two))
        assertEquals(PingState.Ok(40), pingStateFor(one, pings))
        assertEquals(PingState.Failed(PingFailure.TIMEOUT), pingStateFor(two, pings))
    }

    @Test
    fun lazyKeysStayWithTheSameServerAfterReordering() {
        val one = SubscriptionOutbound(
            "Канада",
            "vless",
            JSONObject("""{"settings":{"vnext":[{"address":"a.example.com","port":443}]}}"""),
        )
        val two = SubscriptionOutbound(
            "Канада",
            "vless",
            JSONObject("""{"settings":{"vnext":[{"address":"b.example.com","port":443}]}}"""),
        )

        fun keys(list: List<SubscriptionOutbound>) =
            keyedServers(list).associate { it.outbound.raw.toString() to it.key }

        assertEquals(keys(listOf(one, two)), keys(listOf(two, one)))
    }

    @Test
    fun filtersOnlyAvailableServers() {
        val available = filterAvailableServers(listOf(a, b, c), pings)

        assertEquals(listOf("A", "B"), available.map { it.tag })
    }

    @Test
    fun filterKeepsServersStillBeingChecked() {
        val checking = SubscriptionOutbound("D", "vless", JSONObject("""{"tag":"D"}"""))
        val withChecking = pings + ("D" to PingState.Checking)

        val available = filterAvailableServers(listOf(a, c, checking), withChecking)

        assertEquals(listOf("A", "D"), available.map { it.tag })
    }

    @Test
    fun filterKeepsATcpOnlyAnswerButDropsAFailure() {
        // "Available" means the server answered at all: a real answer or the
        // TCP baseline (the outbound may still work - WireGuard cannot be
        // real-probed). An outright failure is hidden.
        val states = mapOf(
            "A" to PingState.Ok(10, realFailure = PingFailure.TIMEOUT),
            "B" to PingState.Failed(PingFailure.TIMEOUT),
        )

        assertEquals(listOf("A"), filterAvailableServers(listOf(a, b), states).map { it.tag })
    }

    @Test
    fun keysAreIndexFreeAndDisambiguateDuplicateTags() {
        val keys = keyedServers(listOf(a, a, b)).map { it.key }

        assertEquals(listOf("A#0", "A#1", "B#0"), keys)
    }

    @Test
    fun visibleAppliesFilterThenSort() {
        val visible = visibleServers(
            servers = listOf(c, a, b),
            pings = pings,
            onlyAvailable = true,
            sortByPing = true,
        )

        assertEquals(listOf("B", "A"), visible.map { it.tag })
    }

    @Test
    fun blankSearchKeepsEveryServer() {
        assertEquals(listOf(a, b, c), searchServers(listOf(a, b, c), "   "))
    }

    @Test
    fun searchMatchesNameProtocolAndTagIgnoringCase() {
        assertEquals(listOf("A"), searchServers(listOf(a, b, c), "vless").map { it.tag })
        assertEquals(listOf("B"), searchServers(listOf(a, b, c), "TROJ").map { it.tag })
        assertEquals(listOf("C"), searchServers(listOf(a, b, c), "c").map { it.tag })
    }

    @Test
    fun searchMatchesCountryNameInsideDisplayName() {
        val canada = SubscriptionOutbound(
            "🇨🇦 Канада",
            "vless",
            JSONObject("""{"settings":{"vnext":[{"address":"ca.example.com","port":443}]}}"""),
        )

        assertEquals(listOf(canada), searchServers(listOf(a, canada), "канада"))
    }

    @Test
    fun searchReturnsEmptyWhenNothingMatches() {
        assertEquals(emptyList<SubscriptionOutbound>(), searchServers(listOf(a, b), "нет-такого"))
    }

    @Test
    fun buildsGroupsAndSkipsEmptyOnes() {
        val groups = ServerGroups.build(
            listOf(
                "Sub" to listOf(a),
                null to emptyList(),
                null to listOf(b),
            ),
        )

        assertEquals(2, groups.size)
        assertEquals("Sub", groups[0].title)
        assertNull(groups[1].title)
        assertEquals("", groups[1].key)
    }

    @Test
    fun blankTitlesArePlaceholdersNotNames() {
        assertNull(subscriptionTitle(null))
        assertNull(subscriptionTitle("   "))
        assertEquals("Sub", subscriptionTitle("  Sub  "))
    }

    @Test
    fun togglesGroupCollapseBothWays() {
        val collapsed = toggleCollapsed(emptySet(), "Sub")

        assertEquals(setOf("Sub"), collapsed)
        assertEquals(emptySet<String>(), toggleCollapsed(collapsed, "Sub"))
    }

    @Test
    fun pingOrderKeepsTheSelectedServerFirstAndSortsTheRest() {
        val ordered = orderFailoverServers(listOf(c, a, b), ServerOrder.PING, pings)

        // C is the selected server: it stays first even though it has no latency.
        assertEquals(listOf("C", "B", "A"), ordered.map { it.tag })
    }

    @Test
    fun listOrderIsUntouched() {
        val servers = listOf(c, a, b)

        assertEquals(servers, orderFailoverServers(servers, ServerOrder.LIST, pings))
    }

    @Test
    fun unmeasuredServersKeepTheirRelativeOrderAfterMeasuredOnes() {
        val states = mapOf(
            "B" to PingState.Ok(30),
            "C" to PingState.Checking,
        )

        val ordered = orderFailoverServers(listOf(a, b, c), ServerOrder.PING, states)

        assertEquals(listOf("A", "B", "C"), ordered.map { it.tag })
    }

    @Test
    fun pingSortKeepsWhitelistServersAfterNormalOnes() {
        val normal = SubscriptionOutbound("normal", "vless", null, "🇩🇪 Германия")
        val whitelist = SubscriptionOutbound("wl", "vless", null, "🇷🇺🏳️ 1 - Россия")
        val states = mapOf(
            "normal" to PingState.Ok(300),
            "wl" to PingState.Ok(10),
        )

        // The whitelist server has the better ping but is kept last: its limit
        // must not be spent just because sorting floats it to the top.
        assertEquals(
            listOf("normal", "wl"),
            sortServersByPing(listOf(whitelist, normal), states, listOf("🏳️")).map { it.tag },
        )
        // Without markers the old ranking applies (faster first).
        assertEquals(
            listOf("wl", "normal"),
            sortServersByPing(listOf(whitelist, normal), states).map { it.tag },
        )
    }

    @Test
    fun visiblePassesTheWhitelistMarkersToThePingSort() {
        val normal = SubscriptionOutbound("normal", "vless", null, "Германия")
        val whitelist = SubscriptionOutbound("wl", "vless", null, "🏳️ Россия")
        val states = mapOf(
            "normal" to PingState.Ok(200),
            "wl" to PingState.Ok(5),
        )

        val visible = visibleServers(
            servers = listOf(whitelist, normal),
            pings = states,
            onlyAvailable = false,
            sortByPing = true,
            whitelistMarkers = listOf("🏳️"),
        )

        assertEquals(listOf("normal", "wl"), visible.map { it.tag })
    }
}
