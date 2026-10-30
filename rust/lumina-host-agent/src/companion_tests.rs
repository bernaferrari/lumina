#[test]
fn cursor_presentation_query_is_read_only_and_needs_no_compositor_snapshot() {
    let request: CompanionRequest = serde_json::from_value(serde_json::json!({
        "request_id": "cursor-mode", "action": {"type": "snapshot", "target": "cursor_presentation"}
    }))
    .unwrap();
    let viewing = CompanionPermissions::new(false, false);
    let response = handle_sync(&request, viewing, viewing, &mut InputInjector::new());
    assert!(
        response.error.is_none(),
        "mode query must not require compositor IPC: {:?}",
        response.error
    );
    assert!(response.snapshot.is_some());
    let denied = CompanionPermissions {
        view: false,
        ..viewing
    };
    let refused = handle_sync(&request, denied, denied, &mut InputInjector::new());
    assert!(refused.error.is_some());
    let response = CompanionResponse::with_snapshot(
        "cursor-mode",
        cursor_presentation_response(Some("embedded")),
        None,
    );
    let wire = serde_json::to_value(response).unwrap();
    assert_eq!(wire["snapshot"]["cursor_presentation"], "embedded");
}

#[test]
fn icon_requests_are_denied_before_catalog_access_without_view_permission() {
    let request = serde_json::from_value(serde_json::json!({
        "request_id":"icons-no-view", "action":{"type":"assets", "target":"[\"/etc/passwd\"]"}
    }))
    .unwrap();
    let denied = super::CompanionPermissions {
        view: false,
        input: false,
        clipboard: false,
        files: false,
        app_launch: false,
        theme: false,
        system: false,
        admin: false,
    };
    let host = super::CompanionPermissions::new(false, false);
    let response = super::handle_sync(
        &request,
        denied,
        host,
        &mut crate::input_injection::InputInjector::new(),
    );
    assert!(
        response
            .error
            .as_deref()
            .unwrap()
            .contains("viewing permission")
    );
    assert!(response.asset_batch.is_none());
    assert!(response.snapshot.is_none());
}

#[test]
fn runtime_response_is_supported_without_desktop_queries_or_revision() {
    let report = lumina_core::companion::StreamPerformanceSnapshot {
        modes: vec!["cpu".into()],
        mode: "cpu".into(),
        generation: 3,
        width: 1920,
        height: 1080,
        fps: 60,
        bitrate_kbps: 12000,
        elapsed_us: 1_000,
        encoded_frames: 1,
        encoded_bytes: 100,
        encode_time_us: 500,
        error: None,
    };
    let response = super::performance_response(report);
    assert!(response.supported);
    assert_eq!(response.stream_performance.unwrap().generation, 3);
    assert!(response.windows.is_empty() && response.menu.is_empty());
    assert_eq!((response.generation, response.revision), (0, 0));
}
#[test]
fn virtual_display_targets_are_bounded_and_build_ipc_commands() {
    let target = parse_display_target("1170x2532@3").unwrap();
    assert_eq!(
        target,
        DisplayTarget {
            width: 1170,
            height: 2532,
            scale: 3.0
        }
    );
    assert_eq!(parse_display_target("2560x1600@1.3").unwrap().scale, 1.25);
    assert!(parse_display_target("10x10@1").is_err());
    assert!(parse_display_target("1920x1080@5").is_err());
    assert!(parse_display_target("wide").is_err());
    assert_eq!(
        virtual_display_commands(parse_display_target("1920x1080").unwrap(), false),
        vec![
            "output create headless LUMINA-1".to_owned(),
            "keyword monitor LUMINA-1,1920x1080@60,auto,1".to_owned()
        ],
    );
    assert_eq!(virtual_display_commands(target, true).len(), 1);
    assert_eq!(
        app_mode_commands("0xabc")[1],
        "dispatch movewindow mon:LUMINA-1"
    );
    let monitors = serde_json::json!([
        {"name": "eDP-1", "width": 2880, "height": 1800, "scale": 2.0},
        {"name": "LUMINA-1", "width": 1170, "height": 2532, "scale": 3.0}
    ]);
    let found = find_virtual_display(&monitors).unwrap();
    assert_eq!(
        (found.width, found.height, found.scale_percent),
        (1170, 2532, 300)
    );
    assert!(
        find_virtual_display(&serde_json::json!([{"name": "eDP-1", "width": 1, "height": 1}]))
            .is_none()
    );
}

#[test]
fn mako_notifications_are_parsed_from_its_json_listing() {
    let listing = serde_json::json!({"type": "aa{sv}", "data": [[
        {"app-name": {"type": "s", "data": "Signal"}, "summary": {"type": "s", "data": "Ana"}, "body": {"type": "s", "data": "Lunch?"}, "id": {"type": "u", "data": 42}},
        {"summary": {"type": "s", "data": "no id"}}
    ]]});
    let parsed = parse_mako_notifications(&listing);
    assert_eq!(parsed.len(), 1);
    assert_eq!(parsed[0].id, 42);
    assert_eq!(parsed[0].app, "Signal");
    assert_eq!(parsed[0].body, "Lunch?");
    assert!(parse_mako_notifications(&serde_json::json!("text")).is_empty());
}

#[test]
fn mako_availability_is_decided_by_the_listing_shape() {
    let listing = serde_json::json!({"type": "aa{sv}", "data": [[
        {"app-name": {"type": "s", "data": "Signal"}, "id": {"type": "u", "data": 42}}
    ]]});
    let parsed = mako_listing_notifications(&listing).expect("mako's JSON listing is available");
    assert_eq!(parsed.len(), 1);
    // An empty listing is a valid, available state — not an outage.
    assert!(
        mako_listing_notifications(&serde_json::json!({"type": "aa{sv}", "data": [[]]}))
            .unwrap()
            .is_empty()
    );
    // Anything else — human-readable text, wrong shapes — is provider
    // unavailable, never silently empty.
    assert!(mako_listing_notifications(&serde_json::json!("plain text")).is_none());
    assert!(mako_listing_notifications(&serde_json::json!({"data": "text"})).is_none());
    assert!(mako_listing_notifications(&serde_json::json!({"data": [{"x": 1}]})).is_none());
    assert!(mako_listing_notifications(&serde_json::json!({"other": [[]]})).is_none());
}

#[test]
fn mako_listing_requires_the_dbus_notification_array_signature() {
    let empty = serde_json::json!({"type": "aa{sv}", "data": [[]]});
    assert_eq!(mako_listing_notifications(&empty), Some(Vec::new()));
    for invalid in [
        serde_json::json!({"type": "as", "data": [[]]}),
        serde_json::json!({"type": null, "data": [[]]}),
        serde_json::json!({"data": [[]]}),
        serde_json::json!({"type": "aa{sv}", "data": []}),
        serde_json::json!({"type": "aa{sv}", "data": [[], []]}),
    ] {
        assert!(
            mako_listing_notifications(&invalid).is_none(),
            "an unrelated or malformed D-Bus reply is unavailable"
        );
    }
}

#[cfg(target_os = "linux")]
struct NotificationOutputFixture(PathBuf);

#[cfg(target_os = "linux")]
impl NotificationOutputFixture {
    fn new(bytes: &[u8]) -> Self {
        use std::io::Write;
        use std::os::unix::fs::OpenOptionsExt;
        let path = std::env::temp_dir().join(format!(
            "lumina-notification-fixture-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let fixture = Self(path);
        std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&fixture.0)
            .unwrap()
            .write_all(bytes)
            .unwrap();
        fixture
    }

    fn reader(&self) -> std::process::Child {
        std::process::Command::new("cat")
            .arg(&self.0)
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::null())
            .spawn()
            .unwrap()
    }
}

#[cfg(target_os = "linux")]
impl Drop for NotificationOutputFixture {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
}

#[cfg(target_os = "linux")]
#[test]
fn notification_reply_larger_than_pipe_capacity_is_drained_and_parsed() {
    let payload = serde_json::to_vec(&serde_json::json!({"type": "aa{sv}", "data": [[
        {"id": {"type": "u", "data": 7}, "body": {"type": "s", "data": "x".repeat(256 * 1024)}}
    ]]}))
    .unwrap();
    let fixture = NotificationOutputFixture::new(&payload);
    let bytes =
        read_bounded_notification_output(fixture.reader(), std::time::Duration::from_secs(2))
            .expect("reply below the cap must not deadlock behind a full pipe");
    assert_eq!(bytes.len(), payload.len());
    let listing = serde_json::from_slice(&bytes).unwrap();
    let notifications = mako_listing_notifications(&listing).unwrap();
    assert_eq!(notifications.len(), 1);
    assert_eq!(notifications[0].id, 7);
    assert_eq!(
        notifications[0].body,
        bounded_string(&"x".repeat(256 * 1024))
    );
}

#[cfg(target_os = "linux")]
#[test]
fn notification_reply_cap_and_deadline_stop_and_reap_the_child() {
    let fixture = NotificationOutputFixture::new(&vec![b'x'; MAX_NOTIFICATION_LIST_BYTES + 1]);
    let child = fixture.reader();
    let oversized_pid = child.id() as libc::pid_t;
    assert!(read_bounded_notification_output(child, std::time::Duration::from_secs(2)).is_none());
    // SAFETY: signal zero only checks existence of the child just reaped;
    // it cannot send an event to another process.
    assert_ne!(unsafe { libc::kill(oversized_pid, 0) }, 0);

    let child = std::process::Command::new("sleep")
        .arg("2")
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::null())
        .spawn()
        .unwrap();
    let sleepy_pid = child.id() as libc::pid_t;
    assert!(
        read_bounded_notification_output(child, std::time::Duration::from_millis(20)).is_none()
    );
    // SAFETY: as above, this is a non-mutating existence check.
    assert_ne!(unsafe { libc::kill(sleepy_pid, 0) }, 0);
}

#[test]
fn keybinds_list_default_submap_keys_with_descriptions() {
    let binds = serde_json::json!([
        {"modmask": 64, "key": "RETURN", "dispatcher": "exec", "arg": "uwsm app -- alacritty", "description": "Terminal", "submap": ""},
        {"modmask": 65, "key": "B", "dispatcher": "exec", "arg": "browser", "description": "", "submap": ""},
        {"modmask": 64, "key": "mouse:272", "dispatcher": "movewindow", "arg": "", "mouse": true, "submap": ""},
        {"modmask": 0, "key": "escape", "dispatcher": "submap", "arg": "reset", "submap": "resize"}
    ]);
    let parsed = parse_keybinds(&binds);
    assert_eq!(parsed.len(), 2);
    assert_eq!(parsed[0].modifiers, vec!["SUPER".to_owned()]);
    assert_eq!(parsed[0].key, "RETURN");
    assert_eq!(parsed[0].description, "Terminal");
    assert_eq!(
        parsed[1].modifiers,
        vec!["SUPER".to_owned(), "SHIFT".to_owned()]
    );
    assert_eq!(parsed[1].description, "exec browser");
}

use super::*;
use lumina_core::companion::CompanionAction;

#[cfg(target_os = "linux")]
#[test]
fn compositor_events_are_bounded_and_trigger_authoritative_reconciliation() {
    use std::io::Write;
    use std::os::unix::net::UnixStream;

    let (mut writer, reader) = UnixStream::pair().unwrap();
    reader.set_nonblocking(true).unwrap();
    let mut subscription = EventSubscription {
        stream: reader,
        partial: Vec::new(),
        history: VecDeque::with_capacity(MAX_EVENT_HISTORY),
    };
    writer
        .write_all(b"activewindowv2>>0xabc\nunknown>>duplicate\n")
        .unwrap();
    let first = subscription.drain();
    assert!(first.relevant);
    assert!(!first.disconnected);
    assert_eq!(subscription.history.len(), 2);

    let (mut writer, reader) = UnixStream::pair().unwrap();
    reader.set_nonblocking(true).unwrap();
    let mut sync = DesktopSync {
        subscription: Some(EventSubscription {
            stream: reader,
            partial: Vec::new(),
            history: VecDeque::with_capacity(MAX_EVENT_HISTORY),
        }),
        last_fingerprint: None,
    };
    writer.write_all(b"monitoraddedv2>>DP-1\n").unwrap();
    assert!(sync.changed_during_snapshot());

    let (mut writer, reader) = UnixStream::pair().unwrap();
    reader.set_nonblocking(true).unwrap();
    let mut overflow = EventSubscription {
        stream: reader,
        partial: Vec::new(),
        history: VecDeque::with_capacity(MAX_EVENT_HISTORY),
    };
    for _ in 0..(MAX_EVENT_HISTORY + 1) {
        writer.write_all(b"workspace>>1\n").unwrap();
    }
    assert!(overflow.drain().overflowed);
}

#[cfg(target_os = "linux")]
#[test]
fn unchanged_authoritative_state_keeps_the_same_revision() {
    let mut sync = DesktopSync::new();
    let first = sync.commit_fingerprint(0x1234);
    let second = sync.commit_fingerprint(0x1234);
    assert_eq!(first, second);
    let changed = sync.commit_fingerprint(0x5678);
    assert!(changed > second);
}

#[cfg(target_os = "linux")]
#[test]
fn rejects_shell_metacharacters_and_whitespace() {
    assert!(validate_target(Some("1; reboot")).is_err());
    assert!(validate_target(Some("0xabc def")).is_err());
    assert!(validate_target(Some("0xabc")).is_ok());
}

#[test]
fn filters_unsafe_bind_dispatchers() {
    let binds = serde_json::json!([
        {"dispatcher":"workspace", "key":"1", "modmask":64, "description":"Work"},
        {"dispatcher":"exec", "key":"Q", "modmask":64, "arg":"rm -rf /"}
    ]);
    let shortcuts = parse_safe_shortcuts(&binds);
    assert_eq!(shortcuts.len(), 1);
    assert_eq!(shortcuts[0].shortcut, "SUPER+1");
}

#[test]
fn semantic_catalog_has_touch_actions_without_fake_shortcuts() {
    let shortcuts = semantic_shortcuts();
    assert!(
        shortcuts
            .iter()
            .any(|item| item.id == "semantic:focus_left")
    );
    assert!(
        shortcuts
            .iter()
            .any(|item| item.id == "semantic:scratchpad")
    );
    assert!(shortcuts.iter().all(|item| item.shortcut.is_empty()));
}

#[test]
fn semantic_dispatch_mapping_is_exact() {
    assert_eq!(focus_direction("focus_left"), Some("l"));
    assert_eq!(focus_direction("focus_right"), Some("r"));
    assert_eq!(focus_direction("focus_up"), Some("u"));
    assert_eq!(focus_direction("focus_down"), Some("d"));
    assert_eq!(focus_direction("focus_left;exec"), None);
}

#[test]
fn semantic_success_is_accepted_until_a_snapshot_proves_application() {
    let snapshot = DesktopCompanionSnapshot {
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
    };
    assert_eq!(
        semantic_action_outcome(CompanionActionKind::Workspace, &snapshot),
        Some(CompanionActionOutcome::Accepted)
    );
    assert_eq!(
        semantic_action_outcome(CompanionActionKind::Theme, &snapshot),
        Some(CompanionActionOutcome::Accepted)
    );
    assert_eq!(
        semantic_action_outcome(CompanionActionKind::Snapshot, &snapshot),
        None
    );
    assert_eq!(
        semantic_action_outcome(CompanionActionKind::FocusedPreview, &snapshot),
        None
    );

    let running = DesktopCompanionSnapshot {
        catalog_revision: None,
        catalog_unchanged: false,
        menu_loading: false,
        operation: Some(lumina_core::companion::CompanionOperation {
            action_id: None,
            label: "Theme".into(),
            status: "running".into(),
            message: None,
        }),
        ..snapshot
    };
    assert_eq!(
        semantic_action_outcome(CompanionActionKind::Theme, &running),
        Some(CompanionActionOutcome::Running)
    );
}

#[cfg(target_os = "linux")]
#[test]
fn workspace_dispatch_requires_integer_target() {
    assert_eq!(parse_workspace_target(Some("12")), Ok(12));
    assert!(parse_workspace_target(Some("12;shutdown")).is_err());
    assert!(parse_workspace_target(Some("new-workspace")).is_err());
}

#[cfg(target_os = "linux")]
#[test]
fn lua_dispatch_templates_use_current_hyprland_schema() {
    assert_eq!(
        lua_workspace_command(3),
        r##"dispatch hl.dsp.focus({ workspace = "3" })"##
    );
    assert_eq!(
        lua_focus_direction_command("l"),
        r##"dispatch hl.dsp.focus({ direction = "l" })"##
    );
    assert_eq!(
        lua_focus_window_command("0xabc"),
        r##"dispatch hl.dsp.focus({ window = "address:0xabc" })"##
    );
}

#[test]
fn denies_workspace_move_before_parsing_or_accessing_compositor() {
    let mut input = InputInjector::new();
    let response = handle_sync(
        &CompanionRequest {
            request_id: "deny-move".into(),
            action: CompanionAction {
                action_type: "move_window_to_workspace".into(),
                action_id: None,
                target: Some("malformed".into()),
                generation: None,
                revision: None,
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
            },
        },
        CompanionPermissions::new(false, false),
        CompanionPermissions::new(true, true),
        &mut input,
    );
    assert_eq!(
        response.error.as_deref(),
        Some("companion actions are disabled")
    );
    assert_eq!(response.outcome, Some(CompanionActionOutcome::Rejected));
    assert!(response.snapshot.is_none());
}

#[test]
fn remote_navigation_requires_input_permission_before_parsing() {
    let mut input = InputInjector::new();
    let response = handle_sync(
        &CompanionRequest {
            request_id: "remote-deny".into(),
            action: CompanionAction {
                action_type: "remote_key".into(),
                action_id: None,
                target: Some("invalid".into()),
                generation: None,
                revision: None,
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
            },
        },
        CompanionPermissions::new(false, false),
        CompanionPermissions::new(true, true),
        &mut input,
    );
    assert_eq!(
        response.error.as_deref(),
        Some("companion actions are disabled")
    );
    assert_eq!(response.outcome, Some(CompanionActionOutcome::Rejected));
}

#[test]
fn denies_mutation_without_input_permission() {
    let mut input = InputInjector::new();
    let response = handle_sync(
        &CompanionRequest {
            request_id: "deny".into(),
            action: CompanionAction {
                action_type: "workspace".into(),
                action_id: None,
                target: Some("1".into()),
                generation: None,
                revision: None,
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
            },
        },
        CompanionPermissions::new(false, false),
        CompanionPermissions::new(true, true),
        &mut input,
    );
    assert_eq!(
        response.error.as_deref(),
        Some("companion actions are disabled")
    );
    assert_eq!(response.outcome, Some(CompanionActionOutcome::Rejected));
}

#[test]
fn denies_viewing_before_snapshot_dispatch() {
    let mut input = InputInjector::new();
    let response = handle_sync(
        &CompanionRequest {
            request_id: "view-deny".into(),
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
        },
        CompanionPermissions {
            view: false,
            ..ALL_PERMISSIONS
        },
        ALL_PERMISSIONS,
        &mut input,
    );
    assert_eq!(
        response.error.as_deref(),
        Some("companion viewing permission is not granted to this device")
    );
}

#[test]
fn denies_theme_before_target_validation_without_theme_scope() {
    let mut input = InputInjector::new();
    let response = handle_sync(
        &CompanionRequest {
            request_id: "theme-deny".into(),
            action: CompanionAction {
                action_type: "theme".into(),
                action_id: None,
                target: Some("not-a-valid-theme".into()),
                generation: None,
                revision: None,
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
            },
        },
        CompanionPermissions {
            theme: false,
            ..ALL_PERMISSIONS
        },
        ALL_PERMISSIONS,
        &mut input,
    );
    assert_eq!(
        response.error.as_deref(),
        Some("companion theme permission is not granted to this device")
    );
}

#[test]
fn parses_theme_colors_without_executing_commands() {
    let path = std::env::temp_dir().join(format!("lumina-theme-{}", std::process::id()));
    std::fs::write(
        &path,
        "name = 'Test'\nbackground = '#111111'\nforeground='#eeeeee'\naccent = '#ff00aa'\n",
    )
    .unwrap();
    let theme = parse_theme_file(&path).unwrap();
    assert_eq!(theme.name, "Test");
    assert_eq!(theme.background, "#111111");
    assert_eq!(theme.accent, "#ff00aa");
    let _ = std::fs::remove_file(path);
}

#[test]
fn stale_snapshot_token_is_rejected_before_compositor_dispatch() {
    let request = CompanionRequest {
        request_id: "stale".into(),
        action: CompanionAction {
            action_type: "workspace".into(),
            action_id: None,
            target: Some("1".into()),
            generation: Some(desktop_generation().wrapping_add(1)),
            revision: Some(1),
            notification_content: None,
            expected_target: None,
            expected_target_generation: None,
            known_catalog_revision: None,
        },
    };
    let mut input = InputInjector::new();
    let response = handle_sync(
        &request,
        CompanionPermissions::new(true, true),
        CompanionPermissions::new(true, true),
        &mut input,
    );
    assert_eq!(
        response.error.as_deref(),
        Some("desktop state is stale; host generation changed")
    );
}

#[test]
fn paste_requires_both_input_and_clipboard_scope() {
    let request = CompanionRequest {
        request_id: "paste".into(),
        action: CompanionAction {
            action_type: "paste_text".into(),
            action_id: None,
            target: Some("hello".into()),
            generation: None,
            revision: None,
            notification_content: None,
            expected_target: None,
            expected_target_generation: None,
            known_catalog_revision: None,
        },
    };
    let mut input = InputInjector::new();
    let response = handle_sync(
        &request,
        CompanionPermissions::new(true, false),
        CompanionPermissions::new(true, true),
        &mut input,
    );
    assert_eq!(
        response.error.as_deref(),
        Some("companion clipboard permission is not granted to this device")
    );
}

#[test]
fn target_bound_paste_with_stale_destination_is_refused_with_the_current_target() {
    let request = CompanionRequest {
        request_id: "paste-stale".into(),
        action: CompanionAction {
            action_type: "paste_text".into(),
            action_id: Some("text-op-4".into()),
            target: Some("hello".into()),
            generation: None,
            revision: None,
            notification_content: None,
            expected_target: Some("0xabc".into()),
            expected_target_generation: Some(7),
            known_catalog_revision: None,
        },
    };

    // Stale address: typed rejection, no snapshot, no paste; the response
    // names the window that IS focused so the UI can offer a re-target.
    let refusal = paste_destination_refusal(&request, Some("0xdef"), 7).unwrap();
    assert_eq!(refusal.request_id, "paste-stale");
    assert_eq!(refusal.snapshot, None);
    assert_eq!(refusal.outcome, Some(CompanionActionOutcome::Rejected));
    assert_eq!(
        refusal
            .stale_destination
            .as_ref()
            .unwrap()
            .current_target
            .as_deref(),
        Some("0xdef")
    );
    assert_eq!(
        refusal
            .stale_destination
            .as_ref()
            .unwrap()
            .current_generation,
        7
    );

    // Generation drift (host restarted / event continuity lost): also
    // refused, carrying the current generation.
    let drifted = paste_destination_refusal(&request, Some("0xabc"), 8).unwrap();
    assert_eq!(
        drifted
            .stale_destination
            .as_ref()
            .unwrap()
            .current_generation,
        8
    );

    // Unconfirmable focus: refused with no named target.
    let unconfirmed = paste_destination_refusal(&request, None, 7).unwrap();
    assert_eq!(
        unconfirmed
            .stale_destination
            .as_ref()
            .unwrap()
            .current_target,
        None
    );

    // Matching destination: no refusal, the paste proceeds.
    assert_eq!(paste_destination_refusal(&request, Some("0xabc"), 7), None);

    // Legacy actions without the binding keep today's behavior.
    let legacy = CompanionRequest {
        request_id: "paste-legacy".into(),
        action: CompanionAction {
            action_type: "paste_text".into(),
            action_id: None,
            target: Some("hello".into()),
            generation: None,
            revision: None,
            notification_content: None,
            expected_target: None,
            expected_target_generation: None,
            known_catalog_revision: None,
        },
    };
    assert_eq!(paste_destination_refusal(&legacy, Some("0xxyz"), 1), None);
}

#[test]
fn companion_worker_failure_returns_typed_input_failure() {
    let (response, mut input) =
        worker_failure_response("worker-failed".into(), "simulated cancellation");
    assert_eq!(
        response.error.as_deref(),
        Some("companion worker failed: simulated cancellation")
    );
    assert_eq!(
        input.take_failure(),
        Some(crate::input_injection::InputFailedEvent {
            reason: crate::input_injection::InputFailureReason::BackendStopped,
            recoverable: true,
        })
    );
    assert_eq!(input.take_failure(), None);
    assert_eq!(
        input.state(),
        crate::input_injection::InputState::Failed(crate::input_injection::InputFailedEvent {
            reason: crate::input_injection::InputFailureReason::BackendStopped,
            recoverable: true,
        })
    );
}

/// Every companion permission granted; tests withhold single bits from it.
const ALL_PERMISSIONS: CompanionPermissions = CompanionPermissions {
    view: true,
    input: true,
    clipboard: true,
    files: true,
    app_launch: true,
    theme: true,
    system: true,
    admin: true,
};
