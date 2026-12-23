package su.svwin.ui.servers

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import su.svwin.data.SubscriptionOutbound
import su.svwin.data.SubscriptionRecord

/** Pure helpers behind the quick server picker (B07). */
class QuickPickerModelTest {

    private fun record(id: String) = SubscriptionRecord(id = id)

    @Test
    fun pickerPrefersTappedSubscription() {
        val records = listOf(record("a"), record("b"), record("c"))
        assertEquals("b", pickerSubscription(records, "b", "c")?.id)
    }

    @Test
    fun pickerFallsBackToActiveThenFirst() {
        val records = listOf(record("a"), record("b"))
        assertEquals("b", pickerSubscription(records, "stale", "b")?.id)
        assertEquals("a", pickerSubscription(records, null, null)?.id)
        assertEquals("a", pickerSubscription(records, "stale", "gone")?.id)
    }

    @Test
    fun pickerIsNullWithoutSubscriptions() {
        assertNull(pickerSubscription(emptyList(), "a", "b"))
    }

    @Test
    fun speedLookupPrefersStableKey() {
        val outbound = SubscriptionOutbound(
            tag = "A",
            protocol = "vless",
            raw = JSONObject("""{"address":"1.2.3.4","port":443}"""),
        )
        val speeds = mapOf("A" to 1.0, "A@1.2.3.4:443" to 9.5)
        assertEquals(9.5, speedFor(outbound, speeds) ?: 0.0, 0.0)
    }

    @Test
    fun speedLookupFallsBackToTagAndStaysNull() {
        val outbound = SubscriptionOutbound(tag = "A", protocol = "vless")
        assertEquals(12.0, speedFor(outbound, mapOf("A" to 12.0)) ?: 0.0, 0.0)
        assertNull(speedFor(outbound, emptyMap()))
    }

    @Test
    fun speedValueFormatsOneDecimal() {
        assertEquals("12.3", speedMbpsValue(12.34))
        assertEquals("0.0", speedMbpsValue(0.0))
        assertNull(speedMbpsValue(null))
    }
}
