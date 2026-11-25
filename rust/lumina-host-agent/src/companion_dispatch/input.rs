//! Text paste and remote navigation key companion actions.

use super::super::{
    CompanionRequest, CompanionResponse, DesktopCompanionSnapshot, InputInjector, companion_remote,
    validate_paste_destination,
};
#[cfg(target_os = "linux")]
use super::super::{
    InputStatus, as_string, companion_text, input_injection, ipc_command, ipc_json, snapshot,
};

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_paste_text(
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
pub(in crate::companion) fn dispatch_paste_text(
    _target: Option<&str>,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Wayland clipboard paste is only available on Linux".into())
}

/// The live focused-window address, when the compositor answers. Feeds the
/// target-bound paste check in `handle_sync_with_runtime`.
#[cfg(target_os = "linux")]
pub(in crate::companion) fn current_focused_window_address() -> Option<String> {
    ipc_json("activewindow")
        .ok()
        .and_then(|value| value.get("address").and_then(as_string))
}

/// The non-Linux host cannot confirm any focus; target-bound pastes are
/// unavailable there anyway and authorize refuses them first.
#[cfg(not(target_os = "linux"))]
pub(in crate::companion) fn current_focused_window_address() -> Option<String> {
    None
}

/// The typed stale-destination refusal for a target-bound paste whose
/// expected destination no longer matches the live focus, or `None` when the
/// paste may proceed (or carried no destination binding at all). `current`
/// is the live focused-window address; `None` means the compositor could not
/// confirm any focus, which is itself an unconfirmable destination.
pub(in crate::companion) fn paste_destination_refusal(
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

#[cfg(target_os = "linux")]
pub(in crate::companion) fn dispatch_remote_key(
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
pub(in crate::companion) fn dispatch_remote_key(
    target: Option<&str>,
    _input: &mut InputInjector,
) -> Result<DesktopCompanionSnapshot, String> {
    companion_remote::key_name(target)?;
    Err("Hyprland remote navigation is only supported on Linux".to_owned())
}
