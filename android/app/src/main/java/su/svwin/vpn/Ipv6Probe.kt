package su.svwin.vpn

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import su.svwin.core.NativeCore
import su.svwin.data.HostPort
import su.svwin.data.Ipv6Capability
import su.svwin.data.Ipv6CapabilityCache
import su.svwin.data.SettingsRepository

/** Outcome of one IPv6-egress probe through a server. */
data class Ipv6ProbeResult(
    val ok: Boolean,
    /** Time until the IPv6 target answered; `0` when nothing was measured. */
    val latencyMs: Long,
    /** Bounded reason for a failure, empty on success. */
    val detail: String,
) {
    companion object {
        fun ok(latencyMs: Long): Ipv6ProbeResult =
            Ipv6ProbeResult(ok = true, latencyMs = latencyMs, detail = "")

        fun failed(latencyMs: Long, detail: String): Ipv6ProbeResult =
            Ipv6ProbeResult(ok = false, latencyMs = latencyMs, detail = detail)
    }
}

/** Proves whether the selected server can carry IPv6 traffic. */
fun interface Ipv6Probe {
    suspend fun probe(server: HealthServer): Ipv6ProbeResult
}

/**
 * IPv6-egress probe that runs through the server's outbound, not through the
 * TUN's IPv6 address.
 *
 * That is deliberate: the tunnel is IPv4-only exactly when the capability is
 * unknown, so there is no IPv6 source address to probe from. Opening the
 * server's outbound and asking it to reach an IPv6 literal tests the part that
 * actually varies per server (its IPv6 egress), without touching the TUN
 * addressing that is already established.
 *
 * The target is a well-known IPv6 literal on port 80: a plain HTTP request
 * gets a real answer byte back, while a bare TCP connect to 443 would only
 * prove that the proxy accepted the request header (VLESS does not
 * acknowledge the target connection). Any HTTP status line counts as success.
 */
class NativeIpv6Probe(
    private val timeoutMs: Long = IPV6_PROBE_TIMEOUT_MS,
    private val targetHost: String = IPV6_PROBE_HOST,
    private val targetPort: Int = IPV6_PROBE_PORT,
    private val call: (outboundJson: String, host: String, port: Int, timeoutMs: Long) -> String =
        { outboundJson, host, port, timeout ->
            NativeCore.probeIpv6(outboundJson, host, port, timeout)
        },
) : Ipv6Probe {

    override suspend fun probe(server: HealthServer): Ipv6ProbeResult = withContext(Dispatchers.IO) {
        val outbound = outboundJsonOf(server.config)
            ?: return@withContext Ipv6ProbeResult.failed(0, "no outbound record")
        val report = try {
            call(outbound, targetHost, targetPort, timeoutMs)
        } catch (error: RuntimeException) {
            return@withContext Ipv6ProbeResult.failed(
                0,
                error.message ?: error.javaClass.simpleName,
            )
        } catch (error: LinkageError) {
            // The shipped .so predates the probe: capability unknown, never a crash.
            return@withContext Ipv6ProbeResult.failed(0, "native probe unavailable")
        }
        parseIpv6ProbeReport(report)
    }
}

/** Parses the `{ok, ms, error}` report of `NativeCore.probeIpv6`. */
internal fun parseIpv6ProbeReport(report: String): Ipv6ProbeResult = try {
    val json = JSONObject(report)
    val ok = json.optBoolean("ok", false)
    val latencyMs = json.optLong("ms", 0L).coerceAtLeast(0L)
    val error = json.optString("error")
        .takeIf { it.isNotEmpty() && it != "null" }
    if (ok) {
        Ipv6ProbeResult.ok(latencyMs)
    } else {
        Ipv6ProbeResult.failed(latencyMs, error ?: "no answer")
    }
} catch (error: JSONException) {
    Ipv6ProbeResult.failed(0, "invalid probe report")
}

/**
 * Runs IPv6 probes in the background and hands each result to [onResult].
 *
 * [request] never suspends and never waits for the probe: the connection path
 * (health check, "connected" status) is untouched by a slow or dead IPv6
 * target. At most one probe per server endpoint is in flight for the whole
 * process, so failover attempts and a tunnel restart do not stack up.
 */
class Ipv6ProbeCoordinator(
    private val scope: CoroutineScope,
    private val probe: Ipv6Probe,
    private val onResult: suspend (HealthServer, Ipv6ProbeResult, Boolean) -> Unit,
) {
    /**
     * True once the connection session that created this coordinator is gone
     * (stop/restart). A probe of that session may still finish - the native
     * call cannot be interrupted - but its result must not be counted into the
     * next session. It is still written to the endpoint-keyed cache: a
     * measurement of the endpoint stays valid across sessions.
     */
    @Volatile
    private var closed = false

    /** Schedules a probe of [server]; a no-op while one is already running. */
    fun request(server: HealthServer) {
        if (closed) return
        val key = endpointOf(server.config)?.let(Ipv6CapabilityCache::key) ?: server.tag
        // One probe per endpoint for the whole process: a restart replaces the
        // coordinator, not the endpoint, so the probe already in flight is
        // still the answer to the new request too. The token identifies this
        // request: a finished probe may only release its own entry, never the
        // entry of a newer probe of the same endpoint.
        val token = Any()
        synchronized(inFlight) {
            if (key in inFlight) return
            inFlight[key] = token
        }
        val job = try {
            scope.launch {
                try {
                    val result = probe.probe(server)
                    onResult(server, result, !closed)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Probing is best effort: a failure only leaves the cache as it
                    // was, and the connection must never be affected.
                }
            }
        } catch (error: Throwable) {
            release(key, token)
            throw error
        }
        // A launch on an already-cancelled scope returns a cancelled job and
        // never runs the block, so cleanup inside the coroutine would never
        // happen and the endpoint would stay in the process-wide set forever.
        // Completion covers that case too; the token keeps it from removing a
        // newer probe's entry.
        job.invokeOnCompletion { release(key, token) }
    }

    private fun release(key: String, token: Any) {
        synchronized(inFlight) {
            if (inFlight[key] === token) inFlight.remove(key)
        }
    }

    /**
     * Ends the session: this coordinator starts no new probes and publishes no
     * session counters any more; one already in flight still fills the cache.
     */
    fun close() {
        closed = true
    }

    private companion object {
        /** Endpoints with a probe in flight, shared by every coordinator. */
        val inFlight = mutableMapOf<String, Any>()
    }
}

/** Records one probe result in the cache and the diagnostics counters. */
suspend fun recordIpv6Probe(
    repository: SettingsRepository,
    server: HealthServer,
    result: Ipv6ProbeResult,
    nowMs: Long = System.currentTimeMillis(),
    countInSession: Boolean = true,
) {
    val endpoint: HostPort? = endpointOf(server.config)
    if (endpoint != null) {
        try {
            repository.recordIpv6Capability(
                Ipv6CapabilityCache.key(endpoint),
                Ipv6Capability(ok = result.ok, checkedAtMs = nowMs),
            )
        } catch (error: IOException) {
            HealthLog.event("ipv6-cache-failed", server = server.tag, error = error.message)
        }
    }
    HealthLog.event(
        "ipv6-probe",
        server = server.tag,
        latencyMs = result.latencyMs,
        error = result.detail.takeIf { !result.ok },
    )
    if (!countInSession) return
    VpnState.health.update { state ->
        state.copy(
            ipv6Probes = state.ipv6Probes + 1,
            ipv6Ok = state.ipv6Ok + if (result.ok) 1 else 0,
        )
    }
}

/** Well-known IPv6 literal used as the probe target (Cloudflare DNS). */
const val IPV6_PROBE_HOST: String = "2606:4700:4700::1111"
const val IPV6_PROBE_PORT: Int = 80

/** Probe budget: short enough to finish while the health check runs. */
const val IPV6_PROBE_TIMEOUT_MS: Long = 1_200L
