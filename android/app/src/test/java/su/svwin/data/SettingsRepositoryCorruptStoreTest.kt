package su.svwin.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A corrupt settings file must never crash the app.
 *
 * A real Preferences DataStore throws `CorruptionException` (an IOException)
 * on every read and every write of an unparsable file. The read side already
 * degrades to the documented defaults with an error flag; these tests pin the
 * same fallback for the write side and the direct IPv6-cache read, which used
 * to escape a `viewModelScope.launch` and kill the process on the next toggle.
 * The store is a real file-backed DataStore (not a fake), so the exception
 * shape is the production one.
 */
class SettingsRepositoryCorruptStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    /** Stand-in for the Keystore cipher; no leg means "cannot decrypt". */
    private val cipher = object : SecretCipher {
        override fun encrypt(plain: String, purpose: String): ByteArray =
            plain.toByteArray(Charsets.UTF_8)

        override fun decrypt(cipher: ByteArray, purpose: String): String =
            cipher.toString(Charsets.UTF_8)

        override fun decryptLegacy(cipher: ByteArray): String =
            cipher.toString(Charsets.UTF_8)
    }

    @Test
    fun corruptFileKeepsDefaultsInsteadOfCrashingReadsAndWrites() = runTest {
        val file = corruptStoreFile()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
            val repository = SettingsRepository(store, cipher)

            // Read: documented defaults plus the error flag, as before.
            val settings = repository.settings.first()
            assertEquals(AppSettings.DEFAULT_HWID, settings.hwidValue)
            assertTrue(settings.hwidStorageError)

            // Writes: was CorruptionException out of the (uncaught) caller.
            repository.setThemeMode(ThemeMode.DARK)
            repository.setMtu(1400)
            repository.setSelectedApps(setOf("com.example.chat"))
            repository.clearHwidStorageError()

            // Direct read bypassing the settings flow: was CorruptionException.
            assertNull(repository.ipv6Capability("endpoint"))

            // Nothing was applied over the corrupt file: the defaults stay.
            assertEquals(ThemeMode.SYSTEM, repository.settings.first().themeMode)
        } finally {
            scope.cancel()
        }
    }

    private fun corruptStoreFile(): File {
        val file = folder.newFile("settings.preferences_pb")
        // Truly unparsable protobuf (0xFF has an invalid wire type), not just
        // unusual text that happens to parse as an empty Preferences message.
        file.writeBytes(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
        return file
    }
}
