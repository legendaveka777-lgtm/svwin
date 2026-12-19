//! Redaction oracles on the JNI layer ().
//!
//! Drives the same entry points Kotlin calls - `parseSubscription`,
//! `loadSubscription`, the diagnostics redaction and the ring buffer - with
//! synthetic markers (never real credentials) and asserts that no marker
//! reaches an error text, a `Debug` dump, a warning or the diagnostics dump.
//!
//! Run: `cargo test -p svwin-jni --test redaction`

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD;
use serde_json::Value;
use svwin_jni::diagnostics::{RingBuffer, redact};
use svwin_jni::subscription::{SubscriptionError, load_subscription_json, parse_subscription_json};

/// Synthetic secret: shaped like a provider token, contains no real value.
const MARKER: &str = "SECRET_MARKER_7Q4Z";
const IDENTITY: &str = r#"{"api_version":1}"#;
const VALID_UUID: &str = "11111111-1111-4111-8111-111111111111";

fn base64_text(text: &str) -> String {
    STANDARD.encode(text)
}

fn parse(body: &str) -> Result<Value, SubscriptionError> {
    parse_subscription_json(&base64_text(body), "", IDENTITY)
        .map(|response| serde_json::from_str(&response).expect("response is JSON"))
}

fn assert_redacted(text: &str, context: &str) {
    assert!(
        !text.contains(MARKER),
        "{MARKER} leaked into {context}: {text:?}"
    );
}

/// One outbound entry with `streamSettings` merged in.
fn entry(protocol: &str, settings: Value, stream: Value) -> String {
    let mut outbound = serde_json::json!({
        "protocol": protocol,
        "settings": settings,
    });
    if !stream.is_null() {
        outbound["streamSettings"] = stream;
    }
    format!("[{outbound}]")
}

fn vless(stream: Value) -> String {
    entry(
        "vless",
        serde_json::json!({"vnext": [{
            "address": "h.example",
            "port": 443,
            "users": [{"id": VALID_UUID}],
        }]}),
        stream,
    )
}

/// Secret-bearing fields with invalid values: the pipeline warning must not
/// repeat the value (it is shown in the UI and written to logcat).
#[test]
fn secret_fields_never_reach_pipeline_warnings() {
    let invalid_bodies = [
        // user id is not a UUID
        entry(
            "vless",
            serde_json::json!({"vnext": [{"address": "h.example", "port": 443,
                "users": [{"id": MARKER}]}]}),
            Value::Null,
        ),
        // VLESS encryption key is malformed
        entry(
            "vless",
            serde_json::json!({"vnext": [{"address": "h.example", "port": 443,
                "users": [{"id": VALID_UUID,
                    "encryption": format!("mlkem768x25519plus.native.0rtt.{MARKER}")}]}]}),
            Value::Null,
        ),
        // REALITY public key / short id are malformed
        vless(
            serde_json::json!({"security": "reality", "realitySettings": {
            "serverName": "x.example", "publicKey": MARKER, "shortId": MARKER}}),
        ),
        // WireGuard key is malformed
        entry(
            "wireguard",
            serde_json::json!({"secretKey": MARKER, "peers": [{
                "publicKey": MARKER, "endpoint": "h.example:51820",
                "allowedIPs": ["0.0.0.0/0"]}]}),
            Value::Null,
        ),
        // Shadowsocks password is empty
        entry(
            "shadowsocks",
            serde_json::json!({"servers": [{"address": "h.example", "port": 8388,
                "method": "aes-256-gcm", "password": ""}]}),
            Value::Null,
        ),
    ];
    for body in invalid_bodies {
        let response = parse(&body)
            .unwrap_or_else(|error| panic!("payload must parse: {error} / {error:?} for {body}"));
        assert_eq!(
            response["outbounds"].as_array().map(Vec::len),
            Some(0),
            "broken entry must be skipped: {response}"
        );
        let warnings = response["warnings"].to_string();
        assert!(!warnings.is_empty(), "no warning for {body}");
        assert_redacted(&warnings, "pipeline warnings");
    }

    // Valid secrets: the entry loads and the warning list stays empty; the
    // credential lives in the response as data, not in a diagnostic.
    let valid_bodies = [
        vless(serde_json::json!({"security": "shadowtls",
            "shadowtlsSettings": {"password": MARKER}})),
        vless(serde_json::json!({"network": "mkcp",
            "kcpSettings": {"seed": MARKER}})),
    ];
    for body in valid_bodies {
        let response = parse(&body)
            .unwrap_or_else(|error| panic!("payload must parse: {error} / {error:?} for {body}"));
        assert_eq!(
            response["outbounds"].as_array().map(Vec::len),
            Some(1),
            "valid entry must load: {response}"
        );
        assert_eq!(response["warnings"], serde_json::json!([]));
    }
}

/// Errors from the JNI entry points never repeat the URL, the identity or a
/// payload secret.
#[test]
fn jni_errors_never_carry_secrets() {
    // A malformed identity document that carries the marker as text.
    for identity in [
        format!(r#"{{"config":{{"mode":42,"custom_value":"{MARKER}"}}}}"#),
        format!(r#"{{"hwid":{{"master_enabled":"{MARKER}"}}}}"#),
        format!(r#"not json {MARKER}"#),
    ] {
        let error = parse_subscription_json(&base64_text("[]"), "", &identity)
            .expect_err("identity must fail");
        assert_redacted(&error.to_string(), "identity error");
        assert_redacted(&format!("{error:?}"), "identity error Debug");
    }

    // A subscription URL with a credential: the transport error text must
    // not repeat it (nothing listens on port 1).
    let url = format!("https://user:{MARKER}@127.0.0.1:1/sub");
    let error = load_subscription_json(&url, IDENTITY).expect_err("connection refused");
    assert_redacted(&error.to_string(), "fetch error");
    assert_redacted(&format!("{error:?}"), "fetch error Debug");
}

/// An HTML landing page with the token in the URL path: the preview inside the
/// JNI error is sanitized.
#[test]
fn html_landing_error_does_not_carry_the_path_token() {
    let html = format!(
        "<!DOCTYPE html><html><body><a href=\"https://panel.example/sub/{MARKER}\">\
         open</a></body></html>"
    );
    let error = parse_subscription_json(&base64_text(&html), "", IDENTITY)
        .expect_err("HTML is not a subscription");
    assert_redacted(&error.to_string(), "HTML error");
    assert_redacted(&format!("{error:?}"), "HTML error Debug");
}

/// The diagnostics redaction masks every credential form that the layers can
/// log; the dump is what leaves the device in a report.
#[test]
fn diagnostics_redact_masks_credentials_and_urls() {
    for input in [
        format!("hwid={MARKER}"),
        format!("uuid={MARKER}"),
        format!("token={MARKER}"),
        format!("api_key={MARKER}"),
        format!("password={MARKER}"),
        format!("secret={MARKER}"),
        format!("session={MARKER}"),
        format!("X-HWID: {MARKER}"),
        format!("Cookie: {MARKER}"),
        format!("Authorization: Bearer {MARKER}"),
        format!(r#"{{"password":"{MARKER}"}}"#),
        format!("https://panel.example/{MARKER}?token={MARKER}"),
        format!("vless://{MARKER}@host.example:443"),
        format!("[12:00:00.000 WARN svwin_jni::core] connect failed: hwid={MARKER}"),
    ] {
        let redacted = redact(&input);
        assert_redacted(&redacted, "diagnostics dump");
    }
}

/// A secret buried in a very long line is still redacted before it is stored.
#[test]
fn diagnostics_redact_scales_to_long_lines() {
    let input = format!("{} token={MARKER}", "A".repeat(100_000));
    let redacted = redact(&input);
    assert_redacted(&redacted, "long line");
}

/// The ring buffer keeps its byte budget for oversized lines (the marker of a
/// truncated line is part of the budget).
#[test]
fn ring_buffer_keeps_its_budget() {
    let mut buffer = RingBuffer::new(10, 10);
    buffer.push(&"x".repeat(100));
    assert!(buffer.bytes() <= 10, "bytes = {}", buffer.bytes());
}
