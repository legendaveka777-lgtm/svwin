package su.svwin.ui.theme

import su.svwin.data.ThemeMode

/**
 * Whether [mode] resolves to a dark scheme, given the current system setting.
 * Pure so the mapping is unit-tested instead of only exercised on a device.
 */
fun isDarkTheme(mode: ThemeMode, systemInDarkTheme: Boolean): Boolean = when (mode) {
    ThemeMode.SYSTEM -> systemInDarkTheme
    ThemeMode.LIGHT -> false
    ThemeMode.DARK, ThemeMode.AMOLED -> true
}

/** True when [mode] asks for the pure-black AMOLED palette. */
fun isAmoledTheme(mode: ThemeMode): Boolean = mode == ThemeMode.AMOLED
