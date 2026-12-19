package su.svwin.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.IOException
import kotlin.io.encoding.Base64
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * : the subscription (URL, raw document, timestamp) is persisted
 * only as AAD-bound ciphertext, legacy plaintext is migrated in place, and a
 * broken cipher or cache degrades to an empty state with an error flag.
 */
class SubscriptionRepositoryStorageTest {

    private val cipher = FakeCipher()

    @Test
    fun plaintextCacheIsMigratedToEncryptedSnapshot() = runTest {
        val store = FakeDataStore(
            preferencesOf(
                KEY_URL to URL,
                KEY_RESULT to RAW_JSON,
                KEY_UPDATED_AT to 123L,
                KEY_SELECTED_TAG to "A",
            ),
        )
        val repository = SubscriptionRepository(store, cipher)

        val state = repository.state.first()

        assertEquals(URL, state.url)
        assertEquals("Provider", state.loaded?.meta?.title)
        assertEquals(123L, state.updatedAt)
        assertEquals("A", state.selectedTag)
        assertFalse(state.storageError)
        val stored = checkNotNull(store.current()[KEY_SNAPSHOT])
        assertTrue(stored.startsWith(PREFIX + "subscription:"))
        val payload = cipher.decryptStored(stored)
        assertTrue(payload.contains(URL))
        assertTrue(payload.contains("api_version"))
        assertNull(store.current()[KEY_URL])
        assertNull(store.current()[KEY_RESULT])
        assertNull(store.current()[KEY_UPDATED_AT])
    }

    @Test
    fun encryptedSnapshotIsReadBackByANewRepository() = runTest {
        val store = FakeDataStore(
            preferencesOf(KEY_URL to URL, KEY_RESULT to RAW_JSON, KEY_SELECTED_TAG to "A"),
        )
        SubscriptionRepository(store, cipher).state.first()

        val reopened = SubscriptionRepository(store, cipher).state.first()

        assertEquals(URL, reopened.url)
        assertEquals("Provider", reopened.loaded?.meta?.title)
        assertEquals("A", reopened.selectedTag)
        assertFalse(reopened.storageError)
    }

    @Test
    fun undecryptableSnapshotYieldsEmptyStateAndErrorFlag() = runTest {
        val corrupt = PREFIX + "subscription:" + Base64.encode("not-a-ciphertext".toByteArray())
        val store = FakeDataStore(preferencesOf(KEY_SNAPSHOT to corrupt))

        val state = SubscriptionRepository(store, cipher).state.first()

        assertNull(state.url)
        assertNull(state.loaded)
        assertNull(state.updatedAt)
        assertTrue(state.storageError)
    }

    @Test
    fun snapshotEncryptedForAnotherPurposeIsRejected() = runTest {
        val foreign = cipher.encryptStored("""{"version":1,"url":"$URL"}""", purpose = "hwid")
        val store = FakeDataStore(preferencesOf(KEY_SNAPSHOT to foreign))

        val state = SubscriptionRepository(store, cipher).state.first()

        assertNull(state.url)
        assertTrue(state.storageError)
    }

    @Test
    fun savePersistsOnlyCiphertext() = runTest {
        val store = FakeDataStore(
            preferencesOf(KEY_URL to "old", KEY_RESULT to "old", KEY_UPDATED_AT to 1L),
        )
        val repository = SubscriptionRepository(store, cipher)

        val error = repository.save(URL, SubscriptionParser.parse(RAW_JSON), RAW_JSON)

        assertNull(error)
        val preferences = store.current()
        val stored = checkNotNull(preferences[KEY_SNAPSHOT])
        assertTrue(stored.startsWith(PREFIX + "subscription:"))
        assertFalse(stored.contains(URL))
        assertFalse(stored.contains("SECRET-TOKEN"))
        assertNull(preferences[KEY_URL])
        assertNull(preferences[KEY_RESULT])
        assertNull(preferences[KEY_UPDATED_AT])
        val payload = cipher.decryptStored(stored)
        assertTrue(payload.contains(URL))
        assertTrue(payload.contains("SECRET-TOKEN"))
    }

    @Test
    fun saveFailureDoesNotLeakUrlIntoError() = runTest {
        val store = FakeDataStore()
        val repository = SubscriptionRepository(store, FailingCipher())

        val error = repository.save(URL, SubscriptionParser.parse(RAW_JSON), RAW_JSON)

        assertTrue(error is SubscriptionError.StorageFailed)
        val text = error.toString()
        assertFalse(text.contains(URL))
        assertFalse(text.contains("SECRET-TOKEN"))
        assertFalse(text.contains("hunter2"))
        assertNull(store.current()[KEY_SNAPSHOT])
    }

    @Test
    fun migrationKeepsUnrelatedKeysUntouched() = runTest {
        val store = FakeDataStore(
            preferencesOf(
                KEY_URL to URL,
                KEY_RESULT to RAW_JSON,
                KEY_SELECTED_TAG to "A",
                KEY_THEME to "DARK",
            ),
        )

        SubscriptionRepository(store, cipher).state.first()

        assertEquals("A", store.current()[KEY_SELECTED_TAG])
        assertEquals("DARK", store.current()[KEY_THEME])
    }

    @Test
    fun failedMigrationKeepsPlaintextForRetryAndFlagsError() = runTest {
        val store = FakeDataStore(preferencesOf(KEY_URL to URL, KEY_RESULT to RAW_JSON))

        val state = SubscriptionRepository(store, FailingCipher()).state.first()

        assertEquals(URL, state.url)
        assertTrue(state.storageError)
        // Nothing was lost or rewritten: the next run retries the encryption.
        assertEquals(URL, store.current()[KEY_URL])
        assertNull(store.current()[KEY_SNAPSHOT])
    }

    @Test
    fun corruptCacheFileYieldsEmptyStateWithError() = runTest {
        val state = SubscriptionRepository(CorruptDataStore(), cipher).state.first()

        assertNull(state.url)
        assertTrue(state.storageError)
    }

    @Test
    fun saveKeepsValidSelectionAndDropsStaleOne() = runTest {
        val valid = FakeDataStore(preferencesOf(KEY_SELECTED_TAG to "A"))
        SubscriptionRepository(valid, cipher).save(URL, SubscriptionParser.parse(RAW_JSON), RAW_JSON)
        assertEquals("A", valid.current()[KEY_SELECTED_TAG])

        val stale = FakeDataStore(preferencesOf(KEY_SELECTED_TAG to "GONE"))
        SubscriptionRepository(stale, cipher).save(URL, SubscriptionParser.parse(RAW_JSON), RAW_JSON)
        assertNull(stale.current()[KEY_SELECTED_TAG])
    }

    @Test
    fun savePersistsTrafficFromUserinfo() = runTest {
        val store = FakeDataStore()
        val repository = SubscriptionRepository(store, cipher)

        repository.save(URL, SubscriptionParser.parse(RAW_JSON_USERINFO), RAW_JSON_USERINFO)

        val preferences = store.current()
        assertEquals(100L, preferences[KEY_TRAFFIC_TOTAL])
        assertEquals(12L, preferences[KEY_TRAFFIC_USED])
        assertEquals(2_000L, preferences[KEY_TRAFFIC_EXPIRE])
        assertTrue(preferences[KEY_TRAFFIC_UPDATED_AT] != null)
        assertEquals(88L, repository.state.first().traffic?.remainingAfter())
    }

    @Test
    fun saveWithoutUserinfoClearsPreviousTraffic() = runTest {
        val store = FakeDataStore()
        val repository = SubscriptionRepository(store, cipher)
        repository.save(URL, SubscriptionParser.parse(RAW_JSON_USERINFO), RAW_JSON_USERINFO)

        repository.save(URL, SubscriptionParser.parse(RAW_JSON), RAW_JSON)

        assertNull(store.current()[KEY_TRAFFIC_TOTAL])
        assertNull(store.current()[KEY_TRAFFIC_USED])
        assertNull(store.current()[KEY_TRAFFIC_EXPIRE])
        assertNull(repository.state.first().traffic)
    }

    @Test
    fun trafficFallsBackToSnapshotMetaWhenKeysAreMissing() = runTest {
        val store = FakeDataStore()
        SubscriptionRepository(store, cipher)
            .save(URL, SubscriptionParser.parse(RAW_JSON_USERINFO), RAW_JSON_USERINFO)
        // A snapshot saved by an older build has meta.userinfo but no keys.
        store.updateData { preferences ->
            preferences.toMutablePreferences().apply {
                remove(KEY_TRAFFIC_TOTAL)
                remove(KEY_TRAFFIC_USED)
                remove(KEY_TRAFFIC_EXPIRE)
                remove(KEY_TRAFFIC_UPDATED_AT)
            }
        }

        val traffic = SubscriptionRepository(store, cipher).state.first().traffic

        assertEquals(100L, traffic?.totalBytes)
        assertEquals(12L, traffic?.usedBytes)
        assertEquals(2_000L, traffic?.expireEpochSeconds)
    }

    @Test
    fun noSnapshotAndNoTrafficKeysYieldsNullTraffic() = runTest {
        val state = SubscriptionRepository(FakeDataStore(), cipher).state.first()
        assertNull(state.traffic)
    }

    private fun FakeCipher.encryptStored(plain: String, purpose: String = "subscription"): String =
        PREFIX + purpose + ":" + Base64.encode(encrypt(plain, purpose))

    private fun FakeCipher.decryptStored(stored: String, purpose: String = "subscription"): String {
        assertTrue("missing ciphertext marker: $stored", stored.startsWith(PREFIX))
        val body = stored.removePrefix(PREFIX)
        assertEquals(purpose, body.substringBefore(':'))
        return decrypt(Base64.decode(body.substringAfter(':')), purpose)
    }

    /** Reversible stand-in for the Keystore cipher; binds the purpose like AAD does. */
    private class FakeCipher : SecretCipher {
        override fun encrypt(plain: String, purpose: String): ByteArray =
            "fake:$purpose:$plain".toByteArray(Charsets.UTF_8)

        override fun decrypt(cipher: ByteArray, purpose: String): String {
            val text = cipher.toString(Charsets.UTF_8)
            if (!text.startsWith("fake:")) throw SecretCipherException("not a fake ciphertext")
            val body = text.removePrefix("fake:")
            val storedPurpose = body.substringBefore(':', missingDelimiterValue = "")
            if (storedPurpose != purpose) {
                throw SecretCipherException("purpose mismatch")
            }
            return body.substringAfter(':')
        }

        override fun decryptLegacy(cipher: ByteArray): String {
            val text = cipher.toString(Charsets.UTF_8)
            if (!text.startsWith("fake:")) throw SecretCipherException("not a fake ciphertext")
            return text.removePrefix("fake:")
        }
    }

    private class FailingCipher : SecretCipher {
        override fun encrypt(plain: String, purpose: String): ByteArray =
            throw SecretCipherException("keystore unavailable")

        override fun decrypt(cipher: ByteArray, purpose: String): String =
            throw SecretCipherException("keystore unavailable")

        override fun decryptLegacy(cipher: ByteArray): String =
            throw SecretCipherException("keystore unavailable")
    }

    /** In-memory DataStore so the repository logic is tested without files or Android. */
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

        fun current(): Preferences = state.value
    }

    /** Simulates a corrupt subscription file: every read and write fails like DataStore would. */
    private class CorruptDataStore : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow {
            throw CorruptionException("corrupt subscription cache", IOException("bad file"))
        }

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences = throw CorruptionException("corrupt subscription cache", IOException("bad file"))
    }

    private companion object {
        const val PREFIX = "enc.v1:"
        const val URL = "https://panel.example/sub/SECRET-TOKEN"

        val RAW_JSON = """
            {
              "api_version": 1,
              "meta": {"title": "Provider"},
              "outbounds": [
                {
                  "tag": "A",
                  "protocol": "vless",
                  "raw": {
                    "tag": "A",
                    "uuid": "11111111-2222-3333-4444-555555555555",
                    "password": "hunter2"
                  }
                }
              ]
            }
        """.trimIndent()

        val RAW_JSON_USERINFO = """
            {
              "api_version": 1,
              "meta": {
                "title": "Provider",
                "userinfo": {"upload": 5, "download": 7, "total": 100, "expire": 2000}
              },
              "outbounds": [{"tag": "A", "protocol": "vless", "raw": {"tag": "A"}}]
            }
        """.trimIndent()

        val KEY_SNAPSHOT = stringPreferencesKey("snapshot")
        val KEY_URL = stringPreferencesKey("url")
        val KEY_RESULT = stringPreferencesKey("last_result")
        val KEY_UPDATED_AT = longPreferencesKey("updated_at")
        val KEY_SELECTED_TAG = stringPreferencesKey("selected_tag")
        val KEY_THEME = stringPreferencesKey("theme_mode")
        val KEY_TRAFFIC_TOTAL = longPreferencesKey("traffic_total")
        val KEY_TRAFFIC_USED = longPreferencesKey("traffic_used")
        val KEY_TRAFFIC_EXPIRE = longPreferencesKey("traffic_expire")
        val KEY_TRAFFIC_UPDATED_AT = longPreferencesKey("traffic_updated_at")
    }
}
