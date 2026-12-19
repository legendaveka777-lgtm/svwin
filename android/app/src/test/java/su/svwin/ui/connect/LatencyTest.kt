package su.svwin.ui.connect

import org.junit.Assert.assertEquals
import org.junit.Test

class LatencyTest {

    @Test
    fun mapsThresholdsToQuality() {
        assertEquals(LatencyQuality.UNKNOWN, latencyQuality(null))
        assertEquals(LatencyQuality.EXCELLENT, latencyQuality(0))
        assertEquals(LatencyQuality.EXCELLENT, latencyQuality(80))
        assertEquals(LatencyQuality.GOOD, latencyQuality(81))
        assertEquals(LatencyQuality.GOOD, latencyQuality(150))
        assertEquals(LatencyQuality.MEDIUM, latencyQuality(151))
        assertEquals(LatencyQuality.MEDIUM, latencyQuality(300))
        assertEquals(LatencyQuality.POOR, latencyQuality(301))
    }

    @Test
    fun negativeSamplesAreUnknownNotExcellent() {
        assertEquals(LatencyQuality.UNKNOWN, latencyQuality(-1))
        assertEquals(LatencyQuality.UNKNOWN, latencyQuality(Long.MIN_VALUE))
    }

    @Test
    fun hugeSamplesArePoor() {
        assertEquals(LatencyQuality.POOR, latencyQuality(Long.MAX_VALUE))
    }
}
