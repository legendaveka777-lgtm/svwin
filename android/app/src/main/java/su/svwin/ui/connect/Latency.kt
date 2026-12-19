package su.svwin.ui.connect

/** Quality buckets for the latency chip (§5.4). */
enum class LatencyQuality {
    EXCELLENT,
    GOOD,
    MEDIUM,
    POOR,
    UNKNOWN,
}

fun latencyQuality(ms: Long?): LatencyQuality = when {
    // A negative sample is not a fast link: it is a broken measurement.
    ms == null || ms < 0 -> LatencyQuality.UNKNOWN
    ms <= EXCELLENT_MAX_MS -> LatencyQuality.EXCELLENT
    ms <= GOOD_MAX_MS -> LatencyQuality.GOOD
    ms <= MEDIUM_MAX_MS -> LatencyQuality.MEDIUM
    else -> LatencyQuality.POOR
}

private const val EXCELLENT_MAX_MS = 80L
private const val GOOD_MAX_MS = 150L
private const val MEDIUM_MAX_MS = 300L
