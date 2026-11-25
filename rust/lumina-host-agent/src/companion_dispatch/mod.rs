//! The Hyprland and Omarchy actions behind each companion request.

mod desktop_mode;
#[cfg(target_os = "linux")]
mod hyprland;
mod input;
mod menu;
mod shortcuts;
mod virtual_display;
mod windows;

pub(super) use desktop_mode::*;
#[cfg(target_os = "linux")]
pub(super) use hyprland::{
    dispatch_focus_direction, dispatch_focus_window_command, dispatch_legacy_or_lua,
    dispatch_workspace_command, ensure_focused_window, hyprland_lua_dispatch,
    lua_focus_direction_command, lua_focus_window_command, lua_window_floating_command,
    lua_window_fullscreen_command, lua_workspace_command, run_fixed_command, run_omarchy_action,
};
pub(super) use input::*;
pub(super) use menu::*;
pub(super) use shortcuts::*;
pub(super) use virtual_display::*;
pub(super) use windows::*;
