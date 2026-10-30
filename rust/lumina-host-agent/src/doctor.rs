//! Read-only prerequisite inspection. Presence is deliberately not called readiness:
//! only a real capture/control session can verify portal permissions and input routing.
use serde::Serialize;

#[derive(Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
enum Status {
    #[cfg_attr(not(target_os = "linux"), allow(dead_code))]
    Present,
    Unverified,
    Blocked,
}

#[derive(Serialize)]
struct Check {
    id: &'static str,
    status: Status,
    detail: &'static str,
}

#[derive(Serialize)]
pub(crate) struct Report {
    schema_version: u32,
    platform: &'static str,
    checks: Vec<Check>,
}

impl Report {
    pub(crate) fn has_blockers(&self) -> bool {
        self.checks.iter().any(|c| c.status == Status::Blocked)
    }

    pub(crate) fn render(&self) -> String {
        let mut text = format!("Lumina host prerequisites ({})\n", self.platform);
        for check in &self.checks {
            let status = match check.status {
                Status::Present => "present",
                Status::Unverified => "unverified",
                Status::Blocked => "blocked",
            };
            text.push_str(&format!("[{status}] {}: {}\n", check.id, check.detail));
        }
        text.push_str(
            "This checks prerequisites only; it does not certify a working remote session.\n",
        );
        text
    }
}

#[cfg(any(target_os = "linux", test))]
#[derive(Default)]
struct LinuxFacts {
    wayland_session: bool,
    wayland_socket: bool,
    x11_display: bool,
    hyprland: bool,
    hyprland_ipc: bool,
    session_bus: bool,
    pipewire_socket: bool,
    uinput_writable: bool,
}

#[cfg(any(target_os = "linux", test))]
fn linux_report(facts: LinuxFacts) -> Report {
    let mut checks = Vec::new();
    if facts.wayland_session {
        checks.push(Check {
            id: "capture_backend",
            status: if facts.hyprland && facts.wayland_socket {
                Status::Present
            } else if facts.wayland_socket {
                Status::Unverified
            } else {
                Status::Blocked
            },
            detail: if facts.hyprland && facts.wayland_socket {
                "Capture backend: direct Hyprland/wlroots screencopy. Output selection and live frame recovery still require a session test."
            } else if facts.wayland_socket {
                "Capture backend: xcap ScreenCast portal. Portal availability, consent and PipeWire frame delivery remain unverified."
            } else {
                "Capture backend: none selected because the Wayland socket is unavailable."
            },
        });
        checks.push(Check {
            id: "input_backend",
            status: if facts.uinput_writable {
                Status::Present
            } else {
                Status::Blocked
            },
            detail: if facts.uinput_writable {
                "Input backend: Linux uinput. Device registration and compositor acceptance still require a live input test."
            } else {
                "Input backend: unavailable because /dev/uinput is not writable for this user."
            },
        });
        if !facts.hyprland {
            checks.push(Check {
            id: "xcap_monitor_discovery",
            status: if facts.x11_display { Status::Present } else { Status::Blocked },
            detail: if facts.x11_display {
                "DISPLAY is set for xcap monitor discovery. Frame capture still uses the Wayland portal."
            } else {
                "Current xcap monitor discovery also needs the desktop session DISPLAY (XWayland). Inherit it from your desktop; direct Wayland-only monitor discovery is not implemented yet."
            },
        });
        }
        checks.push(Check {
            id: "wayland_session",
            status: if facts.wayland_socket { Status::Present } else { Status::Blocked },
            detail: if facts.wayland_socket {
                "Wayland socket exists. Connection and compositor protocols require a live session test."
            } else {
                "No Wayland socket at WAYLAND_DISPLAY. Run inside the logged-in desktop session with XDG_RUNTIME_DIR and WAYLAND_DISPLAY inherited."
            },
        });
        checks.push(Check {
            id: "session_bus",
            status: if facts.session_bus { Status::Present } else if facts.hyprland { Status::Unverified } else { Status::Blocked },
            detail: if facts.session_bus {
                "Session bus address or socket exists; portal availability and permission are not yet verified."
            } else {
                "No session D-Bus environment found. Required for portal capture; direct Hyprland screencopy does not need it."
            },
        });
        checks.push(Check {
            id: "pipewire",
            status: if facts.pipewire_socket { Status::Present } else { Status::Unverified },
            detail: if facts.pipewire_socket {
                "Default PipeWire socket exists. Direct Hyprland capture does not use it; audio and other compositor portals remain unverified."
            } else {
                "Default PipeWire socket not found. Check systemctl --user status pipewire wireplumber; custom PipeWire endpoints may still work."
            },
        });
        checks.push(Check {
            id: "hyprland",
            status: if facts.hyprland { Status::Present } else { Status::Unverified },
            detail: if facts.hyprland {
                "Hyprland session hint detected: direct Wayland screencopy selected. Compositor capture permission must still be verified."
            } else {
                "No Hyprland session hint detected. Other compositors require their own working ScreenCast portal."
            },
        });
        if facts.hyprland {
            checks.push(Check {
                id: "hyprland_input_registration",
                status: if facts.hyprland_ipc { Status::Present } else { Status::Blocked },
                detail: if facts.hyprland_ipc {
                    "Hyprland IPC socket exists. Input initialization waits for compositor device registration before sending the first event."
                } else {
                    "Hyprland IPC socket not found. Inherit HYPRLAND_INSTANCE_SIGNATURE and XDG_RUNTIME_DIR from the desktop so input device registration can be checked."
                },
            });
        }
        checks.push(Check {
            id: "uinput_access",
            status: if facts.uinput_writable { Status::Present } else { Status::Blocked },
            detail: if facts.uinput_writable {
                "/dev/uinput can be opened for writing. Virtual device creation and compositor acceptance still require a live input test."
            } else {
                "Cannot open /dev/uinput for writing. See docs/omarchy-host.md for the dedicated uinput group and udev setup; run the host as your desktop user."
            },
        });
    } else {
        checks.push(Check {
            id: "capture_backend",
            status: if facts.x11_display { Status::Present } else { Status::Blocked },
            detail: if facts.x11_display {
                "Capture backend: X11 screen capture. Monitor permissions and frame delivery still require a live session test."
            } else {
                "Capture backend: none selected because no graphical session is available."
            },
        });
        checks.push(Check {
            id: "input_backend",
            status: if facts.x11_display { Status::Present } else { Status::Blocked },
            detail: if facts.x11_display {
                "Input backend: X11 desktop injection. Focus and modifier behavior still require a live session test."
            } else {
                "Input backend: none selected because no graphical session is available."
            },
        });
        checks.push(Check {
            id: "x11_session",
            status: if facts.x11_display { Status::Unverified } else { Status::Blocked },
            detail: if facts.x11_display {
                "DISPLAY is set. X11 capture and input authorization require a live session test."
            } else {
                "No desktop session detected. The host currently requires a logged-in graphical session; an SSH shell alone is insufficient."
            },
        });
    }
    checks.push(Check {
        id: "capture",
        status: Status::Unverified,
        detail: "Screen capture has not been started. Capture permission, selected output, scaling and reconnect must be tested on the host.",
    });
    checks.push(Check {
        id: "hardware_encode",
        status: Status::Unverified,
        detail: if cfg!(feature = "linux-vaapi") {
            "VA-API encoding is included in this build. GPU availability, driver stability and encoding performance remain unverified until a live test. Software encoding remains available."
        } else {
            "This build uses software encoding. VA-API requires a host built with linux-vaapi; a GPU device node alone does not establish encoding support."
        },
    });
    Report {
        schema_version: 1,
        platform: "linux",
        checks,
    }
}

#[cfg(target_os = "linux")]
pub(crate) fn inspect() -> Report {
    use std::os::unix::fs::FileTypeExt;
    use std::path::{Path, PathBuf};
    fn nonempty(name: &str) -> Option<std::ffi::OsString> {
        std::env::var_os(name).filter(|v| !v.is_empty())
    }
    fn socket(path: &Path) -> bool {
        std::fs::metadata(path).is_ok_and(|m| m.file_type().is_socket())
    }
    let runtime = nonempty("XDG_RUNTIME_DIR").map(PathBuf::from);
    let display = nonempty("WAYLAND_DISPLAY").map(PathBuf::from);
    let wayland_socket = display.as_ref().is_some_and(|path| {
        if path.is_absolute() {
            socket(path)
        } else {
            runtime.as_ref().is_some_and(|dir| socket(&dir.join(path)))
        }
    });
    let desktop = std::env::var("XDG_CURRENT_DESKTOP").unwrap_or_default();
    linux_report(LinuxFacts {
        wayland_session: display.is_some()
            || std::env::var("XDG_SESSION_TYPE").is_ok_and(|v| v.eq_ignore_ascii_case("wayland")),
        wayland_socket,
        x11_display: nonempty("DISPLAY").is_some(),
        hyprland: nonempty("HYPRLAND_INSTANCE_SIGNATURE").is_some()
            || desktop
                .split(':')
                .any(|v| v.eq_ignore_ascii_case("Hyprland")),
        hyprland_ipc: runtime.as_ref().is_some_and(|dir| {
            nonempty("HYPRLAND_INSTANCE_SIGNATURE").is_some_and(|signature| {
                socket(&dir.join("hypr").join(signature).join(".socket.sock"))
            })
        }),
        session_bus: nonempty("DBUS_SESSION_BUS_ADDRESS").is_some()
            || runtime.as_ref().is_some_and(|dir| socket(&dir.join("bus"))),
        pipewire_socket: runtime
            .as_ref()
            .is_some_and(|dir| socket(&dir.join("pipewire-0"))),
        uinput_writable: std::fs::OpenOptions::new()
            .write(true)
            .open("/dev/uinput")
            .is_ok(),
    })
}

#[cfg(not(target_os = "linux"))]
pub(crate) fn inspect() -> Report {
    Report {
        schema_version: 1,
        platform: std::env::consts::OS,
        checks: vec![
            Check {
                id: "platform",
                status: Status::Blocked,
                detail: "This prerequisite inspector targets Linux hosts. Run `lumina-host-agent doctor` in the Omarchy desktop session.",
            },
            Check {
                id: "session_validation",
                status: Status::Unverified,
                detail: "Capture and input were not tested on this platform.",
            },
        ],
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn installed_prerequisites_never_claim_a_working_session() {
        let report = linux_report(LinuxFacts {
            wayland_session: true,
            wayland_socket: true,
            hyprland: true,
            hyprland_ipc: true,
            session_bus: true,
            pipewire_socket: true,
            uinput_writable: true,
            x11_display: true,
        });
        assert!(!report.has_blockers());
        for id in ["capture", "hardware_encode"] {
            assert_eq!(
                report.checks.iter().find(|c| c.id == id).unwrap().status,
                Status::Unverified
            );
        }
        assert_eq!(
            report
                .checks
                .iter()
                .find(|c| c.id == "capture_backend")
                .unwrap()
                .status,
            Status::Present
        );
        assert_eq!(
            report
                .checks
                .iter()
                .find(|c| c.id == "input_backend")
                .unwrap()
                .status,
            Status::Present
        );
    }

    #[test]
    fn xwayland_does_not_mask_missing_wayland_or_input() {
        let report = linux_report(LinuxFacts {
            wayland_session: true,
            x11_display: true,
            ..LinuxFacts::default()
        });
        assert!(report.has_blockers());
        assert!(!report.checks.iter().any(|c| c.id == "x11_session"));
        assert_eq!(
            report
                .checks
                .iter()
                .find(|c| c.id == "uinput_access")
                .unwrap()
                .status,
            Status::Blocked
        );
        assert_eq!(
            report
                .checks
                .iter()
                .find(|c| c.id == "capture_backend")
                .unwrap()
                .status,
            Status::Blocked
        );
        assert_eq!(
            report
                .checks
                .iter()
                .find(|c| c.id == "input_backend")
                .unwrap()
                .status,
            Status::Blocked
        );
    }

    #[test]
    fn hyprland_direct_capture_does_not_require_xwayland_or_portal_bus() {
        let report = linux_report(LinuxFacts {
            wayland_session: true,
            wayland_socket: true,
            hyprland: true,
            hyprland_ipc: true,
            uinput_writable: true,
            ..LinuxFacts::default()
        });
        assert!(!report.has_blockers());
        assert!(
            !report
                .checks
                .iter()
                .any(|c| c.id == "xcap_monitor_discovery")
        );
        assert_eq!(
            report
                .checks
                .iter()
                .find(|c| c.id == "capture_backend")
                .unwrap()
                .status,
            Status::Present
        );
    }

    #[test]
    fn no_session_is_blocked_but_x11_does_not_require_uinput() {
        assert!(linux_report(LinuxFacts::default()).has_blockers());
        let report = linux_report(LinuxFacts {
            x11_display: true,
            ..LinuxFacts::default()
        });
        assert!(!report.has_blockers());
        assert!(!report.checks.iter().any(|c| c.id == "uinput_access"));
        assert_eq!(
            report
                .checks
                .iter()
                .find(|c| c.id == "capture_backend")
                .unwrap()
                .status,
            Status::Present
        );
        assert_eq!(
            report
                .checks
                .iter()
                .find(|c| c.id == "input_backend")
                .unwrap()
                .status,
            Status::Present
        );
    }
}
