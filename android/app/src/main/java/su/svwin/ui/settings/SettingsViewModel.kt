package su.svwin.ui.settings

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import su.svwin.R
import su.svwin.config.Hwid
import su.svwin.data.AndroidId
import su.svwin.data.AppLanguage
import su.svwin.data.AppSettings
import su.svwin.data.DnsMode
import su.svwin.data.DnsQueryStrategy
import su.svwin.data.HwidIdentity
import su.svwin.data.HwidMode
import su.svwin.data.HwidResolution
import su.svwin.data.Ipv6Mode
import su.svwin.data.LogLevel
import su.svwin.data.MtuMode
import su.svwin.data.RoutingMode
import su.svwin.data.ServerOrder
import su.svwin.data.ThemeMode
import su.svwin.diagnostics.DiagnosticsRepository
import su.svwin.svwinApp
import su.svwin.vpn.HealthLog
import su.svwin.vpn.MtuEstimate
import su.svwin.vpn.MtuTraits
import su.svwin.vpn.NetworkMtu
import su.svwin.vpn.SvWinVpnService
import su.svwin.vpn.TunnelMtu
import su.svwin.vpn.VpnState
import su.svwin.vpn.VpnStatus
import su.svwin.vpn.restartTunnelForSplitTunnel

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val stores = application.svwinApp
    private val repository = stores.settingsRepository

    /**
     * Android ID for the `auto` HWID mode. Reading it is a binder call, so it
     * happens lazily and only when the selected mode actually needs it.
     */
    private val androidId: String? by lazy { AndroidId.read(application) }

    private val hwidEditor = HwidEditor(
        scope = viewModelScope,
        persist = { value -> repository.setHwidValue(value) },
    )
    private val presetEditor = HwidEditor(
        scope = viewModelScope,
        persist = { value -> repository.setPresetHwidValue(value) },
        initialValue = AppSettings.DEFAULT_PRESET_HWID,
    )

    val settings: StateFlow<AppSettings> = stores.settings

    /**
     * What [MtuMode.AUTO] would apply right now: the MTU of the current link
     * minus the overhead of the selected server. `null` until the stored
     * settings and the subscription state have been read.
     */
    val autoMtu: StateFlow<MtuEstimate?> = combine(
        settings,
        stores.subscription,
    ) { current, subscription ->
        val server = subscription.selected
        TunnelMtu.estimate(
            mode = MtuMode.AUTO,
            manualMtu = current.mtu,
            networkMtu = NetworkMtu(getApplication()).linkMtu(),
            traits = MtuTraits.of(server?.raw, server?.protocol),
        )
    }
        // Reading the link MTU is a binder round trip: keep it off the main
        // thread that collects this flow.
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = null,
        )

    val hwidValue: StateFlow<String> = hwidEditor.value
    val presetHwidValue: StateFlow<String> = presetEditor.value
    val hwidSaveFailed: StateFlow<Boolean> = hwidEditor.saveFailed
    val presetSaveFailed: StateFlow<Boolean> = presetEditor.saveFailed

    private val _diagnosticsShareFailed = MutableStateFlow(false)
    val diagnosticsShareFailed: StateFlow<Boolean> = _diagnosticsShareFailed.asStateFlow()

    /** The HWID exactly as it would go on the wire for the selected mode. */
    val hwidPreview: StateFlow<HwidResolution> = combine(
        settings,
        hwidEditor.value,
        presetEditor.value,
    ) { current, custom, preset ->
        HwidIdentity.resolve(current.hwidMode, custom, preset, androidIdFor(current.hwidMode))
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        initialValue = HwidIdentity.resolve(
            AppSettings().hwidMode,
            AppSettings().hwidValue,
            AppSettings().presetHwidValue,
            // The default mode is not `auto`: the preview updates as soon as
            // the stored settings arrive instead of blocking start-up on a read.
            androidId = null,
        ),
    )

    init {
        // Keep the drafts in sync with the store until the user edits them:
        // seeding once from a `first()` read could leave the field showing the
        // default value while DataStore already had another one.
        viewModelScope.launch {
            repository.settings.collect { stored ->
                hwidEditor.seed(stored.hwidValue)
                presetEditor.seed(stored.presetHwidValue)
            }
        }
        viewModelScope.launch {
            // The diagnostics buffer is process-wide: apply the stored level
            // before the first event of this screen is recorded.
            DiagnosticsRepository.setLogLevel(repository.settings.first().logLevel)
        }
    }

    /** Reads the Android ID only for the mode that sends it. */
    private fun androidIdFor(mode: HwidMode): String? =
        if (mode == HwidMode.AUTO) androidId else null

    fun setHwidMode(mode: HwidMode) {
        viewModelScope.launch { repository.setHwidMode(mode) }
    }

    /**
     * «По умолчанию (1)»: the shipped value is a custom HWID of "1" (the same
     * default the Rust identity uses), persisted immediately so the next
     * subscription refresh or connect sees it without a restart.
     */
    fun applyHwidDefault() {
        viewModelScope.launch {
            repository.setHwidMode(HwidMode.CUSTOM)
            hwidEditor.commit(AppSettings.DEFAULT_HWID)
        }
    }

    /** «HWID телефона»: the device Android ID (auto mode). */
    fun applyHwidDevice() {
        viewModelScope.launch { repository.setHwidMode(HwidMode.AUTO) }
    }

    /** «Свой HWID»: validated, then persisted immediately. */
    fun applyHwidCustom(value: String) {
        val normalized = Hwid.normalize(value) ?: return
        viewModelScope.launch {
            repository.setHwidMode(HwidMode.CUSTOM)
            hwidEditor.commit(normalized)
        }
    }

    fun setHwidValue(value: String) {
        hwidEditor.onValueChange(value)
    }

    fun setPresetHwidValue(value: String) {
        presetEditor.onValueChange(value)
    }

    fun flushHwid() {
        hwidEditor.flush()
        presetEditor.flush()
    }

    fun dismissHwidSaveError() {
        hwidEditor.dismissSaveError()
        presetEditor.dismissSaveError()
    }

    fun dismissHwidStorageError() {
        viewModelScope.launch { repository.clearHwidStorageError() }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { repository.setThemeMode(mode) }
    }

    fun setDynamicColor(enabled: Boolean) {
        viewModelScope.launch { repository.setDynamicColor(enabled) }
    }

    fun setIpv6Mode(mode: Ipv6Mode) {
        viewModelScope.launch { repository.setIpv6Mode(mode) }
    }

    fun setHealthCheck(enabled: Boolean) {
        viewModelScope.launch { repository.setHealthCheck(enabled) }
    }

    fun setWatchdog(enabled: Boolean) {
        viewModelScope.launch { repository.setWatchdog(enabled) }
    }

    fun setMtu(value: Int) {
        viewModelScope.launch { repository.setMtu(value) }
    }

    fun setMtuMode(mode: MtuMode) {
        viewModelScope.launch { repository.setMtuMode(mode) }
    }

    fun setDnsMode(mode: DnsMode) {
        viewModelScope.launch { repository.setDnsMode(mode) }
    }

    fun setDohUrl(value: String) {
        viewModelScope.launch { repository.setDohUrl(value) }
    }

    fun setDnsQueryStrategy(strategy: DnsQueryStrategy) {
        viewModelScope.launch { repository.setDnsQueryStrategy(strategy) }
    }

    fun setRoutingMode(mode: RoutingMode) {
        viewModelScope.launch {
            repository.setRoutingMode(mode)
            applySplitTunnelChange()
        }
    }

    fun setSelectedApps(packages: Set<String>) {
        viewModelScope.launch {
            repository.setSelectedApps(packages)
            applySplitTunnelChange()
        }
    }

    /** Rebuilds a running tunnel with the freshly stored per-app filter. */
    private suspend fun applySplitTunnelChange() {
        restartTunnelForSplitTunnel(getApplication(), repository.settings.first())
    }

    fun setLanBypass(enabled: Boolean) {
        viewModelScope.launch { repository.setLanBypass(enabled) }
    }

    fun setCheckTimeout(seconds: Int) {
        viewModelScope.launch { repository.setCheckTimeout(seconds) }
    }

    fun setServerOrder(order: ServerOrder) {
        viewModelScope.launch { repository.setServerOrder(order) }
    }

    fun setMaxAttempts(value: Int) {
        viewModelScope.launch { repository.setMaxAttempts(value) }
    }

    fun setMuxEnabled(enabled: Boolean) {
        viewModelScope.launch { repository.setMuxEnabled(enabled) }
    }

    fun setMuxConcurrency(value: Int) {
        viewModelScope.launch { repository.setMuxConcurrency(value) }
    }

    fun setKeepalive(seconds: Int) {
        viewModelScope.launch { repository.setKeepalive(seconds) }
    }

    fun setLanguage(language: AppLanguage) {
        viewModelScope.launch { repository.setLanguage(language) }
    }

    fun setShowSpeed(enabled: Boolean) {
        viewModelScope.launch { repository.setShowSpeed(enabled) }
    }

    fun setCompactList(enabled: Boolean) {
        viewModelScope.launch { repository.setCompactList(enabled) }
    }

    fun setLogLevel(level: LogLevel) {
        DiagnosticsRepository.setLogLevel(level)
        viewModelScope.launch { repository.setLogLevel(level) }
    }

    /** Applies immediately to the running session and is persisted. */
    fun setLogServerSwitches(enabled: Boolean) {
        HealthLog.logServerSwitches = enabled
        viewModelScope.launch { repository.setLogServerSwitches(enabled) }
    }

    fun setAutoModeFull(enabled: Boolean) {
        viewModelScope.launch { repository.setAutoModeFull(enabled) }
    }

    fun setAutoModeConsiderSpeed(enabled: Boolean) {
        viewModelScope.launch { repository.setAutoModeConsiderSpeed(enabled) }
    }

    fun setWhitelistMarker(marker: String) {
        viewModelScope.launch { repository.setWhitelistMarker(marker) }
    }

    fun setWhitelistLastResort(enabled: Boolean) {
        viewModelScope.launch { repository.setWhitelistLastResort(enabled) }
    }

    fun setWhitelistOnMobile(enabled: Boolean) {
        viewModelScope.launch { repository.setWhitelistOnMobile(enabled) }
    }

    /** Number of selectable servers, for the full-auto-mode size hint. */
    val serverCount: StateFlow<Int> = stores.subscription
        .map { it.selectableOutbounds.size }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = 0,
        )

    /**
     * Restores the product defaults: custom HWID "1", no preset. Goes through
     * the editors so a failed (encrypted) write surfaces in the same save-error
     * banner as a manual edit instead of crashing.
     */
    fun resetHwid() {
        viewModelScope.launch {
            repository.setHwidMode(HwidMode.CUSTOM)
            hwidEditor.onValueChange(AppSettings.DEFAULT_HWID)
            hwidEditor.flush()
            presetEditor.onValueChange(AppSettings.DEFAULT_PRESET_HWID)
            presetEditor.flush()
            repository.clearHwidStorageError()
        }
    }

    private val _diagnosticsMessage = MutableStateFlow<Int?>(null)

    /** One-shot notice of a diagnostics action ([R.string] id), dismissible. */
    val diagnosticsMessage: StateFlow<Int?> = _diagnosticsMessage.asStateFlow()

    /**
     * Flushes the tunnel's DNS cache by restarting the native instance (the
     * resolver cache lives in the core and the shipped JNI has no clear call).
     * Only meaningful while connected; the notice says so otherwise.
     */
    fun clearDnsCache() {
        val status = VpnState.status.value
        if (status != VpnStatus.CONNECTED && status != VpnStatus.CHECKING) {
            _diagnosticsMessage.value = R.string.settings_dns_cache_needs_connection
            return
        }
        getApplication<Application>().startService(
            Intent(getApplication(), SvWinVpnService::class.java)
                .setAction(SvWinVpnService.ACTION_RESTART),
        )
        _diagnosticsMessage.value = R.string.settings_dns_cache_restarted
    }

    fun dismissDiagnosticsMessage() {
        _diagnosticsMessage.value = null
    }

    /** Shares the redacted log buffers without the device/settings header. */
    fun exportLogs(context: Context) {
        viewModelScope.launch {
            val intent = try {
                withContext(Dispatchers.IO) {
                    DiagnosticsRepository.shareLogsIntent(
                        context,
                        DiagnosticsRepository.buildLogExport(),
                    )
                }
            } catch (error: IOException) {
                DiagnosticsRepository.record("diagnostics", "log export failed: ${error.message}", level = LogLevel.ERROR)
                _diagnosticsShareFailed.value = true
                return@launch
            } catch (error: RuntimeException) {
                DiagnosticsRepository.record("diagnostics", "log export failed: ${error.message}", level = LogLevel.ERROR)
                _diagnosticsShareFailed.value = true
                return@launch
            }
            _diagnosticsShareFailed.value = false
            try {
                context.startActivity(
                    Intent.createChooser(
                        intent,
                        context.getString(R.string.settings_logs_chooser),
                    ),
                )
            } catch (error: RuntimeException) {
                DiagnosticsRepository.record("diagnostics", "log share sheet failed: ${error.message}", level = LogLevel.ERROR)
                _diagnosticsShareFailed.value = true
            }
        }
    }

    /**
     * Builds the diagnostics report off the main thread and opens the share
     * sheet. Failures are recorded and surfaced as a dismissible banner
     * instead of being swallowed.
     */
    fun shareDiagnostics(context: Context) {
        viewModelScope.launch {
            val current = repository.settings.first()
            val intent = try {
                withContext(Dispatchers.IO) {
                    DiagnosticsRepository.shareIntent(
                        context,
                        DiagnosticsRepository.buildReport(current),
                    )
                }
            } catch (error: IOException) {
                DiagnosticsRepository.record("diagnostics", "share failed: ${error.message}", level = LogLevel.ERROR)
                _diagnosticsShareFailed.value = true
                return@launch
            } catch (error: RuntimeException) {
                DiagnosticsRepository.record("diagnostics", "share failed: ${error.message}", level = LogLevel.ERROR)
                _diagnosticsShareFailed.value = true
                return@launch
            }
            _diagnosticsShareFailed.value = false
            try {
                context.startActivity(
                    Intent.createChooser(
                        intent,
                        context.getString(R.string.settings_diagnostics_chooser),
                    ),
                )
            } catch (error: RuntimeException) {
                // No share target (ActivityNotFoundException) or a revoked
                // permission: report it instead of crashing.
                DiagnosticsRepository.record("diagnostics", "share sheet failed: ${error.message}", level = LogLevel.ERROR)
                _diagnosticsShareFailed.value = true
            }
        }
    }

    fun dismissDiagnosticsShareError() {
        _diagnosticsShareFailed.value = false
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
