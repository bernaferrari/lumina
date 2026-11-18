//! Host operation capabilities independent of the control transport.
use crate::control::*;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct HostPermissions {
    pub view: bool,
    pub input: bool,
    pub clipboard: bool,
    pub files: bool,
    pub app_launch: bool,
    pub theme: bool,
    pub system: bool,
    pub admin: bool,
}

/// Map a paired device's scopes to the permission set it requests.
///
/// Private to this module on purpose: it is only ever called through
/// [`effective_permissions`], so no caller can turn device scopes into
/// session permissions without intersecting them with host policy.
fn permissions_for_scopes(scopes: &[String]) -> HostPermissions {
    HostPermissions {
        view: scopes.iter().any(|scope| scope == "view"),
        input: scopes.iter().any(|scope| scope == "input"),
        clipboard: scopes.iter().any(|scope| scope == "clipboard"),
        files: scopes
            .iter()
            .any(|scope| matches!(scope.as_str(), "file_transfer" | "files" | "file_access")),
        app_launch: scopes.iter().any(|scope| scope == "app_launch"),
        theme: scopes.iter().any(|scope| scope == "theme"),
        system: scopes.iter().any(|scope| scope == "system"),
        admin: scopes.iter().any(|scope| scope == "admin"),
    }
}

/// The only constructor of per-session permissions: the bitwise AND of what
/// the host was started with (CLI flags), what the paired device's scopes
/// grant, and what the host can currently provide.
///
/// A matched device's scopes can never widen a host restriction, and a host
/// restriction can never silently grant a scope the device was not paired
/// with. Callers that authenticate without device scopes (anonymous mode,
/// relay/MOQ sessions) use the host permission set directly, which already
/// reflects host policy.
pub fn effective_permissions(
    host: &HostPermissions,
    device_scopes: &[String],
    available: &HostPermissions,
) -> HostPermissions {
    let device = permissions_for_scopes(device_scopes);
    HostPermissions {
        view: host.view && device.view && available.view,
        input: host.input && device.input && available.input,
        clipboard: host.clipboard && device.clipboard && available.clipboard,
        files: host.files && device.files && available.files,
        app_launch: host.app_launch && device.app_launch && available.app_launch,
        theme: host.theme && device.theme && available.theme,
        system: host.system && device.system && available.system,
        admin: host.admin && device.admin && available.admin,
    }
}

#[derive(Clone, Copy, Debug)]
pub enum EmbeddedControlRoute {
    Direct,
    WebRtc,
}

/// Embedded hosts share one operation-to-grant mapping. The direct route also
/// permits controls that require a peer-to-peer session.
pub fn embedded_control_scope(kind: u8, route: EmbeddedControlRoute) -> Option<&'static str> {
    match kind {
        MSG_LIST_DISPLAYS
        | MSG_SELECT_DISPLAY
        | MSG_SELECT_DISPLAY_PROVEN
        | MSG_STREAM_CONFIG
        | MSG_REQUEST_KEYFRAME => Some("view"),
        MSG_INPUT => Some("input"),
        MSG_CLIPBOARD => Some("clipboard"),
        MSG_LIST_DIR
        | MSG_FILE_DOWNLOAD_REQUEST
        | MSG_FILE_START
        | MSG_FILE_CHUNK
        | MSG_FILE_ACK
        | MSG_FILE_CANCEL => Some("file_transfer"),
        #[cfg(unix)]
        MSG_FOLDER_REQUEST => Some("file_transfer"),
        MSG_SWITCH_SIDES if matches!(route, EmbeddedControlRoute::Direct) => Some("input"),
        MSG_DISPLAY_LIST
        | MSG_COLLAB_CURSOR
        | MSG_COLLAB_PARTICIPANT
        | MSG_AUDIO_FRAME
        | MSG_VIEWER_VIDEO
            if matches!(route, EmbeddedControlRoute::Direct) =>
        {
            Some("view")
        }
        _ => None,
    }
}
