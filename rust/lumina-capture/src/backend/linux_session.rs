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

/// Treat every nonempty `WAYLAND_DISPLAY` as Wayland for safety. xcap uses a
/// narrower heuristic, so [`xcap_can_detect_wayland`] tells the caller whether
/// it can safely construct xcap's Wayland recorder.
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

pub(crate) fn xcap_can_detect_wayland(
    xdg_session_type: Option<&str>,
    wayland_display: Option<&str>,
) -> bool {
    xdg_session_type == Some("wayland")
        || wayland_display
            .map(|value| value.to_ascii_lowercase().contains("wayland"))
            .unwrap_or(false)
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
    use super::{session_from_values, xcap_can_detect_wayland, LinuxSession};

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
    fn custom_socket_requires_session_type_for_xcap() {
        assert!(!xcap_can_detect_wayland(None, Some("omarchy-0")));
        assert!(xcap_can_detect_wayland(Some("wayland"), Some("omarchy-0")));
    }

    #[test]
    fn empty_socket_is_x11() {
        assert_eq!(
            session_from_values(Some("x11"), Some("")),
            LinuxSession::X11
        );
    }
}
