package su.svwin.data

import java.net.URLEncoder
import org.junit.Assert.assertEquals
import org.junit.Test

class SvwinDeepLinkTest {

    private val subscription = "https://panel.example/sub/TOKEN"
    private val vless = "vless://11111111-1111-4111-8111-111111111111@a.example:443?security=tls#A"

    @Test
    fun parsesSubscriptionUrl() {
        val link = "svwin://import?url=" + URLEncoder.encode(subscription, "UTF-8")

        assertEquals(
            SvwinDeepLink.Result.Import(subscription),
            SvwinDeepLink.parse(link),
        )
    }

    @Test
    fun parsesShareLink() {
        val link = "svwin://import?url=" + URLEncoder.encode(vless, "UTF-8")

        assertEquals(SvwinDeepLink.Result.Import(vless), SvwinDeepLink.parse(link))
    }

    @Test
    fun percentEncodedPlusIsNotDecodedAsASpace() {
        // '+' is a literal sub-delimiter in a URI query (RFC 3986); only
        // application/x-www-form-urlencoded turns it into a space. A
        // percent-encoded payload containing %2B must keep the plus.
        val inner = "vless://11111111-1111-4111-8111-111111111111@a.example:443?type=ws&path=/a+b"
        // The inner URL is percent-encoded except the plus, which many
        // encoders leave raw because it is legal in a query.
        val encoded = "vless%3A%2F%2F11111111-1111-4111-8111-111111111111%40a.example%3A443" +
            "%3Ftype%3Dws%26path%3D%2Fa+b"

        assertEquals(
            SvwinDeepLink.Result.Import(inner),
            SvwinDeepLink.parse("svwin://import?url=$encoded"),
        )
    }

    @Test
    fun rejectsMissingUrl() {
        assertEquals(
            SvwinDeepLink.Result.Invalid(SvwinDeepLink.Reason.MISSING_URL),
            SvwinDeepLink.parse("svwin://import"),
        )
        assertEquals(
            SvwinDeepLink.Result.Invalid(SvwinDeepLink.Reason.MISSING_URL),
            SvwinDeepLink.parse("svwin://import?url="),
        )
    }

    @Test
    fun rejectsDangerousSchemes() {
        val javascript = "svwin://import?url=" + URLEncoder.encode("javascript:alert(1)", "UTF-8")
        val file = "svwin://import?url=" + URLEncoder.encode("file:///etc/passwd", "UTF-8")
        val content = "svwin://import?url=" + URLEncoder.encode("content://x/y", "UTF-8")

        for (link in listOf(javascript, file, content)) {
            assertEquals(
                SvwinDeepLink.Result.Invalid(SvwinDeepLink.Reason.UNSUPPORTED_URL),
                SvwinDeepLink.parse(link),
            )
        }
    }

    @Test
    fun rejectsUnknownHostAndMalformedUri() {
        assertEquals(
            SvwinDeepLink.Result.Invalid(SvwinDeepLink.Reason.MALFORMED),
            SvwinDeepLink.parse("svwin://settings?url=https%3A%2F%2Fpanel.example"),
        )
        assertEquals(
            SvwinDeepLink.Result.Invalid(SvwinDeepLink.Reason.MALFORMED),
            SvwinDeepLink.parse("svwin://import?url=%zz"),
        )
    }

    @Test
    fun ignoresForeignSchemes() {
        assertEquals(SvwinDeepLink.Result.NotSvwin, SvwinDeepLink.parse(subscription))
        assertEquals(SvwinDeepLink.Result.NotSvwin, SvwinDeepLink.parse(vless))
        assertEquals(SvwinDeepLink.Result.NotSvwin, SvwinDeepLink.parse("not a uri"))
    }

    @Test
    fun rejectsPlainHttpSubscription() {
        val link = "svwin://import?url=" + URLEncoder.encode("http://panel.example/sub", "UTF-8")

        assertEquals(
            SvwinDeepLink.Result.Invalid(SvwinDeepLink.Reason.UNSUPPORTED_URL),
            SvwinDeepLink.parse(link),
        )
    }
}
