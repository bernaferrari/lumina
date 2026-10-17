//! Companion requests (viewer to host) and responses (host to viewer):
//! JSON decode, wire validation, the control-lease sub-payload, icon content
//! addresses, and response validation.
#![no_main]

use libfuzzer_sys::fuzz_target;
use lumina_core::companion::assets::parse_hashes;
use lumina_core::companion::{
    CompanionLeaseCommand, CompanionRequest, CompanionResponse, COMPANION_MAX_REQUEST_BYTES,
};
use lumina_core::control::{ControlMessage, MSG_COMPANION_RESPONSE};

fuzz_target!(|data: &[u8]| {
    // Host side: the same bound and decode the session dispatcher applies.
    if data.len() <= COMPANION_MAX_REQUEST_BYTES {
        if let Ok(request) = serde_json::from_slice::<CompanionRequest>(data) {
            exercise_request(&request);
        }
    }
    // Viewer side: responses go through the typed control parser.
    let message = ControlMessage {
        kind: MSG_COMPANION_RESPONSE,
        payload: data.to_vec(),
    };
    if let Ok(response) = message.parse_companion_response() {
        let _ = response.correlation_id();
        let encoded = serde_json::to_vec(&response).expect("validated response serializes");
        let again: CompanionResponse =
            serde_json::from_slice(&encoded).expect("serialized response parses");
        assert!(
            again.validate().is_ok(),
            "valid response stopped validating"
        );
    }
});

fn exercise_request(request: &CompanionRequest) {
    let valid = request.validate().is_ok();
    let action = &request.action;
    let _ = action.kind();
    let _ = action.policy();
    let _ = action.fingerprint();
    let _ = action.subscribes_to_notification_content();
    if let Ok(Some(command)) = request.control_lease_command() {
        if let Some(ttl) = command.ttl_millis() {
            assert!(
                CompanionLeaseCommand::validate_ttl(ttl).is_ok(),
                "lease command escaped its TTL bounds"
            );
        }
    }
    let _ = parse_hashes(action.target.as_deref());
    if valid {
        // Validation is a property of the value, not of its JSON spelling.
        let encoded = serde_json::to_vec(request).expect("request serializes");
        let again: CompanionRequest = serde_json::from_slice(&encoded).expect("request parses");
        assert_eq!(&again, request);
        assert!(again.validate().is_ok());
    }
}
