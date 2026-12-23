package su.svwin.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionIdentityTest {

    private fun parse(json: String) = JSONObject(json)

    private fun build(
        settings: AppSettings,
        androidId: String?,
        device: SubscriptionIdentity.Device = SubscriptionIdentity.Device(),
    ): JSONObject = parse(
        requireNotNull(SubscriptionIdentity.build(settings, androidId, device)) {
            "identity JSON expected"
        },
    )

    @Test
    fun customModeSendsConfiguredValue() {
        val settings = AppSettings(hwidMode = HwidMode.CUSTOM, hwidValue = "my-hwid")
        val identity = build(settings, androidId = "ignored")

        assertEquals(1, identity.getInt("api_version"))
        val config = identity.getJSONObject("config")
        assertEquals("custom", config.getString("mode"))
        assertEquals("my-hwid", config.getString("custom_value"))
        assertTrue(config.isNull("preset_value"))
        assertTrue(identity.getJSONObject("device").isNull("android_id"))
    }

    @Test
    fun defaultHwidOneIsSentAsCustomValue() {
        val settings = AppSettings(hwidMode = HwidMode.CUSTOM, hwidValue = "1")
        val config = build(settings, androidId = null).getJSONObject("config")

        assertEquals("custom", config.getString("mode"))
        assertEquals("1", config.getString("custom_value"))
    }

    @Test
    fun autoModeSendsAndroidId() {
        val settings = AppSettings(hwidMode = HwidMode.AUTO)
        val identity = build(settings, androidId = "9774d56d682e549c")

        assertEquals("auto", identity.getJSONObject("config").getString("mode"))
        assertEquals(
            "9774d56d682e549c",
            identity.getJSONObject("device").getString("android_id"),
        )
    }

    @Test
    fun autoModeWithoutAndroidIdIsUnavailable() {
        val settings = AppSettings(hwidMode = HwidMode.AUTO)
        assertNull(SubscriptionIdentity.build(settings, null, SubscriptionIdentity.Device()))
        assertNull(SubscriptionIdentity.build(settings, "  ", SubscriptionIdentity.Device()))
    }

    @Test
    fun presetModeSendsPresetValue() {
        val settings = AppSettings(hwidMode = HwidMode.PRESET, presetHwidValue = "preset-hwid")
        val identity = build(settings, androidId = "ignored")

        val config = identity.getJSONObject("config")
        assertEquals("preset", config.getString("mode"))
        assertEquals("preset-hwid", config.getString("preset_value"))
        assertEquals("1", config.getString("custom_value"))
        assertTrue(identity.getJSONObject("device").isNull("android_id"))
    }

    @Test
    fun deviceSnapshotIsSentForHappHeaders() {
        val device = SubscriptionIdentity.Device.from("16", "Pixel 7", androidTv = false)
        val identity = build(
            AppSettings(hwidMode = HwidMode.CUSTOM, hwidValue = "h"),
            androidId = null,
            device = device,
        )

        val json = identity.getJSONObject("device")
        assertEquals("16", json.getString("os_version"))
        assertEquals("Pixel 7", json.getString("device_model"))
        assertEquals("android", json.getString("device_os"))
    }

    @Test
    fun appVersionIsSentForHappHeaders() {
        val identity = build(AppSettings(hwidMode = HwidMode.CUSTOM, hwidValue = "h"), androidId = null)

        assertEquals(
            su.svwin.BuildConfig.VERSION_NAME,
            identity.getJSONObject("device").getString("app_version"),
        )
    }

    @Test
    fun androidTvUsesHappSpelling() {
        val device = SubscriptionIdentity.Device.from("14", "Chromecast", androidTv = true)

        assertEquals(SubscriptionIdentity.OS_ANDROID_TV, device.os)
        assertEquals(
            "androidtv",
            build(AppSettings(hwidMode = HwidMode.CUSTOM, hwidValue = "h"), androidId = null, device = device)
                .getJSONObject("device")
                .getString("device_os"),
        )
    }

    @Test
    fun missingDeviceMetadataIsNullNotFatal() {
        val identity = build(AppSettings(hwidMode = HwidMode.CUSTOM, hwidValue = "h"), androidId = null, device = SubscriptionIdentity.Device())

        val json = identity.getJSONObject("device")
        assertTrue(json.isNull("os_version"))
        assertTrue(json.isNull("device_model"))
        assertEquals("android", json.getString("device_os"))
    }
}
