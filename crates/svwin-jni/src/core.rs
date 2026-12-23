//! Platform-independent registry behind the JNI surface.
//!
//! Everything in this module runs on the host without a JVM, so the JNI layer
//! ([`crate`]) stays a thin translation of values and exceptions.
//!
//! [`CoreRegistry::start`] assembles the whole tunnel: it duplicates the TUN
//! descriptor (the original stays with `VpnService`), registers it with tokio,
//! starts the smoltcp stack over it and runs the TCP relay session, which
//! routes every accepted flow to one of the configured outbounds.
//! [`CoreRegistry::stop`] tears that down again.

use std::collections::HashMap;
use std::fmt;
use std::net::{IpAddr, SocketAddr};
use std::os::fd::RawFd;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock, PoisonError};
use std::time::{Duration, Instant};

use serde_json::json;
use svwin_core::bandit::{BanditOutcome, FailureClass, ServerBandit};
use svwin_core::outbound::{
    NoopProtector, OutboundError, OutboundFactory, SharedProtector, Target,
};
use svwin_core::ping::{PingError, ping_outbound, ping_tcp, probe_outbound_http, probe_target};
use svwin_core::relay::{RelayError, SessionStats, run_session};
use svwin_core::router::{OutboundSetError, Router, RouterError};
use svwin_core::routing::{GeoData, GeoPreloadHandle, GeoStats};
use svwin_core::speed::{
    DEFAULT_SPEED_BYTES, MAX_SPEED_BYTES, SpeedCancelToken, SpeedError, SpeedMeasurement,
    speed_probe_batch, speed_probe_full_cancellable,
};
use svwin_proto::config::{Config, parse_config, parse_outbound_value};
use svwin_proto::vless::VlessAddress;
use svwin_transport::dns::{
    DnsConfig as ResolverConfig, DnsResolver, DomainPattern, QueryStrategy, Upstream,
    parse_ip_network,
};
use svwin_transport::gso::VnetSupport;
use svwin_transport::stack::{NetStack, ShutdownHandle, StackConfig, StackError, StackStatsHandle};
use svwin_transport::tun::{RawTunFd, TunDevice};
use tokio::runtime::{Handle, Runtime};
use tokio::task::JoinHandle;
use url::Url;

/// The only `api_version` major this build understands (design §2.5).
///
/// Major versions are breaking and there are no minor ones, so the major is
/// the whole number.
pub const SUPPORTED_API_VERSION: u64 = svwin_proto::config::SUPPORTED_API_VERSION as u64;

/// Space kept in front of a packet for headers built by the data plane.
const HEADROOM: usize = 64;
/// Concurrent relayed TCP connections per tunnel.
const MAX_CONNS: usize = 256;
/// How long [`CoreRegistry::stop`] waits for the session task to finish.
const SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(5);

/// Errors returned by [`CoreRegistry`].
#[derive(Debug)]
pub enum CoreError {
    /// The JSON is malformed or does not match `config-v1`.
    InvalidConfig(String),
    /// `api_version` is a major this build does not know.
    UnsupportedApiVersion(u64),
    /// The contract allows one active instance per process.
    AlreadyRunning,
    /// The handle was never issued or was already stopped.
    UnknownHandle(u64),
    /// The data plane could not be started or stopped.
    Transport(String),
    /// The configured outbound could not be built or dialled.
    Outbound(OutboundError),
    /// The configuration has no outbound to route traffic through.
    NoOutbound,
}

impl fmt::Display for CoreError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidConfig(message) => write!(f, "invalid config: {message}"),
            Self::UnsupportedApiVersion(version) => write!(
                f,
                "unsupported api_version {version} (this build supports {SUPPORTED_API_VERSION})"
            ),
            Self::AlreadyRunning => f.write_str("a VPN instance is already running"),
            Self::UnknownHandle(handle) => write!(f, "unknown handle {handle}"),
            Self::Transport(message) => write!(f, "tunnel transport failed: {message}"),
            Self::Outbound(error) => write!(f, "outbound failed: {error}"),
            Self::NoOutbound => f.write_str("config has no outbound to route traffic through"),
        }
    }
}

impl std::error::Error for CoreError {}

impl From<svwin_proto::config::ConfigError> for CoreError {
    fn from(error: svwin_proto::config::ConfigError) -> Self {
        match error {
            svwin_proto::config::ConfigError::UnsupportedApiVersion(version) => {
                Self::UnsupportedApiVersion(version)
            }
            other => Self::InvalidConfig(other.to_string()),
        }
    }
}

impl From<std::io::Error> for CoreError {
    fn from(error: std::io::Error) -> Self {
        Self::Transport(error.to_string())
    }
}

impl From<StackError> for CoreError {
    fn from(error: StackError) -> Self {
        Self::Transport(error.to_string())
    }
}

impl From<OutboundError> for CoreError {
    fn from(error: OutboundError) -> Self {
        Self::Outbound(error)
    }
}

impl From<RouterError> for CoreError {
    fn from(error: RouterError) -> Self {
        match error {
            RouterError::Outbounds(OutboundSetError::Empty) => Self::NoOutbound,
            RouterError::Outbounds(OutboundSetError::NoWorkingOutbounds { skipped, first }) => {
                Self::InvalidConfig(format!(
                    "no working servers ({skipped} skipped): first reason: {first}"
                ))
            }
            RouterError::Outbounds(OutboundSetError::DuplicateTag(tag)) => {
                Self::InvalidConfig(format!("duplicate outbound tag {tag:?}"))
            }
            RouterError::Outbounds(OutboundSetError::Outbound { source, .. }) => {
                Self::Outbound(source)
            }
            RouterError::Rule { rule, message } => {
                Self::InvalidConfig(format!("routing.rules[{rule}]: {message}"))
            }
            RouterError::UnknownOutbound { rule, tag } => Self::InvalidConfig(format!(
                "routing.rules[{rule}]: outbound tag {tag:?} is not defined"
            )),
            RouterError::Geo(error) => Self::InvalidConfig(format!("geo data: {error}")),
        }
    }
}

impl From<RelayError> for CoreError {
    fn from(error: RelayError) -> Self {
        Self::Transport(error.to_string())
    }
}

/// State of one running instance.
struct Instance {
    started: Instant,
    /// Runtime the session task was spawned on; used to await it in `stop`.
    runtime: Handle,
    /// Requests shutdown of the stack (and therefore of the session loop).
    shutdown: ShutdownHandle,
    /// Live counters of the stack, kept after the stack handle moves into
    /// the session task.
    stats: StackStatsHandle,
    /// Live counters of the datagram side of the session (DNS, dropped UDP).
    session_stats: Arc<SessionStats>,
    /// Kept so the last reference is dropped on the `stop` caller (a
    /// JNI-attached thread on Android), not on a tokio worker.
    _protector: SharedProtector,
    /// The `run_session` task.
    join: JoinHandle<Result<(), RelayError>>,
    /// Geo categories loaded when the session started (None without geo
    /// data); kept as the compatibility fallback for `stats` (exports
    /// the live counters of `geo` instead).
    geo_stats: Option<GeoStats>,
    /// Geo data of the session (None without geo data): a clone sharing the
    /// router's category cache, so `stats` reports live counters while the
    /// background preload () is still decoding.
    geo: Option<GeoData>,
    /// Background geo preload handle (); cancelled by `stop`.
    geo_preload: Option<GeoPreloadHandle>,
    /// Router kept for the network-change fast path (): `rebind`
    /// reopens pooled physical state under the live stack instead of
    /// restarting the tunnel.
    router: Arc<Router>,
    /// DNS resolver kept for the same fast path (): a network change
    /// closes its pooled DoH/UDP upstream sockets so the next query
    /// redials on the new path.
    dns: Option<Arc<DnsResolver>>,
    /// Serializes network-change fast paths of this instance ():
    /// overlapping `rebind` calls must not drop the same pools
    /// concurrently or interleave their counter updates.
    rebind_lock: Arc<Mutex<()>>,
    /// Cumulative network-change rebinds and their effect (metrics,
    /// exported through `stats`).
    net_rebinds: AtomicU64,
    last_rebind_ms: AtomicU64,
    rebind_tunnels_dropped: AtomicU64,
    quic_sockets_rebound: AtomicU64,
    quic_rebind_failures: AtomicU64,
}

/// Process-wide set of running instances keyed by handle.
///
/// Handles start at 1 so that `0` can mean "error" on the JNI boundary. The
/// registry is `Send + Sync`; all entry points are thread-safe.
pub struct CoreRegistry {
    next_handle: AtomicU64,
    instances: Mutex<HashMap<u64, Instance>>,
}

/// Unix time in seconds: the clock of the bandit cooldown.
fn now_unix_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |elapsed| elapsed.as_secs())
}

/// Server keys of a JSON array; anything else (or a non-string entry) is
/// dropped, so a malformed document ranks nothing instead of failing.
fn parse_bandit_keys(keys_json: &str) -> Vec<String> {
    serde_json::from_str::<serde_json::Value>(keys_json)
        .ok()
        .and_then(|value| value.as_array().cloned())
        .map(|array| {
            array
                .iter()
                .filter_map(|entry| entry.as_str().map(str::to_owned))
                .collect()
        })
        .unwrap_or_default()
}

impl CoreRegistry {
    /// Creates an empty registry.
    pub fn new() -> Self {
        Self {
            next_handle: AtomicU64::new(1),
            instances: Mutex::new(HashMap::new()),
        }
    }

    /// Parses `config-v1` JSON and starts a tunnel on `fd`.
    ///
    /// `fd` belongs to the caller (Java's `VpnService`): it is duplicated and
    /// the original is never closed. `protector` is applied to every outbound
    /// socket the tunnel opens. Rejects a second active instance with
    /// [`CoreError::AlreadyRunning`] (contracts/jni.md rule 2) and returns a
    /// non-zero handle.
    ///
    /// # Errors
    ///
    /// - [`CoreError::InvalidConfig`]/[`CoreError::UnsupportedApiVersion`] for
    ///   a bad document, including an invalid routing rule;
    /// - [`CoreError::NoOutbound`] when the config lists no outbound;
    /// - [`CoreError::Outbound`] when an outbound cannot be built;
    /// - [`CoreError::Transport`] when the descriptor or the stack fails;
    /// - [`CoreError::AlreadyRunning`] when a tunnel is already active.
    pub fn start(
        &self,
        config_json: &str,
        fd: RawFd,
        protector: SharedProtector,
    ) -> Result<u64, CoreError> {
        let parsed = parse_config(config_json)?;
        // parse_config already rejects anything but v1; the explicit major
        // check keeps the invariant local if the parser ever accepts 1.x.
        let api_version = u64::from(parsed.config.api_version);
        if api_version != SUPPORTED_API_VERSION {
            return Err(CoreError::UnsupportedApiVersion(api_version));
        }
        let config = parsed.config;
        // Reject a second tunnel before building any per-session state.
        let mut instances = self.instances();
        if !instances.is_empty() {
            return Err(CoreError::AlreadyRunning);
        }
        // Handles are `jlong` on the JNI boundary, so the counter stops at
        // `i64::MAX` instead of wrapping into negative values. Reserving the
        // handle before building anything means a failure below cannot leak a
        // running session.
        let handle = loop {
            let current = self.next_handle.load(Ordering::Relaxed);
            if current >= i64::MAX as u64 {
                return Err(CoreError::Transport("handle space exhausted".to_string()));
            }
            if self
                .next_handle
                .compare_exchange_weak(current, current + 1, Ordering::Relaxed, Ordering::Relaxed)
                .is_ok()
            {
                break current;
            }
        };
        // Paths come from the embedder (on Android: files copied out of the
        // APK assets or the app's files dir); the files are opened lazily by
        // the router, which decodes only the categories the rules name.
        let geo = if config.geo.is_empty() {
            None
        } else {
            Some(GeoData::from_paths(
                config.geo.geoip.as_ref().map(PathBuf::from),
                config.geo.geosite.as_ref().map(PathBuf::from),
            ))
        };
        let pacing = pacing_mode(config.pacing);
        // : the named geo categories decode on a background thread
        // instead of blocking `start` (the eager preload measured ~61 ms
        // warm). Existence is still validated
        // synchronously against the file index inside the build, so a
        // missing file/category fails the start as before; a lookup that
        // arrives before the background decode lands decodes its own
        // category on demand, and a category body that fails to decode is
        // logged and lands in the failed cache.
        let router_started = Instant::now();
        let (router, geo_preload) = Router::new_with_pacing_and_preconnect_deferred_geo(
            &config.outbounds,
            &config.routing,
            protector.clone(),
            geo.clone(),
            pacing,
            svwin_proto::config::PreconnectMode::Auto,
        )?;
        log::info!(
            "startup[android]: router built in {} ms{}",
            router_started.elapsed().as_millis(),
            if geo_preload.is_some() {
                ", geo preload deferred to background"
            } else {
                ""
            }
        );
        // B1 (): one line with every memory owner that holds bytes.
        svwin_transport::memory::ledger().log_summary("android");
        // Compatibility snapshot of the start-time counters (shape);
        // `stats` prefers the live counters of `geo` and falls back to this.
        let geo_stats = router.geo_stats();
        let mut stack_config = stack_config(&config);
        let dns = dns_resolver(&config, protector.clone());

        // Descriptor validity is checked explicitly here, just before the
        // duplication below, rather than relying on `fcntl` to fail: config
        // errors keep their long-standing precedence (they are reported even
        // when the caller also passed a bad fd), but a bad fd now gets a
        // precise message instead of a bare OS error ().
        if fd < 0 {
            return Err(CoreError::Transport(format!(
                "invalid TUN descriptor: {fd}"
            )));
        }
        // The interface MTU is the real ceiling of the stack: the fd may be
        // created by another process (Android's VpnService) with an MTU the
        // config does not know, or a jumbo request may have been clamped.
        // A descriptor that is not a TUN (host tests use a socketpair) keeps
        // the configured value.
        let configured_mtu = stack_config.mtu;
        stack_config.mtu = effective_mtu(configured_mtu, fd);
        if stack_config.mtu != configured_mtu {
            log::info!(
                "TUN interface MTU {} overrides the configured {configured_mtu}",
                stack_config.mtu
            );
        }
        let runtime = runtime_handle()?;
        // Registers the TUN with the reactor and lets `NetStack::spawn` call
        // `tokio::spawn`, both of which need a runtime context.
        let enter = runtime.enter();
        // The descriptor is duplicated: the original stays owned by the caller
        // (Java's VpnService) and is never closed here, while the duplicate is
        // owned by the packet device.
        let tun = RawTunFd::duplicate_fd(fd)?;
        // GSO is opt-in at the kernel level and needs the `IFF_VNET_HDR` flag
        // set on this very descriptor. Android's app processes normally lack
        // CAP_NET_ADMIN, so this is expected to fail there; it is verified and
        // logged, never assumed.
        let device = match svwin_transport::gso::probe_vnet_header(tun.as_raw_fd()) {
            VnetSupport::Enabled(offload) => {
                log::info!(
                    "TUN GSO enabled: vnet header, offload 0x{:x} (tso4={}, tso6={}, uso={})",
                    offload.mask,
                    offload.tso4(),
                    offload.tso6(),
                    offload.uso(),
                );
                TunDevice::open(tun, stack_config.mtu, HEADROOM, Some(offload.mask))?
            }
            VnetSupport::Unavailable => {
                log::info!("TUN GSO unavailable: keeping one syscall per packet");
                TunDevice::open(tun, stack_config.mtu, HEADROOM, None)?
            }
        };
        let stack = NetStack::spawn(device, stack_config);
        let shutdown = stack
            .shutdown_handle()
            .ok_or_else(|| CoreError::Transport("stack has no shutdown handle".to_string()))?;
        let stats = stack.stats_handle();
        let session_stats = Arc::new(SessionStats::default());
        let session_counters = Arc::clone(&session_stats);
        let router = Arc::new(router);
        let instance_router = Arc::clone(&router);
        let instance_dns = dns.clone();
        let join = runtime.spawn(async move {
            let result = run_session(stack, router, MAX_CONNS, dns, session_counters).await;
            // The session error is the main clue for "connected but no
            // traffic": record it before `stop` hands it to the caller.
            match &result {
                Ok(()) => log::info!("tunnel session finished"),
                Err(error) => log::warn!("tunnel session failed: {error}"),
            }
            result
        });
        drop(enter);

        instances.insert(
            handle,
            Instance {
                started: Instant::now(),
                runtime: runtime.clone(),
                shutdown,
                stats,
                session_stats,
                _protector: protector,
                join,
                geo_stats,
                geo,
                geo_preload,
                router: instance_router,
                dns: instance_dns,
                rebind_lock: Arc::new(Mutex::new(())),
                net_rebinds: AtomicU64::new(0),
                last_rebind_ms: AtomicU64::new(0),
                rebind_tunnels_dropped: AtomicU64::new(0),
                quic_sockets_rebound: AtomicU64::new(0),
                quic_rebind_failures: AtomicU64::new(0),
            },
        );
        Ok(handle)
    }

    /// Stops `handle`. Idempotent: unknown and already-stopped handles are `Ok`
    /// (contracts/jni.md rule 3).
    ///
    /// Requests stack shutdown, then waits for the session task (which joins
    /// the stack tasks) with `SHUTDOWN_TIMEOUT`. Inside a tokio runtime the
    /// wait is skipped - blocking there would panic - and the task is aborted
    /// instead.
    ///
    /// # Errors
    ///
    /// Returns [`CoreError::Transport`] when the session ended with an error or
    /// did not stop within the timeout.
    pub fn stop(&self, handle: u64) -> Result<(), CoreError> {
        let instance = self.instances().remove(&handle);
        let Some(instance) = instance else {
            return Ok(());
        };
        // Stop the background geo preload between categories (); the
        // thread is then detached on drop and ends after its current decode.
        if let Some(handle) = &instance.geo_preload {
            handle.cancel();
        }
        instance.shutdown.shutdown();

        if Handle::try_current().is_ok() {
            // `Handle::block_on` must not be nested in another runtime.
            instance.join.abort();
            return Ok(());
        }

        let mut join = instance.join;
        let waited = instance
            .runtime
            .block_on(async { tokio::time::timeout(SHUTDOWN_TIMEOUT, &mut join).await });
        match waited {
            Ok(Ok(Ok(()))) => Ok(()),
            Ok(Ok(Err(error))) => Err(error.into()),
            Ok(Err(error)) if error.is_cancelled() => Ok(()),
            Ok(Err(error)) => Err(CoreError::Transport(format!(
                "session task failed: {error}"
            ))),
            Err(_) => {
                join.abort();
                Err(CoreError::Transport(format!(
                    "session did not stop within {SHUTDOWN_TIMEOUT:?}"
                )))
            }
        }
    }

    /// Network-change fast path (): the physical IP changed under
    /// the live tunnel (Wi-Fi <-> LTE). Reopens pooled physical sockets
    /// (preconnect/mux/XHTTP pools are dropped, live QUIC endpoints get
    /// a fresh UDP socket and migrate) while the TUN, the smoltcp stack
    /// and every TLS/VLESS resumption cache survive — the next flow
    /// dials on the new path immediately instead of after a full
    /// stop/start with new handshakes. `network_mtu` is the new link
    /// MTU (0 = unknown), recorded for diagnostics; the stack MTU is
    /// fixed at start, so a large MTU change still needs a restart
    /// (the caller decides, see `contracts/jni.md`).
    ///
    /// Returns a JSON report `{ok, elapsed_ms, tunnels_dropped,
    /// pools_cleared, quic_sockets_rebound, quic_rebind_failures,
    /// network_mtu, rebinds}`.
    ///
    /// # Errors
    ///
    /// [`CoreError::UnknownHandle`] when `handle` is not running — the
    /// caller falls back to a full tunnel restart.
    pub fn rebind(&self, handle: u64, network_mtu: u32) -> Result<String, CoreError> {
        let (router, dns, rebind_lock) = {
            let instances = self.instances();
            let instance = instances
                .get(&handle)
                .ok_or(CoreError::UnknownHandle(handle))?;
            (
                Arc::clone(&instance.router),
                instance.dns.clone(),
                Arc::clone(&instance.rebind_lock),
            )
        };
        // One fast path per instance at a time: Android can report two
        // network changes before the first rebind finishes, and concurrent
        // calls would race on the same pools (each dropping what the other
        // just dialed) and interleave their counter updates.
        let _rebind = rebind_lock.lock().unwrap_or_else(PoisonError::into_inner);
        // `stop` may have removed the instance while this call waited for
        // the lock; the caller then falls back to a full restart.
        if !self.instances().contains_key(&handle) {
            return Err(CoreError::UnknownHandle(handle));
        }
        let started = Instant::now();
        // : pooled DoH/UDP upstream sockets belong to the old
        // physical path; drop them so the next DNS query redials.
        if let Some(dns) = &dns {
            dns.on_network_change();
        }
        let stats = router.rebind();
        let elapsed_ms = u64::try_from(started.elapsed().as_millis()).unwrap_or(u64::MAX);
        let (rebinds, _) = {
            let instances = self.instances();
            match instances.get(&handle) {
                Some(instance) => {
                    instance.net_rebinds.fetch_add(1, Ordering::Relaxed);
                    instance.last_rebind_ms.store(elapsed_ms, Ordering::Relaxed);
                    instance
                        .rebind_tunnels_dropped
                        .fetch_add(stats.tunnels_dropped as u64, Ordering::Relaxed);
                    instance
                        .quic_sockets_rebound
                        .fetch_add(stats.quic_sockets_rebound as u64, Ordering::Relaxed);
                    instance
                        .quic_rebind_failures
                        .fetch_add(stats.quic_rebind_failures as u64, Ordering::Relaxed);
                    (
                        instance.net_rebinds.load(Ordering::Relaxed),
                        instance.last_rebind_ms.load(Ordering::Relaxed),
                    )
                }
                // Stopped concurrently: the tunnel is gone, report the
                // rebind that did happen against a dead handle honestly.
                None => (0, elapsed_ms),
            }
        };
        log::info!(
            "network rebind: handle={handle} elapsed={elapsed_ms}ms tunnels_dropped={} pools_cleared={} quic_rebound={} quic_failed={}",
            stats.tunnels_dropped,
            stats.pools_cleared,
            stats.quic_sockets_rebound,
            stats.quic_rebind_failures,
        );
        Ok(json!({
            "ok": true,
            "elapsed_ms": elapsed_ms,
            "tunnels_dropped": stats.tunnels_dropped,
            "pools_cleared": stats.pools_cleared,
            "quic_sockets_rebound": stats.quic_sockets_rebound,
            "quic_rebind_failures": stats.quic_rebind_failures,
            "network_mtu": network_mtu,
            "rebinds": rebinds,
        })
        .to_string())
    }

    /// Returns the contract stats JSON for `handle`.
    ///
    /// Byte counters and the active connection count come from the stack;
    /// uptime is measured from [`CoreRegistry::start`].
    pub fn stats(&self, handle: u64) -> Result<String, CoreError> {
        let instances = self.instances();
        let instance = instances
            .get(&handle)
            .ok_or(CoreError::UnknownHandle(handle))?;
        let snapshot = instance.stats.snapshot();
        let session = instance.session_stats.snapshot();
        let uptime_ms = u64::try_from(instance.started.elapsed().as_millis()).unwrap_or(u64::MAX);
        // Live geo counters (the background preload of  may still be
        // running) with the start-time snapshot as fallback (shape).
        let geo_stats = instance
            .geo
            .as_ref()
            .map(|geo| geo.stats())
            .or(instance.geo_stats);
        Ok(json!({
            "rx_bytes": snapshot.rx_bytes,
            "tx_bytes": snapshot.tx_bytes,
            "uptime_ms": uptime_ms,
            "active_connections": u32::try_from(snapshot.tcp_active).unwrap_or(u32::MAX),
            "dns_queries": session.dns_queries,
            "dns_answered": session.dns_answered,
            "dns_failed": session.dns_failed,
            "udp_dropped": session.udp_dropped,
            "udp_stack_dropped": snapshot.udp_dropped,
            // Geo categories decoded so far (live: the background preload
            // of  may still be running); 0 without geo data. Additive
            // diagnostics (contracts/jni.md).
            "geoip_categories": geo_stats.map_or(0, |stats| stats.geoip),
            "geosite_categories": geo_stats.map_or(0, |stats| stats.geosite),
            // Network-change fast path counters (additive).
            "net_rebinds": instance.net_rebinds.load(Ordering::Relaxed),
            "last_rebind_ms": instance.last_rebind_ms.load(Ordering::Relaxed),
            "rebind_tunnels_dropped": instance.rebind_tunnels_dropped.load(Ordering::Relaxed),
            "quic_sockets_rebound": instance.quic_sockets_rebound.load(Ordering::Relaxed),
            "quic_rebind_failures": instance.quic_rebind_failures.load(Ordering::Relaxed),
        })
        .to_string())
    }

    /// Probes `host:port` over TCP and returns the connect time in
    /// milliseconds, rounded up, or `-1` when the probe fails or times out.
    ///
    /// When a tunnel is active its protector is applied to the probe socket,
    /// so the probe leaves through the same path as the tunnel's outbounds.
    /// Blocking: Kotlin calls it from a background thread.
    pub fn ping(&self, host: &str, port: u16, timeout: Duration) -> i64 {
        if host.trim().is_empty() || port == 0 || timeout.is_zero() {
            return -1;
        }
        if Handle::try_current().is_ok() {
            return -1;
        }
        let Ok(runtime) = runtime_handle() else {
            return -1;
        };
        let protector = self.active_protector();
        let probe = svwin_core::ping::ping_tcp(host, port, timeout, protector.as_ref());
        match runtime.block_on(async { tokio::time::timeout(timeout, probe).await }) {
            Ok(Ok(elapsed)) => ping_millis(Some(elapsed)),
            _ => ping_millis(None),
        }
    }

    /// Probes one outbound both ways and returns
    /// `{"tcp_ms": Long, "real_ms": Long, "error": String|null, "error_kind": String|null}`.
    ///
    /// `outbound_json` is the normalized Xray-JSON outbound of a subscription
    /// entry (`contracts/jni.md`); `host`/`port` are the proxy endpoint Kotlin
    /// already extracted, so the TCP baseline also works for outbounds this
    /// build cannot construct (WireGuard, Hysteria2, ...). `tcp_ms` is the
    /// plain TCP handshake; `real_ms` runs the full outbound handshake (VLESS
    /// and TLS/REALITY when configured) plus an HTTP `GET /generate_204` and
    /// stops at the first response byte. Both probes run concurrently under
    /// `timeout`; `-1` marks a failed probe, `error` explains why the real
    /// probe produced no latency and `error_kind` classifies it (`timeout`,
    /// `unsupported`, `blocked` or `error`).
    ///
    /// Blocking: Kotlin calls it from a background thread.
    pub fn ping_real(
        &self,
        outbound_json: &str,
        host: &str,
        port: u16,
        timeout: Duration,
    ) -> String {
        if timeout.is_zero() {
            return ping_report(None, None, Some("timeout must be positive"), Some("error"));
        }
        if Handle::try_current().is_ok() {
            return ping_report(
                None,
                None,
                Some("ping from inside a tokio runtime"),
                Some("error"),
            );
        }
        let Ok(runtime) = runtime_handle() else {
            return ping_report(None, None, Some("tokio runtime unavailable"), Some("error"));
        };
        let parsed = serde_json::from_str::<serde_json::Value>(outbound_json)
            .map_err(|error| error.to_string())
            .and_then(|value| parse_outbound_value(&value).map_err(|error| error.to_string()));
        let protector = self.active_protector();
        let built = match &parsed {
            Ok(config) => Some(OutboundFactory::new(protector.clone()).build(config)),
            Err(_) => None,
        };
        let has_baseline = !host.trim().is_empty() && port != 0;
        let (tcp, real) = runtime.block_on(async {
            let tcp = async {
                if has_baseline {
                    ping_tcp(host, port, timeout, protector.as_ref()).await.ok()
                } else {
                    None
                }
            };
            let real = async {
                match built.as_ref() {
                    Some(Ok(outbound)) => {
                        Some(ping_outbound(outbound, probe_target(), timeout).await)
                    }
                    _ => None,
                }
            };
            tokio::join!(tcp, real)
        });
        let (error_kind, error) = match (&parsed, &built, &real) {
            (Err(parse_error), _, _) => ("error", Some(format!("invalid outbound: {parse_error}"))),
            (_, Some(Err(build_error)), _) => (
                outbound_error_kind(build_error),
                Some(build_error.to_string()),
            ),
            (_, _, Some(Err(probe_error))) => {
                (ping_error_kind(probe_error), Some(probe_error.to_string()))
            }
            _ => ("", None),
        };
        ping_report(
            tcp,
            real.and_then(Result::ok),
            error.as_deref(),
            (!error_kind.is_empty()).then_some(error_kind),
        )
    }

    /// Probes whether the outbound in `outbound_json` can reach `host:port`
    /// and get an HTTP answer back.
    ///
    /// `host` is an IP literal (the IPv6 capability check passes an IPv6
    /// address). The target is dialed through the outbound, so the result
    /// describes the server's egress, not the device's connectivity - the TUN
    /// may be IPv4-only at this point. Returns
    /// `{"ok": bool, "ms": Long, "error": String|null}`; `ms` is `-1` when the
    /// probe failed. Invalid JSON, a zero timeout and a call from inside a
    /// tokio runtime are reported in `error`, never thrown.
    ///
    /// Blocking: Kotlin calls it from a background thread.
    pub fn probe_ipv6(
        &self,
        outbound_json: &str,
        host: &str,
        port: u16,
        timeout: Duration,
    ) -> String {
        if timeout.is_zero() {
            return ipv6_report(None, Some("timeout must be positive".to_owned()));
        }
        if port == 0 {
            return ipv6_report(None, Some("port must be positive".to_owned()));
        }
        if Handle::try_current().is_ok() {
            return ipv6_report(None, Some("probe from inside a tokio runtime".to_owned()));
        }
        let address = host
            .trim()
            .trim_start_matches('[')
            .trim_end_matches(']')
            .parse::<IpAddr>();
        let Ok(address) = address else {
            return ipv6_report(None, Some(format!("invalid address: {host}")));
        };
        let Ok(runtime) = runtime_handle() else {
            return ipv6_report(None, Some("tokio runtime unavailable".to_owned()));
        };
        let parsed = serde_json::from_str::<serde_json::Value>(outbound_json)
            .map_err(|error| error.to_string())
            .and_then(|value| parse_outbound_value(&value).map_err(|error| error.to_string()));
        let protector = self.active_protector();
        let built = match &parsed {
            Ok(config) => Some(OutboundFactory::new(protector).build(config)),
            Err(_) => None,
        };
        let outbound = match &built {
            Some(Ok(outbound)) => outbound,
            Some(Err(error)) => return ipv6_report(None, Some(error.to_string())),
            None => {
                let error = parsed
                    .err()
                    .map(|error| error.to_string())
                    .unwrap_or_default();
                return ipv6_report(None, Some(format!("invalid outbound: {error}")));
            }
        };
        let target = Target {
            address: match address {
                IpAddr::V4(ip) => VlessAddress::Ipv4(ip),
                IpAddr::V6(ip) => VlessAddress::Ipv6(ip),
            },
            port,
        };
        match runtime.block_on(probe_outbound_http(outbound, target, timeout)) {
            Ok(elapsed) => ipv6_report(Some(elapsed), None),
            Err(error) => ipv6_report(None, Some(error.to_string())),
        }
    }

    /// Measures download throughput through the outbound in
    /// `outbound_json` and returns
    /// `{"mbps": Double, "bytes": Long, "elapsed_ms": Long,
    /// "error": String|null, "error_kind": String|null}`.
    ///
    /// `mbps` is `-1` when no measurement was possible (invalid outbound,
    /// unsupported protocol, timeout, short body, ...); `error_kind` then
    /// classifies the failure (`timeout`, `unsupported`, `blocked`,
    /// `cancelled` or `error`). The outbound JSON itself is never logged
    /// or echoed. A zero `bytes` selects the default probe size; an
    /// oversized value is clamped to [`MAX_SPEED_BYTES`].
    ///
    /// Blocking: Kotlin calls it from a background thread.
    pub fn speed_probe(&self, outbound_json: &str, bytes: usize, timeout: Duration) -> String {
        if timeout.is_zero() {
            return speed_error_report(None, "timeout must be positive", "error").to_string();
        }
        if Handle::try_current().is_ok() {
            return speed_error_report(None, "speed probe from inside a tokio runtime", "error")
                .to_string();
        }
        let Ok(runtime) = runtime_handle() else {
            return speed_error_report(None, "tokio runtime unavailable", "error").to_string();
        };
        let outbound = match build_speed_outbound(outbound_json, self.active_protector()) {
            Ok(outbound) => outbound,
            Err((kind, message)) => {
                return speed_error_report(None, &message, kind).to_string();
            }
        };
        let cancel = SpeedCancelToken::new();
        let measured = runtime.block_on({
            let outbound = &outbound;
            async move {
                speed_probe_full_cancellable(
                    outbound.as_ref(),
                    normalize_speed_bytes(bytes),
                    timeout,
                    &cancel,
                )
                .await
            }
        });
        speed_report_value(None, measured).to_string()
    }

    /// Batch variant of [`speed_probe`](Self::speed_probe) for a candidate
    /// list, measured with at most three probes in flight.
    ///
    /// `candidates_json` is a JSON array of
    /// `{"tag": String, "outbound": <raw outbound object>}` entries (the
    /// same normalized outbound JSON as `pingReal` receives, embedded as
    /// an object). The result is a JSON array in the same order of
    /// `{"tag": String, "mbps": Double, "bytes": Long,
    /// "elapsed_ms": Long, "error": String|null,
    /// "error_kind": String|null}`; a candidate that cannot be built gets
    /// its own error entry and never fails the batch. A document that is
    /// not a JSON array yields `[]`.
    ///
    /// Blocking: Kotlin calls it from a background thread.
    pub fn speed_probe_batch(
        &self,
        candidates_json: &str,
        bytes: usize,
        timeout: Duration,
    ) -> String {
        let Ok(parsed) = serde_json::from_str::<serde_json::Value>(candidates_json) else {
            return "[]".to_owned();
        };
        let Some(candidates) = parsed.as_array() else {
            return "[]".to_owned();
        };
        let protector = self.active_protector();
        // (prepared report for failures, index into `ready` for probes)
        enum Prepared {
            Failed(serde_json::Value),
            Ready(usize),
        }
        let mut slots: Vec<Option<serde_json::Value>> = Vec::with_capacity(candidates.len());
        let mut prepared: Vec<Prepared> = Vec::with_capacity(candidates.len());
        let mut ready: Vec<(String, Arc<dyn svwin_core::outbound::Outbound>)> = Vec::new();
        for candidate in candidates {
            slots.push(None);
            let tag = candidate
                .get("tag")
                .and_then(serde_json::Value::as_str)
                .unwrap_or_default()
                .to_owned();
            let failure = |message: &str, kind: &str| {
                Prepared::Failed(speed_error_report(Some(&tag), message, kind))
            };
            if timeout.is_zero() {
                prepared.push(failure("timeout must be positive", "error"));
                continue;
            }
            let Some(outbound_value) = candidate.get("outbound") else {
                prepared.push(failure("missing outbound", "error"));
                continue;
            };
            match build_speed_outbound_value(outbound_value, protector.clone()) {
                Ok(outbound) => {
                    prepared.push(Prepared::Ready(ready.len()));
                    ready.push((tag, outbound));
                }
                Err((kind, message)) => prepared.push(failure(&message, kind)),
            }
        }
        if !ready.is_empty() && Handle::try_current().is_ok() {
            for (entry, slot) in prepared.iter().zip(slots.iter_mut()) {
                if let Prepared::Ready(index) = entry {
                    let tag = ready[*index].0.clone();
                    *slot = Some(speed_error_report(
                        Some(&tag),
                        "speed probe from inside a tokio runtime",
                        "error",
                    ));
                }
            }
        } else if !ready.is_empty()
            && let Ok(runtime) = runtime_handle()
        {
            let cancel = SpeedCancelToken::new();
            let bytes = normalize_speed_bytes(bytes);
            let items = runtime.block_on({
                let cancel = &cancel;
                async { speed_probe_batch(&ready, bytes, timeout, cancel).await }
            });
            // `speed_probe_batch` preserves the ready-list order; map
            // each report back to its slot via the Ready indices.
            let reports: Vec<serde_json::Value> = items
                .into_iter()
                .map(|item| speed_report_value(Some(&item.tag), item.result))
                .collect();
            for (entry, slot) in prepared.iter().zip(slots.iter_mut()) {
                if let Prepared::Ready(index) = entry {
                    *slot = reports.get(*index).cloned();
                }
            }
        }
        // Ready slots that never got a report (runtime unavailable) fail
        // closed with a generic error instead of disappearing.
        for (slot, entry) in prepared.iter().zip(slots.iter_mut()) {
            match slot {
                Prepared::Failed(report) => *entry = Some(report.clone()),
                Prepared::Ready(index) if entry.is_none() => {
                    let tag = ready[*index].0.clone();
                    *entry = Some(speed_error_report(
                        Some(&tag),
                        "tokio runtime unavailable",
                        "error",
                    ));
                }
                Prepared::Ready(_) => {}
            }
        }
        serde_json::Value::Array(slots.into_iter().flatten().collect()).to_string()
    }

    /// Thompson-sampling order of `keys_json` over the persisted bandit
    /// state in `state_json`.
    ///
    /// Returns JSON `{"state": String, "order": [String], "cold": Boolean}`:
    /// `state` is the updated document to persist, `order` the sampled keys
    /// best-first (at most `count`), `cold` whether the posterior has too
    /// little evidence for the bandit to beat the ping/speed ranking. A
    /// corrupt or empty state starts cold; a malformed key list ranks
    /// nothing. Never fails.
    ///
    /// A server cooling down after a live failure is skipped while another
    /// one is ready (the same rule as the desktop selector); when every key
    /// is cooling, the soonest-expiring one is still returned, so a caller
    /// never ends up with zero candidates.
    pub fn bandit_rank(
        &self,
        state_json: &str,
        keys_json: &str,
        count: usize,
        seed: u64,
    ) -> String {
        let mut bandit =
            ServerBandit::from_json(state_json, seed).unwrap_or_else(|_| ServerBandit::new(seed));
        let keys = parse_bandit_keys(keys_json);
        let cold = bandit.is_cold(&keys);
        let order = if keys.is_empty() {
            Vec::new()
        } else {
            bandit.available_top(&keys, count.max(1), now_unix_secs())
        };
        json!({"state": bandit.to_json(), "order": order, "cold": cold}).to_string()
    }

    /// Deterministic preference order of `keys_json` over `state_json` at
    /// `now_secs`, for failover: not-cooling servers first, then the best
    /// posterior. Unlike [`Self::bandit_rank`] it draws no random sample.
    ///
    /// Returns JSON `{"order": [String], "cold": Boolean}`; the state is not
    /// changed and never fails (corrupt input is a cold selector).
    pub fn bandit_preferred(&self, state_json: &str, keys_json: &str, now_secs: u64) -> String {
        let bandit =
            ServerBandit::from_json(state_json, 0).unwrap_or_else(|_| ServerBandit::new(0));
        let keys = parse_bandit_keys(keys_json);
        let cold = bandit.is_cold(&keys);
        let order = bandit.preferred_order(&keys, now_secs);
        json!({"order": order, "cold": cold}).to_string()
    }

    /// Records one attempt on `key` into the bandit state `state_json`.
    ///
    /// `success` distinguishes a connected attempt from a failure; `mbps`
    /// and `rtt_ms` are the measurements of a successful one (negative =
    /// unknown). Returns the updated state document; an empty key leaves it
    /// unchanged and a corrupt state starts fresh. Never fails.
    ///
    /// A failure is a live failure of the server: the posterior drops and the
    /// arm enters the bounded exponential cooldown. A success clears the
    /// cooldown; it records an outcome only when it carries a measurement (a
    /// bare "it connected" would dilute the speed signal of a good arm).
    pub fn bandit_record(
        &self,
        state_json: &str,
        key: &str,
        success: bool,
        mbps: f64,
        rtt_ms: f64,
    ) -> String {
        let mut bandit =
            ServerBandit::from_json(state_json, 0).unwrap_or_else(|_| ServerBandit::new(0));
        if key.is_empty() {
            return bandit.to_json();
        }
        if success {
            bandit.clear_cooldown(key);
            let mbps = (mbps.is_finite() && mbps >= 0.0).then_some(mbps);
            let rtt_ms = (rtt_ms.is_finite() && rtt_ms >= 0.0).then_some(rtt_ms);
            if mbps.is_some() || rtt_ms.is_some() {
                bandit.record(key, BanditOutcome::Success { mbps, rtt_ms });
            }
        } else {
            bandit.record_live_failure(key, FailureClass::Server, now_unix_secs());
        }
        bandit.to_json()
    }

    /// Protector of the active tunnel, or a no-op when none is running.
    fn active_protector(&self) -> SharedProtector {
        let instances = self.instances();
        let fallback: SharedProtector = Arc::new(NoopProtector);
        instances
            .values()
            .next()
            .map_or_else(|| fallback, |instance| instance._protector.clone())
    }

    fn instances(&self) -> MutexGuard<'_, HashMap<u64, Instance>> {
        // The map is a plain data structure and stays consistent across a
        // panic, so poisoning must not disable the core forever.
        self.instances
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
    }
}

impl Default for CoreRegistry {
    fn default() -> Self {
        Self::new()
    }
}

/// The MTU the stack may use for `fd`: the configured one, capped by the MTU
/// the interface actually has.
///
/// Android's `VpnService` owns the interface creation, so the fd - not the
/// config - is the authority: a jumbo request the system clamped must not let
/// the stack emit packets the TUN rejects. A descriptor that is not a TUN
/// (host tests use a socketpair) or an unreadable MTU keeps the configured
/// value, which is what every non-Android caller has.
fn effective_mtu(configured: usize, fd: RawFd) -> usize {
    match svwin_transport::tun::interface_mtu(fd) {
        Ok(mtu) if mtu > 0 => configured.min(mtu),
        _ => configured,
    }
}

/// Derives the stack configuration from the tunnel configuration.
///
/// `config-v1` carries the TUN MTU the embedder configured (Android's
/// `VpnService` computes it from the link MTU and the transport overhead,
/// 1280..=9000); [`Config::mtu`] defaults to 1500 when the document does not
/// say, so the stack, its rings, the TCP MSS and the pacing quantum all match
/// the interface the packets actually cross.
/// The stack addresses are defaults: `10.0.0.2/24` + `fd00::2/64`, gateways
/// `10.0.0.1` + `fd00::1`.
/// The Android `VpnService` hands out the same addresses and routes `::/0`
/// into the TUN, so the stack must terminate IPv6 as well as IPv4.
/// `StackConfig::dns` is informational for the stack; the DNS servers actually
/// used for interception are parsed into the resolver by [`dns_resolver`].
///
/// The device class (`config.device_class`, `auto` by default) selects the
/// regime whose [`svwin_transport::regime::RegimeParams`] are applied to the
/// stack: on Android the detected class is always `phone`.
fn stack_config(config: &Config) -> StackConfig {
    let mut stack = StackConfig {
        mtu: usize::from(config.mtu),
        dns: config
            .dns
            .servers
            .iter()
            .filter_map(|server| parse_dns_server(&server.address))
            .collect(),
        pacing: svwin_transport::pacing::PacingConfig::default()
            .with_mode(pacing_mode(config.pacing)),
        ..StackConfig::default()
    };
    // The regime resolves to plain numbers here, once, before the stack is
    // spawned: socket count, buffers, accept queue, batch and queues all come
    // from the device class. On Android `detect` is always Phone, so the
    // target phone gets the phone budget instead of the desktop defaults of
    // `StackConfig` (P3/J3). The stack is fixed for the life of the
    // tunnel; a network change (`rebind`) does not alter the device class, so
    // nothing needs to be re-applied there.
    let device = match config.device_class {
        svwin_proto::config::DeviceClassHint::Auto => {
            svwin_transport::regime::DeviceClass::detect()
        }
        svwin_proto::config::DeviceClassHint::Phone => svwin_transport::regime::DeviceClass::Phone,
        svwin_proto::config::DeviceClassHint::Desktop => {
            svwin_transport::regime::DeviceClass::Desktop
        }
    };
    svwin_transport::regime::Regime::baseline(device)
        .params()
        .apply_to_stack(&mut stack);
    stack
}

/// Maps the configuration's pacing policy onto the transport's.
fn pacing_mode(mode: svwin_proto::config::PacingMode) -> svwin_transport::pacing::PacingMode {
    mode.as_str().parse().unwrap_or_default()
}

fn parse_dns_server(server: &str) -> Option<IpAddr> {
    let server = server.trim();
    let plain = match server.split_once("://") {
        Some((scheme, rest)) if scheme.eq_ignore_ascii_case("udp") => rest,
        Some(_) => return None,
        None => server,
    };
    plain.trim_end_matches('/').parse().ok()
}

/// Builds the DNS resolver handed to the tunnel session.
///
/// Returns `None` when the config lists no usable DNS server: port-53 traffic
/// is then dropped and counted as failed instead of being answered with an
/// empty resolver. The upstream sockets are protected by `protector`, so DNS
/// leaves through the underlying network and not through our own TUN.
fn dns_resolver(config: &Config, protector: SharedProtector) -> Option<Arc<DnsResolver>> {
    let upstreams: Vec<Upstream> = config
        .dns
        .servers
        .iter()
        .filter_map(parse_dns_upstream)
        .collect();
    if upstreams.is_empty() {
        return None;
    }
    Some(Arc::new(DnsResolver::new(
        ResolverConfig {
            upstreams,
            query_strategy: QueryStrategy::from_config(config.dns.query_strategy.as_deref()),
            // An IPv4-only tunnel must not hand out AAAA addresses: apps would
            // try an IPv6 path that has no source address and stall.
            ipv6: config.ipv6,
            parallel_query: config.dns.parallel_query,
            serve_stale: config.dns.serve_stale,
            serve_expired_ttl: Duration::from_secs(u64::from(config.dns.serve_expired_ttl)),
            ..ResolverConfig::default()
        },
        protector,
    )))
}

/// Parses one `dns.servers` entry.
///
/// Understood forms: a bare IP (`1.1.1.1`, port 53), `udp://ip[:port]` and
/// `https://host/path` (DoH, RFC 8484). Schemes are matched case-insensitively.
/// Anything else - including DoT, which the resolver does not implement - is
/// ignored, matching the MVP scope of the config model.
fn parse_dns_upstream(server: &svwin_proto::config::DnsServerConfig) -> Option<Upstream> {
    let upstream = parse_upstream_address(&server.address)?;
    Some(
        upstream
            .with_domains(
                server
                    .domains
                    .iter()
                    .filter_map(|domain| DomainPattern::parse(domain))
                    .collect(),
            )
            .with_expected_ips(
                server
                    .expected_ips
                    .iter()
                    .filter_map(|network| parse_ip_network(network))
                    .collect(),
            )
            .with_unexpected_ips(
                server
                    .unexpected_ips
                    .iter()
                    .filter_map(|network| parse_ip_network(network))
                    .collect(),
            )
            .with_skip_fallback(server.skip_fallback),
    )
}

fn parse_upstream_address(server: &str) -> Option<Upstream> {
    let server = server.trim();
    let (scheme, rest) = match server.split_once("://") {
        Some((scheme, rest)) => (Some(scheme.to_ascii_lowercase()), rest),
        None => (None, server),
    };
    match scheme.as_deref() {
        Some("https") => {
            return Url::parse(&format!("https://{rest}"))
                .ok()
                .map(Upstream::doh);
        }
        Some("udp") | None => {}
        Some(_) => return None,
    }
    let plain = rest.trim_end_matches('/');
    if let Ok(address) = plain.parse::<SocketAddr>() {
        return Some(Upstream::plain(address));
    }
    plain
        .parse::<IpAddr>()
        .ok()
        .map(|ip| Upstream::plain(SocketAddr::new(ip, 53)))
}

/// Maps a probe result to the JNI value: milliseconds rounded up (a successful
/// handshake never reports `0`), or `-1` for a timeout/failure.
fn ping_millis(elapsed: Option<Duration>) -> i64 {
    match elapsed {
        Some(elapsed) => {
            let millis = elapsed.as_micros().div_ceil(1000).max(1);
            i64::try_from(millis).unwrap_or(i64::MAX)
        }
        None => -1,
    }
}

/// Serializes one dual probe result (`contracts/jni.md`).
fn ping_report(
    tcp: Option<Duration>,
    real: Option<Duration>,
    error: Option<&str>,
    error_kind: Option<&str>,
) -> String {
    json!({
        "tcp_ms": ping_millis(tcp),
        "real_ms": ping_millis(real),
        "error": error,
        "error_kind": error_kind,
    })
    .to_string()
}

/// Serializes one IPv6 capability probe result (`contracts/jni.md`).
fn ipv6_report(elapsed: Option<Duration>, error: Option<String>) -> String {
    json!({
        "ok": elapsed.is_some(),
        "ms": ping_millis(elapsed),
        "error": error,
    })
    .to_string()
}

/// JNI probe size: `0` means the default, oversized values are clamped to
/// the core cap instead of failing the probe.
fn normalize_speed_bytes(bytes: usize) -> usize {
    if bytes == 0 {
        DEFAULT_SPEED_BYTES
    } else {
        bytes.min(MAX_SPEED_BYTES)
    }
}

/// Builds an outbound from normalized outbound JSON for a speed probe.
/// Returns `(error_kind, message)`; the message never carries the JSON.
fn build_speed_outbound(
    outbound_json: &str,
    protector: SharedProtector,
) -> Result<Arc<dyn svwin_core::outbound::Outbound>, (&'static str, String)> {
    let value = serde_json::from_str::<serde_json::Value>(outbound_json)
        .map_err(|error| ("error", format!("invalid outbound: {error}")))?;
    build_speed_outbound_value(&value, protector)
}

/// [`build_speed_outbound`] for an already-parsed outbound value (batch).
fn build_speed_outbound_value(
    value: &serde_json::Value,
    protector: SharedProtector,
) -> Result<Arc<dyn svwin_core::outbound::Outbound>, (&'static str, String)> {
    let config = parse_outbound_value(value)
        .map_err(|error| ("error", format!("invalid outbound: {error}")))?;
    let built = OutboundFactory::new(protector)
        .build(&config)
        .map_err(|error| (outbound_error_kind(&error), error.to_string()))?;
    Ok(Arc::new(built))
}

/// Serializes one speed probe result (`contracts/jni.md`): `mbps` is `-1`
/// on failure, `bytes`/`elapsed_ms` then report `0`/`-1`.
fn speed_report_value(
    tag: Option<&str>,
    measured: Result<SpeedMeasurement, SpeedError>,
) -> serde_json::Value {
    match measured {
        Ok(measurement) => {
            let mut report = json!({
                "mbps": round_mbps(measurement.mbps),
                "bytes": measurement.bytes,
                "elapsed_ms": ping_millis(Some(measurement.elapsed)),
                // Additive: the body window `mbps` is computed over, without
                // the handshake that `elapsed_ms` includes.
                "body_ms": ping_millis(Some(measurement.body_elapsed)),
                "error": null,
                "error_kind": null,
            });
            if let Some(tag) = tag {
                report["tag"] = json!(tag);
            }
            report
        }
        Err(error) => {
            let kind = speed_error_kind(&error);
            speed_error_report(tag, &error.to_string(), kind)
        }
    }
}

/// Serializes a failed speed probe without a measurement.
fn speed_error_report(tag: Option<&str>, message: &str, kind: &str) -> serde_json::Value {
    let mut report = json!({
        "mbps": -1.0,
        "bytes": 0,
        "elapsed_ms": -1,
        "error": message,
        "error_kind": kind,
    });
    if let Some(tag) = tag {
        report["tag"] = json!(tag);
    }
    report
}

/// Rounds a rate to three decimals for the wire (full precision stays in
/// the core; the UI shows one decimal).
fn round_mbps(mbps: f64) -> f64 {
    if mbps.is_finite() {
        (mbps * 1000.0).round() / 1000.0
    } else {
        -1.0
    }
}

/// Machine-readable class of a speed-probe failure for the UI.
fn speed_error_kind(error: &SpeedError) -> &'static str {
    match error {
        SpeedError::Timeout => "timeout",
        SpeedError::Cancelled => "cancelled",
        SpeedError::Outbound(inner) => outbound_error_kind(inner),
        _ => "error",
    }
}

/// Machine-readable class of an outbound failure for the UI.
fn outbound_error_kind(error: &OutboundError) -> &'static str {
    match error {
        OutboundError::Unsupported(_) => "unsupported",
        OutboundError::Blocked => "blocked",
        OutboundError::Timeout(_) => "timeout",
        _ => "error",
    }
}

/// Machine-readable class of a real-probe failure for the UI.
fn ping_error_kind(error: &PingError) -> &'static str {
    match error {
        PingError::Timeout => "timeout",
        PingError::Outbound(inner) => outbound_error_kind(inner),
        _ => "error",
    }
}

/// Returns the runtime the tunnel runs on.
///
/// Inside an existing runtime (host tests, embeddings) its handle is reused:
/// creating and dropping a second runtime there is exactly what tokio forbids.
/// Otherwise a process-wide runtime is created once and kept for the lifetime
/// of the process, so `stop` never has to drop a runtime from an arbitrary
/// thread.
pub(crate) fn runtime_handle() -> Result<Handle, CoreError> {
    if let Ok(handle) = Handle::try_current() {
        return Ok(handle);
    }
    static RUNTIME: OnceLock<Runtime> = OnceLock::new();
    if let Some(runtime) = RUNTIME.get() {
        return Ok(runtime.handle().clone());
    }
    // Shared tunnel-runtime builder (): explicit IO/time drivers, a
    // 60 s thread keep-alive and a bounded blocking pool. The worker
    // count stays tokio's core-count default on Android — only an
    // explicit `SVWIN_WORKERS` override bounds it (see
    // `svwin_core::runtime`).
    let runtime = svwin_core::runtime::build_tunnel_runtime(
        "svwin-tunnel",
        svwin_core::runtime::env_workers_override(),
    )
    .map_err(|error| CoreError::Transport(format!("cannot create the tokio runtime: {error}")))?;
    // If another thread won the race its runtime is used and this one is
    // dropped here; the drop is safe because this path never runs inside a
    // runtime (checked above).
    let _ = RUNTIME.set(runtime);
    RUNTIME
        .get()
        .map(|runtime| runtime.handle().clone())
        .ok_or_else(|| CoreError::Transport("the tokio runtime is unavailable".to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use std::net::{Ipv4Addr, SocketAddr, TcpListener};
    use std::os::unix::net::UnixDatagram;
    use std::thread;
    use std::time::Duration;

    use jni::sys::jlong;
    use svwin_core::outbound::{NoopProtector, ProtectError, SocketProtector};

    fn noop() -> SharedProtector {
        Arc::new(NoopProtector)
    }

    const STACK_IP: Ipv4Addr = Ipv4Addr::new(10, 0, 0, 2);
    const APP_PORT: u16 = 40_000;
    const TIMEOUT: Duration = Duration::from_secs(5);
    const DIRECT_CONFIG: &str = r#"{"api_version":1,"outbounds":[{"protocol":"freedom"}]}"#;
    const BLOCK_CONFIG: &str = r#"{"api_version":1,"outbounds":[{"protocol":"blackhole"}]}"#;

    const TCP_FIN: u8 = 0x01;
    const TCP_SYN: u8 = 0x02;
    const TCP_RST: u8 = 0x04;
    const TCP_ACK: u8 = 0x10;

    // -----------------------------------------------------------------------
    // Fake TUN: a packet-preserving SOCK_DGRAM socketpair
    // -----------------------------------------------------------------------

    struct FakeTun {
        /// The end whose descriptor is handed to `start`; stays open so the
        /// test can prove `start`/`stop` never close it.
        device: UnixDatagram,
        /// The "app" side: raw IP packets in, raw IP packets out.
        peer: UnixDatagram,
    }

    impl FakeTun {
        fn new() -> Self {
            let (device, peer) = UnixDatagram::pair().expect("socketpair");
            peer.set_read_timeout(Some(TIMEOUT)).expect("read timeout");
            Self { device, peer }
        }

        fn fd(&self) -> RawFd {
            use std::os::fd::AsRawFd;
            self.device.as_raw_fd()
        }

        fn send(&self, packet: &[u8]) {
            self.peer.send(packet).expect("send into fake TUN");
        }

        fn recv(&self) -> Option<Vec<u8>> {
            let mut buffer = vec![0u8; 2048];
            match self.peer.recv(&mut buffer) {
                Ok(len) => {
                    buffer.truncate(len);
                    Some(buffer)
                }
                Err(error)
                    if matches!(
                        error.kind(),
                        std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                    ) =>
                {
                    None
                }
                Err(error) => panic!("fake TUN receive failed: {error}"),
            }
        }

        fn recv_until(&self, mut predicate: impl FnMut(&[u8]) -> bool) -> Vec<u8> {
            loop {
                let packet = self.recv().expect("timed out waiting for a packet");
                if predicate(&packet) {
                    return packet;
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Packet construction and parsing
    // -----------------------------------------------------------------------

    fn checksum(bytes: &[u8]) -> u16 {
        let mut sum: u32 = 0;
        let (chunks, remainder) = bytes.as_chunks::<2>();
        for chunk in chunks {
            sum += u32::from(u16::from_be_bytes(*chunk));
        }
        if let [last] = remainder {
            sum += u32::from(*last) << 8;
        }
        while sum > 0xffff {
            sum = (sum & 0xffff) + (sum >> 16);
        }
        !(sum as u16)
    }

    fn l4_checksum(src: Ipv4Addr, dst: Ipv4Addr, protocol: u8, segment: &[u8]) -> u16 {
        let mut pseudo = Vec::with_capacity(12 + segment.len());
        pseudo.extend_from_slice(&src.octets());
        pseudo.extend_from_slice(&dst.octets());
        pseudo.push(0);
        pseudo.push(protocol);
        pseudo.extend_from_slice(&(segment.len() as u16).to_be_bytes());
        pseudo.extend_from_slice(segment);
        checksum(&pseudo)
    }

    fn ipv4_packet(src: Ipv4Addr, dst: Ipv4Addr, protocol: u8, payload: &[u8]) -> Vec<u8> {
        let total = 20 + payload.len();
        let mut packet = vec![0u8; total];
        packet[0] = 0x45;
        packet[2..4].copy_from_slice(&(total as u16).to_be_bytes());
        packet[4..6].copy_from_slice(&1u16.to_be_bytes());
        packet[8] = 64;
        packet[9] = protocol;
        packet[12..16].copy_from_slice(&src.octets());
        packet[16..20].copy_from_slice(&dst.octets());
        let header = checksum(&packet[..20]);
        packet[10..12].copy_from_slice(&header.to_be_bytes());
        packet[20..].copy_from_slice(payload);
        packet
    }

    fn tcp_packet(
        src: SocketAddr,
        dst: SocketAddr,
        seq: u32,
        ack: u32,
        flags: u8,
        payload: &[u8],
    ) -> Vec<u8> {
        let (IpAddr::V4(src_ip), IpAddr::V4(dst_ip)) = (src.ip(), dst.ip()) else {
            panic!("tests use IPv4 only");
        };
        let mut segment = vec![0u8; 20];
        segment[0..2].copy_from_slice(&src.port().to_be_bytes());
        segment[2..4].copy_from_slice(&dst.port().to_be_bytes());
        segment[4..8].copy_from_slice(&seq.to_be_bytes());
        segment[8..12].copy_from_slice(&ack.to_be_bytes());
        segment[12] = 5 << 4;
        segment[13] = flags;
        segment[14..16].copy_from_slice(&65535u16.to_be_bytes());
        segment.extend_from_slice(payload);
        let csum = l4_checksum(src_ip, dst_ip, 6, &segment);
        segment[16..18].copy_from_slice(&csum.to_be_bytes());
        ipv4_packet(src_ip, dst_ip, 6, &segment)
    }

    struct Parsed {
        protocol: u8,
        payload: Vec<u8>,
    }

    fn parse(packet: &[u8]) -> Parsed {
        assert_eq!(packet[0] >> 4, 4, "expected IPv4");
        let ihl = usize::from(packet[0] & 0x0f) * 4;
        let total = usize::from(u16::from_be_bytes([packet[2], packet[3]]));
        assert_eq!(total, packet.len(), "total length matches frame");
        assert_eq!(checksum(&packet[..ihl]), 0, "IPv4 header checksum");
        Parsed {
            protocol: packet[9],
            payload: packet[ihl..total].to_vec(),
        }
    }

    struct TcpFields {
        src_port: u16,
        dst_port: u16,
        seq: u32,
        flags: u8,
        payload: Vec<u8>,
    }

    fn tcp_fields(segment: &[u8]) -> TcpFields {
        assert!(segment.len() >= 20, "short TCP segment");
        let header = usize::from(segment[12] >> 4) * 4;
        TcpFields {
            src_port: u16::from_be_bytes([segment[0], segment[1]]),
            dst_port: u16::from_be_bytes([segment[2], segment[3]]),
            seq: u32::from_be_bytes([segment[4], segment[5], segment[6], segment[7]]),
            flags: segment[13],
            payload: segment[header..].to_vec(),
        }
    }

    fn tcp_flags(packet: &[u8]) -> u8 {
        let parsed = parse(packet);
        if parsed.protocol != 6 {
            return 0;
        }
        tcp_fields(&parsed.payload).flags
    }

    fn tcp_payload(packet: &[u8]) -> Vec<u8> {
        let parsed = parse(packet);
        if parsed.protocol != 6 {
            return Vec::new();
        }
        tcp_fields(&parsed.payload).payload
    }

    // -----------------------------------------------------------------------
    // TCP peer inside the tunnel
    // -----------------------------------------------------------------------

    struct TcpPeer {
        src: SocketAddr,
        dst: SocketAddr,
        seq: u32,
        ack: u32,
    }

    impl TcpPeer {
        fn new(dst: SocketAddr) -> Self {
            Self {
                src: SocketAddr::new(IpAddr::V4(STACK_IP), APP_PORT),
                dst,
                seq: 1000,
                ack: 0,
            }
        }

        fn packet(&self, flags: u8, payload: &[u8]) -> Vec<u8> {
            tcp_packet(self.src, self.dst, self.seq, self.ack, flags, payload)
        }

        fn syn(&mut self) -> Vec<u8> {
            let packet = self.packet(TCP_SYN, &[]);
            self.seq = self.seq.wrapping_add(1);
            packet
        }

        fn ack(&self) -> Vec<u8> {
            self.packet(TCP_ACK, &[])
        }

        fn data(&mut self, payload: &[u8]) -> Vec<u8> {
            let packet = self.packet(TCP_ACK, payload);
            self.seq = self.seq.wrapping_add(payload.len() as u32);
            packet
        }

        fn absorb(&mut self, packet: &[u8]) {
            let parsed = parse(packet);
            let fields = tcp_fields(&parsed.payload);
            self.ack = fields
                .seq
                .wrapping_add(fields.payload.len() as u32)
                .wrapping_add(u32::from(fields.flags & TCP_SYN != 0))
                .wrapping_add(u32::from(fields.flags & TCP_FIN != 0));
        }
    }

    fn is_synack(packet: &[u8], peer: &TcpPeer) -> bool {
        let parsed = parse(packet);
        if parsed.protocol != 6 {
            return false;
        }
        let fields = tcp_fields(&parsed.payload);
        fields.dst_port == peer.src.port()
            && fields.src_port == peer.dst.port()
            && fields.flags & (TCP_SYN | TCP_ACK) == TCP_SYN | TCP_ACK
    }

    fn handshake(tun: &FakeTun, peer: &mut TcpPeer) {
        tun.send(&peer.syn());
        let synack = tun.recv_until(|packet| is_synack(packet, peer));
        peer.absorb(&synack);
        tun.send(&peer.ack());
    }

    /// Sends `payload` in chunks and collects the echoed bytes, acknowledging
    /// everything the stack sends back.
    fn echo_payload(tun: &FakeTun, peer: &mut TcpPeer, payload: &[u8]) -> Vec<u8> {
        let mut received = Vec::with_capacity(payload.len());
        let mut sent = 0;
        for chunk in payload.chunks(500) {
            tun.send(&peer.data(chunk));
            sent += chunk.len();
            while received.len() < sent {
                let packet = tun.recv_until(|packet| {
                    parse(packet).protocol == 6 && !tcp_payload(packet).is_empty()
                });
                peer.absorb(&packet);
                tun.send(&peer.ack());
                received.extend_from_slice(&tcp_payload(&packet));
            }
        }
        received
    }

    fn spawn_echo_server() -> (SocketAddr, thread::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind echo server");
        let addr = listener.local_addr().expect("echo address");
        let thread = thread::spawn(move || {
            let Ok((mut stream, _)) = listener.accept() else {
                return;
            };
            let mut buffer = [0u8; 8192];
            loop {
                match stream.read(&mut buffer) {
                    Ok(0) | Err(_) => return,
                    Ok(read) => {
                        if stream.write_all(&buffer[..read]).is_err() {
                            return;
                        }
                    }
                }
            }
        });
        (addr, thread)
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    fn stats_json(registry: &CoreRegistry, handle: u64) -> serde_json::Value {
        let stats = registry.stats(handle).expect("stats must succeed");
        serde_json::from_str(&stats).expect("stats must be valid JSON")
    }

    #[test]
    fn stack_config_carries_ipv6_tunnel_addresses() {
        let config = parse_config(DIRECT_CONFIG).expect("valid config").config;
        let stack = stack_config(&config);
        assert_eq!(stack.mtu, 1500);
        assert_eq!(
            stack.ipv6.addr(),
            std::net::Ipv6Addr::new(0xfd00, 0, 0, 0, 0, 0, 0, 2)
        );
        assert_eq!(stack.ipv6.prefix(), 64);
        assert_eq!(
            stack.gateway_v6,
            std::net::Ipv6Addr::new(0xfd00, 0, 0, 0, 0, 0, 0, 1)
        );
    }

    #[test]
    fn stack_config_carries_the_configured_mtu() {
        let config = parse_config(DIRECT_CONFIG).expect("valid config").config;
        assert_eq!(stack_config(&config).mtu, 1500, "default MTU");

        let mtu = DIRECT_CONFIG.replacen('{', r#"{"mtu":1280,"#, 1);
        let config = parse_config(&mtu).expect("valid config").config;
        assert_eq!(stack_config(&config).mtu, 1280);
    }

    #[test]
    fn stack_config_carries_the_pacing_policy() {
        let config = parse_config(DIRECT_CONFIG).expect("valid config").config;
        let stack = stack_config(&config);
        assert_eq!(
            stack.pacing.mode,
            svwin_transport::pacing::PacingMode::Auto,
            "auto is the default"
        );

        let off = DIRECT_CONFIG.replacen('{', r#"{"pacing":"off","#, 1);
        let config = parse_config(&off).expect("valid config").config;
        assert_eq!(
            stack_config(&config).pacing.mode,
            svwin_transport::pacing::PacingMode::Off
        );

        let on = DIRECT_CONFIG.replacen('{', r#"{"pacing":"on","#, 1);
        let config = parse_config(&on).expect("valid config").config;
        assert_eq!(
            stack_config(&config).pacing.mode,
            svwin_transport::pacing::PacingMode::On
        );
    }

    #[test]
    fn stack_config_follows_the_regime() {
        use svwin_transport::regime::{DeviceClass, Regime};

        let with_class = |value: &str| {
            parse_config(&DIRECT_CONFIG.replacen(
                '{',
                &format!(r#"{{"device_class":"{value}","#),
                1,
            ))
            .expect("valid config")
            .config
        };

        let phone = stack_config(&with_class("phone"));
        let phone_params = Regime::baseline(DeviceClass::Phone).params();
        assert_eq!(phone.max_tcp_sockets, 512, "a phone keeps half the sockets");
        assert_eq!(phone.stream_budget, 16 * 1024 * 1024);
        assert_eq!(phone.tcp_accept_queue, phone_params.tcp_accept_queue);
        assert_eq!(phone.tcp_socket_buf, phone_params.tcp_socket_buf);
        assert_eq!(
            phone.max_tcp_sockets, phone_params.max_tcp_sockets,
            "every regime field reaches the stack"
        );

        let desktop = stack_config(&with_class("desktop"));
        assert_eq!(desktop.max_tcp_sockets, 1024);
        assert_eq!(desktop.stream_budget, 32 * 1024 * 1024);
        assert!(phone.max_tcp_sockets < desktop.max_tcp_sockets);
    }

    #[test]
    fn stack_config_auto_uses_the_detected_device_class() {
        use svwin_transport::regime::{DeviceClass, Regime};

        let config = parse_config(DIRECT_CONFIG).expect("valid config").config;
        let stack = stack_config(&config);
        let params = Regime::baseline(DeviceClass::detect()).params();
        assert_eq!(stack.max_tcp_sockets, params.max_tcp_sockets);
        assert_eq!(stack.stream_budget, params.stream_budget);
        assert_eq!(stack.tcp_accept_queue, params.tcp_accept_queue);
    }

    /// The TUN fd is the authority on the MTU (Android creates the interface
    /// from `VpnService.Builder`), but a descriptor without an interface - the
    /// socketpair every host test uses - must leave the config untouched.
    #[test]
    fn effective_mtu_falls_back_to_the_config_without_a_tun() {
        use std::os::fd::AsRawFd;

        let (device, _peer) = UnixDatagram::pair().expect("socketpair");
        assert_eq!(effective_mtu(9000, device.as_raw_fd()), 9000);
        assert_eq!(effective_mtu(1440, device.as_raw_fd()), 1440);
    }

    #[test]
    fn start_accepts_valid_config_v1() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("valid config starts");
        assert_ne!(handle, 0, "0 is reserved for errors on the JNI boundary");
        registry.stop(handle).expect("stop");
    }

    #[test]
    fn second_start_is_rejected_as_already_running() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("first start");
        let error = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect_err("second start fails");
        assert!(matches!(error, CoreError::AlreadyRunning));
        registry.stop(handle).expect("stop");
    }

    #[test]
    fn stop_then_start_succeeds_with_a_new_handle() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let first = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("first start");
        registry.stop(first).expect("stop");
        let second = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("start after stop");
        assert_ne!(first, second, "handles are never reused");
        registry.stop(second).expect("stop second");
    }

    /// : rebind keeps the running instance (same handle, stack and
    /// TUN untouched), reports its effect as JSON, shows up in `stats`,
    /// and rejects unknown handles so the caller falls back to a full
    /// restart. The timing lines feed ``.
    #[test]
    fn rebind_keeps_the_instance_and_reports_metrics() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("start");

        let unknown = registry.rebind(999_999, 1500).expect_err("unknown handle");
        assert!(
            matches!(unknown, CoreError::UnknownHandle(999_999)),
            "{unknown:?}"
        );

        let report: serde_json::Value =
            serde_json::from_str(&registry.rebind(handle, 1400).expect("rebind")).expect("json");
        assert_eq!(report["ok"], true, "{report}");
        assert_eq!(report["network_mtu"], 1400, "{report}");
        assert_eq!(report["rebinds"], 1, "{report}");
        assert!(report["pools_cleared"].as_u64().is_some(), "{report}");

        let stats: serde_json::Value =
            serde_json::from_str(&registry.stats(handle).expect("stats")).expect("json");
        assert_eq!(stats["net_rebinds"], 1, "{stats}");
        assert!(stats["last_rebind_ms"].as_u64().is_some(), "{stats}");

        // Timing: both operations are microsecond-scale and this binary runs
        // in parallel with the rest of the workspace, so a single wall-clock
        // sample is noise (a preempted rebind once measured 14 ms against
        // 1.5 ms for a restart). The minimum over interleaved rounds
        // estimates the intrinsic cost of each operation.
        const ROUNDS: usize = 5;
        let mut rebind_best = Duration::MAX;
        let mut restart_best = Duration::MAX;
        let mut live = handle;
        for _ in 0..ROUNDS {
            let started = Instant::now();
            registry.rebind(live, 1400).expect("timed rebind");
            rebind_best = rebind_best.min(started.elapsed());

            let started = Instant::now();
            registry.stop(live).expect("stop");
            live = registry
                .start(DIRECT_CONFIG, tun.fd(), noop())
                .expect("restart");
            restart_best = restart_best.min(started.elapsed());
            assert_ne!(live, handle, "a restart never reuses the handle");
        }
        registry.stop(live).expect("stop live");

        eprintln!(
            "T225 netchange (loopback, debug): rebind={rebind_best:?} full_restart={restart_best:?} (min of {ROUNDS})"
        );
        assert!(
            rebind_best < restart_best,
            "rebind ({rebind_best:?}) must beat stop+start ({restart_best:?})"
        );
    }

    /// : Android can report two network changes before the first fast
    /// path finishes. Overlapping rebinds must all complete (one at a time
    /// behind the per-instance gate), keep the same instance alive and be
    /// counted once each - no double drop of the same pool, no lost update.
    #[test]
    fn concurrent_rebinds_are_serialized_and_all_counted() {
        let tun = FakeTun::new();
        let registry = Arc::new(CoreRegistry::new());
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("start");
        let barrier = Arc::new(std::sync::Barrier::new(4));
        let threads: Vec<_> = (0..4)
            .map(|_| {
                let registry = Arc::clone(&registry);
                let barrier = Arc::clone(&barrier);
                thread::spawn(move || {
                    barrier.wait();
                    registry.rebind(handle, 1400).map(|_| ())
                })
            })
            .collect();
        for thread in threads {
            thread.join().expect("rebind thread").expect("rebind");
        }
        let stats: serde_json::Value =
            serde_json::from_str(&registry.stats(handle).expect("stats")).expect("json");
        assert_eq!(stats["net_rebinds"], 4, "{stats}");
        registry.stop(handle).expect("stop");
    }

    #[test]
    fn stop_unknown_handle_is_ok() {
        let registry = CoreRegistry::new();
        registry.stop(999).expect("unknown handle is a no-op");
    }

    #[test]
    fn handle_space_stops_before_it_would_turn_negative() {
        let registry = CoreRegistry::new();
        registry
            .next_handle
            .store(i64::MAX as u64, Ordering::Relaxed);
        let tun = FakeTun::new();
        let error = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect_err("no handle left");
        assert!(matches!(error, CoreError::Transport(_)), "{error:?}");
        assert!(
            registry.instances().is_empty(),
            "failed start leaks nothing"
        );
    }

    #[test]
    fn last_positive_handle_is_still_issued_and_stoppable() {
        let registry = CoreRegistry::new();
        registry
            .next_handle
            .store(i64::MAX as u64 - 1, Ordering::Relaxed);
        let tun = FakeTun::new();
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("last positive handle");
        assert_eq!(handle, i64::MAX as u64 - 1);
        assert!(jlong::try_from(handle).is_ok(), "fits a positive jlong");
        registry.stop(handle).expect("stop");
    }

    #[test]
    fn stop_is_idempotent() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("start");
        registry.stop(handle).expect("first stop");
        registry.stop(handle).expect("second stop");
    }

    /// Protector that counts how many references are still alive.
    #[derive(Debug)]
    struct ArcProbe;

    impl SocketProtector for ArcProbe {
        fn protect(&self, _fd: std::os::fd::RawFd) -> Result<(), ProtectError> {
            Ok(())
        }
    }

    #[test]
    fn stop_releases_the_protector() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let probe = Arc::new(ArcProbe);
        let protector: SharedProtector = probe.clone();
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), protector.clone())
            .expect("start");
        drop(protector);
        assert!(
            Arc::strong_count(&probe) >= 2,
            "the session holds a reference"
        );
        registry.stop(handle).expect("stop");
        assert_eq!(
            Arc::strong_count(&probe),
            1,
            "stop must release every session reference (GlobalRef on Android)"
        );
    }

    #[test]
    fn stop_joins_the_session_within_the_timeout() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("start");
        let started = Instant::now();
        registry.stop(handle).expect("stop");
        assert!(
            started.elapsed() < SHUTDOWN_TIMEOUT,
            "stop took {:?}",
            started.elapsed()
        );
        assert!(matches!(
            registry.stats(handle),
            Err(CoreError::UnknownHandle(_))
        ));
        // The teardown left nothing behind: a fresh tunnel starts on the same
        // descriptor (the original fd is still open and owned by the test).
        let second = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("restart");
        registry.stop(second).expect("stop second");
    }

    #[test]
    fn stats_reports_contract_fields() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("start");
        let stats = stats_json(&registry, handle);
        assert_eq!(stats["rx_bytes"], 0);
        assert_eq!(stats["tx_bytes"], 0);
        assert_eq!(stats["active_connections"], 0);
        assert!(stats["uptime_ms"].as_u64().is_some(), "uptime_ms is u64");
        for field in [
            "dns_queries",
            "dns_answered",
            "dns_failed",
            "udp_dropped",
            "udp_stack_dropped",
        ] {
            assert_eq!(stats[field], 0, "{field} must be reported");
        }
        registry.stop(handle).expect("stop");
    }

    #[test]
    fn dns_servers_are_accepted_from_config() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let config = r#"{"api_version":1,"outbounds":[{"protocol":"freedom"}],"dns":{"servers":["udp://127.0.0.1:5353","1.1.1.1"]}}"#;
        let handle = registry
            .start(config, tun.fd(), noop())
            .expect("DNS servers must not break startup");
        let stats = stats_json(&registry, handle);
        assert_eq!(stats["dns_queries"], 0, "no DNS traffic yet");
        registry.stop(handle).expect("stop");
    }

    #[test]
    fn dns_upstream_parses_supported_forms() {
        let parse = |server: &str| parse_dns_upstream(&server.to_string().into());
        assert_eq!(
            parse("1.1.1.1"),
            Some(Upstream::plain("1.1.1.1:53".parse().expect("address")))
        );
        assert_eq!(
            parse("udp://9.9.9.9:5353"),
            Some(Upstream::plain("9.9.9.9:5353".parse().expect("address")))
        );
        assert_eq!(
            parse("UDP://9.9.9.9:5353"),
            Some(Upstream::plain("9.9.9.9:5353".parse().expect("address"))),
            "schemes are case-insensitive"
        );
        assert!(
            matches!(
                parse("https://dns.example/dns-query"),
                Some(upstream) if matches!(upstream.target, svwin_transport::dns::UpstreamTarget::Doh(_))
            ),
            "DoH URLs are supported by the resolver"
        );
        assert_eq!(parse("tls://dns.example:853"), None);
        assert_eq!(parse("TLS://dns.example:853"), None);
        assert_eq!(parse("not an address"), None);
    }

    #[test]
    fn stats_uptime_grows() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("start");
        let first = stats_json(&registry, handle)["uptime_ms"]
            .as_u64()
            .expect("uptime_ms");
        thread::sleep(Duration::from_millis(50));
        let second = stats_json(&registry, handle)["uptime_ms"]
            .as_u64()
            .expect("uptime_ms");
        assert!(second >= first, "uptime is monotonic: {first} -> {second}");
        assert!(
            second >= first + 10,
            "uptime must grow after a 50 ms sleep: {first} -> {second}"
        );
        registry.stop(handle).expect("stop");
    }

    #[test]
    fn start_rejects_invalid_json() {
        let registry = CoreRegistry::new();
        let error = registry
            .start("{not json", -1, noop())
            .expect_err("invalid JSON");
        assert!(matches!(error, CoreError::InvalidConfig(_)));
    }

    #[test]
    fn start_rejects_missing_api_version() {
        let registry = CoreRegistry::new();
        let error = registry
            .start(r#"{"outbounds":[]}"#, -1, noop())
            .expect_err("api_version is required");
        assert!(matches!(error, CoreError::InvalidConfig(_)));
    }

    #[test]
    fn start_rejects_api_version_2() {
        let registry = CoreRegistry::new();
        let error = registry
            .start(r#"{"api_version":2}"#, -1, noop())
            .expect_err("v2 is unsupported");
        assert!(matches!(error, CoreError::UnsupportedApiVersion(2)));
    }

    #[test]
    fn start_rejects_a_negative_fd_without_leaking_a_session() {
        let registry = CoreRegistry::new();
        let error = registry
            .start(DIRECT_CONFIG, -1, noop())
            .expect_err("a negative fd cannot become a TUN");
        assert!(
            matches!(error, CoreError::Transport(_)),
            "unexpected: {error:?}"
        );
        // The failed start must leave the registry usable.
        let tun = FakeTun::new();
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("start after the rejected fd");
        registry.stop(handle).expect("stop");
    }

    #[test]
    fn start_rejects_config_without_outbounds() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let error = registry
            .start(r#"{"api_version":1}"#, tun.fd(), noop())
            .expect_err("no outbound");
        assert!(
            matches!(error, CoreError::NoOutbound),
            "unexpected: {error:?}"
        );
    }

    #[test]
    fn start_rejects_duplicate_outbound_tags() {
        let registry = CoreRegistry::new();
        let error = registry
            .start(
                r#"{"api_version":1,"outbounds":[{"protocol":"freedom"},{"protocol":"freedom"}]}"#,
                -1,
                noop(),
            )
            .expect_err("two freedom outbounds share the direct tag");
        assert!(
            matches!(error, CoreError::InvalidConfig(_)),
            "unexpected: {error:?}"
        );
    }

    #[test]
    fn start_rejects_routing_rule_with_unknown_tag() {
        let registry = CoreRegistry::new();
        let error = registry
            .start(
                r#"{"api_version":1,"outbounds":[{"protocol":"freedom"}],"routing":{"rules":[{"port":"443","outboundTag":"proxy"}]}}"#,
                -1,
                noop(),
            )
            .expect_err("the rule points at no outbound");
        assert!(
            matches!(error, CoreError::InvalidConfig(_)),
            "unexpected: {error:?}"
        );
    }

    /// Minimal v2ray `geosite.dat` with one category `TEST` holding
    /// `example.com` as a suffix domain.
    fn geosite_file() -> Vec<u8> {
        fn varint(mut value: u64) -> Vec<u8> {
            let mut out = Vec::new();
            loop {
                let byte = (value & 0x7f) as u8;
                value >>= 7;
                if value == 0 {
                    out.push(byte);
                    return out;
                }
                out.push(byte | 0x80);
            }
        }
        fn len_field(field: u32, payload: &[u8]) -> Vec<u8> {
            let mut out = varint((u64::from(field) << 3) | 2);
            out.extend(varint(payload.len() as u64));
            out.extend_from_slice(payload);
            out
        }
        let mut domain = varint(1 << 3); // field 1, varint
        domain.extend(varint(2)); // Domain.Type = Domain (suffix)
        domain.extend(len_field(2, b"example.com"));
        let mut site = len_field(1, b"TEST");
        site.extend(len_field(2, &domain));
        len_field(1, &site)
    }

    fn write_geo(name: &str, data: &[u8]) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("svwin-jni-geo-{}-{name}", std::process::id()));
        std::fs::create_dir_all(&dir).expect("temp dir");
        let path = dir.join("geosite.dat");
        std::fs::write(&path, data).expect("write geo file");
        path
    }

    #[test]
    fn start_loads_geo_data_from_config_paths() {
        let path = write_geo("load", &geosite_file());
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let config = json!({
            "api_version": 1,
            "outbounds": [
                {"tag": "direct", "protocol": "freedom"},
                {"tag": "block", "protocol": "blackhole"}
            ],
            "geo": {"geosite": path.to_string_lossy()},
            "routing": {"rules": [{"domain": ["geosite:TEST"], "outboundTag": "block"}]}
        })
        .to_string();
        let handle = registry
            .start(&config, tun.fd(), noop())
            .expect("geo config starts");
        // : the decode runs on a background thread; the live counters
        // reach 1 as soon as it lands (the tiny fixture is fast, but the
        // assertion must not depend on the race).
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            let stats = stats_json(&registry, handle);
            if stats["geosite_categories"] == 1 {
                assert_eq!(stats["geoip_categories"], 0);
                break;
            }
            assert!(
                Instant::now() < deadline,
                "geo preload never landed: {stats}"
            );
            std::thread::sleep(Duration::from_millis(10));
        }
        registry.stop(handle).expect("stop");
        std::fs::remove_dir_all(path.parent().expect("temp dir")).expect("cleanup");
    }

    #[test]
    fn start_rejects_a_missing_geo_category() {
        let path = write_geo("missing", &geosite_file());
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let config = json!({
            "api_version": 1,
            "outbounds": [{"tag": "direct", "protocol": "freedom"}],
            "geo": {"geosite": path.to_string_lossy()},
            "routing": {"rules": [{"domain": ["geosite:NO-SUCH"], "outboundTag": "direct"}]}
        })
        .to_string();
        let error = registry
            .start(&config, tun.fd(), noop())
            .expect_err("missing category must fail the start");
        assert!(
            matches!(error, CoreError::InvalidConfig(ref message) if message.contains("NO-SUCH")),
            "unexpected: {error:?}"
        );
        std::fs::remove_dir_all(path.parent().expect("temp dir")).expect("cleanup");
    }

    #[test]
    fn start_accepts_routing_rules() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let config = r#"{"api_version":1,"outbounds":[{"protocol":"freedom"},{"protocol":"blackhole"}],"routing":{"rules":[{"port":"443","outboundTag":"block"}]}}"#;
        let handle = registry
            .start(config, tun.fd(), noop())
            .expect("routing config starts");
        registry.stop(handle).expect("stop");
    }

    #[test]
    fn start_rejects_invalid_fd() {
        let registry = CoreRegistry::new();
        let error = registry
            .start(DIRECT_CONFIG, -1, noop())
            .expect_err("invalid fd");
        assert!(
            matches!(error, CoreError::Transport(_)),
            "unexpected: {error:?}"
        );
        // The failed start left no instance behind.
        let tun = FakeTun::new();
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("start after failure");
        registry.stop(handle).expect("stop");
    }

    #[test]
    fn stats_unknown_handle_is_an_error() {
        let registry = CoreRegistry::new();
        let error = registry.stats(42).expect_err("unknown handle");
        assert!(matches!(error, CoreError::UnknownHandle(42)));
    }

    #[test]
    fn ping_local_listener_returns_positive_millis() {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let port = listener.local_addr().expect("address").port();
        let registry = CoreRegistry::new();

        let elapsed = registry.ping("127.0.0.1", port, Duration::from_secs(1));
        assert!(elapsed > 0, "ping returned {elapsed}");
        assert!(elapsed < 1000, "ping returned {elapsed}");
    }

    #[test]
    fn ping_closed_port_returns_minus_one() {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let port = listener.local_addr().expect("address").port();
        drop(listener);

        let registry = CoreRegistry::new();
        assert_eq!(registry.ping("127.0.0.1", port, Duration::from_secs(1)), -1);
    }

    #[test]
    fn ping_invalid_arguments_return_minus_one() {
        let registry = CoreRegistry::new();
        assert_eq!(registry.ping("", 443, Duration::from_secs(1)), -1);
        assert_eq!(registry.ping("127.0.0.1", 0, Duration::from_secs(1)), -1);
        assert_eq!(registry.ping("127.0.0.1", 443, Duration::ZERO), -1);
    }

    #[test]
    fn ping_millis_rounds_up_and_maps_failures() {
        assert_eq!(ping_millis(None), -1, "timeout or error");
        assert_eq!(ping_millis(Some(Duration::from_nanos(1))), 1);
        assert_eq!(
            ping_millis(Some(Duration::from_micros(1_900))),
            2,
            "1.9 ms -> 2"
        );
        assert_eq!(ping_millis(Some(Duration::from_millis(3))), 3);
    }

    #[test]
    fn ping_unresolvable_host_returns_minus_one() {
        let registry = CoreRegistry::new();
        assert_eq!(
            registry.ping("no-such-host.invalid", 443, Duration::from_secs(1)),
            -1
        );
    }

    #[test]
    fn ping_from_tokio_runtime_returns_minus_one() {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .expect("test runtime");
        let registry = CoreRegistry::new();

        let result =
            runtime.block_on(async { registry.ping("127.0.0.1", 9, Duration::from_millis(50)) });

        assert_eq!(result, -1, "nested block_on must be refused, not panic");
    }

    #[derive(Debug, Default)]
    struct CountingProtector {
        calls: std::sync::atomic::AtomicUsize,
    }

    impl SocketProtector for CountingProtector {
        fn protect(&self, _fd: std::os::fd::RawFd) -> Result<(), ProtectError> {
            self.calls
                .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            Ok(())
        }
    }

    #[test]
    fn ping_uses_the_active_tunnel_protector() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let probe = Arc::new(CountingProtector::default());
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), probe.clone())
            .expect("start");
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let port = listener.local_addr().expect("address").port();

        let elapsed = registry.ping("127.0.0.1", port, Duration::from_secs(1));
        assert!(elapsed > 0, "ping returned {elapsed}");
        assert!(
            probe.calls.load(std::sync::atomic::Ordering::Relaxed) >= 1,
            "the active tunnel's protector must be applied"
        );
        registry.stop(handle).expect("stop");
    }

    fn vless_outbound_json(port: u16) -> String {
        format!(
            r#"{{"protocol":"vless","settings":{{"vnext":[{{"address":"127.0.0.1","port":{port},"users":[{{"id":"00112233-4455-6677-8899-aabbccddeeff"}}]}}]}},"streamSettings":{{"network":"tcp"}}}}"#
        )
    }

    fn wireguard_outbound_json(endpoint: &str) -> String {
        format!(
            r#"{{"protocol":"wireguard","settings":{{"secretKey":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=","peers":[{{"publicKey":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=","endpoint":"{endpoint}","allowedIPs":["0.0.0.0/0"]}}]}}}}"#
        )
    }

    fn report(json: &str) -> serde_json::Value {
        serde_json::from_str(json).expect("probe report is JSON")
    }

    /// Blocking mock VLESS server: skips the request header, reads the HTTP
    /// request and answers with a VLESS response header + 204. The TCP
    /// baseline probe shares the port, so connections without a full VLESS
    /// header are ignored and the listener stays open.
    fn spawn_vless_204() -> u16 {
        use std::io::{Read, Write};

        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let port = listener.local_addr().expect("address").port();
        std::thread::spawn(move || {
            loop {
                let Ok((mut stream, _)) = listener.accept() else {
                    return;
                };
                let mut head = [0u8; 18];
                if stream.read_exact(&mut head).is_err() {
                    continue;
                }
                let addons = usize::from(head[17]);
                let mut rest = vec![0u8; addons + 1 + 2];
                if stream.read_exact(&mut rest).is_err() {
                    continue;
                }
                let mut atyp = [0u8; 1];
                if stream.read_exact(&mut atyp).is_err() {
                    continue;
                }
                let address_len = match atyp[0] {
                    1 => 4,
                    3 => 16,
                    2 => {
                        let mut len = [0u8; 1];
                        if stream.read_exact(&mut len).is_err() {
                            continue;
                        }
                        usize::from(len[0])
                    }
                    _ => continue,
                };
                let mut address = vec![0u8; address_len];
                if stream.read_exact(&mut address).is_err() {
                    continue;
                }
                let mut request = Vec::new();
                let mut byte = [0u8; 1];
                while !request.ends_with(b"\r\n\r\n") {
                    if stream.read_exact(&mut byte).is_err() {
                        break;
                    }
                    request.push(byte[0]);
                }
                if request.ends_with(b"\r\n\r\n") {
                    let _ = stream
                        .write_all(b"\x00\x00HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n");
                }
            }
        });
        port
    }

    #[test]
    fn ping_real_probes_the_outbound() {
        let port = spawn_vless_204();
        let registry = CoreRegistry::new();

        let report = report(&registry.ping_real(
            &vless_outbound_json(port),
            "127.0.0.1",
            port,
            Duration::from_secs(2),
        ));

        assert!(report["tcp_ms"].as_i64().unwrap() >= 0, "{report}");
        assert!(report["real_ms"].as_i64().unwrap() >= 0, "{report}");
        assert!(report["error"].is_null(), "{report}");
        assert!(report["error_kind"].is_null(), "{report}");
    }

    #[test]
    fn probe_ipv6_reports_the_outbound_round_trip() {
        let port = spawn_vless_204();
        let registry = CoreRegistry::new();

        let report = report(&registry.probe_ipv6(
            &vless_outbound_json(port),
            "127.0.0.1",
            80,
            Duration::from_secs(2),
        ));

        assert_eq!(report["ok"], true, "{report}");
        assert!(report["ms"].as_i64().unwrap() >= 0, "{report}");
        assert!(report["error"].is_null(), "{report}");
    }

    #[test]
    fn probe_ipv6_rejects_bad_arguments_without_network() {
        let registry = CoreRegistry::new();

        let zero = report(&registry.probe_ipv6("{}", "127.0.0.1", 80, Duration::ZERO));
        assert_eq!(zero["ok"], false);
        assert_eq!(zero["ms"], -1);

        let host = report(&registry.probe_ipv6("{}", "not-an-ip", 80, Duration::from_millis(100)));
        assert_eq!(host["ok"], false);
        assert!(host["error"].as_str().unwrap().contains("invalid address"));

        let json =
            report(&registry.probe_ipv6("{not json", "127.0.0.1", 80, Duration::from_millis(100)));
        assert_eq!(json["ok"], false);
        assert!(json["error"].as_str().unwrap().contains("invalid outbound"));
    }

    #[test]
    fn ping_real_invalid_json_keeps_the_tcp_baseline() {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let port = listener.local_addr().expect("address").port();
        let registry = CoreRegistry::new();

        let report =
            report(&registry.ping_real("{not json", "127.0.0.1", port, Duration::from_secs(1)));

        assert!(report["tcp_ms"].as_i64().unwrap() >= 0, "{report}");
        assert_eq!(report["real_ms"], -1);
        assert!(
            report["error"]
                .as_str()
                .unwrap()
                .contains("invalid outbound")
        );
        assert_eq!(report["error_kind"], "error");
    }

    #[test]
    fn ping_real_wireguard_keeps_the_tcp_baseline() {
        // Regression: the factory cannot build WireGuard, but the server list
        // must still get the fast TCP ping instead of a permanent failure.
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let port = listener.local_addr().expect("address").port();
        let registry = CoreRegistry::new();
        let json = wireguard_outbound_json(&format!("127.0.0.1:{port}"));

        let report = report(&registry.ping_real(&json, "127.0.0.1", port, Duration::from_secs(1)));

        assert!(report["tcp_ms"].as_i64().unwrap() >= 0, "{report}");
        assert_eq!(report["real_ms"], -1, "{report}");
        assert_eq!(report["error_kind"], "unsupported", "{report}");
        assert!(
            report["error"].as_str().unwrap().contains("unsupported"),
            "{report}"
        );
    }

    #[test]
    fn ping_real_timeout_keeps_the_tcp_baseline() {
        // The endpoint accepts TCP but never answers the VLESS handshake: the
        // baseline must survive while the real probe is classified as a timeout.
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let port = listener.local_addr().expect("address").port();
        let registry = CoreRegistry::new();

        let report = report(&registry.ping_real(
            &vless_outbound_json(port),
            "127.0.0.1",
            port,
            Duration::from_millis(200),
        ));

        assert!(report["tcp_ms"].as_i64().unwrap() >= 0, "{report}");
        assert_eq!(report["real_ms"], -1, "{report}");
        assert_eq!(report["error_kind"], "timeout", "{report}");
        drop(listener);
    }

    #[test]
    fn ping_real_rejects_a_zero_timeout() {
        let registry = CoreRegistry::new();

        let report = report(&registry.ping_real(
            &vless_outbound_json(443),
            "127.0.0.1",
            443,
            Duration::ZERO,
        ));

        assert_eq!(report["tcp_ms"], -1);
        assert_eq!(report["real_ms"], -1);
        assert_eq!(report["error_kind"], "error");
        assert!(report["error"].is_string());
    }

    #[test]
    fn ping_real_from_a_tokio_runtime_reports_an_error() {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .expect("test runtime");
        let registry = CoreRegistry::new();

        let report = report(&runtime.block_on(async {
            registry.ping_real(
                &vless_outbound_json(9),
                "127.0.0.1",
                9,
                Duration::from_millis(50),
            )
        }));

        assert_eq!(report["real_ms"], -1);
        assert_eq!(report["error_kind"], "error");
        assert!(report["error"].as_str().unwrap().contains("tokio runtime"));
    }

    #[test]
    fn speed_probe_blocked_outbound_reports_no_measurement() {
        // The blackhole outbound builds fine but refuses every connection:
        // deterministic without any network access.
        let registry = CoreRegistry::new();
        let report = report(&registry.speed_probe(
            r#"{"protocol":"blackhole"}"#,
            512 * 1024,
            Duration::from_secs(1),
        ));

        assert_eq!(report["mbps"].as_f64(), Some(-1.0), "{report}");
        assert_eq!(report["bytes"], 0);
        assert_eq!(report["elapsed_ms"], -1);
        assert_eq!(report["error_kind"], "blocked", "{report}");
        assert!(report["error"].as_str().unwrap().contains("blocked"));
    }

    #[test]
    fn speed_probe_rejects_bad_arguments_without_network() {
        let registry = CoreRegistry::new();

        let zero_timeout =
            report(&registry.speed_probe(r#"{"protocol":"blackhole"}"#, 1024, Duration::ZERO));
        assert_eq!(zero_timeout["mbps"].as_f64(), Some(-1.0));
        assert_eq!(zero_timeout["error_kind"], "error");

        let invalid = report(&registry.speed_probe("{not json", 1024, Duration::from_millis(100)));
        assert_eq!(invalid["mbps"].as_f64(), Some(-1.0));
        assert_eq!(invalid["error_kind"], "error");
        assert!(
            invalid["error"]
                .as_str()
                .unwrap()
                .contains("invalid outbound"),
            "{invalid}"
        );
    }

    #[test]
    fn speed_probe_batch_keeps_order_and_isolates_failures() {
        let registry = CoreRegistry::new();
        let candidates = r#"[
            {"tag":"bad-json","outbound":{"protocol":"nope"}},
            {"tag":"blocked","outbound":{"protocol":"blackhole"}},
            {"tag":"missing-outbound"}
        ]"#;

        let text = registry.speed_probe_batch(candidates, 1024, Duration::from_secs(1));
        let reports: serde_json::Value = serde_json::from_str(&text).expect("valid JSON array");
        let reports = reports.as_array().expect("array report");

        assert_eq!(reports.len(), 3, "{text}");
        assert_eq!(reports[0]["tag"], "bad-json");
        assert_eq!(reports[0]["mbps"].as_f64(), Some(-1.0));
        assert_eq!(reports[0]["error_kind"], "error");
        assert_eq!(reports[1]["tag"], "blocked");
        assert_eq!(reports[1]["error_kind"], "blocked");
        assert_eq!(reports[2]["tag"], "missing-outbound");
        assert_eq!(reports[2]["error_kind"], "error");
        assert!(
            reports[2]["error"]
                .as_str()
                .unwrap()
                .contains("missing outbound"),
            "{}",
            reports[2]
        );
    }

    #[test]
    fn speed_probe_batch_non_array_is_an_empty_report() {
        let registry = CoreRegistry::new();
        assert_eq!(
            registry.speed_probe_batch("{}", 1024, Duration::from_secs(1)),
            "[]"
        );
        assert_eq!(
            registry.speed_probe_batch("{not json", 1024, Duration::from_secs(1)),
            "[]"
        );
        assert_eq!(
            registry.speed_probe_batch("[]", 1024, Duration::from_secs(1)),
            "[]"
        );
    }

    #[test]
    fn bandit_rank_and_record_round_trip() {
        let registry = CoreRegistry::new();
        let keys = r#"["a","b","c"]"#;
        let first: serde_json::Value =
            serde_json::from_str(&registry.bandit_rank("", keys, 3, 7)).expect("document");
        assert_eq!(first["cold"], serde_json::Value::Bool(true));
        assert_eq!(first["order"].as_array().expect("order").len(), 3);
        let mut state = first["state"].as_str().expect("state").to_owned();

        for _ in 0..10 {
            state = registry.bandit_record(&state, "a", true, 20.0, 100.0);
        }
        for _ in 0..10 {
            state = registry.bandit_record(&state, "b", false, -1.0, -1.0);
        }
        let second: serde_json::Value =
            serde_json::from_str(&registry.bandit_rank(&state, keys, 1, 7)).expect("document");
        assert_eq!(second["cold"], serde_json::Value::Bool(false));
        assert_eq!(second["order"].as_array().expect("order").len(), 1);
    }

    #[test]
    fn bandit_survives_corrupt_input() {
        let registry = CoreRegistry::new();
        let ranked: serde_json::Value =
            serde_json::from_str(&registry.bandit_rank("{not json", "{not json", 3, 1))
                .expect("document");
        assert_eq!(ranked["cold"], serde_json::Value::Bool(true));
        assert!(ranked["order"].as_array().expect("order").is_empty());
        let recorded = registry.bandit_record("", "", true, 0.0, 0.0);
        assert!(recorded.contains("\"arms\""));
        // A bare success only clears a cooldown: it creates no arm and adds
        // no neutral outcome that would dilute the speed signal.
        let state = registry.bandit_record("", "a", true, -1.0, -1.0);
        assert!(!state.contains("\"a\""));
        // A measured success is a real outcome.
        let state = registry.bandit_record(&state, "a", true, 20.0, 100.0);
        assert!(state.contains("\"a\""));
    }

    #[test]
    fn bandit_failure_cools_the_arm_and_preferred_keeps_it_last() {
        let registry = CoreRegistry::new();
        let now = now_unix_secs();
        let state = registry.bandit_record("", "a", false, -1.0, -1.0);

        let preferred: serde_json::Value =
            serde_json::from_str(&registry.bandit_preferred(&state, r#"["a","b"]"#, now))
                .expect("document");
        assert_eq!(preferred["order"], serde_json::json!(["b", "a"]));

        // The cooling arm is skipped while another one is ready.
        let ranked: serde_json::Value =
            serde_json::from_str(&registry.bandit_rank(&state, r#"["a","b"]"#, 2, 5))
                .expect("document");
        assert_eq!(ranked["order"], serde_json::json!(["b"]));

        // Every key cooling: the cooldown is not a ban, a candidate remains.
        let preferred: serde_json::Value =
            serde_json::from_str(&registry.bandit_preferred(&state, r#"["a"]"#, now))
                .expect("document");
        assert_eq!(preferred["order"], serde_json::json!(["a"]));

        // A measured success clears the cooldown.
        let healed = registry.bandit_record(&state, "a", true, 20.0, 100.0);
        let bandit = ServerBandit::from_json(&healed, 0).expect("state");
        assert!(!bandit.suspect("a", now));
    }

    #[test]
    fn speed_probe_size_is_normalized_at_the_jni_boundary() {
        assert_eq!(normalize_speed_bytes(0), DEFAULT_SPEED_BYTES);
        assert_eq!(normalize_speed_bytes(1024), 1024);
        assert_eq!(normalize_speed_bytes(usize::MAX), MAX_SPEED_BYTES);
    }

    #[test]
    fn speed_error_kinds_are_reported() {
        assert_eq!(speed_error_kind(&SpeedError::Timeout), "timeout");
        assert_eq!(speed_error_kind(&SpeedError::Cancelled), "cancelled");
        assert_eq!(
            speed_error_kind(&SpeedError::Outbound(OutboundError::Blocked)),
            "blocked"
        );
        assert_eq!(speed_error_kind(&SpeedError::InvalidBytes(0)), "error");
    }

    #[test]
    fn probe_error_kinds_are_reported() {
        assert_eq!(ping_error_kind(&PingError::Timeout), "timeout");
        assert_eq!(
            ping_error_kind(&PingError::Outbound(OutboundError::Unsupported(
                "wireguard".to_string()
            ))),
            "unsupported"
        );
        assert_eq!(outbound_error_kind(&OutboundError::Blocked), "blocked");
        assert_eq!(
            ping_error_kind(&PingError::Io(std::io::Error::other("x"))),
            "error"
        );
    }

    #[test]
    fn concurrent_start_has_exactly_one_winner() {
        let tun = FakeTun::new();
        let fd = tun.fd();
        let registry = Arc::new(CoreRegistry::new());
        let barrier = Arc::new(std::sync::Barrier::new(2));
        let mut threads = Vec::new();
        for _ in 0..2 {
            let registry = Arc::clone(&registry);
            let barrier = Arc::clone(&barrier);
            threads.push(thread::spawn(move || {
                barrier.wait();
                registry.start(DIRECT_CONFIG, fd, noop())
            }));
        }
        let results: Vec<_> = threads
            .into_iter()
            .map(|thread| thread.join().expect("thread must not panic"))
            .collect();
        let successes: Vec<u64> = results
            .iter()
            .filter_map(|result| result.as_ref().ok().copied())
            .collect();
        let already_running = results
            .iter()
            .filter(|result| matches!(result, Err(CoreError::AlreadyRunning)))
            .count();
        assert_eq!(successes.len(), 1, "exactly one start wins");
        assert_eq!(already_running, 1, "the loser sees AlreadyRunning");
        registry.stop(successes[0]).expect("stop winner");
    }

    #[test]
    fn tcp_echo_roundtrip_through_stack() {
        let tun = FakeTun::new();
        let (server, server_thread) = spawn_echo_server();
        let registry = CoreRegistry::new();
        let handle = registry
            .start(DIRECT_CONFIG, tun.fd(), noop())
            .expect("start");

        let mut peer = TcpPeer::new(server);
        handshake(&tun, &mut peer);
        let echoed = echo_payload(&tun, &mut peer, b"hello through the tunnel");
        assert_eq!(echoed, b"hello through the tunnel");

        let stats = stats_json(&registry, handle);
        assert!(stats["rx_bytes"].as_u64().expect("rx_bytes") > 0);
        assert!(stats["tx_bytes"].as_u64().expect("tx_bytes") > 0);
        assert_eq!(stats["active_connections"], 1, "one TCP connection is open");

        registry.stop(handle).expect("stop");
        server_thread.join().expect("echo server thread");
    }

    /// Jumbo MTU is the Android-available substitute for GSO (): the
    /// stack is sized from `config.mtu`, so a 9000-byte interface must not
    /// break addressing, MSS, rings or the relay. The TUN here is still the
    /// packet-preserving socketpair; only the stack's MTU changes.
    #[test]
    fn tcp_echo_roundtrip_through_stack_with_jumbo_mtu() {
        let tun = FakeTun::new();
        let (server, server_thread) = spawn_echo_server();
        let registry = CoreRegistry::new();
        let config = DIRECT_CONFIG.replacen('{', r#"{"mtu":9000,"#, 1);
        let handle = registry.start(&config, tun.fd(), noop()).expect("start");

        let mut peer = TcpPeer::new(server);
        handshake(&tun, &mut peer);
        let echoed = echo_payload(&tun, &mut peer, b"hello through a jumbo tunnel");
        assert_eq!(echoed, b"hello through a jumbo tunnel");

        registry.stop(handle).expect("stop");
        server_thread.join().expect("echo server thread");
    }

    #[test]
    fn block_outbound_closes_connection() {
        let tun = FakeTun::new();
        let registry = CoreRegistry::new();
        let handle = registry
            .start(BLOCK_CONFIG, tun.fd(), noop())
            .expect("start");

        let dst = SocketAddr::new(IpAddr::V4(Ipv4Addr::new(192, 0, 2, 1)), 443);
        let mut peer = TcpPeer::new(dst);
        handshake(&tun, &mut peer);

        // The relay cannot connect and aborts the tunnel stream: the app sees
        // a RST instead of a hanging or half-closed connection.
        let rst = tun
            .recv_until(|packet| parse(packet).protocol == 6 && tcp_flags(packet) & TCP_RST != 0);
        assert_eq!(tcp_fields(&parse(&rst).payload).dst_port, peer.src.port());
        registry.stop(handle).expect("stop");
    }
}
