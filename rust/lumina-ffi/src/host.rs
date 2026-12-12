use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::{TrySendError, sync_channel};
use std::thread;
use std::time::Instant;

use lumina_core::control::{AudioFramePayload, ControlMessage, DisplayInfo};
use lumina_core::protocol::VideoPacket;
use lumina_crypto::{Encryptor, LABEL_VIDEO_S2C, encrypt_video_packet};
use lumina_transport::quic::{ControlStream, QuicConfig, QuicServer, VideoStream};
use lumina_transport::tls;
use parking_lot::Mutex;

use crate::{LuminaEncodedPacket, LuminaFfiError};

mod control_loop;
mod input_admission;
mod input_queue;
mod media;
pub(crate) mod private_paths;

use control_loop::run_host_control_loop;
pub use input_admission::NativeHostInputAdmission;
pub(crate) use input_queue::host_forward_viewer_input;
#[cfg(test)]
use input_queue::{HOST_INPUT_CALLBACK, HOST_INPUT_QUEUE};
use input_queue::{HostInputAuthority, host_forward_granted_control};
#[cfg(test)]
pub(crate) use input_queue::{HostInputCallback, set_host_input_callback};
#[cfg(feature = "webrtc")]
pub(crate) use input_queue::{
    host_forward_granted_transport_clipboard, host_forward_granted_transport_input,
};
use media::HostVideoReady;
pub use media::configure_host_video;
#[cfg(feature = "webrtc")]
pub(crate) use media::{host_apply_granted_stream_config, host_video_readiness};
mod grants;
#[cfg(feature = "webrtc")]
pub(crate) use grants::host_identity;
#[cfg(any(test, feature = "webrtc"))]
pub(crate) use grants::resolve_host_grant;
pub(crate) use grants::{HostGrantSnapshot, host_grant_is_current};
use grants::{HostLifetime, current_host_grant, revoke_grant_locked};
pub use grants::{create_host_invitation, host_relay_authorization, revoke_host_invitation};

const PACKET_QUEUE_DEPTH: usize = 4;

struct HostSession {
    connection: lumina_transport::quic::QuicConnection,
    grant: HostGrantSnapshot,
    lifetime: Arc<HostLifetime>,
    packets: crate::host_packets::HostPackets,
    encryptor: Mutex<Encryptor>,
    /// Input direction belongs to this admitted peer and ends with it.
    switched_sides: AtomicBool,
}

#[derive(Debug, Clone, Copy, uniffi::Record)]
pub struct HostStreamConfig {
    pub max_width: u32,
    pub max_height: u32,
    pub bitrate_kbps: u32,
    pub max_fps: u32,
}

struct HostEngineState {
    session: Option<HostSession>,
    running: AtomicBool,
    stream_max_width: AtomicU32,
    stream_max_height: AtomicU32,
    stream_bitrate_kbps: AtomicU32,
    stream_max_fps: AtomicU32,
    host_grant: Option<HostGrantSnapshot>,
    host_certificate: Option<Vec<u8>>,
    /// The listener's certificate and key; signs bound handshakes on
    /// both the QUIC listener and relay sessions.
    host_identity: Option<Arc<lumina_transport::HostIdentity>>,
    video_ready: Option<HostVideoReady>,
    listener_lifetime: Option<Arc<HostLifetime>>,
    /// Bumped every time a new viewer session is installed. Background tasks
    /// (control loop, packet sender) capture the value they were started with
    /// so stale teardown cannot clobber a newer session.
    session_generation: AtomicU64,
    /// Display index the viewer selected. The app-side capture loop polls
    /// [`host_selected_display`] (same convention as the stream-config
    /// getters) so MSG_SELECT_DISPLAY actually retargets capture on both the
    /// QUIC and WebRTC app-host paths.
    selected_display: AtomicUsize,
    keyframe_requested: AtomicBool,
}

impl Default for HostEngineState {
    fn default() -> Self {
        Self {
            session: None,
            running: AtomicBool::new(false),
            stream_max_width: AtomicU32::new(1920),
            stream_max_height: AtomicU32::new(1080),
            stream_bitrate_kbps: AtomicU32::new(12_000),
            stream_max_fps: AtomicU32::new(60),
            host_grant: None,
            host_certificate: None,
            host_identity: None,
            video_ready: None,
            listener_lifetime: None,
            session_generation: AtomicU64::new(0),
            selected_display: AtomicUsize::new(0),
            keyframe_requested: AtomicBool::new(false),
        }
    }
}

impl HostEngineState {
    fn owns_grant(&self, grant: &HostGrantSnapshot) -> bool {
        self.running.load(Ordering::SeqCst)
            && !grant.stop.stopped.load(Ordering::SeqCst)
            && Instant::now() < grant.deadline
            && grant.allows("view")
            && self.host_grant.as_ref().is_some_and(|current| {
                current.id == grant.id && Arc::ptr_eq(&current.stop, &grant.stop)
            })
    }

    fn stream_config(&self) -> HostStreamConfig {
        HostStreamConfig {
            max_width: self.stream_max_width.load(Ordering::SeqCst),
            max_height: self.stream_max_height.load(Ordering::SeqCst),
            bitrate_kbps: self.stream_bitrate_kbps.load(Ordering::SeqCst),
            max_fps: self.stream_max_fps.load(Ordering::SeqCst),
        }
    }
    /// Clear the active session (and the audio sender) if `generation` is
    /// still current. Called when a control loop or packet sender ends so
    /// viewer disconnects are reflected in host_is_viewer_connected() even
    /// before stop_host().
    fn clear_session_if_current(&mut self, generation: u64) {
        if self.session_generation.load(Ordering::SeqCst) != generation {
            return;
        }
        if let Some(session) = self.session.take() {
            session.lifetime.stop();
            session.connection.close(0, b"host session ended");
        }
        *HOST_AUDIO_TX.lock() = None;
    }

    fn apply_stream_config(
        &self,
        max_width: u32,
        max_height: u32,
        bitrate_kbps: u32,
        max_fps: u32,
    ) {
        let limit = self
            .video_ready
            .map(|ready| ready.limits)
            .unwrap_or(HostStreamConfig {
                max_width: 1920,
                max_height: 1080,
                bitrate_kbps: 12_000,
                max_fps: 60,
            });
        self.stream_max_width
            .store(max_width.clamp(320, limit.max_width), Ordering::SeqCst);
        self.stream_max_height
            .store(max_height.clamp(240, limit.max_height), Ordering::SeqCst);
        self.stream_bitrate_kbps.store(
            bitrate_kbps.clamp(1_000, limit.bitrate_kbps),
            Ordering::SeqCst,
        );
        self.stream_max_fps
            .store(max_fps.clamp(1, limit.max_fps), Ordering::SeqCst);
    }
}

static HOST: std::sync::LazyLock<Mutex<HostEngineState>> =
    std::sync::LazyLock::new(|| Mutex::new(HostEngineState::default()));

static HOST_AUDIO_TX: std::sync::LazyLock<
    Mutex<Option<tokio::sync::mpsc::Sender<AudioFramePayload>>>,
> = std::sync::LazyLock::new(|| Mutex::new(None));

/// Whether reverse control is active on the host.
#[uniffi::export]
pub fn host_switched_sides() -> bool {
    HOST.lock().session.as_ref().is_some_and(|session| {
        !session.lifetime.stopped.load(Ordering::SeqCst)
            && session.switched_sides.load(Ordering::SeqCst)
    })
}

/// Validate a viewer display selection against the advertised display list.
/// An unknown count (0 — no list published, the usual app-host case) accepts:
/// the app-side capture applies the selection against its real displays.
pub(crate) fn display_selection_is_valid(index: usize, display_count: usize) -> bool {
    display_count == 0 || index < display_count
}

/// Index of the display the viewer selected for capture. The app-side capture
/// loop polls this (same convention as [`host_stream_config`]) so
/// MSG_SELECT_DISPLAY retargets the captured screen.
#[uniffi::export]
pub fn host_selected_display() -> u32 {
    u32::try_from(HOST.lock().selected_display.load(Ordering::SeqCst)).unwrap_or(u32::MAX)
}

mod listener;

#[uniffi::export]
pub fn start_host(bind_addr: String, cert_path: String, _fps: u32) -> Result<(), LuminaFfiError> {
    let bind: SocketAddr = bind_addr
        .parse()
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let cert_path = PathBuf::from(cert_path);
    // Serialize listener creation with stop/restart, including the certificate write.
    let mut state = HOST.lock();
    if state.running.load(Ordering::SeqCst) {
        return Err(LuminaFfiError::AlreadyConnected);
    }
    let runtime =
        Arc::new(tokio::runtime::Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?);
    let server = {
        let _entered = runtime.enter();
        QuicServer::new(QuicConfig {
            bind_addr: bind,
            ..Default::default()
        })
        .map_err(|_| LuminaFfiError::ConnectionFailed)?
    };
    tls::write_certificate(&cert_path, server.identity())
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let host_identity = Arc::new(
        lumina_transport::HostIdentity::new(server.identity())
            .map_err(|_| LuminaFfiError::ConnectionFailed)?,
    );
    // Before the listener accepts anyone: viewers must never read or replace
    // the pinned certificate or the app's credential key through file access.
    private_paths::protect(Some(&cert_path));
    let lifetime = Arc::new(HostLifetime::default());
    #[cfg(test)]
    let _ = lifetime.listener_runtime.set(Arc::downgrade(&runtime));
    state.host_certificate = Some(server.identity().cert().as_ref().to_vec());
    state.host_identity = Some(host_identity.clone());
    state.listener_lifetime = Some(lifetime.clone());
    state.running.store(true, Ordering::SeqCst);
    drop(state);
    listener::spawn_listener(runtime, server, host_identity, lifetime);
    Ok(())
}

#[uniffi::export]
pub fn stop_host() -> Result<(), LuminaFfiError> {
    let mut state = HOST.lock();
    state.running.store(false, Ordering::SeqCst);
    revoke_grant_locked(&mut state);
    if let Some(lifetime) = state.listener_lifetime.take() {
        lifetime.stop();
    }
    state.host_certificate = None;
    state.host_identity = None;
    state.video_ready = None;
    state.keyframe_requested.store(false, Ordering::SeqCst);
    Ok(())
}

#[uniffi::export]
pub fn host_is_viewer_connected() -> bool {
    let direct_connected = HOST.lock().session.as_ref().is_some_and(|session| {
        !session.lifetime.stopped.load(Ordering::SeqCst)
            && !session.grant.stop.stopped.load(Ordering::SeqCst)
            && Instant::now() < session.grant.deadline
            && session.grant.allows("view")
    });
    #[cfg(feature = "webrtc")]
    {
        direct_connected || crate::webrtc_transport::webrtc_host_is_connected()
    }
    #[cfg(not(feature = "webrtc"))]
    {
        direct_connected
    }
}

#[uniffi::export]
pub fn host_stream_config() -> HostStreamConfig {
    HOST.lock().stream_config()
}

#[uniffi::export]
pub fn host_send_video_packet(packet: LuminaEncodedPacket) -> Result<(), LuminaFfiError> {
    let mut state = HOST.lock();
    if !state.running.load(Ordering::SeqCst) {
        return Err(LuminaFfiError::NotInitialized);
    }
    let mut video_packet = VideoPacket {
        width: packet.width,
        height: packet.height,
        timestamp_us: packet.timestamp_us,
        keyframe: packet.keyframe,
        encrypted: false,
        payload: packet.payload,
    };
    if let Some(session) = state.session.as_mut() {
        if session.lifetime.stopped.load(Ordering::SeqCst)
            || session.grant.stop.stopped.load(Ordering::SeqCst)
            || Instant::now() >= session.grant.deadline
            || !session.grant.allows("view")
        {
            // Capture remains active while invitations or viewers change.
            return Ok(());
        }
        encrypt_video_packet(&mut session.encryptor.lock(), &mut video_packet, &[])
            .map_err(|_| LuminaFfiError::Transport)?;
        return match session.packets.send(video_packet) {
            Ok(()) | Err(TrySendError::Full(_)) => Ok(()),
            Err(TrySendError::Disconnected(_)) => {
                let generation = state.session_generation.load(Ordering::SeqCst);
                state.clear_session_if_current(generation);
                Err(LuminaFfiError::Transport)
            }
        };
    }
    drop(state);
    #[cfg(feature = "webrtc")]
    {
        capture_publication_result(crate::webrtc_transport::webrtc_host_send_video_packet(
            video_packet,
        ))
    }
    #[cfg(not(feature = "webrtc"))]
    Ok(())
}

// No admitted peer is an expected capture state. Keep encoding and transport
// failures visible; only an absent or retired authority drops this packet.
#[cfg(feature = "webrtc")]
fn capture_publication_result(result: Result<(), LuminaFfiError>) -> Result<(), LuminaFfiError> {
    match result {
        Err(LuminaFfiError::NotInitialized | LuminaFfiError::AuthFailed)
            if HOST.lock().running.load(Ordering::SeqCst) =>
        {
            Ok(())
        }
        result => result,
    }
}

#[uniffi::export]
pub fn host_send_audio(samples: Vec<u8>) -> Result<(), LuminaFfiError> {
    if samples.is_empty() {
        return Ok(());
    }
    if !HOST.lock().running.load(Ordering::SeqCst) {
        return Err(LuminaFfiError::NotInitialized);
    }
    let Some(grant) = current_host_grant() else {
        return Ok(());
    };
    if !grant.allows("view") {
        return Ok(());
    }
    let frame = AudioFramePayload {
        timestamp_us: std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_micros().min(u64::MAX as u128) as u64)
            .unwrap_or(0),
        sample_rate: 48_000,
        channels: 1,
        samples,
    };

    if let Some(tx) = HOST_AUDIO_TX.lock().clone() {
        let _ = tx.try_send(frame);
        return Ok(());
    }

    #[cfg(feature = "webrtc")]
    {
        capture_publication_result(crate::webrtc_transport::webrtc_host_send_control(
            &ControlMessage::audio_frame(&frame),
        ))
    }

    #[cfg(not(feature = "webrtc"))]
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    mod grants_tests;

    struct ControlDispatchPause {
        entered: tokio::sync::Semaphore,
        resume: tokio::sync::Semaphore,
        finished: tokio::sync::Semaphore,
    }
    pub(super) struct ControlDispatchGuard(Arc<ControlDispatchPause>);
    impl Drop for ControlDispatchGuard {
        fn drop(&mut self) {
            self.0.finished.add_permits(1);
        }
    }
    static CONTROL_DISPATCH_PAUSE: Mutex<Option<(u8, Arc<ControlDispatchPause>)>> =
        Mutex::new(None);

    pub(super) async fn pause_admitted_control(kind: u8) -> Option<ControlDispatchGuard> {
        let pause = {
            let mut pending = CONTROL_DISPATCH_PAUSE.lock();
            if pending.as_ref().is_some_and(|(wanted, _)| *wanted == kind) {
                pending.take().map(|(_, pause)| pause)
            } else {
                None
            }
        };
        if let Some(pause) = pause {
            pause.entered.add_permits(1);
            let permit = pause.resume.acquire().await.unwrap();
            permit.forget();
            return Some(ControlDispatchGuard(pause));
        }
        None
    }

    #[test]
    fn display_selection_validation_matches_advertised_list() {
        assert!(display_selection_is_valid(0, 1));
        assert!(display_selection_is_valid(2, 3));
        assert!(!display_selection_is_valid(3, 3));
        // No published list (webrtc app-host): the app validates on apply.
        assert!(display_selection_is_valid(0, 0));
    }

    #[test]
    fn host_without_owner_invitation_rejects_direct_handshake() {
        const CHILD: &str = "LUMINA_EMBEDDED_HOST_GRANT_CHILD";
        if std::env::var_os(CHILD).is_none() {
            let output = std::process::Command::new(std::env::current_exe().unwrap())
                .args([
                    "--exact",
                    "host::tests::host_without_owner_invitation_rejects_direct_handshake",
                    "--nocapture",
                ])
                .env(CHILD, "1")
                .output()
                .unwrap();
            assert!(
                output.status.success(),
                "actual embedded host child failed: {}\n{}",
                String::from_utf8_lossy(&output.stdout),
                String::from_utf8_lossy(&output.stderr)
            );
            return;
        }
        let reserve = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        let address = reserve.local_addr().unwrap();
        drop(reserve);
        let cert = std::env::temp_dir().join(format!(
            "lumina-embedded-host-grant-{}.der",
            std::process::id()
        ));
        let runtime = tokio::runtime::Runtime::new().unwrap();
        start_host(address.to_string(), cert.to_string_lossy().into_owned(), 60).unwrap();
        let authenticated_without_invitation = runtime.block_on(async {
            let client = lumina_transport::quic::QuicClient::with_trusted_cert(
                QuicConfig {
                    bind_addr: "127.0.0.1:0".parse().unwrap(),
                    ..QuicConfig::default()
                },
                &tls::load_certificate(&cert).unwrap(),
            )
            .unwrap();
            let connection = client.connect(address).await.unwrap();
            let Ok(mut control) = connection.open_control_stream().await else {
                return false;
            };
            tokio::time::timeout(
                std::time::Duration::from_secs(4),
                lumina_transport::client_handshake(&mut control, &[]),
            )
            .await
            .is_ok_and(|result| result.is_ok())
        });
        let _ = stop_host();
        let _ = std::fs::remove_file(cert);
        assert!(
            !authenticated_without_invitation,
            "Embedded host authenticated a viewer without an owner-created invitation"
        );
    }
}

/// Capture consumes a recovery request only from the current host authority.
#[uniffi::export]
pub fn host_take_keyframe_request() -> bool {
    let state = HOST.lock();
    let active = state.running.load(Ordering::SeqCst)
        && state.host_grant.as_ref().is_some_and(|grant| {
            !grant.stop.stopped.load(Ordering::SeqCst)
                && Instant::now() < grant.deadline
                && grant.allows("view")
        });
    active && state.keyframe_requested.swap(false, Ordering::SeqCst)
}

#[cfg(feature = "webrtc")]
pub(crate) fn host_request_granted_keyframe(
    grant: &HostGrantSnapshot,
) -> Result<(), LuminaFfiError> {
    let state = HOST.lock();
    if !state.owns_grant(grant) {
        return Err(LuminaFfiError::AuthFailed);
    }
    state.keyframe_requested.store(true, Ordering::SeqCst);
    Ok(())
}

#[cfg(feature = "webrtc")]
pub(crate) fn host_granted_selected_display(grant: &HostGrantSnapshot) -> Option<usize> {
    let state = HOST.lock();
    state
        .owns_grant(grant)
        .then(|| state.selected_display.load(Ordering::SeqCst))
}

#[cfg(feature = "webrtc")]
pub(crate) fn host_apply_granted_selected_display(
    grant: &HostGrantSnapshot,
    index: usize,
) -> Result<(), LuminaFfiError> {
    let state = HOST.lock();
    if !state.owns_grant(grant) {
        return Err(LuminaFfiError::AuthFailed);
    }
    state.selected_display.store(index, Ordering::SeqCst);
    Ok(())
}
