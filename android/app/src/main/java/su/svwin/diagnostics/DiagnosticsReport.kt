package su.svwin.diagnostics

/**
 * Everything the diagnostics report is allowed to contain
 * (: an allowlist, never a denylist).
 *
 * No HWID value, subscription URL, server address or credential is part of
 * the snapshot: settings are reduced to modes and flags, and the logs are
 * already redacted when they enter the buffers.
 */
data class DiagnosticsSnapshot(
    val generatedAt: String,
    val appVersion: String,
    val appVersionCode: Int,
    val coreVersion: String?,
    val androidRelease: String,
    val sdkInt: Int,
    val abi: String,
    val vpnStatus: String,
    val vpnError: String?,
    val settings: List<Pair<String, String>>,
    val rustLogs: String,
    val androidLogs: List<String>,
)

/** Pure text format of the shared diagnostics file. */
object DiagnosticsReport {

    fun format(snapshot: DiagnosticsSnapshot): String = buildString {
        appendLine("SvWin diagnostics")
        appendLine("Generated: ${snapshot.generatedAt}")
        appendLine("App: ${snapshot.appVersion} (${snapshot.appVersionCode})")
        appendLine("Core: ${snapshot.coreVersion ?: UNAVAILABLE}")
        appendLine("Android: ${snapshot.androidRelease} (SDK ${snapshot.sdkInt})")
        appendLine("ABI: ${snapshot.abi}")
        // Device model and tunnel handle are deliberately absent: neither is
        // needed for support and both add fingerprinting value
        // ().
        appendLine("VPN: ${snapshot.vpnStatus}")
        appendLine("VPN error: ${snapshot.vpnError ?: NONE}")
        append("Settings: ")
        appendLine(
            snapshot.settings.joinToString(" ") { (key, value) -> "$key=$value" }
                .ifEmpty { NONE },
        )
        appendLine()
        appendLine("--- Rust core logs (${lineCount(snapshot.rustLogs)}) ---")
        if (snapshot.rustLogs.isNotBlank()) appendLine(snapshot.rustLogs)
        appendLine()
        appendLine("--- Android events (${snapshot.androidLogs.size}) ---")
        snapshot.androidLogs.forEach { appendLine(it) }
    }

    private fun lineCount(logs: String): Int =
        if (logs.isBlank()) 0 else logs.lineSequence().count { it.isNotBlank() }

    /**
     * Logs-only export for the "export logs" action: the same already-redacted
     * buffers as the full report, without the device, settings and VPN header.
     */
    fun formatLogs(rustLogs: String, androidLogs: List<String>): String = buildString {
        appendLine("SvWin logs")
        appendLine()
        appendLine("--- Rust core logs (${lineCount(rustLogs)}) ---")
        if (rustLogs.isNotBlank()) appendLine(rustLogs)
        appendLine()
        appendLine("--- Android events (${androidLogs.size}) ---")
        androidLogs.forEach { appendLine(it) }
    }

    private const val NONE = "-"
    private const val UNAVAILABLE = "unavailable"
}
