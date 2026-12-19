package su.svwin.config

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.AppSettings
import su.svwin.data.DnsQueryStrategy
import su.svwin.data.HwidMode
import su.svwin.data.SubscriptionOutbound

class ConfigJsonServerTest {

    private val raw = JSONObject(
        """{"tag":"old","protocol":"vless","settings":{"vnext":[{"address":"de.example.com","port":443}]}}""",
    )

    private val outbound = SubscriptionOutbound("DE-1", "vless", raw)

    @Test
    fun selectedOutboundIsTheOnlyOutboundWithFinalTag() {
        val config = JSONObject(ConfigJson.forServer("1", HwidMode.CUSTOM, outbound))

        assertEquals(1, config.getInt("api_version"))
        val outbounds = config.getJSONArray("outbounds")
        assertEquals(1, outbounds.length())
        val entry = outbounds.getJSONObject(0)
        assertEquals("DE-1", entry.getString("tag"))
        assertEquals("vless", entry.getString("protocol"))
        assertEquals(
            "de.example.com",
            entry.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
                .getString("address"),
        )
    }

    @Test
    fun routingAndDnsSectionsArePresent() {
        val config = JSONObject(ConfigJson.forServer("1", HwidMode.CUSTOM, outbound))

        assertEquals(0, config.getJSONObject("routing").getJSONArray("rules").length())
        assertEquals(
            "1.1.1.1",
            config.getJSONObject("dns").getJSONArray("servers").getString(0),
        )
    }

    @Test
    fun identityUsesHwidSettings() {
        val identity = JSONObject(ConfigJson.forServer("1", HwidMode.CUSTOM, outbound))
            .getJSONObject("identity")
        assertEquals("1", identity.getString("hwid"))
        assertEquals("custom", identity.getString("mode"))

        val auto = JSONObject(ConfigJson.forServer("9774d56d682e549c", HwidMode.AUTO, outbound))
            .getJSONObject("identity")
        assertEquals("9774d56d682e549c", auto.getString("hwid"))
        assertEquals("auto", auto.getString("mode"))
    }

    @Test
    fun rawRecordIsNotMutated() {
        ConfigJson.forServer("1", HwidMode.CUSTOM, outbound)

        assertEquals("old", raw.getString("tag"))
    }

    @Test
    fun shareLinkOutboundFallsBackToDirect() {
        val config = JSONObject(
            ConfigJson.forServer("1", HwidMode.CUSTOM, SubscriptionOutbound("A", "vless", null)),
        )

        assertEquals(
            "direct",
            config.getJSONArray("outbounds").getJSONObject(0).getString("tag"),
        )
    }

    @Test
    fun noSelectionFallsBackToDirect() {
        val config = JSONObject(ConfigJson.forServer("1", HwidMode.CUSTOM, null))

        assertEquals(
            "direct",
            config.getJSONArray("outbounds").getJSONObject(0).getString("tag"),
        )
    }

    @Test
    fun unsafeHwidIsRejected() {
        val rejected = runCatching {
            ConfigJson.forServer("1\r\nX-Evil: 1", HwidMode.CUSTOM, outbound)
        }.isFailure

        assertTrue("expected rejection", rejected)
    }

    @Test
    fun ipv6AnnouncementFollowsTheFlag() {
        val off = JSONObject(ConfigJson.forServer("1", HwidMode.CUSTOM, outbound))
        assertEquals(false, off.getBoolean("ipv6"))

        val on = JSONObject(ConfigJson.forServer("1", HwidMode.CUSTOM, outbound, ipv6 = true))
        assertEquals(true, on.getBoolean("ipv6"))
    }

    @Test
    fun muxSettingOverridesTheServerRecord() {
        val entry = JSONObject(
            """{"tag":"old","protocol":"vless","mux":{"enabled":true,"concurrency":4}}""",
        )
        val server = SubscriptionOutbound("DE-1", "vless", entry)

        val off = JSONObject(ConfigJson.forServer("1", HwidMode.CUSTOM, server))
            .getJSONArray("outbounds").getJSONObject(0).getJSONObject("mux")
        assertEquals(false, off.getBoolean("enabled"))

        val on = JSONObject(
            ConfigJson.forServer(
                "1",
                HwidMode.CUSTOM,
                server,
                muxEnabled = true,
                muxConcurrency = 16,
            ),
        ).getJSONArray("outbounds").getJSONObject(0).getJSONObject("mux")
        assertEquals(true, on.getBoolean("enabled"))
        assertEquals(16, on.getInt("concurrency"))
    }

    @Test
    fun muxConcurrencyIsClamped() {
        val mux = JSONObject(
            ConfigJson.forServer(
                "1",
                HwidMode.CUSTOM,
                outbound,
                muxEnabled = true,
                muxConcurrency = 999,
            ),
        ).getJSONArray("outbounds").getJSONObject(0).getJSONObject("mux")

        assertEquals(AppSettings.MUX_CONCURRENCY_MAX, mux.getInt("concurrency"))
    }

    @Test
    fun dnsQueryStrategyIsWrittenOnlyWhenNotAuto() {
        val auto = JSONObject(ConfigJson.forServer("1", HwidMode.CUSTOM, outbound))
        assertEquals(false, auto.getJSONObject("dns").has("queryStrategy"))

        val ipv4 = JSONObject(
            ConfigJson.forServer(
                "1",
                HwidMode.CUSTOM,
                outbound,
                dnsQueryStrategy = DnsQueryStrategy.IPV4,
            ),
        )
        assertEquals("UseIPv4", ipv4.getJSONObject("dns").getString("queryStrategy"))
    }
}
