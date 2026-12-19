package su.svwin.ui.apps

/** One installed application as the per-app picker shows it. */
data class InstalledApp(
    val packageName: String,
    val label: String,
)

/** What the per-app screen shows while, or instead of, the app list. */
sealed interface AppListState {
    /** The package scan is running. */
    data object Loading : AppListState

    /** The scan returned at least one app. */
    data class Ready(val apps: List<InstalledApp>) : AppListState

    /** Every query returned nothing: the device list is genuinely empty. */
    data object Empty : AppListState

    /**
     * Every query failed (or the last one did): the screen offers a retry
     * instead of an empty list that looks like "no apps installed".
     * [detail] is the technical reason for the diagnostics log.
     */
    data class Failed(val detail: String?) : AppListState
}

/** One package-manager query of the scan and the flags it uses. */
data class AppScanAttempt(
    val flags: Int,
    val load: () -> List<InstalledApp>,
)

/** Outcome of the installed-app scan over all [AppScanAttempt]s. */
data class AppScanResult(
    val apps: List<InstalledApp>,
    /** Flags of the attempt that produced [apps]; `null` when none returned anything. */
    val flags: Int?,
    /** One line per failed or empty attempt, in order, for the diagnostics log. */
    val failures: List<String>,
    /** True when at least one attempt threw instead of returning empty. */
    val hadError: Boolean = false,
)

/**
 * Runs the package queries in order until one returns a non-empty list.
 *
 * Some OEM builds (vivo) restrict package visibility or throw on the first
 * query, so an exception or an empty answer never ends the scan: the next
 * attempt with wider flags runs instead, and every reason is kept in
 * [AppScanResult.failures] instead of disappearing.
 */
fun scanInstalledApps(attempts: List<AppScanAttempt>): AppScanResult {
    val failures = mutableListOf<String>()
    var hadError = false
    for (attempt in attempts) {
        try {
            val apps = attempt.load()
            if (apps.isNotEmpty()) return AppScanResult(apps, attempt.flags, failures, hadError)
            failures += "flags=${attempt.flags}: empty"
        } catch (error: RuntimeException) {
            hadError = true
            failures += "flags=${attempt.flags}: ${error.javaClass.simpleName}: " +
                error.message.orEmpty()
        }
    }
    return AppScanResult(emptyList(), null, failures, hadError)
}

/**
 * Case-insensitive search over the label and the package name; a blank query
 * keeps the whole list. The input is expected to be sorted by label already.
 */
fun filterApps(apps: List<InstalledApp>, query: String): List<InstalledApp> {
    val needle = query.trim()
    if (needle.isEmpty()) return apps
    return apps.filter {
        it.label.contains(needle, ignoreCase = true) ||
            it.packageName.contains(needle, ignoreCase = true)
    }
}

/** Sorts by label, then package name: equal labels stay deterministic. */
fun sortApps(apps: List<InstalledApp>): List<InstalledApp> = apps.sortedWith(APP_ORDER)

/**
 * Selected apps first, then the rest; both groups keep the A–Z [APP_ORDER], so
 * toggling an app moves it to the top without scrambling the other entries.
 */
fun sortAppsSelectedFirst(
    apps: List<InstalledApp>,
    selected: Set<String>,
): List<InstalledApp> =
    apps.sortedWith(
        compareByDescending<InstalledApp> { it.packageName in selected }.then(APP_ORDER),
    )

private val APP_ORDER: Comparator<InstalledApp> =
    compareBy<InstalledApp, String>(String.CASE_INSENSITIVE_ORDER) { it.label }
        .thenBy { it.packageName }

/** Adds [packageName] when absent, removes it when present. */
fun toggleSelected(selected: Set<String>, packageName: String): Set<String> =
    if (packageName in selected) selected - packageName else selected + packageName

/** Selects every app of [visible] (the current search filter), keeping the rest. */
fun selectAllInFilter(selected: Set<String>, visible: List<InstalledApp>): Set<String> =
    selected + visible.map { it.packageName }

/** Clears only the apps of [visible] (the current search filter), keeping the rest. */
fun clearInFilter(selected: Set<String>, visible: List<InstalledApp>): Set<String> =
    selected - visible.mapTo(HashSet()) { it.packageName }

/**
 * Selected packages that are not installed anymore, sorted. The tunnel
 * ignores them; the picker offers to drop them so the count matches reality.
 */
fun missingSelected(selected: Set<String>, installed: List<InstalledApp>): List<String> {
    val known = installed.mapTo(HashSet()) { it.packageName }
    return selected.filterNot { it in known }.sorted()
}
