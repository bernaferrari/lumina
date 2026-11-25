//! Window, workspace, and focused-preview companion actions.

use super::super::DesktopCompanionSnapshot;
#[cfg(target_os = "linux")]
use super::super::{
    Value, as_i32, as_string, companion_assets, companion_overview, companion_workspaces, ipc_json,
    snapshot, validate_target,
};
#[cfg(target_os = "linux")]
use super::hyprland::{
    dispatch_focus_window_command, dispatch_legacy_or_lua, dispatch_workspace_command,
    lua_window_floating_command, lua_window_fullscreen_command,
};

#[cfg(target_os = "linux")]
pub(in crate::companion) fn focused_preview(
    target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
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
pub(in crate::companion) fn focused_preview(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("focused preview is only supported on Linux".into())
}

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_workspace(
    target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    let target = parse_workspace_target(target)?;
    let workspaces = ipc_json("workspaces")?;
    if !companion_workspaces::is_declared_or_live(target, &workspaces) {
        return Err("workspace target is stale or unavailable".to_owned());
    }
    dispatch_workspace_command(target)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
pub(in crate::companion) fn dispatch_workspace(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(in crate::companion) fn parse_workspace_target(target: Option<&str>) -> Result<i32, String> {
    target
        .ok_or_else(|| "action target is required".to_owned())?
        .parse::<i32>()
        .map_err(|_| "workspace target must be an integer".to_owned())
}

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_focus_window(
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
pub(in crate::companion) fn dispatch_focus_window(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_move_window(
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
pub(in crate::companion) fn dispatch_move_window(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_reorder_window(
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
pub(in crate::companion) fn dispatch_reorder_window(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_resize_window(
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
pub(in crate::companion) fn dispatch_resize_window(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_window_state(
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
pub(in crate::companion) fn dispatch_window_state(
    _target: Option<&str>,
    _state: &str,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}
