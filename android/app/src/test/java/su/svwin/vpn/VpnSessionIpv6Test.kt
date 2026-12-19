package su.svwin.vpn

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.AppSettings
import su.svwin.data.HostPort
import su.svwin.data.Ipv6Capability
import su.svwin.data.Ipv6CapabilityCache
import su.svwin.data.Ipv6Mode
import su.svwin.data.SecretCipher
import su.svwin.data.SettingsRepository
import su.svwin.data.SubscriptionOutbound

/**
 * The connect-time IPv6 decision: the service writes probe results into the
 * per-endpoint cache and [ipv6Enabled] is the only reader that turns them back
 * into "announce IPv6 in this tunnel". Without the reader the cache is dead
 * weight and AUTO never gets IPv6 (the TUN address and the core DNS flag are
 * both derived from this one value).
 */
class VpnSessionIpv6Test {

    private val server = SubscriptionOutbound(
        tag = "s1",
        protocol = "vless",
        raw = JSONObject(
            """{"settings":{"vnext":[{"address":"vpn.example","port":8443}]}}""",
        ),
    )

    private val cipher = object : SecretCipher {
        override fun encrypt(plain: String, purpose: String): ByteArray = plain.toByteArray()

        override fun decrypt(cipher: ByteArray, purpose: String): String =
            cipher.toString(Charsets.UTF_8)

        override fun decryptLegacy(cipher: ByteArray): String = cipher.toString(Charsets.UTF_8)
    }

    private fun repository() = SettingsRepository(FakeDataStore(), cipher)

    private val key = Ipv6CapabilityCache.key(HostPort("vpn.example", 8443))

    @Test
    fun autoAnnouncesIpv6OnlyForAFreshSuccessfulEntry() = runTest {
        val repository = repository()
        repository.recordIpv6Capability(key, Ipv6Capability(ok = true, checkedAtMs = 1_000))

        assertTrue(
            ipv6Enabled(AppSettings(ipv6Mode = Ipv6Mode.AUTO), server, repository, nowMs = 2_000),
        )
        assertFalse(
            "an entry past its TTL is re-probed, not trusted",
            ipv6Enabled(
                AppSettings(ipv6Mode = Ipv6Mode.AUTO),
                server,
                repository,
                nowMs = 1_000 + Ipv6CapabilityCache.TTL_MS,
            ),
        )
    }

    @Test
    fun autoWithoutAnEntryStaysIpv4Only() = runTest {
        assertFalse(
            ipv6Enabled(AppSettings(ipv6Mode = Ipv6Mode.AUTO), server, repository(), nowMs = 5),
        )
    }

    @Test
    fun aFailedProbeKeepsAutoIpv4Only() = runTest {
        val repository = repository()
        repository.recordIpv6Capability(key, Ipv6Capability(ok = false, checkedAtMs = 1_000))

        assertFalse(
            ipv6Enabled(AppSettings(ipv6Mode = Ipv6Mode.AUTO), server, repository, nowMs = 2_000),
        )
    }

    @Test
    fun explicitModesIgnoreTheCache() = runTest {
        val repository = repository()
        repository.recordIpv6Capability(key, Ipv6Capability(ok = true, checkedAtMs = 1_000))

        assertTrue(
            "ON does not need a probe",
            ipv6Enabled(AppSettings(ipv6Mode = Ipv6Mode.ON), server, repository, nowMs = 2_000),
        )
        assertFalse(
            "OFF wins over a successful probe",
            ipv6Enabled(AppSettings(ipv6Mode = Ipv6Mode.OFF), server, repository, nowMs = 2_000),
        )
    }

    @Test
    fun theDecisionReadsTheEndpointKeyNotTheTag() = runTest {
        val repository = repository()
        val other = Ipv6CapabilityCache.key(HostPort("other.example", 443))
        repository.recordIpv6Capability(other, Ipv6Capability(ok = true, checkedAtMs = 1_000))

        assertFalse(
            "another server's result is not this server's capability",
            ipv6Enabled(AppSettings(ipv6Mode = Ipv6Mode.AUTO), server, repository, nowMs = 2_000),
        )
    }

    @Test
    fun aProbeRecordedByTheServiceIsUsedByTheNextConnect() = runTest {
        VpnState.health.value = HealthState()
        val repository = repository()
        val healthServer = HealthServer(
            tag = server.tag,
            name = null,
            config = """{"outbounds":[{"tag":"s1","protocol":"vless",""" +
                """"settings":{"vnext":[{"address":"vpn.example","port":8443}]}}]}""",
        )

        recordIpv6Probe(repository, healthServer, Ipv6ProbeResult.ok(12), nowMs = 1_000)

        assertTrue(
            ipv6Enabled(AppSettings(ipv6Mode = Ipv6Mode.AUTO), server, repository, nowMs = 2_000),
        )
    }

    private class FakeDataStore(
        initial: Preferences = emptyPreferences(),
    ) : DataStore<Preferences> {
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
