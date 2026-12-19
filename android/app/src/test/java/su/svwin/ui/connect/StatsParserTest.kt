package su.svwin.ui.connect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsParserTest {

    private fun assertInvalid(json: String) {
        val result = StatsParser.parse(json)
        assertTrue("expected Invalid for $json, got $result", result is StatsParseResult.Invalid)
    }

    @Test
    fun parsesValidStats() {
        val json = """{"rx_bytes":1024,"tx_bytes":2048,"uptime_ms":65000,"active_connections":3}"""

        val result = StatsParser.parse(json)

        assertTrue("expected Parsed, got $result", result is StatsParseResult.Parsed)
        val parsed = result as StatsParseResult.Parsed
        assertEquals(1024L, parsed.stats.rxBytes)
        assertEquals(2048L, parsed.stats.txBytes)
        assertEquals(65000L, parsed.stats.uptimeMs)
        assertEquals(3, parsed.stats.activeConnections)
    }

    @Test
    fun rejectsMalformedJson() {
        assertInvalid("""{"rx_bytes":1024,"tx_bytes":""")
    }

    @Test
    fun rejectsEmptyPayload() {
        assertInvalid("")
        assertInvalid("   ")
        assertTrue(StatsParser.parse(null) is StatsParseResult.Invalid)
    }

    @Test
    fun rejectsMissingField() {
        assertInvalid("""{"rx_bytes":1,"tx_bytes":2,"uptime_ms":3}""")
    }

    @Test
    fun rejectsNegativeValues() {
        assertInvalid("""{"rx_bytes":-1,"tx_bytes":2,"uptime_ms":3,"active_connections":0}""")
    }

    @Test
    fun rejectsNegativeActiveConnections() {
        assertInvalid("""{"rx_bytes":1,"tx_bytes":2,"uptime_ms":3,"active_connections":-1}""")
    }

    @Test
    fun rejectsNonNumericValues() {
        assertInvalid("""{"rx_bytes":"many","tx_bytes":2,"uptime_ms":3,"active_connections":0}""")
        assertInvalid("""{"rx_bytes":1,"tx_bytes":2,"uptime_ms":3,"active_connections":"none"}""")
    }

    @Test
    fun rejectsU64Overflow() {
        // Long.MAX_VALUE + 1 and 2^64 + 1: longValue() would wrap to negative
        // and positive values respectively, so both must be rejected up front.
        assertInvalid(
            """{"rx_bytes":9223372036854775808,"tx_bytes":0,"uptime_ms":0,"active_connections":0}""",
        )
        assertInvalid(
            """{"rx_bytes":18446744073709551617,"tx_bytes":0,"uptime_ms":0,"active_connections":0}""",
        )
    }

    @Test
    fun rejectsActiveConnectionsAboveU32Range() {
        assertInvalid(
            """{"rx_bytes":0,"tx_bytes":0,"uptime_ms":0,"active_connections":4294967297}""",
        )
    }

    @Test
    fun acceptsTheLargestRepresentableValues() {
        val json = """{"rx_bytes":9223372036854775807,"tx_bytes":0,"uptime_ms":0,"active_connections":2147483647}"""

        val result = StatsParser.parse(json)

        assertTrue("expected Parsed, got $result", result is StatsParseResult.Parsed)
        val stats = (result as StatsParseResult.Parsed).stats
        assertEquals(Long.MAX_VALUE, stats.rxBytes)
        assertEquals(Int.MAX_VALUE, stats.activeConnections)
    }

    @Test
    fun rejectsFractionalNumbers() {
        // Number.toString() keeps the fraction, so the decimal text check
        // rejects it instead of silently truncating.
        assertInvalid("""{"rx_bytes":1.5,"tx_bytes":2,"uptime_ms":3,"active_connections":0}""")
    }

    @Test
    fun rejectsNonNumberTypes() {
        assertInvalid("""{"rx_bytes":true,"tx_bytes":2,"uptime_ms":3,"active_connections":0}""")
        assertInvalid("""{"rx_bytes":null,"tx_bytes":2,"uptime_ms":3,"active_connections":0}""")
    }

    @Test
    fun rejectsTheMaximumU64() {
        assertInvalid(
            """{"rx_bytes":18446744073709551615,"tx_bytes":0,"uptime_ms":0,"active_connections":0}""",
        )
    }

    @Test
    fun sessionBytesSaturatesWhenOneCounterIsAtTheEdge() {
        assertEquals(
            Long.MAX_VALUE,
            VpnStats(rxBytes = Long.MAX_VALUE, txBytes = 1, uptimeMs = 0, activeConnections = 0).sessionBytes,
        )
        assertEquals(
            Long.MAX_VALUE,
            VpnStats(rxBytes = 1, txBytes = Long.MAX_VALUE, uptimeMs = 0, activeConnections = 0).sessionBytes,
        )
    }

    @Test
    fun sessionBytesSumsCountersAndSaturates() {
        assertEquals(3072L, VpnStats(rxBytes = 1024, txBytes = 2048, uptimeMs = 0, activeConnections = 0).sessionBytes)
        assertEquals(
            Long.MAX_VALUE,
            VpnStats(
                rxBytes = Long.MAX_VALUE,
                txBytes = Long.MAX_VALUE,
                uptimeMs = 0,
                activeConnections = 0,
            ).sessionBytes,
        )
    }
}
