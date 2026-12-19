package su.svwin.data

import java.net.URI
import java.net.URISyntaxException

/**
 * Validation of a DNS-over-HTTPS endpoint (RFC 8484) stored in
 * [AppSettings.dohUrl].
 *
 * DoH is HTTPS by definition, so the same strictness as [SubscriptionUrl]
 * applies: scheme `https` and a non-empty authority. The path is not required
 * here (the resolver appends its own query path when the URL has none), but an
 * endpoint without one is unusual and is therefore not rewritten silently.
 */
object DohUrl {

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
        // URI.host is null for IDN hosts; the authority is what must exist.
        val authority = uri.rawAuthority
        if (authority.isNullOrEmpty()) return Validation.Invalid(Reason.NO_HOST)
        // `:443` or `user@` still yields a non-empty authority, but no host.
        val hostPort = authority.substringAfterLast('@')
        val host: String
        val portText: String?
        if (hostPort.startsWith("[")) {
            // Bracketed IPv6 literal: `[::1]` or `[::1]:8443`.
            val end = hostPort.indexOf(']')
            if (end <= 1) return Validation.Invalid(Reason.NO_HOST)
            host = hostPort.substring(1, end)
            val rest = hostPort.substring(end + 1)
            portText = when {
                rest.isEmpty() -> null
                rest.startsWith(":") -> rest.substring(1)
                else -> return Validation.Invalid(Reason.NO_HOST)
            }
        } else {
            host = hostPort.substringBefore(':')
            portText = if (':' in hostPort) hostPort.substringAfterLast(':') else null
        }
        if (host.isEmpty()) return Validation.Invalid(Reason.NO_HOST)
        // URI accepts any digit sequence as a port, including 0 and values past
        // 65535; an endpoint with such a port can never be reached.
        if (portText != null) {
            val port = portText.toIntOrNull()
            if (port == null || port !in 1..65535) return Validation.Invalid(Reason.NO_HOST)
        }
        return Validation.Valid(trimmed)
    }
}
