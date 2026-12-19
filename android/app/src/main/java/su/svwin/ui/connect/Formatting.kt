package su.svwin.ui.connect

import java.util.Locale

/** Number formatting shared by the Connect screen and its unit tests. */
object Formatting {

    private val UNITS = arrayOf("B", "KiB", "MiB", "GiB", "TiB", "PiB")

    fun bytes(bytes: Long, locale: Locale = Locale.getDefault()): String {
        if (bytes < 1024) return "$bytes B"
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < UNITS.lastIndex) {
            value /= 1024
            unit++
        }
        return String.format(locale, "%.1f %s", value, UNITS[unit])
    }

    fun speed(bytesPerSecond: Double, locale: Locale = Locale.getDefault()): String {
        if (!bytesPerSecond.isFinite() || bytesPerSecond < 0) return bytes(0, locale) + "/s"
        return bytes(bytesPerSecond.toLong(), locale) + "/s"
    }

    fun duration(ms: Long, locale: Locale = Locale.getDefault()): String {
        val totalSeconds = (ms / 1000).coerceAtLeast(0)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(locale, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(locale, "%02d:%02d", minutes, seconds)
        }
    }
}
