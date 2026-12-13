mod audio_capture;
mod audio_playback;
mod audit;
mod capture_fanout;
mod capture_policy;
mod capture_recovery;
mod capture_worker;
mod clipboard_sync;
mod viewer_video;
// Keep the platform-independent parser tests available on every host; the
// Hyprland adapter is intentionally inactive outside Linux.
mod access_request;
mod cli;
use cli::{Args, CursorMode};
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
mod companion;
mod companion_replay;
mod companion_snapshots;
mod control;
mod control_transport;
mod device_activity;
mod direct_listener;
mod direct_session;
mod direct_viewers;
mod display_selection;
mod doctor;
#[cfg(feature = "e2e-test-hooks")]
mod e2e_hooks;
mod encode_loop;
mod encoder_runtime;
mod frame_analysis;
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
mod input_injection;
mod moq_control;
mod moq_publish;
mod output_mapping;
mod output_metadata;
mod pairing_cli;
mod pairing_validation;
mod power_action;
mod private_paths;
mod relay_host;
mod remote_cursor;
mod session_limits;
mod session_media;
mod sharing_state;
mod startup;
mod stream_runtime;
mod trust_key;
mod trust_store;
mod tunnel_policy;
mod update_guard;
mod vpn_tunnel;

mod webrtc_control;

use std::net::IpAddr;

use std::sync::Arc;
use std::sync::atomic::AtomicU64;
use std::sync::atomic::Ordering;
use std::time::SystemTime;

use clap::Parser;
mod sharing_service;
use ipnet::IpNet;
use lumina_core::capabilities::VideoCodec;

use lumina_crypto::keys::KeyPair;

use lumina_encode::video::{EncodedVideoFrame, EncoderPreference};

use sharing_state::SharingState;
use stream_runtime::StreamRuntimeConfig;
use tracing::info;

/// Monotonic counter for direct-QUIC session ids used in audit records.
static SESSION_ID: AtomicU64 = AtomicU64::new(1);

fn next_session_id() -> String {
    format!("sess-{}", SESSION_ID.fetch_add(1, Ordering::Relaxed))
}

/// Monotonic-ish wall-clock milliseconds since UNIX epoch. Used for session
/// timeout bookkeeping (minute-granularity policies); falls back to 0 if the
/// clock is before the epoch (only possible on misconfigured systems).
pub(crate) fn now_millis() -> u64 {
    SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

/// Whether a viewer address is allowed to open a direct session. An empty
/// allow-list permits any source (the default, backward-compatible behavior).
fn ip_allowed(addr: IpAddr, allow: &[IpNet]) -> bool {
    allow.is_empty() || allow.iter().any(|net| net.contains(&addr))
}

/// Reason string for the first satisfied timeout policy, or `None` when the
/// session is still within both limits. Durations are expressed in milliseconds;
/// `None` means the policy is disabled (unlimited).
pub(crate) fn check_session_timeouts(
    session_start_millis: u64,
    last_input_millis: u64,
    max_session_millis: Option<u64>,
    idle_timeout_millis: Option<u64>,
) -> Option<&'static str> {
    let now = now_millis();
    if let Some(max) = max_session_millis
        && now.saturating_sub(session_start_millis) >= max
    {
        return Some("max_session_exceeded");
    }
    if let Some(idle) = idle_timeout_millis
        && now.saturating_sub(last_input_millis) >= idle
    {
        return Some("idle_timeout");
    }
    None
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    startup::init_process()?;
    if sharing_service::dispatch()? {
        return Ok(());
    }
    let mut args = Args::parse_from(cli::verbs_to_flags(std::env::args_os()));
    // Before any listener exists: remote file operations must never reach
    // this host's own identity, trust store, or credential files.
    private_paths::protect(&args);
    #[cfg(feature = "e2e-test-hooks")]
    e2e_hooks::configure(&args);
    if startup::run_preflight_commands(&mut args)? {
        return Ok(());
    }
    output_metadata::prewarm();
    // Prepare display metadata independently before the first viewer arrives.
    #[cfg(target_os = "linux")]
    companion::prewarm_menu();
    let identity = startup::load_or_create_identity(&args.identity_dir)?;
    let Some(device_trust) = pairing_cli::run_trust_commands(&mut args, &identity)? else {
        return Ok(());
    };
    let allow_anonymous_development =
        pairing_cli::anonymous_development_allowed(&args, &device_trust)?;
    let host_permissions = startup::host_permissions(&args);
    let allowed_cidrs = startup::parse_allowed_cidrs(&args)?;
    let session_limit_policy = startup::session_limit_policy(&args);
    startup::prepare_host_files(&args)?;

    let keypair = KeyPair::generate()?;
    info!("host public key: {}", keypair.public_key_base64());

    startup::register_with_relay(&mut args, &keypair).await?;

    // Trust is consulted LIVE, not from this startup snapshot: the revoke
    // CLI runs as a separate process and only edits the store file, so both
    // admission and authenticated sessions re-read it through LiveTrustState.
    let anonymous_seed =
        allow_anonymous_development.then(|| pairing_cli::anonymous_development_grant(&args));
    let live_trust = startup::start_live_trust(&args, &identity, device_trust, anonymous_seed);
    let (quic_server, fingerprint) = startup::bind_quic_listener(&args, identity)?;
    let _nearby = startup::advertise_nearby(&args, &quic_server, &fingerprint);

    // Sharing state (state.json) publishes honest readiness: the service is
    // running and control is ready, while videoState tracks the capture and
    // encode worker separately (initializing → ready | failed+reason).
    // Publishing rewrites the file atomically only on status changes.
    let sharing_state = SharingState::new(
        args.sharing_state.clone(),
        serde_json::json!({
            "nearbyReady": _nearby.is_some(),
            "pid": std::process::id(),
            "port": quic_server.local_addr()?.port(),
            "fingerprint": fingerprint,
            "updateGuard": cfg!(target_os = "linux"),
            "version": env!("CARGO_PKG_VERSION"),
        }),
    );

    let stream_config = Arc::new(StreamRuntimeConfig::new(
        args.max_width,
        args.max_height,
        args.bitrate_kbps,
        args.fps,
        &args.color_space,
    ));
    let display_index = Arc::new(display_selection::DisplaySelection::new(args.display));
    let _ = display_index.current_output();
    remote_cursor::configure(&mut args);
    if !args.companion_only && args.cursor_mode == CursorMode::Local {
        remote_cursor::start(display_index.clone());
    }
    // Unix-millis stamp of the capture loop's most recent DELIBERATE skip:
    // capture succeeded, the desktop was unchanged, and the encode was
    // skipped on purpose (exact static tile-skip). The
    // control loop relays this to subscribed viewers as the idle-but-healthy
    // production statement (MSG_DESKTOP_IDLE) so their video-health policy
    // can tell "unchanged desktop" apart from "frames stopped". 0 = never.
    let (packet_tx, _) = tokio::sync::broadcast::channel::<EncodedVideoFrame>(8);
    let (audio_tx, _) = tokio::sync::broadcast::channel::<lumina_encode::EncodedAudioFrame>(64);
    let capture = Arc::new(capture_fanout::CaptureFanout::default());
    let preference = match args.encoder.as_str() {
        "cpu" => EncoderPreference::Cpu,
        "gpu" => EncoderPreference::Gpu,
        _ => EncoderPreference::Auto,
    };
    let video_factory = Arc::new(viewer_video::ViewerVideoFactory {
        configured: !args.companion_only,
        capture: capture.clone(),
        secondary: Some(Arc::new(capture_fanout::SecondaryCaptures::new(
            args.fps,
            args.source,
            args.cursor_mode,
            sharing_state.clone(),
            capture.audio_viewers(),
        ))),
        display: display_index.clone(),
        defaults: (args.max_width, args.max_height, args.bitrate_kbps, args.fps),
        codec: VideoCodec::from(args.codec),
        speed: args.speed_preset,
        preference,
        state: sharing_state.clone(),
        disconnect_action: power_action::DisconnectPowerAction::from_cli(&args.on_disconnect),
    });
    let _audio_enabled = startup::start_host_audio(&args, &audio_tx, &capture);
    let _publication_video = startup::start_shared_video(startup::SharedVideoStart {
        args: &args,
        capture,
        display_index: &display_index,
        preference,
        packet_tx: &packet_tx,
        stream_config: &stream_config,
        video_factory: &video_factory,
        sharing_state: &sharing_state,
    })?;

    if let (Some(relay_url), Some(device_id), Some(device_token)) = (
        args.relay.as_ref(),
        args.relay_device_id.as_ref(),
        args.relay_device_token.as_ref(),
    ) {
        relay_host::spawn_relay_poll(relay_host::RelayPoll {
            // The relay viewer pins the same certificate as a direct viewer.
            host_identity: Arc::new(lumina_transport::HostIdentity::new(quic_server.identity())?),
            relay_url: relay_url.clone(),
            device_id: device_id.clone(),
            device_token: device_token.clone(),
            live_trust: live_trust.clone(),
            video_factory: video_factory.clone(),
            audio_tx: audio_tx.clone(),
            display_index: display_index.clone(),
            max_viewers: args.max_viewers,
            permissions: host_permissions,
            limits: session_limit_policy,
        });
        info!(
            "relay WebRTC poll enabled for device {device_id} (max_viewers={})",
            args.max_viewers
        );
    }

    direct_listener::serve_direct_viewers(direct_listener::DirectListener {
        args: &args,
        quic_server: &quic_server,
        allowed_cidrs: &allowed_cidrs,
        display_index,
        stream_config,
        live_trust,
        video_factory,
        audio_tx,
        session_limit_policy,
        host_permissions,
    })
    .await
}

#[cfg(test)]
#[path = "main_tests.rs"]
mod tests;
