package su.svwin.data

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Several subscriptions in one store: per-record selection, allowance and
 * schedule, active switching, removal and the single-state projection.
 */
class SubscriptionsRepositoryTest {

    private val cipher = FakeSubscriptionCipher()

    @Test
    fun saveCreatesTwoRecordsWithDistinctTitles() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)

        val first = repository.saveRecord(URL_ONE, json("One", "A", "B"))
        val second = repository.saveRecord(URL_TWO, json("Two", "C"))

        assertNotEquals(first, second)
        val state = repository.subscriptions.first()
        assertEquals(2, state.records.size)
        assertEquals(listOf("One", "Two"), state.records.map { it.title })
        assertEquals(second, state.activeId)
        assertEquals(2, state.records.first().serverCount)
        assertEquals(1, state.records.last().serverCount)
    }

    @Test
    fun sameUrlUpdatesInsteadOfDuplicating() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)

        val first = repository.saveRecord(URL_ONE, json("One", "A"))
        val second = repository.saveRecord(URL_ONE, json("Renamed", "A", "B"))

        assertEquals(first, second)
        val records = repository.subscriptions.first().records
        assertEquals(1, records.size)
        assertEquals("Renamed", records.single().title)
        assertEquals(2, records.single().serverCount)
    }

    @Test
    fun existingIdWinsOverUrlMatch() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)
        val first = repository.saveRecord(URL_ONE, json("One", "A"))
        repository.saveRecord(URL_TWO, json("Two", "B"))

        val result = repository.save(
            URL_TWO,
            SubscriptionParser.parse(json("Moved", "A")),
            json("Moved", "A"),
            existingId = first,
        )

        assertEquals(first, result.id)
        val records = repository.subscriptions.first().records
        assertEquals(2, records.size)
        assertEquals(URL_TWO, records.first { it.id == first }.url)
        assertEquals("Moved", records.first { it.id == first }.title)
    }

    @Test
    fun makeActiveFalseKeepsTheActiveRecord() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)
        val first = repository.saveRecord(URL_ONE, json("One", "A"))

        repository.save(
            URL_TWO,
            SubscriptionParser.parse(json("Two", "B")),
            json("Two", "B"),
            makeActive = false,
        )

        val state = repository.subscriptions.first()
        assertEquals(first, state.activeId)
        assertEquals(2, state.records.size)
    }

    @Test
    fun recordsKeepIndependentSelectionTrafficAndSchedule() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)
        val first = repository.saveRecord(
            URL_ONE,
            json("One", "A", userinfo = JSONObject().put("total", 100).put("upload", 1).put("download", 2)),
        )
        val second = repository.saveRecord(
            URL_TWO,
            json("Two", "B", userinfo = JSONObject().put("total", 200).put("upload", 3).put("download", 4)),
        )

        repository.selectServer(first, "A")
        repository.saveRefreshSchedule(first, nextRefreshAtMillis = 111L, consecutiveFailures = 3)

        val state = repository.subscriptions.first()
        val one = state.records.first { it.id == first }
        val two = state.records.first { it.id == second }
        assertEquals("A", one.selectedTag)
        assertNull(two.selectedTag)
        assertEquals(100L, one.traffic?.totalBytes)
        assertEquals(200L, two.traffic?.totalBytes)
        assertEquals(111L, one.nextRefreshAtMillis)
        assertEquals(3, one.refreshFailures)
        assertNotEquals(111L, two.nextRefreshAtMillis)
        assertEquals(0, two.refreshFailures)
    }

    @Test
    fun selectSubscriptionSwitchesActiveProjection() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)
        val first = repository.saveRecord(URL_ONE, json("One", "A"))
        repository.saveRecord(URL_TWO, json("Two", "B"))

        repository.selectSubscription(first)

        val state = repository.subscriptions.first()
        assertEquals(first, state.activeId)
        assertEquals(URL_ONE, state.subscription.url)
        assertEquals("One", state.subscription.loaded?.meta?.title)
        assertEquals(URL_ONE, repository.state.first().url)
    }

    @Test
    fun activateServerSetsActiveAndSelectionInOneEdit() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)
        val first = repository.saveRecord(URL_ONE, json("One", "A"))
        val second = repository.saveRecord(URL_TWO, json("Two", "B"))

        repository.activateServer(first, "A")

        val state = repository.subscriptions.first()
        assertEquals(first, state.activeId)
        assertEquals("A", state.records.first { it.id == first }.selectedTag)
        assertNull(state.records.first { it.id == second }.selectedTag)

        repository.activateServer(second, null)

        val cleared = repository.subscriptions.first()
        assertEquals(second, cleared.activeId)
        assertNull(cleared.records.first { it.id == second }.selectedTag)
    }

    @Test
    fun removingActiveRecordFallsBackToFirstRemaining() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)
        val first = repository.saveRecord(URL_ONE, json("One", "A"))
        val second = repository.saveRecord(URL_TWO, json("Two", "B"))
        val third = repository.saveRecord(URL_THREE, json("Three", "C"))
        repository.selectSubscription(second)

        assertTrue(repository.removeSubscription(second))

        val state = repository.subscriptions.first()
        assertEquals(listOf(first, third), state.records.map { it.id })
        assertEquals(first, state.activeId)
        assertFalse(repository.removeSubscription(second))
    }

    @Test
    fun removingTheLastRecordLeavesAnEmptyState() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)
        val only = repository.saveRecord(URL_ONE, json("One", "A"))

        repository.removeSubscription(only)

        val state = repository.subscriptions.first()
        assertTrue(state.isEmpty)
        assertNull(state.active)
        assertNull(state.activeId)
        assertEquals(SubscriptionState(), state.subscription)
        assertTrue(store.current().asMap().keys.none { it.name.startsWith("subs.v2.rec.") })
    }

    @Test
    fun brokenBlobSkipsOnlyThatRecord() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)
        val first = repository.saveRecord(URL_ONE, json("One", "A"))
        val second = repository.saveRecord(URL_TWO, json("Two", "B"))
        store.updateData { preferences ->
            preferences.toMutablePreferences().apply {
                this[StoredKeys.blob(second)] = "not-a-blob"
            }
        }

        val state = repository.subscriptions.first()

        assertEquals(listOf(first), state.records.map { it.id })
        assertTrue(state.storageError)
        assertEquals(URL_ONE, state.subscription.url)
    }

    @Test
    fun blobCannotBeMovedBetweenRecords() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)
        val first = repository.saveRecord(URL_ONE, json("One", "A"))
        val second = repository.saveRecord(URL_TWO, json("Two", "B"))
        val firstBlob = checkNotNull(store.current()[StoredKeys.blob(first)])
        store.updateData { preferences ->
            preferences.toMutablePreferences().apply {
                this[StoredKeys.blob(second)] = firstBlob
            }
        }

        val state = repository.subscriptions.first()

        assertEquals(listOf(first), state.records.map { it.id })
        assertTrue(state.storageError)
    }

    @Test
    fun legacyWrappersTargetTheActiveRecord() = runTest {
        val store = InMemoryPreferencesDataStore()
        val repository = SubscriptionRepository(store, cipher)
        val first = repository.saveRecord(URL_ONE, json("One", "A"))
        val second = repository.saveRecord(URL_TWO, json("Two", "B"))

        repository.select("B")
        repository.saveRefreshSchedule(nextRefreshAtMillis = 555L, consecutiveFailures = 2)

        val state = repository.subscriptions.first()
        val active = state.records.first { it.id == second }
        val inactive = state.records.first { it.id == first }
        assertEquals("B", active.selectedTag)
        assertNull(inactive.selectedTag)
        assertEquals(555L, active.nextRefreshAtMillis)
        assertEquals(2, active.refreshFailures)
        assertEquals(0, inactive.refreshFailures)
    }

    @Test
    fun stateProjectionsFallBackToTheFirstRecord() = runTest {
        val record = SubscriptionRecord(
            id = "r1",
            url = URL_ONE,
            loaded = SubscriptionParser.parse(json("One", "A", "B")),
            selectedTag = "B",
        )
        val state = SubscriptionsState(records = listOf(record), activeId = "missing")

        assertEquals(record, state.active)
        assertEquals("B", state.subscription.selectedTag)
        assertEquals("B", state.subscription.selected?.tag)
        assertFalse(state.isEmpty)
        assertTrue(SubscriptionsState().isEmpty)
        assertEquals(SubscriptionState(), SubscriptionsState().subscription)
    }

    private suspend fun SubscriptionRepository.saveRecord(url: String, document: String): String =
        checkNotNull(saveDocument(url, document).id)

    private fun json(
        title: String,
        vararg tags: String,
        userinfo: JSONObject? = null,
    ): String {
        val outbounds = JSONArray()
        tags.forEach { tag ->
            outbounds.put(
                JSONObject()
                    .put("tag", tag)
                    .put("protocol", "vless")
                    .put("raw", JSONObject().put("tag", tag)),
            )
        }
        val meta = JSONObject().put("title", title)
        if (userinfo != null) meta.put("userinfo", userinfo)
        return JSONObject()
            .put("api_version", 1)
            .put("meta", meta)
            .put("outbounds", outbounds)
            .toString()
    }

    private companion object {
        const val URL_ONE = "https://panel.example/sub/ONE"
        const val URL_TWO = "https://panel.example/sub/TWO"
        const val URL_THREE = "https://panel.example/sub/THREE"
    }
}
