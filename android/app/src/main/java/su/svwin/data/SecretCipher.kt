package su.svwin.data

/**
 * Encrypts small secrets before they are persisted (
 *).
 *
 * [purpose] is bound into the ciphertext as AAD, so a blob encrypted for one
 * setting cannot be decrypted as another even if it is copied between keys.
 */
interface SecretCipher {

    fun encrypt(plain: String, purpose: String): ByteArray

    fun decrypt(cipher: ByteArray, purpose: String): String

    /**
     * Decrypts a blob from the first  revision, which had no AAD binding.
     * Only the storage migration may call this; it re-encrypts the value.
     */
    fun decryptLegacy(cipher: ByteArray): String
}

/**
 * Cipher failure that never carries the plaintext or the key material.
 * Callers decide how to degrade (safe default + error marker, no crash).
 */
class SecretCipherException(message: String, cause: Throwable? = null) : Exception(message, cause)
