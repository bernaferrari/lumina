//! Omarchy workspace layout and floating/minimized window mode actions.

use super::super::{CompanionActionKind, DesktopCompanionSnapshot};
#[cfg(target_os = "linux")]
use super::super::{
    Duration, Instant, Value, as_i32, companion_overview, companion_workspaces, ipc_json,
    ipc_json_until, snapshot, snapshot_until, validate_target,
};
#[cfg(target_os = "linux")]
use super::hyprland::{
    dispatch_focus_window_command, dispatch_legacy_or_lua, run_desktop_helper,
    run_desktop_helper_until,
};

#[cfg(not(target_os = "linux"))]
pub(in crate::companion) fn dispatch_desktop_mode(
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
pub(in crate::companion) fn dispatch_desktop_mode(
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
