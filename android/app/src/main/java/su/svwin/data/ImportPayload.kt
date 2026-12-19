package su.svwin.data

import kotlin.io.encoding.Base64

/**
 * What a scanned QR, pasted text or deep link carries, normalized for import.
 *
 * Parsing is pure and total: arbitrary text yields one of the variants instead
 * of throwing. Only links of known schemes are extracted; everything else is
 * ignored, so a QR with a chat message around a share link still imports the
 * link while pure garbage reports [Invalid].
 */
sealed interface ImportPayload {

    /** One or more `https://` subscription URLs (deduplicated, order kept). */
    data class SubscriptionUrls(val urls: List<String>) : ImportPayload

    /** One or more share links (deduplicated, order kept). */
    data class ShareLinks(val links: List<String>) : ImportPayload {
        /** Newline-separated form stored as the subscription source. */
        val text: String get() = links.joinToString("\n")
    }

    /** Both kinds in one payload: the user has to pick one. */
    data class Mixed(
        val urls: List<String>,
        val links: List<String>,
    ) : ImportPayload

    data object Empty : ImportPayload

    data class Invalid(val reason: Reason) : ImportPayload

    enum class Reason {
        EMPTY,
        TOO_LARGE,
        TOO_MANY,
        MALFORMED_URL,
        UNSUPPORTED,
    }

    companion object {
        /** Longer input is not a subscription or share link but abuse. */
        const val MAX_INPUT_LENGTH = 64 * 1024

        /** Cap on links imported at once (a provider may list thousands). */
        const val MAX_LINKS = 200

        /** Share schemes the core knows or keeps as a warning. */
        val SHARE_SCHEMES = linkedSetOf("vless", "vmess", "trojan", "ss", "hysteria2")

        /** Classifies [text] from a QR code, clipboard or deep link. */
        fun parse(text: String): ImportPayload {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return Empty
            if (trimmed.length > MAX_INPUT_LENGTH) return Invalid(Reason.TOO_LARGE)
            val urls = LinkedHashSet<String>()
            val links = LinkedHashSet<String>()
            collect(trimmed, urls, links, depth = 0)
            if (urls.size + links.size > MAX_LINKS) return Invalid(Reason.TOO_MANY)
            return when {
                urls.isEmpty() && links.isEmpty() -> Invalid(Reason.UNSUPPORTED)
                links.isEmpty() -> SubscriptionUrls(urls.toList())
                urls.isEmpty() -> ShareLinks(links.toList())
                else -> Mixed(urls.toList(), links.toList())
            }
        }

        private fun collect(
            text: String,
            urls: MutableSet<String>,
            links: MutableSet<String>,
            depth: Int,
        ) {
            for (token in text.split(WHITESPACE)) {
                val value = token.trim()
                if (value.isEmpty()) continue
                val scheme = value.scheme()
                when {
                    scheme == "http" || scheme == "https" -> {
                        if (SubscriptionUrl.validate(value) is SubscriptionUrl.Validation.Valid) {
                            urls.add(value)
                        }
                    }

                    scheme in SHARE_SCHEMES -> {
                        if (isPlausibleShareLink(scheme, value)) links.add(value)
                    }

                    // A svwin:// deep link may wrap the real payload; one level
                    // of unwrapping is enough and prevents recursion abuse.
                    scheme == SvwinDeepLink.SCHEME && depth == 0 -> {
                        when (val result = SvwinDeepLink.parse(value)) {
                            is SvwinDeepLink.Result.Import -> collect(
                                result.url,
                                urls,
                                links,
                                depth = 1,
                            )

                            else -> Unit
                        }
                    }
                }
            }
        }

        /** Light structural check; the Rust core validates the full link. */
        internal fun isPlausibleShareLink(scheme: String, value: String): Boolean {
            val rest = value.substringAfter("://", "")
            if (rest.isBlank()) return false
            val body = rest.substringBefore('#').substringBefore('?')
            if (body.isBlank()) return false
            if (scheme == "vmess") {
                return vmessLooksLikeJson(body)
            }
            if (scheme == "ss") {
                return shadowsocksLooksPlausible(body)
            }
            val hostPort = body.substringAfterLast('@', missingDelimiterValue = body)
                .trimEnd('/')
            val port = hostPort.substringAfterLast(':', "")
            val portNumber = port.toIntOrNull() ?: return false
            if (portNumber !in 1..65535) return false
            // vless/trojan carry credentials before '@'; hysteria2 may be
            // password-less (`hysteria2://host:port`).
            return scheme == "hysteria2" || body.contains('@')
        }

        private fun vmessLooksLikeJson(body: String): Boolean {
            val decoded = decodeBase64Lenient(body) ?: return false
            val text = decoded.trim()
            return text.startsWith("{") && text.contains("\"add\"") && text.contains("\"id\"")
        }

        /** SIP002 (`method:password@host:port`) or legacy (base64 of both). */
        private fun shadowsocksLooksPlausible(body: String): Boolean {
            val userInfo = body.substringBeforeLast('@', missingDelimiterValue = "")
            if (userInfo.isNotEmpty() && body.contains('@')) {
                val port = body.substringAfterLast('@').trimEnd('/').substringAfterLast(':')
                return port.toIntOrNull() in 1..65535
            }
            val decoded = decodeBase64Lenient(body.substringBefore('#')) ?: return false
            val inner = decoded.substringBeforeLast('@', missingDelimiterValue = "")
            val port = decoded.substringAfterLast('@', "").trimEnd('/').substringAfterLast(':')
            return inner.contains(':') && port.toIntOrNull() in 1..65535
        }

        private fun decodeBase64Lenient(value: String): String? {
            val padded = value.trim().let {
                it + "=".repeat((4 - it.length % 4) % 4)
            }
            for (decoder in listOf(Base64.Default, Base64.UrlSafe)) {
                try {
                    return decoder.decode(padded).decodeToString()
                } catch (_: IllegalArgumentException) {
                    // Try the other alphabet.
                }
            }
            return null
        }

        private fun String.scheme(): String {
            val index = indexOf("://")
            if (index <= 0) return ""
            return substring(0, index).lowercase()
        }

        private val WHITESPACE = Regex("\\s+")
    }
}
