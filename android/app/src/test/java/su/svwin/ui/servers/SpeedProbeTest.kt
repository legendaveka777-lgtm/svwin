package su.svwin.ui.servers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import su.svwin.data.networkCacheKey

/** Pure mapping, caching and formatting of native speed probes. */
class SpeedProbeTest {

    // --- speedFromNative ---

    @Test
    fun speedFromNativeParsesAMeasurement() {
        val json = """{"mbps":32.123,"bytes":524288,"elapsed_ms":131,"error":null,"error_kind":null}"""
        assertEquals(32.123, speedFromNative(json)!!, 1e-9)
    }

    @Test
    fun speedFromNativeTreatsTheFailureSentinelAsNoMeasurement() {
        val json = """{"mbps":-1.0,"bytes":0,"elapsed_ms":-1,"error":"timed out","error_kind":"timeout"}"""
        assertNull(speedFromNative(json))
    }

    @Test
    fun speedFromNativeRejectsGarbageAndMissingFields() {
        assertNull(speedFromNative("{not json"))
        assertNull(speedFromNative("""{"bytes":10}"""))
        assertNull(speedFromNative("""{"mbps":"fast"}"""))
    }

    // --- speedBatchFromNative ---

    @Test
    fun speedBatchFromNativeMapsTagsInOrder() {
        val json = """[
            {"tag":"a","mbps":9.4,"bytes":10,"elapsed_ms":8,"error":null,"error_kind":null},
            {"tag":"b","mbps":-1.0,"bytes":0,"elapsed_ms":-1,"error":"x","error_kind":"blocked"},
            {"tag":"c","mbps":32.0,"bytes":10,"elapsed_ms":8,"error":null,"error_kind":null}
        ]"""
        val parsed = speedBatchFromNative(json)

        assertEquals(listOf("a", "b", "c"), parsed.keys.toList())
        assertEquals(9.4, parsed["a"]!!, 1e-9)
        assertNull(parsed["b"])
        assertEquals(32.0, parsed["c"]!!, 1e-9)
    }

    @Test
    fun speedBatchFromNativeRejectsMalformedDocuments() {
        assertEquals(emptyMap<String, Double?>(), speedBatchFromNative("{not json"))
        assertEquals(emptyMap<String, Double?>(), speedBatchFromNative("""{"mbps":1.0}"""))
    }

    // --- SpeedCache ---

    @Test
    fun speedCacheExpiresAfterTheTtl() {
        var now = 5_000L
        val cache = SpeedCache(ttlMs = 600_000L) { now }

        cache.put("k", 42.0)
        assertEquals(42.0, cache.get("k")!!, 0.0)

        now += 600_000L
        assertEquals(42.0, cache.get("k")!!, 0.0)

        now += 1L
        assertNull(cache.get("k"))
        assertEquals(0, cache.size())
    }

    @Test
    fun speedCacheKeysArePerNetwork() {
        val cache = SpeedCache { 0L }
        val wifi = speedCacheKey("tag@host:443", "wifi")
        val cellular = speedCacheKey("tag@host:443", "cellular")

        cache.put(wifi, 30.0)
        assertEquals(30.0, cache.get(wifi)!!, 0.0)
        assertNull(cache.get(cellular))
    }

    @Test
    fun speedCacheIgnoresUnusableRates() {
        val cache = SpeedCache { 0L }
        cache.put("zero", 0.0)
        cache.put("negative", -1.0)
        cache.put("nan", Double.NaN)
        cache.put("inf", Double.POSITIVE_INFINITY)

        assertEquals(0, cache.size())
    }

    // --- formatting / network identity ---

    @Test
    fun formatSpeedMbpsShowsOneDecimal() {
        assertEquals("32.0", formatSpeedMbps(32.04))
        assertEquals("9.4", formatSpeedMbps(9.44))
        assertEquals("0.5", formatSpeedMbps(0.5))
    }

    @Test
    fun networkCacheKeyPrefersTheHandleOverTransports() {
        assertEquals("net-42", networkCacheKey(42L, listOf("wifi")))
        assertEquals("cellular+wifi", networkCacheKey(null, listOf("wifi", "cellular", "wifi")))
        assertEquals("unknown", networkCacheKey(null, emptyList()))
    }
}
