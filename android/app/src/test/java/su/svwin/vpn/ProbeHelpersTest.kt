package su.svwin.vpn

import java.io.ByteArrayInputStream
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeHelpersTest {

    @Test
    fun recognisesIpLiterals() {
        assertTrue(isIpLiteral("1.1.1.1"))
        assertTrue(isIpLiteral("::1"))
        assertTrue(isIpLiteral("fd00::2"))
        assertFalse(isIpLiteral("example.com"))
        assertFalse(isIpLiteral("3.example.com"))
        assertFalse(isIpLiteral(""))
    }

    @Test
    fun readsOneCrLfTerminatedStatusLine() {
        val input = ByteArrayInputStream("HTTP/1.1 204 No Content\r\nrest".toByteArray())

        assertEquals("HTTP/1.1 204 No Content", readStatusLine(input))
        assertEquals(
            "only the status line is consumed",
            'r'.code.toLong(),
            input.read().toLong(),
        )
    }

    @Test
    fun statusLineIsBoundedAndToleratesEof() {
        val long = "x".repeat(1000)
        val input = ByteArrayInputStream(long.toByteArray())

        assertEquals(MAX_STATUS_LINE.toLong(), readStatusLine(input).length.toLong())
        assertEquals("partial", readStatusLine(ByteArrayInputStream("partial".toByteArray())))
    }

    @Test
    fun healthyStatusAccepts2xxAnd3xx() {
        assertTrue(isHealthyStatus("HTTP/1.1 204 No Content"))
        assertTrue(isHealthyStatus("HTTP/1.1 200 OK"))
        assertTrue(isHealthyStatus("HTTP/1.1 301 Moved Permanently"))
        assertFalse(isHealthyStatus("HTTP/1.1 404 Not Found"))
        assertFalse(isHealthyStatus("HTTP/1.1 500 Internal Server Error"))
        assertFalse(isHealthyStatus(""))
        assertFalse(isHealthyStatus("garbage"))
    }

    /**
     * `JSONException` is not a `RuntimeException`: a malformed native probe
     * report must fail the probe, not escape the health coroutine.
     */
    @Test
    fun malformedOutboundReportsAreNotFatal() {
        assertNull(parseOutboundReport("not json"))
        assertNull(parseOutboundReport(""))
        assertEquals(
            OutboundReport(realMs = 42, error = null),
            parseOutboundReport("""{"real_ms":42,"error":null}"""),
        )
        assertEquals(
            "boom",
            parseOutboundReport("""{"real_ms":-1,"error":"boom"}""")?.error,
        )
        // A report without fields is still parsed: the caller treats -1 as a failure.
        assertEquals(OutboundReport(realMs = -1, error = null), parseOutboundReport("{}"))
    }
}
