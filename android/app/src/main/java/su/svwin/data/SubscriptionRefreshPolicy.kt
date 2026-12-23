package su.svwin.data

/**
 * When a saved remote subscription is refreshed in the background.
 *
 * Pure mirror of the Rust scheduler in `crates/svwin-subscription/refresh.rs`:
 * the provider's `profile-update-interval` (hours) is clamped to
 * 15 min..7 days with a 12 h default, jittered by at most ±10 %, and a
 * failed refresh backs off exponentially from 1 min to 24 h. Keeping the
 * arithmetic here (instead of a JNI round-trip) lets the WorkManager worker
 * decide locally; the unit tests pin the same numbers as the Rust ones.
 */
object SubscriptionRefreshPolicy {

    const val DEFAULT_INTERVAL_HOURS: Long = 12
    const val MIN_INTERVAL_MILLIS: Long = 15 * 60 * 1000L
    const val MAX_INTERVAL_MILLIS: Long = 7 * 24 * 60 * 60 * 1000L
    const val BACKOFF_BASE_MILLIS: Long = 60 * 1000L
    const val BACKOFF_MAX_MILLIS: Long = 24 * 60 * 60 * 1000L
    const val JITTER_FRACTION: Double = 0.10

    /** Usable interval for an announced `updateIntervalHours` (`null` = absent). */
    fun effectiveIntervalMillis(updateIntervalHours: Long?): Long {
        if (updateIntervalHours == null) {
            return DEFAULT_INTERVAL_HOURS * 60 * 60 * 1000L
        }
        val millis = saturatingMul(updateIntervalHours.coerceAtLeast(0), 60 * 60 * 1000L)
        return millis.coerceIn(MIN_INTERVAL_MILLIS, MAX_INTERVAL_MILLIS)
    }

    /** [intervalMillis] shifted by [fraction], clamped to ±10 %; NaN means no jitter. */
    fun applyJitter(intervalMillis: Long, fraction: Double): Long {
        val clamped = if (fraction.isNaN() || fraction.isInfinite()) {
            0.0
        } else {
            fraction.coerceIn(-JITTER_FRACTION, JITTER_FRACTION)
        }
        val shifted = intervalMillis * (1.0 + clamped)
        return if (shifted.isFinite() && shifted > 0) shifted.toLong() else 0L
    }

    /** Deterministic jitter fraction in ±10 % for a seed (SplitMix64, as in Rust). */
    fun jitterFractionFromSeed(seed: Long): Double {
        var state = seed + -7046029254386353131L // 0x9E3779B97F4A7C15 signed
        state = (state xor (state ushr 30)) * -4658895280553007687L // 0xBF58476D1CE4E5B9
        state = (state xor (state ushr 27)) * -7723592293110705685L // 0x94D049BB133111EB
        val mixed = state xor (state ushr 31)
        val unit = (mixed ushr 11).toDouble() / (1L shl 53).toDouble()
        return (unit * 2.0 - 1.0) * JITTER_FRACTION
    }

    /** Jitter fraction for production scheduling, seeded from the wall clock. */
    fun randomJitterFraction(): Double =
        jitterFractionFromSeed(System.nanoTime() xor System.currentTimeMillis())

    /** Retry delay after [consecutiveFailures] failures: 1 min, 2 min, … capped at 24 h. */
    fun backoffMillis(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 0) return 0
        val shift = (consecutiveFailures - 1).coerceAtMost(62)
        val millis = saturatingMul(BACKOFF_BASE_MILLIS, 1L shl shift)
        return minOf(millis, BACKOFF_MAX_MILLIS)
    }

    /** Next due time after a successful fetch at [nowMillis]. */
    fun nextAfterSuccess(nowMillis: Long, updateIntervalHours: Long?, jitterFraction: Double): Long =
        saturatingAdd(nowMillis, applyJitter(effectiveIntervalMillis(updateIntervalHours), jitterFraction))

    /** Next due time after the [consecutiveFailures]-th failed fetch at [nowMillis]. */
    fun nextAfterFailure(nowMillis: Long, consecutiveFailures: Int): Long =
        saturatingAdd(nowMillis, backoffMillis(consecutiveFailures))

    /**
     * Whether a background refresh should run now.
     *
     * Offline is never due (the overdue state is kept, so the refresh fires
     * when the network returns). With a persisted [nextRefreshAtMillis] that
     * time decides; without one (subscription saved by an older version) the
     * interval is counted from [updatedAtMillis]. Nothing saved = not due.
     */
    fun isDue(
        nowMillis: Long,
        nextRefreshAtMillis: Long?,
        updatedAtMillis: Long?,
        updateIntervalHours: Long?,
        hasNetwork: Boolean,
    ): Boolean {
        if (!hasNetwork) return false
        if (nextRefreshAtMillis != null) return nowMillis >= nextRefreshAtMillis
        if (updatedAtMillis == null) return false
        return nowMillis - updatedAtMillis >= effectiveIntervalMillis(updateIntervalHours)
    }

    /** Convenience overload reading a persisted [SubscriptionState]. */
    fun isDue(state: SubscriptionState, nowMillis: Long, hasNetwork: Boolean): Boolean =
        isDue(
            nowMillis = nowMillis,
            nextRefreshAtMillis = state.nextRefreshAtMillis,
            updatedAtMillis = state.updatedAt,
            updateIntervalHours = state.loaded?.meta?.updateIntervalHours,
            hasNetwork = hasNetwork,
        )

    /** Convenience overload reading one [SubscriptionRecord]'s own schedule. */
    fun isDue(record: SubscriptionRecord, nowMillis: Long, hasNetwork: Boolean): Boolean =
        isDue(
            nowMillis = nowMillis,
            nextRefreshAtMillis = record.nextRefreshAtMillis,
            updatedAtMillis = record.updatedAt,
            updateIntervalHours = record.loaded?.meta?.updateIntervalHours,
            hasNetwork = hasNetwork,
        )

    /** Records whose background refresh is due now, in their stored order. */
    fun dueRecords(
        records: List<SubscriptionRecord>,
        nowMillis: Long,
        hasNetwork: Boolean,
    ): List<SubscriptionRecord> = records.filter { isDue(it, nowMillis, hasNetwork) }

    /**
     * Persisted due time of [record], or one derived from its last fetch for a
     * snapshot saved before schedules existed; `null` without either.
     */
    fun effectiveNextDue(record: SubscriptionRecord): Long? {
        record.nextRefreshAtMillis?.let { return it }
        val updatedAt = record.updatedAt ?: return null
        return nextAfterSuccess(
            nowMillis = updatedAt,
            updateIntervalHours = record.loaded?.meta?.updateIntervalHours,
            jitterFraction = jitterFractionFromSeed(updatedAt),
        )
    }

    /** Next due time of [record] after a successful fetch, from its own meta. */
    fun nextAfterSuccess(
        record: SubscriptionRecord,
        nowMillis: Long,
        jitterFraction: Double,
    ): Long = nextAfterSuccess(
        nowMillis = nowMillis,
        updateIntervalHours = record.loaded?.meta?.updateIntervalHours,
        jitterFraction = jitterFraction,
    )

    private fun saturatingAdd(a: Long, b: Long): Long =
        if (b > 0 && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    private fun saturatingMul(a: Long, b: Long): Long =
        if (a > 0 && b > 0 && a > Long.MAX_VALUE / b) Long.MAX_VALUE else a * b
}
