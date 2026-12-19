package su.svwin.diagnostics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.vpn.VpnState

class DiagnosticsReportTest {

    private fun snapshot(
        rustLogs: String = "",
        androidLogs: List<String> = emptyList(),
        vpnError: String? = null,
    ) = DiagnosticsSnapshot(
        generatedAt = "2026-12-12 10:00:00",
        appVersion = "0.1.0",
        appVersionCode = 1,
        coreVersion = "0.1.0",
        androidRelease = "14",
        sdkInt = 34,
        abi = "arm64-v8a",
        vpnStatus = "CONNECTED",
        vpnError = vpnError,
        settings = listOf("hwid_mode" to "CUSTOM", "theme" to "SYSTEM"),
        rustLogs = rustLogs,
        androidLogs = androidLogs,
    )

    @Test
    fun formatContainsEnvironmentVpnStateAndSettings() {
        val report = DiagnosticsReport.format(snapshot())
        assertTrue(report.contains("SvWin diagnostics"))
        assertTrue(report.contains("App: 0.1.0 (1)"))
        assertTrue(report.contains("Core: 0.1.0"))
        assertTrue(report.contains("Android: 14 (SDK 34)"))
        assertTrue(report.contains("ABI: arm64-v8a"))
        assertTrue(report.contains("VPN: CONNECTED"))
        assertFalse(report.contains("Device:"))
        assertFalse(report.contains("handle="))
        assertTrue(report.contains("Settings: hwid_mode=CUSTOM theme=SYSTEM"))
        assertTrue(report.contains("--- Rust core logs (0) ---"))
        assertTrue(report.contains("--- Android events (0) ---"))
    }

    @Test
    fun formatMarksMissingValuesWithDashes() {
        val report = DiagnosticsReport.format(
            snapshot(vpnError = null).copy(coreVersion = null),
        )
        assertTrue(report.contains("Core: unavailable"))
        assertTrue(report.contains("VPN error: -"))
    }

    @Test
    fun formatCountsLogLines() {
        val report = DiagnosticsReport.format(snapshot(rustLogs = "first\nsecond\n"))
        assertTrue(report.contains("--- Rust core logs (2) ---"))
        assertTrue(report.contains("first\nsecond"))
    }

    @Test
    fun logsOnlyExportHasNoDeviceOrSettingsHeader() {
        val logs = DiagnosticsReport.formatLogs(
            rustLogs = "core line",
            androidLogs = listOf("app line"),
        )

        assertTrue(logs.startsWith("SvWin logs"))
        assertTrue(logs.contains("--- Rust core logs (1) ---"))
        assertTrue(logs.contains("core line"))
        assertTrue(logs.contains("--- Android events (1) ---"))
        assertTrue(logs.contains("app line"))
        assertFalse(logs.contains("Settings:"))
        assertFalse(logs.contains("ABI:"))
    }

    @Test
    fun vpnErrorIsRedactedForTheReport() {
        VpnState.error.value =
            """REALITY error: invalid server name: "de.example.com": invalid dns name, hwid=abc123def456"""
        val report = DiagnosticsReport.format(
            snapshot(vpnError = DiagnosticsRepository.redactedVpnError(VpnState.error.value)),
        )
        assertFalse("server name leaked: $report", report.contains("de.example.com"))
        assertFalse("HWID leaked: $report", report.contains("abc123def456"))
        assertTrue(report.contains("VPN error: REALITY error"))
        VpnState.error.value = null
    }

    @Test
    fun realisticLogLinesDoNotLeakSecrets() {
        val raw = listOf(
            "[12:00:01.000 INFO svwin_jni::core] VPN started: handle=1",
            "subscription load failed: HTTP 403 for https://panel.example/sub/AbCdEf123456",
            "hwid=abc123def456",
            "X-HWID: abc123def456",
            "id=00112233-4455-6677-8899-aabbccddeeff",
            "password=hunter2",
            "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.signature",
        )
        val redacted = raw.map(DiagnosticsRedaction::redact)
        val report = DiagnosticsReport.format(
            snapshot(rustLogs = redacted.joinToString("\n"), androidLogs = redacted),
        )
        val secrets = listOf(
            "AbCdEf123456",
            "abc123def456",
            "00112233-4455-6677-8899-aabbccddeeff",
            "hunter2",
            "eyJhbGciOiJIUzI1NiJ9.payload.signature",
        )
        for (secret in secrets) {
            assertFalse("secret leaked into the report: $secret", report.contains(secret))
        }
        assertTrue(report.contains("https://panel.example/…"))
        assertTrue(report.contains("VPN started: handle=1"))
    }
}
