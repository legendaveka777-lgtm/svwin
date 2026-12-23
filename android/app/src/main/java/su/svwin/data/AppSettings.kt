package su.svwin.data

/** How the HWID sent to subscription panels is chosen (§6.5). */
enum class HwidMode {
    AUTO,
    CUSTOM,
    PRESET,
}

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK,

    /** Dark theme with a pure-black background/surface (OLED power saving). */
    AMOLED,
    ;

    companion object {
        /**
         * Parses a persisted mode name. Unknown or missing values fall back to
         * [SYSTEM], so a downgrade (or a removed mode) never breaks settings.
         */
        fun fromStorage(value: String?): ThemeMode =
            entries.firstOrNull { it.name == value } ?: SYSTEM
    }
}

/** Where the tunnel resolver sends its upstream queries (§6.2). */
enum class DnsMode {
    /** Use the DNS servers of the underlying network. */
    SYSTEM,

    /** Send queries to the DoH URL over HTTPS. */
    DOH,
    ;

    companion object {
        fun fromStorage(value: String?): DnsMode =
            entries.firstOrNull { it.name == value } ?: SYSTEM
    }
}

/**
 * Which apps go through the tunnel (§6.4).
 *
 * [SELECTED_APPS] is an allow list: only the selected apps use the tunnel.
 * [EXCEPT_SELECTED] is the opposite: every app except the selected ones does.
 * The selected package names live in [AppSettings.selectedApps].
 */
enum class RoutingMode {
    ALL,
    SELECTED_APPS,
    EXCEPT_SELECTED,
    ;

    companion object {
        fun fromStorage(value: String?): RoutingMode =
            entries.firstOrNull { it.name == value } ?: ALL
    }
}

/** Order of the failover plan after the selected server. */
enum class ServerOrder {
    /** Keep the subscription order. */
    LIST,

    /** Fastest measured ping first; unmeasured servers keep the list order last. */
    PING,
    ;

    companion object {
        fun fromStorage(value: String?): ServerOrder =
            entries.firstOrNull { it.name == value } ?: LIST
    }
}

/**
 * Whether the tunnel announces IPv6 to apps.
 *
 * [AUTO] enables it per server only after a successful IPv6-egress probe
 * (the result is cached for [Ipv6CapabilityCache.TTL_MS]); [ON] and [OFF] are
 * the explicit user override.
 */
enum class Ipv6Mode {
    AUTO,
    ON,
    OFF,
    ;

    companion object {
        /** Unknown or missing values fall back to [AUTO]. */
        fun fromStorage(value: String?): Ipv6Mode =
            entries.firstOrNull { it.name == value } ?: AUTO
    }
}

/**
 * How the TUN MTU is chosen.
 *
 * [AUTO] derives the value on every connection from the MTU of the underlying
 * network and the encapsulation overhead of the selected outbound; [MANUAL]
 * uses the fixed [AppSettings.mtu] the user set with the slider.
 */
enum class MtuMode {
    AUTO,
    MANUAL,
    ;

    companion object {
        /** Unknown or missing values fall back to [AUTO]. */
        fun fromStorage(value: String?): MtuMode =
            entries.firstOrNull { it.name == value } ?: AUTO
    }
}

/** DNS answer strategy of the tunnel resolver (Xray `queryStrategy`). */
enum class DnsQueryStrategy(
    /** Value written to `config-v1`; `null` keeps the resolver default (`UseIP`). */
    val configValue: String?,
) {
    /** Let the resolver decide (Xray default). */
    AUTO(null),

    /** A records only: useful when the outbound is IPv4-only. */
    IPV4("UseIPv4"),

    /** AAAA records only. */
    IPV6("UseIPv6"),
    ;

    companion object {
        fun fromStorage(value: String?): DnsQueryStrategy =
            entries.firstOrNull { it.name == value } ?: AUTO
    }
}

/**
 * Minimum severity kept in the on-device diagnostics log. The Rust core log is
 * filtered by the core itself; this level only decides which Android events
 * enter the exported report.
 */
enum class LogLevel(val severity: Int) {
    ERROR(0),
    WARN(1),
    INFO(2),
    DEBUG(3),
    ;

    /** Whether an event of [level] passes this minimum. */
    fun keeps(level: LogLevel): Boolean = level.severity <= severity

    companion object {
        fun fromStorage(value: String?): LogLevel =
            entries.firstOrNull { it.name == value } ?: INFO
    }
}

/** UI language (§6.6); [SYSTEM] follows the device locale. */
enum class AppLanguage(val tag: String?) {
    SYSTEM(null),
    RU("ru"),
    EN("en"),
    ;

    companion object {
        fun fromStorage(value: String?): AppLanguage =
            entries.firstOrNull { it.name == value } ?: SYSTEM
    }
}

/**
 * User-facing settings persisted in DataStore. The HWID values are secrets and
 * are stored only through [SecretCipher] ().
 *
 * The default HWID mode is [HwidMode.AUTO]: by default the client sends the
 * device's own Android ID (the normal hardware-style identity). Custom and
 * preset values are only used after the user explicitly changes the mode in
 * Settings.
 *
 * [hwidStorageError] / [presetStorageError] are set when the stored value could
 * not be decrypted (or encrypted on write); the value then falls back to
 * [DEFAULT_HWID] / [DEFAULT_PRESET_HWID] instead of crashing.
 *
 * Numeric settings are clamped on every read ([normalizeMtu],
 * [normalizeCheckTimeout], [normalizeMaxAttempts]): a hand-edited or downgraded
 * settings file can never put the service into an unusable range.
 */
data class AppSettings(
    val hwidMode: HwidMode = HwidMode.AUTO,
    val hwidValue: String = DEFAULT_HWID,
    val presetHwidValue: String = DEFAULT_PRESET_HWID,
    val hwidStorageError: Boolean = false,
    val presetStorageError: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = false,
    /**
     * Whether the VPN announces IPv6 to apps. [Ipv6Mode.AUTO] by default: the
     * IPv6 egress depends on the selected server (some answer RST on IPv6), so
     * the tunnel only announces it after a probe of the server proved it
     * works. An unsupported server keeps the tunnel IPv4-only (IPv6 is still
     * captured and dropped, so nothing leaks) and apps go straight to IPv4.
     *
     * Stored as a mode; the boolean `ipv6_tunnel` of older versions is
     * migrated on read (`true` -> [Ipv6Mode.ON], `false` -> [Ipv6Mode.OFF]).
     */
    val ipv6Mode: Ipv6Mode = Ipv6Mode.AUTO,
    /**
     * Whether the service probes the tunnel after reporting "connected". Off
     * by default: the status appears as soon as the native core started, and
     * the list of servers is only rotated after a background probe or watchdog
     * reports a failure. Turning it on keeps that fast start and only adds the
     * end-to-end probe in the background.
     */
    val healthCheck: Boolean = false,
    /**
     * Whether a connected tunnel is watched and re-established when it stops
     * carrying traffic. On by default. With [healthCheck] off it falls back to
     * the traffic-only watchdog (see [su.svwin.vpn.ConnectionHealthOptions]).
     */
    val watchdog: Boolean = true,
    /** TUN MTU, [MTU_MIN]..[MTU_MAX]; 1500 matches the native stack default. */
    val mtu: Int = DEFAULT_MTU,
    /**
     * Whether [mtu] is a manual override or the fallback for [MtuMode.AUTO],
     * which recomputes the value from the network and the outbound overhead.
     */
    val mtuMode: MtuMode = MtuMode.AUTO,
    val dnsMode: DnsMode = DnsMode.SYSTEM,
    /** DoH endpoint used when [dnsMode] is [DnsMode.DOH]; validated by [DohUrl]. */
    val dohUrl: String = "",
    /** Answer strategy of the tunnel resolver; [DnsQueryStrategy.AUTO] is the core default. */
    val dnsQueryStrategy: DnsQueryStrategy = DnsQueryStrategy.AUTO,
    val routingMode: RoutingMode = RoutingMode.ALL,
    /**
     * Package names chosen on the per-app screen; only meaningful when
     * [routingMode] is not [RoutingMode.ALL]. Kept across mode switches so the
     * user does not lose the selection when they flip between allow and deny.
     */
    val selectedApps: Set<String> = emptySet(),
    /**
     * Whether private (LAN) destinations bypass the proxy. Off by default
     * (§6.1), so everything goes through the tunnel unless
     * the user asks otherwise.
     */
    val lanBypass: Boolean = false,
    /** Timeout of one connectivity probe, [CHECK_TIMEOUT_MIN]..[CHECK_TIMEOUT_MAX] seconds. */
    val checkTimeoutSeconds: Int = DEFAULT_CHECK_TIMEOUT,
    val serverOrder: ServerOrder = ServerOrder.LIST,
    /** Servers tried per failover cycle, [MAX_ATTEMPTS_MIN]..[MAX_ATTEMPTS_MAX]. */
    val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    /**
     * Multiplex several streams over one outbound connection. Off by default:
     * a mux-enabled subscription record is overridden, because the client owns
     * the mux decision (Xray clients default to off).
     */
    val muxEnabled: Boolean = false,
    /** Streams per mux connection, [MUX_CONCURRENCY_MIN]..[MUX_CONCURRENCY_MAX]. */
    val muxConcurrency: Int = DEFAULT_MUX_CONCURRENCY,
    /**
     * Interval between connectivity probes of a connected tunnel,
     * [KEEPALIVE_MIN]..[KEEPALIVE_MAX] seconds. Also the watchdog period.
     */
    val keepaliveSeconds: Int = DEFAULT_KEEPALIVE,
    val language: AppLanguage = AppLanguage.SYSTEM,
    /** Show the live speed row on the Connect screen. */
    val showSpeed: Boolean = true,
    /** Denser server rows. */
    val compactList: Boolean = false,
    /** Minimum severity kept in the exported Android diagnostics log. */
    val logLevel: LogLevel = LogLevel.INFO,
    /**
     * Record planned server switches (rotation to the next server, planned
     * restarts/reconnects) in the diagnostics log and the health card. Off by
     * default: a normal switch is not an error and should not look like one.
     */
    val logServerSwitches: Boolean = false,
    /**
     * Full auto mode: before connecting, probe every server and connect to
     * the fastest one instead of the manually selected server. Off by
     * default because the probe delays the start of the tunnel.
     */
    val autoModeFull: Boolean = false,
    /**
     * Full auto mode additionally measures the download speed of the
     * top-pinging servers (512 KiB each) and picks the fastest measured
     * one instead of the best ping. On by default: ping alone routinely
     * picks a slower server. Turn off to save the probe traffic; results
     * are cached for ten minutes per server+network either way.
     */
    val autoModeConsiderSpeed: Boolean = true,
    /**
     * Comma-separated markers of the provider's whitelist servers, matched
     * against a server's visible name or tag (case-insensitive, see
     * [ServerWhitelist]). The default is the white flag the reference
     * provider puts in those names; a blank value classifies nothing.
     */
    val whitelistMarker: String = ServerWhitelist.DEFAULT_MARKER,
    /**
     * Whitelist servers are auto-selected only as the last resort: they are
     * not probed while a normal server answers, because the provider puts
     * hard limits on them. On by default; off restores the plain behaviour of
     * probing every server in one pool. An explicit manual selection of a
     * whitelist server is always honoured.
     */
    val whitelistLastResort: Boolean = true,
    /**
     * On a cellular network the whitelist servers are probed together with
     * the normal ones instead of being kept as the last resort: mobile
     * operators routinely block everything but the provider's whitelist, so
     * waiting for the whole normal sweep to fail wastes the probe budget.
     * On by default; off restores the normal-first order on cellular too.
     */
    val whitelistOnMobile: Boolean = true,
) {
    /**
     * Upstream DNS servers for `config-v1`: the device's current resolvers in
     * [DnsMode.SYSTEM], the validated DoH URL in [DnsMode.DOH]. An invalid DoH
     * URL falls back to the system servers instead of leaving the tunnel with
     * no resolver, and an empty system list falls back to [FALLBACK_DNS].
     */
    fun effectiveDns(systemDns: List<String>): List<String> {
        val system = systemDns.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            .ifEmpty { listOf(FALLBACK_DNS) }
        if (dnsMode == DnsMode.SYSTEM) return system
        val url = (DohUrl.validate(dohUrl) as? DohUrl.Validation.Valid)?.url ?: return system
        return listOf(url)
    }

    companion object {
        /** Custom-mode fallback value "1" (and storage-error fallback). */
        const val DEFAULT_HWID = "1"

        /**
         * No preset is configured out of the box: unlike the custom default
         * there is no product value to fall back to, so the field starts
         * empty and identity-v1 sends `preset_value: null`.
         */
        const val DEFAULT_PRESET_HWID = ""

        /** Used when the device reports no DNS server at all. */
        const val FALLBACK_DNS = "1.1.1.1"

        const val MTU_MIN = 1280

        /**
         * Largest TUN MTU, matching `` §6.1 (1280-9000).
         * Above 1500 the inner MTU is jumbo: far fewer packets per byte
         * through the TUN and the userspace stack (the same lever GSO pulls on
         * the desktop, which Android's `VpnService` cannot enable). The path
         * MTU is not a constraint for TCP-based outbounds because the outer
         * TCP segments the proxy stream itself; UDP/QUIC apps see a larger
         * path and may over-send, so jumbo stays an explicit manual choice.
         */
        const val MTU_MAX = 9000
        const val DEFAULT_MTU = 1500

        const val CHECK_TIMEOUT_MIN = 3
        const val CHECK_TIMEOUT_MAX = 15
        const val DEFAULT_CHECK_TIMEOUT = 5

        const val MAX_ATTEMPTS_MIN = 1
        const val MAX_ATTEMPTS_MAX = 10
        const val DEFAULT_MAX_ATTEMPTS = 3

        const val MUX_CONCURRENCY_MIN = 1
        const val MUX_CONCURRENCY_MAX = 32
        const val DEFAULT_MUX_CONCURRENCY = 8

        const val KEEPALIVE_MIN = 10
        const val KEEPALIVE_MAX = 120
        const val DEFAULT_KEEPALIVE = 30

        fun normalizeMtu(value: Int): Int = value.coerceIn(MTU_MIN, MTU_MAX)

        fun normalizeCheckTimeout(seconds: Int): Int =
            seconds.coerceIn(CHECK_TIMEOUT_MIN, CHECK_TIMEOUT_MAX)

        fun normalizeMaxAttempts(value: Int): Int =
            value.coerceIn(MAX_ATTEMPTS_MIN, MAX_ATTEMPTS_MAX)

        fun normalizeMuxConcurrency(value: Int): Int =
            value.coerceIn(MUX_CONCURRENCY_MIN, MUX_CONCURRENCY_MAX)

        fun normalizeKeepalive(seconds: Int): Int =
            seconds.coerceIn(KEEPALIVE_MIN, KEEPALIVE_MAX)
    }
}
