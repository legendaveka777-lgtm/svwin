package su.svwin.config

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.HwidMode
import su.svwin.data.SubscriptionOutbound

class ConfigJsonTest {

    private fun identityOf(json: String): JSONObject =
        JSONObject(json).getJSONObject("identity")

    @Test
    fun customHwidIsSentVerbatimWithCustomMode() {
        val identity = identityOf(ConfigJson.minimal("1", HwidMode.CUSTOM))

        assertEquals("1", identity.getString("hwid"))
        assertEquals("custom", identity.getString("mode"))
    }

    @Test
    fun autoHwidCarriesAndroidIdWithAutoMode() {
        val identity = identityOf(ConfigJson.minimal("9774d56d682e549c", HwidMode.AUTO))

        assertEquals("9774d56d682e549c", identity.getString("hwid"))
        assertEquals("auto", identity.getString("mode"))
    }

    @Test
    fun presetHwidCarriesPresetMode() {
        val identity = identityOf(ConfigJson.minimal("preset-hwid", HwidMode.PRESET))

        assertEquals("preset-hwid", identity.getString("hwid"))
        assertEquals("preset", identity.getString("mode"))
    }

    @Test
    fun configKeepsTheMinimalV1Shape() {
        val config = JSONObject(ConfigJson.minimal("1", HwidMode.CUSTOM))

        assertEquals(1, config.getInt("api_version"))
        assertEquals(1, config.getJSONArray("outbounds").length())
        assertEquals("direct", config.getJSONArray("outbounds").getJSONObject(0).getString("tag"))
        assertEquals(1, config.getJSONObject("dns").getJSONArray("servers").length())
        assertEquals(0, config.getJSONObject("routing").getJSONArray("rules").length())
    }

    @Test
    fun headerInjectionIsRejected() {
        listOf("1\r\nX-Evil: 1", "1\n2", "1 2", "устройство", "").forEach { hwid ->
            val rejected = runCatching { ConfigJson.minimal(hwid, HwidMode.CUSTOM) }.isFailure
            assertTrue("expected rejection for '$hwid'", rejected)
        }
    }

    @Test
    fun defaultConfigIsValidMinimalConfig() {
        val identity = identityOf(ConfigJson.default())

        assertEquals("1", identity.getString("hwid"))
        assertEquals("custom", identity.getString("mode"))
    }

    @Test
    fun ipv6AnnouncementIsOffByDefaultAndFollowsTheFlag() {
        val off = JSONObject(ConfigJson.minimal("1", HwidMode.CUSTOM))
        assertEquals(false, off.getBoolean("ipv6"))

        val on = JSONObject(ConfigJson.minimal("1", HwidMode.CUSTOM, ipv6 = true))
        assertEquals(true, on.getBoolean("ipv6"))
    }

    @Test
    fun mtuIsSerializedAndClampedToTheSupportedRange() {
        val json = JSONObject(ConfigJson.minimal("1", HwidMode.CUSTOM, mtu = 1360))
        assertEquals(1360, json.getInt("mtu"))

        val low = JSONObject(ConfigJson.minimal("1", HwidMode.CUSTOM, mtu = 100))
        assertEquals(1280, low.getInt("mtu"))
        // The manual range reaches jumbo (§6.1).
        val jumbo = JSONObject(ConfigJson.minimal("1", HwidMode.CUSTOM, mtu = 9000))
        assertEquals(9000, jumbo.getInt("mtu"))
        val high = JSONObject(ConfigJson.minimal("1", HwidMode.CUSTOM, mtu = 20_000))
        assertEquals(9000, high.getInt("mtu"))
    }

    @Test
    fun customDnsServersAreSerializedInOrder() {
        val json = JSONObject(
            ConfigJson.minimal(
                "1",
                HwidMode.CUSTOM,
                dns = listOf("192.168.1.1", "https://dns.example/dns-query"),
            ),
        )
        val servers = json.getJSONObject("dns").getJSONArray("servers")

        assertEquals(2, servers.length())
        assertEquals("192.168.1.1", servers.getString(0))
        assertEquals("https://dns.example/dns-query", servers.getString(1))
    }

    @Test
    fun emptyDnsListFallsBackToThePublicResolver() {
        val json = JSONObject(ConfigJson.minimal("1", HwidMode.CUSTOM, dns = emptyList()))
        val servers = json.getJSONObject("dns").getJSONArray("servers")

        assertEquals(1, servers.length())
        assertEquals("1.1.1.1", servers.getString(0))
    }

    @Test
    fun lanBypassAddsADirectOutboundAndAPrivateIpRule() {
        val server = SubscriptionOutbound(
            tag = "proxy",
            protocol = "vless",
            raw = JSONObject("""{"tag":"proxy","protocol":"vless"}"""),
        )
        val json = JSONObject(
            ConfigJson.forServer("1", HwidMode.CUSTOM, server, lanBypass = true),
        )
        val outbounds = json.getJSONArray("outbounds")
        val rule = json.getJSONObject("routing").getJSONArray("rules").getJSONObject(0)

        assertEquals(2, outbounds.length())
        val direct = outbounds.getJSONObject(1)
        assertEquals("lan-direct", direct.getString("tag"))
        assertEquals("freedom", direct.getString("protocol"))
        assertEquals("lan-direct", rule.getString("outboundTag"))
        val ips = rule.getJSONArray("ip")
        assertTrue((0 until ips.length()).map(ips::getString).contains("192.168.0.0/16"))
        assertTrue((0 until ips.length()).map(ips::getString).contains("10.0.0.0/8"))
    }

    @Test
    fun lanDirectTagDoesNotCollideWithTheServerTag() {
        val server = SubscriptionOutbound(
            tag = "lan-direct",
            protocol = "vless",
            raw = JSONObject("""{"tag":"lan-direct","protocol":"vless"}"""),
        )

        val json = JSONObject(
            ConfigJson.forServer("1", HwidMode.CUSTOM, server, lanBypass = true),
        )
        val rule = json.getJSONObject("routing").getJSONArray("rules").getJSONObject(0)

        assertEquals("lan-direct-2", rule.getString("outboundTag"))
    }
}
