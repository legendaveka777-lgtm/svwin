package su.svwin.ui.apps

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import su.svwin.data.AppSettings
import su.svwin.data.RoutingMode
import su.svwin.svwinApp
import su.svwin.vpn.restartTunnelForSplitTunnel

/**
 * Per-app picker: the installed applications of the device, the search
 * filter and the persisted selection shared with the settings screen.
 */
class AppPickerViewModel(application: Application) : AndroidViewModel(application) {

    private val stores = application.svwinApp
    private val repository = stores.settingsRepository

    val settings: StateFlow<AppSettings> = stores.settings

    private val _apps = MutableStateFlow<List<InstalledApp>>(emptyList())

    /** Every installed app except this VPN itself, sorted by label. */
    val apps: StateFlow<List<InstalledApp>> = _apps.asStateFlow()

    private val _scan = MutableStateFlow<AppListState>(AppListState.Loading)

    /**
     * Loading / ready / empty / failed of the package scan. The screen uses
     * it to offer a retry instead of showing an empty list forever.
     */
    val scan: StateFlow<AppListState> = _scan.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    val visibleApps: StateFlow<List<InstalledApp>> =
        combine(_apps, _query, settings) { apps, query, current ->
            sortAppsSelectedFirst(filterApps(apps, query), current.selectedApps)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    /**
     * Selected packages that are not installed anymore. Empty until a scan
     * succeeded: during loading or after a failure the list is unknown, not
     * "everything is missing".
     */
    val missing: StateFlow<List<String>> =
        combine(settings, _apps, _scan) { current, apps, scan ->
            if (scan is AppListState.Ready) missingSelected(current.selectedApps, apps) else emptyList()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    init {
        reloadApps()
    }

    /** Re-runs the package scan after an error or an empty result. */
    fun retryApps() {
        reloadApps()
    }

    private fun reloadApps() {
        viewModelScope.launch {
            _scan.value = AppListState.Loading
            val result = withContext(Dispatchers.IO) { loadInstalledApps() }
            _apps.value = result.apps
            result.failures.forEach { reason -> Log.w(TAG, "app scan: $reason") }
            _scan.value = when {
                result.apps.isNotEmpty() -> AppListState.Ready(result.apps)
                result.hadError -> AppListState.Failed(result.failures.lastOrNull())
                else -> AppListState.Empty
            }
        }
    }

    fun setQuery(value: String) {
        _query.value = value
    }

    fun toggle(packageName: String) {
        viewModelScope.launch {
            val current = repository.settings.first()
            repository.setSelectedApps(toggleSelected(current.selectedApps, packageName))
            restartTunnelForSplitTunnel(getApplication(), repository.settings.first())
        }
    }

    /** Selects every app matching the current search filter. */
    fun selectAllVisible() {
        updateSelection(::selectAllInFilter)
    }

    /** Clears every app matching the current search filter. */
    fun clearVisible() {
        updateSelection(::clearInFilter)
    }

    private fun updateSelection(
        transform: (Set<String>, List<InstalledApp>) -> Set<String>,
    ) {
        viewModelScope.launch {
            val visible = filterApps(_apps.value, _query.value)
            if (visible.isEmpty()) return@launch
            val current = repository.settings.first()
            repository.setSelectedApps(transform(current.selectedApps, visible))
            restartTunnelForSplitTunnel(getApplication(), repository.settings.first())
        }
    }

    fun setRoutingMode(mode: RoutingMode) {
        viewModelScope.launch {
            repository.setRoutingMode(mode)
            restartTunnelForSplitTunnel(getApplication(), repository.settings.first())
        }
    }

    /** Drops selections of uninstalled apps so the count matches the device. */
    fun clearMissing() {
        viewModelScope.launch {
            val installed = _apps.value.mapTo(HashSet()) { it.packageName }
            val current = repository.settings.first()
            repository.setSelectedApps(current.selectedApps.filterTo(HashSet()) { it in installed })
            restartTunnelForSplitTunnel(getApplication(), repository.settings.first())
        }
    }

    /**
     * Installed apps with progressively wider package-manager flags.
     *
     * `getInstalledApplications(0)` is the cheap query, but some OEM builds
     * (vivo) restrict visibility or throw on it. The same call with
     * [PackageManager.MATCH_ALL] / [PackageManager.GET_META_DATA] is retried
     * before the scan is declared empty, and a failure of one attempt never
     * aborts the next.
     */
    private fun loadInstalledApps(): AppScanResult {
        val app = getApplication<Application>()
        val manager = app.packageManager
        fun toInstalled(info: ApplicationInfo): InstalledApp =
            InstalledApp(
                packageName = info.packageName,
                // One broken label must not fail the whole scan.
                label = runCatching { info.loadLabel(manager).toString() }
                    .getOrElse { info.packageName },
            )

        fun query(flags: Int): List<InstalledApp> =
            sortApps(
                manager.getInstalledApplications(flags)
                    .asSequence()
                    // The VPN app cannot be allowed or disallowed in its own tunnel.
                    .filter { it.packageName != app.packageName }
                    .map(::toInstalled)
                    .toList(),
            )

        // Last resort when package visibility hides everything else: the
        // launcher query only sees apps with a launcher icon, which is still
        // the set a user wants to route - and it always resolves.
        fun launcherQuery(): List<InstalledApp> {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            return sortApps(
                manager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
                    .asSequence()
                    .map { it.activityInfo.applicationInfo }
                    .filter { it.packageName != app.packageName }
                    .distinctBy { it.packageName }
                    .map(::toInstalled)
                    .toList(),
            )
        }

        return scanInstalledApps(
            listOf(
                AppScanAttempt(flags = 0) { query(0) },
                AppScanAttempt(
                    flags = PackageManager.MATCH_ALL or PackageManager.GET_META_DATA,
                ) { query(PackageManager.MATCH_ALL or PackageManager.GET_META_DATA) },
                AppScanAttempt(flags = PackageManager.MATCH_ALL) {
                    query(PackageManager.MATCH_ALL)
                },
                AppScanAttempt(flags = PackageManager.MATCH_ALL) { launcherQuery() },
            ),
        )
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val TAG = "AppPicker"
    }
}
