//! Shortcut bindings, semantic actions, and scratchpad dispatch.

use super::super::DesktopCompanionSnapshot;
#[cfg(target_os = "linux")]
use super::super::{
    MAX_ITEMS, Value, as_i32, as_string, companion_menu, companion_workspaces, ipc_command,
    ipc_json, shortcut_id, snapshot,
};
#[cfg(target_os = "linux")]
use super::hyprland::{
    dispatch_focus_direction, dispatch_legacy_or_lua, dispatch_workspace_command,
    ensure_focused_window, run_omarchy_action,
};

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_shortcut(
    target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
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
pub(in crate::companion) fn dispatch_shortcut(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_semantic(
    action: &str,
) -> Result<DesktopCompanionSnapshot, String> {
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
pub(in crate::companion) fn dispatch_semantic(
    _action: &str,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_safe_bind(
    dispatcher: &str,
    argument: &str,
) -> Result<(), String> {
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
pub(in crate::companion) fn dispatch_scratchpad() -> Result<(), String> {
    // Keep the scratchpad semantic and fixed: the phone cannot supply a
    // workspace name or command. Hyprland owns the special-workspace toggle.
    let _ = ipc_command("dispatch togglespecialworkspace magic")?;
    Ok(())
}

pub(in crate::companion) fn focus_direction(action: &str) -> Option<&'static str> {
    match action {
        "focus_left" => Some("l"),
        "focus_right" => Some("r"),
        "focus_up" => Some("u"),
        "focus_down" => Some("d"),
        _ => None,
    }
}
