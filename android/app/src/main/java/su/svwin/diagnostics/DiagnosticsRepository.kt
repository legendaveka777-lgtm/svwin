package su.svwin.diagnostics

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import su.svwin.BuildConfig
import su.svwin.core.CoreVersion
import su.svwin.core.NativeCore
import su.svwin.data.AppSettings
import su.svwin.data.LogLevel
import su.svwin.vpn.VpnState

/**
 * Process-wide Android diagnostics for the "share diagnostics" action.
 *
 * Events (VPN connect/disconnect, errors, environment facts) are recorded in
 * a bounded in-memory buffer with secrets masked at write time; the report
 * additionally includes the Rust core's ring buffer and the current settings
 * modes. The file is written to the cache directory and shared through
 * [FileProvider] with `ACTION_SEND` - nothing is uploaded automatically.
 */
object DiagnosticsRepository {

    private val buffer = LogRingBuffer()

    /** Minimum severity kept in [buffer]; set from the stored setting. */
    @Volatile
    private var minimumLevel = LogLevel.INFO

    /** Applies the user's log level to every event recorded from now on. */
    fun setLogLevel(level: LogLevel) {
        minimumLevel = level
    }

    /** Records one Android event, redacted before it is stored. */
    fun record(tag: String, message: String, level: LogLevel = LogLevel.INFO) {
        if (!minimumLevel.keeps(level)) return
        val line = "${clock()} ${level.name} $tag: ${DiagnosticsRedaction.redact(message)}"
        buffer.add(line)
        if (BuildConfig.DEBUG) {
            Log.d(TAG, line)
        }
    }

    /** Records version, ABI and Android facts once per app start. */
    fun recordEnvironment() {
        record(
            "app",
            "started version=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
                "android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} " +
                "abi=${Build.SUPPORTED_ABIS.firstOrNull() ?: UNKNOWN} " +
                "device=${Build.MANUFACTURER} ${Build.MODEL}",
        )
    }

    /**
     * Builds the full report text: environment, VPN state, settings modes,
     * the Rust ring buffer and the Android events. Never includes secrets.
     */
    fun buildReport(settings: AppSettings): String = DiagnosticsReport.format(
        DiagnosticsSnapshot(
            generatedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()),
            appVersion = BuildConfig.VERSION_NAME,
            appVersionCode = BuildConfig.VERSION_CODE,
            coreVersion = CoreVersion.read(),
            androidRelease = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            abi = Build.SUPPORTED_ABIS.firstOrNull() ?: UNKNOWN,
            vpnStatus = VpnState.status.value.name,
            // Native exception messages may carry server names or config
            // values (HWID): the error goes through the same redaction as the
            // log lines before it is written to the report.
            vpnError = redactedVpnError(VpnState.error.value),
            settings = settingsLines(settings),
            rustLogs = dumpRustLogs(),
            androidLogs = buffer.snapshot(),
        ),
    )

    /**
     * Logs-only export text: the Rust ring buffer and the Android events,
     * both already redacted at write time.
     */
    fun buildLogExport(): String = DiagnosticsReport.formatLogs(
        rustLogs = dumpRustLogs(),
        androidLogs = buffer.snapshot(),
    )

    /**
     * Writes [report] to a fresh file in the cache directory and returns the
     * `ACTION_SEND` intent for it. Older reports are removed first.
     *
     * @throws IOException when the file cannot be written.
     */
    fun shareIntent(context: Context, report: String): Intent =
        writeAndShare(context, report, "svwin-diagnostics-", "txt")

    /** Same as [shareIntent], for the logs-only export (`.log` file). */
    fun shareLogsIntent(context: Context, logs: String): Intent =
        writeAndShare(context, logs, "svwin-logs-", "log")

    private fun writeAndShare(
        context: Context,
        text: String,
        prefix: String,
        extension: String,
    ): Intent {
        val directory = File(context.cacheDir, DIRECTORY)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("cannot create $directory")
        }
        directory.listFiles()?.forEach { old ->
            if (!old.delete()) {
                Log.w(TAG, "cannot delete old diagnostics file ${old.name}")
            }
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(directory, "$prefix$stamp.$extension")
        file.writeText(text)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "SvWin diagnostics")
            // Some targets only pass the read grant through the clip data.
            clipData = ClipData.newRawUri("diagnostics", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /**
     * Redacts a [VpnState.error] value for the report (: no server
     * names, IPs, URLs or HWID leave the device).
     */
    internal fun redactedVpnError(error: String?): String? =
        error?.let(DiagnosticsRedaction::redact)

    private fun settingsLines(settings: AppSettings): List<Pair<String, String>> = listOf(
        "hwid_mode" to settings.hwidMode.name,
        "theme" to settings.themeMode.name,
        "dynamic_color" to settings.dynamicColor.toString(),
        "hwid_storage_error" to settings.hwidStorageError.toString(),
        "preset_storage_error" to settings.presetStorageError.toString(),
        "ipv6_mode" to settings.ipv6Mode.name,
        "health_check" to settings.healthCheck.toString(),
        "watchdog" to settings.watchdog.toString(),
        "mtu" to settings.mtu.toString(),
        "dns_mode" to settings.dnsMode.name,
        "dns_query_strategy" to settings.dnsQueryStrategy.name,
        "routing_mode" to settings.routingMode.name,
        "lan_bypass" to settings.lanBypass.toString(),
        "check_timeout" to settings.checkTimeoutSeconds.toString(),
        "server_order" to settings.serverOrder.name,
        "max_attempts" to settings.maxAttempts.toString(),
        "mux" to settings.muxEnabled.toString(),
        "mux_concurrency" to settings.muxConcurrency.toString(),
        "keepalive" to settings.keepaliveSeconds.toString(),
        "language" to settings.language.name,
        "show_speed" to settings.showSpeed.toString(),
        "compact_list" to settings.compactList.toString(),
        "log_level" to settings.logLevel.name,
        "auto_mode_full" to settings.autoModeFull.toString(),
    )

    private fun dumpRustLogs(): String = try {
        NativeCore.dumpLogs()
    } catch (error: LinkageError) {
        "unavailable: ${error.javaClass.simpleName}"
    } catch (error: RuntimeException) {
        "unavailable: ${error.message ?: error.javaClass.simpleName}"
    }

    private fun clock(): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())

    private const val TAG = "SvWin"
    private const val DIRECTORY = "diagnostics"
    private const val UNKNOWN = "unknown"
}
