use std::process::Command;

use tracing::info;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DisconnectPowerAction {
    None,
    Lock,
    Sleep,
    Shutdown,
}

impl DisconnectPowerAction {
    pub fn from_cli(value: &str) -> Self {
        match value.to_ascii_lowercase().as_str() {
            "none" => Self::None,
            "lock" => Self::Lock,
            "sleep" | "suspend" => Self::Sleep,
            "shutdown" | "poweroff" => Self::Shutdown,
            _ => Self::Lock,
        }
    }
}

pub fn execute(action: DisconnectPowerAction) {
    if action == DisconnectPowerAction::None {
        return;
    }

    info!("executing on-disconnect action: {action:?}");

    #[cfg(target_os = "macos")]
    {
        let script = match action {
            DisconnectPowerAction::Lock => {
                "tell application \"System Events\" to keystroke \"q\" using {control down, command down}"
            }
            DisconnectPowerAction::Sleep => "tell application \"System Events\" to sleep",
            DisconnectPowerAction::Shutdown => "tell application \"System Events\" to shut down",
            DisconnectPowerAction::None => return,
        };
        let _ = Command::new("osascript").args(["-e", script]).status();
    }

    #[cfg(target_os = "windows")]
    {
        let cmd = match action {
            DisconnectPowerAction::Lock => ("rundll32.exe", vec!["user32.dll,LockWorkStation"]),
            DisconnectPowerAction::Sleep => (
                "rundll32.exe",
                vec!["powrprof.dll,SetSuspendState", "0,1,0"],
            ),
            DisconnectPowerAction::Shutdown => ("shutdown", vec!["/s", "/t", "0"]),
            DisconnectPowerAction::None => return,
        };
        let _ = Command::new(cmd.0).args(cmd.1).status();
        return;
    }

    #[cfg(target_os = "linux")]
    {
        let status = match action {
            DisconnectPowerAction::Lock => Command::new("loginctl")
                .arg("lock-session")
                .status()
                .or_else(|_| Command::new("xdg-screensaver").args(["lock"]).status()),
            DisconnectPowerAction::Sleep => Command::new("systemctl")
                .args(["suspend"])
                .status()
                .or_else(|_| Command::new("loginctl").args(["suspend"]).status()),
            DisconnectPowerAction::Shutdown => {
                Command::new("systemctl").args(["poweroff"]).status()
            }
            DisconnectPowerAction::None => return,
        };
        if let Err(error) = status {
            tracing::warn!("on-disconnect action failed: {error}");
        }
    }

    #[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
    {
        let _ = action;
    }
}

/// A viewer-requested power action (interactive, independent of disconnect).
///
/// Unlike [`DisconnectPowerAction`], these are triggered on demand from the
/// remote viewer via [`MSG_POWER_ACTION`](lumina_core::control::MSG_POWER_ACTION)
/// and gated behind the host's `--allow-power-actions` flag.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RemotePowerAction {
    Reboot,
    Shutdown,
    Lock,
    Logoff,
}

impl RemotePowerAction {
    /// Parse a wire `action` string (`"reboot"`/`"shutdown"`/`"lock"`/`"logoff"`).
    pub fn parse(value: &str) -> Option<Self> {
        Some(match value.to_ascii_lowercase().as_str() {
            "reboot" | "restart" => Self::Reboot,
            "shutdown" | "poweroff" => Self::Shutdown,
            "lock" => Self::Lock,
            "logoff" | "logout" => Self::Logoff,
            _ => return None,
        })
    }

    /// Canonical wire name for this action.
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Reboot => "reboot",
            Self::Shutdown => "shutdown",
            Self::Lock => "lock",
            Self::Logoff => "logoff",
        }
    }
}

/// Execute a viewer-requested power action on the host.
///
/// Returns `Ok(())` when the OS command spawned and exited successfully; an
/// `Err` carries a human-readable reason (unsupported platform, spawn failure,
/// or a non-zero exit). For reboot/shutdown the host is usually terminated
/// before the command returns, so callers should fire-and-forget the
/// confirmation rather than block on it.
pub fn execute_remote(action: RemotePowerAction) -> Result<(), String> {
    info!("executing remote power action: {action:?}");
    match action_command(action) {
        Some((program, args)) => match Command::new(&program).args(&args).status() {
            Ok(status) if status.success() => Ok(()),
            Ok(status) => Err(format!("{} exited with {status}", action.as_str())),
            Err(error) => Err(format!("failed to spawn {}: {error}", action.as_str())),
        },
        None => Err(format!(
            "{} is not supported on this platform",
            action.as_str()
        )),
    }
}

/// Resolve the `(program, args)` for `action` on the current platform.
///
/// macOS `shutdown`/`reboot` require root, but the host agent runs as the
/// console user — so reboot/shutdown/logoff are driven through System Events
/// (the same non-privileged mechanism the on-disconnect path uses), and lock
/// sleeps the display via `pmset` as specified.
#[cfg(target_os = "macos")]
fn action_command(action: RemotePowerAction) -> Option<(String, Vec<String>)> {
    let script = match action {
        RemotePowerAction::Reboot => "tell application \"System Events\" to restart",
        RemotePowerAction::Shutdown => "tell application \"System Events\" to shut down",
        RemotePowerAction::Logoff => "tell application \"System Events\" to log out",
        RemotePowerAction::Lock => {
            return Some(("pmset".to_owned(), vec!["displaysleepnow".to_owned()]));
        }
    };
    Some((
        "osascript".to_owned(),
        vec!["-e".to_owned(), script.to_owned()],
    ))
}

#[cfg(target_os = "linux")]
fn action_command(action: RemotePowerAction) -> Option<(String, Vec<String>)> {
    match action {
        RemotePowerAction::Reboot => Some(("systemctl".to_owned(), vec!["reboot".to_owned()])),
        RemotePowerAction::Shutdown => Some(("systemctl".to_owned(), vec!["poweroff".to_owned()])),
        RemotePowerAction::Lock => Some(("loginctl".to_owned(), vec!["lock-session".to_owned()])),
        RemotePowerAction::Logoff => {
            match std::env::var("USER").or_else(|_| std::env::var("LOGNAME")) {
                Ok(user) => Some((
                    "loginctl".to_owned(),
                    vec!["terminate-user".to_owned(), user],
                )),
                Err(_) => None,
            }
        }
    }
}

#[cfg(target_os = "windows")]
fn action_command(action: RemotePowerAction) -> Option<(String, Vec<String>)> {
    match action {
        RemotePowerAction::Reboot => Some((
            "shutdown".to_owned(),
            vec!["/r".to_owned(), "/t".to_owned(), "0".to_owned()],
        )),
        RemotePowerAction::Shutdown => Some((
            "shutdown".to_owned(),
            vec!["/s".to_owned(), "/t".to_owned(), "0".to_owned()],
        )),
        RemotePowerAction::Lock => Some((
            "rundll32.exe".to_owned(),
            vec!["user32.dll,LockWorkStation".to_owned()],
        )),
        RemotePowerAction::Logoff => Some((
            "shutdown".to_owned(),
            vec!["/l".to_owned(), "/t".to_owned(), "0".to_owned()],
        )),
    }
}

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
fn action_command(_action: RemotePowerAction) -> Option<(String, Vec<String>)> {
    None
}

#[cfg(test)]
mod remote_tests {
    use super::RemotePowerAction;

    #[test]
    fn parses_known_actions() {
        assert_eq!(
            RemotePowerAction::parse("reboot"),
            Some(RemotePowerAction::Reboot)
        );
        assert_eq!(
            RemotePowerAction::parse("SHUTDOWN"),
            Some(RemotePowerAction::Shutdown)
        );
        assert_eq!(
            RemotePowerAction::parse("lock"),
            Some(RemotePowerAction::Lock)
        );
        assert_eq!(
            RemotePowerAction::parse("logoff"),
            Some(RemotePowerAction::Logoff)
        );
        assert_eq!(
            RemotePowerAction::parse("restart"),
            Some(RemotePowerAction::Reboot)
        );
        assert_eq!(RemotePowerAction::parse("nope"), None);
    }

    #[test]
    fn round_trips_canonical_name() {
        for action in [
            RemotePowerAction::Reboot,
            RemotePowerAction::Shutdown,
            RemotePowerAction::Lock,
            RemotePowerAction::Logoff,
        ] {
            assert_eq!(RemotePowerAction::parse(action.as_str()), Some(action));
        }
    }
}
