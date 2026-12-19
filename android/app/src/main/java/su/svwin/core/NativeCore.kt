package su.svwin.core

import android.content.Context
import android.net.VpnService

/**
 * JNI bridge to the Rust core (`contracts/jni.md`).
 *
 * The native library is loaded once per process. Callers must handle
 * [UnsatisfiedLinkError] (for example on an ABI that has no `.so` shipped).
 */
object NativeCore {
    init {
        System.loadLibrary("svwin_jni")
    }

    external fun version(): String

    /**
     * Returns the Rust core's in-memory diagnostics log, oldest first: the
     * last info/warn/error lines with secrets already masked (HWID, UUID,
     * URL tokens, credentials). Empty until the core logged something.
     *
     * Like [version], a missing symbol surfaces as [LinkageError]: callers
     * treat that as "diagnostics unavailable", not as a crash.
     */
    external fun dumpLogs(): String

    /**
     * Initializes the native TLS certificate verifier with the Android
     * application [context]. Must run before the first TLS connection from the
     * core; repeated calls are no-ops. Only available on Android builds.
     */
    external fun initPlatformTls(context: Context)

    /**
     * Starts the VPN core on a TUN [fd] owned by [protector].
     *
     * The native side pins [protector] with a global reference and calls
     * `protect(int)` on every outbound socket before it connects, so the
     * tunnel's own traffic does not loop back into the TUN. Passing `null`
     * disables protection (host runs only). The reference is released by
     * [stop].
     *
     * Returns a non-zero handle, or `0` when the native side reported an error
     * (the native side also throws a Java exception in that case).
     */
    external fun startVpn(fd: Int, configJson: String, protector: VpnService?): Long

    /** Stops the instance. Idempotent for unknown or already stopped handles. */
    external fun stop(handle: Long)

    /** Returns the stats JSON `{rx_bytes, tx_bytes, uptime_ms, active_connections}`. */
    external fun stats(handle: Long): String

    /**
     * Network-change fast path (): the physical IP changed (Wi-Fi <->
     * LTE); reopens pooled physical sockets under the live tunnel —
     * preconnect/mux/XHTTP pools are dropped, live QUIC endpoints get a
     * fresh UDP socket and migrate — without restarting the TUN, the
     * stack or the VpnService. TLS resumption and VLESS-Encryption
     * tickets survive, so the next dial pays at most a resumed
     * handshake.
     *
     * [networkMtu] is the new link MTU (0 = unknown), recorded in the
     * report; it does not resize the live TUN.
     *
     * Returns JSON `{ok, elapsed_ms, tunnels_dropped, pools_cleared,
     * quic_sockets_rebound, quic_rebind_failures, network_mtu, rebinds}`.
     *
     * @throws IllegalStateException when [handle] is not running: the
     * caller must fall back to a full tunnel restart.
     * @throws LinkageError when the shipped `.so` predates this symbol:
     * same fallback.
     */
    external fun rebind(handle: Long, networkMtu: Int): String

    /**
     * Measures TCP connect latency to [host]:[port] with [timeoutMs], in
     * milliseconds.
     *
     * Returns a non-negative RTT on success and a negative value when the
     * server did not answer. Blocking network call: run it off the main thread.
     *
     * The symbol is provided by the native core
     * (`contracts/jni.md`, `svwin-jni`). When the shipped `.so` predates it,
     * the call throws [UnsatisfiedLinkError] (a [LinkageError]): callers must
     * treat that as "ping unavailable", not as a crash.
     */
    external fun ping(host: String, port: Int, timeoutMs: Long): Long

    /**
     * Measures both a TCP connect to [host]:[port] and a realistic first-byte
     * latency through the actual outbound in [outboundJson] (VLESS/TLS/REALITY
     * handshake, VLESS header, HTTP `GET /generate_204`), with [timeoutMs].
     *
     * Returns JSON `{"tcp_ms": Long, "real_ms": Long, "error": String?,
     * "error_kind": String?}`; `-1` marks a failed probe. The TCP baseline is
     * measured even when the outbound cannot be built (WireGuard, ...).
     * Blocking network call: run it off the main thread. Like [ping], a
     * missing symbol surfaces as [LinkageError].
     */
    external fun pingReal(outboundJson: String, host: String, port: Int, timeoutMs: Long): String

    /**
     * Probes whether [outboundJson] can reach the IPv6 (or IPv4) literal
     * [host]:[port] with a plain HTTP request, within [timeoutMs].
     *
     * Returns JSON `{"ok": Boolean, "ms": Long, "error": String?}`; `ms` is
     * `-1` when the probe failed. Used for the per-server IPv6 capability
     * check: the target is reached through the outbound, so it measures the
     * server's egress and not the device's IPv6 connectivity.
     *
     * Blocking network call: run it off the main thread. A missing symbol
     * surfaces as [LinkageError], like [ping].
     */
    external fun probeIpv6(outboundJson: String, host: String, port: Int, timeoutMs: Long): String

    /**
     * Measures download throughput through the outbound in [outboundJson]:
     * opens the proxied stream to the neutral speed endpoint, downloads
     * [bytes] and reports megabits per second over the whole probe.
     *
     * Returns JSON `{"mbps": Double, "bytes": Long, "elapsed_ms": Long,
     * "error": String?, "error_kind": String?}`; `mbps` is `-1` when no
     * measurement was possible. [bytes] `<= 0` selects the default size
     * (512 KiB). Blocking network call: run it off the main thread. A
     * missing symbol surfaces as [LinkageError], like [ping].
     */
    external fun speedProbe(outboundJson: String, bytes: Int, timeoutMs: Long): String

    /**
     * Batch variant of [speedProbe]: [candidatesJson] is a JSON array of
     * `{"tag": String, "outbound": <raw outbound object>}` entries; at
     * most three probes run in parallel. Returns a JSON array in
     * candidate order with one `{"tag", "mbps", ...}` report per
     * candidate (`[]` for a non-array document). Blocking network call:
     * run it off the main thread.
     */
    external fun speedProbeBatch(candidatesJson: String, bytes: Int, timeoutMs: Long): String

    /**
     * One Thompson-sampling decision of full auto mode over the persisted
     * bandit [stateJson]: [keysJson] is the JSON array of server keys,
     * [count] the number of ranked keys wanted, [seed] the sampler seed.
     *
     * Returns JSON `{"state": String, "order": [String], "cold": Boolean}`:
     * the updated state to persist, the sampled keys best-first and whether
     * the posterior is still too cold to beat the ping/speed ranking.
     * A server cooling down after a live failure is skipped while another
     * one is ready; when all of them cool, one is still returned.
     * Corrupt input never throws: it starts a cold selector.
     */
    external fun banditRank(stateJson: String, keysJson: String, count: Int, seed: Long): String

    /**
     * Records one finished attempt into the bandit [stateJson] and returns
     * the updated state document. [mbps] and [rttMs] are negative when the
     * attempt was not measured.
     *
     * A failure is a live failure of the server: the posterior drops and the
     * arm enters the bounded cooldown. A success clears it; an unmeasured
     * success adds no outcome.
     */
    external fun banditRecord(
        stateJson: String,
        key: String,
        success: Boolean,
        mbps: Double,
        rttMs: Double,
    ): String

    /**
     * Deterministic preference order of the failover candidates over the
     * persisted bandit [stateJson]: [keysJson] is the JSON array of server
     * keys and [nowSecs] the unix time of the decision.
     *
     * Returns JSON `{"order": [String], "cold": Boolean}`: the keys best
     * first (a server cooling down after a failure goes last, but a fully
     * cooling list still returns every key) and whether the posterior is
     * still too cold to trust. Corrupt input never throws.
     */
    external fun banditPreferred(stateJson: String, keysJson: String, nowSecs: Long): String

    /**
     * Fetches and parses a subscription URL; returns `subscription-loaded-v1` JSON
     * (`contracts/jni.md`).
     *
     * Blocking network call: invoke it from [kotlinx.coroutines.Dispatchers.IO]
     * (or another background thread outside the tokio runtime).
     *
     * @throws IllegalArgumentException for invalid URL/identity or an unparseable subscription.
     * @throws IllegalStateException for HTTP, network, size-limit or runtime failures.
     */
    external fun loadSubscription(url: String, identityJson: String): String

    /**
     * Parses an offline subscription body; returns `subscription-loaded-v1` JSON.
     *
     * [bodyBase64] is base64 of the raw body, [headersJson] a JSON object of
     * meta headers (`""` for none).
     *
     * @throws IllegalArgumentException for invalid base64/headers/identity or payload.
     */
    external fun parseSubscription(
        bodyBase64: String,
        headersJson: String,
        identityJson: String,
    ): String
}
