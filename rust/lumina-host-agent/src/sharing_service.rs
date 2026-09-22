//! One per-user Linux sharing service, controlled identically by desktop and CLI.
use anyhow::{bail, Context, Result};
use clap::{Parser, Subcommand};
use serde::{Deserialize, Serialize};
use std::{
    fs,
    path::{Path, PathBuf},
    process::Command,
};

const UNIT: &str = "lumina-sharing.service";
#[derive(Parser)]
#[command(
    name = "lumina-host-agent sharing",
    about = "Share this Linux desktop (requires a graphical session and systemd --user)"
)]
struct Cli {
    #[command(subcommand)]
    action: Action,
}
#[derive(Subcommand)]
enum Action {
    /// Start sharing in the background. Closing the app does not stop sharing.
    Start {
        #[arg(last = true)]
        host_arguments: Vec<String>,
    },
    /// Stop sharing, retaining the identity and paired devices.
    Stop,
    /// Show actual service state (JSON is also used by the desktop app).
    Status,
    /// Choose whether this computer is announced on the local network.
    Nearby {
        #[arg(value_parser = ["on", "off"])]
        value: String,
    },
    /// Export a protected pairing file for a new viewer.
    Pair {
        #[arg(long)]
        address: String,
        #[arg(long)]
        output: PathBuf,
    },
}
#[derive(Serialize, Deserialize)]
#[serde(default)]
struct Config {
    nearby: bool,
    arguments: Vec<String>,
}
impl Default for Config {
    fn default() -> Self {
        Self {
            nearby: true,
            arguments: vec![],
        }
    }
}
fn base() -> Result<PathBuf> {
    Ok(dirs::config_dir()
        .context("Cannot locate user configuration directory")?
        .join("lumina/sharing"))
}
fn systemctl(args: &[&str]) -> Result<()> {
    let result = Command::new("systemctl")
        .arg("--user")
        .args(args)
        .output()
        .context("systemd user service manager is unavailable")?;
    if !result.status.success() {
        bail!("{}", String::from_utf8_lossy(&result.stderr).trim());
    }
    Ok(())
}
fn active() -> bool {
    Command::new("systemctl")
        .args(["--user", "is-active", "--quiet", UNIT])
        .status()
        .map(|s| s.success())
        .unwrap_or(false)
}
fn quote(value: &str) -> Result<String> {
    if value.contains(['\n', '\r', '\0']) {
        bail!("Service arguments cannot contain control characters");
    }
    Ok(format!(
        "\"{}\"",
        value
            .replace('\\', "\\\\")
            .replace('"', "\\\"")
            .replace('%', "%%")
            .replace('$', "$$")
    ))
}
fn private_write(path: &Path, bytes: &[u8]) -> Result<()> {
    use std::io::Write;
    let mut options = fs::OpenOptions::new();
    options.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    options.open(path)?.write_all(bytes)?;
    Ok(())
}
fn save(base: &Path, config: &Config) -> Result<()> {
    private_write(&base.join("config.json"), &serde_json::to_vec(config)?)
}
fn managed_arguments(base: &Path) -> Vec<String> {
    [
        "--identity-dir",
        "identity",
        "--trust-store",
        "identity/device-trust.json",
        "--device-password-file",
        "password",
        "--cert-out",
        "host-cert.der",
        "--sharing-state",
        "state.json",
    ]
    .chunks(2)
    .flat_map(|pair| {
        [
            pair[0].to_string(),
            base.join(pair[1]).to_string_lossy().into_owned(),
        ]
    })
    .collect()
}
fn install(base: &Path, config: &Config) -> Result<()> {
    let binary = std::env::current_exe()?;
    let mut arguments = config.arguments.clone();
    arguments.extend(managed_arguments(base));
    if !config.nearby {
        arguments.push("--no-nearby".into());
    }
    let command = std::iter::once(binary.to_string_lossy().into_owned())
        .chain(arguments)
        .map(|s| quote(&s))
        .collect::<Result<Vec<_>>>()?
        .join(" ");
    let unit_dir = dirs::config_dir()
        .context("Missing config directory")?
        .join("systemd/user");
    fs::create_dir_all(&unit_dir)?;
    fs::write(unit_dir.join(UNIT), format!("[Unit]\nDescription=Lumina desktop sharing\nAfter=graphical-session.target\nPartOf=graphical-session.target\n\n[Service]\nExecStart={command}\nRestart=on-failure\nWorkingDirectory={}\n", quote(&base.to_string_lossy())?))?;
    systemctl(&["daemon-reload"])
}
pub fn dispatch() -> Result<bool> {
    let arguments: Vec<String> = std::env::args().collect();
    if arguments.get(1).map(String::as_str) != Some("sharing") {
        return Ok(false);
    }
    let cli = Cli::parse_from(
        std::iter::once("lumina-host-agent sharing".to_owned())
            .chain(arguments.into_iter().skip(2)),
    );
    if !cfg!(target_os = "linux") {
        bail!("Background sharing services are supported on Linux. Use the desktop app on this platform.");
    }
    let base = base()?;
    let mut config = match fs::read(base.join("config.json")) {
        Ok(bytes) => serde_json::from_slice(&bytes)?,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Config::default(),
        Err(e) => return Err(e.into()),
    };
    match cli.action {
        Action::Status => {
            let running = active();
            let ready = running
                && fs::read(base.join("state.json"))
                    .ok()
                    .and_then(|b| serde_json::from_slice::<serde_json::Value>(&b).ok())
                    .and_then(|v| v["nearbyReady"].as_bool())
                    .unwrap_or(false);
            println!(
                "{}",
                serde_json::json!({"running": running, "nearbyEnabled": config.nearby, "nearbyReady": ready})
            );
        }
        Action::Stop => {
            systemctl(&["stop", UNIT])?;
        }
        Action::Nearby { value } => {
            if active() {
                bail!("Stop sharing before changing nearby visibility.");
            }
            fs::create_dir_all(&base)?;
            config.nearby = value == "on";
            save(&base, &config)?;
        }
        Action::Start { host_arguments } => {
            if active() {
                return Ok(true);
            }
            fs::create_dir_all(base.join("identity"))?;
            if !host_arguments.is_empty() {
                // Parse before persisting so typos cannot leave a broken service configuration.
                let mut test = vec!["lumina-host-agent".to_string()];
                test.extend(host_arguments.clone());
                let parsed = super::Args::try_parse_from(test)?;
                if parsed.device_password.is_some()
                    || parsed.device_password_file.is_some()
                    || parsed.relay_device_token.is_some()
                    || parsed.companion_only
                    || parsed.sharing_state.is_some()
                    || parsed.no_nearby
                {
                    bail!("Use managed sharing credentials and the nearby command; secret, companion, and internal options are not accepted here.");
                }
                config.arguments = host_arguments;
            }
            if !base.join("password").exists() {
                private_write(
                    &base.join("password"),
                    super::generate_device_credential()?.as_bytes(),
                )?;
            }
            save(&base, &config)?;
            install(&base, &config)?;
            let vars: Vec<&str> = [
                "DISPLAY",
                "WAYLAND_DISPLAY",
                "XDG_RUNTIME_DIR",
                "HYPRLAND_INSTANCE_SIGNATURE",
                "DBUS_SESSION_BUS_ADDRESS",
            ]
            .into_iter()
            .filter(|v| std::env::var_os(v).is_some())
            .collect();
            if !vars.is_empty() {
                let mut args = vec!["import-environment"];
                args.extend(vars);
                systemctl(&args)?;
            }
            let _ = fs::remove_file(base.join("state.json"));
            systemctl(&["start", UNIT])?;
            if !active() {
                bail!("Sharing did not start. Run journalctl --user -u lumina-sharing.service -n 50 --no-pager for details.");
            }
        }
        Action::Pair { address, output } => {
            if !base.join("password").exists() {
                bail!("Start sharing before creating a pairing file.");
            }
            let status = Command::new(std::env::current_exe()?)
                .args(managed_arguments(&base))
                .args(["--advertise-address", &address, "--export-pairing"])
                .arg(output)
                .status()?;
            if !status.success() {
                bail!("Could not create pairing file");
            }
        }
    }
    Ok(true)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn service_arguments_escape_systemd_expansion() {
        assert_eq!(quote("a%$\"\\b").unwrap(), "\"a%%$$\\\"\\\\b\"");
        assert!(quote("a\nb").is_err());
    }
    #[test]
    fn nearby_is_independent_of_access_credentials() {
        let c = Config::default();
        assert!(c.nearby);
        let args = managed_arguments(Path::new("/tmp/lumina"));
        assert!(args.contains(&"--device-password-file".to_string()));
        assert!(!args.contains(&"--device-password".to_string()));
    }
}
