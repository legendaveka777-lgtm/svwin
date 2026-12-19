package su.svwin.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlin.io.encoding.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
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
 * Loads subscriptions through the Rust core and caches the last saved result.
 *
 * [load] is a pure preview: it never writes to disk. Persisting happens only
 * in [save], after the user confirms.
 *
 * `loadSubscription` is blocking network I/O, so it always runs on
 * [Dispatchers.IO] (`contracts/jni.md`, subscription-v1).
 *
 * The cache is one secret (): URL, raw document and timestamp are
 * serialized together and encrypted through [SecretCipher] (Android Keystore
 * in production) with the `subscription` purpose, then stored as a single
 * `enc.v1:subscription:<base64>` value. The Keystore key is shared with the
 * HWID settings; every blob is bound to its purpose as AAD, and randomized
 * encryption guarantees a fresh nonce, so a blob cannot be replayed as
 * another setting. Plaintext entries written by older versions are migrated
 * in place on the first read. If the snapshot cannot be decrypted or the
 * file is corrupt, the state is empty with [SubscriptionState.storageError]
 * instead of a crash; URL and payload are never logged.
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

    val state: Flow<SubscriptionState> = flow {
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
                .map { preferences -> preferences.toState(migrationFailed) },
        )
        // Keystore decryption and JSON parsing must not run on the main thread.
    }.flowOn(Dispatchers.Default)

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
     * Persists a confirmed subscription: URL, raw document and timestamp are
     * encrypted into one snapshot. Returns the error, or `null` on success.
     */
    suspend fun save(
        url: String,
        subscription: LoadedSubscription,
        rawJson: String,
    ): SubscriptionError? = try {
        val snapshot = Snapshot(
            url = url,
            raw = rawJson,
            updatedAt = System.currentTimeMillis(),
        )
        val encrypted = try {
            encryptSnapshot(snapshot)
        } catch (error: SecretCipherException) {
            throw IOException("subscription cache could not be encrypted", error)
        }
        dataStore.edit { preferences ->
            preferences[KEY_SNAPSHOT] = encrypted
            preferences.remove(KEY_URL)
            preferences.remove(KEY_RESULT)
            preferences.remove(KEY_UPDATED_AT)
            // The allowance belongs to the saved subscription: a provider
            // without `subscription-userinfo` must not keep the previous one.
            preferences.storeTraffic(
                subscription.meta.userinfo?.toTraffic(updatedAtMillis = snapshot.updatedAt),
            )
            // A fresh snapshot restarts the refresh schedule in the same
            // atomic edit: next due one jittered interval out, no failures.
            // The selected server and the HWID settings live elsewhere and
            // are not touched here.
            preferences[KEY_NEXT_REFRESH_AT] = SubscriptionRefreshPolicy.nextAfterSuccess(
                nowMillis = snapshot.updatedAt ?: System.currentTimeMillis(),
                updateIntervalHours = subscription.meta.updateIntervalHours,
                jitterFraction = SubscriptionRefreshPolicy.randomJitterFraction(),
            )
            preferences[KEY_REFRESH_FAILURES] = 0
            val selected = preferences[KEY_SELECTED_TAG]
            val selectedStillExists = subscription.outbounds.any {
                it.tag == selected && it.tag.isNotEmpty()
            }
            if (selected != null && !selectedStillExists) {
                preferences.remove(KEY_SELECTED_TAG)
            }
        }
        null
    } catch (error: IOException) {
        SubscriptionError.StorageFailed(error.message.orEmpty())
    }

    /**
     * Persists the background-refresh schedule (next due time and failure
     * streak). Timestamps and a counter are not secrets, so they stay as
     * plain keys next to the encrypted snapshot. `null` clears the due time.
     */
    suspend fun saveRefreshSchedule(nextRefreshAtMillis: Long?, consecutiveFailures: Int) {
        try {
            dataStore.edit { preferences ->
                if (nextRefreshAtMillis == null) {
                    preferences.remove(KEY_NEXT_REFRESH_AT)
                } else {
                    preferences[KEY_NEXT_REFRESH_AT] = nextRefreshAtMillis
                }
                preferences[KEY_REFRESH_FAILURES] = consecutiveFailures
            }
        } catch (error: IOException) {
            Log.w(TAG, "cannot persist the refresh schedule")
        }
    }

    /** Stores the chosen server tag; `null` clears the choice. */
    suspend fun select(tag: String?) {
        try {
            dataStore.edit { preferences ->
                if (tag.isNullOrEmpty()) {
                    preferences.remove(KEY_SELECTED_TAG)
                } else {
                    preferences[KEY_SELECTED_TAG] = tag
                }
            }
        } catch (error: IOException) {
            // The choice is not critical data: keep the old one on disk and log.
            Log.w(TAG, "cannot persist the selected server", error)
        }
    }

    /**
     * Migrates the plaintext cache once per repository. Returns true when the
     * migration could not complete (the cache is then reported, not crashed).
     */
    private suspend fun migrateOnce(): Boolean {
        if (migrationDone) return migrationError
        return migrationLock.withLock {
            if (migrationDone) return@withLock migrationError
            migrationError = try {
                migratePlaintext()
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

    /** Encrypts legacy plaintext entries and removes them in the same atomic edit. */
    private suspend fun migratePlaintext() {
        dataStore.edit { preferences ->
            if (preferences[KEY_SNAPSHOT] != null) {
                // The encrypted snapshot wins; never keep a plaintext copy next to it.
                preferences.remove(KEY_URL)
                preferences.remove(KEY_RESULT)
                preferences.remove(KEY_UPDATED_AT)
                return@edit
            }
            val legacy = Snapshot(
                url = preferences[KEY_URL],
                raw = preferences[KEY_RESULT],
                updatedAt = preferences[KEY_UPDATED_AT],
            )
            if (legacy.isEmpty) return@edit
            val encrypted = try {
                encryptSnapshot(legacy)
            } catch (error: SecretCipherException) {
                throw IOException("subscription cache could not be encrypted", error)
            }
            preferences[KEY_SNAPSHOT] = encrypted
            preferences.remove(KEY_URL)
            preferences.remove(KEY_RESULT)
            preferences.remove(KEY_UPDATED_AT)
        }
    }

    private fun Preferences.toState(storeError: Boolean): SubscriptionState {
        val selectedTag = this[KEY_SELECTED_TAG]
        val stored = this[KEY_SNAPSHOT]
        if (stored == null) return legacyState(storeError, selectedTag)
        val snapshot = try {
            decryptSnapshot(stored)
        } catch (error: SecretCipherException) {
            Log.w(TAG, "stored subscription cannot be decrypted, using empty state")
            return SubscriptionState(selectedTag = selectedTag, storageError = true)
        } catch (error: IllegalArgumentException) {
            // Base64 decoding rejected the stored blob.
            Log.w(TAG, "stored subscription is malformed, using empty state")
            return SubscriptionState(selectedTag = selectedTag, storageError = true)
        }
        val loaded = parseCached(snapshot.raw)
        return SubscriptionState(
            url = snapshot.url,
            loaded = loaded,
            updatedAt = snapshot.updatedAt,
            selectedTag = selectedTag,
            storageError = storeError,
            traffic = storedTraffic() ?: loaded?.meta?.userinfo?.toTraffic(),
            nextRefreshAtMillis = this[KEY_NEXT_REFRESH_AT],
            refreshFailures = this[KEY_REFRESH_FAILURES] ?: 0,
        )
    }

    /**
     * Readable plaintext left by a failed migration: shown in memory with the
     * error flag, never re-written as plaintext.
     */
    private fun Preferences.legacyState(
        storeError: Boolean,
        selectedTag: String?,
    ): SubscriptionState {
        val url = this[KEY_URL]
        val raw = this[KEY_RESULT]
        val updatedAt = this[KEY_UPDATED_AT]
        if (url == null && raw == null && updatedAt == null) {
            return SubscriptionState(selectedTag = selectedTag, storageError = storeError)
        }
        return SubscriptionState(
            url = url,
            loaded = parseCached(raw),
            updatedAt = updatedAt,
            selectedTag = selectedTag,
            storageError = storeError,
            traffic = storedTraffic(),
            nextRefreshAtMillis = this[KEY_NEXT_REFRESH_AT],
            refreshFailures = this[KEY_REFRESH_FAILURES] ?: 0,
        )
    }

    /** Allowance persisted next to the snapshot; `null` when nothing is stored. */
    private fun Preferences.storedTraffic(): SubscriptionTraffic? {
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

    /** Writes the allowance, removing stale fields of a previous provider. */
    private fun MutablePreferences.storeTraffic(traffic: SubscriptionTraffic?) {
        storeOrRemove(KEY_TRAFFIC_TOTAL, traffic?.totalBytes)
        storeOrRemove(KEY_TRAFFIC_USED, traffic?.usedBytes)
        storeOrRemove(KEY_TRAFFIC_EXPIRE, traffic?.expireEpochSeconds)
        storeOrRemove(KEY_TRAFFIC_UPDATED_AT, traffic?.updatedAtMillis)
    }

    private fun MutablePreferences.storeOrRemove(
        key: Preferences.Key<Long>,
        value: Long?,
    ) {
        if (value == null) remove(key) else this[key] = value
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

    /** Serializes and encrypts one snapshot; the plaintext never reaches disk. */
    private fun encryptSnapshot(snapshot: Snapshot): String {
        val json = JSONObject()
        json.put(FIELD_VERSION, SNAPSHOT_VERSION)
        snapshot.url?.let { json.put(FIELD_URL, it) }
        snapshot.raw?.let { json.put(FIELD_RAW, it) }
        snapshot.updatedAt?.let { json.put(FIELD_UPDATED_AT, it) }
        val ciphertext = cipher.encrypt(json.toString(), PURPOSE_SUBSCRIPTION)
        return ENC_PREFIX + PURPOSE_SUBSCRIPTION + ":" + Base64.encode(ciphertext)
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

        const val SNAPSHOT_VERSION = 1
        const val FIELD_VERSION = "version"
        const val FIELD_URL = "url"
        const val FIELD_RAW = "raw"
        const val FIELD_UPDATED_AT = "updated_at"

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
