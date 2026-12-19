package su.svwin.data

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportPayloadTest {

    private val vless = "vless://11111111-1111-4111-8111-111111111111@a.example:443?security=tls#A"
    private val trojan = "trojan://secret@b.example:8443?security=tls#B"
    private val vmess =
        "vmess://" + Base64.getEncoder().encodeToString(
            """{"add":"c.example","port":"443","id":"44444444-4444-4444-8444-444444444444"}"""
                .toByteArray(),
        )
    private val ss = "ss://YWVzLTI1Ni1nY206c2VjcmV0@d.example:8388#D"
    private val ssLegacy = "ss://YWVzLTI1Ni1nY206c2VjcmV0QGUuZXhhbXBsZTo4Mzg4#E"
    private val hysteria2 = "hysteria2://user@f.example:443?sni=f.example#F"
    private val subscription = "https://panel.example/sub/TOKEN"

    @Test
    fun extractsEveryKnownShareScheme() {
        val payload = ImportPayload.parse(
            listOf(vless, trojan, vmess, ss, ssLegacy, hysteria2).joinToString("\n"),
        )

        assertEquals(
            ImportPayload.ShareLinks(listOf(vless, trojan, vmess, ss, ssLegacy, hysteria2)),
            payload,
        )
    }

    @Test
    fun extractsSubscriptionUrl() {
        assertEquals(
            ImportPayload.SubscriptionUrls(listOf(subscription)),
            ImportPayload.parse("  $subscription  "),
        )
    }

    @Test
    fun ignoresGarbageAroundKnownLinks() {
        val payload = ImportPayload.parse(
            "hello world\n$vless\nftp://not-a-proxy.example/file\n",
        )

        assertEquals(ImportPayload.ShareLinks(listOf(vless)), payload)
    }

    @Test
    fun rejectsPureGarbage() {
        assertEquals(
            ImportPayload.Invalid(ImportPayload.Reason.UNSUPPORTED),
            ImportPayload.parse("not a link at all"),
        )
        assertEquals(
            ImportPayload.Invalid(ImportPayload.Reason.UNSUPPORTED),
            ImportPayload.parse("vless://"),
        )
        assertEquals(
            ImportPayload.Invalid(ImportPayload.Reason.UNSUPPORTED),
            ImportPayload.parse("vless://without-port"),
        )
    }

    @Test
    fun acceptsSlashBeforeQuery() {
        val vlessSlash = "vless://11111111-1111-4111-8111-111111111111@a.example:443/?type=ws#A"
        val ssSlash = "ss://YWVzLTI1Ni1nY206c2VjcmV0@d.example:8388/?plugin=obfs-local#D"

        assertEquals(
            ImportPayload.ShareLinks(listOf(vlessSlash, ssSlash)),
            ImportPayload.parse("$vlessSlash\n$ssSlash"),
        )
    }

    @Test
    fun rejectsEmptyInput() {
        assertEquals(ImportPayload.Empty, ImportPayload.parse("   \n\t "))
        assertEquals(ImportPayload.Empty, ImportPayload.parse(""))
    }

    @Test
    fun deduplicatesLinksKeepingOrder() {
        val payload = ImportPayload.parse("$vless\n$trojan\n$vless\n$trojan\n$vless")

        assertEquals(ImportPayload.ShareLinks(listOf(vless, trojan)), payload)
    }

    @Test
    fun reportsMixedPayload() {
        val payload = ImportPayload.parse("$subscription\n$vless")

        assertEquals(
            ImportPayload.Mixed(listOf(subscription), listOf(vless)),
            payload,
        )
    }

    @Test
    fun unwrapsSvwinDeepLink() {
        val encoded = java.net.URLEncoder.encode(vless, "UTF-8")
        assertEquals(
            ImportPayload.ShareLinks(listOf(vless)),
            ImportPayload.parse("svwin://import?url=$encoded"),
        )
    }

    @Test
    fun ignoresUnsupportedSvwinDeepLink() {
        assertEquals(
            ImportPayload.Invalid(ImportPayload.Reason.UNSUPPORTED),
            ImportPayload.parse("svwin://import?url=javascript%3Aalert(1)"),
        )
    }

    @Test
    fun rejectsOversizedInput() {
        val huge = "vless://" + "a".repeat(ImportPayload.MAX_INPUT_LENGTH)

        assertEquals(
            ImportPayload.Invalid(ImportPayload.Reason.TOO_LARGE),
            ImportPayload.parse(huge),
        )
    }

    @Test
    fun rejectsTooManyLinks() {
        val lines = (1..ImportPayload.MAX_LINKS + 1).joinToString("\n") {
            "vless://11111111-1111-4111-8111-11111111111$it@a.example:443#A$it"
        }

        assertEquals(
            ImportPayload.Invalid(ImportPayload.Reason.TOO_MANY),
            ImportPayload.parse(lines),
        )
    }

    @Test
    fun plainHttpIsNotImported() {
        assertEquals(
            ImportPayload.Invalid(ImportPayload.Reason.UNSUPPORTED),
            ImportPayload.parse("http://panel.example/sub"),
        )
    }

    @Test
    fun shareTextIsNewlineSeparated() {
        val links = ImportPayload.parse("$vless\n$trojan") as ImportPayload.ShareLinks

        assertEquals("$vless\n$trojan", links.text)
    }

    @Test
    fun shareLinksAcceptOnlyPortsInTheTcpRange() {
        val id = "11111111-1111-4111-8111-111111111111"
        listOf("1", "443", "65535").forEach { port ->
            assertTrue(
                "port $port",
                ImportPayload.isPlausibleShareLink("vless", "vless://$id@a.example:$port"),
            )
        }
        listOf("0", "-1", "65536", "99999", "", "notaport").forEach { port ->
            assertFalse(
                "port $port",
                ImportPayload.isPlausibleShareLink("vless", "vless://$id@a.example:$port"),
            )
        }
    }

    @Test
    fun garbageVmessAndShadowsocksAreRejected() {
        val payload = ImportPayload.parse(
            "vmess://bm90LWpzb24\nss://!!!not-base64!!!\nss://YWVzLTI1Ni1nY206c2VjcmV0@d.example:notaport",
        )

        assertTrue(payload is ImportPayload.Invalid)
    }
}
