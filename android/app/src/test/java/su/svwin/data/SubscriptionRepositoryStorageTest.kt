package su.svwin.data

import androidx.datastore.preferences.core.preferencesOf
import kotlin.io.encoding.Base64
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * : each subscription (URL, raw document, timestamp) is persisted
 * only as AAD-bound ciphertext, legacy plaintext/single-snapshot caches are
 * migrated in place, and a broken cipher or cache degrades to an empty state
 * with an error flag.
 */
class SubscriptionRepositoryStorageTest {

    private val cipher = FakeSubscriptionCipher()

    @Test
    fun plaintextCacheIsMigratedToEncryptedRecord() = runTest {
        val store = InMemoryPreferencesDataStore(
            preferencesOf(
                StoredKeys.legacyUrl to URL,
                StoredKeys.legacyResult to RAW_JSON,
                StoredKeys.legacyUpdatedAt to 123L,
                StoredKeys.legacySelectedTag to "A",
                StoredKeys.legacyTrafficTotal to 100L,
                StoredKeys.legacyNextRefresh to 999L,
                StoredKeys.legacyFailures to 2,
            ),
        )
        val repository = SubscriptionRepository(store, cipher)

        val state = repository.subscriptions.first()

        assertEquals(1, state.records.size)
        val record = state.records.single()
        assertEquals(URL, record.url)
        assertEquals("Provider", record.loaded?.meta?.title)
        assertEquals(123L, record.updatedAt)
        assertEquals("A", record.selectedTag)
        assertEquals(100L, record.traffic?.totalBytes)
        assertEquals(999L, record.nextRefreshAtMillis)
        assertEquals(2, record.refreshFailures)
        assertEquals(record.id, state.activeId)
        assertFalse(state.storageError)

        val preferences = store.current()
        val stored = checkNotNull(preferences[StoredKeys.blob(record.id)])
        assertTrue(stored.startsWith(ENC_MARKER + "subscription:"))
        val payload = cipher.decryptStored(stored, recordPurpose(record.id))
        assertTrue(payload.contains(URL))
        assertTrue(payload.contains("api_version"))
        assertNull(preferences[StoredKeys.legacySnapshot])
        assertNull(preferences[StoredKeys.legacyUrl])
        assertNull(preferences[StoredKeys.legacyResult])
        assertNull(preferences[StoredKeys.legacyUpdatedAt])
        assertNull(preferences[StoredKeys.legacySelectedTag])
        assertNull(preferences[StoredKeys.legacyTrafficTotal])
        assertNull(preferences[StoredKeys.legacyNextRefresh])
        assertNull(preferences[StoredKeys.legacyFailures])
    }

    @Test
    fun encryptedSnapshotIsMigratedPreservingSelectionAndSchedule() = runTest {
        val legacyBlob = cipher.encryptStored(
            snapshotJson(URL, RAW_JSON),
            cipherPurpose = "subscription",
        )
        val store = InMemoryPreferencesDataStore(
            preferencesOf(
                StoredKeys.legacySnapshot to legacyBlob,
                StoredKeys.legacySelectedTag to "A",
                StoredKeys.legacyTrafficUsed to 7L,
                StoredKeys.legacyNextRefresh to 777L,
                StoredKeys.legacyFailures to 1,
            ),
        )

        val state = SubscriptionRepository(store, cipher).subscriptions.first()

        val record = state.records.single()
        assertEquals(URL, record.url)
        assertEquals("Provider", record.loaded?.meta?.title)
        assertEquals(123L, record.updatedAt)
        assertEquals("A", record.selectedTag)
        assertEquals(7L, record.traffic?.usedBytes)
        assertEquals(777L, record.nextRefreshAtMillis)
        assertEquals(1, record.refreshFailures)
        assertEquals(record.id, state.activeId)
        assertNull(store.current()[StoredKeys.legacySnapshot])
    }

    @Test
    fun migrationIsIdempotent() = runTest {
        val store = InMemoryPreferencesDataStore(
            preferencesOf(StoredKeys.legacyUrl to URL, StoredKeys.legacyResult to RAW_JSON),
        )

        val first = SubscriptionRepository(store, cipher).subscriptions.first()
        val second = SubscriptionRepository(store, cipher).subscriptions.first()

        assertEquals(1, second.records.size)
        assertEquals(first.records.map { it.id }, second.records.map { it.id })
    }

    @Test
    fun migratedRecordIsReadBackByANewRepository() = runTest {
        val store = InMemoryPreferencesDataStore(
            preferencesOf(
                StoredKeys.legacyUrl to URL,
                StoredKeys.legacyResult to RAW_JSON,
                StoredKeys.legacySelectedTag to "A",
            ),
        )
        SubscriptionRepository(store, cipher).subscriptions.first()

        val reopened = SubscriptionRepository(store, cipher).state.first()

        assertEquals(URL, reopened.url)
        assertEquals("Provider", reopened.loaded?.meta?.title)
        assertEquals("A", reopened.selectedTag)
        assertFalse(reopened.storageError)
    }

    @Test
    fun undecryptableSnapshotYieldsEmptyStateAndErrorFlag() = runTest {
        val corrupt = ENC_MARKER + "subscription:" + Base64.encode("not-a-ciphertext".toByteArray())
        val store = InMemoryPreferencesDataStore(preferencesOf(StoredKeys.legacySnapshot to corrupt))

        val state = SubscriptionRepository(store, cipher).subscriptions.first()

        assertTrue(state.records.isEmpty())
        assertTrue(state.storageError)
        assertNull(state.subscription.url)
        assertNull(state.subscription.loaded)
        assertNull(state.subscription.updatedAt)
    }

    @Test
    fun snapshotEncryptedForAnotherPurposeIsRejected() = runTest {
        val foreign = cipher.encryptStored(
            snapshotJson(URL, RAW_JSON),
            cipherPurpose = "hwid",
        )
        val store = InMemoryPreferencesDataStore(preferencesOf(StoredKeys.legacySnapshot to foreign))

        val state = SubscriptionRepository(store, cipher).subscriptions.first()

        assertNull(state.subscription.url)
        assertTrue(state.storageError)
    }

    @Test
    fun savePersistsOnlyCiphertext() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)

        val result = repository.saveDocument(URL, RAW_JSON)

        assertNull(result.error)
        val id = checkNotNull(result.id)
        val preferences = store.current()
        val stored = checkNotNull(preferences[StoredKeys.blob(id)])
        assertTrue(stored.startsWith(ENC_MARKER + "subscription:"))
        assertFalse(stored.contains(URL))
        assertFalse(stored.contains("SECRET-TOKEN"))
        assertNull(preferences[StoredKeys.legacyUrl])
        assertNull(preferences[StoredKeys.legacyResult])
        assertNull(preferences[StoredKeys.legacyUpdatedAt])
        val payload = cipher.decryptStored(stored, recordPurpose(id))
        assertTrue(payload.contains(URL))
        assertTrue(payload.contains("SECRET-TOKEN"))
        assertEquals(URL, repository.subscriptions.first().records.single().url)
    }

    @Test
    fun saveFailureDoesNotLeakUrlIntoError() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, FailingSubscriptionCipher())

        val result = repository.saveDocument(URL, RAW_JSON)

        assertTrue(result.error is SubscriptionError.StorageFailed)
        assertNull(result.id)
        val text = result.error.toString()
        assertFalse(text.contains(URL))
        assertFalse(text.contains("SECRET-TOKEN"))
        assertFalse(text.contains("hunter2"))
        assertTrue(store.current().asMap().isEmpty())
    }

    @Test
    fun migrationKeepsUnrelatedKeysUntouched() = runTest {
        val store = InMemoryPreferencesDataStore(
            preferencesOf(
                StoredKeys.legacyUrl to URL,
                StoredKeys.legacyResult to RAW_JSON,
                StoredKeys.legacySelectedTag to "A",
                StoredKeys.theme to "DARK",
            ),
        )

        SubscriptionRepository(store, cipher).subscriptions.first()

        assertEquals("DARK", store.current()[StoredKeys.theme])
    }

    @Test
    fun failedMigrationKeepsPlaintextForRetryAndFlagsError() = runTest {
        val store = InMemoryPreferencesDataStore(
            preferencesOf(StoredKeys.legacyUrl to URL, StoredKeys.legacyResult to RAW_JSON),
        )

        val state = SubscriptionRepository(store, FailingSubscriptionCipher()).subscriptions.first()

        assertEquals(URL, state.subscription.url)
        assertTrue(state.storageError)
        // Nothing was lost or rewritten: the next run retries the encryption.
        assertEquals(URL, store.current()[StoredKeys.legacyUrl])
        assertNull(store.current()[StoredKeys.ids])
    }

    @Test
    fun corruptCacheFileYieldsEmptyStateWithError() = runTest {
        val state = SubscriptionRepository(CorruptPreferencesDataStore(), cipher).state.first()

        assertNull(state.url)
        assertTrue(state.storageError)
    }

    @Test
    fun saveKeepsValidSelectionAndDropsStaleOne() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)
        val id = checkNotNull(repository.saveDocument(URL, RAW_JSON_AB).id)

        repository.selectServer(id, "B")
        repository.saveDocument(URL, RAW_JSON_AB)

        assertEquals("B", repository.subscriptions.first().records.single().selectedTag)

        repository.saveDocument(URL, RAW_JSON)

        assertNull(repository.subscriptions.first().records.single().selectedTag)
    }

    @Test
    fun savePersistsTrafficFromUserinfo() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)

        val id = checkNotNull(
            repository.saveDocument(URL, RAW_JSON_USERINFO).id,
        )

        val preferences = store.current()
        assertEquals(100L, preferences[StoredKeys.trafficTotal(id)])
        assertEquals(12L, preferences[StoredKeys.trafficUsed(id)])
        assertEquals(2_000L, preferences[StoredKeys.trafficExpire(id)])
        assertTrue(preferences[StoredKeys.trafficUpdatedAt(id)] != null)
        assertEquals(88L, repository.state.first().traffic?.remainingAfter())
    }

    @Test
    fun saveWithoutUserinfoClearsPreviousTraffic() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)
        val id = checkNotNull(
            repository.saveDocument(URL, RAW_JSON_USERINFO).id,
        )

        repository.saveDocument(URL, RAW_JSON)

        assertNull(store.current()[StoredKeys.trafficTotal(id)])
        assertNull(store.current()[StoredKeys.trafficUsed(id)])
        assertNull(store.current()[StoredKeys.trafficExpire(id)])
        assertNull(repository.state.first().traffic)
    }

    @Test
    fun trafficFallsBackToSnapshotMetaWhenKeysAreMissing() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)
        val id = checkNotNull(
            repository.saveDocument(URL, RAW_JSON_USERINFO).id,
        )
        // A snapshot saved by an older build has meta.userinfo but no keys.
        store.updateData { preferences ->
            preferences.toMutablePreferences().apply {
                remove(StoredKeys.trafficTotal(id))
                remove(StoredKeys.trafficUsed(id))
                remove(StoredKeys.trafficExpire(id))
                remove(StoredKeys.trafficUpdatedAt(id))
            }
        }

        val traffic = SubscriptionRepository(store, cipher).state.first().traffic

        assertEquals(100L, traffic?.totalBytes)
        assertEquals(12L, traffic?.usedBytes)
        assertEquals(2_000L, traffic?.expireEpochSeconds)
    }

    @Test
    fun noSnapshotAndNoTrafficKeysYieldsNullTraffic() = runTest {
        val state = SubscriptionRepository(InMemoryPreferencesDataStore(), cipher).state.first()
        assertNull(state.traffic)
    }

    private companion object {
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

        val RAW_JSON_AB = """
            {
              "api_version": 1,
              "meta": {"title": "Provider"},
              "outbounds": [
                {"tag": "A", "protocol": "vless", "raw": {"tag": "A"}},
                {"tag": "B", "protocol": "trojan", "raw": {"tag": "B"}}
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
    }
}
