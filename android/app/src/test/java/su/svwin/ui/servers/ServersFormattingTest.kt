package su.svwin.ui.servers

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

class ServersFormattingTest {

    // 2026-12-13T00:00:00Z
    private val dec13 = 1_797_120_000L
    private lateinit var originalLocale: Locale

    @Before
    fun forceEnglishSystemLocale() {
        originalLocale = Locale.getDefault()
        // The formatter must pick the UI locale itself; an English system
        // locale is exactly the situation from UX audit U8.
        Locale.setDefault(Locale.ENGLISH)
    }

    @After
    fun restoreSystemLocale() {
        Locale.setDefault(originalLocale)
    }

    @Test
    fun dateUsesRussianUiLocaleRegardlessOfSystemLocale() {
        val text = formatDate(dec13)
        assertTrue("expected Russian month in: $text", text.contains("дек"))
        assertFalse("English month leaked: $text", text.contains("Dec"))
    }

    @Test
    fun dateTimeUses24HourRussianFormat() {
        val text = formatDateTime(dec13 * 1000)
        assertTrue("expected year in: $text", text.contains("2026"))
        assertFalse("AM/PM leaked: $text", text.contains("AM") || text.contains("PM"))
    }

    @Test
    fun trafficUsesBinaryUnitsWithLocaleDecimalSeparator() {
        assertEquals("0 Б", TrafficFormatting.bytes(0, Locale.US))
        assertEquals("512 Б", TrafficFormatting.bytes(512, Locale.US))
        assertEquals("1.5 КБ", TrafficFormatting.bytes(1536, Locale.US))
        assertEquals("1,5 КБ", TrafficFormatting.bytes(1536, Locale.forLanguageTag("ru")))
        assertEquals("1.5 ГБ", TrafficFormatting.bytes(1536L * 1024 * 1024, Locale.US))
        assertEquals("1,5 ГБ", TrafficFormatting.bytes(1536L * 1024 * 1024, Locale.forLanguageTag("ru")))
        assertEquals("50 ГБ", TrafficFormatting.bytes(50L * 1024 * 1024 * 1024, Locale.US))
    }

    @Test
    fun trafficRoundsIntoTheNextUnit() {
        // 1023.96 MiB must not print as "1024 МБ".
        assertEquals("1 ГБ", TrafficFormatting.bytes(1023L * 1024 * 1024 + 1020 * 1024, Locale.US))
    }

    @Test
    fun trafficClampsNegativeAndHugeValues() {
        assertEquals("0 Б", TrafficFormatting.bytes(-5, Locale.US))
        assertEquals("8192 ПБ", TrafficFormatting.bytes(Long.MAX_VALUE, Locale.US))
    }
}
