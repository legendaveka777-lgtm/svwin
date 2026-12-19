package su.svwin.data

import org.junit.Assert.assertEquals
import org.junit.Test

class SubscriptionUrlTest {

    @Test
    fun acceptsHttpsUrl() {
        assertEquals(
            SubscriptionUrl.Validation.Valid("https://panel.example/sub/TOKEN"),
            SubscriptionUrl.validate("  https://panel.example/sub/TOKEN  "),
        )
    }

    @Test
    fun rejectsEmptyUrl() {
        assertEquals(
            SubscriptionUrl.Validation.Invalid(SubscriptionUrl.Reason.EMPTY),
            SubscriptionUrl.validate("   "),
        )
    }

    @Test
    fun rejectsPlainHttp() {
        assertEquals(
            SubscriptionUrl.Validation.Invalid(SubscriptionUrl.Reason.NOT_HTTPS),
            SubscriptionUrl.validate("http://localhost:8080/sub"),
        )
    }

    @Test
    fun rejectsUrlWithoutHost() {
        assertEquals(
            SubscriptionUrl.Validation.Invalid(SubscriptionUrl.Reason.NO_HOST),
            SubscriptionUrl.validate("https://"),
        )
    }

    @Test
    fun acceptsIdnHosts() {
        assertEquals(
            SubscriptionUrl.Validation.Valid("https://пример.рф/sub/TOKEN"),
            SubscriptionUrl.validate("https://пример.рф/sub/TOKEN"),
        )
    }

    @Test
    fun acceptsLongTokenUrlsWithoutTruncation() {
        val token = "T".repeat(240)
        val url = "https://panel.example.com/sub/$token?format=json"

        assertEquals(SubscriptionUrl.Validation.Valid(url), SubscriptionUrl.validate(url))
    }

    @Test
    fun masksTheTokenPart() {
        assertEquals(
            "https://panel.example/…1234",
            SubscriptionUrl.mask("https://panel.example/sub/TOKEN1234"),
        )
    }

    @Test
    fun hidesShortTokensCompletely() {
        assertEquals("https://panel.example/…", SubscriptionUrl.mask("https://panel.example/s/abc"))
    }

    @Test
    fun maskDropsUserInfo() {
        assertEquals(
            "https://panel.example/…",
            SubscriptionUrl.mask("https://user:pass@panel.example/x"),
        )
    }

    @Test
    fun masksShareLinkSourcesToTheirScheme() {
        assertEquals(
            "vless://…",
            SubscriptionUrl.mask("vless://11111111-1111-4111-8111-111111111111@a.example:443#A"),
        )
        assertEquals(
            "vless://… (+1)",
            SubscriptionUrl.mask(
                "vless://11111111-1111-4111-8111-111111111111@a.example:443#A\n" +
                    "trojan://secret@b.example:8443#B",
            ),
        )
    }

    @Test
    fun distinguishesRemoteAndOfflineSources() {
        assertEquals(true, SubscriptionUrl.isRemote("https://panel.example/sub"))
        assertEquals(true, SubscriptionUrl.isRemote("http://127.0.0.1:8080/sub"))
        assertEquals(false, SubscriptionUrl.isRemote("vless://uuid@a.example:443"))
        assertEquals(false, SubscriptionUrl.isRemote("ss://YWVzLTI1Ni1nY206c2VjcmV0@d.example:8388"))
    }
}
