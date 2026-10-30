//! Ask to connect: the commit-then-reveal exchange (kinds 58-60) and the
//! decision (57) that precede pairing. An unpaired device controls every byte.
//!
//! Input: up to three `u16`-length-prefixed encoded control frames, read as
//! the host would (ask, then reveal) and as the viewer would (host nonce or
//! decision), followed by bytes for an honest-viewer round trip.
#![no_main]

use libfuzzer_sys::fuzz_target;
use lumina_core::control::{
    ACCESS_EXCHANGE_MAX_BYTES, AccessAskPayload, AccessDecisionPayload, AccessNoncePayload,
    AccessRevealPayload, ControlMessage, MSG_ACCESS_ASK, MSG_ACCESS_DECISION,
    MSG_ACCESS_HOST_NONCE, MSG_ACCESS_REVEAL,
};
use lumina_crypto::access_sas::{
    ACCESS_SAS_VERSION, HostSas, SECURITY_CODE_DIGITS, SasError, SasTranscript, ViewerSas,
    commitment, format_security_code, from_hex32, to_hex,
};
use lumina_transport::access::{MAX_DEVICE_NAME_CHARS, parse_ask};

const HOST_NONCE: [u8; 32] = [0x5c; 32];
const BINDING: [u8; 32] = [0x11; 32];
const CERTIFICATE: &[u8] = b"fuzz host certificate";

fuzz_target!(|data: &[u8]| {
    let mut rest = data;
    let mut frames = Vec::new();
    for _ in 0..3 {
        let Some((len, tail)) = rest.split_first_chunk::<2>() else {
            break;
        };
        let len = usize::from(u16::from_le_bytes(*len)).min(tail.len());
        frames.push(&tail[..len]);
        rest = &tail[len..];
    }
    let message = |index: usize| {
        frames
            .get(index)
            .and_then(|f| ControlMessage::decode(f).ok())
    };

    if let Some(ask) = message(0) {
        host_side(&ask, message(1).as_ref());
    }
    if let Some(reply) = message(2) {
        viewer_side(&reply);
    }
    for frame in &frames {
        hex_is_canonical(&String::from_utf8_lossy(frame));
    }
    honest_round_trip(rest);
});

/// What the host accepts as an ask, and how it treats the reveal that follows.
fn host_side(ask: &ControlMessage, reveal: Option<&ControlMessage>) {
    if let Ok(payload) = serde_json::from_slice::<AccessAskPayload>(&ask.payload) {
        hex_is_canonical(&payload.commitment);
    }
    if let Some(Ok(payload)) =
        reveal.map(|reveal| serde_json::from_slice::<AccessRevealPayload>(&reveal.payload))
    {
        hex_is_canonical(&payload.nonce);
    }
    let Ok(parsed) = parse_ask(ask) else {
        return;
    };
    assert_eq!(ask.kind, MSG_ACCESS_ASK, "non-ask accepted as an ask");
    assert!(parsed.device_name.chars().count() <= MAX_DEVICE_NAME_CHARS);
    assert_ne!(parsed.commitment, [0u8; 32]);
    let host = HostSas::from_parts(parsed.commitment, HOST_NONCE).expect("non-zero parts");
    let Some(reveal) = reveal else {
        return;
    };
    // Mirrors ParsedAsk::verify after the nonce is sent.
    if reveal.kind != MSG_ACCESS_REVEAL || reveal.payload.len() > ACCESS_EXCHANGE_MAX_BYTES {
        return;
    }
    let Ok(payload) = serde_json::from_slice::<AccessRevealPayload>(&reveal.payload) else {
        return;
    };
    let Some(nonce) = from_hex32(&payload.nonce) else {
        return;
    };
    let transcript = SasTranscript {
        channel_binding: &BINDING,
        host_certificate: CERTIFICATE,
        device_name: &parsed.device_name,
    };
    match host.verify(&nonce, &transcript) {
        Ok(code) => {
            // Only the committed value opens the commitment.
            assert_eq!(commitment(&nonce), parsed.commitment);
            assert_ne!(nonce, HOST_NONCE);
            assert_code(&code);
        }
        Err(SasError::CommitmentMismatch | SasError::Reflected) => {}
        Err(other) => panic!("unexpected verify failure {other:?}"),
    }
}

/// What the viewer does with the host's first reply.
fn viewer_side(reply: &ControlMessage) {
    match reply.kind {
        MSG_ACCESS_DECISION => {
            let _ = serde_json::from_slice::<AccessDecisionPayload>(&reply.payload);
        }
        MSG_ACCESS_HOST_NONCE if reply.payload.len() <= ACCESS_EXCHANGE_MAX_BYTES => {
            let Ok(payload) = serde_json::from_slice::<AccessNoncePayload>(&reply.payload) else {
                return;
            };
            let Some(host_nonce) = from_hex32(&payload.nonce) else {
                return;
            };
            let viewer = ViewerSas::from_nonce([0x3a; 32]).expect("non-zero nonce");
            let transcript = SasTranscript {
                channel_binding: &BINDING,
                host_certificate: CERTIFICATE,
                device_name: "Phone",
            };
            match viewer.reveal(&host_nonce, &transcript) {
                Ok((_, code)) => assert_code(&code),
                Err(SasError::Empty | SasError::Reflected) => {}
                Err(other) => panic!("unexpected reveal failure {other:?}"),
            }
        }
        _ => {}
    }
}

/// Nonces and commitments have exactly one wire spelling (lowercase or
/// uppercase hex digits); anything `from_hex32` accepts re-encodes to it.
fn hex_is_canonical(text: &str) {
    for candidate in [text, text.trim()] {
        if let Some(bytes) = from_hex32(candidate) {
            assert_eq!(
                to_hex(&bytes),
                candidate.to_ascii_lowercase(),
                "{candidate:?}"
            );
        }
    }
}

/// An honest viewer and host, whatever the device name and nonces, agree on
/// the code and the host accepts the ask the viewer builds.
fn honest_round_trip(data: &[u8]) {
    let Some((viewer_nonce, rest)) = data.split_first_chunk::<32>() else {
        return;
    };
    let Some((host_nonce, name)) = rest.split_first_chunk::<32>() else {
        return;
    };
    let device_name = String::from_utf8_lossy(name);
    let Ok(viewer) = ViewerSas::from_nonce(*viewer_nonce) else {
        assert_eq!(viewer_nonce, &[0u8; 32]);
        return;
    };
    let ask = ControlMessage {
        kind: MSG_ACCESS_ASK,
        payload: serde_json::to_vec(&AccessAskPayload {
            version: ACCESS_SAS_VERSION,
            device_name: device_name.clone().into_owned(),
            commitment: to_hex(&viewer.commitment()),
        })
        .expect("ask serializes"),
    };
    let parsed = match parse_ask(&ask) {
        Ok(parsed) => parsed,
        Err(_) => {
            assert!(
                device_name.chars().count() > MAX_DEVICE_NAME_CHARS
                    || ask.payload.len() > ACCESS_EXCHANGE_MAX_BYTES,
                "honest ask refused"
            );
            return;
        }
    };
    assert_eq!(parsed.device_name, device_name);
    let Ok(host) = HostSas::from_parts(parsed.commitment, *host_nonce) else {
        return;
    };
    let transcript = SasTranscript {
        channel_binding: &BINDING,
        host_certificate: CERTIFICATE,
        device_name: &parsed.device_name,
    };
    let Ok((revealed, viewer_code)) = viewer.reveal(&host.nonce(), &transcript) else {
        assert_eq!(viewer_nonce, host_nonce, "honest reveal refused");
        return;
    };
    let host_code = host
        .verify(&revealed, &transcript)
        .expect("honest reveal verifies");
    assert_eq!(viewer_code, host_code);
    assert_code(&host_code);
}

fn assert_code(code: &str) {
    assert_eq!(code.len(), SECURITY_CODE_DIGITS);
    assert!(code.bytes().all(|byte| byte.is_ascii_digit()));
    assert_eq!(format_security_code(code).len(), SECURITY_CODE_DIGITS + 1);
}
