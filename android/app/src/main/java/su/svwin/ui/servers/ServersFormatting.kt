package su.svwin.ui.servers

import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale

/**
 * Language of the shipped UI strings: the app has a single Russian
 * values/strings.xml, so a date must not switch to the system locale
 * (UX audit U8: «Действует до Dec 13, 2026» in an otherwise Russian UI).
 * When translations are added this becomes the resolved app locale.
 */
internal val UiLocale: Locale = Locale.forLanguageTag("ru")

/** Expiry date from `subscription-userinfo`, e.g. «13 дек. 2026 г.». */
internal fun formatDate(epochSeconds: Long): String =
    DateFormat.getDateInstance(DateFormat.MEDIUM, UiLocale).format(Date(epochSeconds * 1000))

/** «Обновлено» timestamp of the saved subscription. */
internal fun formatDateTime(epochMillis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, UiLocale)
        .format(Date(epochMillis))

/**
 * Human-readable traffic sizes for the subscription allowance.
 *
 * Units are binary (panels count bytes and label GiB as «ГБ»); only the number
 * is localized, since the shipped UI has a single Russian strings.xml. The
 * decimal separator follows [locale], so tests can pin it.
 */
internal object TrafficFormatting {

    private val UNITS = arrayOf("Б", "КБ", "МБ", "ГБ", "ТБ", "ПБ")

    fun bytes(bytes: Long, locale: Locale = UiLocale): String {
        var value = bytes.coerceAtLeast(0).toDouble()
        var unit = 0
        while (value >= 1024 && unit < UNITS.lastIndex) {
            value /= 1024
            unit++
        }
        // Rounding to one decimal must not print "1024 МБ".
        if (value >= 1023.95 && unit < UNITS.lastIndex) {
            value /= 1024
            unit++
        }
        return number(value, locale) + " " + UNITS[unit]
    }

    private fun number(value: Double, locale: Locale): String {
        val format = NumberFormat.getNumberInstance(locale)
        format.isGroupingUsed = false
        format.minimumFractionDigits = 0
        format.maximumFractionDigits = 1
        return format.format(value)
    }
}
