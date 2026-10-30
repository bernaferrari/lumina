//! The direct QUIC listener: admission at the accept boundary, then one
//! supervised task per viewer session.

use std::sync::Arc;
use std::time::Instant;

use ipnet::IpNet;
use lumina_core::capabilities::VideoCodec;
use lumina_transport::quic::QuicServer;
use tracing::{info, warn};

use crate::cli::Args;
use crate::direct_session::{DirectSession, stream_to_client};
use crate::display_selection::DisplaySelection;
use crate::sharing_state::SharingState;
use crate::stream_runtime::StreamRuntimeConfig;
use crate::viewer_video::ViewerVideoFactory;
use crate::{
    audit, control, device_activity, direct_viewers, moq_control, power_action, session_limits,
    trust_store, update_guard,
};
use crate::{ip_allowed, next_session_id};

/// Everything the accept loop shares with the sessions it admits.
pub(crate) struct DirectListener<'a> {
    pub(crate) args: &'a Args,
    pub(crate) quic_server: &'a QuicServer,
    pub(crate) allowed_cidrs: &'a [IpNet],
    pub(crate) display_index: Arc<DisplaySelection>,
    pub(crate) stream_config: Arc<StreamRuntimeConfig>,
    pub(crate) live_trust: Arc<trust_store::LiveTrustState>,
    pub(crate) video_factory: Arc<ViewerVideoFactory>,
    pub(crate) audio_tx: tokio::sync::broadcast::Sender<lumina_encode::EncodedAudioFrame>,
    pub(crate) sharing_state: SharingState,
    pub(crate) session_limit_policy: session_limits::SessionLimitPolicy,
    pub(crate) host_permissions: control::HostPermissions,
}

/// Accepts direct viewers until the process ends.
pub(crate) async fn serve_direct_viewers(listener: DirectListener<'_>) -> anyhow::Result<()> {
    let DirectListener {
        args,
        quic_server,
        allowed_cidrs,
        display_index,
        stream_config,
        live_trust,
        video_factory,
        audio_tx,
        sharing_state,
        session_limit_policy,
        host_permissions,
    } = listener;
    // A dead mobile process may take one QUIC idle timeout to disappear. Keep
    // accepting bounded new sessions meanwhile so reopening the app can reconnect.
    let direct_slots = Arc::new(tokio::sync::Semaphore::new(args.max_viewers));
    // Version 3 viewers get the listener's identity signature over the TLS
    // exporter, so every direct session is bound to this certificate.
    let host_identity = Arc::new(lumina_transport::HostIdentity::new(quic_server.identity())?);
    let tunnel_policy = Arc::new(crate::tunnel_policy::TunnelPolicy::parse(
        &args.tunnel_allow,
    )?);
    // Unauthenticated connections (handshake, access request) never hold a
    // viewer slot; they draw from this separate, per-source-capped budget.
    let direct_admissions = direct_viewers::pre_auth_budget();
    let mut direct_sessions = tokio::task::JoinSet::new();
    loop {
        let connection = direct_viewers::accept_while_reaping(
            quic_server.accept(),
            &mut direct_sessions,
            |completed, empty| match completed {
                Ok((action, true)) if empty => power_action::execute(action),
                Err(error) => warn!("direct viewer task failed: {error}"),
                _ => {}
            },
        )
        .await;
        let connection = match connection {
            Ok(connection) => connection,
            Err(error) => {
                warn!("direct viewer handshake failed: {error}");
                continue;
            }
        };
        let remote = connection.remote_address();
        // Enforce the --allow-cidr list at the acceptance boundary. An empty
        // list admits everyone (backward compatible); a non-empty list drops
        // out-of-policy viewers before any stream or audit "connected" record.
        if !ip_allowed(remote.ip(), allowed_cidrs) {
            warn!("rejected direct viewer from {remote}: IP not allowed");
            audit::record_connection_rejected(&remote.to_string(), "ip_not_allowed");
            continue;
        }
        let admission = match direct_admissions.try_acquire(remote.ip()) {
            Ok(admission) => admission,
            Err(exceeded) => {
                connection.close(0, b"too many pending connections; retry shortly");
                audit::record_connection_rejected(
                    &remote.to_string(),
                    direct_viewers::pre_auth_rejection_reason(exceeded),
                );
                continue;
            }
        };
        let update_guard = match update_guard::UpdateGuard::connection() {
            Ok(guard) => guard,
            Err(_) => {
                connection.close(0, b"update in progress; retry shortly");
                continue;
            }
        };
        let display_index = display_index.clone();
        let stream_config = stream_config.clone();
        // Pairing/revocation is managed by a separate CLI process. Refresh
        // the live trust view at admission so new handshakes consult the
        // CURRENT store: a revoked device fails immediately.
        if let Err(error) = live_trust.refresh() {
            warn!("Cannot read device trust: {error}");
            connection.close(0, b"device trust unavailable");
            continue;
        }
        let session_live_trust = live_trust.clone();
        let video_factory = video_factory.clone();
        let audio_tx = audio_tx.clone();
        let on_disconnect = power_action::DisconnectPowerAction::from_cli(&args.on_disconnect);
        let moq_enabled = args.moq_relay.is_some();
        let allow_power_actions = args.allow_power_actions;
        let enable_vpn = args.enable_vpn;
        let allow_tunnels = args.allow_tunnels;
        // Honest capability advertising: video is offered while the worker is
        // initializing or ready, and withheld once it has failed so control
        // remains available without pretending to stream.
        //
        // Residual (documented rather than half-wired): this is an
        // admission-time snapshot. A session admitted while video was
        // initializing/ready does NOT observe a later Failed transition —
        // its video stream simply stops producing frames while control (and
        // the companion protocol) keep working until the worker recovers
        // (see the recovery probe in `run_encode_loop`) or the
        // session ends. Wiring live health into sessions would mean either
        // closing the connection on Failed — which contradicts the
        // control-only-keeps-working failure design — or defining
        // per-session media degradation semantics in the companion protocol;
        // both are deliberate product decisions, not mechanical ones. New
        // sessions re-evaluate this flag at their own admission.
        let video_available = !args.companion_only && sharing_state.video_offered();
        let configured_video_codec = VideoCodec::from(args.codec);
        let viewer_slots = direct_slots.clone();
        direct_sessions.spawn(run_direct_viewer(DirectViewer {
            host_identity: host_identity.clone(),
            tunnel_policy: tunnel_policy.clone(),
            admission,
            update_guard,
            connection,
            remote,
            moq_enabled,
            display_index,
            stream_config,
            session_live_trust,
            video_factory,
            audio_tx,
            on_disconnect,
            session_limit_policy,
            allow_power_actions,
            enable_vpn,
            allow_tunnels,
            host_permissions,
            video_available,
            configured_video_codec,
            viewer_slots,
        }));
    }
}

/// One admitted connection and the host policy captured at its admission.
struct DirectViewer {
    host_identity: Arc<lumina_transport::HostIdentity>,
    tunnel_policy: Arc<crate::tunnel_policy::TunnelPolicy>,
    admission: lumina_transport::source_budget::SourcePermit,
    update_guard: update_guard::UpdateGuard,
    connection: lumina_transport::quic::QuicConnection,
    remote: std::net::SocketAddr,
    moq_enabled: bool,
    display_index: Arc<DisplaySelection>,
    stream_config: Arc<StreamRuntimeConfig>,
    session_live_trust: Arc<trust_store::LiveTrustState>,
    video_factory: Arc<ViewerVideoFactory>,
    audio_tx: tokio::sync::broadcast::Sender<lumina_encode::EncodedAudioFrame>,
    on_disconnect: power_action::DisconnectPowerAction,
    session_limit_policy: session_limits::SessionLimitPolicy,
    allow_power_actions: bool,
    enable_vpn: bool,
    allow_tunnels: bool,
    host_permissions: control::HostPermissions,
    video_available: bool,
    configured_video_codec: VideoCodec,
    viewer_slots: Arc<tokio::sync::Semaphore>,
}

/// Runs one direct viewer to completion and reports the disconnect policy
/// to apply and whether the session completed cleanly.
async fn run_direct_viewer(viewer: DirectViewer) -> (power_action::DisconnectPowerAction, bool) {
    let DirectViewer {
        host_identity,
        tunnel_policy,
        admission,
        update_guard,
        connection,
        remote,
        moq_enabled,
        display_index,
        stream_config,
        session_live_trust,
        video_factory,
        audio_tx,
        on_disconnect,
        session_limit_policy,
        allow_power_actions,
        enable_vpn,
        allow_tunnels,
        host_permissions,
        video_available,
        configured_video_codec,
        viewer_slots,
    } = viewer;
    let _admission = admission;
    let _update_guard = update_guard;
    let session_id = next_session_id();
    let started = Instant::now();
    info!("viewer connected from {remote}");
    audit::record_viewer_connected(&session_id, &remote.to_string());
    let result = if moq_enabled {
        async {
            moq_control::stream_moq_control_only(
                connection,
                moq_control::MoqControlSession {
                    host_identity,
                    live_trust: session_live_trust.clone(),
                    viewer_slots,
                    display_index: display_index.clone(),
                    stream_config: stream_config.clone(),
                    on_disconnect: power_action::DisconnectPowerAction::None,
                    session_id: session_id.clone(),
                    audio_rx: audio_tx.subscribe(),
                    limits: session_limit_policy,
                    allow_power_actions,
                    host_policy: host_permissions,
                },
                Some(_admission),
            )
            .await
        }
        .await
    } else {
        stream_to_client(DirectSession {
            host_identity,
            connection,
            display_index: display_index.clone(),
            video_factory,
            live_trust: session_live_trust.clone(),
            session_id: session_id.clone(),
            on_disconnect: power_action::DisconnectPowerAction::None,
            audio_rx: audio_tx.subscribe(),
            limit_policy: session_limit_policy,
            allow_power_actions,
            enable_vpn,
            allow_tunnels,
            tunnel_policy,
            fallback_permissions: host_permissions,
            video_available: video_available && host_permissions.view,
            configured_video_codec,
            viewer_slots,
            admission: _admission,
        })
        .await
    };
    let completed = result.is_ok();
    let reason = match result {
        Ok(()) => "completed",
        Err(error) => {
            warn!("streaming session ended: {error}");
            "error"
        }
    };
    audit::record_viewer_disconnected(&session_id, reason, started.elapsed());
    device_activity::ended(&session_id);
    // No synchronous audit query here: it would park this async worker
    // behind the SQLite writer (up to its query timeout) just to log a count.
    // The accept loop applies disconnect policy only once all direct viewers
    // are gone; an expired old session must not lock a reconnected phone out.
    (on_disconnect, completed)
}
