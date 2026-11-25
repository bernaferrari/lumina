//! Headless virtual display and app-mode companion actions.

use super::super::{DesktopCompanionSnapshot, Value};
#[cfg(target_os = "linux")]
use super::super::{as_string, ipc_command, ipc_json, snapshot, validate_target};
#[cfg(target_os = "linux")]
use super::hyprland::hyprland_lua_dispatch;

/// Name of the headless output Lumina creates for the client's screen.
pub(in crate::companion) const VIRTUAL_DISPLAY: &str = "LUMINA-1";

/// A client screen: `WIDTHxHEIGHT@SCALE` with sane bounds and a quarter-step scale.
#[derive(Debug, Clone, Copy, PartialEq)]
pub(in crate::companion) struct DisplayTarget {
    pub(in crate::companion) width: u32,
    pub(in crate::companion) height: u32,
    pub(in crate::companion) scale: f32,
}

pub(in crate::companion) fn parse_display_target(target: &str) -> Result<DisplayTarget, String> {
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
pub(in crate::companion) fn virtual_display_commands(
    target: DisplayTarget,
    exists: bool,
) -> Vec<String> {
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
pub(in crate::companion) fn app_mode_commands(address: &str) -> Vec<String> {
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
pub(in crate::companion) fn find_virtual_display(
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
pub(in crate::companion) fn run_ipc_commands(commands: &[String]) -> Result<(), String> {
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
pub(in crate::companion) fn dispatch_virtual_display(
    target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    let target =
        parse_display_target(target.ok_or_else(|| "display size is required".to_owned())?)?;
    let exists = find_virtual_display(&ipc_json("monitors")?).is_some();
    run_ipc_commands(&virtual_display_commands(target, exists))?;
    snapshot()
}

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_virtual_display_off()
-> Result<DesktopCompanionSnapshot, String> {
    if find_virtual_display(&ipc_json("monitors")?).is_some() {
        run_ipc_commands(&[format!("output remove {VIRTUAL_DISPLAY}")])?;
    }
    snapshot()
}

/// `app_mode` targets are `ADDRESS` or `ADDRESS WIDTHxHEIGHT@SCALE`; with a size, the
/// client screen is created first when it doesn't exist yet.
pub(in crate::companion) fn parse_app_mode_target(
    target: &str,
) -> Result<(&str, Option<DisplayTarget>), String> {
    match target.split_once(' ') {
        Some((address, size)) => Ok((address, Some(parse_display_target(size)?))),
        None => Ok((target, None)),
    }
}

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_app_mode(
    target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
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
pub(in crate::companion) fn dispatch_virtual_display(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(not(target_os = "linux"))]
pub(in crate::companion) fn dispatch_virtual_display_off()
-> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(not(target_os = "linux"))]
pub(in crate::companion) fn dispatch_app_mode(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}
