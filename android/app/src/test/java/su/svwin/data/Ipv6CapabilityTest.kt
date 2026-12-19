package su.svwin.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.config.ConfigJson

/** Keying, TTL policy and persistence codec of [Ipv6CapabilityCache]. */
class Ipv6CapabilityTest {

    private val now = 1_000_000_000_000L

    private fun fresh(ok: Boolean, ageMs: Long = 0L) =
        Ipv6Capability(ok = ok, checkedAtMs = now - ageMs)

    @Test
    fun endpointKeyIsStableShortAndPerEndpoint() {
        val key = Ipv6CapabilityCache.key(HostPort("Example.COM", 443))

        assertEquals(16, key.length)
        assertTrue(key.all { it in "0123456789abcdef" })
        assertEquals("host casing must not fork the entry", key, Ipv6CapabilityCache.key(HostPort("example.com", 443)))
        assertNotEquals(key, Ipv6CapabilityCache.key(HostPort("example.com", 8443)))
        assertNotEquals(key, Ipv6CapabilityCache.key(HostPort("other.example", 443)))
    }

    @Test
    fun endpointKeyIsTheSameForTheRawRecordAndTheBuiltConfig() {
        val raw = JSONObject(
            """{"tag":"s","protocol":"vless","settings":{"vnext":[{"address":"vpn.example","port":8443}]}}""",
        )
        val outbound = SubscriptionOutbound(tag = "s", protocol = "vless", raw = raw)
        val config = ConfigJson.forServer(hwid = "1", mode = HwidMode.CUSTOM, outbound = outbound)

        val fromRaw = OutboundEndpoint.hostPort(raw)
        val fromConfig = OutboundEndpoint.hostPort(
            JSONObject(config).getJSONArray("outbounds").getJSONObject(0),
        )

        assertEquals(fromRaw, fromConfig)
        assertEquals(Ipv6CapabilityCache.key(fromRaw!!), Ipv6CapabilityCache.key(fromConfig!!))
    }

    @Test
    fun explicitModesWinOverTheCache() {
        assertTrue(Ipv6CapabilityCache.resolve(Ipv6Mode.ON, null, now))
        assertTrue(Ipv6CapabilityCache.resolve(Ipv6Mode.ON, fresh(ok = false), now))
        assertFalse(Ipv6CapabilityCache.resolve(Ipv6Mode.OFF, fresh(ok = true), now))
    }

    @Test
    fun autoNeedsAFreshSuccessfulProbe() {
        assertFalse("no probe yet", Ipv6CapabilityCache.resolve(Ipv6Mode.AUTO, null, now))
        assertTrue(Ipv6CapabilityCache.resolve(Ipv6Mode.AUTO, fresh(ok = true), now))
        assertFalse(
            "a failed probe keeps the tunnel IPv4-only",
            Ipv6CapabilityCache.resolve(Ipv6Mode.AUTO, fresh(ok = false), now),
        )
    }

    @Test
    fun autoIgnoresAnExpiredProbe() {
        val justInside = fresh(ok = true, ageMs = Ipv6CapabilityCache.TTL_MS - 1)
        val expired = fresh(ok = true, ageMs = Ipv6CapabilityCache.TTL_MS)

        assertTrue(Ipv6CapabilityCache.isFresh(justInside, now))
        assertTrue(Ipv6CapabilityCache.resolve(Ipv6Mode.AUTO, justInside, now))
        assertFalse(Ipv6CapabilityCache.isFresh(expired, now))
        assertFalse(Ipv6CapabilityCache.resolve(Ipv6Mode.AUTO, expired, now))
    }

    @Test
    fun aTimestampFromTheFutureIsNotTrusted() {
        val future = Ipv6Capability(ok = true, checkedAtMs = now + 60_000)

        assertFalse(Ipv6CapabilityCache.isFresh(future, now))
        assertFalse(Ipv6CapabilityCache.resolve(Ipv6Mode.AUTO, future, now))
    }

    @Test
    fun cacheRoundTripsThroughItsJson() {
        val entries = mapOf(
            "aa" to Ipv6Capability(ok = true, checkedAtMs = now),
            "bb" to Ipv6Capability(ok = false, checkedAtMs = now - 5),
        )

        assertEquals(entries, Ipv6CapabilityCache.decode(Ipv6CapabilityCache.encode(entries)))
    }

    @Test
    fun malformedCacheIsEmptyAndPartialEntriesAreSkipped() {
        assertEquals(emptyMap<String, Ipv6Capability>(), Ipv6CapabilityCache.decode(null))
        assertEquals(emptyMap<String, Ipv6Capability>(), Ipv6CapabilityCache.decode(""))
        assertEquals(emptyMap<String, Ipv6Capability>(), Ipv6CapabilityCache.decode("{not json"))
        assertEquals(emptyMap<String, Ipv6Capability>(), Ipv6CapabilityCache.decode("[1,2]"))
        assertEquals(
            mapOf("ok" to Ipv6Capability(ok = true, checkedAtMs = 7)),
            Ipv6CapabilityCache.decode(
                """{"ok":{"ok":true,"at":7},"broken":{"ok":true},"notObject":3}""",
            ),
        )
    }

    @Test
    fun cacheKeepsOnlyTheNewestEntries() {
        val entries = (0 until Ipv6CapabilityCache.MAX_ENTRIES + 5).associate { index ->
            "key$index" to Ipv6Capability(ok = true, checkedAtMs = index.toLong())
        }

        val decoded = Ipv6CapabilityCache.decode(Ipv6CapabilityCache.encode(entries))

        assertEquals(Ipv6CapabilityCache.MAX_ENTRIES, decoded.size)
        assertFalse("oldest entries are dropped", decoded.containsKey("key0"))
        assertTrue(decoded.containsKey("key${Ipv6CapabilityCache.MAX_ENTRIES + 4}"))
    }
}
