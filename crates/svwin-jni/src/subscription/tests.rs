//! Host tests for the subscription JNI logic: no JVM is involved.
//!
//! Network tests use a one-shot plain-HTTP server on loopback, which is the
//! only host allowed to use `http://` (see [`is_loopback`]).

use std::io::{Read, Write};
use std::net::TcpListener;
use std::sync::Arc;
use std::sync::mpsc::{Receiver, channel};
use std::thread;
use std::time::Duration;

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD;
use serde_json::Value;
use svwin_proto::config::{OutboundConfig, parse_outbound_value};
use svwin_subscription::{parse_share_line, share_to_outbound};

use super::{SubscriptionError, exception_class, load_subscription_json, parse_subscription_json};

/// One VLESS JSON outbound in the Xray subscription shape.
const VLESS_JSON: &str = r#"[{"tag":"node-a","protocol":"vless","settings":{"vnext":[{"address":"198.51.100.5","port":443,"users":[{"id":"11111111-1111-4111-8111-111111111111"}]}]},"streamSettings":{"security":"tls","tlsSettings":{"serverName":"a.example.com"}}}]"#;

/// Two share links: VLESS and Trojan.
const SHARE_LIST: &str = "\
vless://11111111-1111-4111-8111-111111111111@203.0.113.10:443?security=tls&sni=cdn.example.com#DE-1
trojan://secret-pass@203.0.113.20:8443?security=tls&sni=t.example.com#US-2
";

/// Two JSON outbounds sharing the tag `dup`.
const DUPLICATE_TAGS: &str = r#"[
  {"tag": "dup", "protocol": "vless",
   "settings": {"vnext": [{"address": "198.51.100.1", "port": 443,
     "users": [{"id": "33333333-3333-4333-8333-333333333333"}]}]},
   "streamSettings": {"security": "tls", "tlsSettings": {"serverName": "a.example.com"}}},
  {"tag": "dup", "protocol": "trojan",
   "settings": {"servers": [{"address": "198.51.100.2", "port": 443, "password": "p"}]},
   "streamSettings": {"security": "tls", "tlsSettings": {"serverName": "b.example.com"}}}
]"#;

/// Default identity-v1 request: custom mode with the default value `"1"`.
const DEFAULT_IDENTITY: &str = r#"{"api_version":1}"#;

fn base64_text(text: &str) -> String {
    STANDARD.encode(text)
}

fn parse_response(response: &str) -> Value {
    serde_json::from_str(response).expect("response must be valid JSON")
}

/// How many requests a mock server answers.
///
/// The subscription client retries an HTTP error or an empty body with the
/// popular-client `User-Agent` fallbacks, so one request is not enough: a
/// one-shot server would turn the expected `Http` error into a connection
/// error on the second attempt.
const MOCK_CONNECTIONS: usize = 8;

/// Starts an HTTP server and returns its subscription URL.
///
/// The response is sent after the request line is read, so tests can control
/// status, headers and body exactly. Every request of one test gets the same
/// response ([`MOCK_CONNECTIONS`] times).
fn spawn_http_server(status: &str, headers: &[(&str, &str)], body: &[u8]) -> String {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind test server");
    let address = listener.local_addr().expect("test server address");
    let mut response = format!(
        "HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n",
        body.len()
    );
    for (name, value) in headers {
        response.push_str(&format!("{name}: {value}\r\n"));
    }
    response.push_str("\r\n");
    let mut response = response.into_bytes();
    response.extend_from_slice(body);
    thread::spawn(move || {
        for _ in 0..MOCK_CONNECTIONS {
            let Ok((mut stream, _)) = listener.accept() else {
                return;
            };
            let mut request = [0u8; 4096];
            let _ = stream.read(&mut request);
            let _ = stream.write_all(&response);
        }
    });
    format!("http://{address}/sub")
}

/// One-shot HTTP server that reports the raw request head back to the test.
///
/// The response is sent only after the request head is read, so the test can
/// assert exactly which headers went out (HWID channels included).
fn spawn_capturing_server(
    status: &str,
    headers: &[(&str, &str)],
    body: &[u8],
) -> (String, Receiver<String>) {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind test server");
    let address = listener.local_addr().expect("test server address");
    let mut response = format!(
        "HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n",
        body.len()
    );
    for (name, value) in headers {
        response.push_str(&format!("{name}: {value}\r\n"));
    }
    response.push_str("\r\n");
    let mut response = response.into_bytes();
    response.extend_from_slice(body);
    let (sender, receiver) = channel();
    thread::spawn(move || {
        let Ok((mut stream, _)) = listener.accept() else {
            return;
        };
        let mut request = Vec::new();
        let mut buffer = [0u8; 1024];
        while let Ok(read) = stream.read(&mut buffer) {
            if read == 0 {
                break;
            }
            request.extend_from_slice(&buffer[..read]);
            if request.windows(4).any(|window| window == b"\r\n\r\n") {
                break;
            }
        }
        let _ = sender.send(String::from_utf8_lossy(&request).into_owned());
        let _ = stream.write_all(&response);
    });
    (format!("http://{address}/sub"), receiver)
}

/// HTTP server whose answer depends on the request head.
///
/// `handler` receives the raw head and returns `(status, extra headers,
/// body)`. It answers up to `connections` requests, because the client retries
/// a landing page with every fallback `User-Agent`.
fn spawn_conditional_server<F>(connections: usize, handler: F) -> String
where
    F: Fn(&str) -> (u16, Vec<(&'static str, String)>, Vec<u8>) + Send + Sync + 'static,
{
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind test server");
    let address = listener.local_addr().expect("test server address");
    let handler = Arc::new(handler);
    thread::spawn(move || {
        for _ in 0..connections {
            let Ok((mut stream, _)) = listener.accept() else {
                return;
            };
            let mut request = Vec::new();
            let mut buffer = [0u8; 1024];
            while let Ok(read) = stream.read(&mut buffer) {
                if read == 0 {
                    break;
                }
                request.extend_from_slice(&buffer[..read]);
                if request.windows(4).any(|window| window == b"\r\n\r\n") {
                    break;
                }
            }
            let head = String::from_utf8_lossy(&request).into_owned();
            let (status, headers, body) = handler(&head);
            let reason = match status {
                200 => "OK",
                302 => "Found",
                404 => "Not Found",
                _ => "Error",
            };
            let mut response = format!(
                "HTTP/1.1 {status} {reason}\r\nContent-Length: {}\r\nConnection: close\r\n",
                body.len()
            );
            for (name, value) in headers {
                response.push_str(&format!("{name}: {value}\r\n"));
            }
            response.push_str("\r\n");
            let mut response = response.into_bytes();
            response.extend_from_slice(&body);
            let _ = stream.write_all(&response);
        }
    });
    format!("http://{address}/sub")
}

/// Byte offset of the header line `name` in a request head, for order checks.
fn header_position(request: &str, name: &str) -> usize {
    request
        .to_ascii_lowercase()
        .find(&format!("{}:", name.to_ascii_lowercase()))
        .unwrap_or_else(|| panic!("header {name} missing in {request}"))
}

/// Value of the request header `name`, matched case-insensitively.
fn request_header(request: &str, name: &str) -> Option<String> {
    request.lines().skip(1).find_map(|line| {
        let (header, value) = line.split_once(':')?;
        header
            .trim()
            .eq_ignore_ascii_case(name)
            .then(|| value.trim().to_owned())
    })
}

/// A loopback port with nothing listening on it.
fn closed_port() -> u16 {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
    let port = listener.local_addr().expect("address").port();
    drop(listener);
    port
}

#[test]
fn loads_base64_json_subscription_from_http_server() {
    let body = base64_text(VLESS_JSON);
    let url = spawn_http_server(
        "200 OK",
        &[
            ("profile-title", "Test Sub"),
            (
                "subscription-userinfo",
                "upload=1; download=2; total=3; expire=4",
            ),
        ],
        body.as_bytes(),
    );

    let response = load_subscription_json(&url, DEFAULT_IDENTITY).expect("subscription loads");
    let value = parse_response(&response);

    assert_eq!(value["api_version"], 1);
    assert_eq!(value["identity"], "1");
    assert_eq!(value["meta"]["title"], "Test Sub");
    assert_eq!(value["meta"]["userinfo"]["download"], 2);
    assert_eq!(value["outbounds"].as_array().expect("outbounds").len(), 1);
    assert_eq!(value["outbounds"][0]["tag"], "node-a");
    assert_eq!(value["outbounds"][0]["protocol"], "vless");
    assert!(
        value["outbounds"][0]["raw"].is_object(),
        "JSON entries keep their raw payload"
    );
}

#[test]
fn loads_share_list_subscription_from_http_server() {
    let url = spawn_http_server("200 OK", &[], SHARE_LIST.as_bytes());

    let response = load_subscription_json(&url, DEFAULT_IDENTITY).expect("share list loads");
    let value = parse_response(&response);

    let outbounds = value["outbounds"].as_array().expect("outbounds");
    assert_eq!(outbounds.len(), 2);
    // The fragment name is the display name and the tag base.
    assert_eq!(outbounds[0]["tag"], "DE-1");
    assert_eq!(outbounds[0]["name"], "DE-1");
    assert_eq!(outbounds[0]["protocol"], "vless");
    assert_eq!(outbounds[1]["tag"], "US-2");
    assert_eq!(outbounds[1]["name"], "US-2");
    assert_eq!(outbounds[1]["protocol"], "trojan");
    assert!(
        outbounds[0]["raw"].is_object(),
        "share links get normalized raw JSON too"
    );
    assert!(
        outbounds[1]["raw"].is_object(),
        "share links get normalized raw JSON too"
    );
}

#[test]
fn parses_offline_subscription_with_headers() {
    let response = parse_subscription_json(
        &base64_text(VLESS_JSON),
        r#"{"profile-title":"Offline","profile-update-interval":"12"}"#,
        DEFAULT_IDENTITY,
    )
    .expect("offline parse succeeds");
    let value = parse_response(&response);

    assert_eq!(value["identity"], "1");
    assert_eq!(value["meta"]["title"], "Offline");
    assert_eq!(value["meta"]["update_interval_hours"], 12);
    assert_eq!(value["outbounds"][0]["protocol"], "vless");
}

#[test]
fn parses_offline_share_list_without_headers() {
    let response = parse_subscription_json(&base64_text(SHARE_LIST), "", DEFAULT_IDENTITY)
        .expect("offline share list parses");
    let value = parse_response(&response);

    assert_eq!(value["meta"]["title"], Value::Null);
    assert_eq!(value["outbounds"].as_array().expect("outbounds").len(), 2);
}

#[test]
fn identity_auto_uses_android_id() {
    let identity =
        r#"{"api_version":1,"config":{"mode":"auto"},"device":{"android_id":"9774d56d682e549c"}}"#;

    let response = parse_subscription_json(&base64_text(SHARE_LIST), "", identity)
        .expect("auto identity resolves");
    let value = parse_response(&response);

    assert_eq!(value["identity"], "9774d56d682e549c");
}

#[test]
fn identity_custom_value_is_trimmed() {
    let identity = r#"{"config":{"mode":"custom","custom_value":" my-hwid "}}"#;

    let response = parse_subscription_json(&base64_text(SHARE_LIST), "", identity)
        .expect("custom identity resolves");
    let value = parse_response(&response);

    assert_eq!(value["identity"], "my-hwid");
}

#[test]
fn identity_auto_without_android_id_is_rejected() {
    let error = parse_subscription_json(
        &base64_text(SHARE_LIST),
        "",
        r#"{"config":{"mode":"auto"}}"#,
    )
    .expect_err("auto needs android_id");

    assert!(matches!(error, SubscriptionError::InvalidInput(_)));
    assert_eq!(
        exception_class(&error),
        "java/lang/IllegalArgumentException"
    );
}

#[test]
fn unsupported_identity_api_version_is_rejected() {
    let error = parse_subscription_json(&base64_text(SHARE_LIST), "", r#"{"api_version":2}"#)
        .expect_err("v2 is unsupported");

    assert!(matches!(error, SubscriptionError::UnsupportedApiVersion(2)));
    assert_eq!(
        exception_class(&error),
        "java/lang/IllegalArgumentException"
    );
}

#[test]
fn invalid_identity_json_is_rejected() {
    let error = parse_subscription_json(&base64_text(SHARE_LIST), "", "{not json")
        .expect_err("malformed identity");

    assert!(matches!(error, SubscriptionError::InvalidInput(_)));
}

#[test]
fn invalid_headers_json_is_rejected() {
    let error = parse_subscription_json(&base64_text(SHARE_LIST), r#"{"a":1}"#, DEFAULT_IDENTITY)
        .expect_err("header values must be strings");

    assert!(matches!(error, SubscriptionError::InvalidInput(_)));
}

#[test]
fn invalid_base64_body_is_rejected() {
    let error = parse_subscription_json("%%%", "", DEFAULT_IDENTITY).expect_err("not base64");

    assert!(matches!(error, SubscriptionError::InvalidInput(_)));
}

#[test]
fn empty_subscription_is_rejected() {
    let error = parse_subscription_json("", "", DEFAULT_IDENTITY).expect_err("empty body");

    assert!(matches!(error, SubscriptionError::InvalidInput(_)));
    assert!(error.to_string().contains("empty"));
}

#[test]
fn invalid_url_is_rejected() {
    let error = load_subscription_json("not a url", DEFAULT_IDENTITY).expect_err("bad URL");

    assert!(matches!(error, SubscriptionError::InvalidInput(_)));
    assert_eq!(
        exception_class(&error),
        "java/lang/IllegalArgumentException"
    );
}

#[test]
fn plain_http_is_rejected_for_non_loopback_hosts() {
    let error = load_subscription_json("http://example.com/sub", DEFAULT_IDENTITY)
        .expect_err("public http is refused");

    assert!(matches!(error, SubscriptionError::InvalidInput(_)));
}

#[test]
fn network_failure_maps_to_illegal_state() {
    let url = format!("http://127.0.0.1:{}/sub", closed_port());
    let error = load_subscription_json(&url, DEFAULT_IDENTITY).expect_err("connection refused");

    assert!(matches!(error, SubscriptionError::Network(_)));
    assert_eq!(exception_class(&error), "java/lang/IllegalStateException");
    assert!(
        !error.to_string().contains("127.0.0.1"),
        "URLs must not leak into error messages"
    );
}

#[test]
fn http_error_status_maps_to_illegal_state() {
    let url = spawn_http_server("404 Not Found", &[], b"");
    let error = load_subscription_json(&url, DEFAULT_IDENTITY).expect_err("404");

    assert!(matches!(error, SubscriptionError::Http { status: 404 }));
    assert_eq!(exception_class(&error), "java/lang/IllegalStateException");
}

#[test]
fn duplicate_tags_are_renamed_with_a_warning() {
    let response = parse_subscription_json(&base64_text(DUPLICATE_TAGS), "", DEFAULT_IDENTITY)
        .expect("duplicates load");
    let value = parse_response(&response);

    assert_eq!(value["outbounds"][0]["tag"], "dup");
    assert_eq!(value["outbounds"][1]["tag"], "dup-2");
    let warning = value["warnings"][0].as_str().expect("warning");
    assert!(warning.contains("duplicate tag"), "warning: {warning}");
}

#[test]
fn clash_warnings_reach_the_response() {
    let body = r#"
proxies:
  - name: good
    type: ss
    server: a.example
    port: 8388
    cipher: aes-128-gcm
    password: p
  - name: broken
    type: ss
    server: b.example
    cipher: aes-128-gcm
    password: p
"#;
    let response =
        parse_subscription_json(&base64_text(body), "", DEFAULT_IDENTITY).expect("clash loads");
    let value = parse_response(&response);

    assert_eq!(value["outbounds"].as_array().map(Vec::len), Some(1));
    let warning = value["warnings"][0].as_str().expect("warning");
    assert!(warning.starts_with("proxies[1]:"), "warning: {warning}");
}

#[test]
fn skipped_first_entry_does_not_shift_names() {
    let body = r#"
proxies:
  - name: quic
    type: hysteria2
    server: hy.example
    port: 443
    password: p
  - name: tcp
    type: vless
    server: vl.example
    port: 443
    uuid: 11111111-1111-4111-8111-111111111111
    tls: true
    servername: vl.example
"#;
    let response =
        parse_subscription_json(&base64_text(body), "", DEFAULT_IDENTITY).expect("vless loads");
    let value = parse_response(&response);

    assert_eq!(value["outbounds"].as_array().map(Vec::len), Some(1));
    assert_eq!(value["outbounds"][0]["tag"], "tcp");
    assert_eq!(value["outbounds"][0]["name"], "tcp");
}

#[test]
fn several_skips_keep_every_name_aligned() {
    let body = r#"
proxies:
  - name: tcp
    type: vless
    server: vl.example
    port: 443
    uuid: 11111111-1111-4111-8111-111111111111
    tls: true
    servername: vl.example
  - name: quic
    type: hysteria2
    server: hy.example
    port: 443
    password: p
  - name: tuic
    type: tuic
    server: tu.example
    port: 443
    uuid: u
    password: p
  - name: ws
    type: vless
    server: ws.example
    port: 443
    uuid: 22222222-2222-4222-8222-222222222222
    tls: true
    servername: ws.example
    network: ws
    ws-opts:
      path: /ws
"#;
    let response =
        parse_subscription_json(&base64_text(body), "", DEFAULT_IDENTITY).expect("two load");
    let value = parse_response(&response);

    let outbounds = value["outbounds"].as_array().expect("outbounds");
    assert_eq!(outbounds.len(), 2);
    assert_eq!(outbounds[0]["tag"], "tcp");
    assert_eq!(outbounds[0]["name"], "tcp");
    assert_eq!(outbounds[1]["tag"], "ws");
    assert_eq!(outbounds[1]["name"], "ws");
    assert_eq!(value["warnings"].as_array().map(Vec::len), Some(2));
}

#[test]
fn runtime_nesting_is_rejected_without_panicking() {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("test runtime");

    let error = runtime
        .block_on(async { load_subscription_json("http://127.0.0.1:1/sub", DEFAULT_IDENTITY) })
        .expect_err("nested call is rejected");

    assert!(matches!(error, SubscriptionError::Runtime(_)));
    assert_eq!(exception_class(&error), "java/lang/IllegalStateException");
}

/// VLESS, Trojan and Shadowsocks: every share-link scheme the converter maps.
const ROUND_TRIP_LIST: &str = "\
vless://11111111-1111-4111-8111-111111111111@203.0.113.10:443?type=ws&security=tls&sni=cdn.example.com&path=%2Fws&fp=chrome#DE-1
trojan://secret-pass@203.0.113.20:8443?security=tls&sni=t.example.com#US-2
ss://YWVzLTI1Ni1nY206cGFzc3dvcmQ=@203.0.113.30:8388#SG-3
";

fn assert_same_outbound(parsed: &OutboundConfig, expected: &OutboundConfig) {
    match (parsed, expected) {
        (
            OutboundConfig::Vless {
                base: actual,
                uuid: actual_uuid,
                flow: actual_flow,
                ..
            },
            OutboundConfig::Vless {
                base: expected_base,
                uuid: expected_uuid,
                flow: expected_flow,
                ..
            },
        ) => {
            assert_eq!(actual.endpoint, expected_base.endpoint);
            assert_eq!(actual.transport, expected_base.transport);
            assert_eq!(actual.security, expected_base.security);
            assert_eq!(actual_uuid, expected_uuid);
            assert_eq!(actual_flow, expected_flow);
        }
        (
            OutboundConfig::Trojan {
                base: actual,
                password: actual_password,
            },
            OutboundConfig::Trojan {
                base: expected_base,
                password: expected_password,
            },
        ) => {
            assert_eq!(actual.endpoint, expected_base.endpoint);
            assert_eq!(actual.transport, expected_base.transport);
            assert_eq!(actual.security, expected_base.security);
            assert_eq!(actual_password, expected_password);
        }
        (
            OutboundConfig::Shadowsocks {
                endpoint: actual_endpoint,
                method: actual_method,
                password: actual_password,
                ..
            },
            OutboundConfig::Shadowsocks {
                endpoint: expected_endpoint,
                method: expected_method,
                password: expected_password,
                ..
            },
        ) => {
            assert_eq!(actual_endpoint, expected_endpoint);
            assert_eq!(actual_method, expected_method);
            assert_eq!(actual_password, expected_password);
        }
        other => panic!("unexpected outbound pair: {other:?}"),
    }
}

#[test]
fn share_link_raw_json_parses_back_to_the_same_outbound() {
    let response = parse_subscription_json(&base64_text(ROUND_TRIP_LIST), "", DEFAULT_IDENTITY)
        .expect("share list parses");
    let value = parse_response(&response);
    let outbounds = value["outbounds"].as_array().expect("outbounds");
    assert_eq!(outbounds.len(), 3);

    for (line, entry) in ROUND_TRIP_LIST.lines().zip(outbounds) {
        let link = parse_share_line(line).expect("share link parses");
        let expected = share_to_outbound(&link).expect("share link converts");
        let raw = &entry["raw"];
        let parsed = parse_outbound_value(raw).expect("raw is a valid outbound");
        assert_eq!(parsed.to_xray_json(), *raw, "raw is normalized");
        assert_eq!(parsed.tag(), entry["tag"].as_str().expect("tag"));
        assert_same_outbound(&parsed, &expected);
    }
}

#[test]
fn unicode_flags_in_fragment_survive_as_name_and_tag() {
    let line = "vless://11111111-1111-4111-8111-111111111111@203.0.113.10:443\
                ?security=tls&sni=cdn.example.com\
                #%F0%9F%87%A9%F0%9F%87%AA%20Германия%20%7C%20Node";
    let response = parse_subscription_json(&base64_text(line), "", DEFAULT_IDENTITY)
        .expect("flagged name parses");
    let value = parse_response(&response);
    let outbound = &value["outbounds"][0];

    assert_eq!(outbound["name"], "🇩🇪 Германия | Node");
    assert_eq!(outbound["tag"], "🇩🇪 Германия | Node");
}

#[test]
fn duplicate_display_names_get_a_numeric_suffix() {
    let body = "\
vless://11111111-1111-4111-8111-111111111111@203.0.113.1:443?security=tls&sni=a.example.com#dup
trojan://p@203.0.113.2:8443?security=tls&sni=b.example.com#dup
";
    let response =
        parse_subscription_json(&base64_text(body), "", DEFAULT_IDENTITY).expect("duplicates load");
    let value = parse_response(&response);
    let outbounds = value["outbounds"].as_array().expect("outbounds");

    assert_eq!(outbounds[0]["tag"], "dup");
    assert_eq!(outbounds[0]["name"], "dup");
    assert_eq!(outbounds[1]["tag"], "dup-2");
    assert_eq!(outbounds[1]["name"], "dup", "the display name stays intact");
    let warning = value["warnings"][0].as_str().expect("warning");
    assert!(warning.contains("dup-2"), "warning: {warning}");
}

#[test]
fn json_outbounds_carry_raw_name_and_tag() {
    let body = r#"[
      {"remarks": "Provider name", "protocol": "vless",
       "settings": {"vnext": [{"address": "198.51.100.1", "port": 443,
         "users": [{"id": "33333333-3333-4333-8333-333333333333"}]}]},
       "streamSettings": {"security": "tls", "tlsSettings": {"serverName": "a.example.com"}}},
      {"protocol": "freedom"}
    ]"#;
    let response = parse_subscription_json(&base64_text(body), "", DEFAULT_IDENTITY)
        .expect("JSON subscription loads");
    let value = parse_response(&response);
    let outbounds = value["outbounds"].as_array().expect("outbounds");

    assert_eq!(outbounds[0]["tag"], "Provider name");
    assert_eq!(outbounds[0]["name"], "Provider name");
    assert_eq!(outbounds[0]["raw"]["tag"], "Provider name");
    assert_eq!(outbounds[0]["raw"]["protocol"], "vless");

    assert_eq!(outbounds[1]["tag"], "");
    assert_eq!(outbounds[1]["name"], "direct");
    assert_eq!(outbounds[1]["raw"]["protocol"], "freedom");
}

#[test]
fn hwid_header_is_sent_by_default() {
    let (url, requests) = spawn_capturing_server("200 OK", &[], SHARE_LIST.as_bytes());

    let response = load_subscription_json(&url, DEFAULT_IDENTITY).expect("subscription loads");
    let request = requests
        .recv_timeout(Duration::from_secs(5))
        .expect("request captured");

    assert_eq!(request_header(&request, "X-HWID").as_deref(), Some("1"));
    assert_eq!(request_header(&request, "Cookie"), None);
    let value = parse_response(&response);
    assert_eq!(value["hwid"]["mode"], "header");
    assert_eq!(value["hwid"]["send"], true);
    assert_eq!(value["hwid"]["cookie"], false);
}

#[test]
fn happ_device_headers_are_sent_from_identity_json() {
    let (url, requests) = spawn_capturing_server("200 OK", &[], SHARE_LIST.as_bytes());
    let identity = r#"{"api_version":1,"device":{
        "os_version":"14","device_model":"Pixel 8","device_os":"android"}}"#;

    let response = load_subscription_json(&url, identity).expect("subscription loads");
    let request = requests
        .recv_timeout(Duration::from_secs(5))
        .expect("request captured");

    assert_eq!(request_header(&request, "X-HWID").as_deref(), Some("1"));
    assert_eq!(
        request_header(&request, "X-Device-OS").as_deref(),
        Some("Android")
    );
    assert_eq!(request_header(&request, "X-Ver-OS").as_deref(), Some("14"));
    assert_eq!(
        request_header(&request, "X-Device-model").as_deref(),
        Some("Pixel 8")
    );
    assert_eq!(
        request_header(&request, "X-App-Version").as_deref(),
        Some(crate::VERSION)
    );
    let names = [
        "X-HWID",
        "X-Device-OS",
        "X-Ver-OS",
        "X-Device-model",
        "X-App-Version",
    ];
    let positions: Vec<usize> = names
        .iter()
        .map(|name| header_position(&request, name))
        .collect();
    assert!(
        positions.windows(2).all(|pair| pair[0] < pair[1]),
        "Happ header order, got {positions:?} in {request}"
    );
    let value = parse_response(&response);
    assert_eq!(value["outbounds"].as_array().map(Vec::len), Some(2));
}

#[test]
fn x_app_version_header_is_the_app_version_from_identity_json() {
    let (url, requests) = spawn_capturing_server("200 OK", &[], SHARE_LIST.as_bytes());
    // The Android app passes its versionName; the crate version (0.1.0) is not
    // the version of the app the user runs.
    let identity = r#"{"api_version":1,"device":{"app_version":"1.5.1"}}"#;

    load_subscription_json(&url, identity).expect("subscription loads");
    let request = requests
        .recv_timeout(Duration::from_secs(5))
        .expect("request captured");

    assert_eq!(
        request_header(&request, "X-App-Version").as_deref(),
        Some("1.5.1")
    );
}

#[test]
fn empty_or_unsafe_app_version_falls_back_to_the_crate_version() {
    for app_version in ["", "1.5.1 \u{4e2d}"] {
        let (url, requests) = spawn_capturing_server("200 OK", &[], SHARE_LIST.as_bytes());
        let identity = format!(
            r#"{{"device":{{"app_version":{}}}}}"#,
            serde_json::json!(app_version)
        );

        load_subscription_json(&url, &identity).expect("subscription loads");
        let request = requests
            .recv_timeout(Duration::from_secs(5))
            .expect("request captured");

        assert_eq!(
            request_header(&request, "X-App-Version").as_deref(),
            Some(crate::VERSION),
            "app_version {app_version:?}"
        );
    }
}

#[test]
fn android_tv_device_os_is_spelled_like_happ() {
    let (url, requests) = spawn_capturing_server("200 OK", &[], SHARE_LIST.as_bytes());
    let identity = r#"{"device":{"device_os":"androidtv"}}"#;

    load_subscription_json(&url, identity).expect("subscription loads");
    let request = requests
        .recv_timeout(Duration::from_secs(5))
        .expect("request captured");

    assert_eq!(
        request_header(&request, "X-Device-OS").as_deref(),
        Some("AndroidTV")
    );
}

#[test]
fn provider_that_needs_the_device_os_is_unlocked_by_identity_json() {
    let url = spawn_conditional_server(16, |head| {
        if head.starts_with("GET /landing") {
            return (
                200,
                vec![("Content-Type", "text/html".to_owned())],
                b"<html><body>install Happ</body></html>".to_vec(),
            );
        }
        if request_header(head, "X-Device-OS").is_some() {
            (200, Vec::new(), SHARE_LIST.as_bytes().to_vec())
        } else {
            (302, vec![("Location", "/landing".to_owned())], Vec::new())
        }
    });

    let without = load_subscription_json(&url, DEFAULT_IDENTITY)
        .expect_err("without the device header the panel sends a landing page");
    assert!(
        matches!(without, SubscriptionError::InvalidInput(_)),
        "{without:?}"
    );

    let identity = r#"{"api_version":1,"device":{
        "device_os":"android","os_version":"14","device_model":"Pixel 8"}}"#;
    let response = load_subscription_json(&url, identity).expect("the device header unlocks it");
    let value = parse_response(&response);
    assert_eq!(value["outbounds"].as_array().map(Vec::len), Some(2));
}

#[test]
fn cookie_mode_keeps_the_device_headers_and_drops_x_hwid() {
    let (url, requests) = spawn_capturing_server("200 OK", &[], SHARE_LIST.as_bytes());
    let identity = r#"{"hwid":{"cookie_mode":true},"device":{"device_os":"android"}}"#;

    load_subscription_json(&url, identity).expect("subscription loads");
    let request = requests
        .recv_timeout(Duration::from_secs(5))
        .expect("request captured");

    assert_eq!(request_header(&request, "X-HWID"), None);
    assert_eq!(request_header(&request, "Cookie").as_deref(), Some("1"));
    assert_eq!(
        request_header(&request, "X-Device-OS").as_deref(),
        Some("Android")
    );
}

#[test]
fn non_ascii_device_metadata_is_skipped_not_fatal() {
    let (url, requests) = spawn_capturing_server("200 OK", &[], SHARE_LIST.as_bytes());
    let identity = r#"{"device":{"device_model":"Телефон","os_version":"14"}}"#;

    load_subscription_json(&url, identity)
        .expect("optional metadata must not fail the subscription");
    let request = requests
        .recv_timeout(Duration::from_secs(5))
        .expect("request captured");

    assert_eq!(request_header(&request, "X-Device-model"), None);
    assert_eq!(request_header(&request, "X-Ver-OS").as_deref(), Some("14"));
}

#[test]
fn hwid_is_not_sent_when_master_is_disabled() {
    let identity = r#"{"api_version":1,"hwid":{"master_enabled":false}}"#;
    let (url, requests) = spawn_capturing_server("200 OK", &[], SHARE_LIST.as_bytes());

    let response = load_subscription_json(&url, identity).expect("subscription loads");
    let request = requests
        .recv_timeout(Duration::from_secs(5))
        .expect("request captured");

    assert_eq!(request_header(&request, "X-HWID"), None);
    assert_eq!(request_header(&request, "Cookie"), None);
    let value = parse_response(&response);
    assert_eq!(value["hwid"]["mode"], "omit");
    assert_eq!(value["hwid"]["send"], false);
    assert_eq!(value["hwid"]["cookie"], false);
}

#[test]
fn per_subscription_override_cannot_bypass_master_off() {
    let identity = r#"{"hwid":{"master_enabled":false,"per_subscription_override":true}}"#;
    let (url, requests) = spawn_capturing_server("200 OK", &[], SHARE_LIST.as_bytes());

    let response = load_subscription_json(&url, identity).expect("subscription loads");
    let request = requests
        .recv_timeout(Duration::from_secs(5))
        .expect("request captured");

    assert_eq!(request_header(&request, "X-HWID"), None);
    assert_eq!(request_header(&request, "Cookie"), None);
    let value = parse_response(&response);
    assert_eq!(value["hwid"]["mode"], "omit");
    assert_eq!(value["hwid"]["send"], false);
}

#[test]
fn per_subscription_override_disables_sending() {
    let identity = r#"{"hwid":{"per_subscription_override":false}}"#;
    let (url, requests) = spawn_capturing_server("200 OK", &[], SHARE_LIST.as_bytes());

    load_subscription_json(&url, identity).expect("subscription loads");
    let request = requests
        .recv_timeout(Duration::from_secs(5))
        .expect("request captured");

    assert_eq!(request_header(&request, "X-HWID"), None);
    assert_eq!(request_header(&request, "Cookie"), None);
}

#[test]
fn cookie_mode_sends_cookie_instead_of_x_hwid() {
    let identity = r#"{"hwid":{"cookie_mode":true}}"#;
    let (url, requests) = spawn_capturing_server("200 OK", &[], SHARE_LIST.as_bytes());

    let response = load_subscription_json(&url, identity).expect("subscription loads");
    let request = requests
        .recv_timeout(Duration::from_secs(5))
        .expect("request captured");

    assert_eq!(request_header(&request, "X-HWID"), None);
    assert_eq!(request_header(&request, "Cookie").as_deref(), Some("1"));
    let value = parse_response(&response);
    assert_eq!(value["hwid"]["mode"], "cookie");
    assert_eq!(value["hwid"]["cookie"], true);
}

#[test]
fn url_meta_disables_hwid_for_the_request() {
    let (url, requests) = spawn_capturing_server("200 OK", &[], SHARE_LIST.as_bytes());
    let url = format!("{url}#subscription-send-hwid-enabled=false");

    let response = load_subscription_json(&url, DEFAULT_IDENTITY).expect("subscription loads");
    let request = requests
        .recv_timeout(Duration::from_secs(5))
        .expect("request captured");

    assert_eq!(request_header(&request, "X-HWID"), None);
    assert_eq!(request_header(&request, "Cookie"), None);
    let value = parse_response(&response);
    assert_eq!(value["hwid"]["send"], false);
}

#[test]
fn url_meta_switches_the_request_to_cookie() {
    let (url, requests) = spawn_capturing_server("200 OK", &[], SHARE_LIST.as_bytes());
    let url = format!("{url}?subscription-hwid-in-cookie-enable=true");

    load_subscription_json(&url, DEFAULT_IDENTITY).expect("subscription loads");
    let request = requests
        .recv_timeout(Duration::from_secs(5))
        .expect("request captured");

    assert_eq!(request_header(&request, "X-HWID"), None);
    assert_eq!(request_header(&request, "Cookie").as_deref(), Some("1"));
}

#[test]
fn response_meta_reports_effective_flags() {
    let (url, _requests) = spawn_capturing_server(
        "200 OK",
        &[("subscription-send-hwid-enabled", "false")],
        SHARE_LIST.as_bytes(),
    );

    let response = load_subscription_json(&url, DEFAULT_IDENTITY).expect("subscription loads");
    let value = parse_response(&response);

    assert_eq!(value["hwid"]["mode"], "omit");
    assert_eq!(value["hwid"]["send"], false);
}

#[test]
fn invalid_meta_values_are_ignored() {
    let (url, _requests) = spawn_capturing_server(
        "200 OK",
        &[
            ("subscription-send-hwid-enabled", "banana"),
            ("subscription-hwid-in-cookie-enable", "maybe"),
        ],
        SHARE_LIST.as_bytes(),
    );

    let response = load_subscription_json(&url, DEFAULT_IDENTITY).expect("subscription loads");
    let value = parse_response(&response);

    assert_eq!(value["hwid"]["mode"], "header");
    assert_eq!(value["hwid"]["send"], true);
    assert_eq!(value["hwid"]["cookie"], false);
}

#[test]
fn invalid_hwid_settings_are_rejected() {
    let error = parse_subscription_json(
        &base64_text(SHARE_LIST),
        "",
        r#"{"hwid":{"master_enabled":"yes"}}"#,
    )
    .expect_err("master_enabled must be a boolean");

    assert!(matches!(error, SubscriptionError::InvalidInput(_)));
    assert_eq!(
        exception_class(&error),
        "java/lang/IllegalArgumentException"
    );
}

/// Secrets that must never appear in an error message
/// (`contracts/jni.md`: "текст не содержит URL и HWID").
const URL_PASSWORD: &str = "s3cr3t-pw";
const URL_UUID: &str = "11111111-1111-4111-8111-111111111111";
const HWID_SECRET: &str = "HWID-SECRET";

/// Asserts that `message` contains none of the secrets.
fn assert_no_secrets(message: &str) {
    for secret in [URL_PASSWORD, URL_UUID, HWID_SECRET] {
        assert!(
            !message.contains(secret),
            "secret {secret:?} leaked into {message:?}"
        );
    }
}

#[test]
fn url_credentials_are_masked_in_error_messages() {
    let urls = [
        // Valid URL, but nothing listens on the port: transport error.
        format!("https://user:{URL_PASSWORD}@{URL_UUID}@127.0.0.1:1/sub"),
        // Public plain HTTP is refused before any request.
        format!("http://user:{URL_PASSWORD}@example.com/sub"),
        // Schemes the fetcher does not support.
        format!("ftp://user:{URL_PASSWORD}@example.com/sub"),
        // Not parseable at all.
        format!("https://user:{URL_PASSWORD}@exa mple.com/sub"),
        format!("not a url {URL_PASSWORD} {URL_UUID}"),
    ];

    for url in urls {
        let error = load_subscription_json(&url, DEFAULT_IDENTITY).expect_err("URL must fail");
        let message = error.to_string();
        assert_no_secrets(&message);
        assert!(
            !message.contains("127.0.0.1") && !message.contains("example.com"),
            "host leaked into {message:?}"
        );
    }
}

#[test]
fn identity_secrets_are_masked_in_error_messages() {
    let identities = [
        // Invalid JSON that carries the secret as text.
        format!(r#"{{"api_version":1,"config":{{"custom_value":"{HWID_SECRET}"}}"#),
        // Wrong types around the secret.
        format!(r#"{{"config":{{"mode":42,"custom_value":"{HWID_SECRET}"}}}}"#),
        format!(r#"{{"hwid":{{"master_enabled":"{HWID_SECRET}"}}}}"#),
    ];

    for identity in identities {
        let error = parse_subscription_json(&base64_text(SHARE_LIST), "", &identity)
            .expect_err("identity must fail");
        assert_no_secrets(&error.to_string());
    }

    // A HWID that is invalid as an HTTP header value fails before the request.
    let error = load_subscription_json(
        "http://127.0.0.1:1/sub",
        &format!(r#"{{"config":{{"custom_value":"{HWID_SECRET} with space"}}}}"#),
    )
    .expect_err("invalid HWID header value");
    assert_no_secrets(&error.to_string());
}

#[test]
fn non_string_identity_mode_is_rejected() {
    for identity in [
        r#"{"config":{"mode":42}}"#,
        r#"{"config":{"mode":true}}"#,
        r#"{"config":{"mode":[]}}"#,
    ] {
        let error = parse_subscription_json(&base64_text(SHARE_LIST), "", identity)
            .expect_err("mode must be a string");
        assert!(
            matches!(error, SubscriptionError::InvalidInput(_)),
            "identity {identity}: {error:?}"
        );
        assert_eq!(
            exception_class(&error),
            "java/lang/IllegalArgumentException"
        );
    }
}

#[test]
fn null_identity_mode_keeps_the_default() {
    let response = parse_subscription_json(
        &base64_text(SHARE_LIST),
        "",
        r#"{"config":{"mode":null,"custom_value":"x"}}"#,
    )
    .expect("null mode means default");
    let value = parse_response(&response);

    assert_eq!(value["identity"], "x");
}

#[test]
fn repeated_load_does_not_duplicate_outbounds() {
    let first = parse_subscription_json(&base64_text(SHARE_LIST), "", DEFAULT_IDENTITY)
        .expect("first load");
    let first_value = parse_response(&first);
    let count = first_value["outbounds"]
        .as_array()
        .expect("outbounds")
        .len();
    assert_eq!(count, 2);

    for run in 0..5 {
        let again = parse_subscription_json(&base64_text(SHARE_LIST), "", DEFAULT_IDENTITY)
            .expect("repeated load");
        let value = parse_response(&again);
        let outbounds = value["outbounds"].as_array().expect("outbounds");
        assert_eq!(
            outbounds.len(),
            count,
            "run {run} changed the outbound count"
        );
        let mut tags: Vec<&str> = outbounds
            .iter()
            .map(|outbound| outbound["tag"].as_str().expect("tag"))
            .collect();
        tags.sort_unstable();
        tags.dedup();
        assert_eq!(tags.len(), count, "run {run} produced duplicate tags");
        assert_eq!(value, first_value, "run {run} is not idempotent");
    }
}

#[test]
fn malformed_bodies_report_errors_instead_of_panicking() {
    let identities = ["", "null", "[]", "{}", r#"{"api_version":2}"#];
    let headers = ["", "null", "[]", r#"{"a":null}"#];
    let bodies = [
        "",
        "=",
        "====",
        "AAAA",
        "\u{feff}",
        "  ",
        "a",
        "//",
        "###",
        "%%%",
        &base64_text("null"),
        &base64_text("[]"),
        &base64_text("{}"),
        &base64_text("---\nproxies: [\n"),
        &base64_text("vmess://!!!broken\n"),
    ];

    for body in bodies {
        for identity in identities {
            for header in headers {
                // Any returned error must carry a non-empty message; the point
                // is that none of this panics.
                if let Err(error) = parse_subscription_json(body, header, identity) {
                    assert!(
                        !error.to_string().is_empty(),
                        "empty error for body {body:?} header {header:?} identity {identity:?}"
                    );
                }
            }
        }
    }
}

#[test]
fn accepts_post_quantum_encryption_in_subscription() {
    // 32-byte X25519 key, base64url without padding: the shortest form of the
    // `mlkem768x25519plus` value. Providers ship a 1184-byte ML-KEM-768 key.
    const X25519_KEY: &str = "ERERERERERERERERERERERERERERERERERERERERERE";
    let encryption = format!("mlkem768x25519plus.native.0rtt.{X25519_KEY}");
    let json = format!(
        r#"[{{"tag":"pq","protocol":"vless","settings":{{"vnext":[{{"address":"198.51.100.7","port":443,"users":[{{"id":"22222222-2222-4222-8222-222222222222","encryption":"{encryption}"}}]}}]}},"streamSettings":{{"security":"reality","realitySettings":{{"serverName":"www.example.com","publicKey":"ERERERERERERERERERERERERERERERERERERERERERE","shortId":"aa","fingerprint":"chrome"}}}}}}]"#
    );
    let share = format!(
        "vless://22222222-2222-4222-8222-222222222222@203.0.113.30:443?security=reality&sni=www.example.com&pbk=ERERERERERERERERERERERERERERERERERERERERERE&sid=aa&fp=chrome&encryption={encryption}#PQ-link"
    );

    let response = parse_subscription_json(&base64_text(&json), "", DEFAULT_IDENTITY)
        .expect("a JSON entry with VLESS encryption must load");
    let value = parse_response(&response);
    let outbounds = value["outbounds"].as_array().expect("outbounds");
    assert_eq!(
        outbounds.len(),
        1,
        "the entry must not be skipped, warnings: {:?}",
        value["warnings"]
    );
    assert_eq!(outbounds[0]["tag"], "pq");
    assert_eq!(
        outbounds[0]["raw"]["settings"]["vnext"][0]["users"][0]["encryption"], encryption,
        "the encryption string must survive the JNI round trip"
    );
    assert!(
        value["warnings"].as_array().expect("warnings").is_empty(),
        "no warnings for a supported entry: {:?}",
        value["warnings"]
    );

    let response = parse_subscription_json(&base64_text(&share), "", DEFAULT_IDENTITY)
        .expect("a share link with VLESS encryption must load");
    let value = parse_response(&response);
    let outbounds = value["outbounds"].as_array().expect("outbounds");
    assert_eq!(outbounds.len(), 1, "the link must not be skipped");
    assert_eq!(outbounds[0]["name"], "PQ-link");
    assert_eq!(
        outbounds[0]["raw"]["settings"]["vnext"][0]["users"][0]["encryption"], encryption,
        "share links carry encryption through the same pipeline"
    );
}
