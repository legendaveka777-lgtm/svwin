package su.svwin.ui.servers

import su.svwin.data.LoadedSubscription

/**
 * Display-safe view of the parser warnings of a subscription.
 *
 * Warnings quote the raw provider response (HTML markup, share-link bodies,
 * endpoints) and their length is not bounded by us, so they are never shown
 * as-is: whitespace is collapsed, markup is dropped and every line is cut.
 */
object SubscriptionWarnings {

    /** Longest warning line kept for display. */
    const val MAX_CHARS = 160

    /** How many warnings a screen shows before «…и ещё N». */
    const val MAX_SHOWN = 3

    /** Warnings prepared for the UI: the first ones and how many were dropped. */
    data class Summary(val shown: List<String>, val hidden: Int)

    private val MARKUP = Regex("<[^>]*>")
    private val WHITESPACE = Regex("\\s+")

    /** One warning as a short single line, never longer than [MAX_CHARS]. */
    fun sanitize(warning: String): String {
        val flat = WHITESPACE.replace(MARKUP.replace(warning, " "), " ").trim()
        return if (flat.length <= MAX_CHARS) flat else flat.take(MAX_CHARS - 1).trimEnd() + "…"
    }

    /** The first [maxShown] warnings plus how many were dropped. */
    fun summarize(warnings: List<String>, maxShown: Int = MAX_SHOWN): Summary {
        val sanitized = warnings.map(::sanitize).filter { it.isNotEmpty() }
        return Summary(
            shown = sanitized.take(maxShown),
            hidden = (sanitized.size - maxShown).coerceAtLeast(0),
        )
    }

    /** True when the "warnings" are really a web page served instead of a subscription. */
    fun looksLikeHtmlPage(warnings: List<String>): Boolean = warnings.any { warning ->
        val lower = warning.lowercase()
        "<!doctype html" in lower || "<html" in lower || "</html>" in lower
    }

    /**
     * A response that parsed into no usable server and is really an HTML page:
     * the dialog must say so instead of previewing an empty subscription with
     * raw markup as warnings (D1).
     */
    fun isHtmlPageInsteadOfSubscription(subscription: LoadedSubscription): Boolean =
        subscription.outbounds.none { it.tag.isNotEmpty() } &&
            looksLikeHtmlPage(subscription.warnings)
}
