//! Client input wire (`MSG_INPUT` JSON): the bounded shape check every host
//! applies first, and the strict `lumina_core::input_wire` schema.
#![no_main]

use libfuzzer_sys::fuzz_target;
use lumina_core::control::{ControlMessage, MSG_INPUT};
use lumina_core::input_wire::ClientInputEvent;

fuzz_target!(|data: &[u8]| {
    let message = ControlMessage {
        kind: MSG_INPUT,
        payload: data.to_vec(),
    };
    let shaped = message.parse_input_json();
    let Ok(event) = serde_json::from_slice::<ClientInputEvent>(data) else {
        return;
    };
    // A schema-valid event is never rejected by the host's shape check.
    assert!(shaped.is_ok(), "valid input rejected: {shaped:?}");

    // Serialization is a fixed point after one normalization: the wire the
    // Rust side would emit parses back to the same event and spelling.
    let wire = serde_json::to_string(&event).expect("event serializes");
    let again: ClientInputEvent = serde_json::from_str(&wire).expect("emitted wire parses");
    assert_eq!(
        serde_json::to_string(&again).expect("event serializes"),
        wire
    );
    if !has_float(&event) {
        assert_eq!(again, event);
    }
    let emitted = ControlMessage::input(&wire);
    assert_eq!(
        emitted.parse_input_json().expect("emitted wire is shaped"),
        wire
    );
});

/// f32 fields go through f64 parsing; compare those by spelling only.
fn has_float(event: &ClientInputEvent) -> bool {
    matches!(
        event,
        ClientInputEvent::Touch { .. } | ClientInputEvent::Stylus { .. }
    )
}
