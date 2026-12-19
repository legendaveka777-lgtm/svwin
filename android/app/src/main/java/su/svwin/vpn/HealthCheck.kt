package su.svwin.vpn

import android.os.SystemClock
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import su.svwin.data.HostPort
import su.svwin.data.OutboundEndpoint
import su.svwin.data.ServerOrder
import su.svwin.data.ServerWhitelist
import su.svwin.data.SubscriptionOutbound
import su.svwin.core.NativeCore

/**
 * One candidate server of the failover plan, with its ready-to-use
 * `config-v1` JSON (the same document [su.svwin.config.ConfigJson] builds for
 * a subscription outbound).
 */
data class HealthServer(
    val tag: String,
    val name: String?,
    val config: String,
) {
    /** Name shown in notifications and the diagnostics card. */
    val displayName: String
        get() = name?.takeIf { it.isNotBlank() } ?: tag

    fun toJson(): JSONObject = JSONObject()
        .put("tag", tag)
        .put("name", name ?: JSONObject.NULL)
        .put("config", config)

    companion object {
        /** Serializes the ordered plan for the service intent. */
        fun encode(servers: List<HealthServer>): String {
            val array = JSONArray()
            servers.forEach { array.put(it.toJson()) }
            return array.toString()
        }

        /**
         * Parses a plan; malformed entries are skipped instead of failing the
         * whole connection, and an unparseable payload is an empty plan.
         */
        fun decode(raw: String?): List<HealthServer> {
            if (raw.isNullOrBlank()) return emptyList()
            val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            return buildList {
                for (index in 0 until array.length()) {
                    val entry = array.optJSONObject(index) ?: continue
                    fromJson(entry)?.let(::add)
                }
            }
        }

        private fun fromJson(json: JSONObject): HealthServer? {
            val tag = json.optString("tag").takeIf { it.isNotEmpty() } ?: return null
            val config = json.optString("config").takeIf { it.isNotEmpty() } ?: return null
            val name = if (json.has("name") && !json.isNull("name")) {
                json.optString("name").takeIf { it.isNotBlank() }
            } else {
                null
            }
            return HealthServer(tag = tag, name = name, config = config)
        }
    }
}

/** Result of one end-to-end connectivity probe. */
data class ProbeResult(
    val ok: Boolean,
    val latencyMs: Long,
    val detail: String,
    /**
     * True when the answer came back through the tunnel itself; false when
     * only the proxy outbound could be proven (the local path stayed
     * unverified).
     */
    val endToEnd: Boolean = true,
) {
    companion object {
        fun ok(latencyMs: Long, detail: String, endToEnd: Boolean = true): ProbeResult =
            ProbeResult(ok = true, latencyMs = latencyMs, detail = detail, endToEnd = endToEnd)

        fun failed(latencyMs: Long, detail: String): ProbeResult =
            ProbeResult(ok = false, latencyMs = latencyMs, detail = detail)
    }
}

/** Proves that traffic can actually leave through the current tunnel. */
fun interface TunnelProbe {
    suspend fun probe(server: HealthServer): ProbeResult
}

/**
 * Two-stage probe of a running tunnel.
 *
 * 1. **Endpoint**: a TCP connection to the proxy's own `host:port`, with the
 *    socket protected (outside the tunnel). This is the exact failure seen in
 *    the field: the selected server's endpoint answers nothing, so every SYN
 *    sits in `SYN_SENT` and nothing loads.
 * 2. **Through the tunnel**: a plain, *unprotected* socket to
 *    `1.1.1.1:443` (the app is routed into its own TUN), TLS handshake and an
 *    HTTP `GET /`. It only answers when the smoltcp stack, the relay and the
 *    outbound all carry traffic to the target. The address is a literal on
 *    purpose: DNS inside the tunnel is answered by our own resolver and says
 *    nothing about the proxy, while a literal isolates the data path. The
 *    certificate of 1.1.1.1 carries the IP SAN, so hostname verification
 *    still runs.
 *
 * Both stages must pass; either failure names its stage in [ProbeResult.detail].
 */
class ConnectionProbe(
    private val protect: (Socket) -> Boolean,
    private val httpsHost: String = HTTPS_HOST,
    private val httpsPort: Int = HTTPS_PORT,
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS,
) : TunnelProbe {

    override suspend fun probe(server: HealthServer): ProbeResult =
        withContext(Dispatchers.IO) {
            val parts = mutableListOf<String>()
            val endpoint = endpointOf(server.config)
            if (endpoint != null && endpoint.port > 0) {
                val tcp = tcpToEndpoint(endpoint)
                if (!tcp.ok) return@withContext tcp
                parts += tcp.detail
            }
            val tunnel = tunnelWithRetry()
            if (tunnel.ok) {
                return@withContext tunnel.copy(detail = (parts + tunnel.detail).joinToString("; "))
            }
            // The outbound itself is the second opinion: on some Android
            // builds the VPN app's own sockets do not get their SYN-ACK back
            // from their own TUN, and that must not turn a live proxy into
            // "no server answered". A dead server fails both.
            val outbound = outboundProbe(server, endpoint)
            val all = (parts + tunnel.detail + outbound.detail).joinToString("; ")
            if (outbound.ok) {
                outbound.copy(endToEnd = false, detail = all)
            } else {
                tunnel.copy(detail = all)
            }
        }

    /** The through-tunnel stage, retried once: a lost SYN-ACK is not a dead server. */
    private suspend fun tunnelWithRetry(): ProbeResult {
        val first = httpsThroughTunnel()
        if (first.ok) return first
        delay(TUNNEL_RETRY_DELAY_MS)
        val second = httpsThroughTunnel()
        return if (second.ok) {
            second
        } else {
            first.copy(detail = "${first.detail}; retry: ${second.detail}")
        }
    }

    /**
     * Proves the proxy carries real traffic through a protected socket: the
     * native dual probe does TCP to the endpoint, the full outbound handshake
     * and an HTTP `GET /generate_204` on the far side. It does not exercise
     * the TUN, so it is only used when the tunnel probe could not answer.
     */
    private fun outboundProbe(server: HealthServer, endpoint: HostPort?): ProbeResult {
        if (endpoint == null || endpoint.port <= 0) {
            return ProbeResult.failed(0, "outbound: no endpoint")
        }
        val outbound = outboundJsonOf(server.config)
            ?: return ProbeResult.failed(0, "outbound: no outbound record")
        val raw = try {
            NativeCore.pingReal(outbound, endpoint.host, endpoint.port, OUTBOUND_PROBE_TIMEOUT_MS)
        } catch (error: RuntimeException) {
            return ProbeResult.failed(0, "outbound: ${error.message ?: error.javaClass.simpleName}")
        } catch (error: LinkageError) {
            return ProbeResult.failed(0, "outbound: native unavailable")
        }
        val report = parseOutboundReport(raw)
            ?: return ProbeResult.failed(0, "outbound: invalid report")
        return if (report.realMs >= 0) {
            ProbeResult.ok(
                report.realMs,
                "outbound ${endpoint.host}:${endpoint.port}: ${report.realMs}ms",
            )
        } else {
            ProbeResult.failed(0, "outbound: ${report.error ?: "no answer"}")
        }
    }

    /** Stage 1: the proxy endpoint must accept TCP on the underlying network. */
    private fun tcpToEndpoint(endpoint: HostPort): ProbeResult {
        val started = SystemClock.elapsedRealtime()
        fun elapsed(): Long = SystemClock.elapsedRealtime() - started
        val label = "endpoint ${endpoint.host}:${endpoint.port}"
        return try {
            Socket().use { socket ->
                if (!protect(socket)) {
                    // Without protection the check would loop into our own TUN
                    // and prove nothing; skip it rather than fail the server.
                    return ProbeResult.ok(elapsed(), "$label: not protected, skipped")
                }
                socket.connect(
                    InetSocketAddress(endpoint.host, endpoint.port),
                    connectTimeoutMs,
                )
                ProbeResult.ok(elapsed(), "$label: tcp ok from ${socket.localAddress}")
            }
        } catch (error: IOException) {
            ProbeResult.failed(elapsed(), "$label: ${error.describe()}")
        } catch (error: SecurityException) {
            ProbeResult.failed(elapsed(), "$label: ${error.message ?: "blocked"}")
        }
    }

    /** Stage 2: an HTTPS request must come back through the tunnel. */
    private fun httpsThroughTunnel(): ProbeResult {
        val started = SystemClock.elapsedRealtime()
        fun elapsed(): Long = SystemClock.elapsedRealtime() - started
        val label = "tunnel https://$httpsHost/"
        return try {
            Socket().use { raw ->
                raw.connect(InetSocketAddress(httpsHost, httpsPort), connectTimeoutMs)
                raw.soTimeout = readTimeoutMs
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val ssl = factory.createSocket(raw, httpsHost, httpsPort, true) as SSLSocket
                ssl.use {
                    val parameters = ssl.sslParameters
                    // 1.1.1.1 is an IP literal: SNI must stay unset (RFC 6066
                    // forbids IP literals), the IP SAN of the certificate is
                    // what endpoint verification checks.
                    if (!isIpLiteral(httpsHost)) {
                        parameters.serverNames = listOf(SNIHostName(httpsHost))
                    }
                    parameters.endpointIdentificationAlgorithm = "HTTPS"
                    ssl.sslParameters = parameters
                    ssl.startHandshake()
                    val request = "GET / HTTP/1.1\r\n" +
                        "Host: $httpsHost\r\n" +
                        "User-Agent: SvWin-health\r\n" +
                        "Connection: close\r\n\r\n"
                    ssl.outputStream.run {
                        write(request.toByteArray())
                        flush()
                    }
                    val statusLine = readStatusLine(ssl.inputStream)
                    if (isHealthyStatus(statusLine)) {
                        ProbeResult.ok(elapsed(), "$label: $statusLine")
                    } else {
                        ProbeResult.failed(elapsed(), "$label: ${statusLine.ifEmpty { "no response" }}")
                    }
                }
            }
        } catch (error: IOException) {
            ProbeResult.failed(elapsed(), "$label: ${error.describe()}")
        } catch (error: SecurityException) {
            ProbeResult.failed(elapsed(), "$label: ${error.message ?: "blocked"}")
        }
    }
}

/** Endpoint of the first outbound in a `config-v1` document, when it has one. */
internal fun endpointOf(config: String): HostPort? = runCatching {
    val outbound = JSONObject(config).optJSONArray("outbounds")?.optJSONObject(0)
    OutboundEndpoint.hostPort(outbound)
}.getOrNull()

/** First outbound record of a `config-v1` document as JSON text, when present. */
internal fun outboundJsonOf(config: String): String? = runCatching {
    JSONObject(config).optJSONArray("outbounds")?.optJSONObject(0)?.toString()
}.getOrNull()

/** Parsed `{real_ms, error}` report of the native outbound probe. */
internal data class OutboundReport(val realMs: Long, val error: String?)

/**
 * Parses the report of `NativeCore.pingReal`; `null` when it is not JSON.
 *
 * [JSONException] extends [Exception] directly, not [RuntimeException], so the
 * old inline parse let a malformed native report escape the health coroutine
 * and crash the process instead of just failing the probe.
 */
internal fun parseOutboundReport(report: String): OutboundReport? = try {
    val json = JSONObject(report)
    OutboundReport(
        realMs = json.optLong("real_ms", -1),
        error = json.optString("error").takeIf { it.isNotEmpty() && it != "null" },
    )
} catch (_: JSONException) {
    null
}

/** Whether [host] is an IPv4/IPv6 literal rather than a DNS name. */
internal fun isIpLiteral(host: String): Boolean =
    host.contains(':') || (host.isNotEmpty() && host.all { it.isDigit() || it == '.' })

/** Reads one CRLF-terminated HTTP status line, capped at [limit] characters. */
internal fun readStatusLine(input: InputStream, limit: Int = MAX_STATUS_LINE): String {
    val line = StringBuilder()
    while (line.length < limit) {
        val byte = input.read()
        if (byte < 0) break
        val char = byte.toChar()
        if (char == '\r') continue
        if (char == '\n') break
        line.append(char)
    }
    return line.toString()
}

/** `HTTP/1.1 204 No Content` -> true for 2xx/3xx answers. */
internal fun isHealthyStatus(statusLine: String): Boolean {
    val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: return false
    return code in 200..399
}

/** One-line, bounded description of an I/O failure (never a full stack trace). */
private fun IOException.describe(): String {
    val message = message?.takeIf { it.isNotBlank() }
    return if (message != null) "$message" else javaClass.simpleName
}

/**
 * Round-robin over the failover plan with a hard per-cycle attempt budget.
 *
 * The cursor survives cycles: after a failed cycle the next one starts after
 * the last tried server, after a success it starts after the working one, so a
 * dead server is not retried first every time.
 */
class ServerRotation(
    private val servers: List<HealthServer>,
    maxAttempts: Int = MAX_ATTEMPTS,
) {
    init {
        require(servers.isNotEmpty()) { "rotation needs at least one server" }
    }

    /** Attempt budget of this rotation, capped by the number of servers. */
    val attemptsPerCycle: Int = minOf(maxAttempts.coerceAtLeast(1), servers.size)

    /** Index of the first server the next cycle tries. */
    var cursor: Int = 0
        private set

    /** Servers of the cycle that starts now, in attempt order. */
    fun plan(): List<HealthServer> =
        List(attemptsPerCycle) { attempt -> servers[(cursor + attempt) % servers.size] }

    /** Records that attempt [attempt] (0-based) answered. */
    fun onSuccess(attempt: Int) {
        cursor = (cursor + attempt + 1) % servers.size
    }

    /**
     * Records that the live server [server] stopped answering: the next cycle
     * starts after it, so a detected failure is not retried first.
     */
    fun onConnectionLost(server: HealthServer) {
        val index = servers.indexOfFirst { it.tag == server.tag }
        if (index >= 0) cursor = (index + 1) % servers.size
    }

    /** Records that every attempt of the current cycle failed. */
    fun onExhausted() {
        cursor = (cursor + attemptsPerCycle) % servers.size
    }
}

/** Outcome of one health-check cycle. */
sealed interface HealthOutcome {
    /** A server answered; the rotation now continues after it. */
    data class Connected(
        val server: HealthServer,
        val attempt: Int,
        val latencyMs: Long,
        /** False when only the outbound was proven, not the through-tunnel path. */
        val endToEnd: Boolean = true,
    ) : HealthOutcome

    /** Every attempt of the cycle failed. */
    data class Exhausted(val attempts: Int) : HealthOutcome
}

/**
 * One pass over a [ServerRotation]: the service asks each server in
 * [attempts] order and reports back with [onSuccess] or [onExhausted].
 * Pure logic so the failover transitions are unit-tested without a device.
 */
class HealthCycle(private val rotation: ServerRotation) {
    val attempts: List<HealthServer> = rotation.plan()

    fun onSuccess(attempt: Int, latencyMs: Long, endToEnd: Boolean = true): HealthOutcome {
        rotation.onSuccess(attempt)
        return HealthOutcome.Connected(attempts[attempt], attempt + 1, latencyMs, endToEnd)
    }

    fun onExhausted(): HealthOutcome {
        rotation.onExhausted()
        return HealthOutcome.Exhausted(attempts.size)
    }
}

/** Maximum servers tried in one cycle before giving up. */
const val MAX_ATTEMPTS: Int = 3
/** Maximum servers carried in one failover plan (intent size stays bounded). */
const val MAX_FAILOVER_SERVERS: Int = 64

/**
 * Ordered failover candidates: [selected] first, then every other server of
 * the subscription that has a raw outbound record, capped at [max].
 */
fun failoverCandidates(
    selected: SubscriptionOutbound,
    all: List<SubscriptionOutbound>,
    max: Int = MAX_FAILOVER_SERVERS,
): List<SubscriptionOutbound> = buildList {
    add(selected)
    all.forEach { outbound ->
        if (outbound.tag != selected.tag && outbound.raw != null) add(outbound)
    }
}.take(max)

/**
 * Failover plan order with whitelist servers last: [candidates] first
 * element (the selected server) stays first, then the normal servers, then
 * the whitelist ones. Within each group [ServerOrder.PING] sorts by
 * [pingMsFor] (unmeasured last) and [ServerOrder.LIST] keeps the order;
 * [banditOrder] (a full preference permutation, cooling servers last) then
 * reorders each group stably, so a whitelist server can never be lifted
 * above a normal one and the ping order stays the tie-break.
 *
 * A provider puts hard limits on its whitelist servers, so they must not be
 * reached by the failover rotation while a normal server is still untried.
 * With no markers the order is exactly the old one.
 */
fun orderFailoverPlan(
    candidates: List<SubscriptionOutbound>,
    order: ServerOrder,
    whitelistMarkers: List<String>,
    banditOrder: List<String> = emptyList(),
    pingMsFor: (SubscriptionOutbound) -> Long?,
): List<SubscriptionOutbound> {
    if (candidates.size <= 1) return candidates
    val selected = candidates.first()
    val rest = candidates.drop(1)
    val normal: List<SubscriptionOutbound>
    val whitelist: List<SubscriptionOutbound>
    if (whitelistMarkers.isEmpty()) {
        normal = rest
        whitelist = emptyList()
    } else {
        normal = rest.filter { !ServerWhitelist.matches(it, whitelistMarkers) }
        whitelist = rest.filter { ServerWhitelist.matches(it, whitelistMarkers) }
    }
    val position = if (banditOrder.isEmpty()) {
        emptyMap()
    } else {
        banditOrder.withIndex().associate { (index, tag) -> tag to index }
    }
    fun ranked(servers: List<SubscriptionOutbound>): List<SubscriptionOutbound> {
        val base = if (order == ServerOrder.PING) {
            servers.sortedBy { pingMsFor(it) ?: Long.MAX_VALUE }
        } else {
            servers
        }
        if (position.isEmpty()) return base
        // Stable: equal (or unknown) bandit positions keep the ping/list order.
        return base.sortedBy { position[it.tag] ?: Int.MAX_VALUE }
    }
    return listOf(selected) + ranked(normal) + ranked(whitelist)
}

/** Stable public target of the through-tunnel stage (IP SAN in its certificate). */
const val HTTPS_HOST: String = "1.1.1.1"
const val HTTPS_PORT: Int = 443
const val CONNECT_TIMEOUT_MS: Int = 5_000
const val READ_TIMEOUT_MS: Int = 5_000
/** Pause before the one retry of the through-tunnel stage. */
const val TUNNEL_RETRY_DELAY_MS: Long = 500
/** Timeout of the outbound fallback probe (same budget as the ping UI). */
const val OUTBOUND_PROBE_TIMEOUT_MS: Long = 5_000
/** Longest accepted HTTP status line. */
const val MAX_STATUS_LINE: Int = 256
