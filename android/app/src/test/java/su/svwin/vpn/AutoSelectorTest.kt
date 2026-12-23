package su.svwin.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.AppSettings
import su.svwin.data.LoadedSubscription
import su.svwin.data.SubscriptionOutbound
import su.svwin.data.SubscriptionState
import su.svwin.ui.connect.AutoServerSelector
import su.svwin.ui.connect.ProbeAutoServerPicker
import su.svwin.ui.servers.PingFailure
import su.svwin.ui.servers.PingProbe
import su.svwin.ui.servers.PingState

/**
 * Full-auto selection shared by the Connect screen, the Quick Settings tile
 * and the widget: the tile path runs the same [AutoSelector.choose] from
 * [VpnSession.connect], so these cases are the tile behaviour.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AutoSelectorTest {

    @After
    fun clearPicker() {
        AutoSelector.install(null)
    }

    private fun server(tag: String, name: String? = null) = SubscriptionOutbound(
        tag = tag,
        protocol = "vless",
        raw = JSONObject("""{"settings":{"vnext":[{"address":"$tag.example.com","port":443}]}}"""),
        name = name,
    )

    private fun subscription(tags: List<String>, selected: String? = tags.firstOrNull()) =
        SubscriptionState(
            loaded = LoadedSubscription(outbounds = tags.map { server(it) }),
            selectedTag = selected,
        )

    private fun subscriptionOf(
        servers: List<SubscriptionOutbound>,
        selected: String? = servers.firstOrNull()?.tag,
    ) = SubscriptionState(
        loaded = LoadedSubscription(outbounds = servers),
        selectedTag = selected,
    )

    /** Installs the real probe pipeline and records which hosts it probes. */
    private fun TestScope.installCountingSelector(
        probed: MutableList<String>,
        answer: (String) -> PingState,
    ) {
        AutoSelector.install(
            ProbeAutoServerPicker(
                AutoServerSelector(
                    probe = PingProbe { host, _, _ ->
                        probed += host
                        answer(host)
                    },
                    tcpProbe = null,
                    dispatcher = UnconfinedTestDispatcher(testScheduler),
                ),
            ),
        )
    }

    @Test
    fun autoModeRunsThePickerAndReturnsItsServer() = runTest {
        var probed: List<String>? = null
        var selected: String? = null
        var speed = false
        var key: String? = null
        AutoSelector.install { servers, selectedTag, considerSpeed, networkKey, progress ->
            probed = servers.map { it.tag }
            selected = selectedTag
            speed = considerSpeed
            key = networkKey
            progress(AutoProgress(done = 1, total = servers.size))
            AutoChoice(tag = "fast", usedFallback = false)
        }
        val progress = mutableListOf<AutoProgress>()

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true),
            subscription = subscription(listOf("slow", "fast"), selected = "slow"),
            networkAvailable = true,
            networkKey = "net-42",
            onProgress = { progress += it },
        )

        assertEquals("fast", choice?.tag)
        assertFalse(choice!!.usedFallback)
        assertEquals(listOf("slow", "fast"), probed)
        assertEquals("slow", selected)
        assertTrue(speed)
        assertEquals("net-42", key)
        assertEquals(listOf(AutoProgress(done = 1, total = 2)), progress)
    }

    @Test
    fun autoModeOffNeverProbes() = runTest {
        AutoSelector.install { _, _, _, _, _ -> error("must not probe") }

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = false),
            subscription = subscription(listOf("a", "b")),
            networkAvailable = true,
            networkKey = "net-1",
        )

        assertNull(choice)
    }

    @Test
    fun singleServerNeverProbes() = runTest {
        AutoSelector.install { _, _, _, _, _ -> error("must not probe") }

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true),
            subscription = subscription(listOf("only")),
            networkAvailable = true,
            networkKey = "net-1",
        )

        assertNull(choice)
    }

    @Test
    fun noNetworkFallsBackWithoutProbing() = runTest {
        AutoSelector.install { _, _, _, _, _ -> error("must not probe") }

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true),
            subscription = subscription(listOf("a", "b")),
            networkAvailable = false,
            networkKey = "unknown",
        )

        assertNull(choice)
    }

    @Test
    fun missingPickerFallsBackToTheStoredServer() = runTest {
        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true),
            subscription = subscription(listOf("a", "b")),
            networkAvailable = true,
            networkKey = "net-1",
        )

        assertNull(choice)
    }

    @Test
    fun pickerFallbackIsReported() = runTest {
        AutoSelector.install { _, _, _, _, _ ->
            AutoChoice(tag = "stored", usedFallback = true)
        }

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true),
            subscription = subscription(listOf("a", "b"), selected = "stored"),
            networkAvailable = true,
            networkKey = "net-1",
        )

        assertEquals("stored", choice?.tag)
        assertTrue(choice!!.usedFallback)
    }

    @Test
    fun crashingPickerFallsBackInsteadOfFailingTheConnect() = runTest {
        AutoSelector.install { _, _, _, _, _ -> throw IllegalStateException("probe broke") }

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true),
            subscription = subscription(listOf("a", "b")),
            networkAvailable = true,
            networkKey = "net-1",
        )

        assertNull(choice)
    }

    @Test
    fun hangingPickerTimesOutAndFallsBack() = runTest {
        AutoSelector.install { _, _, _, _, _ ->
            delay(AutoSelector.TIMEOUT_MS + 1)
            AutoChoice(tag = "too-late", usedFallback = false)
        }

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true),
            subscription = subscription(listOf("a", "b")),
            networkAvailable = true,
            networkKey = "net-1",
        )

        assertNull(choice)
    }

    @Test
    fun cancellationIsRethrown() = runTest {
        AutoSelector.install { _, _, _, _, _ -> throw CancellationException("cancelled") }

        var cancelled = false
        try {
            AutoSelector.choose(
                settings = AppSettings(autoModeFull = true),
                subscription = subscription(listOf("a", "b")),
                networkAvailable = true,
                networkKey = "net-1",
            )
        } catch (expected: CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled)
    }

    // --- whitelist servers: normal pool first, whitelist as the last resort ---

    @Test
    fun whitelistIsNotProbedWhileANormalServerAnswers() = runTest {
        val probed = mutableListOf<String>()
        installCountingSelector(probed) { PingState.Ok(50) }
        val normal = server("normal", "🇩🇪 Германия")
        val whitelist = server("wl", "🇷🇺🏳️ 1 - Россия 21.09/200.00 GB")

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true, autoModeConsiderSpeed = false),
            subscription = subscriptionOf(listOf(normal, whitelist)),
            networkAvailable = true,
            networkKey = "wifi",
        )

        assertEquals("normal", choice?.tag)
        assertFalse(choice!!.usedFallback)
        // The whitelist server is never even pinged: its limit is untouched.
        assertEquals(listOf("normal.example.com"), probed)
    }

    @Test
    fun everyNormalServerFailingRunsTheWhitelistPoolAndPicksTheBest() = runTest {
        val probed = mutableListOf<String>()
        installCountingSelector(probed) { host ->
            when (host) {
                "n1.example.com", "n2.example.com" -> PingState.Failed(PingFailure.TIMEOUT)
                "w1.example.com" -> PingState.Ok(80)
                else -> PingState.Ok(20)
            }
        }
        val servers = listOf(
            server("n1", "🇩🇪 Германия"),
            server("n2", "🇵🇱 Польша | Gemini"),
            server("w1", "🇷🇺🏳️ 1 - Россия"),
            server("w2", "🇳🇱🏳️ 1.1 - Нидерланды"),
        )

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true, autoModeConsiderSpeed = false),
            subscription = subscriptionOf(servers),
            networkAvailable = true,
            networkKey = "wifi",
        )

        assertEquals("w2", choice?.tag)
        assertFalse(choice!!.usedFallback)
        assertEquals(4, probed.size)
        // Normal servers are measured first; the whitelist only after they failed.
        assertTrue(probed.indexOf("n2.example.com") < probed.indexOf("w1.example.com"))
    }

    @Test
    fun aCellularNetworkKeepsTheNormalPoolFirst() = runTest {
        val probed = mutableListOf<String>()
        installCountingSelector(probed) { PingState.Ok(50) }
        val normal = server("normal", "🇩🇪 Германия")
        val whitelist = server("wl", "🏳️ Россия")

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true, autoModeConsiderSpeed = false),
            subscription = subscriptionOf(listOf(normal, whitelist)),
            networkAvailable = true,
            networkKey = "cellular",
        )

        assertEquals("normal", choice?.tag)
        assertEquals(listOf("normal.example.com"), probed)
    }

    @Test
    fun theDisabledLastResortProbesOnePoolLikeBefore() = runTest {
        val probed = mutableListOf<String>()
        installCountingSelector(probed) { host ->
            if (host.startsWith("wl")) PingState.Ok(5) else PingState.Ok(100)
        }
        val normal = server("normal", "🇩🇪 Германия")
        val whitelist = server("wl", "🏳️ Россия")

        val choice = AutoSelector.choose(
            settings = AppSettings(
                autoModeFull = true,
                autoModeConsiderSpeed = false,
                whitelistLastResort = false,
            ),
            subscription = subscriptionOf(listOf(normal, whitelist)),
            networkAvailable = true,
            networkKey = "wifi",
        )

        // No split: the faster whitelist server wins in the single run.
        assertEquals("wl", choice?.tag)
        assertEquals(setOf("normal.example.com", "wl.example.com"), probed.toSet())
    }

    @Test
    fun anExplicitWhitelistSelectionIsHonoured() = runTest {
        val probed = mutableListOf<String>()
        installCountingSelector(probed) { PingState.Ok(30) }
        val servers = listOf(
            server("normal", "🇩🇪 Германия"),
            server("w1", "🏳️ Россия"),
            server("w2", "🏳️ Нидерланды"),
        )

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true, autoModeConsiderSpeed = false),
            subscription = subscriptionOf(servers, selected = "w1"),
            networkAvailable = true,
            networkKey = "wifi",
        )

        // The manual choice opens the whitelist pool, and only it.
        assertEquals("w1", choice?.tag)
        assertEquals(setOf("w1.example.com", "w2.example.com"), probed.toSet())
    }

    @Test
    fun anAllWhitelistSubscriptionStillConnects() = runTest {
        val probed = mutableListOf<String>()
        installCountingSelector(probed) { host ->
            if (host == "w2.example.com") PingState.Ok(10) else PingState.Ok(90)
        }
        val servers = listOf(server("w1", "🏳️ Россия"), server("w2", "🏳️ Нидерланды"))

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true, autoModeConsiderSpeed = false),
            subscription = subscriptionOf(servers),
            networkAvailable = true,
            networkKey = "wifi",
        )

        assertEquals("w2", choice?.tag)
        assertEquals(2, probed.size)
    }

    @Test
    fun aWhitelistFallbackNeverBeatsTheNormalFallback() = runTest {
        // Neither pool measured anything: the normal fallback (the stored
        // server) is kept instead of spending a limited whitelist server on
        // an unverified guess.
        var calls = 0
        AutoSelector.install { servers, selectedTag, _, _, _ ->
            calls++
            AutoChoice(tag = selectedTag ?: servers.first().tag, usedFallback = true)
        }
        val normal = server("normal", "🇩🇪 Германия")
        val whitelist = server("wl", "🏳️ Россия")

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true),
            subscription = subscriptionOf(listOf(normal, whitelist), selected = "normal"),
            networkAvailable = true,
            networkKey = "wifi",
        )

        assertEquals("normal", choice?.tag)
        assertTrue(choice!!.usedFallback)
        assertEquals("normal pool first, whitelist as the last resort", 2, calls)
    }

    @Test
    fun aTcpOnlyNormalAnswerOpensTheWhitelistPool() = runTest {
        val probed = mutableListOf<String>()
        AutoSelector.install { servers, _, _, _, _ ->
            probed += servers.map { it.tag }
            if (servers.any { it.tag == "normal" }) {
                AutoChoice(tag = "normal", usedFallback = false, realAnswer = false)
            } else {
                AutoChoice(tag = "wl", usedFallback = false, realAnswer = true)
            }
        }

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true, autoModeConsiderSpeed = false),
            subscription = subscriptionOf(
                listOf(server("normal", "🇩🇪 Германия"), server("wl", "🏳️ Россия")),
            ),
            networkAvailable = true,
            networkKey = "wifi",
        )

        // TCP answered but the tunnel did not open: the whitelist pool is the
        // one that may still work, and its real answer wins.
        assertEquals("wl", choice?.tag)
        assertEquals(listOf("normal", "wl"), probed)
    }

    @Test
    fun aRestrictedNetworkProbesOnlyTheWhitelistPool() = runTest {
        val probed = mutableListOf<String>()
        installCountingSelector(probed) { PingState.Ok(50) }

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true, autoModeConsiderSpeed = false),
            subscription = subscriptionOf(
                listOf(server("normal", "🇩🇪 Германия"), server("wl", "🏳️ Россия")),
            ),
            networkAvailable = true,
            networkKey = "cellular",
            networkRestricted = true,
        )

        assertEquals("wl", choice?.tag)
        assertEquals(listOf("wl.example.com"), probed)
    }

    @Test
    fun aRestrictedNetworkWithoutWhitelistServersKeepsTheStoredServer() = runTest {
        AutoSelector.install { _, _, _, _, _ -> error("must not probe") }

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true),
            subscription = subscriptionOf(
                listOf(server("a", "🇩🇪 Германия"), server("b", "🇵🇱 Польша")),
            ),
            networkAvailable = true,
            networkKey = "cellular",
            networkRestricted = true,
        )

        assertNull(choice)
    }

    @Test
    fun aRestrictedWhitelistFallbackIsReportedAsNothing() = runTest {
        AutoSelector.install { _, selectedTag, _, _, _ ->
            AutoChoice(tag = selectedTag ?: "w", usedFallback = true)
        }

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true),
            subscription = subscriptionOf(
                listOf(server("normal", "🇩🇪 Германия"), server("w", "🏳️ Россия")),
            ),
            networkAvailable = true,
            networkKey = "cellular",
            networkRestricted = true,
        )

        // A fallback is not a measured server: the stored one is kept.
        assertNull(choice)
    }

    @Test
    fun aRestrictedTcpOnlyWhitelistAnswerIsReportedAsNothing() = runTest {
        AutoSelector.install { _, _, _, _, _ ->
            AutoChoice(tag = "w", usedFallback = false, realAnswer = false)
        }

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true),
            subscription = subscriptionOf(
                listOf(server("normal", "🇩🇪 Германия"), server("w", "🏳️ Россия")),
            ),
            networkAvailable = true,
            networkKey = "cellular",
            networkRestricted = true,
        )

        assertNull(choice)
    }

    @Test
    fun aRestrictedCellularNetworkWithTheToggleProbesAllServers() = runTest {
        val probed = mutableListOf<String>()
        installCountingSelector(probed) { host ->
            if (host.startsWith("wl")) PingState.Ok(5) else PingState.Ok(100)
        }

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true, autoModeConsiderSpeed = false),
            subscription = subscriptionOf(
                listOf(server("normal", "🇩🇪 Германия"), server("wl", "🏳️ Россия")),
            ),
            networkAvailable = true,
            networkKey = "cellular",
            networkRestricted = true,
            mobileNetwork = true,
        )

        // The mobile toggle includes the whitelist on a restricted link too.
        assertEquals("wl", choice?.tag)
        assertEquals(setOf("normal.example.com", "wl.example.com"), probed.toSet())
    }

    @Test
    fun aCellularNetworkWithTheToggleProbesTheWhitelistTogether() = runTest {
        val probed = mutableListOf<String>()
        installCountingSelector(probed) { host ->
            if (host.startsWith("wl")) PingState.Ok(5) else PingState.Ok(100)
        }

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true, autoModeConsiderSpeed = false),
            subscription = subscriptionOf(
                listOf(server("normal", "🇩🇪 Германия"), server("wl", "🏳️ Россия")),
            ),
            networkAvailable = true,
            networkKey = "cellular",
            mobileNetwork = true,
        )

        // One pool: the faster whitelist server wins instead of waiting for
        // the normal sweep to fail.
        assertEquals("wl", choice?.tag)
        assertEquals(setOf("normal.example.com", "wl.example.com"), probed.toSet())
    }

    @Test
    fun aCellularNetworkWithTheToggleOffKeepsTheNormalPoolFirst() = runTest {
        val probed = mutableListOf<String>()
        installCountingSelector(probed) { PingState.Ok(50) }

        val choice = AutoSelector.choose(
            settings = AppSettings(
                autoModeFull = true,
                autoModeConsiderSpeed = false,
                whitelistOnMobile = false,
            ),
            subscription = subscriptionOf(
                listOf(server("normal", "🇩🇪 Германия"), server("wl", "🏳️ Россия")),
            ),
            networkAvailable = true,
            networkKey = "cellular",
            mobileNetwork = true,
        )

        assertEquals("normal", choice?.tag)
        assertEquals(listOf("normal.example.com"), probed)
    }

    @Test
    fun theTwoPoolBudgetsFitTheHardTimeout() {
        val normal = AutoSelector.normalBudgetMs(39, considerSpeed = true)

        assertEquals(AutoSelector.AUTO_NORMAL_BUDGET_MAX_MS, normal)
        val whitelist = AutoSelector.whitelistBudgetMs(normal)
        assertTrue(whitelist >= AutoSelector.AUTO_WHITELIST_MIN_BUDGET_MS)
        assertTrue(
            normal + whitelist + AutoSelector.AUTO_BUDGET_MARGIN_MS <= AutoSelector.TIMEOUT_MS,
        )
    }

    @Test
    fun aWhitelistPoolWithoutAnswerKeepsTheNormalFallback() = runTest {
        var calls = 0
        AutoSelector.install { servers, selectedTag, _, _, _ ->
            calls++
            if (calls == 1) {
                AutoChoice(tag = selectedTag ?: servers.first().tag, usedFallback = true)
            } else {
                null
            }
        }
        val normal = server("normal", "🇩🇪 Германия")
        val whitelist = server("wl", "🏳️ Россия")

        val choice = AutoSelector.choose(
            settings = AppSettings(autoModeFull = true),
            subscription = subscriptionOf(listOf(normal, whitelist), selected = "normal"),
            networkAvailable = true,
            networkKey = "wifi",
        )

        assertEquals("normal", choice?.tag)
    }
}
