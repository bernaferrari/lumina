//! The capabilities JSON Kotlin hands to `initialize()` must be understood in
//! full: `parse_capabilities` silently falls back to defaults on a mismatch.

use super::*;

#[test]
fn kotlin_golden_capabilities_reach_the_session_without_defaults() {
    let file: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../shared/test-vectors/capabilities.json"
    ))
    .unwrap();
    for case in file["cases"].as_array().unwrap() {
        let wire = &case["wire"];
        let name = &case["name"];
        // Strict parse: a failure here is exactly what would silently become
        // `CapabilitySet::default()` at runtime.
        let strict: CapabilitySet =
            serde_json::from_value(wire.clone()).unwrap_or_else(|error| panic!("{name}: {error}"));
        let (caps, extras) = parse_capabilities(&wire.to_string());
        assert_eq!(
            serde_json::to_value(&caps).unwrap(),
            serde_json::to_value(&strict).unwrap(),
            "{name}"
        );
        assert_eq!(
            extras.host_addr.as_deref(),
            wire["host_addr"].as_str(),
            "{name}"
        );
        assert_eq!(
            extras.cert_path.as_deref(),
            wire["cert_path"].as_str(),
            "{name}"
        );
    }
}
