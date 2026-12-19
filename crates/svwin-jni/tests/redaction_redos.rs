//! : worst-case scaling and stack-safety regression oracle for `redact`.
//!
//! The rules are fed adversarial lines (long whitespace/quote/alnum runs,
//! unterminated JSON, dotted label sequences) at two sizes. Rust's regex crate
//! is a finite automaton and cannot backtrack catastrophically, so the timing
//! assertion is deliberately generous: it only has to catch a rule that turns
//! quadratic again (4x input would then cost ~16x, not ~4x). The same inputs
//! are pinned functionally, including the long quoted hostname that used to
//! overflow the JVM stack in the Kotlin mirror (expected `"…"`).

use std::time::Instant;

use svwin_jni::diagnostics::redact;

fn repeat(unit: &str, n: usize) -> String {
    let mut out = String::with_capacity(unit.len() * n);
    for _ in 0..n {
        out.push_str(unit);
    }
    out
}

fn worst_case(rule: &str, size: usize) -> String {
    match rule {
        "json_scalar_spaces" => format!("\"token\":{}1x", repeat(" ", size)),
        "key_value_quotes" => format!("token=\"{}\"", repeat("a", size)),
        "hostname_labels" => format!("\"{}{}", repeat("abc.", size / 4), repeat("a", 63)),
        "auth_scheme_many" => {
            format!(
                "{}{}",
                repeat("authorization=", size / 15),
                repeat(" ", size / 2)
            )
        }
        other => panic!("unknown rule {other}"),
    }
}

#[test]
fn long_quoted_hostnames_are_masked_without_stack_growth() {
    // The Kotlin mirror threw StackOverflowError on these before ; both
    // implementations must agree on the masked form.
    let labels = repeat("abc.", 262_144);
    assert_eq!(redact(&format!("\"{labels}com\"")), "\"…\"");
    assert_eq!(redact(&format!("\"{labels}com:443\"")), "\"…\"");
    // No closing quote: not a quoted name, returned verbatim.
    let unterminated = format!("\"{labels}abc");
    assert_eq!(redact(&unterminated), unterminated);
    let big = repeat("abc.", 1_048_576);
    assert_eq!(redact(&format!("\"{big}com\"")), "\"…\"");
}

#[test]
fn worst_case_inputs_scale_linearly() {
    // Debug-build times at 1 MiB are under a second per case; 10 s is the
    // documented budget. 4x input must cost at most 10x time (linear ~4x,
    // quadratic ~16x); the pair is retried because the machine is shared.
    const BUDGET_MS: u128 = 10_000;
    const SCALE_FACTOR: u128 = 10;
    const FLOOR_MS: u128 = 20;
    const SLACK_MS: u128 = 150;
    let small_size = 256 * 1024;
    let large_size = 1 << 20;
    for rule in ["json_scalar_spaces", "key_value_quotes", "hostname_labels"] {
        let small_text = worst_case(rule, small_size);
        let large_text = worst_case(rule, large_size);
        let allowed = |small: u128| SCALE_FACTOR * small.max(FLOOR_MS) + SLACK_MS;
        let mut small = measure(&small_text);
        let mut large = measure(&large_text);
        assert!(
            large <= BUDGET_MS,
            "{rule}: 1 MiB took {large} ms, budget {BUDGET_MS} ms"
        );
        let mut trail = format!("256 KiB {small} ms -> 1 MiB {large} ms");
        let mut attempt = 1;
        while large > allowed(small) && attempt < 3 {
            small = measure(&small_text);
            large = measure(&large_text);
            trail.push_str(&format!("; retry {large} ms"));
            attempt += 1;
        }
        assert!(
            large <= allowed(small),
            "{rule}: not linear ({trail}, allowed {} ms)",
            allowed(small)
        );
    }
}

fn measure(text: &str) -> u128 {
    let start = Instant::now();
    let output = redact(text);
    let elapsed = start.elapsed().as_millis();
    assert!(!output.is_empty() || text.is_empty());
    elapsed
}
