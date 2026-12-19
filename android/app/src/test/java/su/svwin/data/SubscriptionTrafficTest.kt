package su.svwin.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Remaining allowance math and the mapping from `subscription-userinfo`. */
class SubscriptionTrafficTest {

    @Test
    fun remainingSubtractsProviderUsage() {
        val traffic = SubscriptionTraffic(totalBytes = 100, usedBytes = 30)
        assertEquals(70L, traffic.remainingAfter())
    }

    @Test
    fun remainingAlsoSubtractsLiveSessionBytes() {
        val traffic = SubscriptionTraffic(totalBytes = 100, usedBytes = 30)
        assertEquals(45L, traffic.remainingAfter(sessionBytes = 25))
    }

    @Test
    fun remainingNeverGoesNegative() {
        val traffic = SubscriptionTraffic(totalBytes = 100, usedBytes = 90)
        assertEquals(0L, traffic.remainingAfter(sessionBytes = 50))
    }

    @Test
    fun missingTotalMeansUnknown() {
        assertNull(SubscriptionTraffic(usedBytes = 10).remainingAfter())
        assertNull(SubscriptionTraffic(usedBytes = 10).usedFractionAfter())
    }

    @Test
    fun zeroTotalMeansUnlimited() {
        val traffic = SubscriptionTraffic(totalBytes = 0, usedBytes = 10)
        assertTrue(traffic.unlimited)
        assertNull(traffic.remainingAfter())
        assertNull(traffic.usedFractionAfter())
    }

    @Test
    fun missingUsedCountsAsZero() {
        val traffic = SubscriptionTraffic(totalBytes = 100)
        assertEquals(100L, traffic.remainingAfter())
        assertEquals(0f, traffic.usedFractionAfter())
    }

    @Test
    fun usedFractionIsClamped() {
        assertEquals(0.25f, SubscriptionTraffic(totalBytes = 100, usedBytes = 25).usedFractionAfter())
        assertEquals(
            1f,
            SubscriptionTraffic(totalBytes = 100, usedBytes = 25).usedFractionAfter(sessionBytes = 500),
        )
    }

    @Test
    fun sessionBytesNeverOverflow() {
        val traffic = SubscriptionTraffic(totalBytes = Long.MAX_VALUE, usedBytes = Long.MAX_VALUE - 5)
        assertEquals(0L, traffic.remainingAfter(sessionBytes = Long.MAX_VALUE))
        assertEquals(1f, traffic.usedFractionAfter(sessionBytes = Long.MAX_VALUE))
    }

    @Test
    fun expiryIsComparedWithNow() {
        val traffic = SubscriptionTraffic(expireEpochSeconds = 1_000)
        assertFalse(traffic.isExpired(nowEpochSeconds = 999))
        assertTrue(traffic.isExpired(nowEpochSeconds = 1_000))
        assertFalse(SubscriptionTraffic().isExpired(nowEpochSeconds = 1_000))
        assertFalse(SubscriptionTraffic(expireEpochSeconds = 0).isExpired(nowEpochSeconds = 1_000))
    }

    @Test
    fun userinfoMapsAllCounters() {
        val traffic = SubscriptionUserinfo(
            upload = 5,
            download = 7,
            total = 100,
            expire = 2_000,
        ).toTraffic(updatedAtMillis = 42)

        assertEquals(100L, traffic.totalBytes)
        assertEquals(12L, traffic.usedBytes)
        assertEquals(2_000L, traffic.expireEpochSeconds)
        assertEquals(42L, traffic.updatedAtMillis)
    }

    @Test
    fun userinfoWithoutUsageKeepsUsedUnknown() {
        val traffic = SubscriptionUserinfo(total = 100).toTraffic()
        assertNull(traffic.usedBytes)
        assertEquals(100L, traffic.remainingAfter())
    }

    @Test
    fun userinfoWithOnlyOneCounterStillSums() {
        assertEquals(9L, SubscriptionUserinfo(upload = 9).toTraffic().usedBytes)
        assertEquals(4L, SubscriptionUserinfo(download = 4).toTraffic().usedBytes)
    }
}
