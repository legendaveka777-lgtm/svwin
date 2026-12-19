package su.svwin.ui.stats

/** One 1 Hz speed sample of the tunnel. */
data class SpeedSample(
    val rxBytesPerSecond: Double = 0.0,
    val txBytesPerSecond: Double = 0.0,
) {
    val isZero: Boolean
        get() = rxBytesPerSecond <= 0.0 && txBytesPerSecond <= 0.0
}

/**
 * Smooths a rate sample with an exponential moving average.
 *
 * Non-finite or negative input is treated as zero: a broken counter must not
 * poison the series with NaN, which would make the sparkline disappear.
 */
fun smoothRate(previous: Double, sample: Double, alpha: Double = DEFAULT_ALPHA): Double {
    val safeSample = if (sample.isFinite() && sample > 0.0) sample else 0.0
    val safePrevious = if (previous.isFinite() && previous > 0.0) previous else 0.0
    if (safePrevious == 0.0) return safeSample
    val weight = alpha.coerceIn(0.0, 1.0)
    return weight * safeSample + (1 - weight) * safePrevious
}

/**
 * Fixed-size ring of recent speed samples feeding the sparkline.
 *
 * Old samples fall out one by one, so the chart always shows the newest
 * [capacity] seconds and never grows without bound during a long session.
 */
class SpeedHistory(private val capacity: Int = DEFAULT_CAPACITY) {
    private val items = ArrayDeque<SpeedSample>()

    fun add(sample: SpeedSample) {
        if (capacity <= 0) return
        items.addLast(
            SpeedSample(
                rxBytesPerSecond = sanitize(sample.rxBytesPerSecond),
                txBytesPerSecond = sanitize(sample.txBytesPerSecond),
            ),
        )
        while (items.size > capacity) items.removeFirst()
    }

    fun clear() = items.clear()

    fun points(): List<SpeedSample> = items.toList()

    /** Highest rx or tx value in the window; 0 when the window is empty or idle. */
    fun peak(): Double = items.maxOfOrNull { maxOf(it.rxBytesPerSecond, it.txBytesPerSecond) } ?: 0.0

    /**
     * rx and tx series scaled against the same peak, so the two lines keep
     * their relative height. All-zero (or empty) history maps to flat zeros.
     */
    fun normalized(): Pair<List<Float>, List<Float>> {
        val max = peak()
        if (max <= 0.0) {
            return items.map { 0f } to items.map { 0f }
        }
        return items.map { (it.rxBytesPerSecond / max).toFloat() } to
            items.map { (it.txBytesPerSecond / max).toFloat() }
    }

    private fun sanitize(value: Double): Double = if (value.isFinite() && value > 0.0) value else 0.0

    companion object {
        const val DEFAULT_CAPACITY = 60
    }
}

const val DEFAULT_ALPHA = 0.3
