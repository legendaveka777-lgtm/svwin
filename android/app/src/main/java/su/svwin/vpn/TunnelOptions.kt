package su.svwin.vpn

import su.svwin.data.AppSettings
import su.svwin.data.MtuMode

/**
 * Connection settings the service needs beyond [ConnectionHealthOptions]:
 * TUN MTU, how it was chosen, probe timeout, failover attempt budget and the
 * keepalive period of the watchdog.
 *
 * Pure mapping so the intent defaults and the range clamping are unit-tested
 * without a device: a missing extra (old caller, system restart) keeps the
 * documented default, and an out-of-range value is clamped instead of
 * producing an unusable tunnel.
 *
 * [networkMtu] and [mtuOverhead] are the inputs of the automatic choice
 * ([TunnelMtu.estimate]); they only inform the diagnostics and the network
 * monitor, never change [mtu] by themselves.
 */
data class TunnelOptions(
    val mtu: Int = AppSettings.DEFAULT_MTU,
    val checkTimeoutMs: Long = AppSettings.DEFAULT_CHECK_TIMEOUT * 1000L,
    val maxAttempts: Int = AppSettings.DEFAULT_MAX_ATTEMPTS,
    val keepaliveMs: Long = AppSettings.DEFAULT_KEEPALIVE * 1000L,
    /** Manual override vs. recompute on a network change; `MANUAL` when absent. */
    val mtuMode: MtuMode = MtuMode.MANUAL,
    /** Encapsulation overhead of the selected outbound; `0` when absent. */
    val mtuOverhead: Int = 0,
    /** Source link MTU used for [mtu]; `null` when the network was unknown. */
    val networkMtu: Int? = null,
) {
    companion object {
        fun from(settings: AppSettings): TunnelOptions = TunnelOptions(
            mtu = AppSettings.normalizeMtu(settings.mtu),
            checkTimeoutMs = AppSettings.normalizeCheckTimeout(settings.checkTimeoutSeconds) * 1000L,
            maxAttempts = AppSettings.normalizeMaxAttempts(settings.maxAttempts),
            keepaliveMs = AppSettings.normalizeKeepalive(settings.keepaliveSeconds) * 1000L,
            mtuMode = settings.mtuMode,
        )

        /** Intent mapping: `null` means the extra was absent. */
        fun fromExtras(
            mtu: Int?,
            checkTimeoutSeconds: Int?,
            maxAttempts: Int?,
            keepaliveSeconds: Int? = null,
            mtuMode: String? = null,
            mtuOverhead: Int? = null,
            networkMtu: Int? = null,
        ): TunnelOptions = TunnelOptions(
            mtu = AppSettings.normalizeMtu(mtu ?: AppSettings.DEFAULT_MTU),
            checkTimeoutMs = AppSettings.normalizeCheckTimeout(
                checkTimeoutSeconds ?: AppSettings.DEFAULT_CHECK_TIMEOUT,
            ) * 1000L,
            maxAttempts = AppSettings.normalizeMaxAttempts(
                maxAttempts ?: AppSettings.DEFAULT_MAX_ATTEMPTS,
            ),
            keepaliveMs = AppSettings.normalizeKeepalive(
                keepaliveSeconds ?: AppSettings.DEFAULT_KEEPALIVE,
            ) * 1000L,
            // An old caller means a fixed MTU: never recompute behind its back.
            mtuMode = if (mtuMode == null) MtuMode.MANUAL else MtuMode.fromStorage(mtuMode),
            mtuOverhead = (mtuOverhead ?: 0).coerceAtLeast(0),
            networkMtu = networkMtu?.takeIf { it > 0 },
        )
    }
}
