package su.svwin.ui.servers

import android.content.Context
import android.util.Log
import su.svwin.R
import su.svwin.data.SubscriptionError
import su.svwin.data.SubscriptionUrl

/**
 * Localized user-facing text for a [SubscriptionError].
 *
 * The technical detail (HTTP status, TLS message, parser output) is written to
 * logcat instead of the screen: the UI speaks the user's language and the
 * details stay available for support (UX audit U7). Subscription URLs carry a
 * provider token, so they are masked before they reach the log.
 */
fun SubscriptionError.localizedMessage(context: Context): String {
    val baseRes: Int
    val detail: String
    when (this) {
        is SubscriptionError.InvalidInput -> {
            baseRes = R.string.subscription_error_invalid
            detail = this.detail
        }

        is SubscriptionError.LoadFailed -> {
            baseRes = R.string.subscription_error_load
            detail = this.detail
        }

        SubscriptionError.NativeUnavailable -> {
            baseRes = R.string.subscription_error_native
            detail = ""
        }

        is SubscriptionError.ParseFailed -> {
            baseRes = R.string.subscription_error_parse
            detail = this.detail
        }

        is SubscriptionError.StorageFailed -> {
            baseRes = R.string.subscription_error_storage
            detail = this.detail
        }
    }
    if (detail.isNotBlank()) {
        Log.w(LOG_TAG, "subscription error detail: ${scrubErrorDetail(detail)}")
    }
    return context.getString(baseRes)
}

/**
 * Masks every URL in a technical detail with [SubscriptionUrl.mask], keeping
 * the host and only a short token tail - the same policy as the UI.
 */
internal fun scrubErrorDetail(detail: String): String =
    URL_PATTERN.replace(detail) { match ->
        val raw = match.value
        val trailing = raw.takeLastWhile { it in TRAILING_PUNCTUATION }
        val url = raw.dropLast(trailing.length)
        SubscriptionUrl.mask(url) + trailing
    }

private val URL_PATTERN = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
private const val TRAILING_PUNCTUATION = ".,;:)!?»\"'"
private const val LOG_TAG = "SvWin"
