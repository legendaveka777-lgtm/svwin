package su.svwin.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import java.util.UUID
import kotlin.io.encoding.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import su.svwin.core.NativeCore

private val Context.subscriptionDataStore: DataStore<Preferences> by
    preferencesDataStore(name = "subscription")

/**
 * Outcome of a subscription load. [Success.rawJson] is the untouched
 * `subscription-loaded-v1` document, so [SubscriptionRepository.save] can
 * persist exactly what the core returned.
 */
sealed interface SubscriptionLoadResult {
    data class Success(
        val subscription: LoadedSubscription,
        val rawJson: String,
    ) : SubscriptionLoadResult

    data class Failure(val error: SubscriptionError) : SubscriptionLoadResult
}

/**
 * Loads subscriptions through the Rust core and caches the saved results.
 *
 * [load] is a pure preview: it never writes to disk. Persisting happens only
 * in [save], after the user confirms.
 *
 * `loadSubscription` is blocking network I/O, so it always runs on
 * [Dispatchers.IO] (`contracts/jni.md`, subscription-v1).
 *
 * Several subscriptions are stored side by side. URL, raw document and
 * timestamp of each record are serialized together and encrypted through
 * [SecretCipher] (Android Keystore in production) with the `subscription`
 * purpose, extended with the record id so the ciphertext is bound (as AAD)
 * to the record it belongs to: a blob cannot be replayed as another
 * subscription. The non-secret bookkeeping (record order, active id, chosen
 * server tag, refresh schedule, allowance) lives in plain keys under the
 * `subs.v2.` prefix. The single-subscription cache written by older versions
 * (encrypted `snapshot` or plaintext `url`/`last_result`/`updated_at`) is
 * migrated into one record on the first read. If one record cannot be
 * decrypted, only that record is skipped and the state is flagged with
 * [SubscriptionState.storageError]; URL and payload are never logged.
 */
class SubscriptionRepository internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val cipher: SecretCipher,
) {

    constructor(context: Context) : this(
        context.applicationContext.subscriptionDataStore,
        KeystoreSecretCipher(),
    )

    private val migrationLock = Mutex()

    @Volatile
    private var migrationDone = false

    @Volatile
    private var migrationError = false

    /**
     * Every saved subscription, in display order, with the active one marked.
     * This is the primary stream; [state] is its active-subscription
     * projection.
     */
    val subscriptions: Flow<SubscriptionsState> = flow {
        val migrationFailed = migrateOnce()
        emitAll(
            dataStore.data
                .catch { error ->
                    if (error is IOException) {
                        Log.w(TAG, "subscription cache unreadable, using empty state")
                        emit(emptyPreferences())
                    } else {
                        throw error
                    }
                }
                .map { preferences -> preferences.toSubscriptionsState(migrationFailed) },
        )
        // Keystore decryption and JSON parsing must not run on the main thread.
    }.flowOn(Dispatchers.Default)

    /** Active-subscription projection kept for the old single-state readers. */
    val state: Flow<SubscriptionState> = subscriptions
        .map { it.combined }
        .flowOn(Dispatchers.Default)

    /**
     * Fetches [url] and parses the response without touching the saved state.
     * [identityJson] comes from [SubscriptionIdentity].
     */
    suspend fun load(url: String, identityJson: String): SubscriptionLoadResult {
        val response = try {
            withContext(Dispatchers.IO) {
                if (SubscriptionUrl.isRemote(url)) {
                    NativeCore.loadSubscription(url, identityJson)
                } else {
                    // Share links imported from a QR code are stored as the
                    // source text: they are parsed offline, never fetched.
                    NativeCore.parseSubscription(
                        Base64.encode(url.toByteArray(Charsets.UTF_8)),
                        "",
                        identityJson,
                    )
                }
            }
        } catch (error: Throwable) {
            val mapped = SubscriptionErrors.fromThrowable(error)
            if (mapped == null) throw error
            return SubscriptionLoadResult.Failure(mapped)
        }
        val subscription = try {
            SubscriptionParser.parse(response)
        } catch (error: SubscriptionParseException) {
            return SubscriptionLoadResult.Failure(
                SubscriptionError.ParseFailed(error.message.orEmpty()),
            )
        }
        return SubscriptionLoadResult.Success(subscription, response)
    }

    /**
     * Creates or updates one record and persists its URL, raw document and
     * timestamp as one AAD-bound encrypted blob.
     *
     * The target is [existingId] when given, else the record with the same
     * URL, else a new record with a fresh UUID. An updated record keeps its
     * selected server only while that tag still exists, recomputes the
     * allowance from `meta.userinfo`, and restarts the refresh schedule
     * (next due one jittered interval out, no failures). [makeActive] false
     * leaves the active record untouched (background refresh).
     */
    suspend fun save(
        url: String,
        subscription: LoadedSubscription,
        rawJson: String,
        existingId: String? = null,
        makeActive: Boolean = true,
    ): SubscriptionSaveResult = try {
        migrateOnce()
        val now = System.currentTimeMillis()
        var savedId: String? = null
        dataStore.edit { preferences ->
            val ids = parseIds(preferences[KEY_IDS]).toMutableList()
            var targetId = existingId?.takeIf { it in ids }
            if (targetId == null) {
                targetId = ids.firstOrNull { id -> preferences.readRecordUrl(id) == url }
            }
            val recordId = targetId ?: UUID.randomUUID().toString()
            val isNew = targetId == null
            if (isNew) ids.add(recordId)

            val previousSelected = if (isNew) {
                preferences[KEY_SELECTED_TAG]
            } else {
                preferences[recordSelectedKey(recordId)]
            }
            val selectedStillExists = previousSelected?.let { selected ->
                subscription.outbounds.any { it.tag == selected && it.tag.isNotEmpty() }
            } == true

            val snapshot = Snapshot(url = url, raw = rawJson, updatedAt = now)
            val encrypted = try {
                encryptRecordSnapshot(recordId, snapshot)
            } catch (error: SecretCipherException) {
                throw IOException("subscription cache could not be encrypted", error)
            }

            preferences[KEY_IDS] = encodeIds(ids)
            preferences[recordBlobKey(recordId)] = encrypted
            if (selectedStillExists && previousSelected != null) {
                preferences[recordSelectedKey(recordId)] = previousSelected
            } else {
                preferences.remove(recordSelectedKey(recordId))
            }
            preferences.storeTraffic(
                recordId,
                subscription.meta.userinfo?.toTraffic(updatedAtMillis = now),
            )
            preferences[recordNextRefreshKey(recordId)] =
                SubscriptionRefreshPolicy.nextAfterSuccess(
                    nowMillis = now,
                    updateIntervalHours = subscription.meta.updateIntervalHours,
                    jitterFraction = SubscriptionRefreshPolicy.randomJitterFraction(),
                )
            preferences[recordFailuresKey(recordId)] = 0
            if (makeActive) preferences[KEY_ACTIVE_ID] = recordId
            // The legacy selection (left over from an old store) is now owned
            // by the record, or was dropped as stale.
            preferences.remove(KEY_SELECTED_TAG)
            savedId = recordId
        }
        SubscriptionSaveResult(savedId, null)
    } catch (error: IOException) {
        SubscriptionSaveResult(null, SubscriptionError.StorageFailed(error.message.orEmpty()))
    }

    /**
     * Compatibility overload for callers written before multi-subscription:
     * saves into the active record and returns only the error.
     */
    @Deprecated(
        "Use save(..., existingId, makeActive) and read SubscriptionSaveResult.error",
        level = DeprecationLevel.WARNING,
    )
    suspend fun save(
        url: String,
        subscription: LoadedSubscription,
        rawJson: String,
    ): SubscriptionError? = save(url, subscription, rawJson, existingId = null, makeActive = true).error

    /** Stores the chosen server of one record; `null` clears the choice. */
    suspend fun selectServer(subscriptionId: String, tag: String?) {
        editRecord(subscriptionId) { preferences, _ ->
            if (tag.isNullOrEmpty()) {
                preferences.remove(recordSelectedKey(subscriptionId))
            } else {
                preferences[recordSelectedKey(subscriptionId)] = tag
            }
        }
    }

    /** Makes [subscriptionId] active and stores its chosen server in one edit. */
    suspend fun activateServer(subscriptionId: String, tag: String?) {
        editRecord(subscriptionId) { preferences, _ ->
            preferences[KEY_ACTIVE_ID] = subscriptionId
            if (tag.isNullOrEmpty()) {
                preferences.remove(recordSelectedKey(subscriptionId))
            } else {
                preferences[recordSelectedKey(subscriptionId)] = tag
            }
        }
    }

    /** Switches the active subscription. Unknown ids are ignored. */
    suspend fun selectSubscription(subscriptionId: String) {
        editRecord(subscriptionId) { preferences, _ ->
            preferences[KEY_ACTIVE_ID] = subscriptionId
        }
    }

    /**
     * Includes or excludes one subscription from the shared server list.
     *
     * Disabling the active record moves the focus to another enabled record
     * (or the first remaining one) so the active badge never points at a
     * subscription whose servers are hidden. Unknown ids are ignored.
     */
    suspend fun setEnabled(subscriptionId: String, enabled: Boolean) {
        editRecord(subscriptionId) { preferences, ids ->
            preferences[recordEnabledKey(subscriptionId)] = enabled
            if (!enabled && preferences[KEY_ACTIVE_ID] == subscriptionId) {
                val next = ids.firstOrNull {
                    it != subscriptionId && (preferences[recordEnabledKey(it)] ?: true)
                } ?: ids.firstOrNull { it != subscriptionId }
                if (next == null) {
                    preferences.remove(KEY_ACTIVE_ID)
                } else {
                    preferences[KEY_ACTIVE_ID] = next
                }
            }
        }
    }

    /** Includes or excludes every saved subscription at once. */
    suspend fun setAllEnabled(enabled: Boolean) {
        try {
            dataStore.edit { preferences ->
                val ids = parseIds(preferences[KEY_IDS])
                ids.forEach { id -> preferences[recordEnabledKey(id)] = enabled }
            }
        } catch (error: IOException) {
            Log.w(TAG, "cannot persist the subscription changes", error)
        }
    }

    /**
     * Deletes one record and all its keys. When it was active, the first
     * remaining record becomes active (or none). Returns whether it existed.
     */
    suspend fun removeSubscription(subscriptionId: String): Boolean {
        var removed = false
        try {
            dataStore.edit { preferences ->
                val ids = parseIds(preferences[KEY_IDS]).toMutableList()
                if (!ids.remove(subscriptionId)) return@edit
                removed = true
                preferences.removeRecordKeys(subscriptionId)
                preferences[KEY_IDS] = encodeIds(ids)
                if (ids.isEmpty()) {
                    preferences.remove(KEY_ACTIVE_ID)
                } else if (preferences[KEY_ACTIVE_ID] == subscriptionId) {
                    preferences[KEY_ACTIVE_ID] = ids.first()
                }
            }
        } catch (error: IOException) {
            Log.w(TAG, "cannot remove the subscription", error)
        }
        return removed
    }

    /** Persists the refresh schedule of one record (not secrets: plain keys). */
    suspend fun saveRefreshSchedule(
        subscriptionId: String,
        nextRefreshAtMillis: Long?,
        consecutiveFailures: Int,
    ) {
        editRecord(subscriptionId) { preferences, _ ->
            if (nextRefreshAtMillis == null) {
                preferences.remove(recordNextRefreshKey(subscriptionId))
            } else {
                preferences[recordNextRefreshKey(subscriptionId)] = nextRefreshAtMillis
            }
            preferences[recordFailuresKey(subscriptionId)] = consecutiveFailures
        }
    }

    /** Compatibility wrapper: selects a server of the active record. */
    suspend fun select(tag: String?) {
        val activeId = activeRecordId() ?: return
        selectServer(activeId, tag)
    }

    /** Compatibility wrapper: stores the schedule of the active record. */
    suspend fun saveRefreshSchedule(nextRefreshAtMillis: Long?, consecutiveFailures: Int) {
        val activeId = activeRecordId() ?: return
        saveRefreshSchedule(activeId, nextRefreshAtMillis, consecutiveFailures)
    }

    /** Id of the active record (falling back to the first), or `null` when none. */
    private suspend fun activeRecordId(): String? = try {
        val preferences = dataStore.data.first()
        val ids = parseIds(preferences[KEY_IDS])
        preferences[KEY_ACTIVE_ID]?.takeIf { it in ids } ?: ids.firstOrNull()
    } catch (error: IOException) {
        null
    }

    /** Runs [block] for an existing record; unknown ids are ignored. */
    private suspend fun editRecord(
        subscriptionId: String,
        block: (MutablePreferences, List<String>) -> Unit,
    ) {
        try {
            dataStore.edit { preferences ->
                val ids = parseIds(preferences[KEY_IDS])
                if (subscriptionId !in ids) return@edit
                block(preferences, ids)
            }
        } catch (error: IOException) {
            // The choice is not critical data: keep the old one on disk and log.
            Log.w(TAG, "cannot persist the subscription change", error)
        }
    }

    /**
     * Migrates the legacy single-subscription cache once per repository.
     * Returns true when the migration could not complete (the cache is then
     * reported, not crashed).
     */
    private suspend fun migrateOnce(): Boolean {
        if (migrationDone) return migrationError
        return migrationLock.withLock {
            if (migrationDone) return@withLock migrationError
            migrationError = try {
                migrateLegacy()
                false
            } catch (error: IOException) {
                // Keystore unavailable or the file is corrupt: keep whatever is
                // readable for a later retry, never write plaintext anew.
                Log.w(TAG, "subscription migration failed")
                true
            }
            migrationDone = true
            migrationError
        }
    }

    /**
     * Moves the old single snapshot (or plaintext cache) into the first record,
     * carrying the selection, allowance and schedule over, and removes the old
     * keys in the same atomic edit. Already migrated stores only get stray
     * plaintext keys cleaned up, so it is idempotent.
     */
    private suspend fun migrateLegacy() {
        dataStore.edit { preferences ->
            if (preferences[KEY_IDS] != null) {
                // The records win; never keep a plaintext copy next to them.
                preferences.removeLegacyKeys()
                return@edit
            }
            val storedSnapshot = preferences[KEY_SNAPSHOT]
            val plaintext = Snapshot(
                url = preferences[KEY_URL],
                raw = preferences[KEY_RESULT],
                updatedAt = preferences[KEY_UPDATED_AT],
            )
            val snapshot = when {
                storedSnapshot != null -> try {
                    decryptSnapshot(storedSnapshot)
                } catch (error: SecretCipherException) {
                    throw IOException("subscription cache could not be decrypted", error)
                } catch (error: IllegalArgumentException) {
                    throw IOException("subscription cache is malformed", error)
                }
                !plaintext.isEmpty -> plaintext
                // Nothing subscription-like to migrate; a lone selection stays
                // on disk for the next save to adopt.
                else -> return@edit
            }
            val id = UUID.randomUUID().toString()
            val encrypted = try {
                encryptRecordSnapshot(id, snapshot)
            } catch (error: SecretCipherException) {
                throw IOException("subscription cache could not be encrypted", error)
            }
            preferences[KEY_IDS] = encodeIds(listOf(id))
            preferences[KEY_ACTIVE_ID] = id
            preferences[recordBlobKey(id)] = encrypted
            preferences[KEY_SELECTED_TAG]?.let { selected ->
                preferences[recordSelectedKey(id)] = selected
            }
            preferences.storeTraffic(id, preferences.legacyTraffic())
            preferences[KEY_NEXT_REFRESH_AT]?.let { next ->
                preferences[recordNextRefreshKey(id)] = next
            }
            preferences[KEY_REFRESH_FAILURES]?.let { failures ->
                preferences[recordFailuresKey(id)] = failures
            }
            preferences.removeLegacyKeys()
        }
    }

    private fun Preferences.toSubscriptionsState(storeError: Boolean): SubscriptionsState {
        val rawIds = this[KEY_IDS] ?: return legacySubscriptionsState(storeError)
        val ids = parseIds(rawIds)
        var error = storeError
        val records = ids.mapNotNull { id ->
            val stored = this[recordBlobKey(id)]
            if (stored == null) {
                error = true
                return@mapNotNull null
            }
            val snapshot = try {
                decryptRecordSnapshot(id, stored)
            } catch (failure: SecretCipherException) {
                Log.w(TAG, "stored subscription cannot be decrypted, skipping it")
                error = true
                return@mapNotNull null
            } catch (failure: IllegalArgumentException) {
                // Base64 decoding rejected the stored blob.
                Log.w(TAG, "stored subscription is malformed, skipping it")
                error = true
                return@mapNotNull null
            }
            val loaded = parseCached(snapshot.raw)
            SubscriptionRecord(
                id = id,
                url = snapshot.url,
                loaded = loaded,
                updatedAt = snapshot.updatedAt,
                selectedTag = this[recordSelectedKey(id)],
                traffic = storedTraffic(id) ?: loaded?.meta?.userinfo?.toTraffic(),
                nextRefreshAtMillis = this[recordNextRefreshKey(id)],
                refreshFailures = this[recordFailuresKey(id)] ?: 0,
                // A record saved before the flag existed counts as enabled.
                enabled = this[recordEnabledKey(id)] ?: true,
            )
        }
        return SubscriptionsState(
            records = records,
            activeId = this[KEY_ACTIVE_ID],
            storageError = error,
        )
    }

    /**
     * Readable legacy cache left by a failed migration (or not migrated yet):
     * shown in memory as one record with the error flag, never re-written as
     * plaintext.
     */
    private fun Preferences.legacySubscriptionsState(storeError: Boolean): SubscriptionsState {
        val selectedTag = this[KEY_SELECTED_TAG]
        val stored = this[KEY_SNAPSHOT]
        val snapshot = if (stored != null) {
            try {
                decryptSnapshot(stored)
            } catch (failure: SecretCipherException) {
                Log.w(TAG, "stored subscription cannot be decrypted")
                return SubscriptionsState(storageError = true)
            } catch (failure: IllegalArgumentException) {
                Log.w(TAG, "stored subscription is malformed")
                return SubscriptionsState(storageError = true)
            }
        } else {
            Snapshot(
                url = this[KEY_URL],
                raw = this[KEY_RESULT],
                updatedAt = this[KEY_UPDATED_AT],
            )
        }
        if (snapshot.isEmpty) {
            return SubscriptionsState(storageError = storeError)
        }
        val loaded = parseCached(snapshot.raw)
        val record = SubscriptionRecord(
            id = LEGACY_ID,
            url = snapshot.url,
            loaded = loaded,
            updatedAt = snapshot.updatedAt,
            selectedTag = selectedTag,
            traffic = legacyTraffic() ?: loaded?.meta?.userinfo?.toTraffic(),
            nextRefreshAtMillis = this[KEY_NEXT_REFRESH_AT],
            refreshFailures = this[KEY_REFRESH_FAILURES] ?: 0,
        )
        return SubscriptionsState(
            records = listOf(record),
            activeId = LEGACY_ID,
            storageError = storeError,
        )
    }

    /** Allowance of one record; `null` when nothing is stored. */
    private fun Preferences.storedTraffic(id: String): SubscriptionTraffic? {
        val total = this[recordTrafficTotalKey(id)]
        val used = this[recordTrafficUsedKey(id)]
        val expire = this[recordTrafficExpireKey(id)]
        val updatedAt = this[recordTrafficUpdatedAtKey(id)]
        if (total == null && used == null && expire == null && updatedAt == null) return null
        return SubscriptionTraffic(
            totalBytes = total,
            usedBytes = used,
            expireEpochSeconds = expire,
            updatedAtMillis = updatedAt,
        )
    }

    /** Allowance of the legacy single subscription. */
    private fun Preferences.legacyTraffic(): SubscriptionTraffic? {
        val total = this[KEY_TRAFFIC_TOTAL]
        val used = this[KEY_TRAFFIC_USED]
        val expire = this[KEY_TRAFFIC_EXPIRE]
        val updatedAt = this[KEY_TRAFFIC_UPDATED_AT]
        if (total == null && used == null && expire == null && updatedAt == null) return null
        return SubscriptionTraffic(
            totalBytes = total,
            usedBytes = used,
            expireEpochSeconds = expire,
            updatedAtMillis = updatedAt,
        )
    }

    /** Writes the allowance of one record, removing stale fields. */
    private fun MutablePreferences.storeTraffic(id: String, traffic: SubscriptionTraffic?) {
        storeOrRemove(recordTrafficTotalKey(id), traffic?.totalBytes)
        storeOrRemove(recordTrafficUsedKey(id), traffic?.usedBytes)
        storeOrRemove(recordTrafficExpireKey(id), traffic?.expireEpochSeconds)
        storeOrRemove(recordTrafficUpdatedAtKey(id), traffic?.updatedAtMillis)
    }

    private fun MutablePreferences.storeOrRemove(
        key: Preferences.Key<Long>,
        value: Long?,
    ) {
        if (value == null) remove(key) else this[key] = value
    }

    /** URL of one record, or `null` when it is missing/unreadable. */
    private fun Preferences.readRecordUrl(id: String): String? {
        val stored = this[recordBlobKey(id)] ?: return null
        return try {
            decryptRecordSnapshot(id, stored).url
        } catch (failure: SecretCipherException) {
            null
        } catch (failure: IllegalArgumentException) {
            null
        }
    }

    /** Removes every key of one record (blob, selection, schedule, allowance). */
    private fun MutablePreferences.removeRecordKeys(id: String) {
        remove(recordBlobKey(id))
        remove(recordSelectedKey(id))
        remove(recordEnabledKey(id))
        remove(recordNextRefreshKey(id))
        remove(recordFailuresKey(id))
        remove(recordTrafficTotalKey(id))
        remove(recordTrafficUsedKey(id))
        remove(recordTrafficExpireKey(id))
        remove(recordTrafficUpdatedAtKey(id))
    }

    /** Removes the single-subscription keys of older versions. */
    private fun MutablePreferences.removeLegacyKeys() {
        remove(KEY_SNAPSHOT)
        remove(KEY_URL)
        remove(KEY_RESULT)
        remove(KEY_UPDATED_AT)
        remove(KEY_SELECTED_TAG)
        remove(KEY_TRAFFIC_TOTAL)
        remove(KEY_TRAFFIC_USED)
        remove(KEY_TRAFFIC_EXPIRE)
        remove(KEY_TRAFFIC_UPDATED_AT)
        remove(KEY_NEXT_REFRESH_AT)
        remove(KEY_REFRESH_FAILURES)
    }

    private fun parseCached(raw: String?): LoadedSubscription? {
        if (raw == null) return null
        return try {
            SubscriptionParser.parse(raw)
        } catch (error: SubscriptionParseException) {
            // The cached document carries server credentials: log the fact only.
            Log.w(TAG, "cached subscription is unreadable")
            null
        }
    }

    /** Newline-joined record ids; UUIDs never contain a newline. */
    private fun encodeIds(ids: List<String>): String = ids.joinToString("\n")

    private fun parseIds(raw: String?): List<String> =
        raw?.split('\n')?.filter { it.isNotBlank() }.orEmpty()

    /**
     * Serializes and encrypts one record snapshot; the plaintext never reaches
     * disk and the ciphertext is bound to [id] through the cipher purpose.
     */
    private fun encryptRecordSnapshot(id: String, snapshot: Snapshot): String {
        val json = JSONObject()
        json.put(FIELD_VERSION, SNAPSHOT_VERSION)
        snapshot.url?.let { json.put(FIELD_URL, it) }
        snapshot.raw?.let { json.put(FIELD_RAW, it) }
        snapshot.updatedAt?.let { json.put(FIELD_UPDATED_AT, it) }
        val ciphertext = cipher.encrypt(json.toString(), recordPurpose(id))
        return ENC_PREFIX + PURPOSE_SUBSCRIPTION + ":" + Base64.encode(ciphertext)
    }

    private fun decryptRecordSnapshot(id: String, stored: String): Snapshot {
        if (!stored.startsWith(ENC_PREFIX)) {
            throw SecretCipherException("subscription cache is not encrypted")
        }
        val body = stored.removePrefix(ENC_PREFIX)
        val separator = body.indexOf(':')
        if (separator < 0) {
            throw SecretCipherException("subscription cache marker is malformed")
        }
        if (body.substring(0, separator) != PURPOSE_SUBSCRIPTION) {
            throw SecretCipherException("subscription cache purpose mismatch")
        }
        val plain = cipher.decrypt(
            Base64.decode(body.substring(separator + 1)),
            recordPurpose(id),
        )
        return parseSnapshot(plain)
    }

    private fun decryptSnapshot(stored: String): Snapshot {
        if (!stored.startsWith(ENC_PREFIX)) {
            throw SecretCipherException("subscription cache is not encrypted")
        }
        val body = stored.removePrefix(ENC_PREFIX)
        val separator = body.indexOf(':')
        if (separator < 0) {
            throw SecretCipherException("subscription cache marker is malformed")
        }
        if (body.substring(0, separator) != PURPOSE_SUBSCRIPTION) {
            throw SecretCipherException("subscription cache purpose mismatch")
        }
        val plain = cipher.decrypt(
            Base64.decode(body.substring(separator + 1)),
            PURPOSE_SUBSCRIPTION,
        )
        return parseSnapshot(plain)
    }

    private fun parseSnapshot(plain: String): Snapshot {
        val json = try {
            JSONObject(plain)
        } catch (error: JSONException) {
            throw SecretCipherException("subscription cache is malformed", error)
        }
        if (json.optInt(FIELD_VERSION, -1) != SNAPSHOT_VERSION) {
            throw SecretCipherException("unsupported subscription cache version")
        }
        return try {
            Snapshot(
                url = json.optionalString(FIELD_URL),
                raw = json.optionalString(FIELD_RAW),
                updatedAt = if (json.has(FIELD_UPDATED_AT)) {
                    json.getLong(FIELD_UPDATED_AT)
                } else {
                    null
                },
            )
        } catch (error: JSONException) {
            throw SecretCipherException("subscription cache fields are malformed", error)
        }
    }

    private fun JSONObject.optionalString(name: String): String? =
        if (!has(name) || isNull(name)) null else getString(name)

    private data class Snapshot(
        val url: String?,
        val raw: String?,
        val updatedAt: Long?,
    ) {
        val isEmpty: Boolean
            get() = url == null && raw == null && updatedAt == null
    }

    private companion object {
        const val TAG = "SubscriptionRepository"

        /** Versioned marker shared with the settings store: `enc.v1:<purpose>:<base64>`. */
        const val ENC_PREFIX = "enc.v1:"
        const val PURPOSE_SUBSCRIPTION = "subscription"

        /** In-memory id of the unmigrated legacy record; never persisted. */
        const val LEGACY_ID = "legacy"

        const val SNAPSHOT_VERSION = 1
        const val FIELD_VERSION = "version"
        const val FIELD_URL = "url"
        const val FIELD_RAW = "raw"
        const val FIELD_UPDATED_AT = "updated_at"

        /** Cipher purpose of a record: the plain purpose bound to its id (AAD). */
        fun recordPurpose(id: String): String = "$PURPOSE_SUBSCRIPTION:$id"

        val KEY_IDS = stringPreferencesKey("subs.v2.ids")
        val KEY_ACTIVE_ID = stringPreferencesKey("subs.v2.active_id")

        fun recordBlobKey(id: String) = stringPreferencesKey("subs.v2.rec.$id.blob")
        fun recordSelectedKey(id: String) = stringPreferencesKey("subs.v2.rec.$id.selected_tag")
        fun recordEnabledKey(id: String) = booleanPreferencesKey("subs.v2.rec.$id.enabled")
        fun recordNextRefreshKey(id: String) = longPreferencesKey("subs.v2.rec.$id.next_refresh_at")
        fun recordFailuresKey(id: String) = intPreferencesKey("subs.v2.rec.$id.failures")
        fun recordTrafficTotalKey(id: String) = longPreferencesKey("subs.v2.rec.$id.traffic_total")
        fun recordTrafficUsedKey(id: String) = longPreferencesKey("subs.v2.rec.$id.traffic_used")
        fun recordTrafficExpireKey(id: String) = longPreferencesKey("subs.v2.rec.$id.traffic_expire")
        fun recordTrafficUpdatedAtKey(id: String) = longPreferencesKey("subs.v2.rec.$id.traffic_updated_at")

        val KEY_SNAPSHOT = stringPreferencesKey("snapshot")
        val KEY_URL = stringPreferencesKey("url")
        val KEY_RESULT = stringPreferencesKey("last_result")
        val KEY_UPDATED_AT = longPreferencesKey("updated_at")
        val KEY_SELECTED_TAG = stringPreferencesKey("selected_tag")
        val KEY_TRAFFIC_TOTAL = longPreferencesKey("traffic_total")
        val KEY_TRAFFIC_USED = longPreferencesKey("traffic_used")
        val KEY_TRAFFIC_EXPIRE = longPreferencesKey("traffic_expire")
        val KEY_TRAFFIC_UPDATED_AT = longPreferencesKey("traffic_updated_at")
        val KEY_NEXT_REFRESH_AT = longPreferencesKey("next_refresh_at")
        val KEY_REFRESH_FAILURES = intPreferencesKey("refresh_failures")
    }
}
