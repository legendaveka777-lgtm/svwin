package su.svwin.data

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

/**
 * Parser of the app's own deep links: `svwin://import?url=<url-or-share-link>`.
 *
 * Parsing only extracts and validates the payload. Nothing is fetched or
 * executed here: the UI always shows the result and asks for confirmation
 * before a subscription is loaded, so a malicious link cannot make the app
 * connect somewhere on its own.
 */
object SvwinDeepLink {

    const val SCHEME = "svwin"
    const val HOST_IMPORT = "import"

    sealed interface Result {
        /** A validated inner URL or share link. */
        data class Import(val url: String) : Result

        /** The URI is not a `svwin://` link (another app's link, plain URL). */
        data object NotSvwin : Result

        data class Invalid(val reason: Reason) : Result
    }

    enum class Reason {
        /** `svwin://import` without a `url` parameter. */
        MISSING_URL,

        /** The inner value is not an https subscription URL or share link. */
        UNSUPPORTED_URL,

        /** Not a parseable URI, or an unknown svwin host. */
        MALFORMED,
    }

    fun parse(raw: String): Result {
        val value = raw.trim()
        if (!value.startsWith("$SCHEME://", ignoreCase = true)) {
            return Result.NotSvwin
        }
        val uri = try {
            URI(value)
        } catch (_: URISyntaxException) {
            return Result.Invalid(Reason.MALFORMED)
        }
        if (!uri.scheme.equals(SCHEME, ignoreCase = true)) return Result.NotSvwin
        if (!uri.host.equals(HOST_IMPORT, ignoreCase = true)) {
            return Result.Invalid(Reason.MALFORMED)
        }
        val url = queryParameter(uri.rawQuery, "url")
            ?: return Result.Invalid(Reason.MISSING_URL)
        if (url.isBlank()) return Result.Invalid(Reason.MISSING_URL)
        return if (isSupported(url)) {
            Result.Import(url.trim())
        } else {
            Result.Invalid(Reason.UNSUPPORTED_URL)
        }
    }

    /**
     * Accepts only what the import flow understands: an https subscription
     * URL or a share link of a known scheme. `javascript:`, `file:`,
     * `content:` and arbitrary hosts are rejected here, before any UI.
     */
    private fun isSupported(url: String): Boolean {
        val trimmed = url.trim()
        if (SubscriptionUrl.validate(trimmed) is SubscriptionUrl.Validation.Valid) return true
        val scheme = trimmed.substringBefore("://", "").lowercase()
        if (scheme !in ImportPayload.SHARE_SCHEMES) return false
        return ImportPayload.isPlausibleShareLink(scheme, trimmed)
    }

    private fun queryParameter(rawQuery: String?, name: String): String? {
        if (rawQuery.isNullOrEmpty()) return null
        for (pair in rawQuery.split('&')) {
            val separator = pair.indexOf('=')
            val key = if (separator < 0) pair else pair.substring(0, separator)
            if (key != name) continue
            val rawValue = if (separator < 0) "" else pair.substring(separator + 1)
            return try {
                // '+' is a literal sub-delimiter of a URI query (RFC 3986);
                // URLDecoder only treats it as a space because it implements
                // application/x-www-form-urlencoded. Protect it before
                // decoding so a raw plus survives (base64 payloads, paths).
                URLDecoder.decode(rawValue.replace("+", "%2B"), Charsets.UTF_8.name())
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        return null
    }
}
