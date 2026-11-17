//! The desktop snapshot: windows, workspaces, theme, shortcuts, lock state,
//! notifications and performance counters.

use super::*;

/// Runtime counters must not wait for compositor IPC, menus or icon loading.
/// This partial response is never a replacement for the client's desktop cache.
pub(super) fn performance_snapshot(
    runtime: Option<&crate::encoder_runtime::EncoderRuntime>,
) -> Result<DesktopCompanionSnapshot, String> {
    let report = runtime
        .map(crate::encoder_runtime::EncoderRuntime::snapshot)
        .or_else(crate::encoder_runtime::snapshot)
        .ok_or("encoder comparison is unavailable on this host")?;
    Ok(performance_response(report))
}

pub(super) fn performance_response(
    report: lumina_core::companion::StreamPerformanceSnapshot,
) -> DesktopCompanionSnapshot {
    DesktopCompanionSnapshot {
        catalog_revision: None,
        catalog_unchanged: false,
        menu_loading: false,
        stream_performance: Some(report),
        schema: 1,
        supported: true,
        message: None,
        theme: None,
        workspaces: Vec::new(),
        windows: Vec::new(),
        shortcuts: Vec::new(),
        keybinds: Vec::new(),
        virtual_display: None,
        locked: false,
        notifications: Vec::new(),
        notifications_available: false,
        menu: Vec::new(),
        operation: None,
        capabilities: Vec::new(),
        video_enabled: false,
        cursor_presentation: None,
        focused_preview: None,
        workspace_viewport: None,
        generation: 0,
        revision: 0,
    }
}

/// Immutable capture configuration, without compositor or menu IPC.
pub(super) fn cursor_presentation_response(mode: Option<&str>) -> DesktopCompanionSnapshot {
    DesktopCompanionSnapshot {
        schema: 1,
        supported: false,
        message: None,
        theme: None,
        workspaces: Vec::new(),
        windows: Vec::new(),
        shortcuts: Vec::new(),
        keybinds: Vec::new(),
        virtual_display: None,
        locked: false,
        notifications: Vec::new(),
        notifications_available: false,
        menu: Vec::new(),
        operation: None,
        capabilities: Vec::new(),
        video_enabled: false,
        cursor_presentation: mode.map(str::to_owned),
        focused_preview: None,
        workspace_viewport: None,
        generation: 0,
        revision: 0,
        stream_performance: None,
        catalog_revision: None,
        catalog_unchanged: false,
        menu_loading: false,
    }
}

pub(super) fn snapshot() -> Result<DesktopCompanionSnapshot, String> {
    #[cfg(target_os = "linux")]
    {
        snapshot_until(None)
    }
    #[cfg(not(target_os = "linux"))]
    {
        snapshot_authoritative()
    }
}

#[cfg(target_os = "linux")]
pub(super) fn snapshot_until(
    deadline: Option<std::time::Instant>,
) -> Result<DesktopCompanionSnapshot, String> {
    let mut sync = match deadline {
        Some(deadline) => desktop_sync()
            .try_lock_until(deadline)
            .ok_or("desktop snapshot deadline exceeded")?,
        None => desktop_sync().lock(),
    };
    for attempt in 0..MAX_RECONCILE_ATTEMPTS {
        // The subscription is established before the first query in the
        // authoritative assembly. Events seen after the query cause a
        // bounded retry; persistent churn becomes an explicit resync
        // error instead of an unbounded polling/backlog loop.
        sync.begin_snapshot();
        let mut snapshot = snapshot_authoritative_until(deadline)?;
        if sync.changed_during_snapshot() {
            if attempt + 1 < MAX_RECONCILE_ATTEMPTS {
                continue;
            }
            return Err("desktop state changed during snapshot; resync required".to_owned());
        }
        snapshot.generation = desktop_generation();
        snapshot.revision = sync.commit_fingerprint(snapshot_fingerprint(&snapshot));
        snapshot
            .project_catalog(None)
            .map_err(|error| error.to_string())?;
        return Ok(snapshot);
    }
    unreachable!("bounded snapshot reconciliation always returns")
}

pub(super) fn snapshot_fingerprint(snapshot: &DesktopCompanionSnapshot) -> u64 {
    let mut hash = 0xcbf29ce484222325u64;
    // Generation/revision are deliberately excluded: the fingerprint is the
    // desktop state that determines whether a new revision is warranted.
    if let Ok(bytes) = serde_json::to_vec(&(
        &snapshot.theme,
        &snapshot.workspaces,
        &snapshot.windows,
        &snapshot.shortcuts,
        &snapshot.menu,
        &snapshot.operation,
        &snapshot.capabilities,
        &snapshot.workspace_viewport,
    )) {
        for byte in bytes {
            hash ^= u64::from(byte);
            hash = hash.wrapping_mul(0x100000001b3);
        }
    }
    hash
}

pub(super) fn snapshot_authoritative() -> Result<DesktopCompanionSnapshot, String> {
    snapshot_authoritative_until(None)
}

fn snapshot_authoritative_until(
    deadline: Option<std::time::Instant>,
) -> Result<DesktopCompanionSnapshot, String> {
    #[cfg(target_os = "linux")]
    {
        let ipc_json = |command: &str| match deadline {
            Some(deadline) => ipc_json_until(command, deadline),
            None => ipc_json(command),
        };
        let workspaces = ipc_json("workspaces")?;
        let clients = ipc_json("clients")?;
        let active_workspace = ipc_json("activeworkspace").ok();
        let active_window = ipc_json("activewindow").ok();
        let binds = ipc_json("binds").unwrap_or(Value::Array(Vec::new()));
        // Reuse fresh reads within this one reconciled snapshot. Repeating
        // compositor roundtrips costs time and can disagree during hotplug.
        let version = ipc_json("version").ok();
        let monitors = ipc_json("monitors").ok();
        let active_id = active_workspace
            .as_ref()
            .and_then(|v| v.get("id"))
            .and_then(as_i32);
        let focused_address = active_window
            .as_ref()
            .and_then(|v| v.get("address"))
            .and_then(as_string);

        let mut capabilities = vec![
            "video_intent".to_owned(),
            "move_window_to_workspace".to_owned(),
            "conditional_window_move".to_owned(),
            "app_icons".to_owned(),
        ];
        #[cfg(target_os = "linux")]
        if Path::new("/usr/bin/grim").is_file() {
            capabilities.push("focused_preview".to_owned());
        }
        if version.as_ref().is_some_and(|version| {
            companion_remote::advertised(
                version,
                active_window.as_ref(),
                &clients,
                input_injection::InputInjector::remote_navigation_available(),
            )
        }) {
            capabilities.push("remote_navigation".to_owned());
            if Path::new("/usr/bin/wl-copy").is_file() {
                capabilities.push("paste_text".to_owned());
            }
        }
        if version
            .as_ref()
            .is_some_and(|version| companion_remote::uses_lua(version).is_some())
        {
            capabilities.push("reorder_window".to_owned());
            capabilities.push("resize_window".to_owned());
            capabilities.push("window_state".to_owned());
            capabilities.push("close_window".to_owned());
        }
        if Path::new("/usr/bin/omarchy-hyprland-workspace-layout-toggle").is_file()
            && Path::new("/usr/bin/omarchy-hyprland-window-minimize").is_file()
        {
            capabilities.extend(
                [
                    "workspace_layout",
                    "minimize_window",
                    "restore_window",
                    "move_floating_window",
                ]
                .map(str::to_owned),
            );
        }
        let mut asset_budget = MAX_ASSET_RESPONSE_BYTES;
        let windows = clients
            .as_array()
            .into_iter()
            .flatten()
            .take(MAX_ITEMS)
            .map(|window| {
                let geometry = companion_overview::window_geometry(window);
                let app_name = window
                    .get("class")
                    .and_then(as_string)
                    .map(|value| bounded_string(&value))
                    .unwrap_or_else(|| bounded_value_string(window, "initialClass"));
                let icon = companion_assets::window_icon(&app_name).and_then(|asset| {
                    let bytes = asset.data_base64.len();
                    (bytes <= asset_budget).then(|| {
                        asset_budget = asset_budget.saturating_sub(bytes);
                        asset
                    })
                });
                CompanionWindow {
                    address: bounded_value_string(window, "address"),
                    title: bounded_value_string(window, "title"),
                    app: app_name.clone(),
                    workspace_id: window
                        .get("workspace")
                        .and_then(|v| v.get("id"))
                        .and_then(as_i32)
                        .unwrap_or(-1),
                    focused: window.get("address").and_then(as_string).as_deref()
                        == focused_address.as_deref(),
                    x: geometry.map(|g| g.0),
                    y: geometry.map(|g| g.1),
                    width: geometry.map(|g| g.2),
                    height: geometry.map(|g| g.3),
                    floating: window
                        .get("floating")
                        .and_then(Value::as_bool)
                        .unwrap_or(false),
                    minimized: window
                        .get("workspace")
                        .and_then(|w| w.get("name"))
                        .and_then(Value::as_str)
                        == Some("special:minimized"),
                    restore_workspace: companion_workspaces::restore_workspace(window),
                    icon,
                }
            })
            .collect::<Vec<_>>();

        let workspaces = workspaces
            .as_array()
            .into_iter()
            .flatten()
            .take(MAX_ITEMS)
            .map(|workspace| {
                let id = workspace.get("id").and_then(as_i32).unwrap_or(-1);
                CompanionWorkspace {
                    id,
                    name: bounded_value_string(workspace, "name"),
                    active: active_id == Some(id),
                    monitor: workspace.get("monitor").and_then(as_string),
                    layout: companion_workspaces::layout(id, workspace),
                    visible: monitors
                        .as_ref()
                        .and_then(Value::as_array)
                        .is_some_and(|ms| {
                            ms.iter().any(|m| {
                                m.get("activeWorkspace")
                                    .and_then(|w| w.get("id"))
                                    .and_then(as_i32)
                                    == Some(id)
                            })
                        }),
                    windows: workspace
                        .get("windows")
                        .and_then(|v| v.as_u64())
                        .unwrap_or(0) as u32,
                }
            })
            .collect::<Vec<_>>();
        let mut workspaces = companion_workspaces::merge_declared_slots(
            workspaces,
            &companion_workspaces::declared_ids(),
            active_id,
        );
        for workspace in &mut workspaces {
            if workspace.monitor.is_none() {
                workspace.monitor = companion_workspaces::monitor_for(workspace.id);
            }
        }
        // An unreadable notification daemon is reported as provider-unavailable,
        // never as a silently quiet desktop (RVW-W).
        let (notifications, notifications_available) = match read_notifications(deadline) {
            Some(list) => (list, true),
            None => (Vec::new(), false),
        };

        let menu = companion_menu::build();
        Ok(DesktopCompanionSnapshot {
            catalog_revision: None,
            catalog_unchanged: false,
            menu_loading: menu.loading,
            stream_performance: crate::encoder_runtime::snapshot(),
            schema: 1,
            supported: true,
            message: None,
            theme: read_theme(),
            workspaces,
            workspace_viewport: monitors
                .as_ref()
                .and_then(|monitors| companion_viewport::from_monitors(monitors, active_id)),
            windows,
            shortcuts: semantic_shortcuts()
                .into_iter()
                .chain(parse_safe_shortcuts(&binds))
                .take(MAX_ITEMS)
                .collect(),
            keybinds: parse_keybinds(&binds),
            virtual_display: monitors.as_ref().and_then(find_virtual_display),
            locked: lock_screen_active(),
            notifications,
            notifications_available,
            menu: menu.rows,
            operation: companion_operation::current(),
            capabilities,
            video_enabled: false,
            cursor_presentation: None,
            focused_preview: Some(lumina_core::companion::CompanionPreview {
                status: "unsupported".into(),
                window_address: None,
                asset: None,
            }),
            generation: 0,
            revision: 0,
        })
    }
    #[cfg(not(target_os = "linux"))]
    {
        let _ = deadline;
        Err("Hyprland companion is only supported on Linux".to_owned())
    }
}

pub(super) fn read_theme() -> Option<CompanionTheme> {
    let mut candidates = Vec::new();
    if let Some(state) = std::env::var_os("XDG_STATE_HOME") {
        candidates.push(PathBuf::from(state).join("omarchy/current/theme/colors.toml"));
    } else if let Some(home) = std::env::var_os("HOME") {
        candidates.push(PathBuf::from(home).join(".local/state/omarchy/current/theme/colors.toml"));
    }
    if let Some(config) = std::env::var_os("XDG_CONFIG_HOME") {
        candidates.push(PathBuf::from(config).join("omarchy/current/theme/colors.toml"));
    } else if let Some(home) = std::env::var_os("HOME") {
        candidates.push(PathBuf::from(home).join(".config/omarchy/current/theme/colors.toml"));
    }
    candidates
        .into_iter()
        .find_map(|path| parse_theme_file(&path))
}

pub(super) fn parse_theme_file(path: &Path) -> Option<CompanionTheme> {
    let text = std::fs::read_to_string(path).ok()?;
    let get = |key: &str| {
        text.lines().find_map(|line| {
            let (left, right) = line.split_once('=')?;
            if left.trim() != key {
                return None;
            }
            Some(right.trim().trim_matches('"').trim_matches('\'').to_owned())
        })
    };
    Some(CompanionTheme {
        name: get("name")
            .or_else(|| {
                let name_path = path.parent()?.parent()?.join("theme.name");
                let name = std::fs::read_to_string(name_path).ok()?;
                let name = bounded_string(name.trim());
                (!name.is_empty()).then_some(name)
            })
            .or_else(|| theme_name_from_path(path))
            .unwrap_or_else(|| "Omarchy".to_owned()),
        background: get("background")
            .or_else(|| get("background_color"))
            .unwrap_or_default(),
        foreground: get("foreground")
            .or_else(|| get("foreground_color"))
            .unwrap_or_default(),
        accent: get("accent")
            .or_else(|| get("accent_color"))
            .unwrap_or_default(),
    })
}

pub(super) fn theme_name_from_path(path: &Path) -> Option<String> {
    let canonical = std::fs::canonicalize(path).ok()?;
    let slug = canonical.parent()?.file_name()?.to_str()?;
    if slug == "theme" || slug == "current" {
        return None;
    }
    Some(
        slug.split('-')
            .map(|part| {
                let mut chars = part.chars();
                chars
                    .next()
                    .map(|first| first.to_uppercase().collect::<String>() + chars.as_str())
                    .unwrap_or_default()
            })
            .collect::<Vec<_>>()
            .join(" "),
    )
}

pub(super) fn parse_safe_shortcuts(value: &Value) -> Vec<CompanionShortcut> {
    value
        .as_array()
        .into_iter()
        .flatten()
        .take(MAX_ITEMS)
        .filter_map(|bind| {
            let dispatcher = bind.get("dispatcher").and_then(as_string)?;
            if !matches!(
                dispatcher.as_str(),
                "workspace"
                    | "focusworkspaceoncurrentmonitor"
                    | "togglefloating"
                    | "fullscreen"
                    | "movefocus"
            ) {
                return None;
            }
            let key = bind.get("key").and_then(as_string).unwrap_or_default();
            let description = bind
                .get("description")
                .and_then(as_string)
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| dispatcher.clone());
            let modmask = bind.get("modmask").and_then(|v| v.as_i64()).unwrap_or(0);
            Some(CompanionShortcut {
                id: shortcut_id(bind),
                label: bounded_string(&description),
                shortcut: bounded_string(&format_modifiers(modmask, &key)),
            })
        })
        .collect()
}

pub(super) fn semantic_shortcuts() -> Vec<CompanionShortcut> {
    [
        ("focus_left", "Focus left"),
        ("focus_right", "Focus right"),
        ("focus_up", "Focus up"),
        ("focus_down", "Focus down"),
        ("workspace_next", "Next workspace"),
        ("workspace_previous", "Previous workspace"),
        ("fullscreen", "Toggle fullscreen"),
        ("floating", "Toggle floating"),
        ("scratchpad", "Toggle scratchpad"),
        ("menu", "Open Omarchy menu"),
        ("theme_menu", "Open theme menu"),
        ("system_menu", "Open system menu"),
    ]
    .into_iter()
    .map(|(id, label)| CompanionShortcut {
        id: format!("semantic:{id}"),
        label: label.to_owned(),
        // Empty means there is no verified physical shortcut hint. The phone
        // presents these as touch actions rather than inventing key mappings.
        shortcut: String::new(),
    })
    .collect()
}

/// Whether hyprlock is running for this user: the desktop behind it is not usable.
#[cfg(target_os = "linux")]
pub(super) fn lock_screen_active() -> bool {
    use std::os::unix::fs::MetadataExt;
    let Ok(uid) = std::fs::metadata("/proc/self").map(|m| m.uid()) else {
        return false;
    };
    std::fs::read_dir("/proc")
        .into_iter()
        .flatten()
        .flatten()
        .filter(|entry| {
            entry
                .file_name()
                .to_string_lossy()
                .bytes()
                .all(|b| b.is_ascii_digit())
        })
        .any(|entry| {
            entry.metadata().map(|m| m.uid() == uid).unwrap_or(false)
                && std::fs::read_to_string(entry.path().join("comm"))
                    .map(|c| c.trim() == "hyprlock")
                    .unwrap_or(false)
        })
}

/// Cap on the notification D-Bus reply we are willing to read: a daemon gone wild
/// must not balloon the companion snapshot.
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub(super) const MAX_NOTIFICATION_LIST_BYTES: usize = 1024 * 1024;

/// Read the current notification owner. Unsupported, failed or oversized
/// providers remain unavailable, rather than appearing to have an empty inbox.
#[cfg(target_os = "linux")]
fn read_notifications(
    deadline: Option<Instant>,
) -> Option<Vec<lumina_core::companion::CompanionNotification>> {
    use std::process::{Command, Stdio};

    match companion_notifications::current_provider(deadline)? {
        companion_notifications::Provider::Quickshell(pid) => {
            return companion_notifications::read_quickshell(pid, deadline);
        }
        companion_notifications::Provider::Mako => {}
    }

    let timeout = companion_notifications::notification_wait(deadline)?;
    // Mako's CLI changed from busctl JSON to human-readable text. The
    // underlying aa{sv} method is stable and does not depend on that formatting.
    let child = Command::new("busctl")
        .args([
            "--user",
            "--timeout=1",
            "--json=short",
            "call",
            "org.freedesktop.Notifications",
            "/fr/emersion/Mako",
            "fr.emersion.Mako",
            "ListNotifications",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .ok()?;
    let bytes = read_bounded_notification_output(child, timeout)?;
    let value = serde_json::from_slice::<Value>(&bytes).ok()?;
    mako_listing_notifications(&value)
}

/// Drain the bounded reply while the child runs. Waiting before reading can
/// fill the pipe and incorrectly report an available notification provider as
/// timed out. The sole stdout descriptor is nonblocking; every exit reaps the
/// child, and no reader thread survives a timeout or an oversized reply.
#[cfg(target_os = "linux")]
pub(super) fn read_bounded_notification_output(
    mut child: std::process::Child,
    timeout: std::time::Duration,
) -> Option<Vec<u8>> {
    use std::io::{ErrorKind, Read};
    use std::os::fd::AsRawFd;
    use std::time::{Duration, Instant};

    let result = (|| {
        let mut stdout = child.stdout.take()?;
        // SAFETY: stdout is this child's owned pipe descriptor, kept open by
        // `stdout` for both calls. These operations only change its I/O flags.
        let flags = unsafe { libc::fcntl(stdout.as_raw_fd(), libc::F_GETFL) };
        if flags < 0
            || unsafe { libc::fcntl(stdout.as_raw_fd(), libc::F_SETFL, flags | libc::O_NONBLOCK) }
                < 0
        {
            return None;
        }
        let deadline = Instant::now().checked_add(timeout)?;
        let mut bytes = Vec::new();
        let mut buffer = [0_u8; 8 * 1024];
        let mut eof = false;
        loop {
            while !eof {
                if Instant::now() >= deadline {
                    return None;
                }
                let limit = buffer
                    .len()
                    .min(MAX_NOTIFICATION_LIST_BYTES + 1 - bytes.len());
                match stdout.read(&mut buffer[..limit]) {
                    Ok(0) => eof = true,
                    Ok(count) => {
                        bytes.extend_from_slice(&buffer[..count]);
                        if bytes.len() > MAX_NOTIFICATION_LIST_BYTES {
                            return None;
                        }
                    }
                    Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                    Err(error) if error.kind() == ErrorKind::WouldBlock => break,
                    Err(_) => return None,
                }
            }
            if let Some(status) = child.try_wait().ok()? {
                if !status.success() {
                    return None;
                }
                if eof {
                    return Some(bytes);
                }
            }
            if Instant::now() >= deadline {
                return None;
            }
            std::thread::sleep(Duration::from_millis(2));
        }
    })();
    if result.is_none() {
        let _ = child.kill();
        let _ = child.wait();
    }
    result
}

/// Pure decision over a typed D-Bus reply: the notifications when the shape
/// is Mako's `aa{sv}` under `data`, or `None` when it
/// isn't, so the client sees the provider as
/// unavailable rather than silently empty.
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub(super) fn mako_listing_notifications(
    value: &Value,
) -> Option<Vec<lumina_core::companion::CompanionNotification>> {
    if value.get("type")?.as_str()? != "aa{sv}" {
        return None;
    }
    let outer = value.get("data")?.as_array()?;
    let [rows] = outer.as_slice() else {
        return None;
    };
    let rows = rows.as_array()?;
    if rows.is_empty() {
        return Some(Vec::new());
    }
    Some(parse_mako_notifications(value))
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub(super) fn parse_mako_notifications(
    value: &Value,
) -> Vec<lumina_core::companion::CompanionNotification> {
    fn field(item: &Value, key: &str) -> String {
        item.get(key)
            .and_then(|f| f.get("data"))
            .and_then(Value::as_str)
            .map(bounded_string)
            .unwrap_or_default()
    }
    value
        .get("data")
        .and_then(Value::as_array)
        .and_then(|outer| outer.first())
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(|item| {
            let id = item
                .get("id")
                .and_then(|f| f.get("data"))
                .and_then(Value::as_u64)?;
            Some(lumina_core::companion::CompanionNotification {
                id: u32::try_from(id).ok()?,
                app: field(item, "app-name"),
                summary: field(item, "summary"),
                body: field(item, "body"),
            })
        })
        .take(16)
        .collect()
}

/// Every keyboard binding in the default submap, as modifiers, key and description. The
/// client presses these as key chords; the host never dispatches from this list, so
/// `exec` binds stay behind the keyboard exactly as on the machine itself.
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub(super) fn parse_keybinds(value: &Value) -> Vec<lumina_core::companion::CompanionKeybind> {
    value
        .as_array()
        .into_iter()
        .flatten()
        .filter(|bind| {
            bind.get("submap")
                .and_then(as_string)
                .unwrap_or_default()
                .is_empty()
                && !bind.get("mouse").and_then(Value::as_bool).unwrap_or(false)
        })
        .filter_map(|bind| {
            let key = bind
                .get("key")
                .and_then(as_string)
                .filter(|k| !k.is_empty() && !k.starts_with("mouse"))?;
            let modmask = bind.get("modmask").and_then(|v| v.as_i64()).unwrap_or(0);
            let modifiers = [(64, "SUPER"), (4, "CTRL"), (8, "ALT"), (1, "SHIFT")]
                .iter()
                .filter(|(bit, _)| modmask & bit != 0)
                .map(|(_, name)| (*name).to_owned())
                .collect();
            let description = bind
                .get("description")
                .and_then(as_string)
                .filter(|d| !d.is_empty())
                .or_else(|| {
                    let dispatcher = bind.get("dispatcher").and_then(as_string)?;
                    let arg = bind.get("arg").and_then(as_string).unwrap_or_default();
                    Some(if arg.is_empty() {
                        dispatcher
                    } else {
                        format!("{dispatcher} {arg}")
                    })
                })?;
            Some(lumina_core::companion::CompanionKeybind {
                modifiers,
                key: bounded_string(&key),
                description: bounded_string(&description),
            })
        })
        .take(MAX_ITEMS)
        .collect()
}

pub(super) fn shortcut_id(bind: &Value) -> String {
    let mut hash = 0xcbf29ce484222325u64;
    for value in ["dispatcher", "arg", "key", "modmask", "submap"] {
        let encoded = bind.get(value).map(|v| v.to_string()).unwrap_or_default();
        for byte in value
            .as_bytes()
            .iter()
            .chain(b"=".iter())
            .chain(encoded.as_bytes())
        {
            hash ^= u64::from(*byte);
            hash = hash.wrapping_mul(0x100000001b3);
        }
        hash ^= u64::from(b'|');
        hash = hash.wrapping_mul(0x100000001b3);
    }
    format!("bind-{hash:016x}")
}

pub(super) fn format_modifiers(mask: i64, key: &str) -> String {
    let mut parts = Vec::new();
    if mask & 64 != 0 {
        parts.push("SUPER");
    }
    if mask & 8 != 0 {
        parts.push("ALT");
    }
    if mask & 4 != 0 {
        parts.push("CTRL");
    }
    if mask & 1 != 0 {
        parts.push("SHIFT");
    }
    parts.push(key);
    parts.join("+")
}

pub(super) fn bounded_value_string(value: &Value, key: &str) -> String {
    value
        .get(key)
        .and_then(as_string)
        .map(|text| bounded_string(&text))
        .unwrap_or_default()
}
pub(super) fn bounded_string(value: &str) -> String {
    value.chars().take(MAX_TEXT_CHARS).collect()
}
pub(super) fn as_string(value: &Value) -> Option<String> {
    value
        .as_str()
        .map(str::to_owned)
        .or_else(|| value.as_i64().map(|n| n.to_string()))
}
pub(super) fn as_i32(value: &Value) -> Option<i32> {
    value.as_i64().and_then(|n| i32::try_from(n).ok())
}
