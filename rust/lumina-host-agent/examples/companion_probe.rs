//! Authenticated, video-free semantic desktop smoke test. Saves no screen pixels.
use clap::Parser;
use lumina_core::{
    companion::{CompanionAction, CompanionRequest, CompanionResponse},
    control::{ControlMessage, MSG_COMPANION_RESPONSE},
};
use lumina_transport::{
    quic::{ControlStream, QuicClient, QuicConfig},
    tls,
};
use std::{
    net::SocketAddr,
    path::PathBuf,
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc,
    },
    time::{Duration, Instant},
};

#[derive(Parser)]
struct Args {
    #[arg(long)]
    host: SocketAddr,
    #[arg(long)]
    cert: PathBuf,
    #[arg(long, env = "LUMINA_DEVICE_PASSWORD")]
    credential: Option<String>,
    #[arg(long)]
    credential_file: Option<PathBuf>,
    /// Exercise only the already-active workspace and already-focused window.
    #[arg(long)]
    exercise_current: bool,
    /// Require a non-empty host menu with valid parent links.
    #[arg(long)]
    expect_menu: bool,
    /// Print safe streaming counters without acquiring control or changing the desktop.
    #[arg(long)]
    performance: bool,
    /// Bounded real wire acknowledgment test; reopens only the current encoder mode.
    #[arg(long)]
    exercise_performance: bool,
    /// Launch exactly one advertised application by its catalog label.
    #[arg(long)]
    launch_app: Option<String>,
    /// Observe this probe's own video encoder without acquiring control or changing the scene.
    #[arg(long, default_value_t = 0, value_parser = clap::value_parser!(u32).range(0..=30))]
    sample_video_seconds: u32,
}
async fn request(
    control: &mut ControlStream,
    id: &str,
    kind: &str,
    target: Option<String>,
) -> anyhow::Result<CompanionResponse> {
    control
        .send_message(&ControlMessage::companion_request(&CompanionRequest {
            request_id: id.into(),
            action: CompanionAction {
                action_type: kind.into(),
                action_id: None,
                target,
                generation: None,
                revision: None,
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
            },
        }))
        .await?;
    tokio::time::timeout(Duration::from_secs(8), async {
        loop {
            let message = control.recv_message().await?;
            if message.kind == MSG_COMPANION_RESPONSE {
                let response: CompanionResponse = serde_json::from_slice(&message.payload)?;
                anyhow::ensure!(response.request_id == id, "response correlation mismatch");
                return Ok(response);
            }
        }
    })
    .await?
}
#[tokio::main]
async fn main() -> anyhow::Result<()> {
    rustls::crypto::ring::default_provider()
        .install_default()
        .ok();
    let args = Args::parse();
    let credential = if let Some(path) = &args.credential_file {
        std::fs::read_to_string(path)?.trim().to_owned()
    } else {
        args.credential.clone().unwrap_or_default()
    };
    anyhow::ensure!(
        !credential.is_empty(),
        "a credential or credential file is required"
    );
    for attempt in 1..=2 {
        let cert = tls::load_certificate(&args.cert)?;
        let client = QuicClient::with_trusted_cert(QuicConfig::client_for(args.host), &cert)?;
        let connection = client.connect(args.host).await?;
        let mut control = connection.open_control_stream().await?;
        let pin = lumina_transport::HostPin::new(cert.to_vec())?;
        lumina_transport::client_handshake_pinned(
            &mut control,
            &connection,
            credential.as_bytes(),
            &pin,
        )
        .await?;
        let wants_video = args.exercise_performance || args.sample_video_seconds > 0;
        if wants_video {
            lumina_transport::session_intent::client_with_cursor_codec_and_profile(
                &mut control,
                lumina_core::control::StreamConfigPayload {
                    max_width: 1920,
                    max_height: 1080,
                    bitrate_kbps: 12000,
                    max_fps: 60,
                    color_space: "SRGB".into(),
                },
            )
            .await?;
        } else {
            lumina_transport::session_intent::client(&mut control, false).await?;
        }
        let received_packets = Arc::new(AtomicU64::new(0));
        let video_drain = if wants_video {
            let mut video = connection.accept_video_stream().await?;
            let packets = received_packets.clone();
            Some(tokio::spawn(async move {
                while video.recv_packet().await.is_ok() {
                    packets.fetch_add(1, Ordering::Relaxed);
                }
            }))
        } else {
            None
        };
        let started = Instant::now();
        let reply = request(&mut control, "snapshot", "snapshot", None).await?;
        anyhow::ensure!(reply.error.is_none(), "snapshot failed: {:?}", reply.error);
        let snapshot = reply
            .snapshot
            .ok_or_else(|| anyhow::anyhow!("missing snapshot"))?;
        if args.sample_video_seconds > 0 {
            let baseline = snapshot.stream_performance;
            tokio::time::sleep(Duration::from_secs(u64::from(args.sample_video_seconds))).await;
            let response = request(
                &mut control,
                "sample-end",
                "snapshot",
                Some("stream_performance".into()),
            )
            .await?;
            anyhow::ensure!(response.error.is_none(), "runtime read failed");
            let end = response
                .snapshot
                .and_then(|s| s.stream_performance)
                .ok_or_else(|| anyhow::anyhow!("missing video runtime"))?;
            let start = baseline.filter(|b| b.generation == end.generation);
            let frames = end
                .encoded_frames
                .saturating_sub(start.as_ref().map_or(0, |b| b.encoded_frames));
            let elapsed = end
                .elapsed_us
                .saturating_sub(start.as_ref().map_or(0, |b| b.elapsed_us));
            let encode_us = end
                .encode_time_us
                .saturating_sub(start.as_ref().map_or(0, |b| b.encode_time_us));
            println!(
                "sample_seconds={} frames={} encoded_fps={:.2} mean_encode_ms={:.2} end={:?}",
                elapsed as f64 / 1_000_000.0,
                frames,
                frames as f64 * 1_000_000.0 / elapsed.max(1) as f64,
                encode_us as f64 / frames.max(1) as f64 / 1000.0,
                end
            );
            println!(
                "received_packets={}",
                received_packets.load(Ordering::Relaxed)
            );
            connection.close(0, b"read-only video sample complete");
            if let Some(drain) = video_drain {
                drain.abort();
            }
            break;
        }
        if let Some(label) = &args.launch_app {
            for item in snapshot
                .menu
                .iter()
                .filter(|item| item.label.to_lowercase().contains(&label.to_lowercase()))
            {
                println!(
                    "matching entry label={} description={:?} target={:?}",
                    item.label,
                    item.description,
                    item.action.as_ref().and_then(|a| a.target.as_ref())
                );
            }
            let entry = snapshot
                .menu
                .iter()
                .find(|item| {
                    item.label.eq_ignore_ascii_case(label)
                        && item
                            .action
                            .as_ref()
                            .and_then(|a| a.target.as_ref())
                            .is_some_and(|target| target.contains(".app."))
                })
                .ok_or_else(|| anyhow::anyhow!("installed application label not advertised"))?;
            let action = entry
                .action
                .clone()
                .ok_or_else(|| anyhow::anyhow!("entry has no action"))?;
            println!(
                "launch label={} kind={} target={:?}",
                entry.label, action.action_type, action.target
            );
            let reply = request(
                &mut control,
                "launch-app",
                &action.action_type,
                action.target,
            )
            .await?;
            println!("launch outcome={:?} error={:?}", reply.outcome, reply.error);
            anyhow::ensure!(
                reply.error.is_none(),
                "advertised application launch failed"
            );
            connection.close(0, b"app launch probe complete");
            break;
        }
        if args.performance {
            let started = Instant::now();
            let runtime = request(
                &mut control,
                "runtime",
                "snapshot",
                Some("stream_performance".into()),
            )
            .await?;
            anyhow::ensure!(
                runtime.error.is_none(),
                "runtime read failed: {:?}",
                runtime.error
            );
            anyhow::ensure!(
                runtime
                    .snapshot
                    .as_ref()
                    .and_then(|s| s.stream_performance.as_ref())
                    .is_some(),
                "missing runtime counters"
            );
            println!("runtime_latency_ms={}", started.elapsed().as_millis());
        }
        if args.performance {
            println!(
                "snapshot_latency_ms={} performance={:?}",
                started.elapsed().as_millis(),
                snapshot.stream_performance
            );
        }
        anyhow::ensure!(
            snapshot.supported && snapshot.video_enabled == args.exercise_performance,
            "unexpected companion media state"
        );
        if args.exercise_performance {
            let mode = snapshot
                .stream_performance
                .as_ref()
                .ok_or_else(|| anyhow::anyhow!("no performance report"))?
                .mode
                .clone();
            anyhow::ensure!(matches!(mode.as_str(), "cpu" | "gpu"), "encoder not ready");
            let lease = request(
                &mut control,
                "lease",
                "control_lease_acquire",
                Some("{\"ttl_millis\":30000}".into()),
            )
            .await?;
            anyhow::ensure!(lease.error.is_none(), "control lease unavailable");
            let result = async {
                for (id, kind, target) in [
                    ("activity", "performance_activity", "start"),
                    ("mode", "encoder_mode", mode.as_str()),
                ] {
                    let started = Instant::now();
                    let reply = request(&mut control, id, kind, Some(target.into())).await?;
                    println!(
                        "action={kind} latency_ms={} error={:?}",
                        started.elapsed().as_millis(),
                        reply.error
                    );
                    anyhow::ensure!(reply.error.is_none(), "performance action failed");
                }
                Ok::<_, anyhow::Error>(())
            }
            .await;
            let stopped = request(
                &mut control,
                "stop",
                "performance_activity",
                Some("stop".into()),
            )
            .await;
            if let Some(drain) = video_drain {
                drain.abort();
            }
            connection.close(0, b"performance probe complete");
            result?;
            anyhow::ensure!(stopped?.error.is_none(), "activity cleanup failed");
            continue;
        }
        if args.expect_menu {
            anyhow::ensure!(!snapshot.menu.is_empty(), "expected a host menu");
            let ids: std::collections::HashSet<_> =
                snapshot.menu.iter().map(|item| item.id.as_str()).collect();
            anyhow::ensure!(
                ids.len() == snapshot.menu.len(),
                "duplicate menu identifiers"
            );
            for item in &snapshot.menu {
                anyhow::ensure!(
                    item.parent_id
                        .as_deref()
                        .is_none_or(|parent| ids.contains(parent)),
                    "orphan menu entry"
                );
            }
            println!(
                "menu: {} entries, {} actions",
                snapshot.menu.len(),
                snapshot
                    .menu
                    .iter()
                    .filter(|item| item.action.is_some())
                    .count()
            );
        }
        if args.exercise_current {
            if let Some(active) = snapshot.workspaces.iter().find(|w| w.active) {
                let response = request(
                    &mut control,
                    "workspace",
                    "workspace",
                    Some(active.id.to_string()),
                )
                .await?;
                anyhow::ensure!(
                    response.error.is_none(),
                    "workspace action failed: {:?}",
                    response.error
                );
            }
            if let Some(focused) = snapshot.windows.iter().find(|w| w.focused) {
                let response = request(
                    &mut control,
                    "window",
                    "focus_window",
                    Some(focused.address.clone()),
                )
                .await?;
                anyhow::ensure!(
                    response.error.is_none(),
                    "focus action failed: {:?}",
                    response.error
                );
            }
        }
        anyhow::ensure!(
            tokio::time::timeout(Duration::from_millis(300), connection.accept_video_stream())
                .await
                .is_err(),
            "unexpected video stream in companion mode"
        );
        println!(
            "attempt {attempt}: {} workspaces, {} windows, {} actions, theme {}; no video stream",
            snapshot.workspaces.len(),
            snapshot.windows.len(),
            snapshot.shortcuts.len(),
            snapshot.theme.map(|t| t.name).unwrap_or_default()
        );
        connection.close(0, b"companion probe complete");
        tokio::time::sleep(Duration::from_millis(300)).await;
    }
    Ok(())
}
