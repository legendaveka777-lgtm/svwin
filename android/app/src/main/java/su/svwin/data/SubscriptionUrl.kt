package su.svwin.data

import java.net.URI
import java.net.URISyntaxException

/**
 * Subscription URL validation for the add/edit dialog.
 *
 * The Rust fetch layer accepts plain HTTP only for loopback hosts (local mock
 * servers in tests); the UI is strict and requires HTTPS, because a
 * subscription URL carries the provider token.
 */
object SubscriptionUrl {

    enum class Reason {
        EMPTY,
        NOT_HTTPS,
        NO_HOST,
    }

    sealed interface Validation {
        data class Valid(val url: String) : Validation
        data class Invalid(val reason: Reason) : Validation
    }

    fun validate(raw: String): Validation {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return Validation.Invalid(Reason.EMPTY)
        val uri = try {
            URI(trimmed)
        } catch (_: URISyntaxException) {
            return Validation.Invalid(Reason.NO_HOST)
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            return Validation.Invalid(Reason.NOT_HTTPS)
        }
        // URI.host is null for IDN hosts (e.g. https://пример.рф); the Rust
        // url crate accepts them and converts to punycode, so only an empty
        // authority is rejected here.
        val hasAuthority = !uri.rawAuthority.isNullOrEmpty()
        if (!hasAuthority) return Validation.Invalid(Reason.NO_HOST)
        return Validation.Valid(trimmed)
    }

    /** Whether [url] is fetched over the network (http/https) or parsed offline. */
    fun isRemote(url: String): Boolean {
        val scheme = url.trim().substringBefore("://", "").lowercase()
        return scheme == "http" || scheme == "https"
    }

    /**
     * Masks the token part of [url] for display: `https://host/…last4`.
     * The full URL is a secret and is never shown by default. Share-link
     * sources (imported from QR) are masked to their scheme only.
     */
    fun mask(url: String): String {
        if (!isRemote(url)) return maskShareSource(url)
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return "…"
        }
        val host = uri.host ?: uri.rawAuthority?.substringAfterLast('@') ?: return "…"
        val secret = uri.rawPath.orEmpty() + uri.rawQuery.orEmpty()
        // Short secrets stay hidden entirely: a 4-char tail of a 5-char token
        // would reveal almost all of it.
        val tail = if (secret.length >= MASK_MIN_SECRET_LENGTH) secret.takeLast(4) else ""
        return "https://$host/…$tail"
    }

    /**
     * `vless://…` for one share link, `vless://… (+2)` for a list: the scheme
     * says what was imported without leaking credentials.
     */
    private fun maskShareSource(source: String): String {
        val lines = source.lines().filter { it.isNotBlank() }
        val scheme = lines.firstOrNull()
            ?.substringBefore("://", "")
            ?.lowercase()
            ?.takeIf { it.isNotEmpty() }
            ?: return "…"
        val extra = lines.size - 1
        return if (extra > 0) "$scheme://… (+$extra)" else "$scheme://…"
    }

    /** Below this length the token tail is not shown at all. */
    private const val MASK_MIN_SECRET_LENGTH = 8
}
