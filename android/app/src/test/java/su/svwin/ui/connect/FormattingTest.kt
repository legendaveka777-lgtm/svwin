package su.svwin.ui.connect

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class FormattingTest {

    private val locale = Locale.US

    @Test
    fun formatsBytesWithBinaryUnits() {
        assertEquals("0 B", Formatting.bytes(0, locale))
        assertEquals("512 B", Formatting.bytes(512, locale))
        assertEquals("1.0 KiB", Formatting.bytes(1024, locale))
        assertEquals("1.5 MiB", Formatting.bytes(1024 * 1024 + 512 * 1024, locale))
        assertEquals("1.0 GiB", Formatting.bytes(1024L * 1024 * 1024, locale))
    }

    @Test
    fun formatsUnitBoundaries() {
        assertEquals("1023 B", Formatting.bytes(1023, locale))
        assertEquals("1.0 KiB", Formatting.bytes(1024, locale))
        assertEquals("1.0 MiB", Formatting.bytes(1024L * 1024, locale))
        assertEquals("1.0 GiB", Formatting.bytes(1024L * 1024 * 1024, locale))
        assertEquals("1.0 TiB", Formatting.bytes(1024L * 1024 * 1024 * 1024, locale))
    }

    @Test
    fun capsAtTheLargestUnit() {
        // 1 EiB does not fit the unit table and stays in PiB.
        assertEquals("1024.0 PiB", Formatting.bytes(1024L * 1024 * 1024 * 1024 * 1024 * 1024, locale))
        assertEquals("8192.0 PiB", Formatting.bytes(Long.MAX_VALUE, locale))
    }

    @Test
    fun formatsSpeedWithPerSecondSuffix() {
        assertEquals("1.0 KiB/s", Formatting.speed(1024.0, locale))
        assertEquals("0 B/s", Formatting.speed(Double.NaN, locale))
        assertEquals("0 B/s", Formatting.speed(-1.0, locale))
    }

    @Test
    fun nonFiniteAndHugeSpeedsStayReadable() {
        assertEquals("0 B/s", Formatting.speed(Double.POSITIVE_INFINITY, locale))
        assertEquals("0 B/s", Formatting.speed(Double.NEGATIVE_INFINITY, locale))
        // toLong() saturates, the unit list caps at PiB.
        assertEquals("8192.0 PiB/s", Formatting.speed(Double.MAX_VALUE, locale))
    }

    @Test
    fun formatsDuration() {
        assertEquals("00:00", Formatting.duration(0, locale))
        assertEquals("01:05", Formatting.duration(65_000, locale))
        assertEquals("1:01:05", Formatting.duration(3_665_000, locale))
    }

    @Test
    fun negativeDurationIsClamped() {
        assertEquals("00:00", Formatting.duration(-5_000, locale))
        assertEquals("00:00", Formatting.duration(Long.MIN_VALUE, locale))
    }

    @Test
    fun durationBoundaries() {
        assertEquals("00:59", Formatting.duration(59_999, locale))
        assertEquals("59:59", Formatting.duration(3_599_000, locale))
        assertEquals("1:00:00", Formatting.duration(3_600_000, locale))
        assertEquals("100:00:00", Formatting.duration(360_000_000, locale))
    }
}
