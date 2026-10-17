//! Who may run which companion action: device scopes, host policy and live
//! capability checks.

use super::*;

/// The companion permission profile is deliberately narrower than the host's
/// complete control profile. A request must pass both this scope check and
/// the live capability check below before any compositor or shell operation.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct CompanionPermissions {
    pub view: bool,
    pub input: bool,
    pub clipboard: bool,
    pub files: bool,
    pub app_launch: bool,
    pub theme: bool,
    pub system: bool,
    pub admin: bool,
}

impl CompanionPermissions {
    /// Minimal permission fixture. Production sessions use `from_scopes`,
    /// which starts newly privileged permissions disabled.
    #[cfg(test)]
    pub(crate) const fn new(input: bool, clipboard: bool) -> Self {
        Self {
            view: true,
            input,
            clipboard,
            files: false,
            app_launch: false,
            theme: false,
            system: false,
            admin: false,
        }
    }

    // This adapter spells out the independent permission bits from the wire contract.
    #[allow(clippy::too_many_arguments)]
    pub(crate) const fn from_scopes(
        view: bool,
        input: bool,
        clipboard: bool,
        files: bool,
        app_launch: bool,
        theme: bool,
        system: bool,
        admin: bool,
    ) -> Self {
        Self {
            view,
            input,
            clipboard,
            files,
            app_launch,
            theme,
            system,
            admin,
        }
    }
}

pub(super) fn authorize_with_runtime(
    request: &CompanionRequest,
    permissions: CompanionPermissions,
    host_policy: CompanionPermissions,
    viewer_runtime: bool,
) -> Result<CompanionActionKind, String> {
    request.correlation_id()?;
    let kind = request.action.kind();
    if kind == CompanionActionKind::Unknown {
        return Err("unsupported companion action".to_owned());
    }

    let permission = required_permission(request, kind);
    match permission {
        CompanionPermission::None => {}
        CompanionPermission::View => {
            if !permissions.view {
                return Err(permission_denial_message("viewing", host_policy.view));
            }
        }
        CompanionPermission::Input => {
            if !permissions.input {
                return Err("companion actions are disabled".to_owned());
            }
        }
        CompanionPermission::Clipboard => {
            if !permissions.clipboard {
                return Err(permission_denial_message(
                    "clipboard",
                    host_policy.clipboard,
                ));
            }
        }
        CompanionPermission::InputAndClipboard => {
            if !permissions.input {
                return Err("companion actions are disabled".to_owned());
            }
            if !permissions.clipboard {
                return Err(permission_denial_message(
                    "clipboard",
                    host_policy.clipboard,
                ));
            }
        }
        CompanionPermission::Files => {
            if !permissions.files {
                return Err(permission_denial_message("file", host_policy.files));
            }
        }
        CompanionPermission::AppLaunch => {
            if !permissions.app_launch {
                return Err(permission_denial_message(
                    "app-launch",
                    host_policy.app_launch,
                ));
            }
        }
        CompanionPermission::Theme => {
            if !permissions.theme {
                return Err(permission_denial_message("theme", host_policy.theme));
            }
        }
        CompanionPermission::System => {
            if !permissions.system {
                return Err(permission_denial_message("system", host_policy.system));
            }
        }
        CompanionPermission::Admin => {
            if !permissions.admin {
                return Err(permission_denial_message(
                    "administration",
                    host_policy.admin,
                ));
            }
        }
    }

    validate_snapshot_token(&request.action)?;
    let capability = request.action.policy().capability;
    if capability != CompanionCapability::StreamPerformance || !viewer_runtime {
        check_live_capability(kind, capability)?;
    }
    Ok(kind)
}

/// Distinguishes WHY a companion permission is missing: the operator disabled
/// it on this computer (enable it in the host's sharing setup), versus the
/// pairing grant for this device not including it (re-pair or extend grants).
/// Both end with the shared `permission is disabled`-family suffixes the
/// client maps on; only the recovery instructions differ.
pub(super) fn permission_denial_message(capability: &str, host_allows: bool) -> String {
    if host_allows {
        format!("companion {capability} permission is not granted to this device")
    } else {
        format!("companion {capability} permission is disabled on this computer")
    }
}

pub(super) fn required_permission(
    request: &CompanionRequest,
    kind: CompanionActionKind,
) -> CompanionPermission {
    if kind != CompanionActionKind::MenuAction {
        return request.action.policy().permission;
    }

    // Menu actions are a host-owned catalog, not a client-provided command.
    // Installed-app rows receive the narrow app-launch scope; every other
    // menu command is treated as administration until it has an explicit,
    // independently classified policy.
    #[cfg(target_os = "linux")]
    if request
        .action
        .target
        .as_deref()
        .and_then(companion_menu::menu_app_launch_target)
        .is_some()
    {
        return CompanionPermission::AppLaunch;
    }
    CompanionPermission::Admin
}

pub(super) fn validate_snapshot_token(
    action: &lumina_core::companion::CompanionAction,
) -> Result<(), String> {
    let Some(expected_generation) = action.generation else {
        if action.revision.is_some() {
            return Err("desktop state token is incomplete".to_owned());
        }
        return Ok(());
    };
    if expected_generation != desktop_generation() {
        return Err("desktop state is stale; host generation changed".to_owned());
    }
    #[cfg(target_os = "linux")]
    {
        let mut sync = desktop_sync().lock();
        if sync.drain_pending_events() {
            // Invalidate the action before it reaches the compositor. The
            // next snapshot will authoritatively reconcile the event stream.
            next_desktop_revision();
            return Err("desktop state is stale; refresh the companion snapshot".to_owned());
        }
    }
    if let Some(expected_revision) = action.revision {
        let current_revision = DESKTOP_REVISION.load(Ordering::Acquire);
        if expected_revision != current_revision {
            return Err("desktop state is stale; refresh the companion snapshot".to_owned());
        }
    }
    Ok(())
}

pub(super) fn check_live_capability(
    _kind: CompanionActionKind,
    capability: CompanionCapability,
) -> Result<(), String> {
    match capability {
        CompanionCapability::StreamPerformance => {
            if crate::encoder_runtime::snapshot().is_none() {
                return Err("encoder comparison is unavailable on this host".into());
            }
        }
        CompanionCapability::FocusedPreview => {
            #[cfg(target_os = "linux")]
            if !Path::new("/usr/bin/grim").is_file() {
                return Err("focused preview capability is unavailable".to_owned());
            }
            #[cfg(not(target_os = "linux"))]
            return Err("focused preview capability is unavailable".to_owned());
        }
        CompanionCapability::PasteText => {
            #[cfg(target_os = "linux")]
            {
                let version = ipc_json("version")?;
                let active = ipc_json("activewindow").ok();
                let clients = ipc_json("clients")?;
                if !companion_remote::available(&version, active.as_ref(), &clients) {
                    return Err(
                        "companion capability requires a focused native Wayland app".to_owned()
                    );
                }
                if !Path::new("/usr/bin/wl-copy").is_file() {
                    return Err("paste text capability is unavailable".to_owned());
                }
            }
            #[cfg(not(target_os = "linux"))]
            return Err("Hyprland companion capability is unavailable".to_owned());
        }
        CompanionCapability::RemoteNavigation => {
            #[cfg(target_os = "linux")]
            {
                let version = ipc_json("version")?;
                let active = ipc_json("activewindow").ok();
                let clients = ipc_json("clients")?;
                if !companion_remote::available(&version, active.as_ref(), &clients)
                    && !input_injection::InputInjector::remote_navigation_available()
                {
                    return Err(
                        "remote navigation requires a supported native Wayland app or acknowledged Linux uinput readiness".to_owned(),
                    );
                }
            }
            #[cfg(not(target_os = "linux"))]
            return Err("Hyprland companion capability is unavailable".to_owned());
        }
        CompanionCapability::WindowArrangement => {
            #[cfg(target_os = "linux")]
            {
                let version = ipc_json("version")?;
                if companion_remote::uses_lua(&version).is_none() {
                    return Err("window arrangement dispatchers are unavailable".to_owned());
                }
            }
            #[cfg(not(target_os = "linux"))]
            return Err("Hyprland companion capability is unavailable".to_owned());
        }
        CompanionCapability::WindowState => {
            #[cfg(target_os = "linux")]
            {
                let version = ipc_json("version")?;
                if companion_remote::uses_lua(&version).is_none() {
                    return Err("window state dispatchers are unavailable".to_owned());
                }
            }
            #[cfg(not(target_os = "linux"))]
            return Err("Hyprland companion capability is unavailable".to_owned());
        }
        _ => {}
    }
    Ok(())
}
