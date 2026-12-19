package su.svwin.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SubscriptionParserTest {

    private val valid = """
        {
          "api_version": 1,
          "identity": "1",
          "meta": {
            "title": "Demo",
            "update_interval_hours": 24,
            "userinfo": {"upload": 1, "download": 2, "total": 3, "expire": 4},
            "support_url": null,
            "web_page_url": null,
            "fallback_url": null,
            "host": null
          },
          "warnings": ["duplicate tag \"dup\" renamed to \"dup-2\""],
          "outbounds": [
            {"tag": "DE-1", "protocol": "vless", "raw": {"tag": "DE-1", "protocol": "vless"}},
            {"tag": "", "protocol": "direct", "raw": null}
          ]
        }
    """.trimIndent()

    @Test
    fun parsesValidResponse() {
        val subscription = SubscriptionParser.parse(valid)

        assertEquals("1", subscription.identity)
        assertEquals("Demo", subscription.meta.title)
        assertEquals(24L, subscription.meta.updateIntervalHours)
        assertEquals(2L, subscription.meta.userinfo?.download)
        assertEquals(1, subscription.warnings.size)
        assertEquals(2, subscription.outbounds.size)
        val first = subscription.outbounds[0]
        assertEquals("DE-1", first.tag)
        assertEquals("vless", first.protocol)
        assertNotNull(first.raw)
        assertNull(subscription.outbounds[1].raw)
    }

    @Test
    fun rejectsMalformedJson() {
        assertParseFails("{\"api_version\": 1, \"outbounds\": [")
        assertParseFails("[]")
        assertParseFails("\"just a string\"")
    }

    @Test
    fun rejectsEmptyResponse() {
        assertParseFails("")
        assertParseFails("   ")
    }

    @Test
    fun rejectsMissingOrUnsupportedApiVersion() {
        assertParseFails("{}")
        assertParseFails("""{"api_version": 2, "outbounds": []}""")
    }

    @Test
    fun acceptsEmptyOutboundList() {
        val subscription = SubscriptionParser.parse(
            """{"api_version": 1, "identity": "1", "outbounds": []}""",
        )

        assertTrue(subscription.outbounds.isEmpty())
        assertTrue(subscription.warnings.isEmpty())
        assertEquals(SubscriptionMeta(), subscription.meta)
    }

    @Test
    fun rejectsOutboundWithoutProtocol() {
        assertParseFails("""{"api_version": 1, "outbounds": [{"tag": "A", "raw": null}]}""")
    }

    @Test
    fun parsesOutboundDisplayName() {
        val subscription = SubscriptionParser.parse(
            """{"api_version": 1, "outbounds": [
                {"tag": "A", "protocol": "vless", "name": "Amsterdam 1", "raw": null},
                {"tag": "B", "protocol": "vless", "name": "  ", "raw": null}
            ]}""",
        )

        assertEquals("Amsterdam 1", subscription.outbounds[0].name)
        assertNull(subscription.outbounds[1].name)
    }

    private fun assertParseFails(json: String) {
        try {
            SubscriptionParser.parse(json)
            fail("expected SubscriptionParseException for: $json")
        } catch (_: SubscriptionParseException) {
            // expected
        }
    }
}
