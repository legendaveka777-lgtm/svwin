package su.svwin.ui.servers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionErrorTextTest {

    @Test
    fun masksSubscriptionTokenInTechnicalDetail() {
        val scrubbed = scrubErrorDetail(
            "network error while fetching https://panel.example/sub/SECRET-TOKEN-1234",
        )
        assertFalse("token leaked: $scrubbed", scrubbed.contains("SECRET-TOKEN-1234"))
        assertTrue("host should stay visible: $scrubbed", scrubbed.contains("panel.example"))
    }

    @Test
    fun keepsTrailingPunctuationOutsideTheMaskedUrl() {
        val scrubbed = scrubErrorDetail("failed (see https://panel.example/api?token=abcdef123456).")
        assertFalse("token leaked: $scrubbed", scrubbed.contains("abcdef123456"))
        assertTrue("closing punctuation lost: $scrubbed", scrubbed.endsWith(")."))
    }

    @Test
    fun leavesTextWithoutUrlsUntouched() {
        assertTrue(scrubErrorDetail("HTTP 404").contains("HTTP 404"))
    }
}
