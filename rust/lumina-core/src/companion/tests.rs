use super::*;

#[test]
fn asynchronous_operation_action_id_round_trips_and_legacy_hosts_remain_readable() {
    let legacy: CompanionOperation = serde_json::from_value(serde_json::json!({
        "label": "Theme", "status": "running"
    }))
    .unwrap();
    assert_eq!(legacy.action_id, None);
    let operation: CompanionOperation = serde_json::from_value(serde_json::json!({
        "label": "Launch app", "status": "failed", "action_id": "ui-1",
        "message": "operation exited with status 7"
    }))
    .unwrap();
    assert_eq!(operation.action_id.as_deref(), Some("ui-1"));
    assert_eq!(
        serde_json::to_value(operation).unwrap()["action_id"],
        "ui-1"
    );
}

#[test]
fn menu_icons_survive_the_native_response_round_trip() {
    let wire = serde_json::json!({
        "request_id": "menu-icons",
        "snapshot": {
            "schema": 1, "supported": true, "workspaces": [], "windows": [],
            "shortcuts": [], "video_enabled": false,
            "menu": [{"id": "apps.test", "label": "Test app", "icon": {
                "kind": "app_icon", "mime_type": "image/png", "data_base64": "AQID",
                "width": 16, "height": 16
            }}]
        }
    });
    let response: CompanionResponse = serde_json::from_value(wire.clone()).unwrap();
    let encoded = serde_json::to_value(response).unwrap();
    assert_eq!(
        encoded["snapshot"]["menu"][0]["icon"],
        wire["snapshot"]["menu"][0]["icon"]
    );
}

#[test]
fn asset_hash_and_revision_are_optional_wire_metadata() {
    let legacy: CompanionAsset = serde_json::from_value(serde_json::json!({
        "kind": "app_icon",
        "mime_type": "image/png",
        "data_base64": "AQID",
        "width": 1,
        "height": 1
    }))
    .unwrap();
    assert_eq!(legacy.hash, None);
    assert_eq!(legacy.revision, None);

    let response = CompanionResponse {
        request_id: "asset-metadata".into(),
        snapshot: Some(DesktopCompanionSnapshot {
            catalog_revision: None,
            catalog_unchanged: false,
            menu_loading: false,
            stream_performance: None,
            schema: 1,
            supported: true,
            message: None,
            theme: None,
            workspaces: vec![],
            windows: vec![],
            shortcuts: vec![],
            keybinds: Vec::new(),
            virtual_display: None,
            locked: false,
            notifications: Vec::new(),
            notifications_available: true,
            menu: vec![CompanionMenuItem {
                id: "app".into(),
                parent_id: None,
                label: "App".into(),
                description: None,
                icon: Some(CompanionAsset {
                    kind: "app_icon".into(),
                    mime_type: "image/png".into(),
                    data_base64: "AQID".into(),
                    width: 1,
                    height: 1,
                    hash: Some("0123456789abcdef".into()),
                    revision: Some("mtime:1".into()),
                }),
                action: None,
            }],
            operation: None,
            capabilities: vec![],
            video_enabled: false,
            cursor_presentation: None,
            focused_preview: None,
            workspace_viewport: None,
            generation: 0,
            revision: 0,
        }),
        error: None,
        outcome: None,
        operation_id: None,
        limit_error: None,
        stale_destination: None,
        asset_batch: None,
    };
    response.validate().unwrap();
    let encoded = serde_json::to_value(&response).unwrap();
    assert_eq!(
        encoded["snapshot"]["menu"][0]["icon"]["hash"],
        "0123456789abcdef"
    );
    assert_eq!(
        encoded["snapshot"]["menu"][0]["icon"]["revision"],
        "mtime:1"
    );
}

#[test]
fn old_snapshot_defaults_overview_fields_and_new_geometry_round_trips() {
    let old = serde_json::json!({
        "schema":1,"supported":true,"workspaces":[],"shortcuts":[],"video_enabled":false,
        "windows":[{"address":"0xabc","title":"Terminal","app":"terminal","workspace_id":1,"focused":true}]
    });
    let mut snapshot: DesktopCompanionSnapshot = serde_json::from_value(old).unwrap();
    assert!(snapshot.capabilities.is_empty());
    assert_eq!(snapshot.windows[0].x, None);
    assert!(!snapshot.windows[0].floating);
    assert!(snapshot.windows[0].icon.is_none());
    assert!(snapshot.workspace_viewport.is_none());
    snapshot
        .capabilities
        .push("move_window_to_workspace".into());
    let window = &mut snapshot.windows[0];
    window.x = Some(-1920);
    window.y = Some(24);
    window.width = Some(1000);
    window.height = Some(800);
    window.floating = true;
    let encoded = serde_json::to_value(&snapshot).unwrap();
    assert_eq!(encoded["windows"][0]["x"], -1920);
    let decoded: DesktopCompanionSnapshot = serde_json::from_value(encoded).unwrap();
    assert_eq!(decoded, snapshot);
}

#[test]
fn request_uses_wire_type_field() {
    let request = CompanionRequest {
        request_id: "r1".into(),
        action: CompanionAction {
            action_type: "snapshot".into(),
            action_id: None,
            target: None,
            generation: None,
            revision: None,
            notification_content: None,
            expected_target: None,
            expected_target_generation: None,
            known_catalog_revision: None,
        },
    };
    let value: serde_json::Value = serde_json::to_value(request).unwrap();
    assert_eq!(value["action"]["type"], "snapshot");
    assert!(value["action"].get("action_type").is_none());
    assert!(value["action"].get("generation").is_none());
    assert!(value["action"].get("revision").is_none());
}

#[test]
fn workspace_viewport_is_optional_and_round_trips_logical_pixels() {
    let mut snapshot: DesktopCompanionSnapshot = serde_json::from_value(serde_json::json!({
        "schema": 1, "supported": true, "workspaces": [], "windows": [],
        "shortcuts": [], "video_enabled": false
    }))
    .unwrap();
    snapshot.workspace_viewport = Some(DesktopCompanionViewport {
        x: -1920,
        y: 24,
        width: 2560,
        height: 1440,
    });
    let encoded = serde_json::to_value(&snapshot).unwrap();
    assert_eq!(encoded["workspace_viewport"]["width"], 2560);
    let decoded: DesktopCompanionSnapshot = serde_json::from_value(encoded).unwrap();
    assert_eq!(decoded.workspace_viewport, snapshot.workspace_viewport);
}

#[test]
fn response_round_trips_optional_snapshot() {
    let response = CompanionResponse {
        request_id: "r2".into(),
        snapshot: Some(DesktopCompanionSnapshot {
            catalog_revision: None,
            catalog_unchanged: false,
            menu_loading: false,
            stream_performance: None,
            schema: 1,
            supported: true,
            message: None,
            theme: None,
            workspaces: vec![],
            windows: vec![],
            shortcuts: vec![],
            keybinds: Vec::new(),
            virtual_display: None,
            locked: false,
            notifications: Vec::new(),
            notifications_available: true,
            menu: vec![],
            operation: None,
            capabilities: vec![],
            video_enabled: false,
            cursor_presentation: None,
            focused_preview: None,
            workspace_viewport: None,
            generation: 0,
            revision: 0,
        }),
        error: None,
        outcome: None,
        operation_id: None,
        limit_error: None,
        stale_destination: None,
        asset_batch: None,
    };
    let decoded: CompanionResponse =
        serde_json::from_slice(&serde_json::to_vec(&response).unwrap()).unwrap();
    assert_eq!(decoded, response);
    let encoded = serde_json::to_value(response).unwrap();
    assert!(encoded["snapshot"].get("generation").is_none());
    assert!(encoded["snapshot"].get("revision").is_none());
}

#[test]
fn companion_metadata_validation_rejects_unbounded_arrays_and_assets() {
    let too_many_windows = serde_json::json!({
        "request_id": "r3",
        "snapshot": {
            "schema": 1, "supported": true, "workspaces": [],
            "windows": (0..=MAX_COMPANION_ITEMS).map(|_| serde_json::json!({
                "address": "0x1", "title": "title", "app": "app",
                "workspace_id": 1, "focused": false
            })).collect::<Vec<_>>(),
            "shortcuts": [], "video_enabled": false
        }
    });
    let response: CompanionResponse = serde_json::from_value(too_many_windows).unwrap();
    assert!(response.validate().is_err());

    let oversized_asset = CompanionResponse {
        request_id: "r4".into(),
        snapshot: Some(DesktopCompanionSnapshot {
            catalog_revision: None,
            catalog_unchanged: false,
            menu_loading: false,
            stream_performance: None,
            schema: 1,
            supported: true,
            message: None,
            theme: None,
            workspaces: vec![],
            windows: vec![],
            shortcuts: vec![],
            keybinds: Vec::new(),
            virtual_display: None,
            locked: false,
            notifications: Vec::new(),
            notifications_available: true,
            menu: vec![],
            operation: None,
            capabilities: vec![],
            video_enabled: false,
            cursor_presentation: None,
            focused_preview: Some(CompanionPreview {
                status: "ready".into(),
                window_address: None,
                asset: Some(CompanionAsset {
                    kind: "preview".into(),
                    mime_type: "image/png".into(),
                    data_base64: "A".repeat(MAX_COMPANION_ASSET_BASE64_BYTES + 1),
                    width: 1,
                    height: 1,
                    hash: None,
                    revision: None,
                }),
            }),
            workspace_viewport: None,
            generation: 0,
            revision: 0,
        }),
        error: None,
        outcome: None,
        operation_id: None,
        limit_error: None,
        stale_destination: None,
        asset_batch: None,
    };
    assert!(oversized_asset.validate().is_err());
}

#[test]
fn action_outcome_is_optional_and_uses_stable_snake_case_values() {
    let legacy: CompanionResponse = serde_json::from_value(serde_json::json!({
        "request_id": "legacy",
        "snapshot": null,
        "error": "old response"
    }))
    .unwrap();
    assert_eq!(legacy.outcome, None);

    let response = CompanionResponse::with_snapshot(
        "accepted",
        serde_json::from_value(serde_json::json!({
            "schema": 1, "supported": true, "workspaces": [], "windows": [],
            "shortcuts": [], "video_enabled": false
        }))
        .unwrap(),
        Some(CompanionActionOutcome::Accepted),
    );
    let encoded = serde_json::to_value(response).unwrap();
    assert_eq!(encoded["outcome"], "accepted");
    assert!(
        serde_json::from_value::<CompanionResponse>(serde_json::json!({
            "request_id": "running",
            "outcome": "running"
        }))
        .unwrap()
        .outcome
            == Some(CompanionActionOutcome::Running)
    );
}

#[test]
fn old_action_wire_defaults_to_no_snapshot_precondition() {
    let action: CompanionAction = serde_json::from_value(serde_json::json!({
        "type": "workspace", "target": "2"
    }))
    .unwrap();
    assert_eq!(action.generation, None);
    assert_eq!(action.revision, None);
    assert_eq!(action.kind(), CompanionActionKind::Workspace);
    assert_eq!(action.policy().permission, CompanionPermission::Input);
}

#[test]
fn companion_actions_have_independent_permission_policies() {
    for wire in ["encoder_mode", "performance_activity"] {
        let policy = CompanionActionKind::from_wire(wire).policy();
        assert_eq!(policy.capability, CompanionCapability::StreamPerformance);
        assert_eq!(policy.permission, CompanionPermission::Input);
        assert!(policy.permission.requires_input_lease());
    }
    assert_eq!(
        CompanionActionKind::Snapshot.policy().permission,
        CompanionPermission::View
    );
    assert_eq!(
        CompanionActionKind::Video.policy().permission,
        CompanionPermission::View
    );
    assert_eq!(
        CompanionActionKind::Theme.policy().permission,
        CompanionPermission::Theme
    );
    assert_eq!(
        CompanionActionKind::ThemeMenu.policy().permission,
        CompanionPermission::Theme
    );
    assert_eq!(
        CompanionActionKind::SystemMenu.policy().permission,
        CompanionPermission::System
    );
    assert_eq!(
        CompanionActionKind::Scratchpad.policy().permission,
        CompanionPermission::Input
    );
    assert_eq!(
        CompanionActionKind::MenuAction.policy().permission,
        CompanionPermission::AppLaunch
    );
    assert_eq!(
        CompanionActionKind::ReorderWindow.policy().capability,
        CompanionCapability::WindowArrangement
    );
    assert_eq!(
        CompanionActionKind::ResizeWindow.policy().permission,
        CompanionPermission::Input
    );
    assert_eq!(
        CompanionActionKind::FullscreenWindow.policy().capability,
        CompanionCapability::WindowState
    );
    assert_eq!(
        CompanionActionKind::FloatingWindow.policy().permission,
        CompanionPermission::Input
    );
    assert!(!CompanionPermission::View.requires_input_lease());
    assert!(CompanionPermission::Input.requires_input_lease());
}

#[test]
fn correlation_id_is_validated_without_changing_wire_shape() {
    let request = CompanionRequest {
        request_id: "request-1".into(),
        action: CompanionAction {
            action_type: "snapshot".into(),
            action_id: None,
            target: None,
            generation: None,
            revision: None,
            notification_content: None,
            expected_target: None,
            expected_target_generation: None,
            known_catalog_revision: None,
        },
    };
    assert_eq!(request.correlation_id().unwrap().as_str(), "request-1");
    assert!(CompanionCorrelationId::parse("bad\nrequest").is_err());
}

#[test]
fn action_fingerprint_includes_payload_and_snapshot_tokens() {
    let action = CompanionAction {
        action_type: "move_window_to_workspace".into(),
        action_id: Some("action-7".into()),
        target: Some("0xabc@3".into()),
        generation: Some(7),
        revision: Some(11),
        notification_content: None,
        expected_target: Some("0xdef".into()),
        expected_target_generation: Some(9),
        known_catalog_revision: None,
    };
    assert_eq!(
        action.fingerprint(),
        CompanionActionFingerprint {
            action_id: Some("action-7".into()),
            action_type: "move_window_to_workspace".into(),
            target: Some("0xabc@3".into()),
            generation: Some(7),
            revision: Some(11),
            expected_target: Some("0xdef".into()),
            expected_target_generation: Some(9),
        }
    );
}

#[test]
fn catalog_hint_is_bounded_optional_and_independent_of_mutation_identity() {
    let original: CompanionAction = serde_json::from_value(serde_json::json!({
        "type": "remote_key", "target": "down", "action_id": "command-1",
        "generation": 7, "revision": 11
    }))
    .unwrap();
    assert!(
        !serde_json::to_value(&original)
            .unwrap()
            .as_object()
            .unwrap()
            .contains_key("known_catalog_revision")
    );
    let mut acknowledged = original.clone();
    acknowledged.known_catalog_revision = Some("catalog-v1-abc".into());
    assert!(acknowledged.validate_wire().is_ok());
    assert_eq!(original.fingerprint(), acknowledged.fingerprint());
    for invalid in ["x".repeat(129), "catalog\0revision".into()] {
        acknowledged.known_catalog_revision = Some(invalid);
        assert!(acknowledged.validate_wire().is_err());
    }
}

#[test]
fn paste_destination_validation_matches_address_and_generation_exactly() {
    use super::validate_paste_destination;

    // Matching address and generation: the paste may proceed.
    assert!(validate_paste_destination("0xabc", Some(7), Some("0xabc"), 7).is_ok());
    // An absent generation still binds the address alone.
    assert!(validate_paste_destination("0xabc", None, Some("0xabc"), 99).is_ok());

    // Stale address: typed refusal carrying the current focus.
    let stale = validate_paste_destination("0xabc", Some(7), Some("0xdef"), 7).unwrap_err();
    assert_eq!(stale.current_target.as_deref(), Some("0xdef"));
    assert_eq!(stale.current_generation, 7);

    // Unconfirmable focus (no compositor answer): refusal with no target.
    let unconfirmed = validate_paste_destination("0xabc", Some(7), None, 7).unwrap_err();
    assert_eq!(unconfirmed.current_target, None);

    // Different desktop generation (host restarted / event continuity
    // lost): the generation is a random identity, so exact match only.
    let generation_drift =
        validate_paste_destination("0xabc", Some(7), Some("0xabc"), 8).unwrap_err();
    assert_eq!(generation_drift.current_target.as_deref(), Some("0xabc"));
    assert_eq!(generation_drift.current_generation, 8);
}

#[test]
fn stale_destination_rejections_round_trip_on_the_wire() {
    let response = CompanionResponse::stale_destination("paste-1", Some("0xdef".into()), 12);
    assert_eq!(response.outcome, Some(CompanionActionOutcome::Rejected));
    assert_eq!(
        response
            .stale_destination
            .as_ref()
            .unwrap()
            .current_target
            .as_deref(),
        Some("0xdef")
    );
    assert_eq!(
        response
            .stale_destination
            .as_ref()
            .unwrap()
            .current_generation,
        12
    );
    let wire = serde_json::to_value(&response).unwrap();
    assert_eq!(wire["stale_destination"]["current_target"], "0xdef");
    assert_eq!(wire["stale_destination"]["current_generation"], 12);
    let parsed: CompanionResponse = serde_json::from_value(wire).unwrap();
    assert_eq!(parsed, response);

    // Legacy responses without the field keep their old shape.
    let legacy: CompanionResponse =
        serde_json::from_str(r#"{"request_id":"old","error":"nope"}"#).unwrap();
    assert_eq!(legacy.stale_destination, None);
}

#[test]
fn expected_target_field_is_optional_on_the_wire() {
    let legacy: CompanionAction =
        serde_json::from_str(r#"{"type":"paste_text","target":"hi"}"#).unwrap();
    assert_eq!(legacy.expected_target, None);
    assert_eq!(legacy.expected_target_generation, None);
    let bound: CompanionAction = serde_json::from_str(
        r#"{"type":"paste_text","target":"hi","expected_target":"0xabc","expected_target_generation":7}"#,
    )
    .unwrap();
    assert_eq!(bound.expected_target.as_deref(), Some("0xabc"));
    assert_eq!(bound.expected_target_generation, Some(7));
}

#[test]
fn control_lease_commands_have_bounded_wire_parsing() {
    let acquire = CompanionAction {
        action_type: COMPANION_LEASE_ACQUIRE_ACTION.into(),
        action_id: None,
        target: Some(r#"{"ttl_millis":5000}"#.into()),
        generation: None,
        revision: None,
        notification_content: None,
        expected_target: None,
        expected_target_generation: None,
        known_catalog_revision: None,
    };
    assert_eq!(
        acquire.control_lease_command().unwrap(),
        Some(CompanionLeaseCommand::Acquire { ttl_millis: 5000 })
    );
    assert_eq!(acquire.kind(), CompanionActionKind::Unknown);

    let renew = CompanionAction {
        action_type: COMPANION_LEASE_RENEW_ACTION.into(),
        action_id: None,
        target: None,
        generation: None,
        revision: None,
        notification_content: None,
        expected_target: None,
        expected_target_generation: None,
        known_catalog_revision: None,
    };
    assert_eq!(
        renew.control_lease_command().unwrap(),
        Some(CompanionLeaseCommand::Renew {
            ttl_millis: COMPANION_LEASE_DEFAULT_TTL_MILLIS
        })
    );

    let release = CompanionAction {
        action_type: COMPANION_LEASE_RELEASE_ACTION.into(),
        action_id: None,
        target: None,
        generation: None,
        revision: None,
        notification_content: None,
        expected_target: None,
        expected_target_generation: None,
        known_catalog_revision: None,
    };
    assert_eq!(
        release.control_lease_command().unwrap(),
        Some(CompanionLeaseCommand::Release)
    );
    assert!(
        CompanionAction {
            action_type: COMPANION_LEASE_ACQUIRE_ACTION.into(),
            action_id: None,
            target: Some(r#"{"ttl_millis":1}"#.into()),
            generation: None,
            revision: None,
            notification_content: None,
            expected_target: None,
            expected_target_generation: None,
            known_catalog_revision: None,
        }
        .control_lease_command()
        .is_err()
    );
}

#[test]
fn companion_lease_expiry_is_exclusive_and_error_messages_are_stable() {
    let lease = CompanionLease {
        owner_session_id: "session-a".into(),
        lease_id: 7,
        expires_at_millis: 100,
    };
    assert!(lease.is_active_at(99));
    assert!(!lease.is_active_at(100));
    assert_eq!(
        CompanionLeaseError::Busy.message(),
        "companion control lease is held by another viewer"
    );
}

#[test]
fn notifications_available_false_survives_serialization() {
    let response = CompanionResponse::with_snapshot(
        "notifications-unavailable",
        DesktopCompanionSnapshot {
            catalog_revision: None,
            catalog_unchanged: false,
            menu_loading: false,
            stream_performance: None,
            schema: 1,
            supported: true,
            message: None,
            theme: None,
            workspaces: vec![],
            windows: vec![],
            shortcuts: vec![],
            keybinds: Vec::new(),
            virtual_display: None,
            locked: false,
            notifications: Vec::new(),
            notifications_available: false,
            menu: vec![],
            operation: None,
            capabilities: vec![],
            video_enabled: false,
            cursor_presentation: None,
            focused_preview: None,
            workspace_viewport: None,
            generation: 0,
            revision: 0,
        },
        None,
    );
    let encoded = serde_json::to_value(&response).unwrap();
    assert_eq!(
        encoded["snapshot"]["notifications_available"], false,
        "false must be written, not skipped: provider-unavailable must not collapse to the legacy-omitted form"
    );
    // The true value stays written too, and an absent field still reads as
    // available for older hosts.
    let mut legacy = serde_json::to_value(CompanionResponse::with_snapshot(
        "legacy-host",
        DesktopCompanionSnapshot {
            catalog_revision: None,
            catalog_unchanged: false,
            menu_loading: false,
            stream_performance: None,
            schema: 1,
            supported: true,
            message: None,
            theme: None,
            workspaces: vec![],
            windows: vec![],
            shortcuts: vec![],
            keybinds: Vec::new(),
            virtual_display: None,
            locked: false,
            notifications: Vec::new(),
            notifications_available: true,
            menu: vec![],
            operation: None,
            capabilities: vec![],
            video_enabled: false,
            cursor_presentation: None,
            focused_preview: None,
            workspace_viewport: None,
            generation: 0,
            revision: 0,
        },
        None,
    ))
    .unwrap();
    assert_eq!(legacy["snapshot"]["notifications_available"], true);
    legacy["snapshot"]
        .as_object_mut()
        .unwrap()
        .remove("notifications_available");
    let decoded: CompanionResponse = serde_json::from_value(legacy).unwrap();
    assert!(decoded.snapshot.unwrap().notifications_available);
}

#[test]
fn limit_rejection_carries_the_typed_limit_and_its_actual_value() {
    let response = CompanionResponse::limit_rejected(
        "text-op-7",
        CompanionLimitError::text(COMPANION_MAX_TEXT_BYTES),
    );
    assert_eq!(response.outcome, Some(CompanionActionOutcome::Rejected));
    assert_eq!(
        response.limit_error,
        Some(CompanionLimitError {
            limit: CompanionWireLimit::Text,
            max_bytes: COMPANION_MAX_TEXT_BYTES,
        })
    );
    assert!(response.error.as_deref().unwrap().contains("3500"));
    let wire = serde_json::to_value(&response).unwrap();
    assert_eq!(wire["limit_error"]["limit"], "text");
    assert_eq!(wire["limit_error"]["max_bytes"], COMPANION_MAX_TEXT_BYTES);
    // Round trip keeps the typed error, not just the string.
    let decoded: CompanionResponse = serde_json::from_value(wire).unwrap();
    assert_eq!(decoded.limit_error, response.limit_error);

    let request_limit =
        CompanionResponse::limit_rejected("oversized", CompanionLimitError::request(4096));
    assert_eq!(
        request_limit.limit_error,
        Some(CompanionLimitError::request(COMPANION_MAX_REQUEST_BYTES))
    );
    assert_eq!(
        serde_json::to_value(&request_limit).unwrap()["limit_error"]["limit"],
        "request"
    );
}

#[test]
fn operation_id_echo_round_trips_and_stays_optional_for_legacy_hosts() {
    let legacy: CompanionResponse = serde_json::from_value(serde_json::json!({
        "request_id": "legacy-1",
        "snapshot": {
            "schema": 1, "supported": true, "workspaces": [], "windows": [],
            "shortcuts": [], "video_enabled": false
        }
    }))
    .unwrap();
    assert_eq!(legacy.operation_id, None);

    let mut echoed = legacy.clone();
    echoed.operation_id = Some("text-op-9".into());
    let wire = serde_json::to_value(&echoed).unwrap();
    assert_eq!(wire["operation_id"], "text-op-9");
    assert_eq!(
        serde_json::from_value::<CompanionResponse>(wire)
            .unwrap()
            .operation_id,
        Some("text-op-9".to_owned())
    );
}
