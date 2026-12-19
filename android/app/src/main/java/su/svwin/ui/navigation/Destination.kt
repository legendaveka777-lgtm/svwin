package su.svwin.ui.navigation

import androidx.annotation.StringRes
import su.svwin.R

/** Top-level destinations of the bottom navigation (§2.1). */
enum class Destination(val route: String, @StringRes val labelRes: Int) {
    CONNECT("connect", R.string.tab_connect),
    TRAFFIC("traffic", R.string.tab_traffic),
    SERVERS("servers", R.string.tab_servers),
    SETTINGS("settings", R.string.tab_settings),
    ;

    companion object {
        val start: Destination = CONNECT

        /** About is a nested screen of Settings, not a bottom-navigation tab. */
        const val ABOUT_ROUTE = "about"

        /** Per-app picker, also nested under Settings. */
        const val APPS_ROUTE = "apps"
    }
}

/**
 * Shared-axis direction between two routes: `+1` when moving forward (to a
 * tab with a higher index or to a nested screen), `-1` when moving back.
 * Unknown routes count as forward: they are pushed on top of a tab.
 */
fun navigationDirection(fromRoute: String?, toRoute: String?): Int {
    val from = Destination.entries.indexOfFirst { it.route == fromRoute }
    val to = Destination.entries.indexOfFirst { it.route == toRoute }
    return if (from >= 0 && to >= 0 && to < from) -1 else 1
}
