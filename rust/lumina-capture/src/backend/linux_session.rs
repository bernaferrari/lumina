//! Linux session detection shared by capture routing and tests.

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum LinuxSession {
    Wayland,
    X11,
}

#[cfg(target_os = "linux")]
pub(crate) fn session_from_env() -> LinuxSession {
    let xdg_session_type = std::env::var("XDG_SESSION_TYPE").ok();
    let wayland_display = std::env::var("WAYLAND_DISPLAY").ok();
    session_from_values(xdg_session_type.as_deref(), wayland_display.as_deref())
}

/// Treat every nonempty `WAYLAND_DISPLAY` as Wayland for safety. Generic
/// Wayland capture owns its portal session directly; it does not rely on
/// xcap's narrower Wayland heuristic.
pub(crate) fn session_from_values(
    xdg_session_type: Option<&str>,
    wayland_display: Option<&str>,
) -> LinuxSession {
    if xdg_session_type
        .map(|value| value.eq_ignore_ascii_case("wayland"))
        .unwrap_or(false)
        || wayland_display
            .map(|value| !value.is_empty())
            .unwrap_or(false)
    {
        LinuxSession::Wayland
    } else {
        LinuxSession::X11
    }
}

#[cfg(target_os = "linux")]
pub(crate) fn is_hyprland_session() -> bool {
    std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE").is_some_and(|value| !value.is_empty())
        || std::env::var("XDG_CURRENT_DESKTOP")
            .ok()
            .into_iter()
            .flat_map(|value| value.split(':').map(str::to_owned).collect::<Vec<_>>())
            .any(|desktop| desktop.eq_ignore_ascii_case("hyprland"))
}

#[cfg(test)]
mod tests {
    use super::{session_from_values, LinuxSession};

    #[test]
    fn any_nonempty_wayland_socket_blocks_x11_fallback() {
        assert_eq!(
            session_from_values(None, Some("omarchy-0")),
            LinuxSession::Wayland
        );
    }

    #[test]
    fn session_type_is_case_insensitive() {
        assert_eq!(
            session_from_values(Some("WAYLAND"), None),
            LinuxSession::Wayland
        );
    }

    #[test]
    fn empty_socket_is_x11() {
        assert_eq!(
            session_from_values(Some("x11"), Some("")),
            LinuxSession::X11
        );
    }
}
