package su.svwin.ui.servers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun speedConstantsMatchTheHonestSequentialProbe() {
        assertEquals(256 * 1024, SPEED_BYTES_DEFAULT)
        assertEquals(3, SPEED_SAMPLES)
        assertEquals(1, SPEED_WARMUP_SAMPLES)
        assertEquals(2, SPEED_MIN_SAMPLES)
        // Sequential: parallel downloads share the link and under-report.
        assertEquals(1, SPEED_MAX_PARALLEL)
        assertEquals(5_000L, SPEED_TIMEOUT_MS)
        assertEquals(10 * 60 * 1000L, SPEED_CACHE_TTL_MS)
    }

    // --- ServerSpeedStore: per-network, TTL-bounded ---

    @Test
    fun speedStoreFiltersByNetworkAndExpiresAfterTheTtl() {
        ServerSpeedStore.reset()
        try {
            val start = 1_000L
            ServerSpeedStore.record(mapOf("wifi-server" to 10.0), "wifi", start)
            ServerSpeedStore.record(mapOf("cell-server" to 20.0), "cellular", start)

            assertEquals(mapOf("wifi-server" to 10.0), ServerSpeedStore.speedsFor("wifi", start))
            assertEquals(mapOf("cell-server" to 20.0), ServerSpeedStore.speedsFor("cellular", start))
            // The plain flow keeps every fresh entry for the UI.
            assertEquals(setOf("wifi-server", "cell-server"), ServerSpeedStore.speeds.value.keys)

            val expired = start + ServerSpeedStore.TTL_MS + 1
            assertTrue(ServerSpeedStore.speedsFor("wifi", expired).isEmpty())
        } finally {
            ServerSpeedStore.reset()
        }
    }

    @Test
    fun speedStoreKeepsTheLegacyNetworklessRecordForEveryNetwork() {
        ServerSpeedStore.reset()
        try {
            ServerSpeedStore.record(mapOf("a" to 12.0))

            assertEquals(mapOf("a" to 12.0), ServerSpeedStore.speedsFor("wifi"))
            assertEquals(mapOf("a" to 12.0), ServerSpeedStore.speedsFor("cellular"))
        } finally {
            ServerSpeedStore.reset()
        }
    }

    // --- median / sampled probe ---

    private val raw = JSONObject("""{"settings":{"vnext":[{"address":"a.example.com","port":443}]}}""")

    @Test
    fun medianSpeedIgnoresOutliersAndGarbage() {
        assertEquals(10.0, medianSpeed(listOf(5.0, 100.0, 10.0))!!, 0.0)
        assertEquals(25.0, medianSpeed(listOf(10.0, 20.0, 30.0, 40.0))!!, 0.0)
        // NaN, negative, zero and infinite entries are not measurements.
        assertEquals(
            15.0,
            medianSpeed(listOf(Double.NaN, -1.0, 0.0, 10.0, 20.0, Double.POSITIVE_INFINITY))!!,
            0.0,
        )
        assertNull(medianSpeed(emptyList()))
    }

    @Test
    fun sampledSpeedDropsTheWarmupAndTakesTheMedian() = runTest {
        val answers = listOf(1.0, 30.0, 10.0)
        var index = 0
        val probe = SampledSpeedProbe(SpeedProbe { _, _ -> answers[index++] })

        // 3 samples: warmup 1.0 is dropped; median(30, 10) = 20.
        assertEquals(20.0, probe.speed(raw, 1024)!!, 0.0)
        assertEquals(SPEED_SAMPLES, index)
    }

    @Test
    fun sampledSpeedShowsNothingUntilEnoughSamplesMeasured() = runTest {
        val answers = listOf<Double?>(null, 10.0, null, null)
        var index = 0
        val probe = SampledSpeedProbe(SpeedProbe { _, _ -> answers[index++] })

        assertNull(probe.speed(raw, 1024))
    }

    @Test
    fun sampledSpeedTreatsACrashAsNoSample() = runTest {
        val answers = listOf<Double?>(null, 10.0, 20.0, 30.0)
        var index = 0
        val probe = SampledSpeedProbe(
            SpeedProbe { _, _ ->
                if (index == 0) {
                    index++
                    error("native boom")
                }
                answers[index++]
            },
        )

        // The warmup crashed; median of the two remaining samples (10, 20) = 15.
        assertEquals(15.0, probe.speed(raw, 1024)!!, 0.0)
    }

    @Test
    fun sampledSpeedRethrowsCancellation() = runTest {
        val probe = SampledSpeedProbe(
            SpeedProbe { _, _ -> throw CancellationException("cancelled") },
        )

        var cancelled = false
        try {
            probe.speed(raw, 1024)
        } catch (expected: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun sampledSpeedWithoutAnOutboundDoesNotProbe() = runTest {
        var calls = 0
        val probe = SampledSpeedProbe(
            SpeedProbe { _, _ ->
                calls++
                10.0
            },
        )

        assertNull(probe.speed(null, 1024))
        assertEquals(0, calls)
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
