package su.svwin.data

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings

/** Android ID used by the `auto` HWID mode (the default identity). */
object AndroidId {

    /**
     * Requires no permission and is scoped to the app signing key on modern
     * Android releases. Lint flags all device identifiers as a privacy smell;
     * it is read for the default `auto` mode and for subscription identity,
     * and only replaced when the user explicitly picks custom/preset in Settings.
     */
    @SuppressLint("HardwareIds")
    fun read(context: Context): String? =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() }
}
