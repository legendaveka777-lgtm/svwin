package su.svwin.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.encoding.Base64
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * SEC-HWID-20: the HWID values are persisted only as AAD-bound ciphertext,
 * legacy plaintext and pre-AAD ciphertext are migrated in place, and a broken
 * cipher or settings file never crashes or leaks plaintext.
 */
class SettingsRepositoryHwidTest {

    private val cipher = FakeCipher()

    @Test
    fun defaultHwidModeIsDeviceAutoUntilUserChangesIt() = runTest {
        val repository = SettingsRepository(FakeDataStore(), cipher)

        val settings = repository.settings.first()

        assertEquals(HwidMode.AUTO, settings.hwidMode)
    }

    @Test
    fun unknownStoredHwidModeFallsBackToDeviceAuto() = runTest {
        val store = FakeDataStore(preferencesOf(KEY_HWID_MODE to "REMOVED_MODE"))

        val settings = SettingsRepository(store, cipher).settings.first()

        assertEquals(HwidMode.AUTO, settings.hwidMode)
    }

    @Test
    fun plaintextHwidIsMigratedToEncryptedOnRead() = runTest {
        val store = FakeDataStore(preferencesOf(KEY_HWID_VALUE to "legacy-hwid"))
        val repository = SettingsRepository(store, cipher)

        val settings = repository.settings.first()

        assertEquals("legacy-hwid", settings.hwidValue)
        assertFalse(settings.hwidStorageError)
        val stored = checkNotNull(store.current()[KEY_HWID_VALUE])
        assertNotEquals("legacy-hwid", stored)
        assertEquals("legacy-hwid", cipher.decryptStored(stored))
    }

    @Test
    fun preAadCiphertextIsMigratedToAadBoundFormat() = runTest {
        // First T40 revision: enc.v1:<base64> with no purpose in the marker.
        val legacy = PREFIX + Base64.encode("fake:legacy-hwid".toByteArray())
        val store = FakeDataStore(preferencesOf(KEY_HWID_VALUE to legacy))
        val repository = SettingsRepository(store, cipher)

        val settings = repository.settings.first()

        assertEquals("legacy-hwid", settings.hwidValue)
        assertFalse(settings.hwidStorageError)
        val stored = checkNotNull(store.current()[KEY_HWID_VALUE])
        assertEquals("hwid", stored.removePrefix(PREFIX).substringBefore(':'))
        assertEquals("legacy-hwid", cipher.decryptStored(stored, purpose = "hwid"))
    }

    @Test
    fun encryptedHwidIsReadBack() = runTest {
        val store = FakeDataStore(
            preferencesOf(KEY_HWID_VALUE to cipher.encryptStored("device-42")),
        )
        val repository = SettingsRepository(store, cipher)

        val settings = repository.settings.first()

        assertEquals("device-42", settings.hwidValue)
        assertFalse(settings.hwidStorageError)
    }

    @Test
    fun undecryptableHwidFallsBackToDefaultAndMarksError() = runTest {
        val corrupt = PREFIX + "hwid:" + Base64.encode("not-a-ciphertext".toByteArray())
        val store = FakeDataStore(preferencesOf(KEY_HWID_VALUE to corrupt))
        val repository = SettingsRepository(store, cipher)

        val settings = repository.settings.first()

        assertEquals(AppSettings.DEFAULT_HWID, settings.hwidValue)
        assertTrue(settings.hwidStorageError)
        // The unreadable value is replaced by the encrypted default, never left corrupt.
        val stored = checkNotNull(store.current()[KEY_HWID_VALUE])
        assertEquals(AppSettings.DEFAULT_HWID, cipher.decryptStored(stored))
    }

    @Test
    fun setHwidValuePersistsCiphertextOnly() = runTest {
        val store = FakeDataStore()
        val repository = SettingsRepository(store, cipher)

        repository.setHwidValue("new-hwid")

        val stored = checkNotNull(store.current()[KEY_HWID_VALUE])
        assertNotEquals("new-hwid", stored)
        assertEquals("new-hwid", cipher.decryptStored(stored))
        assertFalse(store.current()[KEY_HWID_STORAGE_ERROR] ?: false)
    }

    @Test
    fun migrationKeepsDataStoreKeysAndOtherSettings() = runTest {
        val store = FakeDataStore(
            preferencesOf(
                KEY_HWID_VALUE to "legacy-hwid",
                KEY_HWID_PRESET_VALUE to "legacy-preset",
                KEY_HWID_MODE to "PRESET",
                KEY_THEME_MODE to "DARK",
                KEY_DYNAMIC_COLOR to true,
            ),
        )
        val repository = SettingsRepository(store, cipher)

        repository.settings.first()

        val preferences = store.current()
        assertEquals(
            setOf("hwid_value", "hwid_preset_value", "hwid_mode", "theme_mode", "dynamic_color"),
            preferences.asMap().keys.map { it.name }.toSet(),
        )
        assertEquals("PRESET", preferences[KEY_HWID_MODE])
        assertEquals("DARK", preferences[KEY_THEME_MODE])
        assertEquals(true, preferences[KEY_DYNAMIC_COLOR])
        assertEquals("legacy-hwid", cipher.decryptStored(checkNotNull(preferences[KEY_HWID_VALUE])))
        assertEquals(
            "legacy-preset",
            cipher.decryptStored(
                checkNotNull(preferences[KEY_HWID_PRESET_VALUE]),
                purpose = "preset",
            ),
        )
    }

    @Test
    fun presetHwidIsMigratedAndStoredEncrypted() = runTest {
        val store = FakeDataStore(preferencesOf(KEY_HWID_PRESET_VALUE to "legacy-preset"))
        val repository = SettingsRepository(store, cipher)

        val settings = repository.settings.first()

        assertEquals("legacy-preset", settings.presetHwidValue)
        assertFalse(settings.presetStorageError)
        val stored = checkNotNull(store.current()[KEY_HWID_PRESET_VALUE])
        assertNotEquals("legacy-preset", stored)
        assertEquals("legacy-preset", cipher.decryptStored(stored, purpose = "preset"))
    }

    @Test
    fun setPresetHwidValuePersistsCiphertextOnly() = runTest {
        val store = FakeDataStore()
        val repository = SettingsRepository(store, cipher)

        repository.setPresetHwidValue("preset-hwid")

        val stored = checkNotNull(store.current()[KEY_HWID_PRESET_VALUE])
        assertNotEquals("preset-hwid", stored)
        assertEquals("preset-hwid", cipher.decryptStored(stored, purpose = "preset"))
        assertFalse(store.current()[KEY_HWID_PRESET_STORAGE_ERROR] ?: false)
    }

    @Test
    fun swappedHwidAndPresetCiphertextsAreRejected() = runTest {
        val custom = cipher.encryptStored("custom-hwid", purpose = "hwid")
        val preset = cipher.encryptStored("preset-hwid", purpose = "preset")
        val store = FakeDataStore(
            preferencesOf(KEY_HWID_VALUE to preset, KEY_HWID_PRESET_VALUE to custom),
        )

        val settings = SettingsRepository(store, cipher).settings.first()

        assertEquals(AppSettings.DEFAULT_HWID, settings.hwidValue)
        assertTrue(settings.hwidStorageError)
        assertEquals(AppSettings.DEFAULT_PRESET_HWID, settings.presetHwidValue)
        assertTrue(settings.presetStorageError)
    }

    @Test
    fun undecryptableValuesFallBackSafelyInEveryMode() = runTest {
        val corrupt = PREFIX + "hwid:" + Base64.encode("not-a-ciphertext".toByteArray())
        for (mode in HwidMode.entries) {
            val store = FakeDataStore(
                preferencesOf(
                    KEY_HWID_MODE to mode.name,
                    KEY_HWID_VALUE to corrupt,
                    KEY_HWID_PRESET_VALUE to corrupt,
                ),
            )
            val settings = SettingsRepository(store, cipher).settings.first()

            assertEquals(mode, settings.hwidMode)
            assertEquals("custom fallback in $mode", AppSettings.DEFAULT_HWID, settings.hwidValue)
            assertTrue("custom error in $mode", settings.hwidStorageError)
            assertEquals("preset fallback in $mode", "", settings.presetHwidValue)
            assertTrue("preset error in $mode", settings.presetStorageError)
        }
    }

    @Test
    fun corruptSettingsFileFallsBackToDefaults() = runTest {
        val repository = SettingsRepository(CorruptDataStore(), cipher)

        val settings = repository.settings.first()

        assertEquals(AppSettings.DEFAULT_HWID, settings.hwidValue)
        assertEquals(AppSettings.DEFAULT_PRESET_HWID, settings.presetHwidValue)
        assertTrue(settings.hwidStorageError)
        assertTrue(settings.presetStorageError)
    }

    @Test
    fun failedEncryptionDoesNotPersistPlaintext() = runTest {
        val store = FakeDataStore()
        val repository = SettingsRepository(store, FailingCipher())

        try {
            repository.setHwidValue("secret-hwid")
            fail("expected IOException")
        } catch (expected: IOException) {
            // The editor shows the save error; nothing secret is written.
        }

        assertNull(store.current()[KEY_HWID_VALUE])
        assertEquals(true, store.current()[KEY_HWID_STORAGE_ERROR])
    }

    @Test
    fun settingsFlowIsLazyUntilCollected() = runTest {
        val store = FakeDataStore(preferencesOf(KEY_THEME_MODE to "DARK"))
        val repository = SettingsRepository(store, cipher)

        assertEquals("nothing is read at construction", 0, store.reads)

        val settings = repository.settings.first()

        assertEquals(1, store.reads)
        assertEquals(ThemeMode.DARK, settings.themeMode)
    }

    @Test
    fun cipherWorkRunsOffTheCollectingThread() = runTest {
        val cipherThreads = ConcurrentHashMap.newKeySet<String>()
        val recording = RecordingCipher(cipherThreads)
        val store = FakeDataStore(
            preferencesOf(KEY_HWID_VALUE to recording.encryptStored("device-42")),
        )
        cipherThreads.clear()
        val repository = SettingsRepository(store, recording)
        val collectingThread = Thread.currentThread().name

        assertEquals("device-42", repository.settings.first().hwidValue)

        assertTrue("cipher was never called", cipherThreads.isNotEmpty())
        assertFalse(
            "Keystore work ran on the collecting thread $collectingThread",
            collectingThread in cipherThreads,
        )
    }

    private fun SecretCipher.encryptStored(plain: String, purpose: String = "hwid"): String =
        PREFIX + purpose + ":" + Base64.encode(encrypt(plain, purpose))

    private fun SecretCipher.decryptStored(stored: String, purpose: String = "hwid"): String {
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
            // Pre-AAD format: fake:<plain>.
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

    /** Records which threads touch the cipher, so Keystore work can be located. */
    private class RecordingCipher(
        private val threads: MutableSet<String>,
        private val delegate: SecretCipher = FakeCipher(),
    ) : SecretCipher {
        override fun encrypt(plain: String, purpose: String): ByteArray {
            threads += Thread.currentThread().name
            return delegate.encrypt(plain, purpose)
        }

        override fun decrypt(cipher: ByteArray, purpose: String): String {
            threads += Thread.currentThread().name
            return delegate.decrypt(cipher, purpose)
        }

        override fun decryptLegacy(cipher: ByteArray): String {
            threads += Thread.currentThread().name
            return delegate.decryptLegacy(cipher)
        }
    }

    /** In-memory DataStore so the repository logic is tested without files or Android. */
    private class FakeDataStore(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
        private val state = MutableStateFlow(initial)

        /** Collections of [data] so far; proves the settings flow is lazy. */
        var reads = 0
            private set

        override val data: Flow<Preferences> = flow {
            reads++
            emitAll(state)
        }

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }

        fun current(): Preferences = state.value
    }

    /** Simulates a corrupt settings file: every read and write fails like DataStore would. */
    private class CorruptDataStore : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow {
            throw CorruptionException("corrupt settings file", IOException("bad file"))
        }

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences = throw CorruptionException("corrupt settings file", IOException("bad file"))
    }

    private companion object {
        const val PREFIX = "enc.v1:"

        val KEY_HWID_VALUE = stringPreferencesKey("hwid_value")
        val KEY_HWID_MODE = stringPreferencesKey("hwid_mode")
        val KEY_HWID_STORAGE_ERROR = booleanPreferencesKey("hwid_storage_error")
        val KEY_HWID_PRESET_VALUE = stringPreferencesKey("hwid_preset_value")
        val KEY_HWID_PRESET_STORAGE_ERROR = booleanPreferencesKey("hwid_preset_storage_error")
        val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        val KEY_DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
    }
}
