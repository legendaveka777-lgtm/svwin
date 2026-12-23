package su.svwin.ui.connect

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import su.svwin.R
import su.svwin.data.OutboundEndpoint
import su.svwin.data.SubscriptionOutbound
import su.svwin.ui.servers.PingFailure
import su.svwin.ui.servers.PingPool
import su.svwin.ui.servers.PingProbe
import su.svwin.ui.servers.PingState
import su.svwin.ui.servers.SPEED_BYTES_DEFAULT
import su.svwin.ui.servers.SpeedCache
import su.svwin.ui.servers.SpeedProbe
import su.svwin.ui.servers.TcpProbe
import su.svwin.ui.servers.pingKey

@OptIn(ExperimentalCoroutinesApi::class)
class AutoModeTest {

    private fun server(tag: String, host: String = "$tag.example.com") = SubscriptionOutbound(
        tag,
        "vless",
        JSONObject("""{"settings":{"vnext":[{"address":"$host","port":443}]}}"""),
    )

    private fun results(vararg pairs: Pair<SubscriptionOutbound, PingState>) =
        pairs.associate { (outbound, state) -> pingKey(outbound) to state }

    // --- pickBestServer: ranking ---

    @Test
    fun realAnswerBeatsATcpOnlyAnswerEvenWhenTcpIsFaster() {
        val tcpOnly = server("tcp")
        val real = server("real")
        val picked = pickBestServer(
            servers = listOf(tcpOnly, real),
            results = results(
                tcpOnly to PingState.Ok(10, realFailure = PingFailure.TIMEOUT),
                real to PingState.Ok(50),
            ),
            selectedTag = "tcp",
        )

        assertEquals("real", picked?.server?.tag)
        assertFalse(picked!!.usedFallback)
    }

    @Test
    fun smallestServerRttWins() {
        val slowTcp = server("a")
        val fastTcp = server("b")
        val noTcp = server("c")
        val picked = pickBestServer(
            servers = listOf(slowTcp, fastTcp, noTcp),
            results = results(
                slowTcp to PingState.Ok(100, tcpMs = 30),
                fastTcp to PingState.Ok(100, tcpMs = 20),
                noTcp to PingState.Ok(100),
            ),
            selectedTag = null,
        )

        assertEquals("b", picked?.server?.tag)
    }

    @Test
    fun anEqualRttTieKeepsTheListOrder() {
        // The tunnel latency is noisy (handshake included), so the rating only
        // ranks by the stable server RTT; on a full tie the list order wins.
        val first = server("a")
        val second = server("b")
        val picked = pickBestServer(
            servers = listOf(first, second),
            results = results(
                first to PingState.Ok(200, tcpMs = 30),
                second to PingState.Ok(60, tcpMs = 30),
            ),
            selectedTag = null,
        )

        assertEquals("a", picked?.server?.tag)
    }

    @Test
    fun aTcpOnlyServerWithACachedSpeedStillLosesToARealAnswer() {
        val tcpOnly = server("tcp")
        val real = server("real")
        val picked = pickBestServer(
            servers = listOf(tcpOnly, real),
            results = results(
                tcpOnly to PingState.Ok(10, realFailure = PingFailure.TIMEOUT),
                real to PingState.Ok(400),
            ),
            selectedTag = null,
            // The cached 999 Mbit/s belongs to a TCP-only answer: it did not
            // carry traffic, so it cannot outrank a working server.
            speeds = mapOf(pingKey(tcpOnly) to 999.0),
        )

        assertEquals("real", picked?.server?.tag)
        assertFalse(picked!!.usedFallback)
    }

    @Test
    fun equalRealAndTcpKeepListOrder() {
        val first = server("a")
        val second = server("b")
        val picked = pickBestServer(
            servers = listOf(first, second),
            results = results(
                first to PingState.Ok(80, tcpMs = 10),
                second to PingState.Ok(80, tcpMs = 10),
            ),
            selectedTag = "b",
        )

        assertEquals("a", picked?.server?.tag)
    }

    @Test
    fun tcpOnlyAnswersAreRankedByTcpMsWhenNoRealProbeAnswered() {
        val a = server("a")
        val b = server("b")
        val picked = pickBestServer(
            servers = listOf(a, b),
            results = results(
                a to PingState.Ok(30, realFailure = PingFailure.NOT_PROBED),
                b to PingState.Ok(20, realFailure = PingFailure.UNSUPPORTED),
            ),
            selectedTag = "a",
        )

        assertEquals("b", picked?.server?.tag)
        assertFalse(picked!!.usedFallback)
    }

    @Test
    fun failedUnavailableAndUnmeasuredServersNeverWin() {
        val failed = server("failed")
        val unavailable = server("unavailable")
        val unmeasured = server("idle")
        val ok = server("ok")
        val picked = pickBestServer(
            servers = listOf(failed, unavailable, unmeasured, ok),
            results = results(
                failed to PingState.Failed(PingFailure.TIMEOUT),
                unavailable to PingState.Unavailable,
                ok to PingState.Ok(500),
            ),
            selectedTag = "failed",
        )

        assertEquals("ok", picked?.server?.tag)
    }

    // --- pickBestServer: fallback ---

    @Test
    fun totalFailureFallsBackToTheSelectedServer() {
        val a = server("a")
        val b = server("b")
        val picked = pickBestServer(
            servers = listOf(a, b),
            results = results(
                a to PingState.Failed(PingFailure.ERROR),
                b to PingState.Unavailable,
            ),
            selectedTag = "b",
        )

        assertEquals("b", picked?.server?.tag)
        assertTrue(picked!!.usedFallback)
    }

    @Test
    fun totalFailureWithoutSelectionFallsBackToTheFirstServer() {
        val a = server("a")
        val b = server("b")

        assertEquals("a", pickBestServer(listOf(a, b), emptyMap(), null)?.server?.tag)
        assertEquals("a", pickBestServer(listOf(a, b), emptyMap(), "missing")?.server?.tag)
        assertTrue(pickBestServer(listOf(a, b), emptyMap(), null)!!.usedFallback)
    }

    @Test
    fun emptyListPicksNothing() {
        assertNull(pickBestServer(emptyList(), emptyMap(), null))
    }

    // --- AutoServerSelector over the probe pool ---

    @Test
    fun selectorProbesEveryServerAndPicksTheSmallestServerRtt() = runTest {
        val a = server("a", "a.example.com")
        val b = server("b", "b.example.com")
        val c = server("c", "c.example.com")
        val progress = mutableListOf<AutoModeProgress>()
        val selector = AutoServerSelector(
            probe = PingProbe { host, _, _ ->
                when (host) {
                    "a.example.com" -> PingState.Ok(300, tcpMs = 40)
                    "b.example.com" -> PingState.Ok(120, tcpMs = 90)
                    else -> PingState.Failed(PingFailure.TIMEOUT)
                }
            },
            tcpProbe = TcpProbe { _, _ -> PingState.Failed(PingFailure.TIMEOUT) },
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val selection = selector.select(listOf(a, b, c), selectedTag = "a") { progress += it }

        // a has the smallest server RTT (40 vs 90), even though b's tunnel
        // answer is quicker: the stable number ranks.
        assertEquals("a", selection?.server?.tag)
        assertFalse(selection!!.usedFallback)
        assertEquals(AutoModeProgress(0, 3), progress.first())
        assertEquals(AutoModeProgress(3, 3), progress.last())
        // Last increment already reaches the total; the closing call repeats it.
        assertEquals(listOf(0, 1, 2, 3, 3), progress.map { it.done })
    }

    @Test
    fun selectorFallsBackToTcpWhenRealProbesFail() = runTest {
        val a = server("a", "a.example.com")
        val b = server("b", "b.example.com")
        val selector = AutoServerSelector(
            probe = PingProbe { _, _, _ -> PingState.Failed(PingFailure.TIMEOUT) },
            tcpProbe = TcpProbe { host, _ ->
                PingState.Ok(if (host == "a.example.com") 60 else 25, realFailure = PingFailure.NOT_PROBED)
            },
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val selection = selector.select(listOf(a, b), selectedTag = "a")

        assertEquals("b", selection?.server?.tag)
        assertFalse(selection!!.usedFallback)
    }

    @Test
    fun selectorUsesTheSelectedServerWhenEveryProbeFails() = runTest {
        val a = server("a", "a.example.com")
        val b = server("b", "b.example.com")
        val selector = AutoServerSelector(
            probe = PingProbe { _, _, _ -> PingState.Failed(PingFailure.ERROR) },
            tcpProbe = TcpProbe { _, _ -> PingState.Failed(PingFailure.ERROR) },
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val selection = selector.select(listOf(a, b), selectedTag = "b")

        assertEquals("b", selection?.server?.tag)
        assertTrue(selection!!.usedFallback)
    }

    @Test
    fun selectorTreatsACrashingProbeAsThatServersFailure() = runTest {
        val a = server("a", "a.example.com")
        val b = server("b", "b.example.com")
        val selector = AutoServerSelector(
            probe = PingProbe { host, _, _ ->
                if (host == "a.example.com") error("boom") else PingState.Ok(70)
            },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val selection = selector.select(listOf(a, b), selectedTag = "a")

        assertEquals("b", selection?.server?.tag)
        assertFalse(selection!!.usedFallback)
        assertEquals(
            PingState.Failed(PingFailure.ERROR),
            selection.results[pingKey(a)],
        )
    }

    @Test
    fun selectorCountsServersWithoutAnEndpointAsFailed() = runTest {
        val noEndpoint = SubscriptionOutbound("share", "vless", null)
        val real = server("real", "real.example.com")
        val progress = mutableListOf<AutoModeProgress>()
        val selector = AutoServerSelector(
            probe = PingProbe { _, _, _ -> PingState.Ok(90) },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val selection = selector.select(listOf(noEndpoint, real), selectedTag = "share") {
            progress += it
        }

        assertEquals("real", selection?.server?.tag)
        assertEquals(PingState.Failed(PingFailure.NO_ENDPOINT), selection?.results?.get("share"))
        assertEquals(AutoModeProgress(1, 2), progress.first())
        assertEquals(AutoModeProgress(2, 2), progress.last())
        assertNull(AutoServerSelector().select(emptyList(), null) { fail("no progress for empty") })
    }

    @Test
    fun cancellingTheProbeAbortsWithoutPickingAServer() = runTest {
        val gate = CompletableDeferred<PingState>()
        val selector = AutoServerSelector(
            probe = PingProbe { _, _, _ -> gate.await() },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        var picked: AutoModeSelection? = null
        var cancelled = false
        val job = launch {
            try {
                picked = selector.select(listOf(server("a"), server("b")), selectedTag = "a")
            } catch (error: CancellationException) {
                cancelled = true
                throw error
            }
        }
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(cancelled)
        assertNull(picked)
    }

    @Test
    fun aBudgetCutKeepsTheBestMeasuredServerInsteadOfNothing() = runTest {
        val servers = (0 until 39).map { server("s$it", "s$it.example.com") }
        val selector = AutoServerSelector(
            probe = PingProbe { host, _, _ ->
                delay(10_000)
                val index = host.removePrefix("s").substringBefore('.').toInt()
                PingState.Ok(10L + index)
            },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val selection = selector.select(servers, selectedTag = "s38", budgetMs = 12_000)

        assertNotNull("a cut run still picks a server", selection)
        assertFalse(selection!!.usedFallback)
        // One full wave finished before the cut; the rest stayed unmeasured.
        assertEquals(PingPool.MAX_PARALLEL, selection.results.size)
        assertEquals("s0", selection.server.tag)
        assertNull(selection.results[pingKey(servers[20])])
    }

    @Test
    fun a39ServerRunFitsItsBudgetAndPicksTheFastestMeasuredServer() = runTest {
        val servers = (0 until 39).map { server("s$it", "s$it.example.com") }
        fun indexOf(host: String) = host.removePrefix("s").substringBefore('.').toInt()
        val speedHosts = mutableListOf<String>()
        val selector = AutoServerSelector(
            probe = PingProbe { host, _, _ ->
                delay(5_000)
                PingState.Ok(100L + indexOf(host), tcpMs = 100L + indexOf(host))
            },
            tcpProbe = TcpProbe { host, _ ->
                delay(3_000)
                PingState.Ok(100L + indexOf(host), realFailure = PingFailure.NOT_PROBED)
            },
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            speedProbe = SpeedProbe { raw, _ ->
                delay(10_000)
                val host = OutboundEndpoint.hostPort(raw)?.host.orEmpty()
                speedHosts += host
                when (host) {
                    "s0.example.com" -> 1.0
                    "s1.example.com" -> 100.0
                    else -> 5.0
                }
            },
        )

        val selection = selector.select(servers, selectedTag = "s0", considerSpeed = true)

        // Budget split: 30 s of ping (two full waves) then 30 s of speed,
        // where the two candidates run one after another (2 x 10 s).
        assertEquals(AUTO_PROBE_BUDGET_MAX_MS, autoProbeBudgetMs(servers.size, considerSpeed = true))
        assertEquals(50_000L, testScheduler.currentTime)
        assertEquals(2 * PingPool.MAX_PARALLEL, selection?.results?.size)
        assertFalse(selection!!.usedFallback)
        // s0 has the best ping but s1 measured 100 Mbit/s: speed decides.
        assertEquals("s1", selection.server.tag)
        assertEquals(setOf("s0.example.com", "s1.example.com"), speedHosts.toSet())
    }

    // --- pickBestServer / topPingCandidates: speed-aware ranking ---

    @Test
    fun fastestMeasuredSpeedBeatsABetterPing() {
        // The  field example: 32 Mbit/s at 249 ms beats 9.4 Mbit/s at 190 ms.
        val sweden = server("se")
        val netherlands = server("nl")
        val picked = pickBestServer(
            servers = listOf(sweden, netherlands),
            results = results(
                sweden to PingState.Ok(190),
                netherlands to PingState.Ok(249),
            ),
            selectedTag = "se",
            speeds = mapOf(pingKey(sweden) to 9.4, pingKey(netherlands) to 32.0),
        )

        assertEquals("nl", picked?.server?.tag)
        assertFalse(picked!!.usedFallback)
        assertEquals(32.0, picked.speeds[pingKey(netherlands)])
    }

    @Test
    fun speedsWithinTenPercentAreTiedAndPingDecides() {
        val goodPing = server("a")
        val slightlyFaster = server("b")
        val picked = pickBestServer(
            servers = listOf(goodPing, slightlyFaster),
            results = results(
                goodPing to PingState.Ok(100),
                slightlyFaster to PingState.Ok(200),
            ),
            selectedTag = "b",
            // 30 >= 32 * 0.9 = 28.8: tied on speed, ping wins.
            speeds = mapOf(pingKey(goodPing) to 30.0, pingKey(slightlyFaster) to 32.0),
        )

        assertEquals("a", picked?.server?.tag)
    }

    @Test
    fun aDecisiveSpeedDifferenceBeatsABetterPing() {
        val goodPing = server("a")
        val muchFaster = server("b")
        val picked = pickBestServer(
            servers = listOf(goodPing, muchFaster),
            results = results(
                goodPing to PingState.Ok(100),
                muchFaster to PingState.Ok(200),
            ),
            selectedTag = "a",
            // Speed is 40% of the rating: a 2 vs 50 Mbit/s gap outweighs the
            // 100 ms latency advantage, a 28 vs 32 one does not.
            speeds = mapOf(pingKey(goodPing) to 2.0, pingKey(muchFaster) to 50.0),
        )

        assertEquals("b", picked?.server?.tag)
    }

    @Test
    fun unmeasuredSpeedsFallBackToThePingRanking() {
        val a = server("a")
        val b = server("b")
        val failed = server("failed")
        val picked = pickBestServer(
            servers = listOf(a, b, failed),
            results = results(
                a to PingState.Ok(300),
                b to PingState.Ok(120),
                failed to PingState.Failed(PingFailure.TIMEOUT),
            ),
            selectedTag = "a",
            // Only the failed server "has" a speed: it can never win.
            speeds = mapOf(pingKey(failed) to 99.0),
        )

        assertEquals("b", picked?.server?.tag)
        assertFalse(picked!!.usedFallback)
    }

    @Test
    fun topPingCandidatesRankRealBeforeTcpOnlyAndLimitToTwo() {
        val a = server("a")
        val b = server("b")
        val c = server("c")
        val d = server("d")
        val failed = server("failed")
        val candidates = topPingCandidates(
            servers = listOf(a, b, c, d, failed),
            results = results(
                a to PingState.Ok(300),
                b to PingState.Ok(100),
                c to PingState.Ok(200, realFailure = PingFailure.TIMEOUT),
                d to PingState.Ok(50, realFailure = PingFailure.TIMEOUT),
                failed to PingState.Failed(PingFailure.ERROR),
            ),
        )

        // Real answers first (b, a); TCP-only servers are cut off by the
        // two-candidate limit even with a lower ms.
        assertEquals(listOf("b", "a"), candidates.map { it.tag })
        assertEquals(2, AUTO_SPEED_TOP_CANDIDATES)
        assertEquals(emptyList<SubscriptionOutbound>(), topPingCandidates(listOf(a), results(a to PingState.Ok(1)), limit = 0))
    }

    // --- AutoServerSelector: the speed phase ---

    @Test
    fun selectorMeasuresOnlyTheTopTwoByRatingAndPicksTheBestScore() = runTest {
        val servers = listOf("a", "b", "c", "d", "e").map { server(it, "$it.example.com") }
        val pings = mapOf(
            "a.example.com" to 500L,
            "b.example.com" to 100L,
            "c.example.com" to 200L,
            "d.example.com" to 300L,
            "e.example.com" to 400L,
        )
        val probedHosts = mutableListOf<String>()
        var probedBytes = -1
        val progress = mutableListOf<AutoModeProgress>()
        val selector = AutoServerSelector(
            probe = PingProbe { host, _, _ -> PingState.Ok(pings.getValue(host)) },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            speedProbe = SpeedProbe { raw, bytes ->
                probedBytes = bytes
                val host = OutboundEndpoint.hostPort(raw)?.host
                probedHosts += host.orEmpty()
                when (host) {
                    "b.example.com" -> 5.0
                    "c.example.com" -> 40.0
                    "d.example.com" -> 10.0
                    else -> 99.0 // e would win on speed but is never measured
                }
            },
        )

        val selection = selector.select(servers, selectedTag = "a", considerSpeed = true) {
            progress += it
        }

        assertEquals("c", selection?.server?.tag)
        assertEquals(SPEED_BYTES_DEFAULT, probedBytes)
        assertEquals(setOf("b.example.com", "c.example.com"), probedHosts.toSet())
        assertEquals(40.0, selection?.speeds?.get(pingKey(servers[2])))
        val speedProgress = progress.filter { it.phase == AutoModePhase.SPEED }
        assertEquals(AutoModeProgress(2, 2, AutoModePhase.SPEED), speedProgress.last())
        assertEquals(listOf(1, 2), speedProgress.map { it.done })
    }

    @Test
    fun selectorFallsBackToPingWhenEverySpeedProbeFails() = runTest {
        val a = server("a", "a.example.com")
        val b = server("b", "b.example.com")
        val selector = AutoServerSelector(
            probe = PingProbe { host, _, _ ->
                PingState.Ok(if (host == "a.example.com") 100 else 50)
            },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            speedProbe = SpeedProbe { _, _ -> null },
        )

        val selection = selector.select(listOf(a, b), selectedTag = "a", considerSpeed = true)

        assertEquals("b", selection?.server?.tag)
        assertTrue(selection!!.speeds.isEmpty())
        assertFalse(selection.usedFallback)
    }

    @Test
    fun selectorTreatsACrashingSpeedProbeAsNoMeasurement() = runTest {
        val a = server("a", "a.example.com")
        val b = server("b", "b.example.com")
        val selector = AutoServerSelector(
            probe = PingProbe { host, _, _ ->
                PingState.Ok(if (host == "a.example.com") 100 else 50)
            },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            speedProbe = SpeedProbe { raw, _ ->
                if (OutboundEndpoint.hostPort(raw)?.host == "b.example.com") {
                    error("native boom")
                } else {
                    12.0
                }
            },
        )

        // b has the better ping but its speed probe crashed: it is rated on
        // latency alone, which still beats a's slow measured speed.
        val selection = selector.select(listOf(a, b), selectedTag = "b", considerSpeed = true)

        assertEquals("b", selection?.server?.tag)
    }

    @Test
    fun aSpeedPhaseCutKeepsTheSpeedsAlreadyMeasured() = runTest {
        val servers = (0 until 3).map { server("s$it", "s$it.example.com") }
        val selector = AutoServerSelector(
            probe = PingProbe { _, _, _ -> PingState.Ok(100) },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            speedProbe = SpeedProbe { raw, _ ->
                val host = OutboundEndpoint.hostPort(raw)?.host.orEmpty()
                if (host == "s2.example.com") delay(10_000) else delay(1_000)
                when (host) {
                    "s0.example.com" -> 2.0
                    "s1.example.com" -> 100.0
                    else -> 99.0
                }
            },
        )

        // 6 s total: the ping is instant, 3 s of speed. s0 and s1 measure one
        // after another, s2 is not even a candidate (top-2).
        val selection = selector.select(servers, null, considerSpeed = true, budgetMs = 6_000)

        assertEquals("s1", selection?.server?.tag)
        assertEquals(2, selection?.speeds?.size)
        assertEquals(100.0, selection?.speeds?.get(pingKey(servers[1])))
    }

    @Test
    fun selectorReusesCachedSpeedsUntilTheTtlExpires() = runTest {
        var now = 1_000_000L
        val cache = SpeedCache(ttlMs = 600_000L) { now }
        var speedCalls = 0
        val servers = listOf("a", "b", "c").map { server(it, "$it.example.com") }
        val selector = AutoServerSelector(
            probe = PingProbe { _, _, _ -> PingState.Ok(100) },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            speedProbe = SpeedProbe { _, _ ->
                speedCalls++
                20.0
            },
            speedCache = cache,
        )

        selector.select(servers, null, considerSpeed = true, networkKey = "wifi")
        assertEquals(2, speedCalls)

        // Same network, within TTL: no new downloads.
        val cachedRun = selector.select(servers, null, considerSpeed = true, networkKey = "wifi")
        assertEquals(2, speedCalls)
        assertEquals(2, cachedRun?.speeds?.size)

        // Another network: measurements are per-network, so probe again.
        selector.select(servers, null, considerSpeed = true, networkKey = "cellular")
        assertEquals(4, speedCalls)

        // Past the TTL the wifi entries are measured again.
        now += 600_001L
        selector.select(servers, null, considerSpeed = true, networkKey = "wifi")
        assertEquals(6, speedCalls)
    }

    @Test
    fun cancellingDuringTheSpeedProbeAbortsWithoutPicking() = runTest {
        val gate = CompletableDeferred<Double?>()
        val selector = AutoServerSelector(
            probe = PingProbe { _, _, _ -> PingState.Ok(100) },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            speedProbe = SpeedProbe { _, _ -> gate.await() },
        )
        var picked: AutoModeSelection? = null
        var cancelled = false
        val job = launch {
            try {
                picked = selector.select(
                    listOf(server("a"), server("b")),
                    selectedTag = "a",
                    considerSpeed = true,
                )
            } catch (error: CancellationException) {
                cancelled = true
                throw error
            }
        }
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(cancelled)
        assertNull(picked)
    }

    @Test
    fun speedProbesRunOneAtATime() = runTest {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val selector = AutoServerSelector(
            probe = PingProbe { _, _, _ -> PingState.Ok(100) },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            speedProbe = SpeedProbe { _, _ ->
                val nowActive = active.incrementAndGet()
                peak.updateAndGet { current -> maxOf(current, nowActive) }
                try {
                    delay(50)
                    10.0
                } finally {
                    active.decrementAndGet()
                }
            },
        )

        selector.select(
            listOf(server("a"), server("b"), server("c")),
            selectedTag = null,
            considerSpeed = true,
        )

        // One probe at a time: parallel downloads shared the link and each
        // reported less than the server could carry.
        assertEquals("never two speed probes at once", 1, peak.get())
    }

    // --- AutoServerSelector: the bandit phase ---

    private data class BanditRecord(
        val key: String,
        val success: Boolean,
        val mbps: Double?,
        val rttMs: Double?,
    )

    private class FakeBandit(
        private val cold: Boolean,
        private val order: List<String> = emptyList(),
        private val preferredOrder: List<String> = emptyList(),
    ) : AutoBandit {
        val records = mutableListOf<BanditRecord>()

        override fun rank(keys: List<String>): BanditRanking =
            BanditRanking(order.ifEmpty { keys }, cold)

        override fun preferred(keys: List<String>): List<String> =
            preferredOrder.ifEmpty { keys }

        override fun record(key: String, success: Boolean, mbps: Double?, rttMs: Double?) {
            records += BanditRecord(key, success, mbps, rttMs)
        }
    }

    @Test
    fun aWarmBanditOnlyReordersTheFullSweep() = runTest {
        val servers = listOf("a", "b", "c", "d").map { server(it, "$it.example.com") }
        val probedHosts = mutableListOf<String>()
        val bandit = FakeBandit(
            cold = false,
            order = listOf(servers[3], servers[1], servers[0], servers[2]).map { pingKey(it) },
        )
        val selector = AutoServerSelector(
            probe = PingProbe { host, _, _ ->
                probedHosts += host
                PingState.Ok(100)
            },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            bandit = bandit,
        )

        val selection = selector.select(servers, selectedTag = null)

        // Every server is still probed - the bandit only orders the sweep.
        assertEquals("all four servers: $probedHosts", 4, probedHosts.size)
        assertEquals(
            listOf("d.example.com", "b.example.com", "a.example.com", "c.example.com"),
            probedHosts,
        )
        assertNotNull(selection)
        assertEquals("every probed outcome is fed back", 4, bandit.records.size)
    }

    @Test
    fun aColdBanditKeepsTheFullSweepAndLearnsFromIt() = runTest {
        val servers = listOf("a", "b", "c", "d").map { server(it, "$it.example.com") }
        val probedHosts = mutableListOf<String>()
        val bandit = FakeBandit(cold = true)
        val selector = AutoServerSelector(
            probe = PingProbe { host, _, _ ->
                probedHosts += host
                PingState.Ok(100)
            },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            bandit = bandit,
        )

        selector.select(servers, selectedTag = null)

        assertEquals("cold start probes every server", 4, probedHosts.size)
        assertEquals(4, bandit.records.size)
    }

    @Test
    fun aColdBanditProbesEveryServerButCoolingOnesLast() = runTest {
        val servers = listOf("a", "b", "c", "d").map { server(it, "$it.example.com") }
        val probedHosts = mutableListOf<String>()
        // A cold posterior with a deterministic preference (cooldown last):
        // the sweep stays full, only its order follows the preference.
        val bandit = FakeBandit(
            cold = true,
            preferredOrder = servers.reversed().map { pingKey(it) },
        )
        val selector = AutoServerSelector(
            probe = PingProbe { host, _, _ ->
                probedHosts += host
                PingState.Ok(100)
            },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            bandit = bandit,
        )

        selector.select(servers, selectedTag = null)

        assertEquals(4, probedHosts.size)
        assertEquals(
            listOf("d.example.com", "c.example.com", "b.example.com", "a.example.com"),
            probedHosts.take(4),
        )
    }

    @Test
    fun theBanditRecordsFailuresAndMeasuredSpeeds() = runTest {
        val a = server("a", "a.example.com")
        val b = server("b", "b.example.com")
        val bandit = FakeBandit(cold = false, order = listOf(pingKey(a), pingKey(b)))
        val selector = AutoServerSelector(
            probe = PingProbe { host, _, _ ->
                if (host == "a.example.com") PingState.Ok(80) else PingState.Failed(PingFailure.TIMEOUT)
            },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            speedProbe = SpeedProbe { _, _ -> 25.0 },
            bandit = bandit,
        )

        selector.select(listOf(a, b), selectedTag = null, considerSpeed = true)

        val good = bandit.records.first { it.key == pingKey(a) }
        assertTrue(good.success)
        assertEquals(25.0, good.mbps)
        assertEquals(80.0, good.rttMs)
        val failed = bandit.records.first { it.key == pingKey(b) }
        assertFalse(failed.success)
        assertNull(failed.mbps)
        assertNull(failed.rttMs)
    }

    @Test
    fun aRunWhereNothingAnsweredRecordsNoFailures() = runTest {
        val servers = listOf(server("a"), server("b"))
        val bandit = FakeBandit(cold = true)
        val selector = AutoServerSelector(
            probe = PingProbe { _, _, _ -> PingState.Failed(PingFailure.TIMEOUT) },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            bandit = bandit,
        )

        selector.select(servers, selectedTag = null)

        // No internet / blocked operator is not each server's fault: mass
        // failures would cool every arm and make the next run retry them all.
        assertTrue(bandit.records.isEmpty())
    }

    @Test
    fun aTcpOnlyTimeoutCountsAsFailureWhenAnotherServerReallyAnswered() = runTest {
        val a = server("a", "a.example.com")
        val b = server("b", "b.example.com")
        val bandit = FakeBandit(cold = false, order = listOf(pingKey(a), pingKey(b)))
        val selector = AutoServerSelector(
            probe = PingProbe { host, _, _ ->
                if (host == "a.example.com") {
                    PingState.Ok(80)
                } else {
                    PingState.Ok(40, realFailure = PingFailure.TIMEOUT)
                }
            },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            bandit = bandit,
        )

        selector.select(listOf(a, b), selectedTag = null)

        val failed = bandit.records.first { it.key == pingKey(b) }
        assertFalse(failed.success)
        val good = bandit.records.first { it.key == pingKey(a) }
        assertTrue(good.success)
    }

    @Test
    fun tcpOnlyAnswersAloneDoNotPoisonTheBandit() = runTest {
        val a = server("a", "a.example.com")
        val b = server("b", "b.example.com")
        val bandit = FakeBandit(cold = false, order = listOf(pingKey(a), pingKey(b)))
        val selector = AutoServerSelector(
            probe = PingProbe { _, _, _ ->
                PingState.Ok(40, realFailure = PingFailure.TIMEOUT)
            },
            tcpProbe = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            bandit = bandit,
        )

        selector.select(listOf(a, b), selectedTag = null)

        assertTrue(bandit.records.isEmpty())
    }

    // --- UI strings / progress shape ---

    @Test
    fun autoModeStringsAreDefined() {
        val ids = listOf(
            R.string.settings_auto_mode_full,
            R.string.settings_auto_mode_full_summary,
            R.string.settings_auto_mode_full_many_summary,
            R.string.settings_auto_mode_consider_speed,
            R.string.settings_auto_mode_consider_speed_summary,
            R.string.settings_whitelist_marker,
            R.string.settings_whitelist_marker_hint,
            R.string.settings_whitelist_last_resort,
            R.string.settings_whitelist_last_resort_summary,
            R.string.server_whitelist_badge,
            R.string.connect_auto_mode_checking,
            R.string.connect_auto_mode_checking_speed,
            R.string.connect_auto_mode_fallback_warning,
            R.string.server_speed_value,
        )
        ids.forEach { assertNotEquals(0, it) }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun probeBudgetGrowsWithTheServerCountAndSpeed() {
        // One wave: 3 TCP attempts + real, the full speed phase, margin.
        assertEquals(52_000L, autoProbeBudgetMs(2, considerSpeed = true))
        // 39 servers = 3 waves; the run is capped at a minute.
        assertEquals(AUTO_PROBE_BUDGET_MAX_MS, autoProbeBudgetMs(39, considerSpeed = true))
        assertEquals(50_000L, autoProbeBudgetMs(39, considerSpeed = false))
        // The speed phase alone can pay for two sequential candidates.
        assertEquals(30_000L, AUTO_SPEED_PHASE_BUDGET_MS)
        assertTrue(
            autoProbeBudgetMs(2, considerSpeed = true) >= AUTO_SPEED_PHASE_BUDGET_MS,
        )
        // Capped: past a point a longer wait is not worth a better guess.
        assertEquals(AUTO_PROBE_BUDGET_MAX_MS, autoProbeBudgetMs(500, considerSpeed = true))
    }

    @Test
    fun progressFractionIsBoundedByTheCounts() {
        assertEquals(0f, AutoModeProgress(0, 0).fraction, 0f)
        assertEquals(0.5f, AutoModeProgress(1, 2).fraction, 0f)
        assertEquals(1f, AutoModeProgress(2, 2).fraction, 0f)
    }
}
