//! JNI-граница Android ↔ Rust-ядро (`contracts/jni.md`).
//!
//! The layer is deliberately thin: all logic lives in [`core`] and is tested on
//! the host without a JVM. `unsafe` is limited to the `#[unsafe(no_mangle)]`
//! attribute on the exported symbols: the JVM resolves them by name, so their
//! signatures must match `su.svwin.core.NativeCore` in Kotlin.

pub mod core;
pub mod diagnostics;
pub mod protector;
pub mod subscription;

// Global allocator for the Android .so ():
// jemalloc by default in release builds. Android-only: the host build is
// a test harness for this layer and always uses the system allocator.
// At most one `allocator-*` feature may be enabled.
#[cfg(all(feature = "allocator-mimalloc", feature = "allocator-jemalloc"))]
compile_error!("enable at most one allocator-* feature");
#[cfg(all(feature = "allocator-mimalloc", feature = "allocator-snmalloc"))]
compile_error!("enable at most one allocator-* feature");
#[cfg(all(feature = "allocator-jemalloc", feature = "allocator-snmalloc"))]
compile_error!("enable at most one allocator-* feature");

#[cfg(all(
    feature = "allocator-mimalloc",
    target_os = "android",
    not(debug_assertions)
))]
#[global_allocator]
static GLOBAL: mimalloc::MiMalloc = mimalloc::MiMalloc;

#[cfg(all(
    feature = "allocator-jemalloc",
    target_os = "android",
    not(debug_assertions)
))]
#[global_allocator]
static GLOBAL: tikv_jemallocator::Jemalloc = tikv_jemallocator::Jemalloc;

#[cfg(all(
    feature = "allocator-snmalloc",
    target_os = "android",
    not(debug_assertions)
))]
#[global_allocator]
static GLOBAL: snmalloc_rs::SnMalloc = snmalloc_rs::SnMalloc;

// : jemalloc options embedded in the Android .so, the same policy the
// desktop applies in `svwin-desktop/src/main.rs` (): dirty and muzzy pages
// are returned to the OS after one second instead of the ten-second default,
// on jemalloc's background thread. A VPN process that goes idle after a burst
// then drops back to its baseline PSS without waiting for the next
// allocation. No idle purge timer is added on Android: decay already runs
// without a following allocation, and a periodic wakeup would fight Doze.
#[cfg(all(
    feature = "allocator-jemalloc",
    target_os = "android",
    not(debug_assertions)
))]
mod jemalloc_options {
    use std::ffi::c_char;

    const CONFIG: &[u8] = b"background_thread:true,dirty_decay_ms:1000,muzzy_decay_ms:1000\0";
    // SAFETY: NUL-terminated bytes with static storage, read by jemalloc
    // before any allocation as a `const char *`.
    const CONF: &c_char = unsafe { &*CONFIG.as_ptr().cast() };

    // jemalloc-sys is built with the `_rjem_` symbol prefix on this target;
    // an unprefixed build reads the plain symbol, so both are provided.
    #[unsafe(export_name = "_rjem_malloc_conf")]
    static PREFIXED: Option<&c_char> = Some(CONF);
    #[unsafe(export_name = "malloc_conf")]
    static UNPREFIXED: Option<&c_char> = Some(CONF);
}

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{Arc, LazyLock};
use std::time::Duration;

use jni::JNIEnv;
use jni::objects::{JObject, JString};
use jni::sys::{jboolean, jdouble, jint, jlong};

use crate::core::{CoreError, CoreRegistry};
use crate::protector::JniProtector;
use crate::subscription::{SubscriptionError, exception_class};

use svwin_core::outbound::{NoopProtector, SharedProtector};

/// Version string reported to Kotlin.
const VERSION: &str = env!("CARGO_PKG_VERSION");

/// Process-wide registry shared by all JNI entry points.
static REGISTRY: LazyLock<CoreRegistry> = LazyLock::new(CoreRegistry::new);

/// Maps [`CoreError`] to the exception classes from `contracts/jni.md`.
fn throw_core_error(env: &mut JNIEnv<'_>, error: &CoreError) {
    let (class, message) = match error {
        CoreError::InvalidConfig(_) | CoreError::UnsupportedApiVersion(_) => {
            ("java/lang/IllegalArgumentException", error.to_string())
        }
        CoreError::AlreadyRunning
        | CoreError::UnknownHandle(_)
        | CoreError::Transport(_)
        | CoreError::Outbound(_)
        | CoreError::NoOutbound => ("java/lang/IllegalStateException", error.to_string()),
    };
    // Nothing can be done if throwing fails (VM shutting down or an exception
    // is already pending), so the error is deliberately dropped.
    let _ = env.throw_new(class, message);
}

/// Copies a Java string into Rust; throws and returns `None` on failure.
///
/// A null reference is rejected explicitly: Kotlin declares these parameters
/// non-null, but a Java/reflection caller can still pass null, and relying on
/// `get_string` to turn that into an error would leave the outcome to the
/// VM's null handling inside `GetObjectClass`.
fn string_from_java(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Option<String> {
    if value.is_null() {
        let _ = env.throw_new(
            "java/lang/IllegalArgumentException",
            "string argument must not be null",
        );
        return None;
    }
    match env.get_string(value) {
        Ok(text) => Some(text.into()),
        Err(error) => {
            let _ = env.throw_new(
                "java/lang/IllegalArgumentException",
                format!("argument is not a valid Java string: {error}"),
            );
            None
        }
    }
}

/// Creates a Java string; throws and returns `null` on failure.
fn string_to_java<'local>(env: &mut JNIEnv<'local>, value: &str) -> JString<'local> {
    match env.new_string(value) {
        Ok(string) => string,
        Err(error) => {
            let _ = env.throw_new(
                "java/lang/RuntimeException",
                format!("cannot allocate a Java string: {error}"),
            );
            JString::default()
        }
    }
}

/// Human-readable detail of one caught panic payload.
fn panic_detail(payload: &(dyn std::any::Any + Send)) -> String {
    payload
        .downcast_ref::<&str>()
        .map(|text| (*text).to_owned())
        .or_else(|| payload.downcast_ref::<String>().cloned())
        .unwrap_or_else(|| "unknown panic".to_owned())
}

/// Runs `body`, converting a panic into its detail string.
///
/// Only meaningful in unwind builds: under `panic=abort` a panic never
/// reaches `catch_unwind`. The Android library is therefore built with the
/// `android-release` profile (`panic = "unwind"`, workspace `Cargo.toml`);
/// the desktop release profile keeps `panic=abort` ().
fn catch_panic<T>(body: impl FnOnce() -> T) -> Result<T, String> {
    catch_unwind(AssertUnwindSafe(body)).map_err(|payload| panic_detail(payload.as_ref()))
}

/// Runs `body`, turning a panic into a Java `RuntimeException`.
///
/// A panic must never unwind across the FFI boundary (that is undefined
/// behaviour), so every exported function goes through this guard. The panic
/// is also logged (release keeps warn+, so `log::error` lands in the ring
/// buffer behind `dumpLogs`) instead of surfacing only as an exception the
/// caller may swallow.
fn jni_guard<'env, T>(
    env: &mut JNIEnv<'env>,
    fallback: T,
    body: impl FnOnce(&mut JNIEnv<'env>) -> T,
) -> T {
    // Every JNI entry point installs the diagnostics logger once, so lines
    // from any core call end up in the ring buffer exported by `dumpLogs`.
    diagnostics::init();
    match catch_panic(|| body(&mut *env)) {
        Ok(value) => value,
        Err(detail) => {
            log::error!("panic in svwin-jni native code: {detail}");
            let _ = env.throw_new(
                "java/lang/RuntimeException",
                format!("panic in svwin-jni native code: {detail}"),
            );
            fallback
        }
    }
}

/// `su.svwin.core.NativeCore.version(): String`
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.version`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_version<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> JString<'local> {
    jni_guard(&mut env, JString::default(), |env| {
        string_to_java(env, VERSION)
    })
}

/// `su.svwin.core.NativeCore.dumpLogs(): String`
///
/// Returns the in-memory diagnostics ring buffer (oldest first, redacted):
/// the last info/warn/error lines of the Rust core. Never contains HWID,
/// UUID, URLs with their token, or credentials.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_dumpLogs<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> JString<'local> {
    jni_guard(&mut env, JString::default(), |env| {
        string_to_java(env, &diagnostics::dump_logs())
    })
}

/// `su.svwin.core.NativeCore.initPlatformTls(context: Context)`
///
/// Hands the Android application context to `rustls-platform-verifier` so
/// native TLS connections validate against the system trust store. Must run
/// before the first TLS connection in the process; repeated calls are no-ops.
///
/// The verifier release is built on jni 0.22 while this crate uses jni 0.21,
/// so the call bridges the raw pointers of the current JNI frame instead of
/// forcing one jni version on either side.
#[cfg(target_os = "android")]
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.initPlatformTls`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
// The raw JNI pointers are only bridged inside this live JNI frame.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_initPlatformTls<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    context: JObject<'local>,
) {
    jni_guard(&mut env, (), |env| {
        use jni022::errors::ThrowRuntimeExAndDefault;

        // A null context would be bridged straight into the verifier, whose
        // failure mode inside the dependency is a panic (contracts/jni.md);
        // reject it as a caller error instead.
        if context.is_null() {
            let _ = env.throw_new(
                "java/lang/NullPointerException",
                "initPlatformTls context must not be null",
            );
            return;
        }
        let raw_env: *mut jni022::sys::JNIEnv = env.get_raw().cast();
        let raw_context: jni022::sys::jobject = context.as_raw().cast();
        // SAFETY: both pointers belong to the live JNI frame of this call and
        // the bridged environment never outlives it.
        let mut unowned = unsafe { jni022::EnvUnowned::from_raw(raw_env) };
        unowned
            .with_env_no_catch(|env22| {
                // SAFETY: context is a local reference of this same frame.
                let context22 = unsafe { jni022::objects::JObject::from_raw(env22, raw_context) };
                rustls_platform_verifier::android::init_with_env(env22, context22)
            })
            .resolve::<ThrowRuntimeExAndDefault>();
    })
}

/// Pins `service` for the tunnel lifetime and returns a protector for it.
///
/// A null object means "no protection" (host runs and tests); on Android the
/// caller always passes the `VpnService` that owns the TUN descriptor.
fn shared_protector(
    env: &mut JNIEnv<'_>,
    service: &JObject<'_>,
) -> Result<SharedProtector, CoreError> {
    if service.is_null() {
        return Ok(Arc::new(NoopProtector));
    }
    let vm = env
        .get_java_vm()
        .map_err(|error| CoreError::Transport(format!("cannot access the Java VM: {error}")))?;
    let service = env.new_global_ref(service).map_err(|error| {
        CoreError::Transport(format!("cannot pin the VpnService object: {error}"))
    })?;
    Ok(Arc::new(JniProtector::new(vm, service)))
}

/// `su.svwin.core.NativeCore.startVpn(fd: Int, configJson: String, protector: VpnService?): Long`
///
/// `fd` belongs to `VpnService` (`contracts/jni.md` rule 1): Rust duplicates it
/// for the tunnel but never closes the original. `protector` is the service
/// used for `VpnService.protect(fd)` on outbound sockets; the global reference
/// is released by `stop`. Returns `0` on error, as the contract specifies.
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.startVpn`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_startVpn<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    fd: jint,
    config: JString<'local>,
    service: JObject<'local>,
) -> jlong {
    jni_guard(&mut env, 0, |env| {
        let Some(config) = string_from_java(env, &config) else {
            return 0;
        };
        let protector = match shared_protector(env, &service) {
            Ok(protector) => protector,
            Err(error) => {
                throw_core_error(env, &error);
                return 0;
            }
        };
        match REGISTRY.start(&config, fd, protector) {
            // `start` never issues a handle above `i64::MAX`, so the cast is
            // exact and the result stays positive.
            Ok(handle) => {
                log::info!("VPN started: handle={handle}");
                handle as jlong
            }
            Err(error) => {
                log::warn!("VPN start failed: {error}");
                throw_core_error(env, &error);
                0
            }
        }
    })
}

/// `su.svwin.core.NativeCore.stop(handle: Long)`
///
/// Idempotent: unknown handles are ignored, so Kotlin can call it from
/// `onDestroy` without tracking state.
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.stop`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_stop<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    jni_guard(&mut env, (), |_env| {
        // Negative values can never be issued handles; stop stays a no-op.
        if let Ok(handle) = u64::try_from(handle) {
            match REGISTRY.stop(handle) {
                Ok(()) => log::info!("VPN stopped: handle={handle}"),
                Err(error) => log::warn!("VPN stop failed: handle={handle}: {error}"),
            }
        }
    });
}

/// `su.svwin.core.NativeCore.rebind(handle: Long, networkMtu: Int): String`
///
/// Network-change fast path (`contracts/jni.md`): reopens pooled
/// physical sockets under the live tunnel after a Wi-Fi <-> LTE switch,
/// without restarting the TUN or the stack. Returns the JSON report
/// `{ok, elapsed_ms, tunnels_dropped, pools_cleared,
/// quic_sockets_rebound, quic_rebind_failures, network_mtu, rebinds}`.
/// An unknown handle throws `IllegalStateException` — the caller must
/// treat failure of this call as "fall back to a full tunnel restart".
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.rebind`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_rebind<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    network_mtu: jint,
) -> JString<'local> {
    jni_guard(&mut env, JString::default(), |env| {
        let Ok(handle) = u64::try_from(handle) else {
            let _ = env.throw_new(
                "java/lang/IllegalArgumentException",
                format!("handle must be non-negative, got {handle}"),
            );
            return JString::default();
        };
        let network_mtu = u32::try_from(network_mtu).unwrap_or(0);
        match REGISTRY.rebind(handle, network_mtu) {
            Ok(report) => string_to_java(env, &report),
            Err(error) => {
                log::warn!("network rebind failed: handle={handle}: {error}");
                throw_core_error(env, &error);
                JString::default()
            }
        }
    })
}

/// `su.svwin.core.NativeCore.stats(handle: Long): String`
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.stats`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_stats<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> JString<'local> {
    jni_guard(&mut env, JString::default(), |env| {
        let Ok(handle) = u64::try_from(handle) else {
            let _ = env.throw_new(
                "java/lang/IllegalArgumentException",
                format!("handle must be non-negative, got {handle}"),
            );
            return JString::default();
        };
        match REGISTRY.stats(handle) {
            Ok(stats) => string_to_java(env, &stats),
            Err(error) => {
                throw_core_error(env, &error);
                JString::default()
            }
        }
    })
}

/// `su.svwin.core.NativeCore.ping(host: String, port: Int, timeoutMs: Long): Long`
///
/// TCP-connect probe used by the server list (latency badge and filtering).
/// Returns the connect time in milliseconds, or `-1` on timeout/failure. The
/// active tunnel's protector is applied when one is running. Blocking: Kotlin
/// must call it from a background thread.
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.ping`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_ping<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    host: JString<'local>,
    port: jint,
    timeout_ms: jlong,
) -> jlong {
    jni_guard(&mut env, -1, |env| {
        let Some(host) = string_from_java(env, &host) else {
            return -1;
        };
        let Ok(port) = u16::try_from(port) else {
            return -1;
        };
        let Ok(timeout_ms) = u64::try_from(timeout_ms) else {
            return -1;
        };
        REGISTRY.ping(&host, port, Duration::from_millis(timeout_ms))
    })
}

/// `su.svwin.core.NativeCore.pingReal(outboundJson: String, host: String, port: Int, timeoutMs: Long): String`
///
/// Realistic latency probe for the server list: TCP baseline to `host:port`
/// plus the full outbound handshake and an HTTP `GET /generate_204`, as JSON
/// `{"tcp_ms": Long, "real_ms": Long, "error": String|null, "error_kind": String|null}`.
/// `-1` marks a failed probe. The active tunnel's protector is applied when
/// one is running. Blocking: Kotlin must call it from a background thread.
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.pingReal`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_pingReal<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    outbound_json: JString<'local>,
    host: JString<'local>,
    port: jint,
    timeout_ms: jlong,
) -> JString<'local> {
    jni_guard(&mut env, JString::default(), |env| {
        let Some(outbound_json) = string_from_java(env, &outbound_json) else {
            return JString::default();
        };
        let Some(host) = string_from_java(env, &host) else {
            return JString::default();
        };
        let port = u16::try_from(port).unwrap_or(0);
        let timeout = Duration::from_millis(u64::try_from(timeout_ms).unwrap_or(0));
        let result = REGISTRY.ping_real(&outbound_json, &host, port, timeout);
        string_to_java(env, &result)
    })
}

/// `su.svwin.core.NativeCore.probeIpv6(outboundJson: String, host: String, port: Int, timeoutMs: Long): String`
///
/// IPv6 egress capability probe: dials the IP literal `host:port` through the
/// outbound and returns JSON `{"ok": Boolean, "ms": Long, "error": String?}`.
/// `ms` is `-1` on failure. The active tunnel's protector is applied when one
/// is running. Blocking: Kotlin must call it from a background thread.
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.probeIpv6`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_probeIpv6<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    outbound_json: JString<'local>,
    host: JString<'local>,
    port: jint,
    timeout_ms: jlong,
) -> JString<'local> {
    jni_guard(&mut env, JString::default(), |env| {
        let Some(outbound_json) = string_from_java(env, &outbound_json) else {
            return JString::default();
        };
        let Some(host) = string_from_java(env, &host) else {
            return JString::default();
        };
        let port = u16::try_from(port).unwrap_or(0);
        let timeout = Duration::from_millis(u64::try_from(timeout_ms).unwrap_or(0));
        let result = REGISTRY.probe_ipv6(&outbound_json, &host, port, timeout);
        string_to_java(env, &result)
    })
}

/// `su.svwin.core.NativeCore.speedProbe(outboundJson: String, bytes: Int, timeoutMs: Long): String`
///
/// Download-throughput probe for one server: opens the outbound in
/// `outboundJson`, downloads `bytes` from the neutral speed endpoint and
/// returns JSON `{"mbps": Double, "bytes": Long, "elapsed_ms": Long,
/// "error": String|null, "error_kind": String|null}`. `mbps` is `-1` when
/// no measurement was possible. `bytes <= 0` selects the default probe
/// size (512 KiB); oversized values are clamped. The active tunnel's
/// protector is applied when one is running. Blocking: Kotlin must call
/// it from a background thread.
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.speedProbe`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_speedProbe<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    outbound_json: JString<'local>,
    bytes: jint,
    timeout_ms: jlong,
) -> JString<'local> {
    jni_guard(&mut env, JString::default(), |env| {
        let Some(outbound_json) = string_from_java(env, &outbound_json) else {
            return JString::default();
        };
        let bytes = usize::try_from(bytes).unwrap_or(0);
        let timeout = Duration::from_millis(u64::try_from(timeout_ms).unwrap_or(0));
        let result = REGISTRY.speed_probe(&outbound_json, bytes, timeout);
        string_to_java(env, &result)
    })
}

/// `su.svwin.core.NativeCore.speedProbeBatch(candidatesJson: String, bytes: Int, timeoutMs: Long): String`
///
/// Batch throughput probe: `candidatesJson` is a JSON array of
/// `{"tag": String, "outbound": <raw outbound object>}`; at most three
/// probes run in parallel. Returns a JSON array in candidate order of
/// `{"tag": String, "mbps": Double, "bytes": Long, "elapsed_ms": Long,
/// "error": String|null, "error_kind": String|null}` (`mbps` `-1` and the
/// error fields set per failed candidate; `[]` for a non-array document).
/// Blocking: Kotlin must call it from a background thread.
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.speedProbeBatch`; the signature uses JNI
// types with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_speedProbeBatch<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    candidates_json: JString<'local>,
    bytes: jint,
    timeout_ms: jlong,
) -> JString<'local> {
    jni_guard(&mut env, JString::default(), |env| {
        let Some(candidates_json) = string_from_java(env, &candidates_json) else {
            return JString::default();
        };
        let bytes = usize::try_from(bytes).unwrap_or(0);
        let timeout = Duration::from_millis(u64::try_from(timeout_ms).unwrap_or(0));
        let result = REGISTRY.speed_probe_batch(&candidates_json, bytes, timeout);
        string_to_java(env, &result)
    })
}

/// `su.svwin.core.NativeCore.banditRank(stateJson: String, keysJson: String, count: Int, seed: Long): String`
///
/// One Thompson-sampling decision of full auto mode over the persisted state
/// in `stateJson`: returns `{"state": String, "order": [String],
/// "cold": Boolean}` (the updated state to persist, the sampled keys
/// best-first, and whether the posterior is still too cold to trust).
/// Corrupt inputs never throw: they start a cold selector.
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.banditRank`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_banditRank<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    state_json: JString<'local>,
    keys_json: JString<'local>,
    count: jint,
    seed: jlong,
) -> JString<'local> {
    jni_guard(&mut env, JString::default(), |env| {
        let Some(state_json) = string_from_java(env, &state_json) else {
            return JString::default();
        };
        let Some(keys_json) = string_from_java(env, &keys_json) else {
            return JString::default();
        };
        let count = usize::try_from(count).unwrap_or(0);
        let result = REGISTRY.bandit_rank(&state_json, &keys_json, count, seed as u64);
        string_to_java(env, &result)
    })
}

/// `su.svwin.core.NativeCore.banditRecord(stateJson: String, key: String, success: Boolean, mbps: Double, rttMs: Double): String`
///
/// Records one finished attempt into the bandit state and returns the
/// updated state document. `mbps`/`rttMs` are negative when unknown.
/// Never throws.
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.banditRecord`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_banditRecord<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    state_json: JString<'local>,
    key: JString<'local>,
    success: jboolean,
    mbps: jdouble,
    rtt_ms: jdouble,
) -> JString<'local> {
    jni_guard(&mut env, JString::default(), |env| {
        let Some(state_json) = string_from_java(env, &state_json) else {
            return JString::default();
        };
        let Some(key) = string_from_java(env, &key) else {
            return JString::default();
        };
        let result = REGISTRY.bandit_record(&state_json, &key, success != 0, mbps, rtt_ms);
        string_to_java(env, &result)
    })
}

/// `su.svwin.core.NativeCore.banditPreferred(stateJson: String, keysJson: String, nowSecs: Long): String`
///
/// Deterministic preference order of the failover candidates over the
/// persisted bandit state: returns `{"order": [String], "cold": Boolean}`.
/// A server cooling down after a live failure goes last; when every key is
/// cooling the soonest-expiring one is still first. Corrupt inputs never
/// throw: they give a cold ranking in input order.
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.banditPreferred`; the signature uses JNI
// types with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_banditPreferred<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    state_json: JString<'local>,
    keys_json: JString<'local>,
    now_secs: jlong,
) -> JString<'local> {
    jni_guard(&mut env, JString::default(), |env| {
        let Some(state_json) = string_from_java(env, &state_json) else {
            return JString::default();
        };
        let Some(keys_json) = string_from_java(env, &keys_json) else {
            return JString::default();
        };
        let now_secs = u64::try_from(now_secs).unwrap_or(0);
        let result = REGISTRY.bandit_preferred(&state_json, &keys_json, now_secs);
        string_to_java(env, &result)
    })
}

/// Maps a [`SubscriptionError`] to the exception classes from
/// `contracts/jni.md`.
fn throw_subscription_error(env: &mut JNIEnv<'_>, error: &SubscriptionError) {
    let _ = env.throw_new(exception_class(error), error.to_string());
}

/// `su.svwin.core.NativeCore.loadSubscription(url: String, identityJson: String): String`
///
/// Blocking (network I/O): Kotlin must call it from a background thread that
/// is not inside a tokio runtime; see `contracts/jni.md`.
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.loadSubscription`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_loadSubscription<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    url: JString<'local>,
    identity_json: JString<'local>,
) -> JString<'local> {
    jni_guard(&mut env, JString::default(), |env| {
        let Some(url) = string_from_java(env, &url) else {
            return JString::default();
        };
        let Some(identity_json) = string_from_java(env, &identity_json) else {
            return JString::default();
        };
        match subscription::load_subscription_json(&url, &identity_json) {
            Ok(response) => {
                log::info!("subscription loaded");
                string_to_java(env, &response)
            }
            Err(error) => {
                // The error text never carries the URL or HWID (contracts/jni.md).
                log::warn!("subscription load failed: {error}");
                throw_subscription_error(env, &error);
                JString::default()
            }
        }
    })
}

/// `su.svwin.core.NativeCore.parseSubscription(bodyBase64: String, headersJson: String, identityJson: String): String`
///
/// Offline variant for a pasted body; CPU-bound, callable from any thread.
// SAFETY: `no_mangle` exports exactly the JNI symbol the JVM looks up
// for `su.svwin.core.NativeCore.parseSubscription`; the signature uses JNI types
// with the C ABI and the body is panic-guarded by `jni_guard`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_su_svwin_core_NativeCore_parseSubscription<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    body_base64: JString<'local>,
    headers_json: JString<'local>,
    identity_json: JString<'local>,
) -> JString<'local> {
    jni_guard(&mut env, JString::default(), |env| {
        let Some(body_base64) = string_from_java(env, &body_base64) else {
            return JString::default();
        };
        let Some(headers_json) = string_from_java(env, &headers_json) else {
            return JString::default();
        };
        let Some(identity_json) = string_from_java(env, &identity_json) else {
            return JString::default();
        };
        match subscription::parse_subscription_json(&body_base64, &headers_json, &identity_json) {
            Ok(response) => {
                log::info!("subscription parsed");
                string_to_java(env, &response)
            }
            Err(error) => {
                log::warn!("subscription parse failed: {error}");
                throw_subscription_error(env, &error);
                JString::default()
            }
        }
    })
}

#[cfg(test)]
mod tests {
    use super::{catch_panic, panic_detail};

    #[test]
    fn catch_panic_returns_the_body_value() {
        assert_eq!(catch_panic(|| 42), Ok(42));
    }

    #[test]
    fn catch_panic_reports_str_and_string_payloads() {
        assert_eq!(
            catch_panic(|| panic!("boom")),
            Err("boom".to_owned()),
            "static panic message"
        );
        assert_eq!(
            catch_panic(|| panic!("{}", "owned boom")),
            Err("owned boom".to_owned()),
            "formatted panic message"
        );
    }

    #[test]
    fn catch_panic_reports_unknown_payloads_without_panicking() {
        // A non-string payload (e.g. panic_any(7)) has no readable detail,
        // but catching it must still yield the fallback marker, not abort.
        assert_eq!(
            catch_panic(|| std::panic::panic_any(7_i32)),
            Err("unknown panic".to_owned())
        );
    }

    #[test]
    fn panic_detail_reads_each_payload_kind() {
        let text: Box<dyn std::any::Any + Send> = Box::new("static");
        assert_eq!(panic_detail(text.as_ref()), "static");
        let owned: Box<dyn std::any::Any + Send> = Box::new("owned".to_owned());
        assert_eq!(panic_detail(owned.as_ref()), "owned");
        let other: Box<dyn std::any::Any + Send> = Box::new(7_i32);
        assert_eq!(panic_detail(other.as_ref()), "unknown panic");
    }
}
