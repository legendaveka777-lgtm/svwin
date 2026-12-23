package su.svwin.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the refresh arithmetic to the same numbers as the Rust scheduler
 * (`crates/svwin-subscription/src/refresh.rs`): clamp 15 min..7 days,
 * 12 h default, ±10 % jitter, backoff 1 min → 24 h.
 */
class SubscriptionRefreshPolicyTest {

    private val hour = 60 * 60 * 1000L
    private val minute = 60 * 1000L

    @Test
    fun effectiveIntervalDefaultsAndClamps() {
        assertEquals(12 * hour, SubscriptionRefreshPolicy.effectiveIntervalMillis(null))
        assertEquals(12 * hour, SubscriptionRefreshPolicy.effectiveIntervalMillis(12))
        assertEquals(hour, SubscriptionRefreshPolicy.effectiveIntervalMillis(1))
        assertEquals(15 * minute, SubscriptionRefreshPolicy.effectiveIntervalMillis(0))
        assertEquals(7 * 24 * hour, SubscriptionRefreshPolicy.effectiveIntervalMillis(24 * 365))
    }

    @Test
    fun jitterIsBoundedAndClamped() {
        val interval = hour
        assertEquals(interval, SubscriptionRefreshPolicy.applyJitter(interval, 0.0))
        assertEquals(3960_000L, SubscriptionRefreshPolicy.applyJitter(interval, 0.10))
        assertEquals(3240_000L, SubscriptionRefreshPolicy.applyJitter(interval, -0.10))
        assertEquals(3960_000L, SubscriptionRefreshPolicy.applyJitter(interval, 5.0))
        assertEquals(3240_000L, SubscriptionRefreshPolicy.applyJitter(interval, -5.0))
        assertEquals(interval, SubscriptionRefreshPolicy.applyJitter(interval, Double.NaN))
    }

    @Test
    fun jitterFromSeedIsDeterministicAndBounded() {
        for (seed in 0L..511L) {
            val fraction = SubscriptionRefreshPolicy.jitterFractionFromSeed(seed)
            assertEquals(fraction, SubscriptionRefreshPolicy.jitterFractionFromSeed(seed), 0.0)
            assertTrue("seed $seed: $fraction", fraction >= -0.10 && fraction <= 0.10)
        }
    }

    @Test
    fun backoffGrowsExponentiallyAndCapsAtADay() {
        assertEquals(0L, SubscriptionRefreshPolicy.backoffMillis(0))
        assertEquals(minute, SubscriptionRefreshPolicy.backoffMillis(1))
        assertEquals(2 * minute, SubscriptionRefreshPolicy.backoffMillis(2))
        assertEquals(4 * minute, SubscriptionRefreshPolicy.backoffMillis(3))
        assertEquals(8 * minute, SubscriptionRefreshPolicy.backoffMillis(4))
        assertEquals(24 * 60 * minute, SubscriptionRefreshPolicy.backoffMillis(100))
        var previous = 0L
        for (failures in 1..20) {
            val delay = SubscriptionRefreshPolicy.backoffMillis(failures)
            assertTrue("backoff must not shrink at $failures", delay >= previous)
            previous = delay
        }
    }

    @Test
    fun isDueNeedsDueTimeAndNetwork() {
        val now = 1_000_000L
        // Persisted next due decides.
        assertFalse(SubscriptionRefreshPolicy.isDue(now, now + 1, now - hour, 12, hasNetwork = true))
        assertTrue(SubscriptionRefreshPolicy.isDue(now, now, now - hour, 12, hasNetwork = true))
        // Overdue but offline: deferred, not dropped.
        assertFalse(SubscriptionRefreshPolicy.isDue(now, now - 1, now - hour, 12, hasNetwork = false))
        // No persisted due: counted from the last fetch.
        assertTrue(SubscriptionRefreshPolicy.isDue(now, null, now - 12 * hour, 12, hasNetwork = true))
        assertFalse(SubscriptionRefreshPolicy.isDue(now, null, now - hour, 12, hasNetwork = true))
        // Nothing saved: never due.
        assertFalse(SubscriptionRefreshPolicy.isDue(now, null, null, null, hasNetwork = true))
    }

    @Test
    fun nextAfterSuccessResetsToTheJitteredInterval() {
        val now = 5_000L
        assertEquals(now + 2 * hour, SubscriptionRefreshPolicy.nextAfterSuccess(now, 2, 0.0))
        assertEquals(now + 7920_000L, SubscriptionRefreshPolicy.nextAfterSuccess(now, 2, 0.10))
    }

    @Test
    fun nextAfterFailureAddsTheBackoff() {
        val now = 5_000L
        assertEquals(now + minute, SubscriptionRefreshPolicy.nextAfterFailure(now, 1))
        assertEquals(now + 2 * minute, SubscriptionRefreshPolicy.nextAfterFailure(now, 2))
    }

    @Test
    fun recordOverloadsUseTheRecordsOwnValues() {
        val now = 10 * hour
        val record = SubscriptionRecord(
            id = "r",
            loaded = LoadedSubscription(meta = SubscriptionMeta(updateIntervalHours = 2)),
            updatedAt = now - 3 * hour,
            nextRefreshAtMillis = now + minute,
            refreshFailures = 2,
        )
        assertFalse(SubscriptionRefreshPolicy.isDue(record, now, hasNetwork = true))
        assertTrue(SubscriptionRefreshPolicy.isDue(record, now + minute, hasNetwork = true))
        // Overdue but offline: deferred, not dropped.
        assertFalse(SubscriptionRefreshPolicy.isDue(record, now + minute, hasNetwork = false))
        assertEquals(now + minute, SubscriptionRefreshPolicy.effectiveNextDue(record))
        assertEquals(now + 2 * hour, SubscriptionRefreshPolicy.nextAfterSuccess(record, now, 0.0))
    }

    @Test
    fun dueRecordsFiltersEachRecordByItsOwnSchedule() {
        val now = 100_000L
        val due = SubscriptionRecord(id = "due", updatedAt = now - hour, nextRefreshAtMillis = now - 1)
        val later = SubscriptionRecord(id = "later", updatedAt = now - hour, nextRefreshAtMillis = now + 1)

        assertEquals(
            listOf(due),
            SubscriptionRefreshPolicy.dueRecords(listOf(due, later), now, hasNetwork = true),
        )
        assertTrue(
            SubscriptionRefreshPolicy.dueRecords(listOf(due, later), now, hasNetwork = false).isEmpty(),
        )
    }

    @Test
    fun effectiveNextDueFallsBackToTheFetchTime() {
        val updatedAt = 1_000L
        val record = SubscriptionRecord(id = "r", updatedAt = updatedAt)

        assertEquals(
            SubscriptionRefreshPolicy.nextAfterSuccess(
                updatedAt,
                null,
                SubscriptionRefreshPolicy.jitterFractionFromSeed(updatedAt),
            ),
            SubscriptionRefreshPolicy.effectiveNextDue(record),
        )
        assertNull(SubscriptionRefreshPolicy.effectiveNextDue(SubscriptionRecord(id = "empty")))
    }
}
