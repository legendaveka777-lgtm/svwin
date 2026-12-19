package su.svwin.vpn

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.AppSettings
import su.svwin.data.MtuMode

/** Overhead table, automatic choice and the restart threshold of [TunnelMtu]. */
class TunnelMtuTest {

    @Test
    fun overheadTableMatchesTheTransportAndSecurity() {
        // VLESS over TCP with TLS/REALITY.
        assertEquals(60, TunnelMtu.overhead("vless", "tcp", "tls"))
        assertEquals(60, TunnelMtu.overhead("vless", "tcp", "reality"))
        // WebSocket, HTTPUpgrade and XHTTP add 8 bytes on top of TLS.
        assertEquals(68, TunnelMtu.overhead("vless", "ws", "tls"))
        assertEquals(68, TunnelMtu.overhead("vless", "httpupgrade", "tls"))
        assertEquals(68, TunnelMtu.overhead("vless", "xhttp", "tls"))
        assertEquals(68, TunnelMtu.overhead("vless", "splithttp", "tls"))
        // gRPC has a 5-byte message prefix.
        assertEquals(65, TunnelMtu.overhead("vless", "grpc", "tls"))
        // Trojan and VMess.
        assertEquals(60, TunnelMtu.overhead("trojan", "tcp", "tls"))
        assertEquals(60, TunnelMtu.overhead("vmess", "tcp", "none"))
        // Shadowsocks has a 16-byte SOCKS header, or TLS when wrapped in it.
        assertEquals(16, TunnelMtu.overhead("shadowsocks", "tcp", "none"))
        assertEquals(16, TunnelMtu.overhead("ss", "tcp", "none"))
        assertEquals(60, TunnelMtu.overhead("shadowsocks", "tcp", "tls"))
        // QUIC protocols do their own PMTU; no extra transport framing.
        assertEquals(60, TunnelMtu.overhead("hysteria2", "quic", "tls"))
        assertEquals(60, TunnelMtu.overhead("tuic", "quic", "tls"))
        // Plain VLESS TCP has no encryption layer of its own.
        assertEquals(0, TunnelMtu.overhead("vless", "tcp", "none"))
        assertEquals(0, TunnelMtu.overhead("freedom", "tcp", "none"))
    }

    @Test
    fun automaticEstimateSubtractsTheOverheadFromTheNetwork() {
        val tls = MtuTraits("vless", "tcp", "tls")
        assertEquals(
            MtuEstimate(MtuMode.AUTO, 1500, 60, 1440),
            TunnelMtu.estimate(MtuMode.AUTO, AppSettings.DEFAULT_MTU, 1500, tls),
        )
        val ws = MtuTraits("vless", "ws", "tls")
        assertEquals(1432, TunnelMtu.estimate(MtuMode.AUTO, 0, 1500, ws).mtu)
        // Cellular: 1400 - 68.
        assertEquals(1332, TunnelMtu.estimate(MtuMode.AUTO, 0, 1400, ws).mtu)
        assertEquals(1340, TunnelMtu.estimate(MtuMode.AUTO, 0, 1400, tls).mtu)
        // Automatic stays conservative even on a jumbo link: jumbo is an
        // explicit manual choice ([TunnelMtu.AUTO_MAX]).
        assertEquals(1500, TunnelMtu.estimate(MtuMode.AUTO, 0, 9000, tls).mtu)
    }

    @Test
    fun automaticEstimateIsClampedToTheSupportedRange() {
        val ws = MtuTraits("vless", "ws", "tls")
        // 1272 - 68 = 1204 -> 1280.
        assertEquals(1280, TunnelMtu.estimate(MtuMode.AUTO, 0, 1272, ws).mtu)
        assertEquals(1280, TunnelMtu.estimate(MtuMode.AUTO, 0, 1280, ws).mtu)
        val smallLink = TunnelMtu.estimate(MtuMode.AUTO, 0, 1000, ws)
        assertEquals(AppSettings.MTU_MIN, smallLink.mtu)
        assertEquals(1000, smallLink.networkMtu)
    }

    @Test
    fun unknownNetworkUsesTheDefault() {
        val estimate = TunnelMtu.estimate(
            MtuMode.AUTO,
            manualMtu = 1400,
            networkMtu = null,
            traits = MtuTraits("vless", "ws", "tls"),
        )
        assertEquals(AppSettings.DEFAULT_MTU, estimate.mtu)
        assertNull(estimate.networkMtu)
        // A non-positive MTU is "unknown" too, not a clamp to 1280.
        assertEquals(
            AppSettings.DEFAULT_MTU,
            TunnelMtu.estimate(MtuMode.AUTO, 0, 0, 60).mtu,
        )
    }

    @Test
    fun manualModeIgnoresTheNetworkAndTheOverhead() {
        val estimate = TunnelMtu.estimate(
            MtuMode.MANUAL,
            manualMtu = 1360,
            networkMtu = 1300,
            traits = MtuTraits("vless", "ws", "tls"),
        )
        assertEquals(1360, estimate.mtu)
        assertEquals(MtuMode.MANUAL, estimate.mode)

        assertEquals(
            AppSettings.MTU_MIN,
            TunnelMtu.estimate(MtuMode.MANUAL, 100, 1500, 60).mtu,
        )
        assertEquals(
            AppSettings.MTU_MAX,
            TunnelMtu.estimate(MtuMode.MANUAL, 9000, 1500, 60).mtu,
        )
    }

    @Test
    fun manualJumboIsTheExplicitOverrideAboveThePathFormula() {
        // 9000 is the design maximum (§6.1): the manual
        // mode exists precisely to override the path-conservative automatic
        // value, and the native stack follows the MTU the TUN really got.
        assertEquals(9000, TunnelMtu.estimate(MtuMode.MANUAL, 9000, 1500, 60).mtu)
        assertEquals(9000, AppSettings.normalizeMtu(9000))
        // Values above the design maximum still clamp.
        assertEquals(9000, AppSettings.normalizeMtu(9001))
    }

    @Test
    fun networkChangeRestartsOnlyWhenTheMtuMovesMoreThan40Bytes() {
        // Wi-Fi 1500 -> cellular 1400 with WebSocket.
        val wifi = TunnelMtu.estimate(MtuMode.AUTO, 0, 1500, MtuTraits("vless", "ws", "tls"))
        val cellular = TunnelMtu.estimate(MtuMode.AUTO, 0, 1400, MtuTraits("vless", "ws", "tls"))
        assertEquals(1432, wifi.mtu)
        assertEquals(1332, cellular.mtu)
        assertTrue(TunnelMtu.needsRestart(MtuMode.AUTO, wifi.mtu, cellular.mtu))

        // Exactly 40 bytes is not a restart; 41 is.
        assertFalse(TunnelMtu.needsRestart(MtuMode.AUTO, 1400, 1360))
        assertTrue(TunnelMtu.needsRestart(MtuMode.AUTO, 1400, 1359))
        assertFalse(TunnelMtu.needsRestart(MtuMode.AUTO, 1400, 1440))
        assertTrue(TunnelMtu.needsRestart(MtuMode.AUTO, 1400, 1441))
        // Manual override never restarts on its own.
        assertFalse(TunnelMtu.needsRestart(MtuMode.MANUAL, 1400, 1280))
    }

    @Test
    fun traitsAreReadFromTheOutboundRecord() {
        val ws = JSONObject(
            """{"protocol":"vless","streamSettings":{"network":"ws","security":"tls"}}""",
        )
        assertEquals(MtuTraits("vless", "ws", "tls"), MtuTraits.of(ws))
        assertEquals(68, MtuTraits.of(ws).overhead)

        // Missing streamSettings default to plain TCP without TLS.
        val plain = JSONObject("""{"protocol":"trojan"}""")
        assertEquals(MtuTraits("trojan", "tcp", "none"), MtuTraits.of(plain))

        // An explicit protocol argument wins over the record, for the case
        // where the subscription entry carries a normalized protocol name.
        assertEquals(
            "shadowsocks",
            MtuTraits.of(null, "Shadowsocks").protocol,
        )
    }

    @Test
    fun linkSelectionPrefersWifiAndSkipsTheTunnel() {
        val candidates = listOf(
            // The VPN TUN is the default network while connected and must be
            // ignored: its MTU is what is being computed here.
            LinkCandidate(mtu = 1500, transport = LinkTransport.WIFI, vpn = true),
            LinkCandidate(mtu = 1400, transport = LinkTransport.CELLULAR),
            LinkCandidate(mtu = 1500, transport = LinkTransport.WIFI),
            LinkCandidate(mtu = null, transport = LinkTransport.ETHERNET),
        )
        assertEquals(1500, NetworkMtu.selectMtu(candidates))
        assertEquals(
            1400,
            NetworkMtu.selectMtu(candidates.filterNot { it.transport == LinkTransport.WIFI }),
        )
        // No usable link (airplane mode) means "unknown", not a guess.
        assertNull(NetworkMtu.selectMtu(emptyList()))
        assertNull(
            NetworkMtu.selectMtu(
                listOf(
                    LinkCandidate(
                        mtu = 1500,
                        transport = LinkTransport.WIFI,
                        internet = false,
                    ),
                ),
            ),
        )
    }
}
