package su.svwin.data

import java.io.IOException

/**
 * Typed subscription failures.
 *
 * The JNI contract only distinguishes `IllegalArgumentException` (caller
 * data) from `IllegalStateException` (environment), so the categories mirror
 * that split plus the Kotlin-side parse/storage/link failures.
 */
sealed interface SubscriptionError {
    /** URL, identity, base64, headers or payload were rejected by the core. */
    data class InvalidInput(val detail: String) : SubscriptionError

    /** HTTP status, network/TLS/timeout, body limit or runtime failure. */
    data class LoadFailed(val detail: String) : SubscriptionError

    /** The native library or the subscription symbol is not available. */
    data object NativeUnavailable : SubscriptionError

    /** The core returned JSON this build does not understand. */
    data class ParseFailed(val detail: String) : SubscriptionError

    /** The subscription cache could not be read or written. */
    data class StorageFailed(val detail: String) : SubscriptionError
}

/** Maps exceptions crossing the JNI/storage boundary to [SubscriptionError]. */
object SubscriptionErrors {

    /**
     * Returns the typed error for [error], or `null` when it is not a known
     * subscription failure (the caller rethrows it).
     */
    fun fromThrowable(error: Throwable): SubscriptionError? = when (error) {
        is SubscriptionParseException -> SubscriptionError.ParseFailed(error.message.orEmpty())
        is IllegalArgumentException -> SubscriptionError.InvalidInput(error.message.orEmpty())
        is IllegalStateException -> SubscriptionError.LoadFailed(error.message.orEmpty())
        is LinkageError -> SubscriptionError.NativeUnavailable
        is IOException -> SubscriptionError.StorageFailed(error.message.orEmpty())
        else -> null
    }
}
