//! Shared Hyprland IPC dispatchers, Lua command templates, and fixed-command helpers.

use super::super::{Duration, Instant, as_string, ipc_command, ipc_json};

pub(in crate::companion) fn ensure_focused_window() -> Result<(), String> {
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

pub(in crate::companion) fn hyprland_lua_dispatch() -> Result<bool, String> {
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

pub(in crate::companion) fn dispatch_legacy_or_lua(legacy: &str, lua: &str) -> Result<(), String> {
    let command = if hyprland_lua_dispatch()? {
        lua
    } else {
        legacy
    };
    let _ = ipc_command(command)?;
    Ok(())
}

pub(in crate::companion) fn dispatch_workspace_command(id: i32) -> Result<(), String> {
    let lua = lua_workspace_command(id);
    dispatch_legacy_or_lua(&format!("dispatch workspace {id}"), &lua)
}

pub(in crate::companion) fn dispatch_focus_window_command(address: &str) -> Result<(), String> {
    let lua = lua_focus_window_command(address);
    dispatch_legacy_or_lua(&format!("dispatch focuswindow address:{address}"), &lua)
}

pub(in crate::companion) fn dispatch_focus_direction(direction: &str) -> Result<(), String> {
    let lua = lua_focus_direction_command(direction);
    dispatch_legacy_or_lua(&format!("dispatch movefocus {direction}"), &lua)
}

pub(in crate::companion) fn lua_workspace_command(id: i32) -> String {
    format!(r##"dispatch hl.dsp.focus({{ workspace = "{id}" }})"##)
}

pub(in crate::companion) fn lua_focus_window_command(address: &str) -> String {
    format!(r##"dispatch hl.dsp.focus({{ window = "address:{address}" }})"##)
}

pub(in crate::companion) fn lua_focus_direction_command(direction: &str) -> String {
    format!(r##"dispatch hl.dsp.focus({{ direction = "{direction}" }})"##)
}

pub(in crate::companion) fn lua_window_fullscreen_command(address: &str) -> String {
    format!(
        r##"dispatch hl.dsp.window.fullscreen({{ window = "address:{address}", action = "toggle" }})"##
    )
}

pub(in crate::companion) fn lua_window_floating_command(address: &str) -> String {
    format!(
        r##"dispatch hl.dsp.window.float({{ window = "address:{address}", action = "toggle" }})"##
    )
}

pub(in crate::companion) fn run_omarchy_action(args: &[&str]) -> Result<(), String> {
    run_fixed_command("omarchy", args)
}

pub(in crate::companion) fn run_fixed_command(program: &str, args: &[&str]) -> Result<(), String> {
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

/// Fixed Omarchy helpers retain persistence, dock refresh and titlebar semantics.
pub(super) fn run_desktop_helper(program: &str, args: &[&str]) -> Result<(), String> {
    run_desktop_helper_until(program, args, Instant::now() + Duration::from_secs(5))
}

pub(super) fn run_desktop_helper_until(
    program: &str,
    args: &[&str],
    deadline: Instant,
) -> Result<(), String> {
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
