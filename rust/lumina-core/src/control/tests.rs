use super::*;

#[test]
fn round_trips_control_messages() {
    let original = ControlMessage::clipboard("hello lumina");
    let encoded = original.encode();
    let decoded = ControlMessage::decode(&encoded).expect("decode");
    assert_eq!(decoded.kind, MSG_CLIPBOARD);
    assert_eq!(decoded.clipboard_text().expect("text"), "hello lumina");
}

#[test]
fn round_trips_desktop_idle_production_statement() {
    let encoded = ControlMessage::desktop_idle_healthy().encode();
    let decoded = ControlMessage::decode(&encoded).expect("decode");
    assert_eq!(decoded.kind, MSG_DESKTOP_IDLE);
    assert!(
        decoded.payload.is_empty(),
        "the idle statement carries no payload by design"
    );
}

#[test]
fn session_intent_preserves_legacy_wire_shape() {
    let payload = SessionOpenPayload::legacy(true);
    assert_eq!(serde_json::to_vec(&payload).unwrap(), br#"{"video":true}"#);

    let ack = SessionOpenAckPayload::accepted_for(&payload, true);
    assert_eq!(serde_json::to_vec(&ack).unwrap(), br#"{"video":true}"#);

    let decoded: SessionOpenPayload = serde_json::from_slice(br#"{"video":false}"#).unwrap();
    assert_eq!(decoded, SessionOpenPayload::legacy(false));
}

#[test]
fn session_intent_versioned_shape_round_trips() {
    let payload = SessionOpenPayload::versioned(true);
    let encoded = serde_json::to_vec(&payload).unwrap();
    assert_eq!(
        encoded,
        br#"{"protocol_version":1,"features":["video"],"video":true}"#
    );
    assert_eq!(
        serde_json::from_slice::<SessionOpenPayload>(&encoded).unwrap(),
        payload
    );
}

#[test]
fn unsupported_session_version_ack_is_stable_and_bounded() {
    let ack = SessionOpenAckPayload::unsupported_version(99);
    let encoded = serde_json::to_vec(&ack).unwrap();
    assert!(encoded.len() <= SESSION_INTENT_MAX_BYTES);
    assert_eq!(
        encoded,
        br#"{"error":{"code":"unsupported_version","message":"Update the host and viewer to a compatible protocol version.","supported_versions":[1],"received_version":99}}"#
    );
    assert_eq!(
        ack.error.as_ref().unwrap().code,
        SESSION_UNSUPPORTED_VERSION_CODE
    );
}

#[test]
fn round_trips_clipboard_image_payload() {
    let payload = ClipboardPayload::image("image/png", b"\x89PNG\r\n\x1a\n").expect("image");
    let original = ControlMessage::clipboard_payload(&payload);
    let decoded = ControlMessage::decode(&original.encode()).expect("decode");
    let parsed = decoded.parse_clipboard().expect("clipboard");
    assert_eq!(parsed.mime_type.as_deref(), Some("image/png"));
    assert_eq!(parsed.image_bytes().expect("bytes"), b"\x89PNG\r\n\x1a\n");
}

#[test]
fn clipboard_image_decode_rejects_payloads_over_the_raw_image_limit() {
    let oversized = vec![0u8; ClipboardPayload::MAX_IMAGE_BYTES + 1];
    let encoded = base64::Engine::encode(&base64::engine::general_purpose::STANDARD, oversized);
    let payload = ClipboardPayload {
        text: String::new(),
        mime_type: Some("image/png".into()),
        image_base64: Some(encoded),
    };
    assert!(payload.image_bytes().is_none());
}

#[test]
fn round_trips_display_list() {
    let displays = vec![
        DisplayInfo {
            index: 0,
            width: 1920,
            height: 1080,
            name: "Built-in".into(),
            primary: true,
        },
        DisplayInfo {
            index: 1,
            width: 2560,
            height: 1440,
            name: "External".into(),
            primary: false,
        },
    ];
    let original = ControlMessage::display_list(&displays);
    let decoded = ControlMessage::decode(&original.encode()).expect("decode");
    assert_eq!(decoded.parse_display_list().expect("list"), displays);
}

#[test]
fn round_trips_file_chunk() {
    let original = ControlMessage::file_chunk("xfer_42", 128, b"chunk-bytes", false);
    let decoded = ControlMessage::decode(&original.encode()).expect("decode");
    let (id, offset, eof, data) = decoded.parse_file_chunk().expect("chunk");
    assert_eq!(id, "xfer_42");
    assert_eq!(offset, 128);
    assert!(!eof);
    assert_eq!(data, b"chunk-bytes");
}

#[test]
fn rejects_oversized_or_trailing_control_frames() {
    let mut oversized = Vec::from(CONTROL_MAGIC);
    oversized.push(MSG_CHAT);
    oversized.extend_from_slice(
        &u32::try_from(MAX_CONTROL_PAYLOAD_BYTES + 1)
            .expect("test limit fits")
            .to_le_bytes(),
    );
    assert!(ControlMessage::decode(&oversized).is_err());

    let mut trailing = ControlMessage::chat("bounded", false).encode();
    trailing.push(0xff);
    assert!(ControlMessage::decode(&trailing).is_err());
}

#[test]
fn rejects_oversized_file_chunk_id_and_data() {
    let oversized_id = "x".repeat(MAX_TRANSFER_ID_BYTES + 1);
    let id_message = ControlMessage::file_chunk(&oversized_id, 0, b"x", false);
    assert!(id_message.parse_file_chunk().is_err());

    let oversized_data = vec![0u8; FILE_CHUNK_SIZE + 1];
    let data_message = ControlMessage::file_chunk("xfer_42", 0, &oversized_data, false);
    assert!(data_message.parse_file_chunk().is_err());
}

#[test]
fn rejects_non_boolean_file_chunk_flags_and_control_ids() {
    let message = ControlMessage::file_chunk("xfer_42", 0, b"chunk", false);
    let flag_offset = 4 + "xfer_42".len() + 8;
    for flag in 0u8..=u8::MAX {
        let mut malformed = message.clone();
        malformed.payload[flag_offset] = flag;
        let parsed = malformed.parse_file_chunk();
        assert_eq!(parsed.is_ok(), flag <= 1, "unexpected EOF flag {flag}");
    }

    for control in [b'\0', b'\n', b'\r', 0x7f] {
        let mut payload = ControlMessage::file_chunk("xfer_42", 0, b"x", false);
        payload.payload[4] = control;
        assert!(payload.parse_file_chunk().is_err());
    }
}

#[test]
fn rejects_json_shapes_that_exceed_the_collection_budget() {
    let mut payload = Vec::with_capacity(MAX_JSON_COLLECTION_ITEMS * 2 + 2);
    payload.push(b'[');
    for index in 0..=MAX_JSON_COLLECTION_ITEMS {
        if index != 0 {
            payload.push(b',');
        }
        payload.extend_from_slice(b"null");
    }
    payload.push(b']');
    let message = ControlMessage {
        kind: MSG_WHITEBOARD,
        payload,
    };
    assert!(message.parse_whiteboard().is_err());
}

#[test]
fn input_parser_requires_one_bounded_json_value() {
    let valid = ControlMessage::input(r#"{"kind":"key"}"#);
    assert_eq!(valid.parse_input_json().unwrap(), r#"{"kind":"key"}"#);
    assert!(
        ControlMessage::input("not-json")
            .parse_input_json()
            .is_err()
    );
}

#[test]
fn round_trips_chat() {
    let original = ControlMessage::chat("hello from viewer", false);
    let encoded = original.encode();
    let decoded = ControlMessage::decode(&encoded).expect("decode");
    assert_eq!(decoded.kind, MSG_CHAT);
    let parsed = decoded.parse_chat().expect("chat");
    assert_eq!(parsed.text, "hello from viewer");
    assert!(!parsed.from_host);
    assert!(parsed.timestamp_us > 0);
}
#[test]
fn round_trips_whiteboard() {
    let paths = vec![WhiteboardPath {
        points: vec![(0.1, 0.2), (0.3, 0.4)],
        color: 0xFFFF0000,
        width: 3.0,
        clear: false,
    }];
    let original = ControlMessage::whiteboard(&paths);
    let encoded = original.encode();
    let decoded = ControlMessage::decode(&encoded).expect("decode");
    assert_eq!(decoded.kind, MSG_WHITEBOARD);
    let parsed = decoded.parse_whiteboard().expect("whiteboard");
    assert_eq!(parsed.len(), 1);
    assert!((parsed[0].points[0].0 - 0.1).abs() < 1e-6);
    assert!((parsed[0].points[0].1 - 0.2).abs() < 1e-6);
    assert_eq!(parsed[0].color, 0xFFFF0000);
    assert!((parsed[0].width - 3.0).abs() < 1e-6);
    assert!(!parsed[0].clear);
}

#[test]
fn round_trips_switch_sides() {
    let original = ControlMessage::switch_sides();
    assert_eq!(original.kind, MSG_SWITCH_SIDES);
    assert!(original.payload.is_empty());
    let decoded = ControlMessage::decode(&original.encode()).expect("decode");
    assert_eq!(decoded.kind, MSG_SWITCH_SIDES);
    assert!(decoded.payload.is_empty());
}

#[test]
fn round_trips_scroll_dir() {
    for reversed in [false, true] {
        let original = ControlMessage::set_scroll_dir(reversed);
        assert_eq!(original.kind, MSG_SET_SCROLL_DIR);
        let decoded = ControlMessage::decode(&original.encode()).expect("decode");
        assert_eq!(decoded.kind, MSG_SET_SCROLL_DIR);
        assert_eq!(decoded.parse_scroll_dir().expect("scroll dir"), reversed);
    }
}
#[test]
fn round_trips_permission_request_and_response() {
    let request = ControlMessage::permission_request(&PermissionRequestPayload {
        action: "file_transfer".into(),
        reason: "I need to upload a file".into(),
    });
    let decoded = ControlMessage::decode(&request.encode()).expect("decode");
    assert_eq!(decoded.kind, MSG_PERMISSION_REQUEST);
    let parsed = decoded.parse_permission_request().expect("request");
    assert_eq!(parsed.action, "file_transfer");
    assert_eq!(parsed.reason, "I need to upload a file");

    let response = ControlMessage::permission_response(&PermissionResponsePayload {
        action: "file_transfer".into(),
        granted: true,
        scope: PermissionScope::Once,
    });
    let decoded = ControlMessage::decode(&response.encode()).expect("decode");
    assert_eq!(decoded.kind, MSG_PERMISSION_RESPONSE);
    let parsed = decoded.parse_permission_response().expect("response");
    assert!(parsed.granted);
    assert_eq!(parsed.scope, PermissionScope::Once);
    // serde renders the scope via the renamed variants.
    let raw = serde_json::to_string(&PermissionScope::Always).unwrap();
    assert_eq!(raw, "\"always\"");
}

#[test]
fn round_trips_viewer_waiting() {
    let original = ControlMessage::viewer_waiting(&ViewerWaitingPayload {
        device_id: "dev-1".into(),
        position: 3,
        estimated_wait_seconds: 180,
    });
    let decoded = ControlMessage::decode(&original.encode()).expect("decode");
    assert_eq!(decoded.kind, MSG_VIEWER_WAITING);
    let parsed = decoded.parse_viewer_waiting().expect("waiting");
    assert_eq!(parsed.device_id, "dev-1");
    assert_eq!(parsed.position, 3);
    assert_eq!(parsed.estimated_wait_seconds, 180);
}

#[test]
fn round_trips_session_transfer() {
    let payload = SessionTransferPayload {
        transfer_id: "xfer_99".into(),
        from_device: "viewer-a".into(),
        to_device: "viewer-b".into(),
        message: Some("Escalating to senior support".into()),
    };
    for original in [
        ControlMessage::session_transfer(&payload),
        ControlMessage::transfer_accept(&payload),
        ControlMessage::transfer_decline(&payload),
    ] {
        let decoded = ControlMessage::decode(&original.encode()).expect("decode");
        let parsed = decoded.parse_session_transfer().expect("transfer");
        assert_eq!(parsed, payload);
    }
    assert_eq!(
        ControlMessage::session_transfer(&payload).kind,
        MSG_SESSION_TRANSFER
    );
    assert_eq!(
        ControlMessage::transfer_accept(&payload).kind,
        MSG_TRANSFER_ACCEPT
    );
    assert_eq!(
        ControlMessage::transfer_decline(&payload).kind,
        MSG_TRANSFER_DECLINE
    );

    // An omitted message round-trips as None.
    let no_msg = SessionTransferPayload {
        transfer_id: "xfer_1".into(),
        from_device: "a".into(),
        to_device: "b".into(),
        message: None,
    };
    let decoded = ControlMessage::decode(&ControlMessage::session_transfer(&no_msg).encode())
        .expect("decode");
    assert_eq!(
        decoded.parse_session_transfer().expect("transfer").message,
        None
    );
}

#[test]
fn round_trips_vpn_config() {
    let config = VpnConfig {
        tunnel_name: "luminavpn0".into(),
        mtu: 1400,
        subnet: "10.8.0.0/24".into(),
    };
    let start = ControlMessage::vpn_start(&config);
    assert_eq!(start.kind, MSG_VPN_START);
    let decoded = ControlMessage::decode(&start.encode()).expect("decode");
    assert_eq!(decoded.parse_vpn_config().expect("config"), config);

    let stop = ControlMessage::vpn_stop();
    assert_eq!(stop.kind, MSG_VPN_STOP);
    assert!(stop.payload.is_empty());
}

#[test]
fn session_transfers_written_to_the_audit_log_are_bounded_and_printable() {
    let transfer = |transfer_id: &str, from: &str, to: &str, note: Option<String>| {
        ControlMessage {
            kind: MSG_SESSION_TRANSFER,
            payload: serde_json::to_vec(&SessionTransferPayload {
                transfer_id: transfer_id.into(),
                from_device: from.into(),
                to_device: to.into(),
                message: note,
            })
            .unwrap(),
        }
        .parse_session_transfer()
    };
    assert!(transfer("t-1.a_b", "Laptop", "Phone", Some("Escalating".into())).is_ok());
    for (id, from, to) in [
        ("", "Laptop", "Phone"),
        ("has space", "Laptop", "Phone"),
        (&"x".repeat(MAX_TRANSFER_ID_BYTES + 1), "Laptop", "Phone"),
        ("t", "Lap\ntop", "Phone"),
        ("t", "Laptop", "Ph\u{202E}enohp"),
        ("t", "Laptop", "zero\u{200B}width"),
        (
            "t",
            &"n".repeat(SESSION_TRANSFER_MAX_NAME_CHARS + 1),
            "Phone",
        ),
    ] {
        assert!(
            transfer(id, from, to, None).is_err(),
            "{id:?} {from:?} {to:?}"
        );
    }
    assert!(
        transfer(
            "t",
            "Laptop",
            "Phone",
            Some("n".repeat(SESSION_TRANSFER_MAX_NOTE_CHARS + 1))
        )
        .is_err()
    );
    let oversized = ControlMessage {
        kind: MSG_SESSION_TRANSFER,
        payload: vec![b' '; SESSION_TRANSFER_MAX_BYTES + 1],
    };
    assert!(oversized.parse_session_transfer().is_err());
}

#[test]
fn pre_authentication_phase_admits_only_handshake_and_ask_to_connect_kinds() {
    let phase = ControlPhase::PreAuthentication;
    for kind in [
        MSG_HANDSHAKE,
        MSG_ACCESS_REQUEST,
        MSG_ACCESS_DECISION,
        MSG_ACCESS_ASK,
        MSG_ACCESS_HOST_NONCE,
        MSG_ACCESS_REVEAL,
    ] {
        assert!(
            phase.permits(kind),
            "kind {kind} belongs before authentication"
        );
    }
    for kind in (0..=u8::MAX).filter(|kind| !(56..=60).contains(kind) && *kind != MSG_HANDSHAKE) {
        assert!(
            !phase.permits(kind),
            "kind {kind} must wait for authentication"
        );
        let frame = ControlMessage {
            kind,
            payload: Vec::new(),
        }
        .encode();
        assert!(ControlMessage::decode_in(&frame, phase).is_err());
    }
}

#[test]
fn authenticated_phase_refuses_handshake_and_ask_to_connect_only_kinds() {
    let phase = ControlPhase::Authenticated;
    for kind in [MSG_HANDSHAKE, MSG_ACCESS_HOST_NONCE, MSG_ACCESS_REVEAL] {
        let frame = ControlMessage {
            kind,
            payload: b"{}".to_vec(),
        }
        .encode();
        assert!(
            ControlMessage::decode_in(&frame, phase).is_err(),
            "kind {kind} must never be read after authentication"
        );
    }
    // 56, 57 and 58 carry their authenticated meaning (file cancel, folder
    // request and response) after the handshake.
    for kind in [MSG_FILE_CANCEL, 57, 58, MSG_INPUT, MSG_AUDIO_FRAME] {
        let frame = ControlMessage {
            kind,
            payload: Vec::new(),
        }
        .encode();
        assert_eq!(ControlMessage::decode_in(&frame, phase).unwrap().kind, kind);
    }
}

#[test]
fn pre_authentication_frames_are_size_capped_from_the_declared_length() {
    let mut frame = ControlMessage {
        kind: MSG_HANDSHAKE,
        payload: Vec::new(),
    }
    .encode();
    // A header declaring more than the cap is refused before any payload.
    frame[5..9].copy_from_slice(&((MAX_PRE_AUTH_PAYLOAD_BYTES as u32) + 1).to_le_bytes());
    let error = ControlMessage::decode_in(&frame, ControlPhase::PreAuthentication).unwrap_err();
    assert!(error.to_string().contains("pre-authentication"));

    let fits = ControlMessage {
        kind: MSG_HANDSHAKE,
        payload: vec![b' '; MAX_PRE_AUTH_PAYLOAD_BYTES],
    }
    .encode();
    assert!(ControlMessage::decode_in(&fits, ControlPhase::PreAuthentication).is_ok());
    let over = ControlMessage {
        kind: MSG_HANDSHAKE,
        payload: vec![b' '; MAX_PRE_AUTH_PAYLOAD_BYTES + 1],
    }
    .encode();
    assert!(ControlMessage::decode_in(&over, ControlPhase::PreAuthentication).is_err());
}
