package su.svwin.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM [SecretCipher] backed by a non-exportable Android Keystore key.
 *
 * The key is generated on first use with randomized encryption required, so
 * the Keystore picks a fresh nonce for every encryption. The stored blob is
 * `nonce(12) || ciphertext || tag(16)`; callers persist it base64-encoded.
 * [purpose] is authenticated as AAD (`svwin-hwid-v1:<purpose>`). Key material
 * and plaintext are never logged.
 */
class KeystoreSecretCipher(
    private val keyAlias: String = KEY_ALIAS,
) : SecretCipher {

    override fun encrypt(plain: String, purpose: String): ByteArray {
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD(aad(purpose))
            val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            return cipher.iv + ciphertext
        } catch (error: GeneralSecurityException) {
            throw SecretCipherException("Keystore encryption failed", error)
        } catch (error: IOException) {
            throw SecretCipherException("Keystore unavailable", error)
        }
    }

    override fun decrypt(cipher: ByteArray, purpose: String): String =
        decryptBlob(cipher, purpose)

    override fun decryptLegacy(cipher: ByteArray): String =
        decryptBlob(cipher, purpose = null)

    private fun decryptBlob(cipher: ByteArray, purpose: String?): String {
        if (cipher.size <= IV_SIZE) {
            throw SecretCipherException("Ciphertext is too short")
        }
        try {
            val iv = cipher.copyOfRange(0, IV_SIZE)
            val ciphertext = cipher.copyOfRange(IV_SIZE, cipher.size)
            val decryptor = Cipher.getInstance(TRANSFORMATION)
            decryptor.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
            if (purpose != null) {
                decryptor.updateAAD(aad(purpose))
            }
            return String(decryptor.doFinal(ciphertext), Charsets.UTF_8)
        } catch (error: GeneralSecurityException) {
            throw SecretCipherException("Keystore decryption failed", error)
        } catch (error: IOException) {
            throw SecretCipherException("Keystore unavailable", error)
        } catch (error: IllegalArgumentException) {
            throw SecretCipherException("Ciphertext is malformed", error)
        }
    }

    private fun aad(purpose: String): ByteArray =
        (AAD_PREFIX + purpose).toByteArray(Charsets.UTF_8)

    /**
     * Returns the Keystore key, creating it once. The lock is process-wide: two
     * cipher instances (settings, connect) must not generate the key twice.
     */
    private fun getOrCreateKey(): SecretKey = synchronized(KEY_LOCK) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getEntry(keyAlias, null)
        if (existing is KeyStore.SecretKeyEntry) {
            return existing.secretKey
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "svwin_hwid_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val AAD_PREFIX = "svwin-hwid-v1:"
        const val KEY_SIZE_BITS = 256
        const val IV_SIZE = 12
        const val TAG_BITS = 128

        val KEY_LOCK = Any()
    }
}
