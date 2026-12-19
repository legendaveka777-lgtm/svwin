package su.svwin.diagnostics

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Asserts the Kotlin redaction against the same fixture the Rust unit test
 * uses (`contracts/diagnostics-redaction.tsv`), so both implementations keep
 * producing identical output for identical input.
 */
class DiagnosticsRedactionParityTest {

    @Test
    fun matchesTheSharedFixtureWithRust() {
        val fixture = fixture()
        var cases = 0
        fixture.readLines().forEachIndexed { index, line ->
            if (line.isBlank() || line.startsWith("#")) return@forEachIndexed
            val tab = line.indexOf('\t')
            if (tab < 0) error("fixture line ${index + 1} has no tab: $line")
            val input = line.substring(0, tab)
            val expected = line.substring(tab + 1)
            assertEquals(
                "fixture line ${index + 1}: $input",
                expected,
                DiagnosticsRedaction.redact(input),
            )
            cases++
        }
        assertTrue("fixture looks empty: $cases cases", cases >= 10)
    }

    /** The fixture lives in `contracts/` at the repository root. */
    private fun fixture(): File {
        var directory: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (directory != null) {
            val candidate = File(directory, "contracts/diagnostics-redaction.tsv")
            if (candidate.isFile) return candidate
            directory = directory.parentFile
        }
        error(
            "contracts/diagnostics-redaction.tsv not found above " +
                System.getProperty("user.dir"),
        )
    }
}
