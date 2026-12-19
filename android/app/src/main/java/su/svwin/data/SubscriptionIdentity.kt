package su.svwin.data

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import org.json.JSONObject
import su.svwin.BuildConfig

/**
 * Builds the `identityJson` request subset for subscription calls
 * (`identity-v1`, `contracts/jni.md` §subscription-v1).
 *
 * `api_version`, `config`, `hwid` and the `device` snapshot are read by the
 * Rust side. `device.os_version`, `device.device_model`, `device.device_os`
 * and `device.app_version` become the Happ-compatible `X-Ver-OS`,
 * `X-Device-model`, `X-Device-OS` and `X-App-Version` request headers, so a
 * panel that gates on them sees the real device and the real app version.
 */
object SubscriptionIdentity {

    const val API_VERSION = 1

    /** `device.device_os` value for phones, tablets and other Android devices. */
    const val OS_ANDROID = "android"

    /** `device.device_os` value for Android TV (Happ spells it `AndroidTV`). */
    const val OS_ANDROID_TV = "androidtv"

    /**
     * Device snapshot for the subscription request headers.
     *
     * [osVersion] is the Android release (`Build.VERSION.RELEASE`), [model]
     * the device model (`Build.MODEL`); both are optional metadata and are
     * dropped by the Rust side when empty or not header-safe.
     */
    data class Device(
        val osVersion: String? = null,
        val model: String? = null,
        val os: String = OS_ANDROID,
    ) {
        companion object {
            /** Snapshot of the running device. */
            fun from(context: Context): Device {
                val manager = context.packageManager
                val uiMode = context.resources.configuration.uiMode and
                    Configuration.UI_MODE_TYPE_MASK
                val tv = uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
                    manager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
                    manager.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
                return from(
                    osVersion = Build.VERSION.RELEASE ?: "unknown",
                    model = Build.MODEL ?: "unknown",
                    androidTv = tv,
                )
            }

            /** Pure form of [from] so the TV mapping is unit-testable. */
            fun from(osVersion: String?, model: String?, androidTv: Boolean): Device =
                Device(
                    osVersion = osVersion,
                    model = model,
                    os = if (androidTv) OS_ANDROID_TV else OS_ANDROID,
                )
        }
    }

    /**
     * Returns the identity JSON, or `null` when [AppSettings.hwidMode] is
     * [HwidMode.AUTO] and no Android ID is available.
     */
    fun build(settings: AppSettings, androidId: String?, device: Device): String? {
        val auto = settings.hwidMode == HwidMode.AUTO
        if (auto && androidId.isNullOrBlank()) return null
        return JSONObject()
            .put("api_version", API_VERSION)
            .put(
                "config",
                JSONObject()
                    .put("mode", settings.hwidMode.wireName())
                    .put("custom_value", settings.hwidValue)
                    .put(
                        "preset_value",
                        if (settings.hwidMode == HwidMode.PRESET) {
                            settings.presetHwidValue
                        } else {
                            JSONObject.NULL
                        },
                    ),
            )
            .put(
                "device",
                JSONObject()
                    .put("android_id", if (auto) androidId else JSONObject.NULL)
                    .put("os_version", device.osVersion ?: JSONObject.NULL)
                    .put("device_model", device.model ?: JSONObject.NULL)
                    .put("device_os", device.os)
                    // X-App-Version: the app the user runs, not the Rust
                    // workspace version (0.1.0) the .so was built with.
                    .put("app_version", BuildConfig.VERSION_NAME),
            )
            .toString()
    }

    /** Mode name of the `identity-v1` schema. */
    private fun HwidMode.wireName(): String = when (this) {
        HwidMode.AUTO -> "auto"
        HwidMode.CUSTOM -> "custom"
        HwidMode.PRESET -> "preset"
    }
}
