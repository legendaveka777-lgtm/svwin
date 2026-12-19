package su.svwin.ui.servers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.LoadedSubscription
import su.svwin.data.SubscriptionOutbound

class SubscriptionWarningsTest {

    @Test
    fun sanitizeCollapsesMarkupAndWhitespaceToOneLine() {
        val warning = "outbound 1 skipped:\n  <b>unsupported</b>   share scheme \"vless://x\""

        assertEquals(
            "outbound 1 skipped: unsupported share scheme \"vless://x\"",
            SubscriptionWarnings.sanitize(warning),
        )
    }

    @Test
    fun sanitizeTruncatesUnboundedExternalText() {
        val sanitized = SubscriptionWarnings.sanitize("<html>" + "A".repeat(10_000) + "</html>")

        assertEquals(SubscriptionWarnings.MAX_CHARS, sanitized.length)
        assertTrue(sanitized.endsWith("…"))
    }

    @Test
    fun summarizeCapsTheListAndCountsTheHiddenOnes() {
        val summary = SubscriptionWarnings.summarize(
            listOf("one", "two", "three", "four", "five"),
        )

        assertEquals(listOf("one", "two", "three"), summary.shown)
        assertEquals(2, summary.hidden)
    }

    @Test
    fun summarizeDropsEmptyWarnings() {
        val summary = SubscriptionWarnings.summarize(listOf("<b></b>", "real"))

        assertEquals(listOf("real"), summary.shown)
        assertEquals(0, summary.hidden)
    }

    @Test
    fun htmlPageWithoutServersIsRecognised() {
        val page = LoadedSubscription(
            warnings = listOf(
                "outbound 1 skipped: unsupported share scheme \"<!doctype html>…\"",
            ),
        )

        assertTrue(SubscriptionWarnings.isHtmlPageInsteadOfSubscription(page))
    }

    @Test
    fun htmlWarningsNextToRealServersStayASubscription() {
        val mixed = LoadedSubscription(
            warnings = listOf("outbound 2 skipped: <html> fragment"),
            outbounds = listOf(SubscriptionOutbound("A", "vless")),
        )

        assertFalse(SubscriptionWarnings.isHtmlPageInsteadOfSubscription(mixed))
    }

    @Test
    fun plainWarningsAreNotAnHtmlPage() {
        val plain = LoadedSubscription(
            warnings = listOf("outbound 1 skipped: unsupported share scheme \"foo://\""),
        )

        assertFalse(SubscriptionWarnings.isHtmlPageInsteadOfSubscription(plain))
    }
}
