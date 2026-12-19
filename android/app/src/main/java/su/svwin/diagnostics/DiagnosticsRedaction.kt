package su.svwin.diagnostics

/**
 * Masks secrets before they reach the diagnostics buffer or the shared report
 * (/10).
 *
 * Mirrors `crates/svwin-jni/src/diagnostics.rs` so both sides follow one
 * policy: URLs keep only scheme and host, header values and credentials are
 * replaced entirely, identifiers (HWID, UUID) keep a short prefix/suffix for
 * correlation.
 */
object DiagnosticsRedaction {

    private val IDENTIFIER_KEYS = listOf("hwid", "uuid")

    /**
     * `api[ _-]?key` covers `api_key`, `api-key`, `api key` and `apikey`.
     */
    private val CREDENTIAL_KEYS = listOf(
        "password",
        "passwd",
        "secret",
        "token",
        "api[ _-]?key",
        "private[_-]?key",
        "psk",
        "authorization",
        "cookie",
        "session",
        "credential",
    )
    /**
     * Expands `i` to `[iİı]`: Java's `UNICODE_CASE` folds `İ`/`ı` to `i`,
     * Rust's simple case folding does not, so spelling the class makes both
     * engines match the same three characters. `[a-z]` ranges get the same
     * two extras.
     */
    private fun foldI(word: String): String = word.replace("i", "[iİı]")

    private val KEYS = foldI((IDENTIFIER_KEYS + CREDENTIAL_KEYS).joinToString("|"))

    /**
     * The characters every rule treats as whitespace.
     *
     * Rust's `\s` is Unicode `White_Space`; Java's `\s` is the ASCII six, so
     * the remaining `White_Space` characters are spelled out here (the Rust
     * side adds the same ones to its own `\s`). Both implementations then
     * match exactly `White_Space`.
     */
    private const val WS_CHARS = "\\s\u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000"

    /**
     * A key is a whole `_`/`-`-separated component of a longer name, so
     * `access_token`, `refresh-token` and `x-api-key` match while `tokenizer`
     * and `monkey` do not: the separator after the key is still required by
     * every rule below.
     *
     * Groups: 1 = full key, 2 = the secret-word component (decides the
     * identifier hint), then the rule-specific groups.
     */
    private val FULL = "((?:[a-z0-9İı]{1,32}[_-]){0,3}($KEYS)(?:[_-][a-z0-9İı]{1,32}){0,3})"

    // No `\b` anywhere: Java's word boundary and Rust's Unicode-aware one
    // disagree next to non-ASCII letters and marks, which made `éhttps://…`
    // a leak in one engine and not the other. Every rule keeps its structural
    // anchor (`://`, `key<sep>`, header colon), so dropping the boundary only
    // widens masking at token edges - it never unmasks.
    /** `Authorization: …`, `Cookie: …`, `X-HWID: …` - mask the rest of the line. */
    private val HEADER = Regex(
        """(?iu)(${foldI("proxy-authorization|authorization|set-cookie|cookie|x-hwid|x-api-key")})[$WS_CHARS]*:[$WS_CHARS]*[^\r\n]*""",
    )

    /** `authorization=Basic …`: mask the scheme and the credential after it. */
    private val AUTH_SCHEME = Regex(
        """(?iu)(${foldI("(?:proxy-)?authorization")})[$WS_CHARS]*([=:])[$WS_CHARS]*(${foldI("basic|digest|negotiate|bearer")})[$WS_CHARS]+[A-Za-z0-9İı._~+/=-]+""",
    )
    private val BEARER = Regex("""(?iu)Bearer[$WS_CHARS]+[A-Za-z0-9İı._~+/=-]+""")
    private val JSON_SECRET = Regex("(?iu)\"$FULL\"[$WS_CHARS]*:[$WS_CHARS]*\"([^\"]*)\"")
    // `\p{Nd}` covers every Unicode decimal digit in both engines.
    private val JSON_SCALAR = Regex(
        "(?iu)\"$FULL\"[$WS_CHARS]*:[$WS_CHARS]*(-?\\p{Nd}+(?:\\.\\p{Nd}+)?(?:[eE][+-]?\\p{Nd}+)?|true|false|null)",
    )
    private val KEY_VALUE = Regex(
        """(?iu)$FULL([$WS_CHARS]*(?:[=:]|%3[Dd])[$WS_CHARS]*)("[^"]*"|'[^']*'|[^$WS_CHARS,;&]+)""",
    )
    private val URL = Regex("""(?iu)[a-zİı][a-z0-9İı+.\-]{1,15}://[^$WS_CHARS"'<>)\]]+""")
    /**
     * Masks quoted DNS names (`"de.example.com"`, `"panel.example:8443"`).
     *
     * A hand-written scanner instead of a regex: Java's engine recurses once
     * per iteration of an unbounded group like `(?:label\.)+`, so a quoted
     * sequence of a few thousand labels overflows the stack with
     * `StackOverflowError` (measured at 64 KiB; an `Error`, so a logger cannot
     * survive it) while Rust's NFA stays flat. [isQuotedHostname] accepts
     * exactly the language of the old pattern
     * `"(?:[a-z0-9İı](?:[a-z0-9İı-]{0,61}[a-z0-9İı])?\.)+[a-zİı]{2,63}(?::[0-9]{1,5})?"`
     * (kept as the oracle in [DiagnosticsRedactionRedosTest]) and runs in
     * linear time with constant stack.
     */
    internal fun maskQuotedHostnames(text: String): String {
        if (text.indexOf('"') < 0) return text
        val result = StringBuilder(text.length)
        var copied = 0
        var index = 0
        while (index < text.length) {
            if (text[index] != '"') {
                index++
                continue
            }
            val close = text.indexOf('"', index + 1)
            if (close < 0) break
            if (isQuotedHostname(text, index + 1, close)) {
                result.append(text, copied, index).append("\"…\"")
                copied = close + 1
                index = close + 1
            } else {
                // No match can start between adjacent quotes: the next
                // candidate opening quote is the one that closed this one.
                index = close
            }
        }
        result.append(text, copied, text.length)
        return result.toString()
    }

    /** The body of a quoted DNS name: `(label\.)+ TLD (:port)?`. */
    private fun isQuotedHostname(text: String, start: Int, end: Int): Boolean {
        var segmentStart = start
        var labels = 0
        var index = start
        while (index < end) {
            val codePoint = text.codePointAt(index)
            if (codePoint == '.'.code) {
                if (!isLabel(text, segmentStart, index)) return false
                labels++
                segmentStart = index + 1
            }
            index += Character.charCount(codePoint)
        }
        // The TLD cannot contain a dot, so it is exactly the last segment and
        // every earlier segment must be a label.
        return labels > 0 && isTldPort(text, segmentStart, end)
    }

    /** `[a-z0-9İı](?:[a-z0-9İı-]{0,61}[a-z0-9İı])?`: 1-63 code points, L at both ends. */
    private fun isLabel(text: String, from: Int, to: Int): Boolean {
        if (from >= to) return false
        var count = 0
        var index = from
        var first = true
        var lastIsStart = false
        while (index < to) {
            val codePoint = text.codePointAt(index)
            if (!LABEL_CHAR.matches(codePoint)) return false
            val isStart = LABEL_START.matches(codePoint)
            if (first && !isStart) return false
            first = false
            lastIsStart = isStart
            count++
            if (count > 63) return false
            index += Character.charCount(codePoint)
        }
        return lastIsStart
    }

    /** `[a-zİı]{2,63}(?::[0-9]{1,5})?` */
    private fun isTldPort(text: String, from: Int, to: Int): Boolean {
        var index = from
        var letters = 0
        while (index < to && letters < 63) {
            val codePoint = text.codePointAt(index)
            if (!TLD_CHAR.matches(codePoint)) break
            letters++
            index += Character.charCount(codePoint)
        }
        if (letters < 2) return false
        if (index == to) return true
        if (text.codePointAt(index) != ':'.code) return false
        index++
        var digits = 0
        while (index < to && digits < 5) {
            val codePoint = text.codePointAt(index)
            if (codePoint !in '0'.code..'9'.code) return false
            digits++
            index += Character.charCount(codePoint)
        }
        return digits in 1..5 && index == to
    }

    /**
     * Single-character classes of the quoted-hostname grammar, one code point
     * at a time and cached. They are Java regex classes so the scanner sees
     * exactly what the old pattern saw under `(?iu)` (Unicode case folding
     * included); supplementary code points are rare and cached separately.
     */
    private class CodePointClass(pattern: String) {
        private val regex = Regex(pattern)
        private val bmp = ByteArray(0x10000)
        private val astral = HashMap<Int, Boolean>()

        fun matches(codePoint: Int): Boolean {
            if (codePoint >= 0x10000) {
                return astral.getOrPut(codePoint) {
                    regex.matches(String(Character.toChars(codePoint)))
                }
            }
            val cached = bmp[codePoint].toInt()
            if (cached != 0) return cached == 1
            val matched = regex.matches(String(Character.toChars(codePoint)))
            bmp[codePoint] = if (matched) 1 else 2
            return matched
        }
    }

    private val LABEL_START = CodePointClass("(?iu)[a-z0-9İı]")
    private val LABEL_CHAR = CodePointClass("(?iu)[a-z0-9İı-]")
    private val TLD_CHAR = CodePointClass("(?iu)[a-zİı]")

    // ASCII digits only: a dotted quad is an IPv4 address by definition, and
    // the Rust side uses the same `[0-9]`.
    private val IPV4 = Regex("""[0-9]{1,3}(?:\.[0-9]{1,3}){3}""")
    private val UUID =
        Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")

    /** Returns [text] with every recognised secret masked. */
    fun redact(text: String): String {
        var result = HEADER.replace(text) { match -> "${match.groupValues[1]}: …" }
        result = AUTH_SCHEME.replace(result) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}…"
        }
        result = BEARER.replace(result, "Bearer …")
        result = JSON_SECRET.replace(result) { match ->
            "\"${match.groupValues[1]}\":\"${maskValue(match.groupValues[2], match.groupValues[3])}\""
        }
        result = JSON_SCALAR.replace(result) { match ->
            "\"${match.groupValues[1]}\":${maskValue(match.groupValues[2], match.groupValues[3])}"
        }
        result = KEY_VALUE.replace(result) { match ->
            val key = match.groupValues[1]
            val base = match.groupValues[2]
            val separator = match.groupValues[3]
            "$key$separator${maskValue(base, match.groupValues[4])}"
        }
        result = URL.replace(result) { match -> maskUrl(match.value) }
        // Server names reach errors through TlsError.InvalidServerName and
        // similar quoted formatting, so quoted DNS names are masked too.
        result = maskQuotedHostnames(result)
        result = IPV4.replace(result, "…")
        return UUID.replace(result) { match -> maskIdentifier(match.value) }
    }

    private fun maskValue(key: String, value: String): String {
        val plain = value.trim('"', '\'')
        return if (IDENTIFIER_KEYS.any { it.equals(key, ignoreCase = true) }) {
            maskIdentifier(plain)
        } else {
            "…"
        }
    }

    /**
     * `abcdef123456` -> `abcd…56`; short values are hidden completely.
     *
     * Counts Unicode code points, not UTF-16 units: `take(4)`/`takeLast(2)`
     * could cut a surrogate pair and return an invalid string (the Rust
     * mirror works on `chars()`).
     */
    internal fun maskIdentifier(value: String): String {
        val codePoints = value.codePointCount(0, value.length)
        if (codePoints <= 6) return "…"
        val headEnd = value.offsetByCodePoints(0, 4)
        val tailStart = value.offsetByCodePoints(0, codePoints - 2)
        return value.substring(0, headEnd) + "…" + value.substring(tailStart)
    }

    /** Keeps scheme and host of a URL, drops userinfo, path, query and fragment. */
    internal fun maskUrl(raw: String): String {
        val trimmed = raw.trimEnd { it in TRAILING }
        val trailing = raw.substring(trimmed.length)
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) return "…$trailing"
        val scheme = trimmed.substring(0, schemeEnd)
        val rest = trimmed.substring(schemeEnd + 3)
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        val host = authority.substringAfterLast('@')
        return if (host.isEmpty()) "$scheme://…$trailing" else "$scheme://$host/…$trailing"
    }

    private const val TRAILING = ".,;:)!?»\"'"
}
