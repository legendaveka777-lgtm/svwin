package su.svwin.ui.connect

import org.junit.Assert.assertEquals
import org.junit.Test

class TrafficMeterTest {

    @Test
    fun firstSampleHasNoRate() {
        val meter = TrafficMeter()

        val speed = meter.update(rxBytes = 1000, txBytes = 500, elapsedMs = 1000)

        assertEquals(0.0, speed.rxBytesPerSecond, DELTA)
        assertEquals(0.0, speed.txBytesPerSecond, DELTA)
    }

    @Test
    fun computesBytesPerSecondFromCounterDelta() {
        val meter = TrafficMeter()
        meter.update(rxBytes = 1000, txBytes = 500, elapsedMs = 0)

        val speed = meter.update(rxBytes = 3000, txBytes = 1500, elapsedMs = 2000)

        assertEquals(1000.0, speed.rxBytesPerSecond, DELTA)
        assertEquals(500.0, speed.txBytesPerSecond, DELTA)
    }

    @Test
    fun smoothsWithEma() {
        val meter = TrafficMeter(alpha = 0.3)
        meter.update(rxBytes = 0, txBytes = 0, elapsedMs = 0)
        meter.update(rxBytes = 1000, txBytes = 0, elapsedMs = 1000)

        val speed = meter.update(rxBytes = 3000, txBytes = 0, elapsedMs = 1000)

        // instantaneous 2000 B/s; 0.3 * 2000 + 0.7 * 1000 = 1300 B/s
        assertEquals(1300.0, speed.rxBytesPerSecond, DELTA)
    }

    @Test
    fun counterResetDoesNotProduceNegativeRate() {
        val meter = TrafficMeter()
        meter.update(rxBytes = 5000, txBytes = 0, elapsedMs = 0)

        val speed = meter.update(rxBytes = 100, txBytes = 0, elapsedMs = 1000)

        assertEquals(0.0, speed.rxBytesPerSecond, DELTA)
    }

    @Test
    fun resetForgetsThePreviousSample() {
        val meter = TrafficMeter()
        meter.update(rxBytes = 1000, txBytes = 0, elapsedMs = 0)
        meter.reset()

        val speed = meter.update(rxBytes = 2000, txBytes = 0, elapsedMs = 1000)

        assertEquals(0.0, speed.rxBytesPerSecond, DELTA)
    }

    private companion object {
        const val DELTA = 0.001
    }
}
