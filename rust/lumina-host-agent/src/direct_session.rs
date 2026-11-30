//! One authenticated direct (QUIC) viewer session: admission, trust
//! supervision, session intent, control and the paced video pump.

use std::sync::Arc;
use std::sync::atomic::AtomicU64;
use std::time::{Duration, Instant};

use lumina_core::capabilities::VideoCodec;
use lumina_core::protocol::VideoPacket;
use lumina_core::remote_cursor::RemoteCursorUpdate;
use lumina_crypto::{Encryptor, LABEL_VIDEO_S2C, encrypt_video_packet};
use lumina_encode::video::EncodedVideoFrame;
use tracing::{info, warn};

use crate::stream_runtime::StreamRuntimeConfig;
use crate::trust_store::{self, TrustedCredential};
use crate::{
    access_request, audit, control, control_transport, device_activity, power_action,
    remote_cursor, session_limits, session_media, viewer_video,
};

/// Cadence of the independent per-session trust supervisor and of the
/// admission refresh: a revocation must take effect within roughly one
/// interval even while a session's video pump is parked on a stalled send.
pub(crate) const TRUST_CHECK_INTERVAL: Duration = Duration::from_secs(1);

/// Aborts the per-session trust supervisor when the session future ends, on
/// any path — including early handshake errors and panics unwinding through
/// `stream_to_client` — so a closed session never leaves a live supervisor
/// behind.
pub(crate) struct TrustSupervisorGuard {
    pub(crate) task: tokio::task::JoinHandle<()>,
}

impl Drop for TrustSupervisorGuard {
    fn drop(&mut self) {
        self.task.abort();
    }
}

/// Owns revocation for one authenticated session (N05b).
///
/// Closing the connection is the terminal action: it (a) aborts a parked
/// `video.send_packet(...).await` with a connection-lost error and (b) ends
/// the control loop, which drops its input injector and releases held
/// keys/buttons on the owner thread — the existing input-release/cleanup
/// path. Partially written frames are NOT cancelled mid-stream; the
/// connection close is the correct terminal action.
pub(crate) fn spawn_trust_supervisor(
    live_trust: Arc<trust_store::LiveTrustState>,
    admitted_grant: TrustedCredential,
    session_id: String,
    connection: lumina_transport::quic::QuicConnection,
) -> TrustSupervisorGuard {
    TrustSupervisorGuard {
        task: tokio::spawn(run_trust_supervisor(
            TRUST_CHECK_INTERVAL,
            live_trust,
            admitted_grant,
            session_id,
            move || connection.close_authentication_failed(),
        )),
    }
}

/// Revocation check loop for one session, independent of that session's
/// video pump: the stream loop's `select!` only reached its trust tick when
/// it was not parked in `video.send_packet(...).await`, so a viewer that
/// stopped draining video (but kept the connection) could delay revocation
/// indefinitely. This task owns the check on its own interval instead; on
/// revocation it terminates the session through the injected `terminate`
/// action. A transient read failure keeps the last good snapshot (the
/// bounded freshness deadline is documented on `LiveTrustState`).
pub(crate) async fn run_trust_supervisor<F>(
    interval: Duration,
    live_trust: Arc<trust_store::LiveTrustState>,
    admitted_grant: TrustedCredential,
    session_id: String,
    mut terminate: F,
) where
    F: FnMut() + Send + 'static,
{
    let mut ticker = tokio::time::interval(interval);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    // The first tick fires immediately; consume it so a fresh session is not
    // evaluated against the store before its handshake snapshot settles.
    ticker.tick().await;
    loop {
        ticker.tick().await;
        if let Some(refresh) = live_trust.schedule_refresh(interval) {
            let _ = tokio::time::timeout(interval, refresh).await;
        }
        if !live_trust.grant_current(&admitted_grant) {
            let credential_id = &admitted_grant.device_id;
            warn!("disconnecting {session_id}: device trust for {credential_id} was revoked");
            audit::record_session_timeout(&session_id, "device_revoked");
            terminate();
            return;
        }
    }
}

/// The direct listener and its real-peer regression fixture use one admission
/// seam so candidate selection cannot diverge from the public connection path.
pub(crate) async fn authenticate_direct_control(
    control: &mut dyn lumina_transport::handshake::HandshakeIo,
    host: Option<lumina_transport::handshake::HostProof<'_>>,
    live_trust: &Arc<trust_store::LiveTrustState>,
) -> lumina_core::error::Result<(
    lumina_transport::handshake::AuthenticatedSession,
    TrustedCredential,
)> {
    live_trust.refresh_async().await.map_err(|_| {
        lumina_core::error::LuminaError::Transport(
            "Device pairing is unavailable; restore the host trust store before connecting.".into(),
        )
    })?;
    let trusted_credentials = live_trust.active_credentials();
    let credential_candidates: Vec<(String, Vec<u8>)> = trusted_credentials
        .iter()
        .map(|credential| (credential.device_id.clone(), credential.credential.clone()))
        .collect();
    let authenticated =
        lumina_transport::server_handshake_io_bound(control, &credential_candidates, host).await?;
    let admitted_grant = trusted_credentials
        .into_iter()
        .find(|grant| grant.device_id == authenticated.credential_id)
        .ok_or_else(|| {
            lumina_core::error::LuminaError::Auth("Device pairing is unavailable.".into())
        })?;
    // A key or scope may change while the peer is proving it. Admission has
    // no freshness grace and must revalidate before session intent or media.
    live_trust.refresh_async().await.map_err(|_| {
        lumina_core::error::LuminaError::Transport(
            "Device pairing is unavailable; restore the host trust store before connecting.".into(),
        )
    })?;
    if !live_trust.grant_current(&admitted_grant) {
        return Err(lumina_core::error::LuminaError::Auth(
            "Device pairing changed; reconnect with its current invitation.".into(),
        ));
    }
    Ok((authenticated, admitted_grant))
}

/// One admitted direct connection and the host policy it is served under.
pub(crate) struct DirectSession {
    pub(crate) host_identity: Arc<lumina_transport::HostIdentity>,
    pub(crate) connection: lumina_transport::quic::QuicConnection,
    pub(crate) display_index: Arc<crate::display_selection::DisplaySelection>,
    pub(crate) video_factory: Arc<viewer_video::ViewerVideoFactory>,
    pub(crate) live_trust: Arc<trust_store::LiveTrustState>,
    pub(crate) session_id: String,
    pub(crate) on_disconnect: power_action::DisconnectPowerAction,
    pub(crate) audio_rx: tokio::sync::broadcast::Receiver<lumina_encode::EncodedAudioFrame>,
    pub(crate) limit_policy: session_limits::SessionLimitPolicy,
    pub(crate) allow_power_actions: bool,
    pub(crate) enable_vpn: bool,
    pub(crate) allow_tunnels: bool,
    pub(crate) tunnel_policy: Arc<crate::tunnel_policy::TunnelPolicy>,
    pub(crate) fallback_permissions: control::HostPermissions,
    pub(crate) video_available: bool,
    pub(crate) configured_video_codec: VideoCodec,
    pub(crate) viewer_slots: Arc<tokio::sync::Semaphore>,
    pub(crate) admission: lumina_transport::source_budget::SourcePermit,
}

pub(crate) async fn stream_to_client(session: DirectSession) -> lumina_core::error::Result<()> {
    // The owned parts move out; the `Copy` policy flags stay on `session`.
    let DirectSession {
        host_identity,
        connection,
        display_index,
        video_factory,
        live_trust,
        session_id,
        audio_rx,
        tunnel_policy,
        viewer_slots,
        admission,
        ..
    } = session;
    // The limit clocks start at connection admission. The control loop owns
    // their enforcement (and the input-activity clock) once it runs.
    let limits = session.limit_policy.start_now();
    let control_display = display_index.clone();
    let Some(mut admitted) = admit_viewer(
        &connection,
        &host_identity,
        &live_trust,
        &session_id,
        session.fallback_permissions,
    )
    .await?
    else {
        return Ok(());
    };

    drop(admission);
    let device = crate::session_media::companion_lease::DeviceClaim::for_device(
        &admitted.admitted_grant.device_id,
    );
    let _viewer_slot = acquire_viewer_slot(viewer_slots, &connection)?;
    let (tunnel_grant, _trust_supervisor) = supervise_trust(
        &live_trust,
        admitted.admitted_grant,
        &session_id,
        &connection,
    );
    // Session intent and media setup run before the control loop: the same
    // limit clocks cover them until the loop takes over enforcement.
    let setup_limits = limits.supervise(&session_id, close_on_session_timeout(&connection));
    let (mut media, control_media) = negotiate_session_media(
        &mut admitted.control_stream,
        &connection,
        &video_factory,
        control_display.clone(),
        &session_id,
        session.video_available && admitted.permissions.view,
        session.configured_video_codec,
    )
    .await?;
    let control_session = control::ControlSession {
        display_index: control_display,
        stream_config: media.stream_config.clone(),
        on_disconnect: session.on_disconnect,
        session_id: session_id.clone(),
        device,
        audio_rx,
        limits,
        allow_power_actions: session.allow_power_actions,
        enable_vpn: session.enable_vpn,
        permissions: admitted.permissions,
        host_policy: admitted.host_permissions,
        companion_media: Some((control_media.media_tx, session.video_available)),
        desktop_idle_signal: control_media.desktop_idle_signal,
        cursor_rx: control_media
            .cursor_rx
            .filter(|_| control_media.cursor_enabled),
    };
    let control_transport =
        control_transport::QuicControl::new(admitted.control_stream, connection.clone());
    let presence = video_factory.state.presence();
    drop(setup_limits);
    let mut control_task = spawn_control_task(control_transport, control_session);
    let _session_guard =
        session_media::SessionGuard::new(connection.clone(), control_task.abort_handle());
    info!(
        video_enabled = media.video_enabled,
        "authenticated session opened to {}",
        connection.remote_address()
    );
    // Tunnels need the host flag AND the device's explicit `tunnels` scope.
    if session.allow_tunnels && tunnel_grant.has_scope(trust_store::TUNNELS_SCOPE) {
        spawn_tunnel_acceptor(&connection, &live_trust, &tunnel_policy, tunnel_grant);
    }

    let result =
        pump_video(media.video_pump(&connection, &mut control_task, &admitted.video_key)).await;
    if result.is_ok() {
        presence.finish(|| power_action::execute(video_factory.disconnect_action));
    }
    result
}

/// Takes one of the host's concurrent viewer places, refusing the
/// connection when every place is in use.
fn acquire_viewer_slot(
    viewer_slots: Arc<tokio::sync::Semaphore>,
    connection: &lumina_transport::quic::QuicConnection,
) -> lumina_core::error::Result<tokio::sync::OwnedSemaphorePermit> {
    viewer_slots.try_acquire_owned().map_err(|_| {
        connection.close(0, b"viewer limit reached");
        lumina_core::error::LuminaError::Transport("viewer limit reached".into())
    })
}

/// Revocation is owned by a dedicated supervisor task, NOT the video pump:
/// a viewer that stops draining video can park `send_packet` forever, and
/// the trust guarantee must not depend on that send completing. On
/// revocation the supervisor closes the connection, which tears down the
/// control loop (dropping its input injector and releasing held
/// keys/buttons) — the existing cleanup path.
///
/// Returns the admitted grant (for tunnel checks) and the supervisor guard.
fn supervise_trust(
    live_trust: &Arc<trust_store::LiveTrustState>,
    admitted_grant: TrustedCredential,
    session_id: &str,
    connection: &lumina_transport::quic::QuicConnection,
) -> (TrustedCredential, TrustSupervisorGuard) {
    let tunnel_grant = admitted_grant.clone();
    let trust_supervisor = spawn_trust_supervisor(
        live_trust.clone(),
        admitted_grant,
        session_id.to_owned(),
        connection.clone(),
    );
    (tunnel_grant, trust_supervisor)
}

/// The agreed session media the video pump runs on. Field order is drop
/// order: the video stream goes first and the session's own encoder last,
/// as when these were locals of `stream_to_client`.
struct SessionMedia {
    stream: Option<lumina_transport::quic::VideoStream>,
    packet_rx: Option<tokio::sync::broadcast::Receiver<EncodedVideoFrame>>,
    media_rx: tokio::sync::watch::Receiver<bool>,
    stream_config: Arc<StreamRuntimeConfig>,
    /// The session's own encoder, kept alive for as long as the session runs.
    video: Option<viewer_video::ViewerVideo>,
    video_enabled: bool,
}

/// The media handles the control loop takes over.
struct ControlMedia {
    media_tx: tokio::sync::watch::Sender<bool>,
    desktop_idle_signal: Arc<AtomicU64>,
    cursor_rx: Option<tokio::sync::watch::Receiver<Option<RemoteCursorUpdate>>>,
    cursor_enabled: bool,
}

impl SessionMedia {
    /// The video side of this media, borrowed for the session's video pump.
    fn video_pump<'a>(
        &'a mut self,
        connection: &'a lumina_transport::quic::QuicConnection,
        control_task: &'a mut tokio::task::JoinHandle<()>,
        video_key: &'a [u8; 32],
    ) -> VideoPump<'a> {
        VideoPump {
            connection,
            control_task,
            stream_config: &self.stream_config,
            media_rx: &mut self.media_rx,
            video: self.video.as_ref(),
            packet_rx: &mut self.packet_rx,
            stream: &mut self.stream,
            video_key,
        }
    }
}

/// The session-timeout action for the setup phase: close the connection.
fn close_on_session_timeout(
    connection: &lumina_transport::quic::QuicConnection,
) -> crate::session_limits::SessionCloser {
    let connection = connection.clone();
    Arc::new(move || connection.close(0, b"session_timeout"))
}

/// Negotiates the session intent, then wires the session's own encoder (or
/// control-only stand-ins) to the video subscription and opens the video
/// stream when the viewer agreed to video.
async fn negotiate_session_media(
    control_stream: &mut lumina_transport::quic::ControlStream,
    connection: &lumina_transport::quic::QuicConnection,
    video_factory: &viewer_video::ViewerVideoFactory,
    display: Arc<crate::display_selection::DisplaySelection>,
    session_id: &str,
    offer_video: bool,
    configured_video_codec: VideoCodec,
) -> lumina_core::error::Result<(SessionMedia, ControlMedia)> {
    let NegotiatedMedia {
        cursor_rx,
        video_enabled,
        cursor_enabled,
        video,
    } = negotiate_media(
        control_stream,
        video_factory,
        display,
        session_id,
        offer_video,
        configured_video_codec,
    )
    .await?;
    let stream_config = video
        .as_ref()
        .map(|video| video.settings.clone())
        .unwrap_or_else(|| {
            let (width, height, bitrate, fps) = video_factory.defaults;
            Arc::new(StreamRuntimeConfig::viewer(width, height, bitrate, fps))
        });
    let desktop_idle_signal = video
        .as_ref()
        .map(|video| video.idle.clone())
        .unwrap_or_else(|| Arc::new(AtomicU64::new(0)));
    let (media_tx, media_rx) = tokio::sync::watch::channel(video_enabled);
    let packet_rx = video
        .as_ref()
        .filter(|_| video_enabled)
        .map(|video| video.subscribe());
    let stream = if video_enabled {
        Some(connection.open_video_stream().await?)
    } else {
        None
    };
    Ok((
        SessionMedia {
            stream,
            packet_rx,
            media_rx,
            stream_config,
            video,
            video_enabled,
        },
        ControlMedia {
            media_tx,
            desktop_idle_signal,
            cursor_rx,
            cursor_enabled,
        },
    ))
}

fn spawn_control_task(
    control_transport: control_transport::QuicControl,
    control_session: control::ControlSession,
) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        if let Err(error) = control::run_control_loop(control_transport, control_session).await {
            warn!("control loop ended: {error}");
        }
    })
}

/// Accept TCP tunnel bi-streams opened by the viewer and dial their targets
/// on this host. Runs until the QUIC connection stops accepting streams.
/// Every stream the viewer opens is re-checked against live trust.
fn spawn_tunnel_acceptor(
    connection: &lumina_transport::quic::QuicConnection,
    live_trust: &Arc<trust_store::LiveTrustState>,
    tunnel_policy: &Arc<crate::tunnel_policy::TunnelPolicy>,
    tunnel_grant: TrustedCredential,
) {
    let tunnel_conn = connection.clone();
    let tunnel_trust = live_trust.clone();
    let tunnel_targets = tunnel_policy.clone();
    tokio::spawn(lumina_transport::quic::run_tunnel_acceptor(
        tunnel_conn,
        move || trust_store::tunnel_open_permitted(&tunnel_trust, &tunnel_grant),
        move |address| tunnel_targets.permits(address),
        lumina_transport::quic::TunnelLimits::default(),
    ));
}

/// The session intent the viewer agreed to, and its opened video when offered.
struct NegotiatedMedia {
    cursor_rx: Option<tokio::sync::watch::Receiver<Option<RemoteCursorUpdate>>>,
    video_enabled: bool,
    cursor_enabled: bool,
    video: Option<viewer_video::ViewerVideo>,
}

/// Agrees on video, codec, cursor and stream profile with the viewer, then
/// opens this session's own encoder when video is offered.
async fn negotiate_media(
    control_stream: &mut lumina_transport::quic::ControlStream,
    video_factory: &viewer_video::ViewerVideoFactory,
    display: Arc<crate::display_selection::DisplaySelection>,
    session_id: &str,
    offer_video: bool,
    configured_video_codec: VideoCodec,
) -> lumina_core::error::Result<NegotiatedMedia> {
    let cursor_rx = remote_cursor::receiver();
    let (video_enabled, cursor_enabled, profile) =
        lumina_transport::session_intent::server_with_cursor_codec_and_profile(
            control_stream,
            offer_video,
            configured_video_codec,
            cursor_rx.is_some(),
            {
                let (max_width, max_height, bitrate_kbps, max_fps) = video_factory.defaults;
                lumina_core::control::StreamConfigPayload {
                    max_width,
                    max_height,
                    bitrate_kbps,
                    max_fps,
                    color_space: "SRGB".into(),
                }
            },
        )
        .await?;
    let video = if offer_video {
        Some(
            video_factory
                .open(session_id, profile, display)
                .map_err(lumina_core::error::LuminaError::Capture)?,
        )
    } else {
        None
    };
    Ok(NegotiatedMedia {
        cursor_rx,
        video_enabled,
        cursor_enabled,
        video,
    })
}

/// What a successful E2EE handshake admits a viewer to.
struct AdmittedViewer {
    control_stream: lumina_transport::quic::ControlStream,
    video_key: [u8; 32],
    permissions: control::HostPermissions,
    host_permissions: control::HostPermissions,
    admitted_grant: TrustedCredential,
}

/// Accepts the viewer's control stream and authenticates it. An unpaired
/// device's access request is answered here and yields `None`.
async fn admit_viewer(
    connection: &lumina_transport::quic::QuicConnection,
    host_identity: &lumina_transport::HostIdentity,
    live_trust: &Arc<trust_store::LiveTrustState>,
    session_id: &str,
    fallback_permissions: control::HostPermissions,
) -> lumina_core::error::Result<Option<AdmittedViewer>> {
    // The viewer opens control and writes ClientHello first. Only after the
    // authenticated handshake does the host open the video stream it writes.
    let mut control_stream =
        tokio::time::timeout(Duration::from_secs(3), connection.accept_control_stream())
            .await
            .map_err(|_| {
                lumina_core::error::LuminaError::Transport(
                    "timed out waiting for control stream".into(),
                )
            })??;
    // E2EE handshake (host side). Control and tunnel traffic remain unavailable
    // until the viewer proves the session credential and control crypto is on.
    // A device that isn't paired opens with an access request instead of a handshake.
    let first = tokio::time::timeout(Duration::from_secs(3), control_stream.recv_message())
        .await
        .map_err(|_| {
            lumina_core::error::LuminaError::Transport("viewer handshake timed out".into())
        })??;
    if matches!(
        first.kind,
        lumina_core::control::MSG_ACCESS_ASK | lumina_core::control::MSG_ACCESS_REQUEST
    ) {
        access_request::handle(
            &mut control_stream,
            first,
            connection.remote_address(),
            connection.access_channel_binding()?,
        )
        .await?;
        let _ = live_trust.refresh_async().await;
        return Ok(None);
    }
    let mut peeked = access_request::Peeked {
        first: Some(first),
        inner: &mut control_stream,
    };
    let host = lumina_transport::handshake::HostProof {
        identity: host_identity,
        channel_binding: connection.handshake_channel_binding()?,
    };
    let (video_key, permissions, host_permissions, admitted_grant) = match tokio::time::timeout(
        Duration::from_secs(8),
        authenticate_direct_control(&mut peeked, Some(host), live_trust),
    )
    .await
    .map_err(|_| lumina_core::error::LuminaError::Transport("Authentication timed out".into()))?
    {
        Ok((authenticated, admitted_grant)) => {
            audit::record_auth_attempt(session_id, true);
            device_activity::admitted(
                session_id,
                &admitted_grant.device_id,
                connection.remote_address(),
            );
            // Session permissions are ALWAYS the intersection of the
            // host's own policy (CLI flags), the paired device's scopes,
            // and current host capabilities: a device grant can never
            // widen a host restriction. `permissions_for_scopes` is
            // private to control.rs, so this is the only scope→session
            // permission path in the binary.
            let capabilities = control::HostPermissions {
                view: true,
                input: true,
                clipboard: true,
                files: true,
                app_launch: true,
                theme: true,
                system: true,
                admin: true,
            };
            let permissions = control::effective_permissions(
                &fallback_permissions,
                &admitted_grant.scopes,
                &capabilities,
            );
            let host_policy = fallback_permissions;
            (
                authenticated.secret.key(LABEL_VIDEO_S2C),
                permissions,
                host_policy,
                admitted_grant,
            )
        }
        Err(error) => {
            warn!("viewer E2EE handshake failed: {error}");
            audit::record_auth_attempt(session_id, false);
            if matches!(error, lumina_core::error::LuminaError::Auth(_)) {
                connection.close_authentication_failed();
            }
            return Err(error);
        }
    };
    Ok(Some(AdmittedViewer {
        control_stream,
        video_key,
        permissions,
        host_permissions,
        admitted_grant,
    }))
}

/// The session's video side, borrowed from `stream_to_client`, which keeps
/// owning (and later dropping) every piece.
struct VideoPump<'a> {
    connection: &'a lumina_transport::quic::QuicConnection,
    control_task: &'a mut tokio::task::JoinHandle<()>,
    stream_config: &'a Arc<StreamRuntimeConfig>,
    media_rx: &'a mut tokio::sync::watch::Receiver<bool>,
    video: Option<&'a viewer_video::ViewerVideo>,
    packet_rx: &'a mut Option<tokio::sync::broadcast::Receiver<EncodedVideoFrame>>,
    stream: &'a mut Option<lumina_transport::quic::VideoStream>,
    video_key: &'a [u8; 32],
}

/// Forwards encoded frames to the viewer at its frame rate, starting each
/// chain at a keyframe, until control ends or the packet source closes.
async fn pump_video(mut pump: VideoPump<'_>) -> lumina_core::error::Result<()> {
    let mut state = PumpState::new(pump.stream_config, pump.video_key);
    loop {
        let encoded = match pump.next_encoded_frame(&mut state).await? {
            PumpStep::Ready(encoded) => encoded,
            PumpStep::Skip => continue,
            PumpStep::Stop => break,
        };

        // Mid-session MSG_STREAM_CONFIG fps changes must re-engage the send
        // pacing: recompute the interval and drop any accumulated deficit so
        // a burst after lowering the cap cannot fire immediately.
        state.follow_frame_rate(pump.stream_config);
        // Encoded interframes depend on preceding frames. Dropping arbitrary
        // packets to coalesce a backlog corrupts that dependency chain.
        if !pump.passes_keyframe_gate(&mut state, &encoded) {
            continue;
        }
        if let PumpStep::Stop = pump.send_frame(&mut state, encoded).await? {
            break;
        }
    }

    Ok(())
}

/// What the video pump does after one step of its loop.
enum PumpStep<T> {
    Ready(T),
    Skip,
    Stop,
}

/// Pacing, encryption and keyframe-chain state carried between frames.
struct PumpState {
    current_fps: u32,
    frame_interval: Duration,
    next_send: Instant,
    frames_sent: u64,
    encryptor: Encryptor,
    waiting_for_keyframe: bool,
}

impl PumpState {
    fn new(stream_config: &StreamRuntimeConfig, video_key: &[u8; 32]) -> Self {
        let (_, _, _, initial_fps, _) = stream_config.snapshot();
        Self {
            current_fps: initial_fps,
            frame_interval: Duration::from_micros(1_000_000 / u64::from(initial_fps.max(1))),
            next_send: Instant::now(),
            frames_sent: 0,
            encryptor: Encryptor::new(video_key),
            waiting_for_keyframe: true,
        }
    }

    fn follow_frame_rate(&mut self, stream_config: &StreamRuntimeConfig) {
        let (_, _, _, fps, _) = stream_config.snapshot();
        if fps != self.current_fps {
            self.current_fps = fps;
            self.frame_interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
            self.next_send = Instant::now();
        }
    }

    /// Restart the chain at the next keyframe.
    fn await_keyframe(&mut self, stream_config: &StreamRuntimeConfig) {
        stream_config.request_keyframe();
        self.waiting_for_keyframe = true;
    }
}

impl VideoPump<'_> {
    fn trace_owner(&self) -> u64 {
        self.stream
            .as_ref()
            .map(|video| video.trace_owner())
            .unwrap_or(0)
    }

    /// Waits for the next encoded frame while serving control completion,
    /// video subscription changes and keyframe-recovery wakeups.
    async fn next_encoded_frame(
        &mut self,
        state: &mut PumpState,
    ) -> lumina_core::error::Result<PumpStep<EncodedVideoFrame>> {
        if self
            .stream
            .as_ref()
            .is_some_and(|video| video.take_keyframe_request())
        {
            state.await_keyframe(self.stream_config);
        }
        let recovery_wakeup = self
            .stream
            .as_ref()
            .map(lumina_transport::quic::VideoStream::keyframe_recovery_wakeup);
        Ok(tokio::select! {
            result = &mut *self.control_task => {
                if let Err(error) = result { warn!("control task ended: {error}"); }
                PumpStep::Stop
            },
            changed = self.media_rx.changed() => {
                if changed.is_err() { return Ok(PumpStep::Stop); }
                self.apply_video_subscription(state).await?;
                PumpStep::Skip
            },
            _ = async {
                match recovery_wakeup {
                    Some(wakeup) => wakeup.await,
                    None => std::future::pending().await,
                }
            } => {
                if let Some(video) = self.stream.as_ref() { video.retry_keyframe_recovery(); }
                PumpStep::Skip
            },
            recv = next_video_frame(&mut *self.stream, &mut *self.packet_rx, self.stream_config) => match recv? {
                Ok(frame) => PumpStep::Ready(frame),
                Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => {
                    state.await_keyframe(self.stream_config);
                    PumpStep::Skip
                },
                Err(tokio::sync::broadcast::error::RecvError::Closed) => PumpStep::Stop,
            },
        })
    }

    /// Follows the viewer's video subscription: resubscribe (from a
    /// keyframe) and open the stream when it turns on, pause when it is off.
    async fn apply_video_subscription(
        &mut self,
        state: &mut PumpState,
    ) -> lumina_core::error::Result<()> {
        if *self.media_rx.borrow_and_update() {
            if self.packet_rx.is_none() {
                let Some(video) = self.video else {
                    return Ok(());
                };
                *self.packet_rx = Some(video.subscribe());
                state.await_keyframe(self.stream_config);
                state.next_send = Instant::now();
            }
            if self.stream.is_none() {
                *self.stream = Some(self.connection.open_video_stream().await?);
            }
        } else {
            *self.packet_rx = None;
            if let Some(video) = self.stream.as_mut() {
                video.pause();
            }
        }
        Ok(())
    }

    /// Whether `encoded` may be sent: while waiting for a keyframe every
    /// interframe is skipped (and traced as rejected).
    fn passes_keyframe_gate(&self, state: &mut PumpState, encoded: &EncodedVideoFrame) -> bool {
        if state.waiting_for_keyframe {
            if !encoded.is_keyframe {
                lumina_core::stage_trace::Span::start(
                    lumina_core::stage_trace::Stage::KeyframeSkip,
                    self.trace_owner(),
                    encoded.timestamp_us,
                )
                .finish(lumina_core::stage_trace::Outcome::Rejected, [0; 4]);
                return false;
            }
            state.waiting_for_keyframe = false;
        }
        true
    }

    /// Encrypts and sends one frame, then waits for the next frame slot.
    async fn send_frame(
        &mut self,
        state: &mut PumpState,
        encoded: EncodedVideoFrame,
    ) -> lumina_core::error::Result<PumpStep<()>> {
        let mut packet = VideoPacket {
            timestamp_us: encoded.timestamp_us,
            width: encoded.width,
            height: encoded.height,
            keyframe: encoded.is_keyframe,
            encrypted: false,
            payload: encoded.data,
        };
        encrypt_video_packet(&mut state.encryptor, &mut packet, &[])?;
        if let Some(video) = self.stream.as_mut() {
            // Race the (time-bounded) write against control completion: a
            // viewer that stops reading must not keep this session and its
            // viewer slot alive after control has ended.
            let sent = match session_media::unless_control_ended(
                self.control_task,
                video.send_packet(&packet),
            )
            .await
            {
                Some(sent) => sent?,
                None => return Ok(PumpStep::Stop),
            };
            if !sent {
                state.await_keyframe(self.stream_config);
                return Ok(PumpStep::Skip);
            }
        }
        state.frames_sent += 1;
        if state.frames_sent == 1 {
            info!(
                keyframe = packet.keyframe,
                bytes = packet.payload.len(),
                "first video packet sent to viewer"
            );
        }
        if state.frames_sent.is_multiple_of(60) {
            info!("streamed {} video packets to viewer", state.frames_sent);
        }

        pace_next_send(
            &mut state.next_send,
            state.frame_interval,
            self.trace_owner(),
            packet.timestamp_us,
        )
        .await;
        Ok(PumpStep::Ready(()))
    }
}

/// Waits until the viewer can take a packet, then for the next encoded frame.
async fn next_video_frame(
    stream: &mut Option<lumina_transport::quic::VideoStream>,
    packet_rx: &mut Option<tokio::sync::broadcast::Receiver<EncodedVideoFrame>>,
    stream_config: &StreamRuntimeConfig,
) -> lumina_core::error::Result<Result<EncodedVideoFrame, tokio::sync::broadcast::error::RecvError>>
{
    if packet_rx.is_some()
        && let Some(video) = stream.as_mut()
    {
        let (_, _, _, fps, _) = stream_config.snapshot();
        video.set_frame_rate(fps);
        video.ready_for_packet().await?;
    }
    let span = lumina_core::stage_trace::Span::start(
        lumina_core::stage_trace::Stage::BroadcastRead,
        stream
            .as_ref()
            .map(|video| video.trace_owner())
            .unwrap_or(0),
        0,
    );
    let result = match packet_rx.as_mut() {
        Some(receiver) => receiver.recv().await,
        None => std::future::pending().await,
    };
    span.source_pts(result.as_ref().map(|frame| frame.timestamp_us).unwrap_or(0))
        .finish(
            if result.is_ok() {
                lumina_core::stage_trace::Outcome::Success
            } else {
                lumina_core::stage_trace::Outcome::Error
            },
            match &result {
                Ok(frame) => [frame.timestamp_us, u64::from(frame.is_keyframe), 0, 0],
                Err(tokio::sync::broadcast::error::RecvError::Lagged(count)) => [0, 0, *count, 0],
                _ => [0; 4],
            },
        );
    Ok::<_, lumina_core::error::LuminaError>(result)
}

/// Sleeps until the next frame slot so sends never exceed the frame rate.
async fn pace_next_send(
    next_send: &mut Instant,
    frame_interval: Duration,
    trace_owner: u64,
    timestamp_us: u64,
) {
    *next_send += frame_interval;
    let delay = next_send.saturating_duration_since(Instant::now());
    if !delay.is_zero() {
        let span = lumina_core::stage_trace::Span::start(
            lumina_core::stage_trace::Stage::Pacing,
            trace_owner,
            timestamp_us,
        );
        tokio::time::sleep(delay).await;
        span.finish(
            lumina_core::stage_trace::Outcome::Success,
            [delay.as_micros() as u64, 0, 0, 0],
        );
    }
}
