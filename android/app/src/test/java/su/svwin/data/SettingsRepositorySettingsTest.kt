package su.svwin.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Persistence round trips and the read-side clamping of the non-HWID
 * settings: a hand-edited or downgraded settings file cannot put the service
 * into an unusable range.
 */
class SettingsRepositorySettingsTest {

    private val cipher = object : SecretCipher {
        override fun encrypt(plain: String, purpose: String): ByteArray =
            "fake:$purpose:$plain".toByteArray()

        override fun decrypt(cipher: ByteArray, purpose: String): String =
            cipher.toString(Charsets.UTF_8).removePrefix("fake:$purpose:")

        override fun decryptLegacy(cipher: ByteArray): String =
            cipher.toString(Charsets.UTF_8).removePrefix("fake:")
    }

    @Test
    fun emptyStoreYieldsDocumentedDefaults() = runTest {
        val settings = SettingsRepository(FakeDataStore(), cipher).settings.first()

        assertEquals(AppSettings(), settings.copy(hwidValue = "1", presetHwidValue = ""))
    }

    @Test
    fun everySetterRoundTripsThroughTheStore() = runTest {
        val store = FakeDataStore()
        val repository = SettingsRepository(store, cipher)

        repository.setMtu(1380)
        repository.setDnsMode(DnsMode.DOH)
        repository.setDohUrl("  https://dns.example/dns-query  ")
        repository.setDnsQueryStrategy(DnsQueryStrategy.IPV4)
        repository.setRoutingMode(RoutingMode.EXCEPT_SELECTED)
        repository.setSelectedApps(setOf("com.example.chat", "com.example.bank"))
        repository.setLanBypass(true)
        repository.setCheckTimeout(9)
        repository.setServerOrder(ServerOrder.PING)
        repository.setMaxAttempts(5)
        repository.setMuxEnabled(true)
        repository.setMuxConcurrency(12)
        repository.setKeepalive(60)
        repository.setLanguage(AppLanguage.EN)
        repository.setShowSpeed(false)
        repository.setCompactList(true)
        repository.setLogLevel(LogLevel.WARN)
        repository.setAutoModeFull(true)

        val settings = repository.settings.first()
        assertEquals(1380, settings.mtu)
        assertEquals(DnsMode.DOH, settings.dnsMode)
        assertEquals("https://dns.example/dns-query", settings.dohUrl)
        assertEquals(DnsQueryStrategy.IPV4, settings.dnsQueryStrategy)
        assertEquals(RoutingMode.EXCEPT_SELECTED, settings.routingMode)
        assertEquals(setOf("com.example.chat", "com.example.bank"), settings.selectedApps)
        assertEquals(true, settings.lanBypass)
        assertEquals(9, settings.checkTimeoutSeconds)
        assertEquals(ServerOrder.PING, settings.serverOrder)
        assertEquals(5, settings.maxAttempts)
        assertEquals(true, settings.muxEnabled)
        assertEquals(12, settings.muxConcurrency)
        assertEquals(60, settings.keepaliveSeconds)
        assertEquals(AppLanguage.EN, settings.language)
        assertEquals(false, settings.showSpeed)
        assertEquals(true, settings.compactList)
        assertEquals(LogLevel.WARN, settings.logLevel)
        assertEquals(true, settings.autoModeFull)
    }

    @Test
    fun autoModeFullDefaultsToOffAndRoundTrips() = runTest {
        val repository = SettingsRepository(FakeDataStore(), cipher)

        assertEquals(false, repository.settings.first().autoModeFull)

        repository.setAutoModeFull(true)
        assertEquals(true, repository.settings.first().autoModeFull)

        repository.setAutoModeFull(false)
        assertEquals(false, repository.settings.first().autoModeFull)
    }

    @Test
    fun autoModeConsiderSpeedDefaultsToOnAndRoundTrips() = runTest {
        val repository = SettingsRepository(FakeDataStore(), cipher)

        assertEquals(true, repository.settings.first().autoModeConsiderSpeed)

        repository.setAutoModeConsiderSpeed(false)
        assertEquals(false, repository.settings.first().autoModeConsiderSpeed)

        repository.setAutoModeConsiderSpeed(true)
        assertEquals(true, repository.settings.first().autoModeConsiderSpeed)
    }

    @Test
    fun whitelistSettingsDefaultAndRoundTrip() = runTest {
        val repository = SettingsRepository(FakeDataStore(), cipher)
        val defaults = repository.settings.first()

        assertEquals(ServerWhitelist.DEFAULT_MARKER, defaults.whitelistMarker)
        assertEquals(true, defaults.whitelistLastResort)
        assertEquals(true, defaults.whitelistOnMobile)

        repository.setWhitelistMarker(" белый список, 🏳 ")
        repository.setWhitelistLastResort(false)
        repository.setWhitelistOnMobile(false)

        val settings = repository.settings.first()
        assertEquals(" белый список, 🏳 ", settings.whitelistMarker)
        assertEquals(false, settings.whitelistLastResort)
        assertEquals(false, settings.whitelistOnMobile)
    }

    @Test
    fun whitelistOnMobileIsParsedFromItsKeyAndDefaultsToOn() = runTest {
        val stored = FakeDataStore(preferencesOf(booleanPreferencesKey("whitelist_on_mobile") to false))

        assertEquals(false, SettingsRepository(stored, cipher).settings.first().whitelistOnMobile)
        assertEquals(true, SettingsRepository(FakeDataStore(), cipher).settings.first().whitelistOnMobile)
    }

    @Test
    fun mtuModeDefaultsToAutoAndRoundTrips() = runTest {
        val store = FakeDataStore()
        val repository = SettingsRepository(store, cipher)

        assertEquals(MtuMode.AUTO, repository.settings.first().mtuMode)

        repository.setMtuMode(MtuMode.MANUAL)
        assertEquals(MtuMode.MANUAL, repository.settings.first().mtuMode)

        repository.setMtuMode(MtuMode.AUTO)
        assertEquals(MtuMode.AUTO, repository.settings.first().mtuMode)
    }

    @Test
    fun storedMtuWithoutModeIsKeptAsAManualOverride() = runTest {
        // Pre- settings store only the slider value; the user chose it.
        val legacy = FakeDataStore(preferencesOf(intPreferencesKey("mtu") to 1360))

        val settings = SettingsRepository(legacy, cipher).settings.first()

        assertEquals(1360, settings.mtu)
        assertEquals(MtuMode.MANUAL, settings.mtuMode)
    }

    @Test
    fun ipv6ModeDefaultsToAutoAndRoundTrips() = runTest {
        val store = FakeDataStore()
        val repository = SettingsRepository(store, cipher)

        assertEquals(Ipv6Mode.AUTO, repository.settings.first().ipv6Mode)

        repository.setIpv6Mode(Ipv6Mode.ON)
        assertEquals(Ipv6Mode.ON, repository.settings.first().ipv6Mode)

        repository.setIpv6Mode(Ipv6Mode.OFF)
        assertEquals(Ipv6Mode.OFF, repository.settings.first().ipv6Mode)
    }

    @Test
    fun legacyIpv6BooleanIsMigratedOnRead() = runTest {
        val on = FakeDataStore(preferencesOf(booleanPreferencesKey("ipv6_tunnel") to true))
        val off = FakeDataStore(preferencesOf(booleanPreferencesKey("ipv6_tunnel") to false))

        assertEquals(Ipv6Mode.ON, SettingsRepository(on, cipher).settings.first().ipv6Mode)
        assertEquals(Ipv6Mode.OFF, SettingsRepository(off, cipher).settings.first().ipv6Mode)
    }

    @Test
    fun theNewIpv6ModeWinsOverTheLegacyBoolean() = runTest {
        val store = FakeDataStore(
            preferencesOf(
                stringPreferencesKey("ipv6_mode") to "OFF",
                booleanPreferencesKey("ipv6_tunnel") to true,
            ),
        )

        assertEquals(Ipv6Mode.OFF, SettingsRepository(store, cipher).settings.first().ipv6Mode)
    }

    @Test
    fun writingTheIpv6ModeDropsTheLegacyKey() = runTest {
        val store = FakeDataStore(preferencesOf(booleanPreferencesKey("ipv6_tunnel") to true))
        val repository = SettingsRepository(store, cipher)

        repository.setIpv6Mode(Ipv6Mode.OFF)

        val stored = store.data.first()
        assertEquals("OFF", stored[stringPreferencesKey("ipv6_mode")])
        assertEquals(null, stored[booleanPreferencesKey("ipv6_tunnel")])
    }

    @Test
    fun ipv6CapabilitiesArePersistedPerKey() = runTest {
        val repository = SettingsRepository(FakeDataStore(), cipher)

        repository.recordIpv6Capability("aa", Ipv6Capability(ok = true, checkedAtMs = 10))
        repository.recordIpv6Capability("bb", Ipv6Capability(ok = false, checkedAtMs = 20))

        assertEquals(Ipv6Capability(ok = true, checkedAtMs = 10), repository.ipv6Capability("aa"))
        assertEquals(Ipv6Capability(ok = false, checkedAtMs = 20), repository.ipv6Capability("bb"))
        assertEquals(null, repository.ipv6Capability("missing"))
    }

    @Test
    fun logServerSwitchesDefaultsOffAndRoundTrips() = runTest {
        val store = FakeDataStore()
        val repository = SettingsRepository(store, cipher)

        assertEquals(false, repository.settings.first().logServerSwitches)

        repository.setLogServerSwitches(true)

        assertEquals(true, repository.settings.first().logServerSwitches)
    }

    @Test
    fun customHwidSetInSettingsReachesTheSubscriptionIdentity() = runTest {
        val store = FakeDataStore()
        val repository = SettingsRepository(store, cipher)

        repository.setHwidMode(HwidMode.CUSTOM)
        repository.setHwidValue("my-hwid")

        val settings = repository.settings.first()
        val identity = org.json.JSONObject(
            checkNotNull(
                SubscriptionIdentity.build(
                    settings,
                    androidId = null,
                    device = SubscriptionIdentity.Device(),
                ),
            ),
        ).getJSONObject("config")

        assertEquals("custom", identity.getString("mode"))
        assertEquals("my-hwid", identity.getString("custom_value"))
    }

    @Test
    fun settersClampOutOfRangeNumbers() = runTest {
        val store = FakeDataStore()
        val repository = SettingsRepository(store, cipher)

        repository.setMtu(100)
        repository.setCheckTimeout(99)
        repository.setMaxAttempts(0)
        repository.setMuxConcurrency(0)
        repository.setKeepalive(999)

        val settings = repository.settings.first()
        assertEquals(AppSettings.MTU_MIN, settings.mtu)
        assertEquals(AppSettings.CHECK_TIMEOUT_MAX, settings.checkTimeoutSeconds)
        assertEquals(AppSettings.MAX_ATTEMPTS_MIN, settings.maxAttempts)
        assertEquals(AppSettings.MUX_CONCURRENCY_MIN, settings.muxConcurrency)
        assertEquals(AppSettings.KEEPALIVE_MAX, settings.keepaliveSeconds)
    }

    @Test
    fun storedOutOfRangeAndUnknownValuesAreSanitizedOnRead() = runTest {
        val store = FakeDataStore(
            preferencesOf(
                intPreferencesKey("mtu") to 10_000,
                intPreferencesKey("check_timeout_seconds") to 0,
                intPreferencesKey("max_attempts") to 99,
                intPreferencesKey("mux_concurrency") to 0,
                intPreferencesKey("keepalive_seconds") to 0,
                stringPreferencesKey("dns_mode") to "DOT",
                stringPreferencesKey("dns_query_strategy") to "UseIP",
                stringPreferencesKey("routing_mode") to "BLACKLIST",
                stringPreferencesKey("server_order") to "RANDOM",
                stringPreferencesKey("language") to "DE",
                stringPreferencesKey("log_level") to "VERBOSE",
            ),
        )

        val settings = SettingsRepository(store, cipher).settings.first()

        assertEquals(AppSettings.MTU_MAX, settings.mtu)
        assertEquals(AppSettings.CHECK_TIMEOUT_MIN, settings.checkTimeoutSeconds)
        assertEquals(AppSettings.MAX_ATTEMPTS_MAX, settings.maxAttempts)
        assertEquals(DnsMode.SYSTEM, settings.dnsMode)
        assertEquals(DnsQueryStrategy.AUTO, settings.dnsQueryStrategy)
        assertEquals(RoutingMode.ALL, settings.routingMode)
        assertEquals(ServerOrder.LIST, settings.serverOrder)
        assertEquals(AppLanguage.SYSTEM, settings.language)
        assertEquals(AppSettings.MUX_CONCURRENCY_MIN, settings.muxConcurrency)
        assertEquals(AppSettings.KEEPALIVE_MIN, settings.keepaliveSeconds)
        assertEquals(LogLevel.INFO, settings.logLevel)
    }

    private class FakeDataStore(initial: Preferences = emptyPreferences()) :
        DataStore<Preferences> {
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
