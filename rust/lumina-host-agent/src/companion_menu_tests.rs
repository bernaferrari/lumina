use super::*;

#[test]
fn slow_menu_refresh_returns_cached_rows_without_blocking_or_duplicating_workers() {
    let stale = catalog(&parse_jsonc(r#"{"old":{"label":"Old","action":"safe"}}"#).unwrap());
    let fresh = catalog(&parse_jsonc(r#"{"new":{"label":"New","action":"safe"}}"#).unwrap());
    let cache = Arc::new(Mutex::new(MenuCache {
        rows: stale,
        refreshed: Some(Instant::now() - Duration::from_secs(6)),
        refreshing: false,
    }));
    let (started_tx, started_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel();
    let first = cached_menu(&cache, move || {
        started_tx.send(()).unwrap();
        release_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        fresh
    });
    assert_eq!(first.rows[0].label, "Old");
    assert!(!first.loading);
    started_rx.recv_timeout(Duration::from_secs(1)).unwrap();
    for _ in 0..8 {
        let during = cached_menu(&cache, || panic!("only one refresh may run"));
        assert_eq!(during.rows[0].label, "Old");
        assert!(!during.loading);
    }
    release_tx.send(()).unwrap();
    let deadline = Instant::now() + Duration::from_secs(1);
    while cache
        .lock()
        .unwrap_or_else(|error| error.into_inner())
        .refreshing
    {
        assert!(Instant::now() < deadline);
        std::thread::yield_now();
    }
    assert_eq!(
        cached_menu(&cache, || panic!("fresh menu must be reused")).rows[0].label,
        "New"
    );
}

#[test]
fn initial_menu_is_loading_until_the_first_worker_completes_even_for_an_empty_catalog() {
    let cache = Arc::new(Mutex::new(MenuCache::default()));
    let (started_tx, started_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel();
    let initial = cached_menu(&cache, move || {
        started_tx.send(()).unwrap();
        release_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        Vec::new()
    });
    assert!(initial.rows.is_empty());
    assert!(initial.loading);
    started_rx.recv_timeout(Duration::from_secs(1)).unwrap();
    assert!(cached_menu(&cache, || panic!("no duplicate worker")).loading);
    release_tx.send(()).unwrap();
    let deadline = Instant::now() + Duration::from_secs(1);
    while cache
        .lock()
        .unwrap_or_else(|error| error.into_inner())
        .refreshing
    {
        assert!(Instant::now() < deadline);
        std::thread::yield_now();
    }
    let completed = cached_menu(&cache, || panic!("fresh empty catalog is authoritative"));
    assert!(completed.rows.is_empty());
    assert!(!completed.loading);
}

#[test]
fn failed_worker_releases_refresh_and_retains_previous_display_metadata() {
    let cache = Arc::new(Mutex::new(MenuCache::default()));
    let _ = cached_menu(&cache, || panic!("simulated provider panic"));
    let deadline = Instant::now() + Duration::from_secs(1);
    while cache
        .lock()
        .unwrap_or_else(|error| error.into_inner())
        .refreshing
    {
        assert!(Instant::now() < deadline);
        std::thread::yield_now();
    }
    assert!(
        cache
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .refreshed
            .is_some()
    );
    assert!(
        cached_menu(&cache, || panic!("failed provider must back off"))
            .rows
            .is_empty()
    );
}

#[test]
fn complete_root_menu_preserves_source_order_and_actions() {
    let source = parse_jsonc(r#"{"apps":{"label":"Apps"},"apps.a":{"label":"Terminal","action":"gtk-launch foot"},"learn":{"label":"Learn"},"learn.keys":{"label":"Keybindings","action":"omarchy-menu-keybindings"},"system":{"label":"System"},"system.lock":{"label":"Lock","action":"omarchy-system-lock"}}"#).unwrap();
    let menu = catalog(&source);
    assert_eq!(
        menu.iter()
            .filter(|r| r.parent_id.is_none())
            .map(|r| r.label.as_str())
            .collect::<Vec<_>>(),
        ["Apps", "Learn", "System"]
    );
    assert_eq!(
        menu.last()
            .unwrap()
            .action
            .as_ref()
            .unwrap()
            .target
            .as_deref(),
        Some("system.lock")
    );
}

#[test]
fn hidden_ancestors_cycles_and_empty_folders_are_omitted() {
    let source = parse_jsonc(r#"{"hidden":{"label":"Hidden","_visible":false},"hidden.leaf":{"label":"Leaf","action":"x"},"empty":{"label":"Empty"},"cycle":{"parent":"cycle","label":"Cycle","action":"x"},"valid":{"label":"Visible","action":"x","_checked":true}}"#).unwrap();
    assert_eq!(
        catalog(&source)
            .iter()
            .map(|r| r.label.as_str())
            .collect::<Vec<_>>(),
        ["Visible ✓"]
    );
}

#[test]
fn jsonc_preserves_strings_and_rejects_unterminated_comments() {
    let parsed =
        parse_jsonc(r#"{/*comment*/"items":{"link":{"label":"https://host/,}/*x*/",},},}"#)
            .unwrap();
    assert_eq!(parsed["link"]["label"], "https://host/,}/*x*/");
    assert!(parse_jsonc("{/*").is_err());
}

#[test]
fn provider_arguments_are_shell_quoted() {
    assert_eq!(shell_quote("a'b; echo x"), "'a'\\''b; echo x'");
}

#[test]
fn provider_export_fixture_is_bounded_and_host_action_stays_off_wire() {
    let raw =
        r#"{"providers":{"weather":[{"label":"Today","value":"today","action":"sh -c 'bad'"}]}}"#;
    let providers = providers::parse_provider_export(raw).unwrap();
    let row = &providers["weather"][0];
    assert_eq!(row.value.as_deref(), Some("today"));
    let mut data = parse_jsonc(r#"{"weather":{"label":"Weather","provider":"weather"}}"#).unwrap();
    providers::add_providers(&mut data, None);
    assert!(
        catalog(&data).iter().all(
            |row| row.action.as_ref().map(|a| a.target.as_deref()) != Some(Some("sh -c 'bad'"))
        )
    );
}

#[test]
fn target_link_fixture_accepts_only_existing_targets() {
    let mut data = parse_jsonc(r#"{"style":{"label":"Style"},"style.theme":{"label":"Theme","action":"safe"},"setup":{"label":"Setup"},"setup.appearance":{"label":"Appearance","target":"style"},"bad":{"label":"Bad","target":"../../etc"}}"#).unwrap();
    expand_target_links(&mut data);
    let menu = catalog(&data);
    assert!(menu.iter().any(|row| row.label == "Appearance"));
    assert!(menu.iter().any(
        |row| row.label == "Theme" && row.parent_id == Some("omarchy:setup.appearance".into())
    ));
    assert!(!menu.iter().any(|row| row.label == "Bad"));
}

#[test]
fn installed_app_metadata_becomes_a_menu_action_without_an_exec_string() {
    let source = parse_jsonc(
        r#"{"apps":{"label":"Apps"},"apps.terminal":{"parent":"apps","label":"Terminal","app_launch_id":"app:0123456789abcdef0123456789abcdef","icon":"utilities-terminal"}}"#,
    )
    .unwrap();
    let menu = catalog(&source);
    let row = menu.iter().find(|row| row.label == "Terminal").unwrap();
    assert_eq!(row.parent_id.as_deref(), Some("omarchy:apps"));
    assert_eq!(
        row.action
            .as_ref()
            .and_then(|action| action.target.as_deref()),
        Some("apps.terminal")
    );
}

#[test]
fn full_application_catalog_preserves_the_configured_terminal_agent() {
    let apps: Vec<_> = (0..MAX_PROVIDER_ROWS)
        .map(|index| apps::AppEntry {
            launch_id: format!("app:{index:032x}"),
            desktop_id: format!("app-{index}.desktop"),
            label: format!("App {index}"),
            icon: String::new(),
        })
        .collect();
    let without_agent = providers::app_provider_rows("apps", apps.clone(), None);
    assert_eq!(without_agent.len(), MAX_PROVIDER_ROWS);
    let rows = providers::app_provider_rows(
        "apps",
        apps,
        Some(agent::AgentEntry {
            launch_id: "agent:grok".into(),
            label: "Grok".into(),
        }),
    );
    assert_eq!(rows.len(), MAX_PROVIDER_ROWS);
    assert_eq!(rows[0].app_launch_id.as_deref(), Some("agent:grok"));
    assert_eq!(rows[1].label, "App 0");
    assert_eq!(
        rows.last().unwrap().label,
        format!("App {}", MAX_PROVIDER_ROWS - 2)
    );
}

#[test]
fn configured_agent_is_a_launch_row_separate_from_the_setup_selector() {
    let mut source = parse_jsonc(
        r#"{
            "apps":{"label":"Apps"},
            "setup":{"label":"Setup"},
            "setup.grok":{"parent":"setup","label":"Grok","action":"omarchy-default-agent grok"}
        }"#,
    )
    .unwrap();
    // Providers append their opaque launch identities after parsing metadata.
    source.insert(
        "apps.app.agent:grok".into(),
        serde_json::json!({
            "parent":"apps", "label":"Grok", "app_launch_id":"agent:grok"
        }),
    );
    let menu = catalog(&source);
    let app = menu
        .iter()
        .find(|row| row.parent_id.as_deref() == Some("omarchy:apps"))
        .unwrap();
    assert_eq!(
        app.action.as_ref().unwrap().target.as_deref(),
        Some("apps.app.agent:grok")
    );
    assert_eq!(
        app_launch_id_in_visible_path(&source, "apps.app.agent:grok", |_| {}),
        Some("agent:grok".into())
    );
    assert!(app_launch_id_in_visible_path(&source, "setup.grok", |_| {}).is_none());
}

#[test]
fn installed_app_validation_evaluates_only_its_own_live_path() {
    let data = parse_jsonc(r#"{
        "apps": {"label":"Apps"},
        "apps.group": {"label":"Group", "parent":"apps"},
        "apps.group.app": {"parent":"apps.group", "app_launch_id":"app:0123456789abcdef0123456789abcdef"},
        "unrelated": {"when":"false", "provider":"fonts"}
    }"#).unwrap();
    let selected = app_launch_id_in_visible_path(&data, "apps.group.app", |path| {
        assert_eq!(path.len(), 3);
        assert!(!path.contains_key("unrelated"));
    });
    assert_eq!(
        selected.as_deref(),
        Some("app:0123456789abcdef0123456789abcdef")
    );
    // Re-evaluating a now-hidden ancestor must reject the same stale row.
    assert!(
        app_launch_id_in_visible_path(&data, "apps.group.app", |path| {
            path["apps"]["_visible"] = Value::Bool(false);
        })
        .is_none()
    );
    assert!(
        app_launch_id_in_visible_path(&data, "unrelated", |_| panic!("not an app row")).is_none()
    );
}

#[test]
fn installed_app_paths_reject_missing_ancestors_cycles_and_excessive_depth() {
    for (data, id) in [
        (
            r#"{"app":{"parent":"missing","app_launch_id":"app:0123456789abcdef0123456789abcdef"}}"#,
            "app",
        ),
        (
            r#"{"app":{"parent":"group","app_launch_id":"app:0123456789abcdef0123456789abcdef"},"group":{"parent":"app"}}"#,
            "app",
        ),
    ] {
        assert!(
            app_launch_id_in_visible_path(&parse_jsonc(data).unwrap(), id, |_| panic!(
                "invalid path"
            ))
            .is_none()
        );
    }
    let mut data = Map::new();
    for index in 0..33 {
        data.insert(
            format!("node{index}"),
            serde_json::json!({"parent":format!("node{}", index+1)}),
        );
    }
    data["node0"]["app_launch_id"] = Value::String("app:0123456789abcdef0123456789abcdef".into());
    assert!(app_launch_id_in_visible_path(&data, "node0", |_| panic!("unbounded path")).is_none());
}

#[test]
fn theme_targets_cannot_escape_roots_or_become_options() {
    for invalid in ["", ".", "..", ".hidden", "-x", "a/b", "a b", "a;reboot"] {
        assert!(validate_theme_target(Some(invalid)).is_err());
    }
}
