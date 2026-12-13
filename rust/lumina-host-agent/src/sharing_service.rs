//! One per-user Linux sharing service, controlled identically by desktop and CLI.
use anyhow::{Context, Result, bail};
use clap::{Parser, Subcommand};
use serde::{Deserialize, Serialize};
use std::{
    fs,
    path::{Path, PathBuf},
    process::Command,
};

/// One CLI invocation owns one private credential file. Concurrent bar/CLI
/// requests must never read, replace, or delete another request's invitation.
struct PrintedPairingOutput(PathBuf);
impl PrintedPairingOutput {
    fn new(base: &Path) -> Result<Self> {
        let nonce = crate::pairing_cli::generate_device_credential()?.replace(['/', '+', '='], "");
        let path = base.join(format!("pairing-{nonce}.link"));
        let mut options = fs::OpenOptions::new();
        options.create_new(true).write(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        options.open(&path)?;
        Ok(Self(path))
    }
}
impl Drop for PrintedPairingOutput {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}

const UNIT: &str = "lumina-sharing.service";
#[derive(Parser)]
#[command(
    name = "lumina-host-agent share",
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
    /// Make a pairing link for a new device and print it.
    Pair {
        /// Address the other device should reach, as host:port. Detected when omitted:
        /// the local address and, when available, a Tailscale route for use away from home.
        #[arg(long)]
        address: Option<String>,
        /// Write the pairing link to this file instead of printing it.
        #[arg(long)]
        output: Option<PathBuf>,
        /// Print only the link, for scripts and the Omarchy bar panel.
        #[arg(long)]
        plain: bool,
    },
    /// List the devices that can connect, newest use first.
    Devices {
        /// One JSON array, for the desktop app and the Omarchy bar panel.
        #[arg(long)]
        json: bool,
    },
    /// Answer the device asking to connect: decline, view (view only), control (view,
    /// keyboard, mouse, clipboard) or files (control plus file transfer).
    Answer {
        #[arg(value_parser = ["decline", "view", "control", "files", "allow"])]
        answer: String,
        /// Only answer this displayed request, even if another device asks later.
        #[arg(long)]
        request_id: Option<String>,
    },
    /// Stop a device from connecting. Its open session ends within seconds.
    Forget {
        /// The device id shown by `share devices`.
        device: String,
    },
}
#[derive(Serialize, Deserialize)]
#[serde(default)]
struct Config {
    nearby: bool,
    /// The computer's sound plays on the device, like every other remote desktop app.
    audio: bool,
    arguments: Vec<String>,
}
impl Default for Config {
    fn default() -> Self {
        Self {
            nearby: true,
            audio: true,
            arguments: fresh_arguments(&[]),
        }
    }
}

fn fresh_arguments(requested: &[String]) -> Vec<String> {
    let mut arguments = Vec::new();
    // Release builds have a tested software H.264 baseline. Selecting an
    // encoder explicitly still opts into that mode; loading a saved config
    // never applies these defaults to an existing installation.
    if cfg!(all(target_os = "linux", feature = "linux-software-h264")) {
        for (option, value) in [("--codec", "h264"), ("--encoder", "cpu")] {
            if !requested.iter().any(|argument| argument == option) {
                arguments.extend([option.to_owned(), value.to_owned()]);
            }
        }
    }
    arguments.extend_from_slice(requested);
    arguments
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
fn atomic_write(path: &Path, bytes: &[u8], mode: u32) -> Result<()> {
    use std::io::Write;
    use std::sync::atomic::{AtomicU64, Ordering};

    static TEMP_SEQUENCE: AtomicU64 = AtomicU64::new(0);
    let parent = path.parent().context("private path has no parent")?;
    let file_name = path
        .file_name()
        .context("private path has no file name")?
        .to_string_lossy();
    for _ in 0..32 {
        let sequence = TEMP_SEQUENCE.fetch_add(1, Ordering::Relaxed);
        let temporary = parent.join(format!(
            ".{file_name}.tmp-{}-{sequence}",
            std::process::id()
        ));
        let mut options = fs::OpenOptions::new();
        options.create_new(true).write(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(mode);
        }
        let mut file = match options.open(&temporary) {
            Ok(file) => file,
            Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(error) => return Err(error.into()),
        };
        let written = file.write_all(bytes).and_then(|()| file.sync_all());
        drop(file);
        if let Err(error) = written {
            let _ = fs::remove_file(&temporary);
            return Err(error.into());
        }
        match fs::rename(&temporary, path) {
            Ok(()) => return Ok(()),
            Err(error) => {
                let _ = fs::remove_file(&temporary);
                return Err(error.into());
            }
        }
    }
    bail!("could not allocate a temporary private-file name")
}

fn private_write(path: &Path, bytes: &[u8]) -> Result<()> {
    if fs::symlink_metadata(path)
        .map(|m| m.file_type().is_symlink())
        .unwrap_or(false)
    {
        bail!("Refusing a symbolic link for private sharing data");
    }
    atomic_write(path, bytes, 0o600)
}

#[cfg(test)]
pub(super) fn write_test_private_file(path: &Path, bytes: &[u8]) {
    private_write(path, bytes).unwrap();
}
fn save(base: &Path, config: &Config) -> Result<()> {
    private_write(&base.join("config.json"), &serde_json::to_vec(config)?)
}
fn managed_arguments(base: &Path) -> Vec<String> {
    let mut arguments: Vec<String> = [
        "--identity-dir",
        "identity",
        "--trust-store",
        "identity/device-trust.json",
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
    .collect();
    arguments.push("--require-pairing".to_owned());
    arguments
}
fn host_arguments(config: &Config, base: &Path) -> Vec<String> {
    let mut arguments: Vec<String> = config
        .arguments
        .iter()
        .filter(|argument| argument.as_str() != "--require-pairing")
        .cloned()
        .collect();
    // Like Chrome Remote Desktop: the pointer stays out of the video and its real image
    // is sent separately, so the viewer draws one pointer, at its own position, with no lag.
    if !arguments.iter().any(|argument| argument == "--cursor-mode") {
        arguments.extend(["--cursor-mode".to_owned(), "local".to_owned()]);
    }
    if config.audio && !arguments.iter().any(|argument| argument == "--audio") {
        arguments.push("--audio".to_owned());
    }
    arguments.extend(managed_arguments(base));
    if !config.nearby {
        arguments.push("--no-nearby".into());
    }
    arguments
}

/// Companion-permission flags forwarded from the persisted configuration to
/// the pairing export: the exported device grant carries only the scopes the
/// operator opted into, so a pairing file never promises more than the host
/// was configured to allow.
fn pairing_permission_arguments(arguments: &[String]) -> Vec<String> {
    let mut exported = Vec::new();
    let mut arguments = arguments.iter();
    while let Some(flag) = arguments.next() {
        match flag.as_str() {
            "--allow-app-launch" | "--allow-theme" | "--allow-system" => {
                exported.push(flag.clone())
            }
            // The name the computer shares under is the name the new device shows.
            "--host-name" | "--relay" | "--relay-device-id" | "--relay-routing-password-file" => {
                exported.push(flag.clone());
                if let Some(value) = arguments.next() {
                    exported.push(value.clone());
                }
            }
            _ => {}
        }
    }
    exported
}

fn systemd_unit_contents(command: &str, working_directory: &str) -> Result<String> {
    if working_directory.contains(['\n', '\r', '\0']) {
        bail!("Service working directory cannot contain control characters");
    }
    Ok(format!(
        "[Unit]\nDescription=Lumina desktop sharing\nAfter=graphical-session.target\nPartOf=graphical-session.target\nStartLimitIntervalSec=0\n\n[Service]\nExecStart={command}\nRestart=on-failure\nRestartSec=5\nWorkingDirectory={working_directory}\n\n[Install]\nWantedBy=graphical-session.target\n"
    ))
}

fn install(base: &Path, config: &Config) -> Result<()> {
    let binary = std::env::current_exe()?;
    let arguments = host_arguments(config, base);
    let command = std::iter::once(binary.to_string_lossy().into_owned())
        .chain(arguments)
        .map(|s| quote(&s))
        .collect::<Result<Vec<_>>>()?
        .join(" ");
    let unit_dir = dirs::config_dir()
        .context("Missing config directory")?
        .join("systemd/user");
    fs::create_dir_all(&unit_dir)?;
    // WorkingDirectory is a path directive, not an ExecStart argument. systemd
    // treats surrounding quotes as part of the path and rejects it as relative.
    let working_directory = base.to_string_lossy().replace('%', "%%");
    let unit = systemd_unit_contents(&command, &working_directory)?;
    atomic_write(&unit_dir.join(UNIT), unit.as_bytes(), 0o644)?;
    systemctl(&["daemon-reload"])
}

fn validate_arguments(arguments: &[String]) -> Result<()> {
    let valued = [
        "--bind",
        "--host-id",
        "--host-name",
        "--fps",
        "--bitrate-kbps",
        "--max-width",
        "--max-height",
        "--color-space",
        "--display",
        "--speed-preset",
        "--codec",
        "--encoder",
        "--cursor-mode",
        "--on-disconnect",
        "--idle-timeout-minutes",
        "--max-session-minutes",
        "--allow-cidr",
        "--relay",
        "--relay-device-id",
        "--relay-device-token-file",
        "--relay-routing-password-file",
    ];
    let boolean = [
        "--audio",
        "--allow-power-actions",
        "--allow-app-launch",
        "--allow-theme",
        "--allow-system",
        "--require-pairing",
        "--ask-to-connect",
    ];
    let mut iter = arguments.iter();
    while let Some(flag) = iter.next() {
        if boolean.contains(&flag.as_str()) {
            continue;
        }
        if !valued.contains(&flag.as_str()) {
            bail!("Unsupported sharing option: {flag}");
        }
        if iter.next().is_none() {
            bail!("Missing value for {flag}");
        }
    }
    Ok(())
}

fn validate_host_arguments(arguments: &[String]) -> Result<()> {
    validate_arguments(arguments)?;
    let parsed = super::Args::try_parse_from(
        std::iter::once("lumina-host-agent".to_owned()).chain(arguments.iter().cloned()),
    )?;
    if parsed.device_password.is_some()
        || parsed.device_password_file.is_some()
        || parsed.relay_device_token.is_some()
        || parsed.companion_only
        || parsed.sharing_state.is_some()
        || parsed.no_nearby
    {
        bail!(
            "Use managed sharing credentials and the nearby command; secret, companion, and internal options are not accepted here."
        );
    }
    Ok(())
}

pub fn dispatch() -> Result<bool> {
    let arguments: Vec<String> = std::env::args().collect();
    // `share` is the verb; `sharing` stays for installed services and older apps.
    if !matches!(
        arguments.get(1).map(String::as_str),
        Some("share" | "sharing")
    ) {
        return Ok(false);
    }
    let cli = Cli::parse_from(
        std::iter::once("lumina-host-agent share".to_owned()).chain(arguments.into_iter().skip(2)),
    );
    if !cfg!(target_os = "linux") {
        bail!(
            "Background sharing services are supported on Linux. Use the desktop app on this platform."
        );
    }
    let base = base()?;
    // Serialize service mutations with updates. Read-only status stays available
    // while the installer holds its exclusive gate and checks the new process.
    let _update_guard = if matches!(
        cli.action,
        Action::Start { .. } | Action::Stop | Action::Nearby { .. }
    ) {
        Some(crate::update_guard::UpdateGuard::connection()?)
    } else {
        None
    };
    let (mut config, fresh) = match fs::read(base.join("config.json")) {
        Ok(bytes) => (serde_json::from_slice(&bytes)?, false),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => (Config::default(), true),
        Err(e) => return Err(e.into()),
    };
    match cli.action {
        Action::Status => {
            let process_active = active();
            let pid = Command::new("systemctl")
                .args(["--user", "show", "--property=MainPID", "--value", UNIT])
                .output()
                .ok()
                .and_then(|o| String::from_utf8(o.stdout).ok())
                .and_then(|s| s.trim().parse::<u64>().ok());
            let state = fs::read(base.join("state.json"))
                .ok()
                .and_then(|b| serde_json::from_slice::<serde_json::Value>(&b).ok());
            let running = process_active
                && pid.filter(|p| *p > 0) == state.as_ref().and_then(|v| v["pid"].as_u64())
                && pid.is_some();
            let live = state.as_ref().filter(|_| running);
            let ready = live
                .and_then(|v| v["nearbyReady"].as_bool())
                .unwrap_or(false);
            println!(
                "{}",
                serde_json::json!({
                    "running": running,
                    "serviceActive": process_active,
                    "updateGuard": live.and_then(|v| v["updateGuard"].as_bool()).unwrap_or(false),
                    "version": live.and_then(|v| v["version"].as_str()),
                    "nearbyEnabled": config.nearby,
                    "nearbyReady": ready,
                    "port": status_port(live, &config.arguments),
                    "fingerprint": live.and_then(|v| v["fingerprint"].as_str()),
                    "viewers": live.and_then(|v| v["viewers"].as_u64()).unwrap_or(0),
                    "videoState": live.and_then(|v| v["videoState"].as_str()),
                    // The device waiting longest, for the bar panel; it answers one at a time.
                    "asking": super::access_request::pending_question(&base).filter(|_| running),
                    "askingCount": if running { super::access_request::pending_questions(&base).len() } else { 0 },
                })
            );
        }
        Action::Stop => {
            systemctl(&["stop", UNIT])?;
            // Off means off: it doesn't come back at the next login either.
            systemctl(&["disable", UNIT])?;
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
                config.arguments = if fresh {
                    fresh_arguments(&host_arguments)
                } else {
                    host_arguments
                };
            }
            // Parse before persisting so typos cannot leave a broken service configuration.
            validate_host_arguments(&config.arguments)?;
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
            // On means on: sharing comes back by itself at every login until it's turned off.
            systemctl(&["enable", UNIT])?;
            systemctl(&["start", UNIT])?;
            if !active() {
                bail!(
                    "Sharing did not start. Run journalctl --user -u lumina-sharing.service -n 50 --no-pager for details."
                );
            }
        }
        Action::Pair {
            address,
            output,
            plain,
        } => {
            let (address, tailscale_ip) = match address {
                Some(address) => (address, None),
                None => detect_pairing_address(sharing_port(&config.arguments)).ok_or_else(|| {
                    anyhow::anyhow!("Couldn't find this computer's network address. Pass it with --address host:port.")
                })?,
            };
            let printed = output.is_none();
            let temporary = printed
                .then(|| PrintedPairingOutput::new(&base))
                .transpose()?;
            let (output, _temporary) = match output {
                Some(path) => (path, None),
                None => {
                    let temporary =
                        temporary.context("printed pairing output was not allocated")?;
                    (temporary.0.clone(), Some(temporary))
                }
            };
            if ![
                "identity/host-cert.der",
                "identity/host-key.der",
                "identity/device-trust.json",
            ]
            .iter()
            .all(|path| base.join(path).is_file())
            {
                bail!(
                    "Start sharing and wait for its identity to be ready before creating a pairing file."
                );
            }
            expire_unscanned_codes(&base);
            let device_id = format!(
                "viewer-{}",
                crate::pairing_cli::generate_device_credential()?.replace(['/', '+', '='], "")
            );
            let mut export = Command::new(std::env::current_exe()?);
            if let Some(ip) = tailscale_ip {
                export.arg("--pairing-tailscale-ip").arg(ip.to_string());
            }
            let status = export
                .args(managed_arguments(&base))
                .args(pairing_permission_arguments(&config.arguments))
                .args([
                    "--pairing-device-id",
                    &device_id,
                    "--advertise-address",
                    &address,
                    "--export-pairing",
                ])
                .arg(&output)
                .output()?;
            if !status.status.success() {
                std::io::Write::write_all(&mut std::io::stderr(), &status.stderr)?;
                bail!(
                    "Couldn't create a pairing link. Is sharing running? Check with: lumina-host-agent share status"
                );
            }
            super::device_activity::code_made(&base.join("identity/device-trust.json"), &device_id);
            if printed {
                // The link is the credential: show it once and keep no copy on disk.
                let link = fs::read_to_string(&output)?;
                if plain {
                    println!("{}", link.trim());
                    return Ok(true);
                }
                println!(
                    "Paste this into Lumina on the other device (Add computer › Address or invitation):\n\n{}\n\nIt reaches {address}. Anyone with this link can connect, so send it privately.",
                    link.trim()
                );
            } else {
                println!("Pairing link written to {}", output.display());
            }
        }
        Action::Devices { json } => {
            expire_unscanned_codes(&base);
            let devices = paired_devices(&base)?;
            if json {
                println!("{}", serde_json::to_string(&devices)?);
            } else if devices.is_empty() {
                println!("No devices are paired yet. Pair one with: lumina-host-agent share pair");
            } else {
                for device in &devices {
                    let used = device
                        .last_used_ms
                        .map(|ms| format!("last used {}", relative_time(ms)))
                        .unwrap_or_else(|| "last use unavailable".into());
                    let from = device
                        .last_address
                        .as_deref()
                        .map(|a| format!(" from {a}"))
                        .unwrap_or_default();
                    println!("{}  ({used}{from})\n  id: {}", device.name, device.id);
                }
            }
        }
        Action::Answer { answer, request_id } => {
            let grant = super::access_request::Grant::parse(&answer)
                .ok_or_else(|| anyhow::anyhow!("Answer decline, view, control or files."))?;
            let questions = super::access_request::pending_questions(&base);
            let question = match request_id.as_deref() {
                Some(id) => questions
                    .into_iter()
                    .find(|question| question.id == id)
                    .ok_or_else(|| {
                        anyhow::anyhow!(
                            "That request has ended. Check the new device before answering."
                        )
                    })?,
                None => questions
                    .into_iter()
                    .next()
                    .ok_or_else(|| anyhow::anyhow!("No device is asking to connect right now."))?,
            };
            super::access_request::write_answer(&base, &question.id, grant)?;
        }
        Action::Forget { device } => {
            let status = Command::new(std::env::current_exe()?)
                .args(managed_arguments(&base))
                .args(["--revoke-device", &device])
                .output()?;
            if !status.status.success() {
                bail!(
                    "No paired device has the id {device}. See them with: lumina-host-agent share devices"
                );
            }
            println!("Forgot {device}. It can no longer connect.");
        }
    }
    Ok(true)
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PairedDevice {
    id: String,
    name: String,
    paired_ms: u64,
    last_used_ms: Option<u64>,
    last_address: Option<String>,
}

/// Active devices with what they call themselves and when they last connected.
fn paired_devices(base: &Path) -> Result<Vec<PairedDevice>> {
    let identity = base.join("identity");
    let trust = identity.join("device-trust.json");
    if !trust.is_file() {
        return Ok(Vec::new());
    }
    let certificate =
        fs::read(identity.join("host-cert.der")).context("This computer's identity is missing")?;
    let store = super::trust_store::DeviceTrustStore::load_or_migrate(&trust, &certificate, None)?;
    let activity = super::device_activity::load(&super::device_activity::activity_path(&trust));
    let mut devices: Vec<PairedDevice> = store
        .list()
        .filter(|device| device.status == super::trust_store::TrustStatus::Active)
        // A code on screen that nobody has scanned is not a device yet.
        .filter(|device| !activity.get(&device.device_id).is_some_and(super::device_activity::is_unscanned_code))
        .map(|device| {
            let seen = activity.get(&device.device_id).cloned().unwrap_or_default();
            let generic = device.display_name.is_empty() || device.display_name == "Paired device";
            PairedDevice {
                id: device.device_id.clone(),
                name: seen
                    .name
                    .filter(|_| generic)
                    .unwrap_or_else(|| if generic { "Unnamed device".into() } else { device.display_name.clone() }),
                paired_ms: device.created_at_ms,
                last_used_ms: seen.last_used_ms,
                last_address: seen.last_address,
            }
        })
        .collect();
    devices.sort_by_key(|device| {
        std::cmp::Reverse(device.last_used_ms.unwrap_or(0).max(device.paired_ms))
    });
    Ok(devices)
}

/// Pairing codes are credentials: one that was shown and never scanned stops working.
fn expire_unscanned_codes(base: &Path) {
    let trust = base.join("identity/device-trust.json");
    let activity = super::device_activity::load(&super::device_activity::activity_path(&trust));
    let expired = super::device_activity::expired_codes(&activity, super::now_millis());
    if expired.is_empty() {
        return;
    }
    let Ok(exe) = std::env::current_exe() else {
        return;
    };
    let mut gone = Vec::new();
    for id in expired {
        let deleted = Command::new(&exe)
            .args(managed_arguments(base))
            .args(["--delete-device", &id])
            .output()
            .is_ok_and(|output| output.status.success());
        if deleted {
            gone.push(id);
        }
    }
    super::device_activity::forget_records(&trust, &gone);
}

fn relative_time(epoch_ms: u64) -> String {
    let seconds = super::now_millis().saturating_sub(epoch_ms) / 1000;
    match seconds {
        0..=59 => "just now".into(),
        60..=3599 => format!("{} min ago", seconds / 60),
        3600..=86_399 => format!("{} h ago", seconds / 3600),
        _ => format!("{} days ago", seconds / 86_400),
    }
}
// Installers and the desktop read status even before the listener starts.
// A previous process may have left its state file behind on another port.
fn status_port(live: Option<&serde_json::Value>, arguments: &[String]) -> u16 {
    live.and_then(|state| state["port"].as_u64())
        .and_then(|port| u16::try_from(port).ok())
        .filter(|port| *port != 0)
        .unwrap_or_else(|| sharing_port(arguments))
}

/// The port sharing listens on: its configured --bind, else the default.
fn sharing_port(arguments: &[String]) -> u16 {
    arguments
        .windows(2)
        .find(|pair| pair[0] == "--bind")
        .and_then(|pair| pair[1].rsplit(':').next()?.parse().ok())
        .unwrap_or(4433)
}

/// Keep local scanning usable without a VPN and include a route for later travel.
fn detect_pairing_address(port: u16) -> Option<(String, Option<std::net::Ipv4Addr>)> {
    let tailscale = Command::new("tailscale")
        .args(["ip", "-4"])
        .output()
        .ok()
        .filter(|output| output.status.success())
        .and_then(|output| String::from_utf8(output.stdout).ok())
        .and_then(|text| {
            text.lines()
                .next()?
                .trim()
                .parse::<std::net::Ipv4Addr>()
                .ok()
        })
        .filter(|ip| matches!(ip.octets(), [100, 64..=127, _, _]));
    let local = || {
        // Connecting a UDP socket sends nothing; it only selects the outgoing interface.
        let socket = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
        socket.connect("192.0.2.1:9").ok()?;
        let ip = socket.local_addr().ok()?.ip();
        (!ip.is_loopback() && !ip.is_unspecified()).then(|| ip.to_string())
    };
    pairing_routes(local(), tailscale, port)
}

fn pairing_routes(
    local: Option<String>,
    tailscale: Option<std::net::Ipv4Addr>,
    port: u16,
) -> Option<(String, Option<std::net::Ipv4Addr>)> {
    let primary = local.or_else(|| tailscale.map(|ip| ip.to_string()))?;
    let alternate = tailscale.filter(|ip| ip.to_string() != primary);
    Some((format!("{primary}:{port}"), alternate))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    #[cfg(all(target_os = "linux", feature = "linux-software-h264"))]
    fn fresh_release_sharing_uses_software_h264() {
        let config = Config::default();
        let arguments = host_arguments(&config, Path::new("/tmp/lumina"));
        let parsed = crate::Args::try_parse_from(
            std::iter::once("lumina-host-agent".to_owned()).chain(arguments),
        )
        .unwrap();
        assert!(matches!(parsed.codec, crate::cli::HostCodec::H264));
        assert_eq!(parsed.encoder, "cpu");
        assert!(parsed.require_pairing);
        assert_eq!(parsed.fps, 60);

        // A first launch from the desktop may also specify picture settings.
        let arguments = fresh_arguments(&["--fps".into(), "30".into()]);
        let parsed = crate::Args::try_parse_from(
            std::iter::once("lumina-host-agent".to_owned()).chain(arguments),
        )
        .unwrap();
        assert!(matches!(parsed.codec, crate::cli::HostCodec::H264));
        assert_eq!(parsed.encoder, "cpu");
        assert_eq!(parsed.fps, 30);
    }

    #[test]
    fn explicit_encoder_and_codec_are_preserved_on_first_start() {
        let arguments = fresh_arguments(&[
            "--codec".into(),
            "h264".into(),
            "--encoder".into(),
            "auto".into(),
        ]);
        assert_eq!(arguments, vec!["--codec", "h264", "--encoder", "auto"]);
    }

    #[test]
    fn existing_encoder_configuration_is_not_changed_by_new_defaults() {
        for options in [
            vec![],
            vec!["--fps", "30"],
            vec!["--codec", "h265", "--encoder", "gpu"],
        ] {
            let saved = serde_json::json!({"nearby":true, "audio":true, "arguments":options});
            let loaded: Config = serde_json::from_value(saved).unwrap();
            assert_eq!(loaded.arguments, options);
            let rebuilt = host_arguments(&loaded, Path::new("/tmp/lumina"));
            let parsed = crate::Args::try_parse_from(
                std::iter::once("lumina-host-agent".to_owned()).chain(rebuilt),
            )
            .unwrap();
            if options.is_empty() || options[0] == "--fps" {
                assert!(matches!(parsed.codec, crate::cli::HostCodec::Av1));
                assert_eq!(parsed.encoder, "auto");
            } else {
                assert!(matches!(parsed.codec, crate::cli::HostCodec::H265));
                assert_eq!(parsed.encoder, "gpu");
            }
        }
    }

    #[test]
    fn managed_encoder_options_are_typed_and_reject_invalid_values() {
        for mode in ["cpu", "auto", "gpu"] {
            assert!(validate_host_arguments(&["--encoder".into(), mode.into()]).is_ok());
        }
        assert!(validate_host_arguments(&["--encoder".into(), "legacy".into()]).is_err());
        assert!(validate_host_arguments(&["--encoder".into()]).is_err());
        assert!(validate_host_arguments(&["--codec".into(), "unknown".into()]).is_err());
        assert!(validate_host_arguments(&["--identity-dir".into(), "/tmp/other".into()]).is_err());
    }
    #[test]
    fn automatic_pairing_preserves_both_networks_without_duplicates() {
        let ip = Some(std::net::Ipv4Addr::new(100, 107, 85, 3));
        assert_eq!(
            pairing_routes(Some("192.168.0.169".into()), ip, 4435),
            Some(("192.168.0.169:4435".into(), ip))
        );
        for local in [None, Some("100.107.85.3".into())] {
            assert_eq!(
                pairing_routes(local, ip, 4435),
                Some(("100.107.85.3:4435".into(), None))
            );
        }
        assert_eq!(pairing_routes(None, None, 4435), None);
    }

    #[test]
    fn status_uses_the_configured_port_until_the_current_listener_is_ready() {
        let args = ["--bind".into(), "0.0.0.0:4435".into()];
        assert_eq!(status_port(None, &args), 4435);
        for port in [0, 65536] {
            assert_eq!(
                status_port(Some(&serde_json::json!({"port":port})), &args),
                4435
            );
        }
        assert_eq!(
            status_port(Some(&serde_json::json!({"port":4480})), &args),
            4480
        );
        assert_eq!(status_port(None, &[]), 4433);
    }

    #[test]
    fn pairing_uses_the_configured_sharing_port() {
        assert_eq!(sharing_port(&[]), 4433);
        assert_eq!(
            sharing_port(&[
                "--fps".into(),
                "30".into(),
                "--bind".into(),
                "0.0.0.0:4600".into()
            ]),
            4600
        );
        assert_eq!(sharing_port(&["--bind".into(), "[::]:4700".into()]), 4700);
    }

    #[test]
    fn service_arguments_escape_systemd_expansion() {
        assert_eq!(quote("a%$\"\\b").unwrap(), "\"a%%$$\\\"\\\\b\"");
        assert!(quote("a\nb").is_err());
    }
    #[test]
    #[cfg(unix)]
    fn private_config_permissions_and_symlinks() {
        use std::os::unix::fs::{PermissionsExt, symlink};
        let dir = std::env::temp_dir().join(format!("lumina-sharing-test-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let path = dir.join("config.json");
        fs::write(&path, "old").unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o644)).unwrap();
        private_write(&path, b"new").unwrap();
        assert_eq!(
            fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            0o600
        );
        let link = dir.join("link");
        symlink(&path, &link).unwrap();
        assert!(private_write(&link, b"bad").is_err());
        assert_eq!(fs::read(&path).unwrap(), b"new");
        fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn managed_options_cannot_be_overridden() {
        assert!(validate_arguments(&["--identity-dir".into(), "/tmp/other".into()]).is_err());
        assert!(validate_arguments(&["--doctor".into()]).is_err());
        assert!(validate_arguments(&["--fps".into()]).is_err());
        assert!(validate_arguments(&["--fps".into(), "30".into(), "--audio".into()]).is_ok());
    }
    #[test]
    fn nearby_is_independent_of_access_credentials() {
        let c = Config::default();
        assert!(c.nearby);
        let args = managed_arguments(Path::new("/tmp/lumina"));
        assert!(
            args.contains(&"--require-pairing".to_string()),
            "the managed Linux listener must require independent pairing"
        );
        assert!(!args.contains(&"--device-password-file".to_string()));
        assert!(!args.contains(&"--device-password".to_string()));
    }
    #[test]
    fn companion_permission_flags_are_valid_sharing_options() {
        assert!(validate_arguments(&["--allow-app-launch".into()]).is_ok());
        assert!(validate_arguments(&["--ask-to-connect".into()]).is_ok());
        assert!(validate_arguments(&["--allow-theme".into()]).is_ok());
        assert!(validate_arguments(&["--allow-system".into()]).is_ok());
        assert!(
            validate_arguments(&[
                "--fps".into(),
                "30".into(),
                "--audio".into(),
                "--allow-app-launch".into(),
                "--allow-theme".into(),
                "--allow-system".into(),
            ])
            .is_ok()
        );
        // Unknown options stay rejected.
        assert!(validate_arguments(&["--watch-only".into()]).is_err());
    }
    #[test]
    fn companion_permission_flags_survive_config_reload_and_unit_rebuild() {
        let config = Config {
            nearby: false,
            audio: true,
            arguments: vec![
                "--fps".into(),
                "30".into(),
                "--allow-app-launch".into(),
                "--allow-theme".into(),
            ],
        };
        // A restart or binary upgrade loads config.json and rebuilds the
        // service unit from it; persisted permission flags must survive.
        let reloaded: Config =
            serde_json::from_slice(&serde_json::to_vec(&config).unwrap()).unwrap();
        assert_eq!(reloaded.arguments, config.arguments);
        let rebuilt = host_arguments(&reloaded, Path::new("/tmp/lumina"));
        assert!(rebuilt.contains(&"--allow-app-launch".to_string()));
        assert!(rebuilt.contains(&"--allow-theme".to_string()));
        assert!(!rebuilt.contains(&"--allow-system".to_string()));
        // A config written before the flags existed is preserved verbatim.
        let legacy: Config =
            serde_json::from_str(r#"{"nearby":true,"arguments":["--fps","30","--audio"]}"#)
                .unwrap();
        assert_eq!(legacy.arguments, vec!["--fps", "30", "--audio"]);
    }
    #[test]
    fn pairing_export_carries_only_persisted_permission_flags() {
        let persisted = [
            "--fps".to_owned(),
            "30".to_owned(),
            "--audio".to_owned(),
            "--allow-theme".to_owned(),
        ];
        let forwarded = pairing_permission_arguments(&persisted);
        assert_eq!(forwarded, vec!["--allow-theme".to_owned()]);
        assert!(pairing_permission_arguments(&["--fps".to_owned(), "30".to_owned()]).is_empty());
        // Composed with the host's export logic, a fresh pair grants exactly
        // the scopes forwarded from the persisted configuration.
        use clap::Parser as _;
        let parsed = crate::Args::try_parse_from(
            std::iter::once("lumina-host-agent".to_owned()).chain(forwarded),
        )
        .unwrap();
        assert_eq!(
            crate::pairing_cli::pairing_companion_scopes(
                parsed.allow_app_launch,
                parsed.allow_theme,
                parsed.allow_system
            ),
            vec!["theme".to_owned()]
        );
    }

    #[test]
    fn pairing_export_carries_the_registered_route_separately_from_endpoint_auth() {
        let persisted = [
            "--relay".to_owned(),
            "https://relay.example.test/".to_owned(),
            "--relay-device-id".to_owned(),
            "123456789".to_owned(),
            "--relay-routing-password-file".to_owned(),
            "/tmp/private-routing-only".to_owned(),
            "--relay-device-token-file".to_owned(),
            "/tmp/private-host-registration".to_owned(),
            "--allow-app-launch".to_owned(),
        ];
        let export = pairing_permission_arguments(&persisted);
        assert!(
            export.contains(&"--relay-device-id".to_owned()),
            "the actual service Pair command must preserve its registered routing identity"
        );
        assert!(export.contains(&"--relay".to_owned()));
        assert!(export.contains(&"--relay-routing-password-file".to_owned()));
        assert!(export.contains(&"--allow-app-launch".to_owned()));
        assert!(!export.contains(&"--relay-device-token-file".to_owned()));
        assert!(!export.contains(&"--device-password-file".to_owned()));
    }
    #[test]
    fn printed_pairing_requests_own_distinct_private_files() {
        #[cfg(unix)]
        use std::os::unix::fs::PermissionsExt;
        let base = std::env::temp_dir().join(format!("lumina-pair-output-{}", std::process::id()));
        fs::create_dir_all(&base).unwrap();
        let a = PrintedPairingOutput::new(&base).unwrap();
        let b = PrintedPairingOutput::new(&base).unwrap();
        assert_ne!(a.0, b.0);
        for (output, value) in [(&a, "first-private-link"), (&b, "second-private-link")] {
            fs::write(&output.0, value).unwrap();
            #[cfg(unix)]
            assert_eq!(
                fs::metadata(&output.0).unwrap().permissions().mode() & 0o777,
                0o600
            );
        }
        let a_path = a.0.clone();
        drop(a);
        assert!(!a_path.exists());
        assert_eq!(fs::read_to_string(&b.0).unwrap(), "second-private-link");
        let b_path = b.0.clone();
        drop(b);
        assert!(!b_path.exists());
        fs::remove_dir(&base).unwrap();
    }
    #[test]
    fn systemd_working_directory_rejects_control_characters() {
        assert!(systemd_unit_contents("/bin/true", "/tmp/lumina").is_ok());
        for directory in ["/tmp/lu\nmina", "/tmp/lu\rmina", "/tmp/lu\0mina"] {
            assert!(systemd_unit_contents("/bin/true", directory).is_err());
        }
    }

    #[test]
    #[cfg(unix)]
    fn private_write_replaces_atomically_with_private_permissions() {
        use std::os::unix::fs::PermissionsExt;
        let dir =
            std::env::temp_dir().join(format!("lumina-sharing-atomic-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let path = dir.join("config.json");
        private_write(&path, b"first").unwrap();
        private_write(&path, b"second").unwrap();
        assert_eq!(fs::read(&path).unwrap(), b"second");
        assert_eq!(
            fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            0o600
        );
        assert!(fs::read_dir(&dir).unwrap().all(|entry| {
            !entry
                .unwrap()
                .file_name()
                .to_string_lossy()
                .contains(".tmp-")
        }));
        fs::remove_dir_all(dir).unwrap();
    }
}
