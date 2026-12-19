package su.svwin.vpn

import kotlin.math.abs
import org.json.JSONObject
import su.svwin.data.AppSettings
import su.svwin.data.MtuMode

/**
 * Transport and security traits of one outbound that decide how many bytes the
 * encapsulation adds on top of the IP packet: the TUN MTU must be small enough
 * that the inner packet still fits the path MTU once proxy framing is added.
 *
 * [transport] is the Xray `streamSettings.network` (`tcp` when absent) and
 * [security] its `security` (`none` when absent). QUIC outbounds
 * ([hysteria2], [tuic]) carry their own PMTU discovery, so only [protocol]
 * matters for them.
 */
data class MtuTraits(
    val protocol: String = "",
    val transport: String = "tcp",
    val security: String = "none",
) {
    val overhead: Int get() = TunnelMtu.overhead(protocol, transport, security)

    companion object {
        /** Traits of a normalized Xray outbound record (`contracts/jni.md`). */
        fun of(raw: JSONObject?, protocol: String? = null): MtuTraits {
            val stream = raw?.optJSONObject("streamSettings")
            val name = protocol?.takeIf { it.isNotEmpty() }
                ?: raw?.optString("protocol").orEmpty()
            return MtuTraits(
                protocol = name.lowercase(),
                transport = stream?.optString("network").orEmpty().lowercase()
                    .ifEmpty { "tcp" },
                security = stream?.optString("security").orEmpty().lowercase()
                    .ifEmpty { "none" },
            )
        }
    }
}

/**
 * One MTU decision: the source link MTU ([networkMtu], `null` when the system
 * could not tell), the overhead of the selected outbound and the [mtu] that is
 * actually applied to the TUN and the native stack.
 */
data class MtuEstimate(
    val mode: MtuMode,
    val networkMtu: Int?,
    val overhead: Int,
    val mtu: Int,
)

/**
 * Automatic TUN MTU: `min(AUTO_MAX, networkMtu - overhead)` clamped to
 * [AppSettings.MTU_MIN]..[AppSettings.MTU_MAX]; 1500 when the link MTU is
 * unknown. The manual mode ignores both the network and the overhead and may
 * go up to [AppSettings.MTU_MAX].
 *
 * Automatic stays conservative (≤ [AUTO_MAX] = 1500) even on a jumbo link:
 * the larger interface MTU raises the datagram ceiling every app sees, which
 * is only safe as an explicit choice. Jumbo is a manual mode, where the inner
 * packet size costs one TUN syscall and one stack pass per packet and the
 * outer TCP segments the proxy stream itself; UDP/QUIC apps can over-send
 * there and must be considered by the user.
 *
 * Pure so the table below and the clamping are unit-tested without a device.
 */
object TunnelMtu {

    /** TLS/REALITY record layer and proxy framing of the TCP outbounds. */
    const val TLS_OVERHEAD = 60

    /** TLS (60) plus the WebSocket handshake framing (8). */
    const val WEBSOCKET_OVERHEAD = 68

    /** TLS (60) plus the gRPC message prefix (5). */
    const val GRPC_OVERHEAD = 65

    /** HTTPUpgrade and XHTTP add the same 8 bytes as WebSocket. */
    const val UPGRADE_OVERHEAD = 68

    /** Shadowsocks over plain TCP: only the SOCKS address header. */
    const val SHADOWSOCKS_OVERHEAD = 16

    /** QUIC protocols do their own PMTU discovery; keep the TUN below the path. */
    const val QUIC_OVERHEAD = 60

    /** The tunnel is only rebuilt when the new MTU differs by more than this. */
    const val RESTART_THRESHOLD = 40

    /** MTU used when the active network MTU cannot be read. */
    const val UNKNOWN_NETWORK_MTU = AppSettings.DEFAULT_MTU

    /**
     * Ceiling of the automatic choice. Jumbo MTU is an explicit manual mode:
     * it lifts the datagram ceiling of every app on the device, which is only
     * safe when the user chose it (see the [TunnelMtu] documentation).
     */
    const val AUTO_MAX = 1500

    private val QUIC_PROTOCOLS = setOf("hysteria2", "hy2", "tuic")
    private val UPGRADE_TRANSPORTS = setOf("ws", "httpupgrade", "xhttp", "splithttp")
    private val TLS_SECURITIES = setOf("tls", "reality", "xtls")

    /**
     * Bytes the transport adds to one inner packet.
     *
     * The order matters: QUIC protocols never look at `streamSettings`; a
     * WebSocket/HTTPUpgrade/XHTTP transport always means TLS framing in the
     * Xray ecosystem (68) and gRPC 65, whichever protocol runs inside.
     */
    fun overhead(protocol: String, transport: String, security: String): Int {
        val proto = protocol.lowercase()
        val network = transport.lowercase().ifEmpty { "tcp" }
        val sec = security.lowercase()
        if (proto in QUIC_PROTOCOLS) return QUIC_OVERHEAD
        if (network in UPGRADE_TRANSPORTS) return UPGRADE_OVERHEAD
        if (network == "grpc") return GRPC_OVERHEAD
        if (sec in TLS_SECURITIES) return TLS_OVERHEAD
        return when (proto) {
            // Trojan is TLS by definition; VMess framing is fixed.
            "trojan", "vmess" -> TLS_OVERHEAD
            "shadowsocks", "ss" -> SHADOWSOCKS_OVERHEAD
            // Plain VLESS TCP has no encryption of its own.
            else -> 0
        }
    }

    fun estimate(
        mode: MtuMode,
        manualMtu: Int,
        networkMtu: Int?,
        traits: MtuTraits,
    ): MtuEstimate = estimate(mode, manualMtu, networkMtu, traits.overhead)

    fun estimate(
        mode: MtuMode,
        manualMtu: Int,
        networkMtu: Int?,
        overhead: Int,
    ): MtuEstimate {
        val clamp = { value: Int -> value.coerceIn(AppSettings.MTU_MIN, AppSettings.MTU_MAX) }
        val mtu = when (mode) {
            MtuMode.MANUAL -> clamp(manualMtu)
            MtuMode.AUTO -> {
                val link = networkMtu?.takeIf { it > 0 }
                if (link == null) {
                    AppSettings.DEFAULT_MTU
                } else {
                    clamp(minOf(AUTO_MAX, link - overhead))
                }
            }
        }
        return MtuEstimate(
            mode = mode,
            networkMtu = networkMtu?.takeIf { it > 0 },
            overhead = overhead,
            mtu = mtu,
        )
    }

    /**
     * Whether a connected tunnel must be rebuilt after a network change.
     * Manual MTU is the user's explicit override and never restarts by itself;
     * an automatic change below [RESTART_THRESHOLD] is not worth a reconnect.
     */
    fun needsRestart(mode: MtuMode, currentMtu: Int, nextMtu: Int): Boolean =
        mode == MtuMode.AUTO && abs(nextMtu - currentMtu) > RESTART_THRESHOLD
}

/**
 * What to do on a physical network change (fast path): rebind the
 * live native tunnel in place (pooled sockets reopened, QUIC migrates,
 * TLS/VLESS tickets survive, TUN and stack untouched), or fall back to
 * the full tunnel restart. Restart is reserved for the two cases a
 * rebind cannot fix: the native rebind itself failed, or the automatic
 * MTU moved by more than [TunnelMtu.RESTART_THRESHOLD] (the live TUN
 * cannot be resized without rebuilding it).
 */
object NetChangePolicy {

    enum class Action {
        /** Keep TUN + stack; only physical sockets were reopened. */
        REBIND_ONLY,

        /** Full restart: new TUN (new MTU) and a fresh native instance. */
        RESTART,
    }

    fun decide(
        mode: MtuMode,
        currentMtu: Int,
        nextMtu: Int,
        rebindOk: Boolean,
    ): Action = when {
        !rebindOk -> Action.RESTART
        TunnelMtu.needsRestart(mode, currentMtu, nextMtu) -> Action.RESTART
        else -> Action.REBIND_ONLY
    }

    /**
     * MTU of a connected tunnel after a network change.
     *
     * An unknown link (`null`: airplane mode, no internet network, only the
     * VPN itself visible) is **not** a 1500-byte link. The 1500 default is the
     * *initial* guess of [TunnelMtu.estimate] for a fresh TUN; applying it to a
     * live tunnel would move the MTU to the default exactly when the device
     * lost its network and rebuild the tunnel for a value no measurement
     * supports - and the next callback with a real link would rebuild it
     * again. Keeping the current MTU is also the conservative choice: it was
     * derived from a real link, while 1500 can exceed the path.
     */
    fun nextMtu(
        mode: MtuMode,
        currentMtu: Int,
        networkMtu: Int?,
        overhead: Int,
    ): Int = if (networkMtu == null) {
        currentMtu
    } else {
        TunnelMtu.estimate(mode, currentMtu, networkMtu, overhead).mtu
    }
}
