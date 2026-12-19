package su.svwin.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsRedactionTest {

    private val uuid = "00112233-4455-6677-8899-aabbccddeeff"

    @Test
    fun masksHwidValues() {
        assertEquals("hwid=abc1…56", DiagnosticsRedaction.redact("hwid=abc123def456"))
        assertEquals("X-HWID: …", DiagnosticsRedaction.redact("X-HWID: abc123def456"))
        assertEquals("short=hwid: …", DiagnosticsRedaction.redact("short=hwid: abc"))
    }

    @Test
    fun masksUuids() {
        assertEquals("0011…ff", DiagnosticsRedaction.redact(uuid))
        assertEquals("id=0011…ff", DiagnosticsRedaction.redact("id=$uuid"))
    }

    @Test
    fun masksUrlsButKeepsTheHost() {
        assertEquals(
            "GET https://panel.example/… failed",
            DiagnosticsRedaction.redact("GET https://panel.example/sub/TOKEN123 failed"),
        )
        assertEquals(
            "https://panel.example:8443/…",
            DiagnosticsRedaction.redact("https://user:pass@panel.example:8443/sub?token=1"),
        )
        assertEquals(
            "vless://host:443/…",
            DiagnosticsRedaction.redact("vless://uuid@host:443?security=tls"),
        )
    }

    @Test
    fun masksSubscriptionUrlsAndTheirTokens() {
        assertEquals(
            "subscription=https://panel.example/…",
            DiagnosticsRedaction.redact("subscription=https://panel.example/sub/TOKEN123"),
        )
        assertEquals(
            "https://panel.example/…",
            DiagnosticsRedaction.redact("https://panel.example/sub?token=abc.def"),
        )
        assertEquals(
            "load https://panel.example:8443/… failed",
            DiagnosticsRedaction.redact("load https://user:pass@panel.example:8443/sub/x failed"),
        )
    }

    @Test
    fun masksCredentialsInEveryCommonForm() {
        assertEquals("passwd=…", DiagnosticsRedaction.redact("passwd=hunter2"))
        assertEquals("password: …", DiagnosticsRedaction.redact("password: 'hunter2'"))
        assertEquals(
            """{"token":"…"}""",
            DiagnosticsRedaction.redact("""{"token":"abc.def.ghi"}"""),
        )
        assertEquals("secret=…", DiagnosticsRedaction.redact("secret=abc123"))
        assertEquals("api_key=…", DiagnosticsRedaction.redact("api_key=abc123"))
        assertEquals("Bearer …", DiagnosticsRedaction.redact("Bearer abc.def-ghi"))
    }

    @Test
    fun masksUppercaseAndEmbeddedIdentifiers() {
        assertEquals("0011…FF", DiagnosticsRedaction.redact("00112233-4455-6677-8899-AABBCCDDEEFF"))
        assertEquals("hwid: …", DiagnosticsRedaction.redact("hwid: short"))
        assertEquals("uuid=abcd…56", DiagnosticsRedaction.redact("uuid=abcdef123456"))
    }

    @Test
    fun masksCredentials() {
        assertEquals("password=…", DiagnosticsRedaction.redact("password=hunter2"))
        assertEquals("token: …", DiagnosticsRedaction.redact("token: abc.def.ghi"))
        assertEquals(
            """{"protocol":"vless","password":"…"}""",
            DiagnosticsRedaction.redact("""{"protocol":"vless","password":"hunter2"}"""),
        )
        assertEquals(
            "Authorization: …",
            DiagnosticsRedaction.redact("Authorization: Bearer abc.def-ghi"),
        )
        assertEquals("Cookie: …", DiagnosticsRedaction.redact("Cookie: session=abc123"))
    }

    @Test
    fun masksComposedSecretKeysAndNonStringValues() {
        assertEquals("access_token=…", DiagnosticsRedaction.redact("access_token=SECRET123"))
        assertEquals("refresh_token: …", DiagnosticsRedaction.redact("refresh_token: SECRET123"))
        assertEquals("""{"token":…}""", DiagnosticsRedaction.redact("""{"token":12345}"""))
        assertEquals("api key: …", DiagnosticsRedaction.redact("api key: SECRET123"))
        assertEquals("sub_token%3D…", DiagnosticsRedaction.redact("sub_token%3DSECRET123"))
        assertEquals(
            "Proxy-Authorization: …",
            DiagnosticsRedaction.redact("Proxy-Authorization: Basic abc123"),
        )
        assertEquals("Set-Cookie: …", DiagnosticsRedaction.redact("Set-Cookie: a=b"))
        assertEquals(
            "authorization=…",
            DiagnosticsRedaction.redact("authorization=Bearer abc.def"),
        )
    }

    @Test
    fun doesNotMaskOrdinaryWordsThatContainAKey() {
        for (line in listOf("tokenizer=fine", "monkey=business", "timeout=15s", "concurrency=8")) {
            assertEquals(line, DiagnosticsRedaction.redact(line))
        }
    }

    @Test
    fun agreesWithRustOnUnicodeWhitespaceDigitsAndBoundaries() {
        val marker = "SECRET_MARKER_7Q4Z"
        // Whitespace: the full Unicode White_Space set in both engines.
        assertEquals("token:\u00a0…", DiagnosticsRedaction.redact("token:\u00a0$marker"))
        assertEquals("token=\u2003…", DiagnosticsRedaction.redact("token=\u2003$marker"))
        assertEquals("token=…\u00a0next", DiagnosticsRedaction.redact("token=$marker\u00a0next"))
        assertEquals("token=\u3000…", DiagnosticsRedaction.redact("token=\u3000$marker"))
        assertEquals("token=\u2028…", DiagnosticsRedaction.redact("token=\u2028$marker"))
        assertEquals("token=\u2029…", DiagnosticsRedaction.redact("token=\u2029$marker"))
        // Digits: JSON scalars use \p{Nd}, a bare dotted quad stays ASCII.
        assertEquals("""{"token":…}""", DiagnosticsRedaction.redact("""{"token":١٢٣٤٥}"""))
        assertEquals(
            "dial ١٢٧.٠.٠.١:443 failed",
            DiagnosticsRedaction.redact("dial ١٢٧.٠.٠.١:443 failed"),
        )
        // Boundaries: no \b, so a URL glued to a letter or mark is masked.
        assertEquals(
            "éhttps://panel.example/…",
            DiagnosticsRedaction.redact("éhttps://panel.example/sub/$marker"),
        )
        assertEquals(
            "\u0301https://panel.example/…",
            DiagnosticsRedaction.redact("\u0301https://panel.example/sub/$marker"),
        )
        // Unicode case folding in both engines.
        assertEquals("toKen=…", DiagnosticsRedaction.redact("toKen=$marker"))
    }

    @Test
    fun masksAstralIdentifiersByCodePointWithoutSplittingSurrogatePairs() {
        // 𝕊𝕖𝕔𝕣𝕖𝕥𝟙𝟚: 8 code points, 16 UTF-16 units.
        val astral =
            "\uD835\uDD4A\uD835\uDD56\uD835\uDD54\uD835\uDD63\uD835\uDD56\uD835\uDD65" +
                "\uD835\uDFD9\uD835\uDFDA"
        val inputs = listOf(
            "hwid=$astral",
            "hwid=abc\uD835\uDD4Adef123",
            "uuid=ab\uD835\uDD4Acd\uD835\uDD56ef1234",
            "hwid=\uD835\uDD4A\uD835\uDD56",
            "hwid=\uD835\uDD4A\uD835\uDD56\uD835\uDD54\uD835\uDD63\uD835\uDD56",
            "hwid=\uD835\uDD4A\uD835\uDD56\uD835\uDD54\uD835\uDD63\uD835\uDD56\uD835\uDD55",
        )
        assertEquals("hwid=𝕊𝕖𝕔𝕣…𝟙𝟚", DiagnosticsRedaction.redact("hwid=$astral"))
        assertEquals("hwid=abc𝕊…23", DiagnosticsRedaction.redact("hwid=abc\uD835\uDD4Adef123"))
        assertEquals(
            "uuid=ab𝕊c…34",
            DiagnosticsRedaction.redact("uuid=ab\uD835\uDD4Acd\uD835\uDD56ef1234"),
        )
        for (input in inputs) assertWellFormed(DiagnosticsRedaction.redact(input))
    }

    @Test
    fun neverLeavesTheSyntheticMarker() {
        val marker = "SECRET_MARKER_7Q4Z"
        val inputs = listOf(
            "token=$marker",
            "token:\u00a0$marker",
            "token=$marker\u00a0next",
            "token=$marker token=$marker",
            "https://panel.example/sub/$marker$marker",
            "https://panel.example/sub/$marker\u00a0next",
            "éhttps://panel.example/sub/$marker",
            "\u0301https://panel.example/sub/$marker",
            "X-HWID: $marker",
            "authorization:\u2003Bearer $marker",
            """{"token":"$marker"}""",
            "hwid=$marker$marker$marker",
        )
        for (input in inputs) {
            val output = DiagnosticsRedaction.redact(input)
            assertFalse("marker leaked from ${input.escape()}: ${output.escape()}", output.contains(marker))
            assertWellFormed(output)
        }
    }

    @Test(timeout = 10_000)
    fun longLineIsRedactedAndBounded() {
        val marker = "SECRET_MARKER_7Q4Z"
        val line = "A".repeat(1_000_000) + " token=$marker"
        val output = DiagnosticsRedaction.redact(line)
        assertFalse("marker survived a long line", output.contains(marker))
        assertTrue(
            "long line grew: ${output.length}",
            output.length <= line.length + 16,
        )
    }

    private fun assertWellFormed(text: String) {
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            if (ch.isHighSurrogate()) {
                assertTrue(
                    "lone high surrogate at $index in ${text.escape()}",
                    index + 1 < text.length && text[index + 1].isLowSurrogate(),
                )
                index += 2
                continue
            }
            assertFalse("lone low surrogate at $index in ${text.escape()}", ch.isLowSurrogate())
            index++
        }
    }

    private fun String.escape(): String = buildString {
        for (ch in this@escape) {
            append("\\u")
            append(ch.code.toString(16).padStart(4, '0'))
        }
    }

    @Test
    fun keepsOrdinaryText() {
        val line = "[12:00:00.000 INFO svwin_jni::core] tunnel started: handle=7"
        assertEquals(line, DiagnosticsRedaction.redact(line))
        assertEquals(
            "connect timeout after 15s",
            DiagnosticsRedaction.redact("connect timeout after 15s"),
        )
    }
}
