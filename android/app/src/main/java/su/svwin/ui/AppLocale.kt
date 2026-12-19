package su.svwin.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import java.util.Locale
import su.svwin.data.AppLanguage

/**
 * Applies the language chosen in Settings before an activity is created.
 *
 * The setting is mirrored into a tiny SharedPreferences file because
 * [Context.attachBaseContext] runs before any coroutine can read DataStore.
 * [AppLanguage.SYSTEM] leaves the device configuration untouched; every other
 * value overrides only the locale of the app's own context, so the rest of the
 * device is unaffected.
 */
object AppLocale {
    private const val PREFS = "app_locale"
    private const val KEY_LANGUAGE = "language"

    /** Returns [base] configured for the stored language. */
    fun wrap(base: Context): Context {
        val language = read(base)
        val tag = language.tag ?: return base
        val locale = Locale.forLanguageTag(tag)
        val configuration = Configuration(base.resources.configuration)
        configuration.setLocale(locale)
        configuration.setLayoutDirection(locale)
        return base.createConfigurationContext(configuration)
    }

    fun read(context: Context): AppLanguage {
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE, null)
        return AppLanguage.fromStorage(stored)
    }

    fun persist(context: Context, language: AppLanguage) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE, language.name)
            // apply() updates the in-memory value synchronously, so the
            // recreate() that follows already reads the new language.
            .apply()
    }
}

/** Unwraps [this] to its hosting activity, when there is one. */
tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
