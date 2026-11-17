//! The Hyprland and Omarchy actions behind each companion request.

use super::*;

#[cfg(target_os = "linux")]
pub(super) fn focused_preview(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let before = ipc_json("activewindow").ok();
    let address = before
        .as_ref()
        .and_then(|value| value.get("address"))
        .and_then(Value::as_str);
    if target != address {
        return Err("focused preview target is stale or unavailable".into());
    }
    let monitors = ipc_json("monitors").ok();
    let mut preview = companion_assets::focused_preview(before.as_ref(), monitors.as_ref());
    let after = ipc_json("activewindow").ok();
    if preview.status == "ready" && !companion_assets::same_window(before.as_ref(), after.as_ref())
    {
        preview.status = "empty".into();
        preview.asset = None;
    }
    let mut snapshot = snapshot()?;
    snapshot.focused_preview = Some(preview);
    Ok(snapshot)
}

#[cfg(not(target_os = "linux"))]
pub(super) fn focused_preview(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("focused preview is only supported on Linux".into())
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_workspace(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let target = parse_workspace_target(target)?;
    let workspaces = ipc_json("workspaces")?;
    if !companion_workspaces::is_declared_or_live(target, &workspaces) {
        return Err("workspace target is stale or unavailable".to_owned());
    }
    dispatch_workspace_command(target)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_workspace(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_focus_window(
    target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    let target = validate_target(target)?;
    let current = ipc_json("clients")?;
    let present = current.as_array().into_iter().flatten().any(|window| {
        window.get("address").and_then(as_string).as_deref() == Some(target.as_str())
    });
    if !present {
        return Err("window target is stale or unavailable".to_owned());
    }
    dispatch_focus_window_command(&target)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_focus_window(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_move_window(
    target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    let target = companion_overview::MoveWindowTarget::parse(target)?;
    // Never act on the phone's cached overview without rechecking live state.
    let clients = ipc_json("clients")?;
    let mut workspaces = ipc_json("workspaces")?;
    // The bar advertises empty slots before Hyprland creates them.
    if let Some(items) = workspaces.as_array_mut() {
        for id in companion_workspaces::declared_ids() {
            if !items
                .iter()
                .any(|item| item.get("id").and_then(as_i32) == Some(id))
            {
                items.push(serde_json::json!({ "id": id }));
            }
        }
    }
    target.validate_current(&clients, &workspaces)?;
    let (legacy, lua) = target.commands();
    dispatch_legacy_or_lua(&legacy, &lua)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_move_window(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_reorder_window(
    target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    let target = companion_overview::ReorderWindowTarget::parse(target)?;
    let clients = ipc_json("clients")?;
    let active_workspace = ipc_json("activeworkspace")?;
    // Re-read both addresses and the active workspace immediately before the
    // compositor operation; the phone's overview is only a rendering hint.
    target.validate_current(&clients, &active_workspace)?;
    dispatch_focus_window_command(target.source())?;
    let (legacy, lua) = target.commands();
    dispatch_legacy_or_lua(&legacy, &lua)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_reorder_window(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_resize_window(
    target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    let target = companion_overview::ResizeWindowTarget::parse(target)?;
    let clients = ipc_json("clients")?;
    let active_workspace = ipc_json("activeworkspace")?;
    target.validate_current(&clients, &active_workspace)?;
    let (legacy, lua) = target.commands();
    dispatch_legacy_or_lua(&legacy, &lua)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_resize_window(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_window_state(
    target: Option<&str>,
    state: &str,
) -> Result<DesktopCompanionSnapshot, String> {
    let clients = ipc_json("clients")?;
    let active_workspace = ipc_json("activeworkspace")?;
    let address = companion_overview::validate_current_window(target, &clients, &active_workspace)?;
    dispatch_focus_window_command(&address)?;
    let (legacy, lua) = match state {
        "fullscreen" => (
            "dispatch fullscreen".to_owned(),
            lua_window_fullscreen_command(&address),
        ),
        "floating" => (
            "dispatch togglefloating".to_owned(),
            lua_window_floating_command(&address),
        ),
        // The address is the one just validated against the live client list.
        "close" => (
            format!("dispatch closewindow address:{address}"),
            format!(r##"dispatch hl.dsp.window.close({{ window = "address:{address}" }})"##),
        ),
        _ => return Err("unsupported window state action".to_owned()),
    };
    dispatch_legacy_or_lua(&legacy, &lua)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_window_state(
    _target: Option<&str>,
    _state: &str,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_paste_text(
    target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    let text = companion_text::validate(target)?;
    let version = ipc_json("version")?;
    let active = ipc_json("activewindow")?;
    let clients = ipc_json("clients")?;
    if !companion_remote::available(&version, Some(&active), &clients) {
        return Err(
            "Paste requires a focused native Wayland app and supported Hyprland version".into(),
        );
    }
    let lua = companion_remote::uses_lua(&version).ok_or("Paste is unavailable")?;
    companion_text::copy(text)?;
    ipc_command(companion_text::command(lua))?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_paste_text(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Wayland clipboard paste is only available on Linux".into())
}

/// The live focused-window address, when the compositor answers. Feeds the
/// target-bound paste check in [`handle_sync`].
#[cfg(target_os = "linux")]
pub(super) fn current_focused_window_address() -> Option<String> {
    ipc_json("activewindow")
        .ok()
        .and_then(|value| value.get("address").and_then(as_string))
}

/// The typed stale-destination refusal for a target-bound paste whose
/// expected destination no longer matches the live focus, or `None` when the
/// paste may proceed (or carried no destination binding at all). [current]
/// is the live focused-window address; `None` means the compositor could not
/// confirm any focus, which is itself an unconfirmable destination.
pub(super) fn paste_destination_refusal(
    request: &CompanionRequest,
    current: Option<&str>,
    generation: u64,
) -> Option<CompanionResponse> {
    let expected = request.action.expected_target.as_deref()?;
    validate_paste_destination(
        expected,
        request.action.expected_target_generation,
        current,
        generation,
    )
    .err()
    .map(|stale| {
        CompanionResponse::stale_destination(
            request.request_id.clone(),
            stale.current_target,
            stale.current_generation,
        )
    })
}

/// The non-Linux host cannot confirm any focus; target-bound pastes are
/// unavailable there anyway and authorize refuses them first.
#[cfg(not(target_os = "linux"))]
pub(super) fn current_focused_window_address() -> Option<String> {
    None
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_remote_key(
    target: Option<&str>,
    input: &mut InputInjector,
) -> Result<DesktopCompanionSnapshot, String> {
    // Validate the complete input vocabulary before any compositor access.
    companion_remote::key_name(target)?;
    let version = ipc_json("version")?;
    let active = ipc_json("activewindow")?;
    let clients = ipc_json("clients")?;
    if companion_remote::available(&version, Some(&active), &clients) {
        let lua = companion_remote::uses_lua(&version).ok_or("remote navigation is unavailable")?;
        ipc_command(&companion_remote::command(target, lua)?)?;
    } else {
        if !input_injection::InputInjector::remote_navigation_available() {
            return Err(
                "remote navigation requires a focused native Wayland app or acknowledged Linux uinput readiness".to_owned(),
            );
        }
        let key = target.ok_or_else(|| "unsupported remote navigation key".to_owned())?;
        match input.inject_remote_navigation_key(key) {
            InputStatus::Accepted => {}
            status => {
                return Err(status
                    .user_message()
                    .unwrap_or("remote navigation input was not acknowledged")
                    .to_owned());
            }
        }
    }
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_remote_key(
    target: Option<&str>,
    _input: &mut InputInjector,
) -> Result<DesktopCompanionSnapshot, String> {
    companion_remote::key_name(target)?;
    Err("Hyprland remote navigation is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_shortcut(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let target = target.ok_or_else(|| "action target is required".to_owned())?;
    if let Some(semantic) = target.strip_prefix("semantic:") {
        return dispatch_semantic(semantic);
    }
    if !target.starts_with("bind-") || target.len() > 32 {
        return Err("invalid shortcut target".to_owned());
    }
    let binds = ipc_json("binds")?;
    let bind = binds
        .as_array()
        .into_iter()
        .flatten()
        .take(MAX_ITEMS)
        .find(|bind| shortcut_id(bind) == target)
        .ok_or_else(|| "shortcut target is stale or unavailable".to_owned())?;
    let dispatcher = bind
        .get("dispatcher")
        .and_then(as_string)
        .ok_or_else(|| "shortcut dispatcher is unavailable".to_owned())?;
    let argument = bind.get("arg").and_then(as_string).unwrap_or_default();
    dispatch_safe_bind(dispatcher.as_str(), &argument)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_shortcut(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_semantic(action: &str) -> Result<DesktopCompanionSnapshot, String> {
    match action {
        "focus_left" | "focus_right" | "focus_up" | "focus_down" => {
            let direction =
                focus_direction(action).ok_or_else(|| "unsupported focus action".to_owned())?;
            dispatch_focus_direction(direction)?;
        }
        "workspace_next" | "workspace_previous" => {
            let current = ipc_json("activeworkspace")?;
            let workspaces = ipc_json("workspaces")?;
            let active_id = current
                .get("id")
                .and_then(as_i32)
                .ok_or_else(|| "active workspace unavailable".to_owned())?;
            let monitor = current.get("monitor").and_then(Value::as_str);
            let mut ids = companion_workspaces::merge_declared_slots(
                Vec::new(),
                &companion_workspaces::declared_ids(),
                Some(active_id),
            )
            .into_iter()
            .map(|w| w.id)
            .filter(|id| (*id - 1) / 10 == (active_id - 1) / 10)
            .collect::<Vec<_>>();
            ids.extend(
                workspaces
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter(|w| {
                        monitor.is_none() || w.get("monitor").and_then(Value::as_str) == monitor
                    })
                    .filter_map(|w| w.get("id").and_then(as_i32))
                    .filter(|id| *id > 0),
            );
            ids.sort_unstable();
            ids.dedup();
            let index = ids
                .iter()
                .position(|id| *id == active_id)
                .ok_or_else(|| "active workspace is unavailable".to_owned())?;
            let next = if action == "workspace_next" {
                ids.get(index + 1)
            } else {
                index.checked_sub(1).and_then(|i| ids.get(i))
            }
            .ok_or_else(|| "no adjacent workspace".to_owned())?;
            dispatch_workspace_command(*next)?;
        }
        "fullscreen" | "floating" => {
            ensure_focused_window()?;
            if action == "fullscreen" {
                dispatch_legacy_or_lua(
                    "dispatch fullscreen",
                    r#"dispatch hl.dsp.window.fullscreen({ action = "toggle" })"#,
                )?;
            } else {
                dispatch_legacy_or_lua(
                    "dispatch togglefloating",
                    r#"dispatch hl.dsp.window.float({ action = "toggle" })"#,
                )?;
            }
        }
        "menu" => run_omarchy_action(&[])?,
        "theme_menu" => {
            run_omarchy_action(&["menu", "summon", companion_menu::theme_menu_route()])?
        }
        "system_menu" => run_omarchy_action(&["menu", "toggle", "system"])?,
        "scratchpad" => dispatch_scratchpad()?,
        _ => return Err("unsupported semantic action".to_owned()),
    }
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_semantic(_action: &str) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_theme(
    target: Option<&str>,
    action_id: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    let theme = companion_menu::validate_theme_target(target)?;
    if !companion_menu::theme_is_installed(&theme) {
        return Err("theme target is stale or unavailable".to_owned());
    }
    companion_operation::start_fixed(
        "/usr/bin/omarchy-theme-set",
        &[theme.as_str()],
        "Theme",
        action_id,
    )?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_theme(
    _target: Option<&str>,
    _action_id: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_menu_action(
    target: Option<&str>,
    action_id: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    let target = target.ok_or_else(|| "menu action target is required".to_owned())?;
    if let Some(launch) = companion_menu::menu_app_launch_target(target) {
        match launch {
            companion_menu::AppLaunchTarget::DefaultAgent => {
                let home = std::env::var("HOME")
                    .map_err(|_| "home directory is unavailable".to_owned())?;
                if !std::path::Path::new(&home).is_absolute() {
                    return Err("home directory is invalid".to_owned());
                }
                // The sharing service runs in its identity directory. Start
                // from home so Omarchy chooses the normal agent work folder.
                companion_operation::start_fixed(
                    "/usr/bin/env",
                    &["--chdir", &home, "--", companion_menu::AGENT_LAUNCHER],
                    "Launch app",
                    action_id,
                )?;
            }
            companion_menu::AppLaunchTarget::Desktop(desktop_id) => {
                // Fresh host desktop ID, never a client-supplied shell command.
                let desktop_file = format!("{desktop_id}.desktop");
                companion_operation::start_fixed(
                    "uwsm-app",
                    &["--", "gtk-launch", desktop_file.as_str()],
                    "Launch app",
                    action_id,
                )?;
            }
        }
        return snapshot();
    }
    let command = companion_menu::menu_action_command(target)
        .ok_or_else(|| "menu action is unsupported or stale".to_owned())?;
    companion_operation::start_fixed(
        "/usr/bin/bash",
        &["-c", &command],
        "Omarchy menu",
        action_id,
    )?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_menu_action(
    _target: Option<&str>,
    _action_id: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(super) fn ensure_focused_window() -> Result<(), String> {
    let active = ipc_json("activewindow")?;
    let address = active
        .get("address")
        .and_then(as_string)
        .ok_or_else(|| "focused window unavailable".to_owned())?;
    let clients = ipc_json("clients")?;
    if clients.as_array().into_iter().flatten().any(|window| {
        window.get("address").and_then(as_string).as_deref() == Some(address.as_str())
    }) {
        Ok(())
    } else {
        Err("focused window is stale or unavailable".to_owned())
    }
}

#[cfg(target_os = "linux")]
pub(super) fn hyprland_lua_dispatch() -> Result<bool, String> {
    let version = ipc_json("version")?;
    let raw = version
        .get("version")
        .and_then(as_string)
        .ok_or_else(|| "Hyprland version unavailable".to_owned())?;
    let mut parts = raw.trim_start_matches('v').split('.');
    let major = parts
        .next()
        .ok_or_else(|| "Hyprland version is malformed".to_owned())?
        .parse::<u32>()
        .map_err(|_| "Hyprland version is malformed".to_owned())?;
    let minor = parts
        .next()
        .ok_or_else(|| "Hyprland version is malformed".to_owned())?
        .parse::<u32>()
        .map_err(|_| "Hyprland version is malformed".to_owned())?;
    Ok(major > 0 || minor >= 55)
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_legacy_or_lua(legacy: &str, lua: &str) -> Result<(), String> {
    let command = if hyprland_lua_dispatch()? {
        lua
    } else {
        legacy
    };
    let _ = ipc_command(command)?;
    Ok(())
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_workspace_command(id: i32) -> Result<(), String> {
    let lua = lua_workspace_command(id);
    dispatch_legacy_or_lua(&format!("dispatch workspace {id}"), &lua)
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_focus_window_command(address: &str) -> Result<(), String> {
    let lua = lua_focus_window_command(address);
    dispatch_legacy_or_lua(&format!("dispatch focuswindow address:{address}"), &lua)
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_focus_direction(direction: &str) -> Result<(), String> {
    let lua = lua_focus_direction_command(direction);
    dispatch_legacy_or_lua(&format!("dispatch movefocus {direction}"), &lua)
}

#[cfg(target_os = "linux")]
pub(super) fn lua_workspace_command(id: i32) -> String {
    format!(r##"dispatch hl.dsp.focus({{ workspace = "{id}" }})"##)
}

#[cfg(target_os = "linux")]
pub(super) fn lua_focus_window_command(address: &str) -> String {
    format!(r##"dispatch hl.dsp.focus({{ window = "address:{address}" }})"##)
}

#[cfg(target_os = "linux")]
pub(super) fn lua_focus_direction_command(direction: &str) -> String {
    format!(r##"dispatch hl.dsp.focus({{ direction = "{direction}" }})"##)
}

#[cfg(target_os = "linux")]
pub(super) fn lua_window_fullscreen_command(address: &str) -> String {
    format!(
        r##"dispatch hl.dsp.window.fullscreen({{ window = "address:{address}", action = "toggle" }})"##
    )
}

#[cfg(target_os = "linux")]
pub(super) fn lua_window_floating_command(address: &str) -> String {
    format!(
        r##"dispatch hl.dsp.window.float({{ window = "address:{address}", action = "toggle" }})"##
    )
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_safe_bind(dispatcher: &str, argument: &str) -> Result<(), String> {
    match dispatcher {
        "workspace" => {
            let id = argument
                .parse::<i32>()
                .map_err(|_| "shortcut workspace is not an integer".to_owned())?;
            dispatch_workspace_command(id)
        }
        "focusworkspaceoncurrentmonitor" => {
            let id = argument
                .parse::<i32>()
                .map_err(|_| "shortcut workspace is not an integer".to_owned())?;
            let lua = format!(
                r##"dispatch hl.dsp.focus({{ workspace = "{id}", on_current_monitor = true }})"##
            );
            dispatch_legacy_or_lua(
                &format!("dispatch focusworkspaceoncurrentmonitor {id}"),
                &lua,
            )
        }
        "togglefloating" if argument.is_empty() => dispatch_legacy_or_lua(
            "dispatch togglefloating",
            r##"dispatch hl.dsp.window.float({ action = "toggle" })"##,
        ),
        "fullscreen" if argument.is_empty() => dispatch_legacy_or_lua(
            "dispatch fullscreen",
            r##"dispatch hl.dsp.window.fullscreen({ action = "toggle" })"##,
        ),
        "movefocus" if matches!(argument, "l" | "r" | "u" | "d") => {
            dispatch_focus_direction(argument)
        }
        _ => Err("shortcut is not an allowed semantic action".to_owned()),
    }
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_scratchpad() -> Result<(), String> {
    // Keep the scratchpad semantic and fixed: the phone cannot supply a
    // workspace name or command. Hyprland owns the special-workspace toggle.
    let _ = ipc_command("dispatch togglespecialworkspace magic")?;
    Ok(())
}

#[cfg(target_os = "linux")]
pub(super) fn run_omarchy_action(args: &[&str]) -> Result<(), String> {
    run_fixed_command("omarchy", args)
}

#[cfg(target_os = "linux")]
pub(super) fn run_fixed_command(program: &str, args: &[&str]) -> Result<(), String> {
    use std::process::{Command, Stdio};
    let mut child = Command::new(program)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .map_err(|error| format!("Omarchy command unavailable: {error}"))?;
    // Menu commands may intentionally remain alive until the user dismisses
    // them. Reap in a detached waiter and report a fixed-command failure.
    std::thread::spawn(move || match child.wait() {
        Ok(status) if !status.success() => {
            tracing::warn!("fixed Omarchy companion command failed: {status}")
        }
        Err(error) => tracing::warn!("fixed Omarchy companion command wait failed: {error}"),
        Ok(_) => {}
    });
    Ok(())
}

#[cfg(target_os = "linux")]
pub(super) fn parse_workspace_target(target: Option<&str>) -> Result<i32, String> {
    target
        .ok_or_else(|| "action target is required".to_owned())?
        .parse::<i32>()
        .map_err(|_| "workspace target must be an integer".to_owned())
}

pub(super) fn focus_direction(action: &str) -> Option<&'static str> {
    match action {
        "focus_left" => Some("l"),
        "focus_right" => Some("r"),
        "focus_up" => Some("u"),
        "focus_down" => Some("d"),
        _ => None,
    }
}

/// Name of the headless output Lumina creates for the client's screen.
pub(super) const VIRTUAL_DISPLAY: &str = "LUMINA-1";

/// A client screen: `WIDTHxHEIGHT@SCALE` with sane bounds and a quarter-step scale.
#[derive(Debug, Clone, Copy, PartialEq)]
pub(super) struct DisplayTarget {
    pub(super) width: u32,
    pub(super) height: u32,
    pub(super) scale: f32,
}

pub(super) fn parse_display_target(target: &str) -> Result<DisplayTarget, String> {
    let (size, scale) = target.split_once('@').unwrap_or((target, "1"));
    let (w, h) = size
        .split_once('x')
        .ok_or_else(|| "display size must be WIDTHxHEIGHT".to_owned())?;
    let width: u32 = w
        .parse()
        .map_err(|_| "display width is not a number".to_owned())?;
    let height: u32 = h
        .parse()
        .map_err(|_| "display height is not a number".to_owned())?;
    let scale: f32 = scale
        .parse()
        .map_err(|_| "display scale is not a number".to_owned())?;
    if !(320..=7680).contains(&width) || !(320..=7680).contains(&height) {
        return Err("display size is out of range".to_owned());
    }
    if !(1.0..=3.0).contains(&scale) {
        return Err("display scale is out of range".to_owned());
    }
    // Hyprland needs scales that divide the size cleanly; quarter steps are safe.
    let scale = (scale * 4.0).round() / 4.0;
    Ok(DisplayTarget {
        width,
        height,
        scale,
    })
}

/// IPC commands that create (when missing) and size the client output.
/// Classic IPC only: `run_ipc_commands` refuses these on Lua-configured
/// Hyprland (a documented limitation in docs/omarchy-host.md).
pub(super) fn virtual_display_commands(target: DisplayTarget, exists: bool) -> Vec<String> {
    let mut commands = Vec::new();
    if !exists {
        commands.push(format!("output create headless {VIRTUAL_DISPLAY}"));
    }
    commands.push(format!(
        "keyword monitor {VIRTUAL_DISPLAY},{}x{}@60,auto,{}",
        target.width, target.height, target.scale
    ));
    commands
}

/// IPC commands that put one window alone and full on the client output.
pub(super) fn app_mode_commands(address: &str) -> Vec<String> {
    vec![
        format!("dispatch focuswindow address:{address}"),
        format!("dispatch movewindow mon:{VIRTUAL_DISPLAY}"),
        // "fullscreen 0" clears fullscreen explicitly on current Hyprland; the
        // app-mode action routes through this generic dispatcher string, and on
        // legacy builds without the argument it degrades to a toggle (RVW-H).
        // Either way the window is alone on the client output.
        "dispatch fullscreen 0".to_owned(),
    ]
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub(super) fn find_virtual_display(
    monitors: &Value,
) -> Option<lumina_core::companion::CompanionVirtualDisplay> {
    monitors.as_array()?.iter().find_map(|monitor| {
        if monitor.get("name").and_then(Value::as_str)? != VIRTUAL_DISPLAY {
            return None;
        }
        let scale = monitor.get("scale").and_then(Value::as_f64).unwrap_or(1.0);
        Some(lumina_core::companion::CompanionVirtualDisplay {
            name: VIRTUAL_DISPLAY.to_owned(),
            width: u32::try_from(monitor.get("width").and_then(Value::as_u64)?).ok()?,
            height: u32::try_from(monitor.get("height").and_then(Value::as_u64)?).ok()?,
            scale_percent: (scale * 100.0).round() as u32,
        })
    })
}

#[cfg(target_os = "linux")]
pub(super) fn run_ipc_commands(commands: &[String]) -> Result<(), String> {
    if hyprland_lua_dispatch()? {
        return Err(
            "this Hyprland setup doesn't support creating a screen for this device yet".to_owned(),
        );
    }
    for command in commands {
        ipc_command(command)?;
    }
    Ok(())
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_virtual_display(
    target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    let target =
        parse_display_target(target.ok_or_else(|| "display size is required".to_owned())?)?;
    let exists = find_virtual_display(&ipc_json("monitors")?).is_some();
    run_ipc_commands(&virtual_display_commands(target, exists))?;
    snapshot()
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_virtual_display_off() -> Result<DesktopCompanionSnapshot, String> {
    if find_virtual_display(&ipc_json("monitors")?).is_some() {
        run_ipc_commands(&[format!("output remove {VIRTUAL_DISPLAY}")])?;
    }
    snapshot()
}

/// `app_mode` targets are `ADDRESS` or `ADDRESS WIDTHxHEIGHT@SCALE`; with a size, the
/// client screen is created first when it doesn't exist yet.
pub(super) fn parse_app_mode_target(target: &str) -> Result<(&str, Option<DisplayTarget>), String> {
    match target.split_once(' ') {
        Some((address, size)) => Ok((address, Some(parse_display_target(size)?))),
        None => Ok((target, None)),
    }
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_app_mode(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let (address, size) =
        parse_app_mode_target(target.ok_or_else(|| "action target is required".to_owned())?)?;
    let address = validate_target(Some(address))?;
    let clients = ipc_json("clients")?;
    let present = clients.as_array().into_iter().flatten().any(|window| {
        window.get("address").and_then(as_string).as_deref() == Some(address.as_str())
    });
    if !present {
        return Err("window target is stale or unavailable".to_owned());
    }
    let mut commands = Vec::new();
    if find_virtual_display(&ipc_json("monitors")?).is_none() {
        let size = size.ok_or_else(|| "create a screen for this device first".to_owned())?;
        commands.extend(virtual_display_commands(size, false));
    }
    commands.extend(app_mode_commands(&address));
    run_ipc_commands(&commands)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_virtual_display(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_virtual_display_off() -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_app_mode(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

/// Fixed Omarchy helpers retain persistence, dock refresh and titlebar semantics.
#[cfg(target_os = "linux")]
fn run_desktop_helper(program: &str, args: &[&str]) -> Result<(), String> {
    run_desktop_helper_until(program, args, Instant::now() + Duration::from_secs(5))
}

#[cfg(target_os = "linux")]
fn run_desktop_helper_until(program: &str, args: &[&str], deadline: Instant) -> Result<(), String> {
    use std::process::{Command, Stdio};
    if Instant::now() >= deadline {
        return Err("desktop helper deadline exceeded".into());
    }
    let mut child = Command::new(program)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .map_err(|e| e.to_string())?;
    loop {
        match child.try_wait() {
            Ok(Some(status)) => {
                return if status.success() {
                    Ok(())
                } else {
                    Err("desktop helper failed".into())
                };
            }
            Ok(None) if Instant::now() < deadline => std::thread::sleep(
                deadline
                    .saturating_duration_since(Instant::now())
                    .min(Duration::from_millis(10)),
            ),
            _ => {
                let _ = child.kill();
                let _ = child.wait();
                return Err("desktop helper timed out".into());
            }
        }
    }
}

#[cfg(not(target_os = "linux"))]
pub(super) fn dispatch_desktop_mode(
    _kind: CompanionActionKind,
    _raw: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Omarchy desktop controls require Linux".into())
}
#[cfg(target_os = "linux")]
fn omarchy_titlebars_loaded(deadline: Instant) -> bool {
    ipc_json_until("plugin list", deadline)
        .ok()
        .and_then(|value| value.as_array().cloned())
        .is_some_and(|plugins| {
            plugins
                .iter()
                .any(|plugin| plugin.get("name").and_then(Value::as_str) == Some("hyprbars"))
        })
}

#[cfg(target_os = "linux")]
fn workspace_mode_observed(id: i32, mode: &str, deadline: Instant) -> bool {
    let Ok(clients) = ipc_json_until("clients", deadline) else {
        return false;
    };
    let Some(clients) = clients.as_array() else {
        return false;
    };
    let windows_match = clients
        .iter()
        .filter(|window| {
            window
                .get("workspace")
                .and_then(|workspace| workspace.get("id"))
                .and_then(as_i32)
                == Some(id)
                && window.get("mapped").and_then(Value::as_bool) != Some(false)
                && window
                    .get("fullscreen")
                    .and_then(Value::as_u64)
                    .unwrap_or(0)
                    == 0
        })
        .all(|window| {
            let tagged = window
                .get("tags")
                .and_then(Value::as_array)
                .is_some_and(|tags| {
                    tags.iter().any(|tag| {
                        matches!(
                            tag.as_str(),
                            Some("omarchy-floating-workspace" | "omarchy-floating-workspace*")
                        )
                    })
                });
            if mode == "floating" {
                tagged && window.get("floating").and_then(Value::as_bool) == Some(true)
            } else {
                !tagged
            }
        });
    if mode == "floating" {
        // Empty workspaces have no windows to inspect. Configuration and the
        // titlebar plugin are still checked by the caller.
        return windows_match;
    }
    windows_match
        && ipc_json_until("workspaces", deadline)
            .ok()
            .and_then(|value| {
                value
                    .as_array()?
                    .iter()
                    .find(|workspace| workspace.get("id").and_then(as_i32) == Some(id))
                    .map(|workspace| {
                        workspace.get("tiledLayout").and_then(Value::as_str) == Some(mode)
                    })
            })
            == Some(true)
}

#[cfg(target_os = "linux")]
pub(super) fn dispatch_desktop_mode(
    kind: CompanionActionKind,
    raw: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    let raw = raw.ok_or("desktop target is required")?;
    if kind == CompanionActionKind::WorkspaceLayout {
        // Leave time for the snapshot and the reply within the viewer's five-second wait.
        let deadline = Instant::now() + Duration::from_secs(4);
        let action_deadline = deadline - Duration::from_millis(900);
        let (id, mode) = companion_workspaces::parse_layout_target(raw)?;
        let current = ipc_json_until("activeworkspace", action_deadline)?;
        if current.get("id").and_then(as_i32) != Some(id) {
            return Err("layout workspace is no longer focused".into());
        }
        // Target the stable workspace ID even if focus changes during the request.
        let expression = format!(r#"o.workspace_mode({{ workspace = "{id}", mode = "{mode}" }})"#);
        run_desktop_helper_until("hyprctl", &["eval", &expression], action_deadline)?;

        let mut issues = Vec::new();
        if companion_workspaces::save_layout(id, mode).is_err() {
            issues.push("the workspace mode could not be saved");
        }
        if mode == "floating" && !omarchy_titlebars_loaded(action_deadline) {
            if run_desktop_helper_until("hyprctl", &["reload"], action_deadline).is_err() {
                issues.push("Hyprland could not reload its configuration");
            }
            let titlebar_deadline =
                action_deadline.min(Instant::now() + Duration::from_millis(750));
            while !omarchy_titlebars_loaded(titlebar_deadline) {
                if Instant::now() >= titlebar_deadline {
                    issues.push("floating title bars did not load");
                    break;
                }
                std::thread::sleep(
                    titlebar_deadline
                        .saturating_duration_since(Instant::now())
                        .min(Duration::from_millis(50)),
                );
            }
        }
        if run_desktop_helper_until(
            "omarchy-shell",
            &["-q", "omarchy.workspaces", "refresh"],
            action_deadline,
        )
        .is_err()
        {
            issues.push("the workspace indicator did not refresh");
        }
        if run_desktop_helper_until(
            "omarchy-shell",
            &["-q", "omarchy.dock", "refresh"],
            action_deadline,
        )
        .is_err()
        {
            issues.push("the dock did not refresh");
        }
        if !workspace_mode_observed(id, mode, action_deadline) {
            issues.push("Hyprland did not confirm the requested layout");
        }
        if !issues.is_empty() {
            return Err(format!(
                "Workspace layout request finished with issues: {}",
                issues.join(", ")
            ));
        }
        return snapshot_until(Some(deadline));
    }
    let clients = ipc_json("clients")?;
    let (address, position) = raw
        .split_once('@')
        .map_or((raw, None), |(a, p)| (a, Some(p)));
    let address = validate_target(Some(address))?;
    let window = clients
        .as_array()
        .into_iter()
        .flatten()
        .find(|w| w.get("address").and_then(Value::as_str) == Some(address.as_str()))
        .ok_or("window no longer exists")?;
    match kind {
        CompanionActionKind::MinimizeWindow => {
            if window
                .get("workspace")
                .and_then(|w| w.get("name"))
                .and_then(Value::as_str)
                == Some("special:minimized")
            {
                return snapshot();
            }
            let active = ipc_json("activeworkspace")?;
            let id = active
                .get("id")
                .and_then(as_i32)
                .ok_or("workspace unavailable")?;
            if companion_workspaces::layout(id, &active).as_deref() != Some("floating") {
                return Err("minimize requires a floating workspace".into());
            }
            companion_overview::validate_current_window(
                Some(&address),
                &clients,
                &ipc_json("activeworkspace")?,
            )?;
            run_desktop_helper("/usr/bin/omarchy-hyprland-window-minimize", &[&address])?;
        }
        CompanionActionKind::RestoreWindow => {
            if window
                .get("workspace")
                .and_then(|w| w.get("name"))
                .and_then(Value::as_str)
                != Some("special:minimized")
            {
                return snapshot();
            }
            let destination = companion_workspaces::restore_workspace(window)
                .ok_or("original workspace unavailable")?;
            dispatch_legacy_or_lua(
                &format!("dispatch movetoworkspacesilent {destination},address:{address}"),
                &format!(
                    r#"dispatch hl.dsp.window.move({{ window = "address:{address}", workspace = "{destination}", follow = false }})"#
                ),
            )?;
            dispatch_focus_window_command(&address)?;
        }
        CompanionActionKind::MoveFloatingWindow => {
            companion_overview::validate_current_window(
                Some(&address),
                &clients,
                &ipc_json("activeworkspace")?,
            )?;
            if window.get("floating").and_then(Value::as_bool) != Some(true) {
                return Err("only floating windows can be positioned".into());
            }
            let (x, y) = position
                .and_then(|p| p.split_once(','))
                .ok_or("position must be x,y")?;
            let x = x.parse::<i32>().map_err(|_| "invalid x")?;
            let y = y.parse::<i32>().map_err(|_| "invalid y")?;
            if x.abs_diff(0) > 32768 || y.abs_diff(0) > 32768 {
                return Err("position outside desktop bounds".into());
            }
            dispatch_legacy_or_lua(
                &format!("dispatch movewindowpixel exact {x} {y},address:{address}"),
                &format!(
                    r#"dispatch hl.dsp.window.move({{ window = "address:{address}", x = {x}, y = {y}, relative = false }})"#
                ),
            )?;
        }
        _ => return Err("unsupported desktop action".into()),
    }
    snapshot()
}
