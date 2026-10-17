//! Typed schema of the client input wire (`MSG_INPUT` JSON).
//!
//! Kotlin viewers build this JSON (`RustBridgeSerializer.input`), the desktop
//! host and the Android host parse it. This enum is the Rust source of truth
//! for that shape: the golden vectors in `shared/test-vectors/input-wire.json`
//! must parse here with unknown fields denied and serialize back unchanged,
//! and the Kotlin producer is tested against the same file. A field rename on
//! either side therefore fails a test instead of silently dropping input.

use serde::{Deserialize, Serialize};

/// Touch and stylus phase, spelled like the Kotlin `TouchAction` enum.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum TouchPhase {
    Down,
    Move,
    Up,
    Cancel,
}

/// One input event as sent by a native viewer.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
pub enum ClientInputEvent {
    /// Absolute pointer position. `ref_width`/`ref_height` name the frame the
    /// position is expressed in; legacy senders omit them.
    MouseMove {
        x: i32,
        y: i32,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        ref_width: Option<u32>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        ref_height: Option<u32>,
    },
    MouseButton {
        button: u32,
        pressed: bool,
    },
    MouseScroll {
        dx: i32,
        dy: i32,
    },
    Key {
        code: u32,
        pressed: bool,
        mods: u32,
    },
    Text {
        text: String,
    },
    PasteText {
        text: String,
    },
    /// Normalized (0..1) touch position.
    Touch {
        id: i32,
        x: f32,
        y: f32,
        action: TouchPhase,
    },
    /// Normalized (0..1) stylus position.
    Stylus {
        x: f32,
        y: f32,
        pressure: f32,
        action: TouchPhase,
    },
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    fn golden_cases() -> Vec<Value> {
        let file: Value =
            serde_json::from_str(include_str!("../../../shared/test-vectors/input-wire.json"))
                .unwrap();
        file["cases"].as_array().unwrap().clone()
    }

    #[test]
    fn golden_wire_parses_strictly_and_round_trips_unchanged() {
        let cases = golden_cases();
        let mut kinds = std::collections::BTreeSet::new();
        for case in &cases {
            let wire = &case["wire"];
            let event: ClientInputEvent = serde_json::from_value(wire.clone())
                .unwrap_or_else(|error| panic!("{}: {error}", case["name"]));
            assert_eq!(
                &serde_json::to_value(&event).unwrap(),
                wire,
                "{}",
                case["name"]
            );
            kinds.insert(wire["type"].as_str().unwrap().to_owned());
        }
        let expected: std::collections::BTreeSet<_> = [
            "mouse_move",
            "mouse_button",
            "mouse_scroll",
            "key",
            "text",
            "paste_text",
            "touch",
            "stylus",
        ]
        .into_iter()
        .map(str::to_owned)
        .collect();
        assert_eq!(
            kinds, expected,
            "every client input kind needs a golden case"
        );
    }

    #[test]
    fn renamed_or_extra_fields_are_rejected() {
        for case in golden_cases() {
            let wire = case["wire"].as_object().unwrap();
            let mut extra = wire.clone();
            extra.insert("unexpected".into(), Value::Bool(true));
            assert!(
                serde_json::from_value::<ClientInputEvent>(Value::Object(extra)).is_err(),
                "{} accepted an unknown field",
                case["name"]
            );
            for key in wire.keys().filter(|key| *key != "type") {
                if key.starts_with("ref_") {
                    continue; // optional reference frame
                }
                let mut renamed = wire.clone();
                let value = renamed.remove(key).unwrap();
                renamed.insert(format!("{key}_renamed"), value);
                assert!(
                    serde_json::from_value::<ClientInputEvent>(Value::Object(renamed)).is_err(),
                    "{}: renaming {key} went unnoticed",
                    case["name"]
                );
            }
        }
    }

    #[test]
    fn host_injector_fixtures_stay_within_the_client_schema() {
        // docs/protocol/fixtures/input-events.json drives the desktop host
        // injector test; it must describe the same wire as the golden schema.
        let fixtures: Vec<Value> = serde_json::from_str(include_str!(
            "../../../docs/protocol/fixtures/input-events.json"
        ))
        .unwrap();
        for fixture in fixtures {
            let wire = &fixture["wire"];
            let event: ClientInputEvent = serde_json::from_value(wire.clone())
                .unwrap_or_else(|error| panic!("{}: {error}", fixture["name"]));
            assert_eq!(&serde_json::to_value(&event).unwrap(), wire);
        }
    }
}
