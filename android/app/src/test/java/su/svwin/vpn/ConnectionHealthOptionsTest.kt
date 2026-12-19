package su.svwin.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.AppSettings

class ConnectionHealthOptionsTest {

    @Test
    fun theConnectionCheckIsOffByDefault() {
        val options = ConnectionHealthOptions.from(AppSettings())

        assertFalse(options.checkConnection)
        assertTrue(options.watchdog)
        // Probe off: the watchdog falls back to the traffic counters.
        assertEquals(WatchdogMode.TRAFFIC, options.watchdogMode)
    }

    @Test
    fun settingsMapToIntentValues() {
        val options = ConnectionHealthOptions.from(
            AppSettings(healthCheck = true, watchdog = false),
        )

        assertEquals(true, options.checkConnection)
        assertEquals(false, options.watchdog)
    }

    @Test
    fun missingIntentExtrasKeepTheFastStart() {
        val options = ConnectionHealthOptions.fromExtras(healthCheck = null, watchdog = null)

        assertEquals(ConnectionHealthOptions(checkConnection = false, watchdog = true), options)
    }

    @Test
    fun explicitIntentExtrasAreKept() {
        val options = ConnectionHealthOptions.fromExtras(healthCheck = true, watchdog = false)

        assertEquals(true, options.checkConnection)
        assertEquals(false, options.watchdog)
    }

    @Test
    fun fastStartIsTheFirstStepAndTheProbeRunsAfterIt() {
        // Default: no probe at all, only the traffic watchdog.
        assertEquals(
            listOf(HealthStep.CONNECT_FIRST, HealthStep.TRAFFIC_WATCHDOG),
            ConnectionHealthOptions(checkConnection = false, watchdog = true).startSteps(),
        )
        // Probe on: CONNECTED first, the probe follows in the background.
        assertEquals(
            listOf(HealthStep.CONNECT_FIRST, HealthStep.BACKGROUND_PROBE, HealthStep.PROBE_WATCHDOG),
            ConnectionHealthOptions(checkConnection = true, watchdog = true).startSteps(),
        )
        // Probe without the watchdog: one background probe, still after CONNECTED.
        assertEquals(
            listOf(HealthStep.CONNECT_FIRST, HealthStep.BACKGROUND_PROBE),
            ConnectionHealthOptions(checkConnection = true, watchdog = false).startSteps(),
        )
        assertEquals(
            listOf(HealthStep.CONNECT_FIRST),
            ConnectionHealthOptions(checkConnection = false, watchdog = false).startSteps(),
        )
    }

    @Test
    fun theFastStartNeverReportsChecking() {
        assertEquals(VpnStatus.CONNECTED, attemptStatus(fastStart = true))
        assertNotEquals(VpnStatus.CHECKING, attemptStatus(fastStart = true))
        // Only a rotation attempt after a detected failure shows the check.
        assertEquals(VpnStatus.CHECKING, attemptStatus(fastStart = false))
        listOf(
            ConnectionHealthOptions(checkConnection = false, watchdog = false),
            ConnectionHealthOptions(checkConnection = false, watchdog = true),
            ConnectionHealthOptions(checkConnection = true, watchdog = false),
            ConnectionHealthOptions(checkConnection = true, watchdog = true),
        ).forEach { options ->
            assertEquals(HealthStep.CONNECT_FIRST, options.startSteps().first())
        }
    }

    @Test
    fun serversAreRotatedOnlyAfterAFailedProbeOrWatchdog() {
        assertEquals(HealthDecision.STAY, healthDecision(ok = true))
        assertEquals(HealthDecision.ROTATE, healthDecision(ok = false))
    }

    @Test
    fun watchdogModeFollowsBothSettings() {
        assertEquals(
            WatchdogMode.NONE,
            ConnectionHealthOptions(checkConnection = true, watchdog = false).watchdogMode,
        )
        assertEquals(
            WatchdogMode.PROBE,
            ConnectionHealthOptions(checkConnection = true, watchdog = true).watchdogMode,
        )
        assertEquals(
            WatchdogMode.TRAFFIC,
            ConnectionHealthOptions(checkConnection = false, watchdog = true).watchdogMode,
        )
        assertEquals(
            WatchdogMode.NONE,
            ConnectionHealthOptions(checkConnection = false, watchdog = false).watchdogMode,
        )
    }

    @Test
    fun trafficWatchdogReconnectsOnlyWhenActiveConnectionsStall() {
        val before = TunnelCounters(rx = 100, tx = 50, active = 1)
        val stalled = TunnelCounters(rx = 100, tx = 50, active = 1)
        val moving = TunnelCounters(rx = 140, tx = 70, active = 1)
        val idle = TunnelCounters(rx = 100, tx = 50, active = 0)

        assertEquals(WatchdogAction.RECONNECT, trafficWatchdogAction(before, stalled))
        assertEquals(WatchdogAction.NONE, trafficWatchdogAction(before, moving))
        assertEquals(WatchdogAction.NONE, trafficWatchdogAction(before, idle))
    }

    @Test
    fun trafficWatchdogDoesNothingWithoutTwoReads() {
        val counters = TunnelCounters(rx = 1, tx = 2, active = 3)

        assertEquals(WatchdogAction.NONE, trafficWatchdogAction(null, counters))
        assertEquals(WatchdogAction.NONE, trafficWatchdogAction(counters, null))
        assertEquals(WatchdogAction.NONE, trafficWatchdogAction(null, null))
    }

    /**
     * `JSONException` is not a `RuntimeException`: without its own catch a
     * malformed native stats report escaped the health coroutine and killed
     * the process instead of losing one counter sample.
     */
    @Test
    fun malformedCounterReportsAreIgnored() {
        assertNull(parseTunnelCounters("{not json"))
        assertNull(parseTunnelCounters(""))
        assertEquals(
            TunnelCounters(rx = 1, tx = 2, active = 3),
            parseTunnelCounters("""{"rx_bytes":1,"tx_bytes":2,"active_connections":3}"""),
        )
        // A valid report with missing fields is still a sample.
        assertEquals(TunnelCounters(0, 0, 0), parseTunnelCounters("{}"))
    }
}
