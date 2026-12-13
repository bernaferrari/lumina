//! The installed host owns sharing and trust. Keep invitation secrets and
//! approval decisions in the shell panel that already owns the request.
use serde::Deserialize;
use std::process::{Command, Stdio};

#[derive(Clone, Debug, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Status {
    pub running: bool,
    pub service_active: bool,
    pub viewers: u64,
    pub video_state: Option<String>,
    pub nearby_enabled: bool,
    pub nearby_ready: bool,
    pub asking_count: u64,
}

impl Status {
    pub fn summary(&self) -> String {
        if !self.running {
            return if self.service_active {
                "Waiting for the sharing service"
            } else {
                "Sharing is off"
            }
            .into();
        }
        if self.video_state.as_deref() == Some("failed") {
            return "Screen capture failed. Check screen sharing permissions.".into();
        }
        match self.viewers {
            0 => "Ready for a connection".into(),
            1 => "1 device is watching".into(),
            n => format!("{n} devices are watching"),
        }
    }
}

#[derive(Clone, Debug, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Device {
    pub id: String,
    pub name: String,
    pub last_address: Option<String>,
    pub last_used_ms: Option<u64>,
}

impl Device {
    pub fn label(&self) -> String {
        let name = self.name.split_whitespace().collect::<Vec<_>>().join(" ");
        if name.is_empty() {
            "Unnamed device".into()
        } else {
            name.chars().take(80).collect()
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct Snapshot {
    pub status: Status,
    pub devices: Result<Vec<Device>>,
}

#[derive(Clone, Debug, PartialEq)]
pub enum Action {
    Share(bool),
    Nearby(bool),
    Forget(String),
    Panel,
    Viewer,
}

pub type Result<T> = std::result::Result<T, &'static str>;

// GNU coreutils is part of Omarchy. Apply the timeout to the process group,
// including any systemctl children, without blocking GPUI's foreground thread.
fn run(program: &str, args: &[&str]) -> Result<Vec<u8>> {
    let budget = if matches!(args, ["share", "status"] | ["share", "devices", "--json"]) {
        "5s"
    } else {
        "20s"
    };
    let output = Command::new("timeout")
        .args(["--kill-after=2s", budget, program])
        .args(args)
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .output()
        .map_err(|_| "Install GNU coreutils to run Lumina on Linux.")?;
    match output.status.code() {
        Some(0) => Ok(output.stdout),
        Some(124 | 137) => {
            Err("The host took too long to respond. Check its status and try again.")
        }
        _ if program == "omarchy-shell" => {
            Err("Open the Omarchy shell and enable the Lumina bar widget.")
        }
        Some(127) => Err("Install lumina-host-agent and make sure it is on PATH."),
        _ => Err("The host command failed. Run lumina-omarchy check for details."),
    }
}

pub fn read() -> Result<Snapshot> {
    let status = run("lumina-host-agent", &["share", "status"])?;
    let devices = run("lumina-host-agent", &["share", "devices", "--json"]);
    parse(&status, devices.as_deref().map_err(|error| *error))
}

fn parse(status: &[u8], devices: Result<&[u8]>) -> Result<Snapshot> {
    Ok(Snapshot {
        status: serde_json::from_slice(status)
            .map_err(|_| "Could not read sharing status. Check the host version.")?,
        // A damaged device list must never prevent someone from stopping sharing.
        devices: devices.and_then(|bytes| {
            serde_json::from_slice(bytes)
                .map_err(|_| "Could not read paired devices. Check the host version.")
        }),
    })
}

pub fn viewer_installed() -> bool {
    use std::os::unix::fs::PermissionsExt;
    std::env::var_os("PATH").is_some_and(|path| {
        std::env::split_paths(&path).any(|dir| {
            dir.join("lumina")
                .metadata()
                .is_ok_and(|file| file.is_file() && file.permissions().mode() & 0o111 != 0)
        })
    })
}

pub fn perform(action: Action) -> Result<()> {
    match action {
        Action::Share(on) => run(
            "lumina-host-agent",
            &["share", if on { "start" } else { "stop" }],
        )?,
        Action::Nearby(on) => run("lumina-omarchy", &["nearby", if on { "on" } else { "off" }])?,
        Action::Forget(id) => run("lumina-host-agent", &["share", "forget", "--", &id])?,
        Action::Panel => run("omarchy-shell", &["lumina", "open"])?,
        Action::Viewer => {
            let mut viewer = Command::new("lumina")
                .stdin(Stdio::null())
                .spawn()
                .map_err(|_| "Install the Lumina desktop viewer to connect to another computer.")?;
            std::thread::spawn(move || {
                let _ = viewer.wait();
            });
            return Ok(());
        }
    };
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    const STATUS: &[u8] = br#"{"running":true,"serviceActive":true,"nearbyReady":true,"nearbyEnabled":true,"viewers":1,"askingCount":0,"videoState":"ready"}"#;
    #[test]
    fn reads_host_contract_without_retaining_the_invitation() {
        let snapshot = parse(
            STATUS,
            Ok(br#"[{"id":"d1","name":"Phone\n  mini","pairedMs":0,"lastUsedMs":null}]"#),
        )
        .unwrap();
        assert_eq!(snapshot.devices.unwrap()[0].label(), "Phone mini");
        assert_eq!(snapshot.status.summary(), "1 device is watching");
        assert!(parse(b"{}", Ok(b"[]")).is_err());
        assert!(parse(STATUS, Ok(b"{}")).unwrap().devices.is_err());
    }
    #[test]
    fn capture_failure_and_startup_are_not_reported_as_ready() {
        let mut status = parse(STATUS, Ok(b"[]")).unwrap().status;
        status.video_state = Some("failed".into());
        assert!(status.summary().contains("failed"));
        status.running = false;
        assert!(status.summary().starts_with("Waiting"));
        status.service_active = false;
        assert_eq!(status.summary(), "Sharing is off");
    }
}
