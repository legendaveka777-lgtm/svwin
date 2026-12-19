package su.svwin.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ServerRotationTest {

    private fun servers(count: Int): List<HealthServer> =
        (1..count).map { HealthServer(tag = "s$it", name = null, config = "{}") }

    private fun tags(list: List<HealthServer>): List<String> = list.map { it.tag }

    @Test
    fun firstCycleTriesTheHeadOfThePlanInOrder() {
        val rotation = ServerRotation(servers(5))

        assertEquals(listOf("s1", "s2", "s3"), tags(rotation.plan()))
        assertEquals(0, rotation.cursor)
    }

    @Test
    fun successContinuesAfterTheWorkingServer() {
        val rotation = ServerRotation(servers(5))

        val outcome = HealthCycle(rotation).onSuccess(attempt = 1, latencyMs = 120)

        assertEquals(HealthOutcome.Connected(servers(5)[1], 2, 120), outcome)
        assertEquals(2, rotation.cursor)
        assertEquals(listOf("s3", "s4", "s5"), tags(rotation.plan()))
    }

    @Test
    fun degradedSuccessIsMarkedAsNotEndToEnd() {
        val rotation = ServerRotation(servers(3))

        val outcome = HealthCycle(rotation).onSuccess(attempt = 0, latencyMs = 42, endToEnd = false)

        assertEquals(
            HealthOutcome.Connected(servers(3)[0], 1, 42, endToEnd = false),
            outcome,
        )
        assertEquals(1, rotation.cursor)
    }

    @Test
    fun exhaustedCycleAdvancesPastEveryAttempt() {
        val rotation = ServerRotation(servers(5))
        val cycle = HealthCycle(rotation)

        val outcome = cycle.onExhausted()

        assertEquals(HealthOutcome.Exhausted(3), outcome)
        assertEquals(3, rotation.cursor)
        assertEquals(listOf("s4", "s5", "s1"), tags(rotation.plan()))
    }

    @Test
    fun rotationWrapsAroundTheEndOfThePlan() {
        val rotation = ServerRotation(servers(4))
        rotation.onExhausted()

        assertEquals(listOf("s4", "s1", "s2"), tags(rotation.plan()))
        rotation.onExhausted()
        assertEquals(listOf("s3", "s4", "s1"), tags(rotation.plan()))
    }

    @Test
    fun planShorterThanTheBudgetUsesEveryServerOnce() {
        val rotation = ServerRotation(servers(2))

        assertEquals(2, rotation.attemptsPerCycle)
        assertEquals(listOf("s1", "s2"), tags(rotation.plan()))
        rotation.onExhausted()
        assertEquals(listOf("s1", "s2"), tags(rotation.plan()))
    }

    @Test
    fun singleServerStaysSelected() {
        val rotation = ServerRotation(servers(1))

        assertEquals(listOf("s1"), tags(rotation.plan()))
        rotation.onSuccess(0)
        assertEquals(listOf("s1"), tags(rotation.plan()))
        rotation.onExhausted()
        assertEquals(listOf("s1"), tags(rotation.plan()))
    }

    @Test
    fun zeroBudgetIsTreatedAsOne() {
        val rotation = ServerRotation(servers(3), maxAttempts = 0)

        assertEquals(1, rotation.attemptsPerCycle)
        assertEquals(listOf("s1"), tags(rotation.plan()))
    }

    @Test
    fun aLostConnectionIsRotatedPast() {
        val rotation = ServerRotation(servers(5))

        rotation.onConnectionLost(servers(5).first())

        // The failed server is not retried first: the rotation starts after it.
        assertEquals(listOf("s2", "s3", "s4"), tags(rotation.plan()))
    }

    @Test
    fun emptyPlanIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { ServerRotation(emptyList()) }
    }
}
