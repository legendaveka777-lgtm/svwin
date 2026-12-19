//! In-memory diagnostics: a bounded ring buffer of log lines with secret
//! redaction, exported to Kotlin through `dumpLogs`.
//!
//! The buffer is the client-side half of  §5.4: it
//! keeps the last [`RING_CAPACITY`] lines (hard-capped at
//! [`RING_BUDGET_BYTES`]) for a user-initiated diagnostics report and never
//! leaves the device on its own. Every line goes through [`redact`] before it
//! is stored, so HWID, UUID, subscription URLs and credentials cannot end up
//! in the dump even when a caller logs them by mistake.

use std::collections::VecDeque;
use std::fmt::Write as _;
use std::sync::{Mutex, MutexGuard, Once, OnceLock, PoisonError};
use std::time::{SystemTime, UNIX_EPOCH};

use log::{Level, LevelFilter, Log, Metadata, Record};
use regex::Regex;

/// Maximum number of log lines kept in the ring buffer.
pub const RING_CAPACITY: usize = 10_000;
/// Maximum bytes kept across all lines (§5.4: ≤ 1 MiB).
pub const RING_BUDGET_BYTES: usize = 1024 * 1024;
/// Maximum length of a single line in bytes; longer lines are truncated to
/// this many bytes, the 3-byte `…` marker included.
pub const MAX_LINE_BYTES: usize = 4096;

/// Bounded FIFO of formatted log lines.
///
/// Pushing when full drops the oldest line first; the byte budget is enforced
/// the same way, so a burst of huge lines cannot grow the buffer past
/// `budget` bytes.
#[derive(Debug)]
pub struct RingBuffer {
    lines: VecDeque<String>,
    bytes: usize,
    capacity: usize,
    budget: usize,
}

impl RingBuffer {
    /// Creates a buffer holding at most `capacity` lines and `budget` bytes.
    #[must_use]
    pub fn new(capacity: usize, budget: usize) -> Self {
        Self {
            lines: VecDeque::new(),
            bytes: 0,
            capacity: capacity.max(1),
            budget,
        }
    }

    /// Appends one line, evicting the oldest entries when the buffer is full.
    ///
    /// Newlines are stripped (one record is always one line) and the line is
    /// truncated to [`MAX_LINE_BYTES`] and to the byte budget.
    pub fn push(&mut self, line: &str) {
        let limit = MAX_LINE_BYTES.min(self.budget.saturating_sub(1));
        let line = truncate_line(line, limit);
        if line.is_empty() {
            return;
        }
        let line_bytes = line.len() + 1; // the joining newline
        while !self.lines.is_empty()
            && (self.lines.len() >= self.capacity || self.bytes + line_bytes > self.budget)
        {
            self.pop_oldest();
        }
        self.lines.push_back(line);
        self.bytes += line_bytes;
    }

    /// Returns the stored lines joined by newlines, oldest first.
    #[must_use]
    pub fn dump(&self) -> String {
        self.lines
            .iter()
            .map(String::as_str)
            .collect::<Vec<_>>()
            .join("\n")
    }

    /// Number of stored lines.
    #[must_use]
    pub fn len(&self) -> usize {
        self.lines.len()
    }

    /// Whether the buffer holds no lines.
    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.lines.is_empty()
    }

    /// Approximate size of the stored lines in bytes, including separators.
    #[must_use]
    pub fn bytes(&self) -> usize {
        self.bytes
    }

    fn pop_oldest(&mut self) {
        if let Some(oldest) = self.lines.pop_front() {
            self.bytes = self.bytes.saturating_sub(oldest.len() + 1);
        }
    }
}

/// Removes line breaks and cuts `line` to at most `max_bytes` on a char
/// boundary, counting the `…` marker of a truncated line inside the limit.
fn truncate_line(line: &str, max_bytes: usize) -> String {
    let mut flat = String::with_capacity(line.len());
    for ch in line.chars() {
        if ch != '\n' && ch != '\r' {
            flat.push(ch);
        }
    }
    if flat.len() <= max_bytes {
        return flat;
    }
    // The marker is part of the limit: a caller's byte budget (the ring
    // buffer's) must hold the whole stored line, marker and separator.
    let marker = '…';
    let marker_len = marker.len_utf8();
    let content = max_bytes.saturating_sub(marker_len);
    let mut end = 0;
    for (index, ch) in flat.char_indices() {
        if index + ch.len_utf8() > content {
            break;
        }
        end = index + ch.len_utf8();
    }
    let mut truncated = flat[..end].to_string();
    if max_bytes >= marker_len {
        truncated.push(marker);
    }
    truncated
}

// ---------------------------------------------------------------------------
// Redaction
// ---------------------------------------------------------------------------

/// Keys whose values are identifiers and are partially masked.
const IDENTIFIER_KEYS: &[&str] = &["hwid", "uuid"];
/// Keys whose values are credentials and are fully masked.
///
/// `api[ _-]?key` covers `api_key`, `api-key`, `api key` and `apikey`.
const CREDENTIAL_KEYS: &[&str] = &[
    "password",
    "passwd",
    "secret",
    "token",
    "api[ _-]?key",
    "private[_-]?key",
    "psk",
    "authorization",
    "cookie",
    "session",
    "credential",
];

struct RedactionRules {
    /// `Authorization: …`, `Cookie: …`, `X-HWID: …` - mask the rest of the line.
    header: Regex,
    /// `authorization=Basic …`: mask the scheme and the credential after it.
    auth_scheme: Regex,
    /// `Bearer <token>`.
    bearer: Regex,
    /// `"password": "…"` in JSON.
    json: Regex,
    /// `"token": 12345` - a non-string JSON value under a secret key.
    json_scalar: Regex,
    /// `hwid=…`, `token: …`, `token%3D…`.
    key_value: Regex,
    /// Any `scheme://…` URL.
    url: Regex,
    /// A quoted DNS name (optionally with a port), e.g. `"de.example.com"`.
    hostname: Regex,
    /// A bare IPv4 address.
    ipv4: Regex,
    /// A bare UUID.
    uuid: Regex,
}

static RULES: OnceLock<RedactionRules> = OnceLock::new();

/// Whitespace matched by every rule, spelled so both engines see one set.
///
/// Rust's `\s` is Unicode `White_Space`; Java's `\s` (Kotlin `Regex`) is the
/// ASCII six. The Kotlin mirror appends the remaining `White_Space`
/// characters to its `\s`, and Rust appends the same ones (already inside its
/// `\s`, so the union is unchanged): both then match exactly `White_Space`.
const WS_CHARS: &str =
    r"\s\u{85}\u{a0}\u{1680}\u{2000}-\u{200a}\u{2028}\u{2029}\u{202f}\u{205f}\u{3000}";

/// Expands `i` to `[iİı]`: Java's `UNICODE_CASE` folds `İ`/`ı` to `i`, Rust's
/// simple case folding does not, so spelling the class makes both engines
/// match the same three characters. `[a-z]` ranges get the same two extras.
fn fold_i(word: &str) -> String {
    word.replace('i', "[iİı]")
}

fn rules() -> &'static RedactionRules {
    RULES.get_or_init(|| {
        let ws = WS_CHARS;
        let base = fold_i(&format!(
            "{}|{}",
            IDENTIFIER_KEYS.join("|"),
            CREDENTIAL_KEYS.join("|")
        ));
        // A key is a whole `_`/`-`-separated component of a longer name, so
        // `access_token`, `refresh-token` and `x-api-key` match while
        // `tokenizer` and `monkey` do not: the separator after the key is
        // still required by every rule below.
        // Groups: 1 = full key, 2 = the secret-word component (decides the
        // identifier hint), then the rule-specific groups.
        // Bounded components: an unbounded `(?:[a-z0-9]+[_-])*` makes Java's
        // backtracking engine quadratic on a long alphanumeric run (measured:
        // a 1 MiB line timed out), while Rust's NFA stays linear. The bounds
        // (32 chars, 3 components) cover real key names; a longer composite
        // key is still masked at its secret component, just not preserved
        // whole in the output. Both engines use the identical bound.
        let full = format!(
            "((?:[a-z0-9İı]{{1,32}}[_-]){{0,3}}({base})(?:[_-][a-z0-9İı]{{1,32}}){{0,3}})"
        );
        // No `\b` anywhere: Rust's word boundary is Unicode-aware (letters,
        // marks, digits) while Java's treats non-ASCII letters differently,
        // which made `éhttps://…` a leak in one engine and not the other.
        // Every rule keeps its structural anchor (`://`, `key<sep>`, header
        // colon), so dropping the boundary only widens masking at token
        // edges - it never unmasks - and both engines now agree.
        // `(?iu)`: Unicode case folding in both engines (Java needs the `u`
        // flag; Rust's Unicode mode is already on, `u` is written to match).
        RedactionRules {
            header: Regex::new(&format!(
                r"(?iu)({})[{ws}]*:[{ws}]*[^\r\n]*",
                fold_i("proxy-authorization|authorization|set-cookie|cookie|x-hwid|x-api-key")
            ))
            .expect("static header pattern is valid"),
            auth_scheme: Regex::new(&format!(
                r"(?iu)({})[{ws}]*([=:])[{ws}]*({})[{ws}]+[A-Za-z0-9İı._~+/=-]+",
                fold_i("(?:proxy-)?authorization"),
                fold_i("basic|digest|negotiate|bearer")
            ))
            .expect("static auth-scheme pattern is valid"),
            bearer: Regex::new(&format!(r"(?iu)Bearer[{ws}]+[A-Za-z0-9İı._~+/=-]+"))
                .expect("static bearer pattern is valid"),
            json: Regex::new(&format!(r#"(?iu)"{full}"[{ws}]*:[{ws}]*"([^"]*)""#))
                .expect("static JSON pattern is valid"),
            // `\p{Nd}` covers every Unicode decimal digit in both engines:
            // a numeric-looking value under a secret key is masked even when
            // it is written in Arabic-Indic or another digit set.
            json_scalar: Regex::new(&format!(
                r#"(?iu)"{full}"[{ws}]*:[{ws}]*(-?\p{{Nd}}+(?:\.\p{{Nd}}+)?(?:[eE][+-]?\p{{Nd}}+)?|true|false|null)"#
            ))
            .expect("static JSON scalar pattern is valid"),
            key_value: Regex::new(&format!(
                r#"(?iu){full}([{ws}]*(?:[=:]|%3[Dd])[{ws}]*)("[^"]*"|'[^']*'|[^{ws},;&]+)"#
            ))
            .expect("static key-value pattern is valid"),
            url: Regex::new(&format!(
                r#"(?iu)[a-zİı][a-z0-9İı+.\-]{{1,15}}://[^{ws}"'<>\)\]]+"#
            ))
            .expect("static URL pattern is valid"),
            hostname: Regex::new(
                r#"(?iu)"(?:[a-z0-9İı](?:[a-z0-9İı-]{0,61}[a-z0-9İı])?\.)+[a-zİı]{2,63}(?::[0-9]{1,5})?""#,
            )
            .expect("static hostname pattern is valid"),
            ipv4: Regex::new(r"[0-9]{1,3}(?:\.[0-9]{1,3}){3}")
                .expect("static IPv4 pattern is valid"),
            uuid: Regex::new(
                r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",
            )
            .expect("static UUID pattern is valid"),
        }
    })
}

/// Masks secrets in one log line.
///
/// The policy follows  /10: URLs keep only
/// scheme and host, header values and credentials are replaced entirely, and
/// identifiers (HWID, UUID) keep a short prefix/suffix for correlation.
#[must_use]
pub fn redact(text: &str) -> String {
    let rules = rules();
    let text = rules.header.replace_all(text, "$1: …");
    let text = rules.auth_scheme.replace_all(&text, "$1$2…");
    let text = rules.bearer.replace_all(&text, "Bearer …");
    let text = rules
        .json
        .replace_all(&text, |captures: &regex::Captures<'_>| {
            let key = captures.get(1).map_or("", |group| group.as_str());
            let base = captures.get(2).map_or("", |group| group.as_str());
            let value = captures.get(3).map_or("", |group| group.as_str());
            format!("\"{key}\":\"{}\"", mask_value(base, value))
        });
    let text = rules
        .json_scalar
        .replace_all(&text, |captures: &regex::Captures<'_>| {
            let key = captures.get(1).map_or("", |group| group.as_str());
            let base = captures.get(2).map_or("", |group| group.as_str());
            let value = captures.get(3).map_or("", |group| group.as_str());
            format!("\"{key}\":{}", mask_value(base, value))
        });
    let text = rules
        .key_value
        .replace_all(&text, |captures: &regex::Captures<'_>| {
            let key = captures.get(1).map_or("", |group| group.as_str());
            let base = captures.get(2).map_or("", |group| group.as_str());
            let separator = captures.get(3).map_or("=", |group| group.as_str());
            let value = captures.get(4).map_or("", |group| group.as_str());
            format!("{key}{separator}{}", mask_value(base, value))
        });
    let text = rules
        .url
        .replace_all(&text, |captures: &regex::Captures<'_>| {
            mask_url(captures.get(0).map_or("", |group| group.as_str()))
        });
    // Server names reach errors through `TlsError::InvalidServerName` and
    // similar `{name:?}` formatting, so quoted DNS names are masked too.
    let text = rules.hostname.replace_all(&text, "\"…\"");
    let text = rules.ipv4.replace_all(&text, "…");
    rules
        .uuid
        .replace_all(&text, |captures: &regex::Captures<'_>| {
            mask_identifier(captures.get(0).map_or("", |group| group.as_str()))
        })
        .into_owned()
}

/// Masks a value according to its key: identifiers keep a hint, credentials none.
fn mask_value(key: &str, value: &str) -> String {
    let value = value.trim_matches(|ch| ch == '"' || ch == '\'');
    if IDENTIFIER_KEYS
        .iter()
        .any(|identifier| key.eq_ignore_ascii_case(identifier))
    {
        mask_identifier(value)
    } else {
        "…".to_string()
    }
}

/// `abcdef123456` -> `abcd…56`; short values are hidden completely.
fn mask_identifier(value: &str) -> String {
    let chars: Vec<char> = value.chars().collect();
    if chars.len() <= 6 {
        return "…".to_string();
    }
    let head: String = chars[..4].iter().collect();
    let tail: String = chars[chars.len() - 2..].iter().collect();
    format!("{head}…{tail}")
}

/// Keeps scheme and host of a URL, drops userinfo, path, query and fragment.
fn mask_url(raw: &str) -> String {
    const TRAILING: &[char] = &['.', ',', ';', ':', ')', '!', '?', '»', '"', '\''];
    // A character set, not a substring: `trim_end_matches(&str)` would only
    // strip the exact sequence `.,;:)!?»"'`.
    let trimmed = raw.trim_end_matches(TRAILING);
    let trailing = &raw[trimmed.len()..];
    let Some((scheme, rest)) = trimmed.split_once("://") else {
        return format!("…{trailing}");
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or_default();
    let host = authority.rsplit('@').next().unwrap_or_default();
    if host.is_empty() {
        format!("{scheme}://…{trailing}")
    } else {
        format!("{scheme}://{host}/…{trailing}")
    }
}

// ---------------------------------------------------------------------------
// Logger
// ---------------------------------------------------------------------------

/// `log` sink writing redacted lines into a [`RingBuffer`].
struct DiagnosticsLogger {
    buffer: Mutex<RingBuffer>,
}

impl DiagnosticsLogger {
    fn new() -> Self {
        Self {
            buffer: Mutex::new(RingBuffer::new(RING_CAPACITY, RING_BUDGET_BYTES)),
        }
    }

    fn buffer(&self) -> MutexGuard<'_, RingBuffer> {
        // The buffer is plain data and stays consistent across a panic, so
        // poisoning must not disable diagnostics forever.
        self.buffer.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn dump(&self) -> String {
        self.buffer().dump()
    }
}

/// Highest level kept: warn/error in release, info only in debug builds
/// ().
fn keeps(level: Level) -> bool {
    let max = if cfg!(debug_assertions) {
        Level::Info
    } else {
        Level::Warn
    };
    level <= max
}

impl Log for DiagnosticsLogger {
    fn enabled(&self, metadata: &Metadata<'_>) -> bool {
        keeps(metadata.level())
    }

    fn log(&self, record: &Record<'_>) {
        if !self.enabled(record.metadata()) {
            return;
        }
        let mut line = String::with_capacity(128);
        let _ = write!(
            line,
            "[{} {} {}] {}",
            clock(),
            record.level(),
            record.target(),
            record.args()
        );
        self.buffer().push(&redact(&line));
    }

    fn flush(&self) {}
}

/// `HH:MM:SS.mmm` in UTC, derived from the system clock without a date crate.
fn clock() -> String {
    let Ok(elapsed) = SystemTime::now().duration_since(UNIX_EPOCH) else {
        return "00:00:00.000".to_string();
    };
    let secs = elapsed.as_secs() % 86_400;
    let millis = elapsed.subsec_millis();
    format!(
        "{:02}:{:02}:{:02}.{millis:03}",
        secs / 3_600,
        (secs % 3_600) / 60,
        secs % 60
    )
}

static LOGGER: OnceLock<&'static DiagnosticsLogger> = OnceLock::new();
static INIT: Once = Once::new();

/// Installs the process-wide logger once; later calls are no-ops.
///
/// A host that already installed its own `log` logger keeps it: in that case
/// this ring buffer simply stays empty instead of fighting over the slot.
pub fn init() {
    INIT.call_once(|| {
        let logger: &'static DiagnosticsLogger = Box::leak(Box::new(DiagnosticsLogger::new()));
        if log::set_logger(logger).is_ok() {
            log::set_max_level(if cfg!(debug_assertions) {
                LevelFilter::Info
            } else {
                LevelFilter::Warn
            });
        }
        let _ = LOGGER.set(logger);
    });
}

/// Installs the logger if needed and returns the buffered lines, oldest first.
#[must_use]
pub fn dump_logs() -> String {
    init();
    LOGGER
        .get()
        .map_or_else(String::new, |logger| logger.dump())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ring_buffer_drops_the_oldest_line_on_overflow() {
        let mut buffer = RingBuffer::new(3, RING_BUDGET_BYTES);
        for line in ["one", "two", "three", "four", "five"] {
            buffer.push(line);
        }
        assert_eq!(buffer.len(), 3);
        assert_eq!(buffer.dump(), "three\nfour\nfive");
    }

    #[test]
    fn ring_buffer_respects_the_byte_budget() {
        // Each line takes 4 bytes with its separator.
        let mut buffer = RingBuffer::new(100, 10);
        buffer.push("aaaa");
        buffer.push("bbbb");
        buffer.push("cccc");
        assert!(buffer.bytes() <= 10, "bytes = {}", buffer.bytes());
        assert_eq!(buffer.dump(), "bbbb\ncccc");
    }

    #[test]
    fn ring_buffer_budget_holds_for_one_oversized_line() {
        // A line longer than the whole budget is truncated with the `…`
        // marker; the marker must be counted inside the budget, otherwise a
        // single huge line overflows a small buffer.
        let mut buffer = RingBuffer::new(10, 10);
        buffer.push(&"x".repeat(100));
        assert!(buffer.bytes() <= 10, "bytes = {}", buffer.bytes());
    }

    #[test]
    fn ring_buffer_truncates_long_lines() {
        let mut buffer = RingBuffer::new(10, RING_BUDGET_BYTES);
        let line = "x".repeat(MAX_LINE_BYTES * 2);
        buffer.push(&line);
        let stored = buffer.dump();
        assert!(stored.len() <= MAX_LINE_BYTES + '…'.len_utf8());
        assert!(stored.ends_with('…'));
    }

    #[test]
    fn ring_buffer_strips_line_breaks() {
        let mut buffer = RingBuffer::new(10, RING_BUDGET_BYTES);
        buffer.push("first\nsecond\r\nthird");
        assert_eq!(buffer.dump(), "firstsecondthird");
    }

    #[test]
    fn ring_buffer_is_empty_initially() {
        let buffer = RingBuffer::new(10, RING_BUDGET_BYTES);
        assert!(buffer.is_empty());
        assert_eq!(buffer.dump(), "");
    }

    #[test]
    fn redact_masks_hwid_values() {
        assert_eq!(redact("hwid=abc123def456"), "hwid=abc1…56");
        assert_eq!(redact("X-HWID: abc123def456"), "X-HWID: …");
        assert_eq!(redact("short=hwid: abc"), "short=hwid: …");
    }

    #[test]
    fn redact_masks_uuids() {
        let uuid = "00112233-4455-6677-8899-aabbccddeeff";
        assert_eq!(redact(uuid), "0011…ff");
        assert_eq!(redact(&format!("id={uuid}")), "id=0011…ff");
    }

    #[test]
    fn redact_masks_urls_but_keeps_the_host() {
        assert_eq!(
            redact("GET https://panel.example/sub/TOKEN123 failed"),
            "GET https://panel.example/… failed"
        );
        assert_eq!(
            redact("https://user:pass@panel.example:8443/sub?token=1"),
            "https://panel.example:8443/…"
        );
        assert_eq!(
            redact("vless://uuid@host:443?security=tls"),
            "vless://host:443/…"
        );
    }

    #[test]
    fn redact_masks_credentials() {
        assert_eq!(redact("password=hunter2"), "password=…");
        assert_eq!(redact("token: abc.def.ghi"), "token: …");
        assert_eq!(
            redact(r#"{"protocol":"vless","password":"hunter2"}"#),
            r#"{"protocol":"vless","password":"…"}"#
        );
        assert_eq!(
            redact("Authorization: Bearer abc.def-ghi"),
            "Authorization: …"
        );
        assert_eq!(redact("Cookie: session=abc123"), "Cookie: …");
    }

    #[test]
    fn redaction_matches_the_shared_parity_fixture() {
        // The same TSV is asserted by the Kotlin unit test: both
        // implementations must produce the documented output.
        let fixture = include_str!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../contracts/diagnostics-redaction.tsv"
        ));
        let mut cases = 0;
        for (index, line) in fixture.lines().enumerate() {
            if line.trim().is_empty() || line.starts_with('#') {
                continue;
            }
            let Some((input, expected)) = line.split_once('\t') else {
                panic!("fixture line {} has no tab: {line:?}", index + 1);
            };
            assert_eq!(
                redact(input),
                expected,
                "fixture line {}: {input:?}",
                index + 1
            );
            cases += 1;
        }
        assert!(cases >= 10, "fixture looks empty: {cases} cases");
    }

    #[test]
    fn redact_masks_composed_secret_keys_and_non_string_values() {
        assert_eq!(redact("access_token=SECRET123"), "access_token=…");
        assert_eq!(redact("refresh_token: SECRET123"), "refresh_token: …");
        assert_eq!(redact(r#"{"token":12345}"#), r#"{"token":…}"#);
        assert_eq!(redact("api key: SECRET123"), "api key: …");
        assert_eq!(redact("sub_token%3DSECRET123"), "sub_token%3D…");
        assert_eq!(
            redact("Proxy-Authorization: Basic abc123"),
            "Proxy-Authorization: …"
        );
        assert_eq!(redact("Set-Cookie: a=b"), "Set-Cookie: …");
        assert_eq!(redact("authorization=Bearer abc.def"), "authorization=…");
    }

    #[test]
    fn redact_does_not_mask_ordinary_words_that_contain_a_key() {
        for line in [
            "tokenizer=fine",
            "monkey=business",
            "timeout=15s",
            "concurrency=8",
        ] {
            assert_eq!(redact(line), line);
        }
    }

    #[test]
    fn redact_keeps_ordinary_text() {
        let line = "[12:00:00.000 INFO svwin_jni::core] tunnel started: handle=7";
        assert_eq!(redact(line), line);
        assert_eq!(
            redact("connect timeout after 15s"),
            "connect timeout after 15s"
        );
    }

    #[test]
    fn logger_records_redacted_lines_and_dumps_them() {
        init();
        log::info!("diagnostics test marker: hwid=secret-hwid-123 url=https://example.com/token");
        let dump = dump_logs();
        assert!(dump.contains("diagnostics test marker"), "dump: {dump}");
        assert!(!dump.contains("secret-hwid-123"), "HWID leaked: {dump}");
        assert!(
            !dump.contains("example.com/token"),
            "URL token leaked: {dump}"
        );
        assert!(dump.contains("https://example.com/…"), "dump: {dump}");
    }
}
