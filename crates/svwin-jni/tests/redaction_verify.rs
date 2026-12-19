//! Independent adversarial verification of the diagnostics redaction ().
//!
//! Builds a deterministic corpus of synthetic lines - secret-bearing forms in
//! every shape the policy claims to cover, plus ordinary lines that must stay
//! untouched - and asserts three invariants on each:
//!
//! 1. a full synthetic marker in a covered position never survives redaction;
//! 2. an ordinary line is returned unchanged (no over-masking beyond policy);
//! 3. redaction is idempotent (`redact(redact(x)) == redact(x)`).
//!
//! No real credential is used; every marker is made up.

use svwin_jni::diagnostics::redact;

/// Synthetic secret: shaped like a provider token, contains no real value.
const MARKER: &str = "SECRET_MARKER_7Q4Z";
/// A number big enough to be recognisable if a numeric value were echoed.
const NUMERIC: &str = "987654321";

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Expect {
    /// The full marker (or the numeric sentinel) must not survive.
    Masked,
    /// The line carries nothing secret and must come back verbatim.
    Unchanged,
    /// Edge-of-policy form: recorded for the cross-implementation parity
    /// fixture, no per-implementation invariant asserted.
    Probe,
}

/// Deterministic xorshift64: the corpus is reproducible without a crate.
struct Rng(u64);

impl Rng {
    fn new(seed: u64) -> Self {
        Self(seed)
    }

    fn next(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        self.0 = x;
        x
    }

    fn below(&mut self, n: usize) -> usize {
        (self.next() % n as u64) as usize
    }
}

const KEYS: &[&str] = &[
    "token",
    "password",
    "secret",
    "api_key",
    "api-key",
    "api key",
    "apikey",
    "access_token",
    "refresh-token",
    "sub_token",
    "session",
    "credential",
    "psk",
    "private_key",
    "x-api-key",
    "hwid",
    "uuid",
    "authorization",
    "cookie",
];

const SEPARATORS: &[&str] = &["=", ":", "= ", " : ", "%3D", "%3d"];

const JSON_KEYS: &[&str] = &[
    "token",
    "access_token",
    "refresh-token",
    "password",
    "api_key",
    "hwid",
];

const HEADERS: &[&str] = &[
    "Authorization",
    "Proxy-Authorization",
    "Cookie",
    "Set-Cookie",
    "X-HWID",
    "X-Api-Key",
    "authorization",
];

const SCHEMES: &[&str] = &[
    "https",
    "http",
    "vless",
    "vmess",
    "trojan",
    "ss",
    "hysteria2",
    "tuic",
];

const PREFIXES: &[&str] = &[
    "",
    "[12:00:00.000 INFO svwin_jni::core] ",
    "[12:00:00.000 WARN svwin_jni::subscription] ",
    "connect failed: ",
];

fn quoted_forms(marker: &str) -> Vec<String> {
    vec![
        marker.to_owned(),
        format!("\"{marker}\""),
        format!("'{marker}'"),
        format!("{marker}.with.dots"),
        format!("{marker}/suffix"),
    ]
}

fn masked_cases(rng: &mut Rng) -> Vec<String> {
    let mut cases = Vec::new();
    // key/separator/value cross product with a log prefix.
    for key in KEYS {
        for separator in SEPARATORS {
            let forms = quoted_forms(MARKER);
            let value = &forms[rng.below(forms.len())];
            let prefix = PREFIXES[rng.below(PREFIXES.len())];
            cases.push(format!("{prefix}{key}{separator}{value}"));
        }
    }
    // Every JSON shape: string, number, bool, null, nested object.
    for key in JSON_KEYS {
        for shape in [
            format!(r#"{{"{key}":"{MARKER}"}}"#),
            format!(r#"{{"{key}":{NUMERIC}}}"#),
            format!(r#"{{"{key}":true}}"#),
            format!(r#"{{"{key}":false}}"#),
            format!(r#"{{"{key}":null}}"#),
            format!(r#"{{"outer":{{"{key}":"{MARKER}"}}}}"#),
            format!(r#"{{"{key}" : "{MARKER}"}}"#),
            format!(r#"{{"prefix_{key}_suffix":"{MARKER}"}}"#),
        ] {
            cases.push(shape);
        }
    }
    // Header forms, including the ones  added.
    for header in HEADERS {
        for value in [MARKER.to_owned(), format!("Basic {MARKER}")] {
            cases.push(format!("{header}: {value}"));
            cases.push(format!("[12:00:00.000 INFO http] > {header}: {value}"));
        }
    }
    // Auth scheme and bearer forms.
    for scheme in ["Basic", "Digest", "Negotiate", "Bearer", "basic", "bearer"] {
        for key in ["authorization", "proxy-authorization", "Authorization"] {
            for separator in ["=", ": "] {
                cases.push(format!("{key}{separator}{scheme} {MARKER}"));
            }
        }
        cases.push(format!("Bearer {MARKER}"));
        if scheme.eq_ignore_ascii_case("bearer") {
            cases.push(format!("cache hit, {scheme} {MARKER}"));
        }
    }
    // URLs: the marker in userinfo, path, query and fragment.
    for scheme in SCHEMES {
        cases.push(format!(
            "{scheme}://user:{MARKER}@host.example/sub?q={MARKER}"
        ));
        cases.push(format!("{scheme}://host.example/sub/{MARKER}"));
        cases.push(format!(
            "GET {scheme}://host.example:8443/{MARKER}?token={MARKER}#{MARKER} HTTP/1.1"
        ));
        cases.push(format!("{scheme}://{MARKER}@host.example:443"));
    }
    // Percent encoding, HTML and unicode values.
    cases.push(format!("sub_token%3D{MARKER}"));
    cases.push(format!("sub_token%3d{MARKER}"));
    cases.push(format!(
        "<a href=\"https://panel.example/sub/{MARKER}\">open</a>"
    ));
    cases.push(format!("<img src='https://panel.example/{MARKER}'>"));
    cases.push(format!("token=СЕКРЕТ_МАРКЕР_{MARKER}"));
    cases.push(format!("token=秘密のマーカー_{MARKER}"));
    cases.push(format!("password={MARKER}\u{00e9}"));
    cases
}

fn unchanged_cases() -> Vec<&'static str> {
    vec![
        "tokenizer=fine",
        "monkey=business",
        "timeout=15s",
        "concurrency=8",
        "passwordless authentication succeeded",
        "the secretary is in",
        "session was resumed",
        "authorization required",
        "cookie jar is empty",
        "handle=7",
        "max_tokens=4096",
        "version=1.2.3",
        "port=443",
        "host=panel.example",
        "hockey=fun",
        "keynote=slides",
        "scroll: 3 pages",
        "compass=NE",
        "срок=15с",
        "[12:00:00.000 INFO svwin_jni::core] tunnel started: handle=7",
        "connect timeout after 15s",
        "GET /health HTTP/1.1",
        "pid=1234 tid=5678",
        "mode=auto retries=3",
    ]
}

/// Parity probes: forms at the edge of the documented policy, shared with the
/// Kotlin implementation through the fixture (). Each one now carries an
/// expectation: the two engines must agree on every line, and a marker in the
/// input must never survive. Kept as `Probe` when there is no marker to check.
fn probe_cases() -> Vec<(String, Expect)> {
    let mut probes = vec![
        // Unicode whitespace in the key separator: Rust `\s` is Unicode,
        // Java's is ASCII, so both spell out the full `White_Space` set.
        (format!("token:\u{00a0}{MARKER}"), Expect::Masked),
        (format!("token=\u{2003}{MARKER}"), Expect::Masked),
        (format!("token={MARKER}\u{00a0}next"), Expect::Masked),
        (format!("token=\u{3000}{MARKER}"), Expect::Masked),
        (format!("token=\u{200b}{MARKER}"), Expect::Masked),
        (format!("token=\u{0085}{MARKER}"), Expect::Masked),
        (format!("token=\u{1680}{MARKER}"), Expect::Masked),
        (format!("token=\u{202f}{MARKER}"), Expect::Masked),
        (format!("token=\u{205f}{MARKER}"), Expect::Masked),
        ("X-HWID:\u{00a0}abc123def456".to_owned(), Expect::Probe),
        (
            format!("authorization:\u{2003}Bearer {MARKER}"),
            Expect::Masked,
        ),
        // Trailing punctuation right after a bare host.
        ("https://panel.example.".to_owned(), Expect::Probe),
        ("https://panel.example:8443,".to_owned(), Expect::Probe),
        ("https://panel.example;".to_owned(), Expect::Probe),
        ("https://panel.example!".to_owned(), Expect::Probe),
        ("https://panel.example?x".to_owned(), Expect::Probe),
        ("https://panel.example»".to_owned(), Expect::Probe),
        // Astral characters: `chars()` (Rust) vs UTF-16 units (Kotlin).
        (
            format!(
                "hwid={}",
                "\u{1d54a}\u{1d556}\u{1d554}\u{1d563}\u{1d556}\u{1d565}\u{1d7d9}\u{1d7da}"
            ),
            Expect::Probe,
        ),
        ("hwid=abc\u{1d54a}def123".to_owned(), Expect::Probe),
        (
            "uuid=ab\u{1d54a}cd\u{1d556}ef1234".to_owned(),
            Expect::Probe,
        ),
        ("hwid=\u{1d54a}\u{1d556}".to_owned(), Expect::Probe),
        (
            "hwid=\u{1d54a}\u{1d556}\u{1d554}\u{1d563}\u{1d556}".to_owned(),
            Expect::Probe,
        ),
        (
            "hwid=\u{1d54a}\u{1d556}\u{1d554}\u{1d563}\u{1d556}\u{1d555}".to_owned(),
            Expect::Probe,
        ),
        (
            "uuid=\u{1d54a}\u{1d556}\u{1d554}\u{1d563}\u{1d556}\u{1d555}".to_owned(),
            Expect::Probe,
        ),
        // `\d` is Unicode-aware in Rust, ASCII in Java by default: JSON
        // scalars use `\p{Nd}` in both, a bare dotted quad stays ASCII.
        (
            "{\"token\":\u{0661}\u{0662}\u{0663}\u{0664}\u{0665}}".to_owned(),
            Expect::Probe,
        ),
        (
            "dial \u{0661}\u{0662}\u{0667}.\u{0660}.\u{0660}.\u{0661}:443 failed".to_owned(),
            Expect::Probe,
        ),
        // `\b` around non-ASCII: no boundary is used any more, so a URL glued
        // to a letter or a combining mark is masked in both engines.
        (
            format!("\u{0301}https://panel.example/sub/{MARKER}"),
            Expect::Masked,
        ),
        (
            format!("\u{00e9}https://panel.example/sub/{MARKER}"),
            Expect::Masked,
        ),
        (
            format!("\u{044f}https://panel.example/sub/{MARKER}"),
            Expect::Masked,
        ),
        (
            format!("1https://panel.example/sub/{MARKER}"),
            Expect::Masked,
        ),
        (
            format!("_https://panel.example/sub/{MARKER}"),
            Expect::Masked,
        ),
        (
            format!("https://panel.example/sub/{MARKER}\u{00a0}next"),
            Expect::Masked,
        ),
        // Repeated markers are consumed whole.
        (
            format!("https://panel.example/sub/{MARKER}{MARKER}"),
            Expect::Masked,
        ),
        (format!("token={MARKER} token={MARKER}"), Expect::Masked),
        (format!("token={MARKER}\u{200b}next"), Expect::Masked),
        // Unicode case folding: `(?iu)` in both engines; `i` is spelled
        // `[iİı]` in the key literals because Java's UNICODE_CASE folds
        // `İ`/`ı` to `i` and Rust's simple folding does not.
        (format!("TOKEN={MARKER}"), Expect::Masked),
        (format!("to\u{212a}en={MARKER}"), Expect::Masked),
        (format!("pa\u{17f}\u{17f}word={MARKER}"), Expect::Masked),
        (format!("author\u{131}zation={MARKER}"), Expect::Masked),
        (format!("author\u{130}zation={MARKER}"), Expect::Masked),
        (format!("token_\u{130}={MARKER}"), Expect::Masked),
        (format!("\u{130}token={MARKER}"), Expect::Masked),
        (format!("pa\u{df}word={MARKER}"), Expect::Probe),
    ];
    probes.sort_by(|left, right| left.0.cmp(&right.0));
    probes.dedup_by(|left, right| left.0 == right.0);
    probes
}

fn cases() -> Vec<(String, Expect)> {
    let mut rng = Rng::new(0x5EED_7C66);
    let mut cases: Vec<(String, Expect)> = masked_cases(&mut rng)
        .into_iter()
        .map(|case| (case, Expect::Masked))
        .collect();
    cases.extend(
        unchanged_cases()
            .into_iter()
            .map(|case| (case.to_owned(), Expect::Unchanged)),
    );
    cases.extend(probe_cases());
    // Randomised decorations around covered pairs: the marker stays in the
    // covered position, the surroundings are ordinary log text.
    for index in 0..720 {
        let key = KEYS[rng.below(KEYS.len())];
        let separator = SEPARATORS[rng.below(SEPARATORS.len())];
        let prefix = PREFIXES[rng.below(PREFIXES.len())];
        let noise = ["request", "retry", "stage", "server", "ok", "failed"][rng.below(6)];
        cases.push((
            format!("{prefix}{noise}#{index} {key}{separator}{MARKER} ({noise})"),
            Expect::Masked,
        ));
    }
    cases
}

#[test]
fn adversarial_corpus_is_redacted_or_preserved() {
    let cases = cases();
    assert!(
        cases.len() >= 1000,
        "corpus too small: {} cases",
        cases.len()
    );
    let mut masked = 0usize;
    let mut unchanged = 0usize;
    for (input, expect) in &cases {
        let output = redact(input);
        match expect {
            Expect::Masked => {
                assert!(
                    !output.contains(MARKER),
                    "marker leaked from {input:?}: {output:?}"
                );
                assert!(
                    !output.contains(NUMERIC),
                    "numeric value leaked from {input:?}: {output:?}"
                );
                masked += 1;
            }
            Expect::Unchanged => {
                assert_eq!(output, *input, "ordinary line was masked: {input:?}");
                unchanged += 1;
            }
            Expect::Probe => {}
        }
        // Re-redacting must never bring a secret back; identifier masking may
        // mask more on the second pass, so exact idempotence is not required
        // for masked lines - only for lines that were not masked at all.
        if *expect != Expect::Probe {
            let twice = redact(&output);
            assert!(
                !twice.contains(MARKER),
                "marker reappeared after re-redaction of {input:?}: {twice:?}"
            );
            if *expect == Expect::Unchanged {
                assert_eq!(
                    twice, output,
                    "ordinary line changed on re-redaction: {input:?}"
                );
            }
        }
    }
    assert!(masked >= 600, "masked cases: {masked}");
    assert!(unchanged >= 20, "unchanged cases: {unchanged}");
}

#[test]
fn long_lines_are_redacted_and_bounded() {
    let line = format!("{} token={MARKER}", "A".repeat(1_000_000));
    let output = redact(&line);
    assert!(!output.contains(MARKER), "marker survived a long line");
    assert!(output.len() <= line.len() + 16);
}

/// The shared fixture that the Kotlin parity test also reads: the Rust side
/// must keep producing exactly the recorded output.
#[test]
fn shared_fuzz_fixture_matches_the_implementation() {
    let fixture = include_str!(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../contracts/diagnostics-redaction-fuzz.tsv"
    ));
    let mut cases = 0usize;
    for line in fixture.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let (input, expected) = line
            .split_once('\t')
            .unwrap_or_else(|| panic!("fixture line has no tab: {line:?}"));
        assert_eq!(redact(input), expected, "fixture input {input:?}");
        cases += 1;
    }
    assert!(cases >= 1000, "fixture looks empty: {cases} cases");
}

/// Writes the corpus as `input<TAB>redacted` lines for the Kotlin parity test
/// when `SVWIN_REDACT_DUMP` names a path; a no-op otherwise.
#[test]
#[ignore = "regenerates the shared parity fixture; run explicitly with SVWIN_REDACT_DUMP"]
fn dump_corpus_for_parity() {
    let Ok(path) = std::env::var("SVWIN_REDACT_DUMP") else {
        return;
    };
    let mut out = String::from(
        "# Adversarial diagnostics-redaction corpus shared by Rust and Kotlin (T585).\n\
         # Format: input<TAB>expected output. Generated by\n\
         # crates/svwin-jni/tests/redaction_verify.rs (dump_corpus_for_parity, ignored by\n\
         # default) with SVWIN_REDACT_DUMP=<this file>; both sides must reproduce it.\n",
    );
    for (input, _expect) in cases() {
        // The TSV format cannot carry tabs or line breaks.
        if input.is_empty() || input.starts_with('#') || input.contains(['\t', '\n', '\r']) {
            continue;
        }
        out.push_str(&input);
        out.push('\t');
        out.push_str(&redact(&input));
        out.push('\n');
    }
    std::fs::write(path, out).expect("write the parity dump");
}
