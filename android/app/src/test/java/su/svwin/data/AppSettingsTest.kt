package su.svwin.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Defaults, range clamping and the storage fallbacks of [AppSettings]. */
class AppSettingsTest {

    @Test
    fun defaultsMatchTheDocumentedProductDefaults() {
        val settings = AppSettings()

        assertEquals(HwidMode.AUTO, settings.hwidMode)
        assertEquals(AppSettings.DEFAULT_MTU, settings.mtu)
        assertEquals(DnsMode.SYSTEM, settings.dnsMode)
        assertEquals("", settings.dohUrl)
        assertEquals(RoutingMode.ALL, settings.routingMode)
        assertEquals(false, settings.lanBypass)
        assertEquals(AppSettings.DEFAULT_CHECK_TIMEOUT, settings.checkTimeoutSeconds)
        assertEquals(ServerOrder.LIST, settings.serverOrder)
        assertEquals(AppSettings.DEFAULT_MAX_ATTEMPTS, settings.maxAttempts)
        assertEquals(AppLanguage.SYSTEM, settings.language)
        assertEquals(true, settings.showSpeed)
        assertEquals(false, settings.compactList)
        assertEquals(DnsQueryStrategy.AUTO, settings.dnsQueryStrategy)
        assertEquals(false, settings.muxEnabled)
        assertEquals(AppSettings.DEFAULT_MUX_CONCURRENCY, settings.muxConcurrency)
        assertEquals(AppSettings.DEFAULT_KEEPALIVE, settings.keepaliveSeconds)
        assertEquals(LogLevel.INFO, settings.logLevel)
        assertEquals(false, settings.autoModeFull)
        assertEquals(true, settings.autoModeConsiderSpeed)
        assertEquals(ServerWhitelist.DEFAULT_MARKER, settings.whitelistMarker)
        assertEquals(true, settings.whitelistLastResort)
        assertEquals(true, settings.whitelistOnMobile)
    }

    @Test
    fun numericSettingsAreClampedToTheirRange() {
        assertEquals(AppSettings.MTU_MIN, AppSettings.normalizeMtu(576))
        assertEquals(AppSettings.MTU_MAX, AppSettings.normalizeMtu(9000))
        assertEquals(1400, AppSettings.normalizeMtu(1400))

        assertEquals(AppSettings.CHECK_TIMEOUT_MIN, AppSettings.normalizeCheckTimeout(1))
        assertEquals(AppSettings.CHECK_TIMEOUT_MAX, AppSettings.normalizeCheckTimeout(60))
        assertEquals(7, AppSettings.normalizeCheckTimeout(7))

        assertEquals(AppSettings.MAX_ATTEMPTS_MIN, AppSettings.normalizeMaxAttempts(0))
        assertEquals(AppSettings.MAX_ATTEMPTS_MAX, AppSettings.normalizeMaxAttempts(99))
        assertEquals(4, AppSettings.normalizeMaxAttempts(4))

        assertEquals(AppSettings.MUX_CONCURRENCY_MIN, AppSettings.normalizeMuxConcurrency(0))
        assertEquals(AppSettings.MUX_CONCURRENCY_MAX, AppSettings.normalizeMuxConcurrency(99))
        assertEquals(16, AppSettings.normalizeMuxConcurrency(16))

        assertEquals(AppSettings.KEEPALIVE_MIN, AppSettings.normalizeKeepalive(1))
        assertEquals(AppSettings.KEEPALIVE_MAX, AppSettings.normalizeKeepalive(999))
        assertEquals(45, AppSettings.normalizeKeepalive(45))
    }

    @Test
    fun numericSettingsRejectEveryOutOfRangeBoundary() {
        // 0, -1 and max + 1 never pass through unchanged.
        listOf(0, -1, Int.MIN_VALUE, AppSettings.MTU_MAX + 1, Int.MAX_VALUE).forEach {
            assertTrue(
                "mtu $it",
                AppSettings.normalizeMtu(it) in AppSettings.MTU_MIN..AppSettings.MTU_MAX,
            )
        }
        listOf(0, -1, Int.MIN_VALUE, AppSettings.MUX_CONCURRENCY_MAX + 1).forEach {
            assertTrue(
                "mux $it",
                AppSettings.normalizeMuxConcurrency(it) in
                    AppSettings.MUX_CONCURRENCY_MIN..AppSettings.MUX_CONCURRENCY_MAX,
            )
        }
        listOf(0, -1, Int.MIN_VALUE, AppSettings.KEEPALIVE_MAX + 1).forEach {
            assertTrue(
                "keepalive $it",
                AppSettings.normalizeKeepalive(it) in
                    AppSettings.KEEPALIVE_MIN..AppSettings.KEEPALIVE_MAX,
            )
        }
    }

    @Test
    fun numericSettingsKeepValidValuesUnchanged() {
        listOf(AppSettings.MTU_MIN, 1400, AppSettings.MTU_MAX).forEach {
            assertEquals(it, AppSettings.normalizeMtu(it))
        }
        listOf(AppSettings.MUX_CONCURRENCY_MIN, 16, AppSettings.MUX_CONCURRENCY_MAX).forEach {
            assertEquals(it, AppSettings.normalizeMuxConcurrency(it))
        }
        listOf(AppSettings.KEEPALIVE_MIN, 45, AppSettings.KEEPALIVE_MAX).forEach {
            assertEquals(it, AppSettings.normalizeKeepalive(it))
        }
    }

    @Test
    fun logLevelKeepsOnlyTheConfiguredSeverityAndAbove() {
        assertTrue(LogLevel.DEBUG.keeps(LogLevel.DEBUG))
        assertTrue(LogLevel.INFO.keeps(LogLevel.ERROR))
        assertTrue(LogLevel.INFO.keeps(LogLevel.INFO))
        assertEquals(false, LogLevel.INFO.keeps(LogLevel.DEBUG))
        assertEquals(false, LogLevel.WARN.keeps(LogLevel.INFO))
        assertEquals(false, LogLevel.ERROR.keeps(LogLevel.WARN))
        assertEquals(LogLevel.INFO, LogLevel.fromStorage("VERBOSE"))
        assertEquals(LogLevel.WARN, LogLevel.fromStorage("WARN"))
    }

    @Test
    fun dnsQueryStrategyMapsToConfigValues() {
        assertEquals(null, DnsQueryStrategy.AUTO.configValue)
        assertEquals("UseIPv4", DnsQueryStrategy.IPV4.configValue)
        assertEquals("UseIPv6", DnsQueryStrategy.IPV6.configValue)
        assertEquals(DnsQueryStrategy.AUTO, DnsQueryStrategy.fromStorage("UseIP"))
        assertEquals(DnsQueryStrategy.IPV6, DnsQueryStrategy.fromStorage("IPV6"))
    }

    @Test
    fun ipv6ModeDefaultsToAutoAndMapsStoredNames() {
        assertEquals(Ipv6Mode.AUTO, AppSettings().ipv6Mode)
        assertEquals(Ipv6Mode.AUTO, Ipv6Mode.fromStorage(null))
        assertEquals(Ipv6Mode.AUTO, Ipv6Mode.fromStorage("SOMETIMES"))
        assertEquals(Ipv6Mode.ON, Ipv6Mode.fromStorage("ON"))
        assertEquals(Ipv6Mode.OFF, Ipv6Mode.fromStorage("OFF"))
    }

    @Test
    fun unknownStoredEnumNamesFallBackToDefaults() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorage("SEPIA"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorage(null))
        assertEquals(DnsMode.SYSTEM, DnsMode.fromStorage("DOT"))
        assertEquals(RoutingMode.ALL, RoutingMode.fromStorage("BLACKLIST"))
        assertEquals(ServerOrder.LIST, ServerOrder.fromStorage("RANDOM"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromStorage("DE"))
    }

    @Test
    fun storedEnumNamesAreKept() {
        assertEquals(DnsMode.DOH, DnsMode.fromStorage("DOH"))
        assertEquals(RoutingMode.SELECTED_APPS, RoutingMode.fromStorage("SELECTED_APPS"))
        assertEquals(RoutingMode.EXCEPT_SELECTED, RoutingMode.fromStorage("EXCEPT_SELECTED"))
        assertEquals(ServerOrder.PING, ServerOrder.fromStorage("PING"))
        assertEquals(AppLanguage.RU, AppLanguage.fromStorage("RU"))
        assertEquals("en", AppLanguage.EN.tag)
    }

    @Test
    fun systemDnsIsPassedThrough() {
        val dns = AppSettings(dnsMode = DnsMode.SYSTEM).effectiveDns(listOf("192.168.1.1", "fd00::1"))

        assertEquals(listOf("192.168.1.1", "fd00::1"), dns)
    }

    @Test
    fun emptySystemDnsFallsBackToAPublicResolver() {
        val dns = AppSettings(dnsMode = DnsMode.SYSTEM).effectiveDns(emptyList())

        assertEquals(listOf(AppSettings.FALLBACK_DNS), dns)
    }

    @Test
    fun validDohUrlReplacesTheSystemDns() {
        val dns = AppSettings(
            dnsMode = DnsMode.DOH,
            dohUrl = "https://cloudflare-dns.com/dns-query",
        ).effectiveDns(listOf("192.168.1.1"))

        assertEquals(listOf("https://cloudflare-dns.com/dns-query"), dns)
    }

    @Test
    fun invalidDohUrlNeverLeavesTheTunnelWithoutAResolver() {
        val settings = AppSettings(dnsMode = DnsMode.DOH, dohUrl = "dns.example")

        assertEquals(listOf("192.168.1.1"), settings.effectiveDns(listOf("192.168.1.1")))
        assertEquals(
            listOf(AppSettings.FALLBACK_DNS),
            settings.effectiveDns(emptyList()),
        )
    }

    @Test
    fun dohUrlValidationRequiresHttpsAndAHost() {
        assertTrue(DohUrl.validate("https://dns.example/dns-query") is DohUrl.Validation.Valid)
        assertEquals(
            DohUrl.Reason.EMPTY,
            (DohUrl.validate("  ") as DohUrl.Validation.Invalid).reason,
        )
        assertEquals(
            DohUrl.Reason.NOT_HTTPS,
            (DohUrl.validate("http://dns.example") as DohUrl.Validation.Invalid).reason,
        )
        assertEquals(
            DohUrl.Reason.NO_HOST,
            (DohUrl.validate("https://") as DohUrl.Validation.Invalid).reason,
        )
    }

    @Test
    fun dohUrlWithoutAHostIsRejectedEvenWhenTheAuthorityIsNotEmpty() {
        // Regression: `:443` / `user@` made URI.rawAuthority non-empty while
        // the host was still empty, so a host-less URL was accepted.
        listOf("https://:443/dns-query", "https://user@:443/dns-query", "https://user@/dns-query")
            .forEach { url ->
                assertEquals(
                    url,
                    DohUrl.Reason.NO_HOST,
                    (DohUrl.validate(url) as DohUrl.Validation.Invalid).reason,
                )
            }
    }

    @Test
    fun dohUrlKeepsAValidIdnAndIpv6Host() {
        assertEquals(
            DohUrl.Validation.Valid("https://пример.рф/dns-query"),
            DohUrl.validate("https://пример.рф/dns-query"),
        )
        assertEquals(
            DohUrl.Validation.Valid("https://[::1]:8443/dns-query"),
            DohUrl.validate("https://[::1]:8443/dns-query"),
        )
    }

    @Test
    fun dohUrlRejectsImpossiblePorts() {
        // URI parses any digit sequence as a port, so 0, max + 1 and
        // non-numeric ports used to be accepted as a valid endpoint.
        listOf(
            "https://dns.example:0/dns-query",
            "https://dns.example:65536/dns-query",
            "https://dns.example:99999/dns-query",
            "https://dns.example:-1/dns-query",
            "https://dns.example:abc/dns-query",
            "https://[::1]:0/dns-query",
            "https://[::1]:65536/dns-query",
        ).forEach { url ->
            assertEquals(
                url,
                DohUrl.Reason.NO_HOST,
                (DohUrl.validate(url) as DohUrl.Validation.Invalid).reason,
            )
        }
    }

    @Test
    fun dohUrlAcceptsPortBoundaries() {
        listOf(
            "https://dns.example:1/dns-query",
            "https://dns.example:65535/dns-query",
            "https://dns.example/dns-query",
            "https://[::1]/dns-query",
            "https://[::1]:443/dns-query",
        ).forEach { url ->
            assertEquals(url, DohUrl.Validation.Valid(url), DohUrl.validate(url))
        }
    }
}
