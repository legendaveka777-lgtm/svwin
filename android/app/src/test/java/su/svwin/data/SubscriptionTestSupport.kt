package su.svwin.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.IOException
import kotlin.io.encoding.Base64
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** Stored ciphertext marker shared with the settings store. */
internal const val ENC_MARKER = "enc.v1:"

/** Cipher purpose the repository binds to a record id (AAD in production). */
internal fun recordPurpose(id: String): String = "subscription:$id"

/**
 * Reversible stand-in for the Keystore cipher. The purpose is kept verbatim in
 * the "ciphertext" (NUL-separated, so a composite `subscription:<id>` survives),
 * so a blob decrypted with another purpose fails exactly like real AAD.
 */
internal class FakeSubscriptionCipher : SecretCipher {
    override fun encrypt(plain: String, purpose: String): ByteArray =
        "fake\u0000$purpose\u0000$plain".toByteArray(Charsets.UTF_8)

    override fun decrypt(cipher: ByteArray, purpose: String): String {
        val text = cipher.toString(Charsets.UTF_8)
        if (!text.startsWith("fake\u0000")) throw SecretCipherException("not a fake ciphertext")
        val body = text.removePrefix("fake\u0000")
        val storedPurpose = body.substringBefore('\u0000')
        if (storedPurpose != purpose) {
            throw SecretCipherException("purpose mismatch")
        }
        return body.substringAfter('\u0000')
    }

    override fun decryptLegacy(cipher: ByteArray): String {
        val text = cipher.toString(Charsets.UTF_8)
        if (!text.startsWith("fake\u0000")) throw SecretCipherException("not a fake ciphertext")
        return text.substringAfter('\u0000').substringAfter('\u0000')
    }
}

internal class FailingSubscriptionCipher : SecretCipher {
    override fun encrypt(plain: String, purpose: String): ByteArray =
        throw SecretCipherException("keystore unavailable")

    override fun decrypt(cipher: ByteArray, purpose: String): String =
        throw SecretCipherException("keystore unavailable")

    override fun decryptLegacy(cipher: ByteArray): String =
        throw SecretCipherException("keystore unavailable")
}

/** Wraps [plain] in the stored marker, encrypting it for [cipherPurpose]. */
internal fun FakeSubscriptionCipher.encryptStored(
    plain: String,
    cipherPurpose: String,
    markerPurpose: String = "subscription",
): String = ENC_MARKER + markerPurpose + ":" + Base64.encode(encrypt(plain, cipherPurpose))

/** Unwraps a stored marker and decrypts it with [cipherPurpose]. */
internal fun FakeSubscriptionCipher.decryptStored(stored: String, cipherPurpose: String): String {
    assertTrue("missing ciphertext marker: $stored", stored.startsWith(ENC_MARKER))
    val body = stored.removePrefix(ENC_MARKER)
    assertEquals("subscription", body.substringBefore(':'))
    return decrypt(Base64.decode(body.substringAfter(':')), cipherPurpose)
}

/** The legacy encrypted snapshot payload (`{"version":1,...}`). */
internal fun snapshotJson(url: String, raw: String, updatedAt: Long = 123L): String =
    JSONObject().apply {
        put("version", 1)
        put("url", url)
        put("raw", raw)
        put("updated_at", updatedAt)
    }.toString()

/** In-memory DataStore so the repository logic is tested without files or Android. */
internal class InMemoryPreferencesDataStore(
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

    fun current(): Preferences = state.value
}

/** Simulates a corrupt subscription file: every read and write fails like DataStore would. */
internal class CorruptPreferencesDataStore : DataStore<Preferences> {
    override val data: Flow<Preferences> = flow {
        throw CorruptionException("corrupt subscription cache", IOException("bad file"))
    }

    override suspend fun updateData(
        transform: suspend (t: Preferences) -> Preferences,
    ): Preferences = throw CorruptionException("corrupt subscription cache", IOException("bad file"))
}

/** Saves one document through the primary (5-argument) API and returns its result. */
internal suspend fun SubscriptionRepository.saveDocument(
    url: String,
    document: String,
    existingId: String? = null,
    makeActive: Boolean = true,
): SubscriptionSaveResult = save(
    url = url,
    subscription = SubscriptionParser.parse(document),
    rawJson = document,
    existingId = existingId,
    makeActive = makeActive,
)

/** Key names of the on-disk layout, mirrored here for the storage tests. */
internal object StoredKeys {
    val ids = stringPreferencesKey("subs.v2.ids")
    val activeId = stringPreferencesKey("subs.v2.active_id")

    fun blob(id: String) = stringPreferencesKey("subs.v2.rec.$id.blob")
    fun selected(id: String) = stringPreferencesKey("subs.v2.rec.$id.selected_tag")
    fun nextRefresh(id: String) = longPreferencesKey("subs.v2.rec.$id.next_refresh_at")
    fun failures(id: String) = intPreferencesKey("subs.v2.rec.$id.failures")
    fun trafficTotal(id: String) = longPreferencesKey("subs.v2.rec.$id.traffic_total")
    fun trafficUsed(id: String) = longPreferencesKey("subs.v2.rec.$id.traffic_used")
    fun trafficExpire(id: String) = longPreferencesKey("subs.v2.rec.$id.traffic_expire")
    fun trafficUpdatedAt(id: String) = longPreferencesKey("subs.v2.rec.$id.traffic_updated_at")
    fun enabled(id: String) = booleanPreferencesKey("subs.v2.rec.$id.enabled")

    val legacySnapshot = stringPreferencesKey("snapshot")
    val legacyUrl = stringPreferencesKey("url")
    val legacyResult = stringPreferencesKey("last_result")
    val legacyUpdatedAt = longPreferencesKey("updated_at")
    val legacySelectedTag = stringPreferencesKey("selected_tag")
    val legacyTrafficTotal = longPreferencesKey("traffic_total")
    val legacyTrafficUsed = longPreferencesKey("traffic_used")
    val legacyTrafficExpire = longPreferencesKey("traffic_expire")
    val legacyTrafficUpdatedAt = longPreferencesKey("traffic_updated_at")
    val legacyNextRefresh = longPreferencesKey("next_refresh_at")
    val legacyFailures = intPreferencesKey("refresh_failures")
    val theme = stringPreferencesKey("theme_mode")
}
