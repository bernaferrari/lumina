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
        return;
    }

    #[cfg(target_os = "windows")]
    {
        let cmd = match action {
            DisconnectPowerAction::Lock => ("rundll32.exe", vec!["user32.dll,LockWorkStation"]),
            DisconnectPowerAction::Sleep => ("rundll32.exe", vec!["powrprof.dll,SetSuspendState", "0,1,0"]),
            DisconnectPowerAction::Shutdown => ("shutdown", vec!["/s", "/t", "0"]),
            DisconnectPowerAction::None => return,
        };
        let _ = Command::new(cmd.0).args(cmd.1).status();
        return;
    }

    #[cfg(target_os = "linux")]
    {
        let status = match action {
            DisconnectPowerAction::Lock => {
                Command::new("loginctl").arg("lock-session").status().or_else(|_| {
                    Command::new("xdg-screensaver").args(["lock"]).status()
                })
            }
            DisconnectPowerAction::Sleep => {
                Command::new("systemctl").args(["suspend"]).status().or_else(|_| {
                    Command::new("loginctl").args(["suspend"]).status()
                })
            }
            DisconnectPowerAction::Shutdown => Command::new("systemctl").args(["poweroff"]).status(),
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