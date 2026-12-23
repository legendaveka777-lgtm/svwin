package su.svwin.ui.servers

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.SubscriptionOutbound

@OptIn(ExperimentalCoroutinesApi::class)
class PingPoolTest {

    private val server = SubscriptionOutbound(
        "A",
        "vless",
        JSONObject("""{"settings":{"vnext":[{"address":"a.example.com","port":443}]}}"""),
    )

    @Test
    fun reachesSixteenConcurrentProbesButNeverMore() = runTest {
        val active = AtomicInteger()
        val maxActive = AtomicInteger()
        val probe = PingProbe { _, _, _ ->
            val now = active.incrementAndGet()
            maxActive.updateAndGet { current -> maxOf(current, now) }
            delay(10)
            active.decrementAndGet()
            PingState.Ok(20)
        }
        val results = ConcurrentHashMap<String, PingState>()

        PingPool(
            probe = probe,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        ).run(
            targets = (1..40).map { PingTarget("s$it", "s$it", "example.com", 443) },
            onResult = { tag, state -> results[tag] = state },
        )

        assertEquals(40, results.size)
        assertEquals(PingPool.MAX_PARALLEL, maxActive.get())
        assertEquals("max concurrency was ${maxActive.get()}", 16, maxActive.get())
    }

    @Test
    fun tcpBaselineIsReportedBeforeTheRealAnswer() = runTest {
        val gate = CompletableDeferred<PingState>()
        val results = mutableListOf<PingState>()
        val pool = PingPool(
            probe = PingProbe { _, _, _ -> gate.await() },
            tcpProbe = TcpProbe { _, _ ->
                PingState.Ok(10, realFailure = PingFailure.NOT_PROBED)
            },
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val job = launch {
            pool.run(listOf(PingTarget("A", "A", "example.com", 443))) { _, state ->
                results += state
            }
        }
        runCurrent()

        // The TCP baseline is on screen while the real probe is still running:
        // that is the fast ping the user sees on opening the list.
        val baseline = PingState.Ok(
            ms = 10,
            tcpMs = 10,
            realFailure = PingFailure.NOT_PROBED,
            tcpSamples = listOf(10L, 10L),
        )
        assertEquals(listOf(baseline), results)

        gate.complete(PingState.Ok(120, tcpMs = 10))
        job.join()
        assertEquals(
            listOf(
                baseline,
                PingState.Ok(120, tcpMs = 10),
            ),
            results,
        )
    }

    @Test
    fun openingTheListPingsOnlyTheSelectedServer() {
        val servers = (1..43).map { SubscriptionOutbound("s$it", "vless", null) }

        assertEquals(
            listOf("s7"),
            pingTargets(servers, "s7", PingTrigger.AUTO).map { it.tag },
        )
        assertEquals(43, pingTargets(servers, "s7", PingTrigger.USER).size)
        assertTrue(pingTargets(servers, null, PingTrigger.AUTO).isEmpty())
    }

    @Test
    fun failedRealProbeKeepsTheTcpBaseline() {
        val baseline = PingState.Ok(12, realFailure = PingFailure.NOT_PROBED)

        assertEquals(baseline, mergePingResult(baseline, PingState.Failed(PingFailure.TIMEOUT)))
        assertEquals(
            PingState.Ok(120, tcpMs = 12),
            mergePingResult(baseline, PingState.Ok(120, tcpMs = 12)),
        )
        // No baseline in this run: a failure stays a failure.
        assertEquals(
            PingState.Failed(PingFailure.ERROR),
            mergePingResult(null, PingState.Failed(PingFailure.ERROR)),
        )
    }

    @Test
    fun aTimedOutRealProbeLeavesTheTcpAnswerOnTheRow() = runTest {
        val controller = PingController(
            scope = this,
            pool = PingPool(
                probe = PingProbe { _, _, _ -> PingState.Failed(PingFailure.TIMEOUT) },
                tcpProbe = TcpProbe { _, _ ->
                    PingState.Ok(20, realFailure = PingFailure.NOT_PROBED)
                },
                dispatcher = UnconfinedTestDispatcher(testScheduler),
            ),
        )

        controller.test(listOf(server))
        advanceUntilIdle()

        assertEquals(
            PingState.Ok(
                ms = 20,
                tcpMs = 20,
                realFailure = PingFailure.NOT_PROBED,
                tcpSamples = listOf(20L, 20L),
            ),
            controller.states.value["A"],
        )
        assertFalse(controller.unavailable.value)
    }

    @Test
    fun cancelClearsCheckingAndDropsLateResults() = runTest {
        val gate = CompletableDeferred<PingState>()
        val controller = PingController(
            scope = this,
            pool = PingPool(
                probe = PingProbe { _, _, _ -> gate.await() },
                dispatcher = UnconfinedTestDispatcher(testScheduler),
            ),
        )

        controller.test(listOf(server))
        runCurrent()
        assertTrue(controller.running.value)
        assertEquals(PingState.Checking, controller.states.value["A"])

        controller.cancel()
        gate.complete(PingState.Ok(1))
        advanceUntilIdle()

        assertFalse(controller.running.value)
        assertEquals(PingState.Idle, controller.states.value["A"])
    }

    @Test
    fun newRunSupersedesPreviousAndIgnoresItsResult() = runTest {
        val gates = mutableListOf<CompletableDeferred<PingState>>()
        val controller = PingController(
            scope = this,
            pool = PingPool(
                probe = PingProbe { _, _, _ ->
                    val gate = CompletableDeferred<PingState>()
                    gates += gate
                    gate.await()
                },
                dispatcher = UnconfinedTestDispatcher(testScheduler),
            ),
        )

        controller.test(listOf(server))
        runCurrent()
        controller.test(listOf(server))
        runCurrent()
        assertEquals(2, gates.size)

        gates[0].complete(PingState.Ok(1))
        // runCurrent, not advanceUntilIdle: the second run is still waiting on
        // its gate and the run budget must not fast-forward it.
        runCurrent()
        assertEquals(PingState.Checking, controller.states.value["A"])

        gates[1].complete(PingState.Ok(2))
        advanceUntilIdle()
        assertEquals(PingState.Ok(2), controller.states.value["A"])
    }

    @Test
    fun controllerMarksServersWithoutEndpoint() = runTest {
        val controller = PingController(
            scope = this,
            pool = PingPool(
                probe = PingProbe { _, _, _ -> PingState.Ok(5) },
                dispatcher = UnconfinedTestDispatcher(testScheduler),
            ),
        )
        val shareLink = SubscriptionOutbound("B", "vless", null)

        controller.test(listOf(shareLink))
        advanceUntilIdle()

        assertEquals(
            PingState.Failed(PingFailure.NO_ENDPOINT),
            controller.states.value["B"],
        )
    }

    @Test
    fun controllerReportsNativePingUnavailable() = runTest {
        val controller = PingController(
            scope = this,
            pool = PingPool(
                probe = PingProbe { _, _, _ -> PingState.Unavailable },
                dispatcher = UnconfinedTestDispatcher(testScheduler),
            ),
        )

        controller.test(listOf(server))
        advanceUntilIdle()

        assertEquals(PingState.Unavailable, controller.states.value["A"])
        assertTrue(controller.unavailable.value)
        assertFalse(controller.running.value)
    }

    @Test
    fun duplicateNamesKeepTheirOwnResults() = runTest {
        val canadaA = SubscriptionOutbound(
            "🇨🇦 Канада",
            "vless",
            JSONObject("""{"settings":{"vnext":[{"address":"ca-a.example.com","port":443}]}}"""),
        )
        val canadaB = SubscriptionOutbound(
            "🇨🇦 Канада",
            "vless",
            JSONObject("""{"settings":{"vnext":[{"address":"ca-b.example.com","port":443}]}}"""),
        )
        val controller = PingController(
            scope = this,
            pool = PingPool(
                probe = PingProbe { host, _, _ ->
                    PingState.Ok(if (host == "ca-a.example.com") 40 else 300)
                },
                dispatcher = UnconfinedTestDispatcher(testScheduler),
            ),
        )

        controller.test(listOf(canadaA, canadaB))
        advanceUntilIdle()

        // Both servers keep their own answer: one shared tag must not collapse
        // them into a single entry (the old map had exactly one).
        assertEquals(2, controller.states.value.size)
        assertEquals(
            setOf(PingState.Ok(40), PingState.Ok(300)),
            controller.states.value.values.toSet(),
        )
        assertNotEquals(pingKey(canadaA), pingKey(canadaB))
        assertEquals(PingState.Ok(40), controller.states.value[pingKey(canadaA)])
        assertEquals(PingState.Ok(300), controller.states.value[pingKey(canadaB)])
    }

    @Test
    fun crashedProbeNeverLeavesServersChecking() = runTest {
        val controller = PingController(
            scope = this,
            pool = PingPool(
                probe = PingProbe { _, _, _ -> error("boom") },
                dispatcher = UnconfinedTestDispatcher(testScheduler),
            ),
        )

        controller.test(listOf(server))
        advanceUntilIdle()

        assertFalse(controller.running.value)
        assertTrue(controller.states.value.values.none { it == PingState.Checking })
        assertEquals(PingState.Failed(PingFailure.ERROR), controller.states.value["A"])
    }

    @Test
    fun tcpSamplesDropTheWarmupAndKeepTheMedian() {
        assertEquals(30L, medianLatency(listOf(50, 10, 30)))
        assertEquals(35L, medianLatency(listOf(10, 30, 40, 50)))
        assertEquals(null, medianLatency(emptyList()))

        // First sample is the warmup: 500 is dropped, median(30, 50) = 40;
        // the answered values are kept as samples for the jitter.
        assertEquals(
            PingState.Ok(
                ms = 40,
                tcpMs = 40,
                realFailure = PingFailure.NOT_PROBED,
                tcpSamples = listOf(30L, 50L),
            ),
            aggregateTcpSamples(listOf(PingState.Ok(500), PingState.Ok(30), PingState.Ok(50))),
        )
        // Every attempt failed: the last failure is kept, not a generic error.
        assertEquals(
            PingState.Failed(PingFailure.ERROR),
            aggregateTcpSamples(
                listOf(PingState.Failed(PingFailure.TIMEOUT), PingState.Failed(PingFailure.ERROR)),
            ),
        )
        assertEquals(PingState.Failed(PingFailure.ERROR), aggregateTcpSamples(emptyList()))
    }

    @Test
    fun theTcpBaselineIsTheMedianOfSeveralHandshakes() = runTest {
        val calls = AtomicInteger()
        val results = mutableListOf<PingState>()
        PingPool(
            probe = PingProbe { _, _, _ -> PingState.Failed(PingFailure.TIMEOUT) },
            tcpProbe = TcpProbe { _, _ ->
                PingState.Ok(
                    calls.incrementAndGet() * 10L,
                    realFailure = PingFailure.NOT_PROBED,
                )
            },
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        ).run(listOf(PingTarget("A", "A", "example.com", 443))) { _, state ->
            results += state
        }

        assertEquals(PingPool.TCP_ATTEMPTS, calls.get())
        // Samples 10, 20, 30: warmup 10 dropped, median(20, 30) = 25.
        assertEquals(
            PingState.Ok(
                ms = 25,
                tcpMs = 25,
                realFailure = PingFailure.NOT_PROBED,
                tcpSamples = listOf(20L, 30L),
            ),
            results.first(),
        )
    }

    @Test
    fun aRunOverBudgetKeepsArrivedResultsAndStopsChecking() = runTest {
        val fast = SubscriptionOutbound(
            "fast",
            "vless",
            JSONObject("""{"settings":{"vnext":[{"address":"fast.example.com","port":443}]}}"""),
        )
        val slow = SubscriptionOutbound(
            "slow",
            "vless",
            JSONObject("""{"settings":{"vnext":[{"address":"slow.example.com","port":443}]}}"""),
        )
        val controller = PingController(
            scope = this,
            pool = PingPool(
                probe = PingProbe { host, _, _ ->
                    if (host == "slow.example.com") delay(PingPool.MAX_RUN_MS * 10)
                    PingState.Ok(20)
                },
                dispatcher = UnconfinedTestDispatcher(testScheduler),
            ),
        )

        controller.test(listOf(fast, slow))
        advanceUntilIdle()

        assertFalse(controller.running.value)
        assertEquals(PingState.Ok(20), controller.states.value["fast"])
        assertEquals(PingState.Idle, controller.states.value["slow"])
    }

    @Test
    fun mapsNativeRttToState() {
        assertEquals(
            PingState.Ok(42, realFailure = PingFailure.NOT_PROBED),
            pingStateFromNative(42),
        )
        assertEquals(PingState.Failed(PingFailure.TIMEOUT), pingStateFromNative(-1))
    }

    @Test
    fun mapsRealReportToState() {
        assertEquals(
            PingState.Ok(120, tcpMs = 40),
            pingStateFromReal(
                """{"tcp_ms":40,"real_ms":120,"error":null,"error_kind":null}""",
            ),
        )
        assertEquals(
            PingState.Ok(30, realFailure = PingFailure.TIMEOUT),
            pingStateFromReal(
                """{"tcp_ms":30,"real_ms":-1,"error":"timed out","error_kind":"timeout"}""",
            ),
        )
        assertEquals(
            PingState.Failed(PingFailure.TIMEOUT),
            pingStateFromReal(
                """{"tcp_ms":-1,"real_ms":-1,"error":"timed out","error_kind":"timeout"}""",
            ),
        )
        assertEquals(
            PingState.Failed(PingFailure.ERROR),
            pingStateFromReal("""{"tcp_ms":-1,"real_ms":-1,"error":"boom"}"""),
        )
        assertEquals(
            PingState.Failed(PingFailure.TIMEOUT),
            pingStateFromReal("""{"tcp_ms":-1,"real_ms":-1,"error":null}"""),
        )
        assertEquals(PingState.Failed(PingFailure.ERROR), pingStateFromReal("not json"))
    }

    @Test
    fun wireGuardKeepsTheTcpPingWhenTheRealProbeIsUnsupported() {
        // The factory cannot build WireGuard, so the native report only has
        // the TCP baseline; the row must stay available, not Failed.
        val state = pingStateFromReal(
            """{"tcp_ms":12,"real_ms":-1,"error":"unsupported outbound","error_kind":"unsupported"}""",
        )

        assertEquals(PingState.Ok(12, realFailure = PingFailure.UNSUPPORTED), state)
        assertTrue(state !is PingState.Failed)
    }
}
