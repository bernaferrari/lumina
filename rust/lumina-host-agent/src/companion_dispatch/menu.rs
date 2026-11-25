//! Omarchy theme selection and menu/application launch actions.

use super::super::DesktopCompanionSnapshot;
#[cfg(target_os = "linux")]
use super::super::{companion_menu, companion_operation, snapshot};

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_theme(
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
pub(in crate::companion) fn dispatch_theme(
    _target: Option<&str>,
    _action_id: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_menu_action(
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
pub(in crate::companion) fn dispatch_menu_action(
    _target: Option<&str>,
    _action_id: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}
