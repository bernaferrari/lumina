//! Command-line configuration and typed capture choices.
use crate::relay_host;
use clap::{Parser, ValueEnum};
use lumina_core::capabilities::VideoCodec;
use std::net::SocketAddr;
use std::path::PathBuf;

#[derive(Debug, Clone, Copy, ValueEnum)]
pub(crate) enum HostCodec {
    Av1,
    Vp9,
    Vp8,
    H264,
    H265,
}

impl From<HostCodec> for VideoCodec {
    fn from(value: HostCodec) -> Self {
        match value {
            HostCodec::Av1 => VideoCodec::Av1,
            HostCodec::Vp9 => VideoCodec::Vp9,
            HostCodec::Vp8 => VideoCodec::Vp8,
            HostCodec::H264 => VideoCodec::H264,
            HostCodec::H265 => VideoCodec::H265,
        }
    }
}

/// What the host streams to viewers.
#[derive(Debug, Clone, Copy, ValueEnum, PartialEq, Eq)]
pub(crate) enum Source {
    /// Capture and stream the display (default).
    Screen,
    /// Deterministic synthetic frames sized --max-width x --max-height, for
    /// the headless end-to-end test. Exists only with `e2e-test-hooks`.
    #[cfg(feature = "e2e-test-hooks")]
    TestPattern,
}

/// Cursor presentation is independent of the screen encoder.
#[derive(Debug, Clone, Copy, ValueEnum, PartialEq, Eq)]
pub(crate) enum CursorMode {
    /// Include the host cursor where the capture backend supports it.
    Embedded,
    /// Omit the cursor from video; the viewer uses its immediate local pointer.
    /// Host cursor shapes and other viewers' pointer positions are not shown.
    Local,
}

#[derive(Parser)]
#[command(
    name = "lumina-host-agent",
    version = env!("CARGO_PKG_VERSION"),
    about = "Share this computer with Lumina",
    before_help = "Start here:\n  lumina-host-agent doctor          Check this machine; changes nothing (--json for scripts)\n  lumina-host-agent share start     Share in the background (systemd --user)\n  lumina-host-agent share pair      Pair a new viewer\n  lumina-host-agent share status    See what is running\n  lumina-host-agent share stop      Stop, keeping paired devices\n  lumina-host-agent companion       Phone controls for Omarchy, alongside Sunshine\n\nThe options below run the host in the foreground, for advanced setups.",
    after_help = "Examples:\n  Phone controls for an Omarchy desktop, alongside Sunshine:\n    lumina-host-agent companion --allow-theme\n  Share over Tailscale only:\n    lumina-host-agent --bind 100.64.0.10:4433 --no-nearby\n  A lighter stream for a slow link:\n    lumina-host-agent --fps 30 --bitrate-kbps 4000 --max-width 1280 --max-height 720"
)]
pub(crate) struct Args {
    /// Inspect Linux host prerequisites without starting capture or opening a listener.
    #[arg(long, hide = true)]
    pub(crate) doctor: bool,

    /// Verify CPU H.264 with synthetic pixels, without capture, identity or a listener.
    #[arg(long, hide = true)]
    pub(crate) probe_cpu_encoder: bool,

    /// Run semantic desktop controls alongside Sunshine, without capture or encoding.
    #[arg(long, conflicts_with_all = ["audio", "moq_relay", "relay"], hide = true)]
    pub(crate) companion_only: bool,

    /// Print the diagnostic report as JSON (requires --doctor).
    #[arg(long, requires = "doctor", hide = true)]
    pub(crate) doctor_json: bool,

    /// Address and UDP port to listen on.
    #[arg(long, default_value = "0.0.0.0:4433", help_heading = "Network")]
    pub(crate) bind: SocketAddr,

    /// Opt into the experimental bounded FEC media path for development acceptance.
    #[arg(long, hide = true)]
    pub(crate) experimental_video_datagrams: bool,

    /// Do not announce this host on the local network. Direct connections still work.
    #[arg(long, help_heading = "Network")]
    pub(crate) no_nearby: bool,

    /// Start sharing safely before enrollment; only independently paired
    /// devices may authenticate. Never enables anonymous development mode.
    #[arg(long, help_heading = "Identity and pairing")]
    pub(crate) require_pairing: bool,

    #[arg(long, hide = true)]
    pub(crate) sharing_state: Option<PathBuf>,

    /// Relay server URL, for connections that cannot reach this computer directly.
    #[arg(long, help_heading = "Relay")]
    pub(crate) relay: Option<String>,

    /// This computer's 9-digit ID on the relay.
    #[arg(long, help_heading = "Relay")]
    pub(crate) relay_device_id: Option<String>,

    /// Relay credential. Prefer --relay-device-token-file, which keeps it out of the process list.
    #[arg(long, help_heading = "Relay")]
    pub(crate) relay_device_token: Option<String>,

    /// Read the relay credential from a protected file.
    #[arg(long, conflicts_with = "relay_device_token", help_heading = "Relay")]
    pub(crate) relay_device_token_file: Option<PathBuf>,

    /// Private relay routing password. Used only by routing and pairing
    /// metadata; it never authenticates an endpoint or derives media keys.
    #[arg(long, help_heading = "Relay")]
    pub(crate) relay_routing_password_file: Option<PathBuf>,

    /// Stable identifier for this computer.
    #[arg(
        long,
        default_value = "lumina-host",
        help_heading = "Identity and pairing"
    )]
    pub(crate) host_id: String,

    /// Highest frame rate to stream.
    #[arg(long, default_value = "60", help_heading = "Picture and sound")]
    pub(crate) fps: u32,

    /// Target video bitrate in kilobits per second.
    #[arg(long, default_value = "12000", help_heading = "Picture and sound")]
    pub(crate) bitrate_kbps: u32,

    /// Largest picture width to stream; larger displays are scaled down.
    #[arg(long, default_value = "1920", help_heading = "Picture and sound")]
    pub(crate) max_width: u32,

    /// Largest picture height to stream; larger displays are scaled down.
    #[arg(long, default_value = "1080", help_heading = "Picture and sound")]
    pub(crate) max_height: u32,

    /// Capture and encoder metadata currently support SDR sRGB only.
    #[arg(long, default_value = "SRGB", value_parser = ["SRGB", "srgb"], help_heading = "Picture and sound")]
    pub(crate) color_space: String,

    /// Display to share, by index (see --doctor).
    #[arg(long, default_value = "0", help_heading = "Picture and sound")]
    pub(crate) display: usize,

    /// Stream source. Shipping builds only stream the screen.
    #[arg(long, value_enum, default_value_t = Source::Screen, hide = true)]
    pub(crate) source: Source,

    /// Record injected input as JSON lines here instead of driving the OS.
    /// Test-only: exists only with the `e2e-test-hooks` feature.
    #[cfg(feature = "e2e-test-hooks")]
    #[arg(long, hide = true)]
    pub(crate) test_input_log: Option<PathBuf>,

    /// Cursor presentation. Local avoids a delayed video cursor on desktop
    /// viewers; embedded also shows the host pointer to touch/watch-only viewers.
    #[arg(long, value_enum, default_value_t = CursorMode::Embedded, help_heading = "Picture and sound")]
    pub(crate) cursor_mode: CursorMode,

    /// Encoder acceleration. Auto tries hardware with same-codec CPU fallback;
    /// cpu never opens a GPU encoder; gpu reports an error if unavailable.
    #[arg(long, default_value = "auto", value_parser = ["auto", "cpu", "gpu"], help_heading = "Picture and sound")]
    pub(crate) encoder: String,

    /// rav1e speed 0 (best quality) – 10 (fastest). Default 10 for interactive remote desktop.
    #[arg(long, default_value = "10", help_heading = "Picture and sound")]
    pub(crate) speed_preset: u8,
    /// Video codec: AV1 (default, motion-adaptive rav1e), VP9, VP8, H264, or H265.
    /// H264 also supports CPU encode with linux-software-h264. Hardware paths
    /// use VideoToolbox on macOS, Media Foundation on Windows, or VAAPI on
    /// Linux with --features linux-vaapi. Unavailable encoders report an error.
    #[arg(long, value_enum, default_value_t = HostCodec::Av1, help_heading = "Picture and sound")]
    pub(crate) codec: HostCodec,

    /// Where to write this computer's public certificate for viewers to check.
    #[arg(
        long,
        default_value = "config/host-cert.der",
        help_heading = "Identity and pairing"
    )]
    pub(crate) cert_out: PathBuf,

    /// Directory containing the persistent host certificate and private key.
    #[arg(
        long,
        default_value = "config/host-identity",
        help_heading = "Identity and pairing"
    )]
    pub(crate) identity_dir: PathBuf,

    /// Atomic per-device trust record store. Missing stores migrate the legacy
    /// device-password-file into the reserved `legacy` record.
    #[arg(
        long,
        default_value = "config/host-identity/device-trust.json",
        help_heading = "Identity and pairing"
    )]
    pub(crate) trust_store: PathBuf,

    /// Write a local 0600 pairing profile and exit before starting the host.
    #[arg(long, help_heading = "Identity and pairing")]
    pub(crate) export_pairing: Option<PathBuf>,

    /// Validate a retained invitation against encrypted trust, without starting capture.
    #[arg(long, help_heading = "Identity and pairing")]
    pub(crate) check_pairing: Option<PathBuf>,

    /// Add a new independently revocable device record. Required for export.
    #[arg(long, help_heading = "Identity and pairing")]
    pub(crate) pairing_device_id: Option<String>,

    /// Readable name for the device being paired.
    #[arg(long, help_heading = "Identity and pairing")]
    pub(crate) pairing_device_name: Option<String>,

    /// Grant the exported device the `tunnels` scope. TCP tunnels also need
    /// --allow-tunnels on the running host; devices without this scope can
    /// never open tunnels.
    #[arg(
        long,
        requires = "export_pairing",
        help_heading = "Identity and pairing"
    )]
    pub(crate) pairing_allow_tunnels: bool,

    /// Revoke one device record and exit without starting the host.
    #[arg(long, help_heading = "Identity and pairing")]
    pub(crate) revoke_device: Option<String>,

    /// Delete one device record and exit without starting the host.
    #[arg(long, help_heading = "Identity and pairing")]
    pub(crate) delete_device: Option<String>,

    /// Rotate one device credential and exit. A freshly generated credential
    /// is printed once; one read from --rotation-credential-file never is.
    #[arg(long, help_heading = "Identity and pairing")]
    pub(crate) rotate_device: Option<String>,

    /// Read the new credential from this private (0600) file instead of
    /// generating one. It must carry at least 32 bytes of random key
    /// material, base64- or hex-encoded (e.g. `openssl rand -base64 32`).
    #[arg(long, help_heading = "Identity and pairing")]
    pub(crate) rotation_credential_file: Option<PathBuf>,

    /// Explicit address placed in exported pairing profiles.
    #[arg(long, help_heading = "Network")]
    pub(crate) advertise_address: Option<String>,

    /// Additional route included by automatic sharing invitations, using the same port.
    #[arg(long, hide = true, requires = "export_pairing")]
    pub(crate) pairing_tailscale_ip: Option<std::net::Ipv4Addr>,

    /// Name viewers see for this computer. Defaults to its hostname.
    #[arg(
        long,
        default_value_t = default_host_name(),
        help_heading = "Identity and pairing"
    )]
    pub(crate) host_name: String,

    /// Let unpaired devices ask for access. Off by default; the owner must compare both codes.
    #[arg(long, help_heading = "Session rules")]
    pub(crate) ask_to_connect: bool,

    /// Action when the viewer disconnects: none, lock, sleep, shutdown. None by default:
    /// a locked screen can't be captured, so a dropped connection would lock you out.
    #[arg(long, default_value = "none", help_heading = "Session rules")]
    pub(crate) on_disconnect: String,

    /// Inspect or migrate old credentials; retained records cannot authenticate.
    #[arg(long, hide = true)]
    pub(crate) device_password: Option<String>,

    /// Read an old migration credential; it cannot authenticate an endpoint.
    #[arg(long, hide = true, conflicts_with = "device_password")]
    pub(crate) device_password_file: Option<PathBuf>,

    /// Capture and stream system audio to viewers (off by default).
    #[arg(long, default_value_t = false, help_heading = "Picture and sound")]
    pub(crate) audio: bool,

    /// Loopback MoQT relay URL for anonymous development media (for example `https://127.0.0.1:4443/`).
    #[arg(long, help_heading = "Relay", value_parser = crate::moq_publish::loopback_relay_url)]
    pub(crate) moq_relay: Option<url::Url>,
    /// Maximum simultaneous viewers per transport (direct QUIC or relay). 0 disables new viewers.
    #[arg(long, default_value_t = relay_host::DEFAULT_MAX_VIEWERS, help_heading = "Network")]
    pub(crate) max_viewers: usize,

    /// Path to a SQLite file for structured audit logging of security-relevant
    /// events (viewer connect/disconnect, auth, transfers, clipboard, input).
    /// Omit to disable persistence (events are still emitted via tracing).
    #[arg(long, help_heading = "Session rules")]
    pub(crate) audit_log: Option<PathBuf>,

    /// Restrict direct (QUIC) viewer connections to these CIDR ranges.
    /// Repeatable, e.g. `--allow-cidr 192.168.1.0/24 --allow-cidr 10.0.0.0/8`.
    /// Empty (default) allows any source address (backward compatible).
    #[arg(long = "allow-cidr", value_name = "CIDR", help_heading = "Network")]
    pub(crate) allow_cidr: Vec<String>,

    /// Largest single file a viewer may upload, e.g. 16G or 500M (binary units).
    /// Folder uploads count each file. 0 refuses every upload.
    #[arg(
        long,
        value_name = "SIZE",
        default_value = "16G",
        value_parser = parse_byte_size,
        help_heading = "Session rules"
    )]
    pub(crate) max_upload_file_size: u64,

    /// Total a viewer connection may upload, counting partial files that were
    /// cancelled or failed. Folder uploads count against the same total.
    #[arg(
        long,
        value_name = "SIZE",
        default_value = "64G",
        value_parser = parse_byte_size,
        help_heading = "Session rules"
    )]
    pub(crate) max_upload_session_size: u64,

    /// Free disk space every upload must leave behind. Default: 5% of the disk,
    /// at least 1G and at most 4G. Checked at start and again every 64M.
    #[arg(
        long,
        value_name = "SIZE",
        value_parser = parse_byte_size,
        help_heading = "Session rules"
    )]
    pub(crate) upload_free_space_reserve: Option<u64>,

    /// Hard cap on a single viewer session, in minutes. 0 (default) = unlimited.
    #[arg(long, default_value_t = 0, help_heading = "Session rules")]
    pub(crate) max_session_minutes: u64,

    /// Disconnect a viewer after this many minutes with no remote input.
    /// 0 (default) = unlimited.
    #[arg(long, default_value_t = 0, help_heading = "Session rules")]
    pub(crate) idle_timeout_minutes: u64,

    /// Allow viewers to trigger remote power actions (reboot / shutdown / lock /
    /// logoff) over the control channel. Off by default for safety — the host
    /// operator opts in to expose this privileged surface.
    #[arg(long, default_value_t = false, help_heading = "Omarchy companion")]
    pub(crate) allow_power_actions: bool,

    /// Let paired viewers launch apps from the companion menu. Opt-in by the
    /// host operator: off by default, and even when on, only devices whose
    /// pairing export includes the `app_launch` scope can use it.
    #[arg(long, default_value_t = false, help_heading = "Omarchy companion")]
    pub(crate) allow_app_launch: bool,

    /// Let paired viewers switch the host's theme from the companion deck.
    /// Opt-in by the host operator: off by default, and also gated by the
    /// device's `theme` pairing scope.
    #[arg(long, default_value_t = false, help_heading = "Omarchy companion")]
    pub(crate) allow_theme: bool,

    /// Let paired viewers run host system controls from the companion deck.
    /// Opt-in by the host operator: off by default, and also gated by the
    /// device's `system` pairing scope.
    #[arg(long, default_value_t = false, help_heading = "Omarchy companion")]
    pub(crate) allow_system: bool,

    /// Disable all remote keyboard, pointer, and scroll-control input.
    #[arg(long, default_value_t = false, help_heading = "Session rules")]
    pub(crate) watch_only: bool,

    /// Disable bidirectional clipboard synchronization at the host boundary.
    #[arg(long, default_value_t = false, help_heading = "Session rules")]
    pub(crate) disable_clipboard: bool,

    /// Disable remote directory browsing and file upload/download.
    #[arg(long, default_value_t = false, help_heading = "Session rules")]
    pub(crate) disable_file_transfer: bool,

    /// Allow TCP tunnel streams. Off by default because this exposes the
    /// host's network reachability to the viewer. Only devices paired with
    /// the `tunnels` scope (--pairing-allow-tunnels) may open tunnels.
    #[arg(long, default_value_t = false, help_heading = "Session rules")]
    pub(crate) allow_tunnels: bool,

    /// Addresses a tunnel may reach, as an address or CIDR range with an
    /// optional port (`10.0.0.0/8`, `192.168.1.5:22`, `[fd00::/8]:443`).
    /// Repeatable. Without it, tunnels reach only this host's loopback
    /// services. Checked against every resolved address.
    #[arg(
        long = "tunnel-allow",
        value_name = "RANGE[:PORT]",
        help_heading = "Session rules"
    )]
    pub(crate) tunnel_allow: Vec<String>,

    /// Allow viewers to start a VPN tunnel (TUN/TAP over QUIC). Off by default.
    /// VPN requires the `vpn` cargo feature at build time and root/admin
    /// privileges (CAP_NET_ADMIN on Linux, sudo on macOS) at runtime; when those
    /// are absent the host refuses a VPN request with an audit record instead of
    /// crashing.
    #[arg(long, default_value_t = false, help_heading = "Session rules")]
    pub(crate) enable_vpn: bool,
}

/// The command line's verbs (`doctor`, `companion`) are spellings of the
/// foreground flags they lead to, so both forms keep working.
pub(crate) fn verbs_to_flags(
    argv: impl IntoIterator<Item = std::ffi::OsString>,
) -> Vec<std::ffi::OsString> {
    let mut argv: Vec<std::ffi::OsString> = argv.into_iter().collect();
    match argv.get(1).and_then(|verb| verb.to_str()) {
        Some("doctor") => {
            argv[1] = "--doctor".into();
            for argument in argv.iter_mut().skip(2) {
                if argument == "--json" {
                    *argument = "--doctor-json".into();
                }
            }
        }
        Some("companion") => argv[1] = "--companion-only".into(),
        _ => {}
    }
    argv
}

/// Bytes, optionally with a binary unit: `4096`, `512K`, `500M`, `16G`, `1T`
/// (`KiB`/`MiB`/`GiB`/`TiB` and a trailing `B` are accepted too).
pub(crate) fn parse_byte_size(value: &str) -> Result<u64, String> {
    let trimmed = value.trim();
    let digits = trimmed
        .find(|ch: char| !ch.is_ascii_digit())
        .unwrap_or(trimmed.len());
    let (number, unit) = trimmed.split_at(digits);
    let number: u64 = number
        .parse()
        .map_err(|_| format!("`{value}` is not a size such as 16G or 500M"))?;
    let shift = match unit.trim().to_ascii_uppercase().as_str() {
        "" | "B" => 0,
        "K" | "KB" | "KIB" => 10,
        "M" | "MB" | "MIB" => 20,
        "G" | "GB" | "GIB" => 30,
        "T" | "TB" | "TIB" => 40,
        _ => return Err(format!("`{value}` has an unknown unit; use K, M, G or T")),
    };
    number
        .checked_mul(1u64 << shift)
        .ok_or_else(|| format!("`{value}` is too large"))
}

impl Args {
    /// The upload budgets for every viewer connection this host accepts.
    pub(crate) fn upload_limits(&self) -> lumina_core::file_transfer::UploadLimits {
        lumina_core::file_transfer::UploadLimits::host_default()
            .with_max_file_bytes(self.max_upload_file_size)
            .with_max_session_bytes(self.max_upload_session_size)
            .with_free_space_reserve(self.upload_free_space_reserve)
    }
}

/// The computer's own name, as people already know it: the hostname, else a neutral default.
fn default_host_name() -> String {
    let from_os = std::process::Command::new("hostname")
        .output()
        .ok()
        .filter(|output| output.status.success())
        .and_then(|output| String::from_utf8(output.stdout).ok())
        .map(|name| name.trim().trim_end_matches(".local").to_owned());
    from_os
        .filter(|name| !name.is_empty() && name.len() <= 63 && !name.chars().any(char::is_control))
        .map(|name| display_host_name(&name))
        .unwrap_or_else(|| "Lumina Host".to_owned())
}

/// Host names are usually lowercase ("omarchy"); people read "Omarchy".
fn display_host_name(name: &str) -> String {
    let mut chars = name.chars();
    match chars.next() {
        Some(first) if name.chars().all(|c| !c.is_uppercase()) => {
            first.to_uppercase().chain(chars).collect()
        }
        _ => name.to_owned(),
    }
}

#[cfg(test)]
mod upload_limit_tests {
    use super::{Args, parse_byte_size};
    use clap::Parser;
    use lumina_core::file_transfer::{
        DEFAULT_MAX_UPLOAD_FILE_BYTES, DEFAULT_MAX_UPLOAD_SESSION_BYTES,
    };

    #[test]
    fn sizes_accept_plain_bytes_and_binary_units() {
        assert_eq!(parse_byte_size("4096"), Ok(4096));
        assert_eq!(parse_byte_size("512K"), Ok(512 << 10));
        assert_eq!(parse_byte_size("500m"), Ok(500 << 20));
        assert_eq!(parse_byte_size("16GiB"), Ok(16 << 30));
        assert_eq!(parse_byte_size("1T"), Ok(1 << 40));
        assert_eq!(parse_byte_size("0"), Ok(0));
        for bad in ["", "G", "1.5G", "-1", "10X", "99999999999T"] {
            assert!(parse_byte_size(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn upload_limits_default_and_follow_the_flags() {
        let defaults = Args::parse_from(["lumina-host-agent"]).upload_limits();
        assert_eq!(defaults.max_file_bytes, DEFAULT_MAX_UPLOAD_FILE_BYTES);
        assert_eq!(defaults.max_session_bytes, DEFAULT_MAX_UPLOAD_SESSION_BYTES);
        assert_eq!(defaults.free_space_reserve, None);
        assert!(defaults.has_free_space_check());
        let configured = Args::parse_from([
            "lumina-host-agent",
            "--max-upload-file-size",
            "2G",
            "--max-upload-session-size",
            "3G",
            "--upload-free-space-reserve",
            "512M",
        ])
        .upload_limits();
        assert_eq!(configured.max_file_bytes, 2 << 30);
        assert_eq!(configured.max_session_bytes, 3 << 30);
        assert_eq!(configured.free_space_reserve, Some(512 << 20));
    }
}

#[cfg(test)]
mod verb_tests {
    use super::verbs_to_flags;

    fn rewrite(args: &[&str]) -> Vec<String> {
        verbs_to_flags(args.iter().map(std::ffi::OsString::from))
            .into_iter()
            .map(|argument| argument.into_string().unwrap())
            .collect()
    }

    #[test]
    fn verbs_are_spellings_of_their_flags() {
        assert_eq!(rewrite(&["agent", "doctor"]), ["agent", "--doctor"]);
        assert_eq!(
            rewrite(&["agent", "doctor", "--json"]),
            ["agent", "--doctor", "--doctor-json"]
        );
        assert_eq!(
            rewrite(&["agent", "companion", "--allow-theme"]),
            ["agent", "--companion-only", "--allow-theme"]
        );
    }

    #[test]
    fn flags_and_other_arguments_pass_through() {
        assert_eq!(rewrite(&["agent", "--doctor"]), ["agent", "--doctor"]);
        assert_eq!(
            rewrite(&["agent", "--bind", "doctor"]),
            ["agent", "--bind", "doctor"]
        );
        assert_eq!(rewrite(&["agent"]), ["agent"]);
    }
}
