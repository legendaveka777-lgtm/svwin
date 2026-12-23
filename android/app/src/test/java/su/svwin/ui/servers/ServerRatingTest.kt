package su.svwin.ui.servers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerRatingTest {

    @Test
    fun latencyScoreHitsEveryReferencePoint() {
        assertEquals(100, ServerRating.latencyScore(0))
        assertEquals(100, ServerRating.latencyScore(30))
        assertEquals(90, ServerRating.latencyScore(60))
        assertEquals(80, ServerRating.latencyScore(100))
        assertEquals(70, ServerRating.latencyScore(150))
        assertEquals(55, ServerRating.latencyScore(250))
        assertEquals(40, ServerRating.latencyScore(400))
        assertEquals(20, ServerRating.latencyScore(700))
        assertEquals(0, ServerRating.latencyScore(1000))
        assertEquals(0, ServerRating.latencyScore(2000))
        assertNull(ServerRating.latencyScore(null))
    }

    @Test
    fun latencyScoreIsLinearBetweenPoints() {
        // Halfway 30->60 (100->90) and 100->150 (80->70).
        assertEquals(95, ServerRating.latencyScore(45))
        assertEquals(75, ServerRating.latencyScore(125))
    }

    @Test
    fun speedScoreRisesLogarithmicallyAndSaturates() {
        assertEquals(0, ServerRating.speedScore(0.0))
        assertEquals(18, ServerRating.speedScore(2.0))
        assertEquals(46, ServerRating.speedScore(10.0))
        assertEquals(83, ServerRating.speedScore(50.0))
        assertEquals(100, ServerRating.speedScore(100.0))
        assertEquals(100, ServerRating.speedScore(1000.0))
    }

    @Test
    fun invalidSpeedsHaveNoScore() {
        assertNull(ServerRating.speedScore(null))
        assertNull(ServerRating.speedScore(-1.0))
        assertNull(ServerRating.speedScore(Double.NaN))
        assertNull(ServerRating.speedScore(Double.POSITIVE_INFINITY))
    }

    @Test
    fun stabilityPenaltyGrowsWithJitterAndCapsAtTwenty() {
        assertEquals(0, ServerRating.stabilityPenalty(null))
        assertEquals(0, ServerRating.stabilityPenalty(0))
        assertEquals(0, ServerRating.stabilityPenalty(9))
        assertEquals(1, ServerRating.stabilityPenalty(10))
        assertEquals(5, ServerRating.stabilityPenalty(50))
        assertEquals(20, ServerRating.stabilityPenalty(200))
        assertEquals(20, ServerRating.stabilityPenalty(5000))
    }

    @Test
    fun gradeFollowsTheScoreBands() {
        assertEquals(ServerGrade.UNKNOWN, ServerRating.grade(null))
        assertEquals(ServerGrade.EXCELLENT, ServerRating.grade(80))
        assertEquals(ServerGrade.GOOD, ServerRating.grade(79))
        assertEquals(ServerGrade.GOOD, ServerRating.grade(60))
        assertEquals(ServerGrade.FAIR, ServerRating.grade(59))
        assertEquals(ServerGrade.FAIR, ServerRating.grade(40))
        assertEquals(ServerGrade.POOR, ServerRating.grade(39))
        assertEquals(ServerGrade.POOR, ServerRating.grade(0))
    }

    @Test
    fun combinedScoreWeighsLatencySpeedAndJitter() {
        // rtt 60 -> 90, 10 Mbps -> 46, jitter 100 -> -10:
        // 0.6*90 + 0.4*46 - 10 = 62.4, rounded to 62.
        val rated = ServerRating.compute(rttMs = 60, mbps = 10.0, jitterMs = 100, samples = 3)

        assertEquals(62, rated.score)
        assertEquals(ServerGrade.GOOD, rated.grade)
        assertEquals(60L, rated.rttMs)
        assertEquals(100L, rated.jitterMs)
        assertEquals(10.0, rated.mbps!!, 0.0)
    }

    @Test
    fun withoutSpeedOnlyLatencyAndJitterCount() {
        // 90 - 10 = 80.
        assertEquals(
            80,
            ServerRating.compute(rttMs = 60, mbps = null, jitterMs = 100, samples = 2).score,
        )
    }

    @Test
    fun scoreIsClampedTo0And100() {
        assertEquals(
            100,
            ServerRating.compute(rttMs = 10, mbps = 100.0, jitterMs = null, samples = 2).score,
        )
        assertEquals(
            0,
            ServerRating.compute(rttMs = 2000, mbps = null, jitterMs = 500, samples = 2).score,
        )
    }

    @Test
    fun noRttMeansNoScore() {
        val rated = ServerRating.compute(rttMs = null, mbps = 100.0, jitterMs = null, samples = 2)

        assertNull(rated.score)
        assertEquals(ServerGrade.UNKNOWN, rated.grade)
        assertFalse(rated.measured)
    }

    @Test
    fun aSingleSampleIsProvisional() {
        assertTrue(
            ServerRating.compute(rttMs = 100, mbps = null, jitterMs = null, samples = 1).provisional,
        )
        assertFalse(
            ServerRating.compute(rttMs = 100, mbps = null, jitterMs = null, samples = 2).provisional,
        )
    }

    @Test
    fun okStateUsesServerRttAndTcpSampleSpread() {
        val state = PingState.Ok(ms = 120, tcpMs = 60, tcpSamples = listOf(50L, 70L, 60L))

        val rated = ServerRating.compute(state)

        assertEquals(60L, rated.rttMs)
        assertEquals(20L, rated.jitterMs)
        assertEquals(3, rated.confidence)
        assertEquals(88, rated.score) // latency 90 minus a 2 point jitter penalty
        assertEquals(ServerGrade.EXCELLENT, rated.grade)
        assertTrue(rated.measured)
        assertFalse(rated.provisional)
    }

    @Test
    fun aTcpOnlyAnswerIsMeasuredButProvisional() {
        val rated = ServerRating.compute(PingState.Ok(30, realFailure = PingFailure.TIMEOUT))

        assertEquals(100, rated.score)
        assertEquals(1, rated.confidence)
        assertNull(rated.jitterMs)
        assertTrue(rated.measured)
        assertTrue(rated.provisional)
    }

    @Test
    fun statesWithoutAnAnswerHaveNoRating() {
        val noData = ServerRating(null, ServerGrade.UNKNOWN, 0, null, null, null)

        listOf(
            null,
            PingState.Idle,
            PingState.Checking,
            PingState.Unavailable,
            PingState.Failed(PingFailure.TIMEOUT),
        ).forEach { state ->
            val rated = ServerRating.compute(state, mbps = 50.0)

            assertEquals(noData, rated)
            assertFalse(rated.measured)
            assertFalse(rated.provisional)
        }
    }

    @Test
    fun rankingPrefersARealAnswerEvenWithAWorseScore() {
        assertTrue(ServerRating.compareForRanking(100, false, 10, 0, 40, true, 300, 1) > 0)
        assertTrue(ServerRating.compareForRanking(40, true, 300, 1, 100, false, 10, 0) < 0)
    }

    @Test
    fun rankingPrefersAMeasuredServer() {
        assertTrue(ServerRating.compareForRanking(10, false, 400, 0, null, false, null, 1) < 0)
        assertTrue(ServerRating.compareForRanking(null, false, null, 0, 10, false, 400, 1) > 0)
    }

    @Test
    fun rankingPrefersTheHigherScoreThenTheLowerRttThenTheLowerIndex() {
        assertTrue(ServerRating.compareForRanking(80, true, 50, 0, 60, true, 10, 1) < 0)
        assertTrue(ServerRating.compareForRanking(80, true, 50, 0, 80, true, 10, 1) > 0)
        assertTrue(ServerRating.compareForRanking(80, true, 10, 0, 80, true, 10, 1) < 0)
        assertEquals(0, ServerRating.compareForRanking(80, true, 10, 2, 80, true, 10, 2))
    }
}
