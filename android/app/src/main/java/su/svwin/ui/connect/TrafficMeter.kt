package su.svwin.ui.connect

import androidx.compose.runtime.Immutable

/** Smoothed traffic rates derived from two consecutive [VpnStats] samples. */
@Immutable
data class TrafficSpeed(
    val rxBytesPerSecond: Double = 0.0,
    val txBytesPerSecond: Double = 0.0,
)

/**
 * Turns cumulative rx/tx counters into per-second rates with an exponential
 * moving average (alpha 0.3,  §5.5).
 */
class TrafficMeter(private val alpha: Double = DEFAULT_ALPHA) {

    private var lastRx: Long? = null
    private var lastTx: Long? = null
    private var emaRx = 0.0
    private var emaTx = 0.0
    private var hasRate = false

    fun update(rxBytes: Long, txBytes: Long, elapsedMs: Long): TrafficSpeed {
        val previousRx = lastRx
        val previousTx = lastTx
        lastRx = rxBytes
        lastTx = txBytes
        if (previousRx == null || previousTx == null || elapsedMs <= 0) {
            return current()
        }
        val seconds = elapsedMs / 1000.0
        val rxRate = (rxBytes - previousRx).coerceAtLeast(0).toDouble() / seconds
        val txRate = (txBytes - previousTx).coerceAtLeast(0).toDouble() / seconds
        if (hasRate) {
            emaRx = alpha * rxRate + (1 - alpha) * emaRx
            emaTx = alpha * txRate + (1 - alpha) * emaTx
        } else {
            emaRx = rxRate
            emaTx = txRate
            hasRate = true
        }
        return current()
    }

    fun reset() {
        lastRx = null
        lastTx = null
        emaRx = 0.0
        emaTx = 0.0
        hasRate = false
    }

    private fun current() = TrafficSpeed(rxBytesPerSecond = emaRx, txBytesPerSecond = emaTx)

    companion object {
        const val DEFAULT_ALPHA = 0.3
    }
}
