package su.svwin.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import su.svwin.data.AppSettings
import su.svwin.data.MtuMode

class TunnelOptionsTest {

    @Test
    fun settingsMapToServiceValues() {
        val options = TunnelOptions.from(
            AppSettings(
                mtu = 1360,
                checkTimeoutSeconds = 8,
                maxAttempts = 5,
                keepaliveSeconds = 45,
            ),
        )

        assertEquals(1360, options.mtu)
        assertEquals(8_000L, options.checkTimeoutMs)
        assertEquals(5, options.maxAttempts)
        assertEquals(45_000L, options.keepaliveMs)
    }

    @Test
    fun settingsAreClamped() {
        val options = TunnelOptions.from(
            AppSettings(
                mtu = 100,
                checkTimeoutSeconds = 99,
                maxAttempts = 0,
                keepaliveSeconds = 1,
            ),
        )

        assertEquals(AppSettings.MTU_MIN, options.mtu)
        assertEquals(AppSettings.CHECK_TIMEOUT_MAX * 1000L, options.checkTimeoutMs)
        assertEquals(AppSettings.MAX_ATTEMPTS_MIN, options.maxAttempts)
        assertEquals(AppSettings.KEEPALIVE_MIN * 1000L, options.keepaliveMs)
    }

    @Test
    fun missingIntentExtrasKeepTheDefaults() {
        val options = TunnelOptions.fromExtras(mtu = null, checkTimeoutSeconds = null, maxAttempts = null)

        assertEquals(
            TunnelOptions(
                mtu = AppSettings.DEFAULT_MTU,
                checkTimeoutMs = AppSettings.DEFAULT_CHECK_TIMEOUT * 1000L,
                maxAttempts = AppSettings.DEFAULT_MAX_ATTEMPTS,
                keepaliveMs = AppSettings.DEFAULT_KEEPALIVE * 1000L,
            ),
            options,
        )
    }

    @Test
    fun explicitIntentExtrasAreKeptAndClamped() {
        val options = TunnelOptions.fromExtras(
            mtu = 1280,
            checkTimeoutSeconds = 15,
            maxAttempts = 10,
            keepaliveSeconds = 90,
        )

        assertEquals(1280, options.mtu)
        assertEquals(15_000L, options.checkTimeoutMs)
        assertEquals(10, options.maxAttempts)
        assertEquals(90_000L, options.keepaliveMs)

        val clamped = TunnelOptions.fromExtras(
            mtu = 9000,
            checkTimeoutSeconds = 1,
            maxAttempts = 100,
            keepaliveSeconds = 1,
        )
        assertEquals(AppSettings.MTU_MAX, clamped.mtu)
        assertEquals(AppSettings.CHECK_TIMEOUT_MIN * 1000L, clamped.checkTimeoutMs)
        assertEquals(AppSettings.MAX_ATTEMPTS_MAX, clamped.maxAttempts)
        assertEquals(AppSettings.KEEPALIVE_MIN * 1000L, clamped.keepaliveMs)
    }

    @Test
    fun mtuModeDefaultsToManualWithoutTheExtra() {
        // An old caller carries a fixed MTU: the service must not start
        // recomputing it behind that caller's back.
        assertEquals(MtuMode.MANUAL, TunnelOptions.fromExtras(null, null, null).mtuMode)
        assertEquals(
            MtuMode.AUTO,
            TunnelOptions.fromExtras(
                null,
                null,
                null,
                mtuMode = MtuMode.AUTO.name,
                mtuOverhead = 68,
                networkMtu = 1400,
            ).mtuMode,
        )
        // Stored settings keep their automatic default.
        assertEquals(MtuMode.AUTO, TunnelOptions.from(AppSettings()).mtuMode)
    }

    @Test
    fun mtuInputsAreNormalized() {
        val unknown = TunnelOptions.fromExtras(null, null, null, networkMtu = 0)
        assertNull(unknown.networkMtu)

        val options = TunnelOptions.fromExtras(
            mtu = 1332,
            checkTimeoutSeconds = null,
            maxAttempts = null,
            mtuMode = "AUTO",
            mtuOverhead = -5,
            networkMtu = 1400,
        )
        assertEquals(1332, options.mtu)
        assertEquals(0, options.mtuOverhead)
        assertEquals(1400, options.networkMtu)
    }
}
