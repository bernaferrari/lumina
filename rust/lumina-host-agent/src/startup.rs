//! Host startup steps that run once before the listener accepts viewers.

use std::path::{Path, PathBuf};
use std::sync::Arc;

use ipnet::IpNet;
use lumina_capture::CapturedFrame;
use lumina_core::capabilities::VideoCodec;
use lumina_core::file_transfer::{set_host_upload_limits, set_private_incoming_directory};
use lumina_crypto::keys::KeyPair;
use lumina_encode::MotionMetrics;
use lumina_encode::video::{
    EncodedVideoFrame, EncoderPreference, VideoEncoderBackend, VideoEncoderConfig,
};
use lumina_transport::quic::{QuicConfig, QuicServer};
use lumina_transport::relay::{RelayConfig, RelayConnector};
use lumina_transport::tls;
use tokio::sync::broadcast;
use tracing::{info, warn};
use tracing_subscriber::EnvFilter;

use crate::capture_fanout::CaptureFanout;
use crate::capture_policy::capture_worker_exit_status;
use crate::capture_worker::run_shared_capture_loop;
use crate::cli::Args;
use crate::display_selection::DisplaySelection;
use crate::pairing_cli::read_private_credential;
use crate::sharing_state::{SharingState, VideoServiceStatus};
use crate::stream_runtime::StreamRuntimeConfig;
use crate::trust_store::{DeviceTrustStore, LiveTrustState, TrustedCredential};
use crate::viewer_video::{ViewerVideo, ViewerVideoFactory};
use crate::{
    access_request, audio_capture, audit, control, device_activity, doctor, encoder_runtime,
    moq_publish, session_limits,
};

/// Installs the process-wide crypto provider and the log subscriber.
pub(crate) fn init_process() -> anyhow::Result<()> {
    // rustls 0.23 requires an explicit process-level CryptoProvider when both
    // ring and aws-lc-rs may be pulled transitively (reqwest/quinn/webrtc).
    let _ = rustls::crypto::ring::default_provider().install_default();
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::from_default_env().add_directive("lumina=info".parse()?))
        .init();
    Ok(())
}

/// Live device trust, plus the activity and access-request stores kept next
/// to the trust store file.
pub(crate) fn start_live_trust(
    args: &Args,
    identity: &tls::SelfSigned,
    device_trust: DeviceTrustStore,
    anonymous_seed: Option<TrustedCredential>,
) -> Arc<LiveTrustState> {
    device_activity::configure(&args.trust_store);
    if args.require_pairing && args.ask_to_connect {
        // The most an owner's approval can grant; apps, theme and system need a pairing link.
        let scopes: Vec<String> = ["view", "input", "clipboard", "file_transfer"]
            .map(String::from)
            .to_vec();
        access_request::configure(
            args.trust_store.clone(),
            identity.cert().as_ref().to_vec(),
            args.host_name.clone(),
            scopes,
        );
    }
    Arc::new(LiveTrustState::new(device_trust, anonymous_seed))
}

/// Binds the direct QUIC listener and writes its certificate. Returns the
/// listener and its certificate fingerprint.
pub(crate) fn bind_quic_listener(
    args: &Args,
    identity: tls::SelfSigned,
) -> anyhow::Result<(QuicServer, String)> {
    let quic_server = QuicServer::new_with_identity(
        QuicConfig {
            bind_addr: args.bind,
            experimental_video_datagrams: args.experimental_video_datagrams,
            ..Default::default()
        },
        identity,
    )?;
    tls::write_certificate(&args.cert_out, quic_server.identity())?;
    let _host_cert = quic_server.identity().cert().as_ref().to_vec();
    let fingerprint = lumina_crypto::cert_fingerprint_hex(&_host_cert);
    info!(
        "QUIC listening on {} (cert written to {})",
        quic_server.local_addr()?,
        args.cert_out.display()
    );
    Ok((quic_server, fingerprint))
}

/// Starts host audio capture when enabled and logs the optional media features.
pub(crate) fn start_host_audio(
    args: &Args,
    audio_tx: &broadcast::Sender<lumina_encode::EncodedAudioFrame>,
    capture: &CaptureFanout,
) -> Option<Arc<std::sync::atomic::AtomicBool>> {
    let audio_enabled = if args.audio {
        let enabled = audio_capture::spawn_audio_capture(audio_tx.clone(), capture.audio_viewers());
        info!("host audio capture enabled");
        Some(enabled)
    } else {
        info!("host audio capture disabled (pass --audio to enable)");
        None
    };
    if args.enable_vpn {
        info!("VPN tunneling enabled (viewers may request a TUN tunnel; needs root/admin)");
    } else {
        info!("VPN tunneling disabled (pass --enable-vpn to allow)");
    }
    audio_enabled
}

/// Installer preflight executes under the same CPU sandbox as the service.
pub(crate) fn probe_cpu_encoder() -> anyhow::Result<()> {
    let config = VideoEncoderConfig {
        codec: VideoCodec::H264,
        encode_width: 64,
        encode_height: 64,
        ..Default::default()
    };
    let mut encoder = VideoEncoderBackend::open_with_preference(config, EncoderPreference::Cpu)?;
    let frame = CapturedFrame::from_cpu_pixels(
        64,
        64,
        64 * 4,
        0,
        vec![128; 64 * 64 * 4],
        lumina_capture::PixelFormat::Rgba,
    );
    let packets = encoder.encode(&frame, true, &MotionMetrics::default())?;
    anyhow::ensure!(
        packets
            .iter()
            .any(|p| p.codec == VideoCodec::H264 && p.is_keyframe && !p.data.is_empty()),
        "CPU H.264 encoder produced no keyframe"
    );
    Ok(())
}

/// Preflight commands that run once and exit before the host starts.
/// Returns true when one ran and the process should exit successfully.
pub(crate) fn run_preflight_commands(args: &mut Args) -> anyhow::Result<bool> {
    if args.probe_cpu_encoder {
        probe_cpu_encoder()?;
        println!("lumina-cpu-encoder-ready/v1");
        return Ok(true);
    }
    if let Some(path) = &args.relay_device_token_file {
        args.relay_device_token = Some(read_private_credential(path)?);
    }
    if args.doctor {
        let report = doctor::inspect();
        if args.doctor_json {
            println!("{}", serde_json::to_string_pretty(&report)?);
        } else {
            print!("{}", report.render());
        }
        if report.has_blockers() {
            std::process::exit(1);
        }
        return Ok(true);
    }
    Ok(false)
}

/// Loads the host's TLS identity, generating it on first start. A partial
/// identity is never silently replaced.
pub(crate) fn load_or_create_identity(identity_dir: &Path) -> anyhow::Result<tls::SelfSigned> {
    let cert_path = identity_dir.join("host-cert.der");
    let key_path = identity_dir.join("host-key.der");
    let identity = match (cert_path.exists(), key_path.exists()) {
        (true, true) => lumina_transport::tls::load_identity(&cert_path, &key_path)?,
        (false, false) => {
            let generated = lumina_transport::tls::generate_self_signed()?;
            lumina_transport::tls::write_identity(&cert_path, &key_path, &generated)?;
            generated
        }
        _ => {
            return Err(anyhow::anyhow!(
                "host identity is incomplete; refusing to regenerate"
            ));
        }
    };
    Ok(identity)
}

/// The host operator's own permission policy from the command line.
pub(crate) fn host_permissions(args: &Args) -> control::HostPermissions {
    control::HostPermissions {
        view: true,
        input: !args.watch_only && !lumina_capture::portal_view_only(),
        clipboard: !args.disable_clipboard,
        files: !args.disable_file_transfer,
        // Companion capabilities are host-operator opt-in; the device-scope
        // intersection still applies on top of these bits.
        app_launch: args.allow_app_launch,
        theme: args.allow_theme,
        system: args.allow_system,
        admin: args.allow_power_actions || args.enable_vpn,
    }
}

pub(crate) fn parse_allowed_cidrs(args: &Args) -> anyhow::Result<Vec<IpNet>> {
    // IP allow-list: parse each `--allow-cidr` into an `IpNet` up front so the
    // accept loop never admits a connection it would reject, and bad input
    // fails fast instead of at first connection.
    let allowed_cidrs: Vec<IpNet> = args
        .allow_cidr
        .iter()
        .map(|raw| {
            raw.parse::<IpNet>()
                .map_err(|error| anyhow::anyhow!("invalid --allow-cidr '{raw}': {error}"))
        })
        .collect::<anyhow::Result<_>>()?;
    if allowed_cidrs.is_empty() {
        info!("IP allow-list empty — direct viewers accepted from any address");
    } else {
        info!("IP allow-list active: {}", args.allow_cidr.join(", "));
    }
    Ok(allowed_cidrs)
}

pub(crate) fn session_limit_policy(args: &Args) -> session_limits::SessionLimitPolicy {
    // Session timeout policies (0 = unlimited), converted to milliseconds once.
    let max_session_millis =
        (args.max_session_minutes > 0).then(|| args.max_session_minutes.saturating_mul(60_000));
    let idle_timeout_millis =
        (args.idle_timeout_minutes > 0).then(|| args.idle_timeout_minutes.saturating_mul(60_000));
    if max_session_millis.is_some() {
        info!("max session duration: {} min", args.max_session_minutes);
    }
    if idle_timeout_millis.is_some() {
        info!("idle timeout: {} min", args.idle_timeout_minutes);
    }
    // One policy for every transport: direct, MoQ control-only and relay.
    session_limits::SessionLimitPolicy {
        max_session_millis,
        idle_timeout_millis,
    }
}

/// Opens the audit log and the incoming-files directory, then logs the
/// effective stream settings.
pub(crate) fn prepare_host_files(args: &Args) -> anyhow::Result<()> {
    if let Some(path) = &args.audit_log {
        audit::init(path)?;
        info!("audit log enabled: {}", path.display());
    } else {
        info!("audit log disabled (pass --audit-log <path> to enable persistence)");
    }
    let incoming = dirs::home_dir()
        .unwrap_or_else(|| PathBuf::from("."))
        .join(".lumina")
        .join("incoming");
    if let Err(error) = set_private_incoming_directory(&incoming) {
        tracing::warn!("failed to create incoming directory: {error}");
    }
    info!("incoming files directory: {}", incoming.display());
    let limits = args.upload_limits();
    info!(
        "upload limits: {} bytes per file, {} bytes per connection, free-space reserve {}",
        limits.max_file_bytes,
        limits.max_session_bytes,
        limits.free_space_reserve.map_or_else(
            || "5% (1-4 GiB)".to_owned(),
            |bytes| format!("{bytes} bytes")
        )
    );
    set_host_upload_limits(limits);
    info!(
        "Lumina host agent — bind={} codec={:?} fps={} bitrate={}kbps max={}x{} speed={}",
        args.bind,
        args.codec,
        args.fps,
        args.bitrate_kbps,
        args.max_width,
        args.max_height,
        args.speed_preset
    );
    Ok(())
}

pub(crate) async fn register_with_relay(args: &mut Args, keypair: &KeyPair) -> anyhow::Result<()> {
    if let Some(relay_url) = &args.relay {
        // Prefer explicit device credentials from CLI; otherwise register a new
        // device via the authenticated devices API (never legacy /v1/hosts/register).
        if args.relay_device_id.is_none() || args.relay_device_token.is_none() {
            let connector = RelayConnector::new(RelayConfig {
                url: relay_url.clone(),
                host_id: args.host_id.clone(),
                token: args.relay_device_token.clone(),
                password: args
                    .relay_routing_password_file
                    .as_deref()
                    .map(read_private_credential)
                    .transpose()?,
            });
            let reg = connector
                .register_host(&keypair.public_key_base64())
                .await?;
            info!(
                "registered with relay device_id={} (password issued once; pass --relay-device-id/--relay-device-token to reuse)",
                reg.device_id
            );
            // Stash into args so the poller below can start if the operator only
            // passed --relay. Password is not logged.
            args.relay_device_id = Some(reg.device_id);
            args.relay_device_token = Some(reg.token);
        } else {
            info!(
                "using existing relay device credentials for {}",
                args.relay_device_id.as_deref().unwrap_or("?")
            );
        }
    }
    Ok(())
}

/// Nearby discovery announces the listening endpoint, never pairing secrets.
/// Keep the registry alive with this server; mDNS failure must not stop QUIC.
pub(crate) fn advertise_nearby(
    args: &Args,
    quic_server: &QuicServer,
    fingerprint: &str,
) -> Option<lumina_discovery::MdnsRegistry> {
    if !args.no_nearby && !args.bind.ip().is_loopback() {
        match lumina_discovery::MdnsRegistry::new().and_then(|registry| {
            registry.advertise_on_address(
                &format!("cert_{fingerprint}"),
                &args.host_name,
                quic_server
                    .local_addr()
                    .map_err(|error| lumina_core::error::LuminaError::Transport(error.to_string()))?
                    .port(),
                std::env::consts::OS,
                Some(fingerprint),
                Some(args.bind.ip()),
            )?;
            Ok(registry)
        }) {
            Ok(registry) => Some(registry),
            Err(error) => {
                warn!("Nearby advertisement unavailable: {error}");
                None
            }
        }
    } else {
        None
    }
}

/// What the shared capture worker and its publication need at startup.
pub(crate) struct SharedVideoStart<'a> {
    pub(crate) args: &'a Args,
    pub(crate) capture: Arc<CaptureFanout>,
    pub(crate) display_index: &'a Arc<DisplaySelection>,
    pub(crate) preference: EncoderPreference,
    pub(crate) packet_tx: &'a broadcast::Sender<EncodedVideoFrame>,
    pub(crate) stream_config: &'a Arc<StreamRuntimeConfig>,
    pub(crate) video_factory: &'a Arc<ViewerVideoFactory>,
    pub(crate) sharing_state: &'a SharingState,
}

/// Starts the shared capture worker and the host's own video publication.
/// A companion-only host publishes no video and reports why.
pub(crate) fn start_shared_video(
    start: SharedVideoStart<'_>,
) -> anyhow::Result<Option<ViewerVideo>> {
    let SharedVideoStart {
        args,
        capture,
        display_index,
        preference,
        packet_tx,
        stream_config,
        video_factory,
        sharing_state,
    } = start;
    let video = if !args.companion_only {
        let runtime = Arc::new(encoder_runtime::EncoderRuntime::new(
            video_factory.codec,
            preference,
        ));
        encoder_runtime::register(runtime.clone());
        moq_publish::spawn_if_enabled(
            args.moq_relay.as_deref(),
            &args.cert_out,
            packet_tx,
            &[], // Shared publication is restricted above to explicit loopback development.
            {
                // Reconnects and publisher lag restart the chain at a keyframe.
                let stream_config = stream_config.clone();
                Arc::new(move || stream_config.request_keyframe())
            },
        );
        let capture_display = display_index.clone();
        let capture_source = args.source;
        let capture_cursor = args.cursor_mode;
        let capture_fps = args.fps;
        let capture_state = sharing_state.clone();
        let supervision = sharing_state.clone();
        let worker = std::thread::Builder::new()
            .name("lumina-capture".into())
            .spawn(move || {
                let signal = capture.clone();
                crate::capture_recovery::supervise_capture(
                    || {
                        run_shared_capture_loop(
                            capture_display.clone(),
                            capture_fps,
                            capture_source,
                            capture_cursor,
                            capture_state.clone(),
                            capture.clone(),
                            &|| true,
                        )
                    },
                    |outcome| {
                        let status = capture_worker_exit_status(outcome);
                        signal.failed(
                            status
                                .reason
                                .clone()
                                .unwrap_or_else(|| "capture stopped".into()),
                        );
                        supervision.set_video(status);
                        std::thread::sleep(crate::capture_policy::RECOVERY_PROBE_INTERVAL);
                        true
                    },
                );
            });
        if let Err(error) = worker {
            sharing_state.set_video(VideoServiceStatus::failed(format!(
                "failed to start capture worker: {error}"
            )));
        }
        Some(
            video_factory
                .start(
                    stream_config.clone(),
                    packet_tx.clone(),
                    runtime,
                    sharing_state.viewer(),
                    display_index.clone(),
                )
                .map_err(anyhow::Error::msg)?,
        )
    } else {
        sharing_state.set_video(VideoServiceStatus::failed(
            "companion-only host: Sunshine owns screen sharing; this agent publishes no video",
        ));
        None
    };
    Ok(video)
}
