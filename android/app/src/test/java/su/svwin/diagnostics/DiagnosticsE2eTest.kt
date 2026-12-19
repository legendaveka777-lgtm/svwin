package su.svwin.diagnostics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end redaction oracles for the diagnostics path ().
 *
 * Synthetic markers (never real credentials) are pushed through the same
 * functions that build the shareable report: the VPN error is redacted by
 * [DiagnosticsRepository.redactedVpnError] before it enters the snapshot, and
 * the log buffers store already-redacted lines. The report must never carry a
 * marker.
 */
class DiagnosticsE2eTest {

    private val marker = "SECRET_MARKER_7Q4Z"

    private fun snapshot(
        rustLogs: String = "",
        androidLogs: List<String> = emptyList(),
        vpnError: String? = null,
    ) = DiagnosticsSnapshot(
        generatedAt = "2026-12-17 10:00:00",
        appVersion = "1.5.2",
        appVersionCode = 21,
        coreVersion = "0.1.0",
        androidRelease = "17",
        sdkInt = 37,
        abi = "arm64-v8a",
        vpnStatus = "ERROR",
        vpnError = vpnError,
        settings = listOf("hwid_mode" to "CUSTOM"),
        rustLogs = rustLogs,
        androidLogs = androidLogs,
    )

    private fun assertReportRedacted(error: String) {
        val report = DiagnosticsReport.format(
            snapshot(vpnError = DiagnosticsRepository.redactedVpnError(error)),
        )
        assertFalse("marker leaked for $error: $report", report.contains(marker))
    }

    @Test
    fun vpnErrorIsRedactedBeforeTheReport() {
        listOf(
            "https://user:$marker@panel.example:8443/sub?token=$marker",
            "subscription load failed: HTTP 403 for https://panel.example/sub/$marker",
            "connect failed: hwid=$marker",
            "connect failed: uuid=$marker",
            "connect failed: password=$marker",
            "connect failed: Authorization: Bearer $marker",
            "connect failed: Cookie: session=$marker",
            "connect failed: {\"password\":\"$marker\"}",
            "REALITY error: invalid server name \"de.example.com\": invalid dns name, hwid=$marker",
        ).forEach(::assertReportRedacted)
    }

    @Test
    fun everyMaskedFormLeavesNoFullMarker() {
        val forms = mapOf(
            "hwid=$marker" to "hwid=",
            "uuid=$marker" to "uuid=",
            "token=$marker" to "token=",
            "api_key=$marker" to "api_key=",
            "password=$marker" to "password=",
            "secret=$marker" to "secret=",
            "session=$marker" to "session=",
            "X-HWID: $marker" to "X-HWID: ",
            "Cookie: $marker" to "Cookie: ",
            "Authorization: Bearer $marker" to "Authorization: ",
            "{\"password\":\"$marker\"}" to "{\"password\":",
            "https://panel.example/$marker?token=$marker" to "https://panel.example/",
        )
        for ((input, expectedPrefix) in forms) {
            val redacted = DiagnosticsRedaction.redact(input)
            assertFalse("marker survived: $input -> $redacted", redacted.contains(marker))
            assertTrue("prefix lost: $input -> $redacted", redacted.startsWith(expectedPrefix))
        }
    }

    @Test
    fun logsOnlyExportCarriesTheRedactedBuffers() {
        val redactedLine = DiagnosticsRedaction.redact("token=$marker")
        val logs = DiagnosticsReport.formatLogs(
            rustLogs = redactedLine,
            androidLogs = listOf(redactedLine),
        )
        assertFalse(logs.contains(marker))
        assertTrue(logs.contains("token=…"))
    }

    @Test
    fun logRingBufferStaysWithinBudgetUnderAFlood() {
        // 8192 is larger than one truncated line (~4 KiB), so the flood must
        // evict older lines instead of growing.
        val buffer = LogRingBuffer(capacity = 8, budgetBytes = 8192)
        repeat(100) { index ->
            buffer.add("$index ${"x".repeat(10_000)}")
        }
        assertTrue("lines = ${buffer.size()}", buffer.size() <= 8)
        assertTrue("bytes = ${buffer.bytes()}", buffer.bytes() <= 8192)
        assertTrue(buffer.snapshot().all { it.endsWith("…") })
    }
}
