package su.svwin.vpn

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.HostPort
import su.svwin.data.Ipv6Capability
import su.svwin.data.Ipv6CapabilityCache
import su.svwin.data.SecretCipher
import su.svwin.data.SettingsRepository

@OptIn(ExperimentalCoroutinesApi::class)
class Ipv6ProbeTest {

    private val server = HealthServer(
        tag = "s1",
        name = "Server 1",
        config = """{"outbounds":[{"tag":"s1","protocol":"vless",""" +
            """"settings":{"vnext":[{"address":"vpn.example","port":8443}]}}]}""",
    )

    /** Same server on another port: the in-flight registry is keyed by endpoint. */
    private fun serverOnPort(port: Int) = server.copy(
        config = """{"outbounds":[{"tag":"s1","protocol":"vless",""" +
            """"settings":{"vnext":[{"address":"vpn.example","port":$port}]}}]}""",
    )

    private val cipher = object : SecretCipher {
        override fun encrypt(plain: String, purpose: String): ByteArray = plain.toByteArray()

        override fun decrypt(cipher: ByteArray, purpose: String): String =
            cipher.toString(Charsets.UTF_8)

        override fun decryptLegacy(cipher: ByteArray): String = cipher.toString(Charsets.UTF_8)
    }

    // --- report parsing -----------------------------------------------------

    @Test
    fun parsesASuccessfulReport() {
        val result = parseIpv6ProbeReport("""{"ok":true,"ms":42,"error":null}""")

        assertEquals(Ipv6ProbeResult.ok(42), result)
    }

    @Test
    fun parsesATimeoutAsAFailureWithItsReason() {
        val result = parseIpv6ProbeReport(
            """{"ok":false,"ms":-1,"error":"connection timed out"}""",
        )

        assertFalse(result.ok)
        assertEquals(0, result.latencyMs)
        assertEquals("connection timed out", result.detail)
    }

    @Test
    fun malformedOrEmptyReportsAreFailures() {
        assertFalse(parseIpv6ProbeReport("").ok)
        assertFalse(parseIpv6ProbeReport("{not json").ok)
        assertFalse(parseIpv6ProbeReport("""{"ok":false,"ms":0}""").ok)
    }

    // --- native probe -------------------------------------------------------

    @Test
    fun nativeProbeMapsTheReportAndPassesTheTarget() = runTest {
        val calls = mutableListOf<List<Any>>()
        val probe = NativeIpv6Probe(timeoutMs = 900L) { outbound, host, port, timeout ->
            calls += listOf(outbound, host, port, timeout)
            """{"ok":true,"ms":17,"error":null}"""
        }

        val result = probe.probe(server)

        assertEquals(Ipv6ProbeResult.ok(17), result)
        val call = calls.single()
        assertEquals(IPV6_PROBE_HOST, call[1])
        assertEquals(IPV6_PROBE_PORT, call[2])
        assertEquals(900L, call[3])
        assertTrue((call[0] as String).contains("vpn.example"))
    }

    @Test
    fun nativeProbeReportsACallFailureInsteadOfThrowing() = runTest {
        val runtime = NativeIpv6Probe { _, _, _, _ -> error("boom") }
        val linkage = NativeIpv6Probe { _, _, _, _ -> throw UnsatisfiedLinkError("missing") }

        assertFalse(runtime.probe(server).ok)
        assertFalse(linkage.probe(server).ok)
        assertEquals("boom", runtime.probe(server).detail)
    }

    @Test
    fun nativeProbeWithoutAnOutboundRecordIsAFailure() = runTest {
        val probe = NativeIpv6Probe { _, _, _, _ -> error("must not be called") }

        assertFalse(probe.probe(HealthServer(tag = "x", name = null, config = "{}")).ok)
    }

    // --- coordinator: never blocks, dedups, records --------------------------

    @Test
    fun requestReturnsImmediatelyAndDedupsWhileTheProbeRuns() = runTest {
        val gate = CompletableDeferred<Ipv6ProbeResult>()
        var calls = 0
        val recorded = mutableListOf<Pair<String, Ipv6ProbeResult>>()
        val coordinator = Ipv6ProbeCoordinator(
            scope = this,
            probe = {
                calls += 1
                gate.await()
            },
            onResult = { healthServer, result, _ -> recorded += healthServer.tag to result },
        )

        coordinator.request(server)
        runCurrent()
        coordinator.request(server)
        runCurrent()

        assertEquals("one probe per endpoint in flight", 1, calls)
        assertTrue("nothing is awaited or recorded yet", recorded.isEmpty())

        gate.complete(Ipv6ProbeResult.ok(5))
        advanceUntilIdle()

        assertEquals(listOf("s1" to Ipv6ProbeResult.ok(5)), recorded)
    }

    @Test
    fun aFinishedProbeCanRunAgain() = runTest {
        var calls = 0
        val coordinator = Ipv6ProbeCoordinator(
            scope = this,
            probe = {
                calls += 1
                Ipv6ProbeResult.ok(1)
            },
            onResult = { _, _, _ -> },
        )

        coordinator.request(server)
        advanceUntilIdle()
        coordinator.request(server)
        advanceUntilIdle()

        assertEquals(2, calls)
    }

    /**
     * A restart replaces the coordinator, not the endpoint: the probe that is
     * still in the native call answers the new session's request too. Its
     * result is cached (the endpoint was measured) but not counted into the
     * new session, and no second probe is started meanwhile.
     */
    @Test
    fun aRestartSharesTheInFlightProbeAndDoesNotCountItsResult() = runTest {
        val restarted = serverOnPort(9443)
        val gate = CompletableDeferred<Ipv6ProbeResult>()
        var calls = 0
        val oldResults = mutableListOf<Triple<String, Ipv6ProbeResult, Boolean>>()
        val newResults = mutableListOf<Triple<String, Ipv6ProbeResult, Boolean>>()
        val old = Ipv6ProbeCoordinator(
            scope = this,
            probe = {
                calls += 1
                gate.await()
            },
            onResult = { s, r, counted -> oldResults += Triple(s.tag, r, counted) },
        )
        val new = Ipv6ProbeCoordinator(
            scope = this,
            probe = {
                calls += 1
                Ipv6ProbeResult.ok(2)
            },
            onResult = { s, r, counted -> newResults += Triple(s.tag, r, counted) },
        )

        old.request(restarted)
        runCurrent()
        old.close() // the service restarts the tunnel
        new.request(restarted)
        runCurrent()
        assertEquals("the in-flight probe is shared across the restart", 1, calls)

        gate.complete(Ipv6ProbeResult.ok(5))
        advanceUntilIdle()

        assertEquals(
            "the stale result fills the cache but does not count",
            listOf(Triple("s1", Ipv6ProbeResult.ok(5), false)),
            oldResults,
        )
        assertTrue("no duplicate probe for the new session", newResults.isEmpty())

        // Once the native call is back, the endpoint can be probed again.
        new.request(restarted)
        advanceUntilIdle()
        assertEquals(2, calls)
        assertEquals(listOf(Triple("s1", Ipv6ProbeResult.ok(2), true)), newResults)
    }

    @Test
    fun aClosedCoordinatorStartsNothing() = runTest {
        var calls = 0
        val coordinator = Ipv6ProbeCoordinator(
            scope = this,
            probe = {
                calls += 1
                Ipv6ProbeResult.ok(1)
            },
            onResult = { _, _, _ -> },
        )

        coordinator.close()
        coordinator.request(server)
        advanceUntilIdle()

        assertEquals(0, calls)
    }

    /**
     * A request racing the end of the service can reach `scope.launch` after
     * the scope was cancelled: the block never runs, so a cleanup that lives
     * only inside the block never runs either. The endpoint must still be free
     * for the next session's probe.
     */
    @Test
    fun aRequestOnACancelledScopeReleasesTheEndpoint() = runTest {
        // A dispatched (non-Unconfined) dispatcher is what the service scope
        // uses: the cancellation of a never-started coroutine is resumed as a
        // queued task, so the release is asynchronous but must still happen.
        val cancelled = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler),
        )
        cancelled.cancel()
        var calls = 0
        val probe = Ipv6Probe {
            calls += 1
            Ipv6ProbeResult.ok(1)
        }
        val restarted = serverOnPort(7443)

        Ipv6ProbeCoordinator(cancelled, probe) { _, _, _ -> }.request(restarted)
        advanceUntilIdle() // the queued cancellation completes the job
        // Nothing may run for the cancelled scope, but it must not keep the
        // endpoint marked as in flight: the next session probes it again.
        Ipv6ProbeCoordinator(this, probe) { _, _, _ -> }.request(restarted)
        advanceUntilIdle()

        assertEquals(1, calls)
    }

    // --- recording ----------------------------------------------------------

    @Test
    fun aProbeResultIsCachedPerEndpointAndCounted() = runTest {
        VpnState.health.value = HealthState()
        val store = FakeDataStore()
        val repository = SettingsRepository(store, cipher)
        val key = Ipv6CapabilityCache.key(HostPort("vpn.example", 8443))

        recordIpv6Probe(repository, server, Ipv6ProbeResult.ok(12), nowMs = 1234L)

        assertEquals(Ipv6Capability(ok = true, checkedAtMs = 1234L), repository.ipv6Capability(key))
        assertEquals(1, VpnState.health.value.ipv6Probes)
        assertEquals(1, VpnState.health.value.ipv6Ok)
        assertTrue(VpnState.health.value.events.last().startsWith("ipv6-probe"))
    }

    @Test
    fun aFailedProbeOverwritesTheCacheEntry() = runTest {
        VpnState.health.value = HealthState()
        val repository = SettingsRepository(FakeDataStore(), cipher)
        val key = Ipv6CapabilityCache.key(HostPort("vpn.example", 8443))
        repository.recordIpv6Capability(key, Ipv6Capability(ok = true, checkedAtMs = 1))

        recordIpv6Probe(
            repository,
            server,
            Ipv6ProbeResult.failed(1200, "connection timed out"),
            nowMs = 2000L,
        )

        assertEquals(Ipv6Capability(ok = false, checkedAtMs = 2000L), repository.ipv6Capability(key))
        assertEquals(0, VpnState.health.value.ipv6Ok)
        assertTrue(VpnState.health.value.events.last().contains("error=connection timed out"))
    }

    /**
     * Result of a probe requested by the session before the restart: the
     * endpoint measurement is still valid for the cache, but the counters of
     * the new session must start clean.
     */
    @Test
    fun aStaleProbeFillsTheCacheWithoutCounting() = runTest {
        VpnState.health.value = HealthState()
        val repository = SettingsRepository(FakeDataStore(), cipher)
        val key = Ipv6CapabilityCache.key(HostPort("vpn.example", 8443))

        recordIpv6Probe(
            repository,
            server,
            Ipv6ProbeResult.ok(12),
            nowMs = 1234L,
            countInSession = false,
        )

        assertEquals(Ipv6Capability(ok = true, checkedAtMs = 1234L), repository.ipv6Capability(key))
        assertEquals("a stale probe must not count into the next session", 0, VpnState.health.value.ipv6Probes)
        assertEquals(0, VpnState.health.value.ipv6Ok)
    }

    private class FakeDataStore(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
        private val state = MutableStateFlow(initial)

        override val data: Flow<Preferences> = state

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }
}
