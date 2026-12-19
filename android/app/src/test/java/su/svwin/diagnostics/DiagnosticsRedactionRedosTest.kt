package su.svwin.diagnostics

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * : stack-safety, parity and timing oracle for the redaction rules.
 *
 * Java's backtracking engine (Kotlin `Regex`) recurses once per iteration of an
 * unbounded group: `(?:label\.)+` threw `StackOverflowError` on a quoted label
 * sequence of a few thousand labels (an `Error`, so a logger cannot survive
 * it). The hostname rule is now the linear scanner
 * [DiagnosticsRedaction.maskQuotedHostnames]; [legacyHostname] is the exact
 * pre-fix pattern and serves as the oracle that the scanner accepts the same
 * language.
 */
class DiagnosticsRedactionRedosTest {

    /** The pre-release `HOSTNAME` pattern, verbatim. */
    private val legacyHostname = Regex(
        "(?iu)\"(?:[a-z0-9İı](?:[a-z0-9İı-]{0,61}[a-z0-9İı])?\\.)+[a-zİı]{2,63}(?::[0-9]{1,5})?\"",
    )

    @Test
    fun scannerMatchesTheLegacyRegexOnRandomInput() {
        val random = Random(602)
        val alphabet = listOf(
            "\"", "a", "z", "A", "Z", "k", "s", "0", "9", "-", ".", ":", "_", " ",
            "\u00a0", "İ", "ı", "ſ", "K", "é", "\u0301", "𝕊", "\uD835", "\uDD4A",
        )
        repeat(20_000) {
            val length = random.nextInt(81)
            val input = buildString {
                repeat(length) { append(alphabet[random.nextInt(alphabet.size)]) }
            }
            assertEquals(
                "input=${escape(input)}",
                legacyHostname.replace(input, "\"…\""),
                DiagnosticsRedaction.maskQuotedHostnames(input),
            )
        }
    }

    @Test
    fun scannerMatchesTheLegacyRegexOnStructuredBodies() {
        val labels = listOf(
            "a", "ab", "a-b", "-a", "a-", "1", "a".repeat(62), "a".repeat(63),
            "a".repeat(64), "İı", "k", "ſ", "𝕊",
        )
        val tlds = listOf("", "c", "co", "com", "a".repeat(63), "a".repeat(64), "İı", "k")
        val ports = listOf("", ":", ":4", ":443", ":12345", ":123456", ":x")
        for (label in labels) {
            for (count in listOf(0, 1, 2, 3)) {
                for (tld in tlds) {
                    for (port in ports) {
                        val body = (label + ".").repeat(count) + tld + port
                        val input = "x \"$body\" y"
                        assertEquals(
                            "input=${escape(input)}",
                            legacyHostname.replace(input, "\"…\""),
                            DiagnosticsRedaction.maskQuotedHostnames(input),
                        )
                    }
                }
            }
        }
    }

    @Test(timeout = 120_000)
    fun longQuotedHostnamesAreMaskedWithoutStackOverflow() {
        // The legacy regex threw StackOverflowError at 64 KiB-1 MiB here.
        val labels = "abc.".repeat(262_144)
        assertEquals("\"…\"", DiagnosticsRedaction.redact("\"${labels}com\""))
        assertEquals("\"…\"", DiagnosticsRedaction.redact("\"${labels}com:443\""))
        // No closing quote: not a quoted name, left alone (Rust does the same).
        assertEquals("\"${labels}abc", DiagnosticsRedaction.redact("\"${labels}abc"))
        val big = "abc.".repeat(1_048_576)
        assertEquals("\"…\"", DiagnosticsRedaction.redact("\"${big}com\""))
    }

    /**
     * Time budget: the slowest measured rule at 1 MiB is ~0.5 s on a warm JVM,
     * so 5 s leaves >10x headroom while a catastrophic rule needs minutes.
     * Scaling: 4x input must cost at most 10x time (linear is ~4x, quadratic
     * ~16x); the floor/slack absorb sub-20 ms noise and the pair is retried up
     * to three times because the shared build machine can be loaded.
     */
    @Test(timeout = 120_000)
    fun worstCaseInputsStayLinear() {
        val cases = linkedMapOf<String, (Int) -> String>(
            "hostname labels with quote" to { n -> "\"" + "abc.".repeat(n / 4) + "com\"" },
            "hostname 63-char labels" to {
                n -> "\"" + ("a".repeat(63) + ".").repeat(n / 64) + "a".repeat(63) + "\""
            },
            "key/value many keys + spaces" to { n -> "token".repeat(n / 6) + " ".repeat(n / 2) },
            "key/value alnum run" to { n -> "a".repeat(n) + " token=SECRET" },
            "json scalar digits" to { n -> "\"token\":" + "9".repeat(n) + "e" },
            "url scheme run" to { n -> "a".repeat(n) + "://x" },
            "url long value" to { n -> "https://" + "a".repeat(n) },
            "hwid long identifier" to { n -> "hwid=" + "a".repeat(n) },
            "header spaces" to { n -> "authorization" + " ".repeat(n) },
        )
        val smallSize = 256 * 1024
        val largeSize = 1 shl 20
        for ((name, build) in cases) {
            val smallText = build(smallSize)
            val largeText = build(largeSize)
            var small = measure(smallText)
            var large = measure(largeText)
            assertTrue(
                "$name: 1 MiB took ${large / 1_000_000} ms, budget $BUDGET_MS ms",
                large <= BUDGET_MS * 1_000_000L,
            )
            val attempts = StringBuilder("256 KiB ${small / 1_000_000} ms -> 1 MiB ${large / 1_000_000} ms")
            var attempt = 1
            while (large > allowed(small) && attempt < 3) {
                small = measure(smallText)
                large = measure(largeText)
                attempts.append("; retry ${large / 1_000_000} ms")
                attempt++
            }
            assertTrue(
                "$name: not linear ($attempts, allowed ${allowed(small) / 1_000_000} ms)",
                large <= allowed(small),
            )
        }
    }

    private fun allowed(small: Long): Long =
        SCALE_FACTOR * maxOf(small, FLOOR_MS * 1_000_000L) + SLACK_MS * 1_000_000L

    /** Warm-up run, then the best of two measured runs, in nanoseconds. */
    private fun measure(text: String): Long {
        DiagnosticsRedaction.redact(text)
        var best = Long.MAX_VALUE
        repeat(2) {
            val start = System.nanoTime()
            DiagnosticsRedaction.redact(text)
            best = minOf(best, System.nanoTime() - start)
        }
        return best
    }

    private fun escape(text: String): String = buildString {
        for (ch in text) {
            if (ch.code in 32..126 && ch != '"' && ch != '\\') {
                append(ch)
            } else {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            }
        }
    }

    private companion object {
        const val BUDGET_MS = 5_000L
        const val SCALE_FACTOR = 10L
        const val FLOOR_MS = 20L
        const val SLACK_MS = 150L
    }
}
