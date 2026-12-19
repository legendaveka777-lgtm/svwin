package su.svwin.ui.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrafficSeriesTest {

    @Test
    fun firstSmoothRateIsTheSampleItself() {
        assertEquals(1000.0, smoothRate(previous = 0.0, sample = 1000.0), DELTA)
    }

    @Test
    fun smoothRateAppliesEma() {
        // 0.3 * 2000 + 0.7 * 1000 = 1300
        assertEquals(1300.0, smoothRate(previous = 1000.0, sample = 2000.0, alpha = 0.3), DELTA)
    }

    @Test
    fun smoothRateTreatsBrokenInputAsZero() {
        // A NaN sample counts as zero and the EMA decays towards it.
        assertEquals(70.0, smoothRate(previous = 100.0, sample = Double.NaN), DELTA)
        assertEquals(70.0, smoothRate(previous = 100.0, sample = -5.0), DELTA)
        assertEquals(100.0, smoothRate(previous = Double.NaN, sample = 100.0), DELTA)
    }

    @Test
    fun historyKeepsOnlyTheNewestSamples() {
        val history = SpeedHistory(capacity = 3)
        repeat(5) { index -> history.add(SpeedSample(index.toDouble(), 0.0)) }

        assertEquals(listOf(2.0, 3.0, 4.0), history.points().map { it.rxBytesPerSecond })
    }

    @Test
    fun zeroHistoryNormalizesToFlatZeros() {
        val history = SpeedHistory(capacity = 3)
        history.add(SpeedSample(0.0, 0.0))
        history.add(SpeedSample(0.0, 0.0))

        val (rx, tx) = history.normalized()

        assertEquals(listOf(0f, 0f), rx)
        assertEquals(listOf(0f, 0f), tx)
    }

    @Test
    fun emptyHistoryNormalizesToEmptySeries() {
        val (rx, tx) = SpeedHistory().normalized()

        assertTrue(rx.isEmpty())
        assertTrue(tx.isEmpty())
        assertEquals(0.0, SpeedHistory().peak(), DELTA)
    }

    @Test
    fun normalizationUsesTheSharedPeak() {
        val history = SpeedHistory(capacity = 4)
        history.add(SpeedSample(rxBytesPerSecond = 100.0, txBytesPerSecond = 50.0))
        history.add(SpeedSample(rxBytesPerSecond = 200.0, txBytesPerSecond = 100.0))

        val (rx, tx) = history.normalized()

        assertEquals(listOf(0.5f, 1.0f), rx)
        assertEquals(listOf(0.25f, 0.5f), tx)
    }

    @Test
    fun negativeAndNonFiniteSamplesAreSanitized() {
        val history = SpeedHistory(capacity = 2)
        history.add(SpeedSample(Double.NaN, -1.0))
        history.add(SpeedSample(Double.POSITIVE_INFINITY, 10.0))

        val points = history.points()

        assertEquals(0.0, points[0].rxBytesPerSecond, DELTA)
        assertEquals(0.0, points[0].txBytesPerSecond, DELTA)
        assertEquals(0.0, points[1].rxBytesPerSecond, DELTA)
        assertEquals(10.0, points[1].txBytesPerSecond, DELTA)
    }

    @Test
    fun clearDropsTheWindow() {
        val history = SpeedHistory(capacity = 2)
        history.add(SpeedSample(100.0, 0.0))
        history.clear()

        assertTrue(history.points().isEmpty())
        assertEquals(0.0, history.peak(), DELTA)
    }

    @Test
    fun zeroCapacityIgnoresSamples() {
        val history = SpeedHistory(capacity = 0)
        history.add(SpeedSample(100.0, 0.0))

        assertTrue(history.points().isEmpty())
    }

    private companion object {
        const val DELTA = 0.001
    }
}
