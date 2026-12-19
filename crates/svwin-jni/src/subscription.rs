//! Subscription loading and parsing behind the JNI surface.
//!
//! [`load_subscription_json`] fetches a subscription URL and
//! [`parse_subscription_json`] handles an offline body; both return the
//! `subscription-loaded-v1` JSON documented in `contracts/jni.md`.
//!
//! Both entry points are blocking and may perform network I/O, so Kotlin calls
//! them from a background thread. Network work runs on the process-wide tokio
//! runtime shared with the tunnel through `Handle::block_on`; a call made from
//! a thread that is already inside a tokio runtime is rejected instead of
//! panicking.

use std::fmt;
use std::future::Future;

use base64::Engine as _;
use base64::engine::general_purpose::{STANDARD, STANDARD_NO_PAD, URL_SAFE, URL_SAFE_NO_PAD};
use serde_json::{Value, json};
use svwin_core::hwid::{HwidChannelMode, HwidSendPolicy, HwidSendSettings, hwid_channel_header};
use svwin_core::subscription::{LoadedSubscription, PipelineError, load_subscription};
use svwin_identity::{HwidMode, IdentityConfig};
use svwin_proto::config::OutboundConfig;
use svwin_subscription::{
    FetchedSubscription, HappHeaders, MetaParams, SubFetchError, SubFetchOptions,
    fetch_subscription_raw, parse_meta,
};
use tokio::runtime::Handle;
use url::{Host, Url};

use crate::core::runtime_handle;

/// Major version of the subscription JNI schemas (`contracts/jni.md`).
pub const SUBSCRIPTION_API_VERSION: u64 = 1;

/// Errors of the subscription JNI entry points.
///
/// [`exception_class`] maps them to the Java exception classes of
/// `contracts/jni.md`: caller data is an `IllegalArgumentException`, the
/// environment (network, HTTP status, runtime) an `IllegalStateException`.
#[derive(Debug)]
pub enum SubscriptionError {
    /// Caller data is malformed or unsupported: URL syntax, base64, JSON,
    /// identity settings, an empty or unparseable subscription.
    InvalidInput(String),
    /// `identityJson.api_version` is a major this build does not know.
    UnsupportedApiVersion(u64),
    /// The server answered with a non-success HTTP status.
    Http { status: u16 },
    /// Transport-level failure: DNS, TLS, connection, timeout.
    Network(String),
    /// The response body exceeded the fetch limit.
    TooLarge,
    /// The shared runtime is unavailable or the call is nested in one.
    Runtime(String),
}

impl fmt::Display for SubscriptionError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidInput(message) => f.write_str(message),
            Self::UnsupportedApiVersion(version) => write!(
                f,
                "unsupported api_version {version} (this build supports {SUBSCRIPTION_API_VERSION})"
            ),
            Self::Http { status } => write!(f, "subscription server returned HTTP {status}"),
            Self::Network(message) => f.write_str(message),
            Self::TooLarge => f.write_str("subscription body exceeds the size limit"),
            Self::Runtime(message) => f.write_str(message),
        }
    }
}

impl std::error::Error for SubscriptionError {}

impl From<SubFetchError> for SubscriptionError {
    fn from(error: SubFetchError) -> Self {
        // The landing-page diagnostic (status, content-type, size and a
        // sanitized preview) is safe to surface verbatim: the preview has
        // URL queries and token-like values redacted by the fetch layer.
        if matches!(error, SubFetchError::LandingPage { .. }) {
            return Self::InvalidInput(error.to_string());
        }
        match error {
            SubFetchError::InvalidUrl => {
                Self::InvalidInput("subscription URL is invalid".to_owned())
            }
            SubFetchError::InsecureScheme => Self::InvalidInput(
                "plain HTTP is only allowed for loopback subscription URLs".to_owned(),
            ),
            SubFetchError::Http { status, .. } => Self::Http { status },
            SubFetchError::TooLarge => Self::TooLarge,
            // The reqwest error text carries the URL, so it is deliberately
            // dropped: URLs are secrets (`contracts/jni.md`, privacy rules).
            SubFetchError::Network(_) => {
                Self::Network("network error while fetching the subscription".to_owned())
            }
            // Redirect diagnostics carry hosts only (no queries/userinfo),
            // so the chain is safe to surface like the landing diagnostic.
            error @ (SubFetchError::TooManyRedirects { .. }
            | SubFetchError::RedirectLoop { .. }) => Self::Network(error.to_string()),
            SubFetchError::LandingPage { .. } => Self::InvalidInput(
                "provider returned a web page instead of a subscription".to_owned(),
            ),
            SubFetchError::Parse(error) => {
                Self::InvalidInput(format!("subscription payload: {error}"))
            }
            SubFetchError::InvalidHeader { name } => {
                Self::InvalidInput(format!("invalid request header {name:?}"))
            }
            SubFetchError::InvalidProxy => {
                Self::InvalidInput("subscription proxy is not supported".to_owned())
            }
        }
    }
}

impl From<svwin_subscription::SubscriptionError> for SubscriptionError {
    fn from(error: svwin_subscription::SubscriptionError) -> Self {
        Self::InvalidInput(format!("subscription payload: {error}"))
    }
}

impl From<PipelineError> for SubscriptionError {
    fn from(error: PipelineError) -> Self {
        match error {
            PipelineError::Empty => Self::InvalidInput("subscription is empty".to_owned()),
            PipelineError::Subscription(source) => {
                Self::InvalidInput(format!("subscription payload: {source}"))
            }
            PipelineError::ProviderStub(message) => Self::InvalidInput(message),
            PipelineError::Convert(source) => {
                Self::InvalidInput(format!("outbound conversion: {source}"))
            }
            PipelineError::Identity(source) => Self::InvalidInput(format!("identity: {source}")),
        }
    }
}

/// Java exception class for `error` as specified by `contracts/jni.md`.
pub fn exception_class(error: &SubscriptionError) -> &'static str {
    match error {
        SubscriptionError::InvalidInput(_) | SubscriptionError::UnsupportedApiVersion(_) => {
            "java/lang/IllegalArgumentException"
        }
        SubscriptionError::Http { .. }
        | SubscriptionError::Network(_)
        | SubscriptionError::TooLarge
        | SubscriptionError::Runtime(_) => "java/lang/IllegalStateException",
    }
}

/// Fetches `url` and returns the loaded subscription JSON.
///
/// # Errors
///
/// See [`SubscriptionError`]; network failures are `IllegalStateException` on
/// the Java side, bad caller data `IllegalArgumentException`.
pub fn load_subscription_json(url: &str, identity_json: &str) -> Result<String, SubscriptionError> {
    let identity = parse_identity(identity_json)?;
    let parsed_url = Url::parse(url).map_err(|_| invalid("subscription URL is invalid"))?;
    let hwid = svwin_identity::resolve(&identity.config, identity.android_id.as_deref())
        .map_err(|error| invalid(&format!("identity: {error}")))?;

    // Provider meta may arrive in the URL, so the HWID decision for this
    // request can already honor it; response headers are merged afterwards
    // for the effective flags reported back.
    let url_meta = parse_meta(&url_meta_pairs(&parsed_url));
    let request_policy = identity.hwid_settings.resolve(
        url_meta.subscription_send_hwid_enabled,
        url_meta.subscription_hwid_in_cookie_enable,
    );
    // Happ-compatible device headers: panels may answer 302/empty without
    // them. X-HWID is emitted by the Happ block itself (Happ's order); Cookie
    // mode keeps its own header.
    let mode = request_policy.mode();
    let channel =
        hwid_channel_header(&hwid, mode).map_err(|error| invalid(&format!("identity: {error}")))?;
    let mut headers = Vec::new();
    if let Some(header) = &channel
        && mode != HwidChannelMode::Header
    {
        headers.push(header.clone());
    }
    let happ = HappHeaders {
        hwid: (mode == HwidChannelMode::Header).then_some(hwid.as_str()),
        device_os: happ_device_os(identity.device_os.as_deref()),
        os_version: header_metadata(identity.os_version.as_deref()),
        device_model: header_metadata(identity.device_model.as_deref()),
        // The app version comes from the Android side (`BuildConfig.VERSION_NAME`
        // in identityJson.device.app_version): crate::VERSION is the Rust
        // workspace version (0.1.0), not the SvWin release the user runs.
        app_version: Some(
            header_metadata(identity.app_version.as_deref()).unwrap_or(crate::VERSION),
        ),
    };

    let options = SubFetchOptions {
        // Public subscriptions carry tokens and must use TLS. Plain HTTP is
        // accepted only for loopback hosts so local mock servers work in
        // tests; the fetch layer additionally rejects https -> http
        // redirect downgrades.
        allow_http: is_loopback(&parsed_url),
        headers,
        ..SubFetchOptions::default()
    }
    .with_happ_headers(happ);
    let fetched: FetchedSubscription = block_on(fetch_subscription_raw(url, &options))??;
    let response = load_from_body(&fetched.body, &fetched.headers, &identity, &url_meta)?;
    Ok(response.to_string())
}

/// Parses an offline subscription (pasted body and headers) into JSON.
///
/// `body_base64` is base64 of the raw body bytes (standard or URL-safe, with
/// or without padding); `headers_json` is a JSON object of header names to
/// string values, or an empty string for no headers.
///
/// # Errors
///
/// See [`SubscriptionError`].
pub fn parse_subscription_json(
    body_base64: &str,
    headers_json: &str,
    identity_json: &str,
) -> Result<String, SubscriptionError> {
    let body = decode_body(body_base64)?;
    let headers = parse_headers(headers_json)?;
    let identity = parse_identity(identity_json)?;
    let response = load_from_body(&body, &headers, &identity, &MetaParams::default())?;
    Ok(response.to_string())
}

/// Runs the subscription pipeline and builds the response document.
///
/// [`load_subscription`] owns conversion, tag policy and the per-entry
/// display names, so the response is built from one parse only.
fn load_from_body(
    body: &[u8],
    headers: &[(String, String)],
    identity: &IdentityRequest,
    url_meta: &MetaParams,
) -> Result<Value, SubscriptionError> {
    let loaded: LoadedSubscription = load_subscription(
        body,
        headers,
        &identity.config,
        identity.android_id.as_deref(),
    )?;
    // Response headers win over URL meta (design §5.3), so the effective
    // flags describe what the next request would do.
    let policy = identity.hwid_settings.resolve(
        loaded
            .meta
            .subscription_send_hwid_enabled
            .or(url_meta.subscription_send_hwid_enabled),
        loaded
            .meta
            .subscription_hwid_in_cookie_enable
            .or(url_meta.subscription_hwid_in_cookie_enable),
    );
    Ok(response_json(&loaded, policy))
}

/// Builds `subscription-loaded-v1`.
///
/// `raw` is the normalized Xray-JSON of the typed outbound (never `null`):
/// share-link entries get the same shape as JSON entries, so the UI can use
/// any server it lists. `name` is the provider's display name, `tag` the
/// deduplicated routing tag.
fn response_json(loaded: &LoadedSubscription, policy: HwidSendPolicy) -> Value {
    let outbounds: Vec<Value> = loaded
        .outbounds
        .iter()
        .map(|entry| {
            let outbound = &entry.outbound;
            let name = entry
                .name
                .as_deref()
                .filter(|name| !name.is_empty())
                .map(str::to_owned)
                .unwrap_or_else(|| outbound.tag().to_owned());
            json!({
                "tag": outbound_tag(outbound),
                "name": name,
                "protocol": outbound_protocol(outbound),
                "raw": outbound.to_xray_json(),
            })
        })
        .collect();
    json!({
        "api_version": SUBSCRIPTION_API_VERSION,
        "identity": loaded.identity.as_str(),
        "hwid": {
            "mode": policy.mode().as_str(),
            "send": policy.send,
            "cookie": policy.cookie,
        },
        "meta": &loaded.meta,
        "warnings": &loaded.warnings,
        "outbounds": outbounds,
    })
}

/// Final tag after the core's deduplication; `Direct`/`Block` are not
/// addressable and carry an empty tag.
fn outbound_tag(outbound: &OutboundConfig) -> &str {
    match outbound {
        OutboundConfig::Vless { base, .. }
        | OutboundConfig::Vmess { base, .. }
        | OutboundConfig::Trojan { base, .. }
        | OutboundConfig::AnyTls { base, .. }
        | OutboundConfig::Naive { base, .. } => &base.tag,
        OutboundConfig::Shadowsocks { tag, .. }
        | OutboundConfig::WireGuard { tag, .. }
        | OutboundConfig::Tuic { tag, .. } => tag,
        OutboundConfig::Direct | OutboundConfig::Block => "",
    }
}

/// Protocol name as used in `subscription-loaded-v1`.
fn outbound_protocol(outbound: &OutboundConfig) -> &'static str {
    match outbound {
        OutboundConfig::Vless { .. } => "vless",
        OutboundConfig::Vmess { .. } => "vmess",
        OutboundConfig::Shadowsocks { .. } => "shadowsocks",
        OutboundConfig::Trojan { .. } => "trojan",
        OutboundConfig::AnyTls { .. } => "anytls",
        OutboundConfig::Naive { .. } => "naive",
        OutboundConfig::WireGuard { .. } => "wireguard",
        OutboundConfig::Tuic { .. } => "tuic",
        OutboundConfig::Direct => "direct",
        OutboundConfig::Block => "block",
    }
}

/// Identity settings and device snapshot from `identityJson`.
struct IdentityRequest {
    config: IdentityConfig,
    android_id: Option<String>,
    hwid_settings: HwidSendSettings,
    /// `device.device_os` (`android`/`androidtv`), sent as `X-Device-OS`.
    device_os: Option<String>,
    /// `device.os_version`, sent as `X-Ver-OS`.
    os_version: Option<String>,
    /// `device.device_model`, sent as `X-Device-model`.
    device_model: Option<String>,
    /// `device.app_version`, sent as `X-App-Version`.
    ///
    /// The Android app passes `BuildConfig.VERSION_NAME`; the Rust crate
    /// version is only a fallback for older callers that omit the field.
    app_version: Option<String>,
}

/// Parses the `identity-v1` request subset used by subscription calls.
///
/// `api_version`, `config`, `hwid` and the `device` snapshot are read; the
/// device fields feed the Happ-compatible request headers (`X-Device-OS`,
/// `X-Ver-OS`, `X-Device-model`, `X-App-Version`), and `android_id` resolves
/// `auto` HWID.
fn parse_identity(json_text: &str) -> Result<IdentityRequest, SubscriptionError> {
    let value: Value = serde_json::from_str(json_text)
        .map_err(|error| invalid(&format!("identityJson is not valid JSON: {error}")))?;
    let object = value
        .as_object()
        .ok_or_else(|| invalid("identityJson must be a JSON object"))?;

    if let Some(version) = object.get("api_version").filter(|value| !value.is_null()) {
        let version = version
            .as_u64()
            .ok_or_else(|| invalid("identityJson.api_version must be an integer"))?;
        if version != SUBSCRIPTION_API_VERSION {
            return Err(SubscriptionError::UnsupportedApiVersion(version));
        }
    }

    let config = match object.get("config") {
        None | Some(Value::Null) => IdentityConfig::default(),
        Some(Value::Object(entries)) => {
            let mode = match entries.get("mode") {
                None | Some(Value::Null) => HwidMode::Custom,
                Some(Value::String(mode)) => match mode.as_str() {
                    "auto" => HwidMode::Auto,
                    "custom" => HwidMode::Custom,
                    "preset" => HwidMode::Preset,
                    other => {
                        return Err(invalid(&format!(
                            "identity config.mode {other:?} is not auto, custom or preset"
                        )));
                    }
                },
                Some(_) => {
                    return Err(invalid(
                        "identityJson.config.mode must be a string, null or absent",
                    ));
                }
            };
            IdentityConfig {
                mode,
                custom_value: optional_string(entries.get("custom_value"), "config.custom_value")?,
                preset_value: optional_string(entries.get("preset_value"), "config.preset_value")?,
            }
        }
        Some(_) => return Err(invalid("identityJson.config must be an object")),
    };

    let device = object.get("device").and_then(Value::as_object);
    let android_id = optional_string(
        device.and_then(|device| device.get("android_id")),
        "device.android_id",
    )?;
    let device_os = optional_string(
        device.and_then(|device| device.get("device_os")),
        "device.device_os",
    )?;
    let os_version = optional_string(
        device.and_then(|device| device.get("os_version")),
        "device.os_version",
    )?;
    let device_model = optional_string(
        device.and_then(|device| device.get("device_model")),
        "device.device_model",
    )?;
    let app_version = optional_string(
        device.and_then(|device| device.get("app_version")),
        "device.app_version",
    )?;
    let hwid_settings = parse_hwid_settings(object.get("hwid"))?;

    Ok(IdentityRequest {
        config,
        android_id,
        hwid_settings,
        device_os,
        os_version,
        device_model,
        app_version,
    })
}

/// Parses the optional `hwid` settings object of `identityJson`.
///
/// Missing fields keep their defaults: `master_enabled` is `true`, the two
/// overrides are `None` (inherit).
fn parse_hwid_settings(value: Option<&Value>) -> Result<HwidSendSettings, SubscriptionError> {
    let Some(value) = value else {
        return Ok(HwidSendSettings::default());
    };
    if value.is_null() {
        return Ok(HwidSendSettings::default());
    }
    let object = value
        .as_object()
        .ok_or_else(|| invalid("identityJson.hwid must be an object"))?;
    let master_enabled = match object.get("master_enabled") {
        None | Some(Value::Null) => true,
        Some(Value::Bool(enabled)) => *enabled,
        Some(_) => {
            return Err(invalid(
                "identityJson.hwid.master_enabled must be a boolean",
            ));
        }
    };
    Ok(HwidSendSettings {
        master_enabled,
        per_subscription_override: optional_bool(
            object.get("per_subscription_override"),
            "hwid.per_subscription_override",
        )?,
        cookie_mode: optional_bool(object.get("cookie_mode"), "hwid.cookie_mode")?,
    })
}

/// Reads an optional boolean field.
fn optional_bool(value: Option<&Value>, field: &str) -> Result<Option<bool>, SubscriptionError> {
    match value {
        None | Some(Value::Null) => Ok(None),
        Some(Value::Bool(enabled)) => Ok(Some(*enabled)),
        Some(_) => Err(invalid(&format!(
            "identityJson.{field} must be a boolean or null"
        ))),
    }
}

/// Header-like meta pairs from the URL query and fragment.
///
/// Providers put meta parameters in both places (`#hwidlink=1&profile-title=…`).
/// Query pairs come first, so with first-occurrence parsing the query wins
/// over the fragment when both set the same name.
fn url_meta_pairs(url: &Url) -> Vec<(String, String)> {
    let mut pairs: Vec<(String, String)> = url
        .query_pairs()
        .map(|(name, value)| (name.into_owned(), value.into_owned()))
        .collect();
    if let Some(fragment) = url.fragment() {
        pairs.extend(
            url::form_urlencoded::parse(fragment.as_bytes())
                .map(|(name, value)| (name.into_owned(), value.into_owned())),
        );
    }
    pairs
}

/// Reads an optional string field.
fn optional_string(
    value: Option<&Value>,
    field: &str,
) -> Result<Option<String>, SubscriptionError> {
    match value {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(text)) => Ok(Some(text.clone())),
        Some(_) => Err(invalid(&format!(
            "identityJson.{field} must be a string or null"
        ))),
    }
}

/// `X-Device-OS` value of `device.device_os`: Happ spells the platform
/// `Android`/`AndroidTV`; an unknown name is passed through as given.
fn happ_device_os(value: Option<&str>) -> Option<&str> {
    let value = header_metadata(value)?;
    if value.eq_ignore_ascii_case("android") {
        Some("Android")
    } else if value.eq_ignore_ascii_case("androidtv") {
        Some("AndroidTV")
    } else {
        Some(value)
    }
}

/// Device metadata ready for an HTTP header: trimmed, non-empty and visible
/// ASCII (with tab).
///
/// The fetch layer rejects a header value outside that range, and these headers
/// are optional compatibility metadata: a non-ASCII device model must drop the
/// header, not fail the whole subscription load.
fn header_metadata(value: Option<&str>) -> Option<&str> {
    let value = value?.trim();
    (!value.is_empty()
        && value
            .bytes()
            .all(|byte| byte == b'\t' || (0x20..=0x7E).contains(&byte)))
    .then_some(value)
}

/// Parses `headersJson`: a JSON object of header names to string values.
///
/// An empty string or `null` means "no headers"; `null` values are skipped.
fn parse_headers(json_text: &str) -> Result<Vec<(String, String)>, SubscriptionError> {
    let trimmed = json_text.trim();
    if trimmed.is_empty() || trimmed == "null" {
        return Ok(Vec::new());
    }
    let value: Value = serde_json::from_str(trimmed)
        .map_err(|error| invalid(&format!("headersJson is not valid JSON: {error}")))?;
    let object = value
        .as_object()
        .ok_or_else(|| invalid("headersJson must be a JSON object"))?;
    let mut headers = Vec::with_capacity(object.len());
    for (name, value) in object {
        match value {
            Value::String(text) => headers.push((name.clone(), text.clone())),
            Value::Null => {}
            _ => return Err(invalid(&format!("header {name:?} must be a string"))),
        }
    }
    Ok(headers)
}

/// Decodes `bodyBase64` with every alphabet/padding combination panels emit.
fn decode_body(body_base64: &str) -> Result<Vec<u8>, SubscriptionError> {
    let compact: String = body_base64
        .chars()
        .filter(|character| !character.is_ascii_whitespace())
        .collect();
    STANDARD
        .decode(&compact)
        .or_else(|_| STANDARD_NO_PAD.decode(&compact))
        .or_else(|_| URL_SAFE.decode(&compact))
        .or_else(|_| URL_SAFE_NO_PAD.decode(&compact))
        .map_err(|_| invalid("bodyBase64 is not valid base64"))
}

/// Whether `url` points at the local machine.
fn is_loopback(url: &Url) -> bool {
    match url.host() {
        Some(Host::Domain(domain)) => domain.eq_ignore_ascii_case("localhost"),
        Some(Host::Ipv4(address)) => address.is_loopback(),
        Some(Host::Ipv6(address)) => address.is_loopback(),
        None => false,
    }
}

/// Blocks the calling thread on `future` using the shared runtime.
///
/// The JNI contract forbids calling this from a tokio runtime thread:
/// `Handle::block_on` would panic there, so it is rejected with an error.
fn block_on<F: Future>(future: F) -> Result<F::Output, SubscriptionError> {
    if Handle::try_current().is_ok() {
        return Err(SubscriptionError::Runtime(
            "subscription calls must not run on a tokio runtime thread".to_owned(),
        ));
    }
    let handle = runtime_handle()
        .map_err(|_| SubscriptionError::Runtime("the tokio runtime is unavailable".to_owned()))?;
    Ok(handle.block_on(future))
}

/// Shortcut for an [`SubscriptionError::InvalidInput`].
fn invalid(message: &str) -> SubscriptionError {
    SubscriptionError::InvalidInput(message.to_owned())
}

#[cfg(test)]
mod tests;
