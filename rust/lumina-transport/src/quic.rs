use std::collections::VecDeque;
use std::future::Future;
use std::net::SocketAddr;
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc,
};
use std::time::Duration;

use lumina_core::control::ControlMessage;
use lumina_core::error::{LuminaError, Result};
use lumina_core::protocol::VideoPacket;
use lumina_core::stage_trace::{Outcome, Span, Stage};
use lumina_crypto::{Decryptor, Encryptor, MIN_RECORD_LEN};
use parking_lot::Mutex;
use quinn::rustls::pki_types::CertificateDer;
use quinn::{Connection, Endpoint, RecvStream, SendStream};
use tokio::io::AsyncReadExt;
use tokio::sync::{mpsc, oneshot, Notify};
use tokio::time;

use crate::tls::{self, SelfSigned};

/// A pinned host rejected or revoked the viewer's pairing credential. Other
/// application close codes do not imply an authentication failure.
pub const AUTHENTICATION_CLOSE_CODE: u32 = 0x4c55_4d41;
/// The authenticated embedded host supports video, not control-only sessions.
pub const VIDEO_REQUIRED_CLOSE_CODE: u32 = 0x4c55_4d53;
pub const VIDEO_REQUIRED_MESSAGE: &str = "Turn on video to connect to this computer.";

fn application_close_error(error: &quinn::ConnectionError) -> Option<LuminaError> {
    let quinn::ConnectionError::ApplicationClosed(close) = error else {
        return None;
    };
    if close.error_code == AUTHENTICATION_CLOSE_CODE.into() {
        Some(LuminaError::Auth(
            "pairing credential rejected; pair this device again".into(),
        ))
    } else if close.error_code == VIDEO_REQUIRED_CLOSE_CODE.into() {
        Some(LuminaError::NegotiationFailed(
            VIDEO_REQUIRED_MESSAGE.into(),
        ))
    } else {
        None
    }
}

fn connection_error(error: quinn::ConnectionError) -> LuminaError {
    application_close_error(&error).unwrap_or_else(|| LuminaError::Transport(error.to_string()))
}

fn control_read_error(error: std::io::Error) -> LuminaError {
    // Tokio's read_buf retains Quinn's typed ReadError inside io::Error.
    // Inspect that type rather than guessing from a peer's reason string.
    if let Some(quinn::ReadError::ConnectionLost(connection)) = error
        .get_ref()
        .and_then(|error| error.downcast_ref::<quinn::ReadError>())
    {
        if let Some(error) = application_close_error(connection) {
            return error;
        }
    }
    LuminaError::Transport(error.to_string())
}

fn control_write_error(error: quinn::WriteError) -> LuminaError {
    match error {
        quinn::WriteError::ConnectionLost(error) => connection_error(error),
        error => LuminaError::Transport(error.to_string()),
    }
}

#[cfg(test)]
#[path = "companion_channel_tests.rs"]
mod companion_channel_tests;

#[cfg(test)]
#[path = "quic_authentication_tests.rs"]
mod quic_authentication_tests;

#[cfg(test)]
#[path = "quic_listener_tests.rs"]
mod quic_listener_tests;

#[derive(Debug, Clone)]
pub struct QuicConfig {
    pub bind_addr: SocketAddr,
    pub max_idle_timeout_ms: u64,
    pub enable_bbr: bool,
    pub alpn: String,
    /// Host opt-in until matched device acceptance proves the datagram mode.
    pub experimental_video_datagrams: bool,
}

impl Default for QuicConfig {
    fn default() -> Self {
        Self {
            bind_addr: "0.0.0.0:4433".parse().expect("valid addr"),
            max_idle_timeout_ms: 30_000,
            // Quinn's default CUBIC reduced interactive video tail latency
            // in matched LAN acceptance. BBR remains an explicit option.
            enable_bbr: false,
            alpn: "lumina/1".to_string(),
            experimental_video_datagrams: false,
        }
    }
}

impl QuicConfig {
    /// Viewer sockets use an ephemeral port in the destination's address family.
    pub fn client_for(remote: SocketAddr) -> Self {
        Self {
            bind_addr: SocketAddr::new(
                if remote.is_ipv6() {
                    std::net::Ipv6Addr::UNSPECIFIED.into()
                } else {
                    std::net::Ipv4Addr::UNSPECIFIED.into()
                },
                0,
            ),
            ..Self::default()
        }
    }
}

/// TLS handshakes run concurrently; this bounds how many may be in flight.
const MAX_PENDING_HANDSHAKES: usize = 64;
/// One source (IPv4 address or IPv6 /64) may hold this many of them.
pub const MAX_HANDSHAKES_PER_SOURCE: usize = 8;
/// A handshake that has not completed by then is abandoned.
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(5);

pub struct QuicServer {
    endpoint: Endpoint,
    identity: SelfSigned,
    video_datagrams: bool,
    handshakes: tokio::sync::Mutex<tokio::task::JoinSet<Result<QuicConnection>>>,
    handshake_budget: crate::source_budget::SourceBudget,
    diagnostics: Option<Arc<crate::quic_diagnostics::EndpointProbe>>,
}

impl QuicServer {
    pub fn new(config: QuicConfig) -> Result<Self> {
        let identity = tls::generate_self_signed()?;
        Self::new_with_identity(config, identity)
    }

    pub fn new_with_identity(config: QuicConfig, identity: SelfSigned) -> Result<Self> {
        let transport = tls::transport_config(config.enable_bbr, config.max_idle_timeout_ms);
        let server_config = tls::server_config_with_transport(&identity, transport)?;
        let (endpoint, diagnostics) =
            crate::quic_diagnostics::server(server_config, config.bind_addr)
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(Self {
            endpoint,
            identity,
            video_datagrams: config.experimental_video_datagrams,
            handshakes: tokio::sync::Mutex::new(tokio::task::JoinSet::new()),
            handshake_budget: crate::source_budget::SourceBudget::new(
                MAX_PENDING_HANDSHAKES,
                MAX_HANDSHAKES_PER_SOURCE,
            ),
            diagnostics,
        })
    }

    pub fn local_addr(&self) -> Result<SocketAddr> {
        self.endpoint
            .local_addr()
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub fn identity(&self) -> &SelfSigned {
        &self.identity
    }

    /// Retire this listener and give its reactor time to notify its own peers.
    /// The owner must bound this wait and retain its runtime until it returns.
    pub async fn close_and_drain(&self, error_code: u32, reason: &[u8]) {
        self.endpoint.close(error_code.into(), reason);
        self.endpoint.wait_idle().await;
    }

    pub async fn accept(&self) -> Result<QuicConnection> {
        // Keep TLS handshakes independent. One peer that never finishes cannot
        // park the listener, while this bounded set prevents unbounded spawning.
        let mut pending = self.handshakes.lock().await;
        loop {
            tokio::select! {
                incoming = self.endpoint.accept(), if pending.len() < MAX_PENDING_HANDSHAKES => {
                    let incoming = incoming.ok_or_else(|| LuminaError::Transport("server endpoint closed".into()))?;
                    // Stateless Retry first: no handshake state is created for
                    // a source address until the peer proves it can receive
                    // there, so spoofed Initials cannot fill the budget and the
                    // per-source cap below counts real addresses.
                    if !incoming.remote_address_validated() && incoming.may_retry() {
                        let _ = incoming.retry();
                        continue;
                    }
                    let permit = match self.handshake_budget.try_acquire(incoming.remote_address().ip()) {
                        Ok(permit) => permit,
                        Err(_) => {
                            tracing::warn!("refusing QUIC handshake from {}: too many in flight", incoming.remote_address());
                            incoming.refuse();
                            continue;
                        }
                    };
                    let diagnostics = self.diagnostics.clone();
                    let video_datagrams = self.video_datagrams;
                    pending.spawn(async move {
                        let _permit = permit;
                        let (connecting, probe) = match diagnostics {
                            Some(probe) => { let (connecting, pending) = probe.bind(|| incoming.accept()); (connecting, Some(pending)) }
                            None => (incoming.accept(), None),
                        };
                        let connection = tokio::time::timeout(HANDSHAKE_TIMEOUT, connecting.map_err(|error| LuminaError::Transport(error.to_string()))?)
                            .await.map_err(|_| LuminaError::Transport("TLS handshake timed out".into()))?
                            .map_err(|error| LuminaError::Transport(error.to_string()))?;
                        let diagnostics = probe.and_then(|pending| pending.connected(&connection));
                        Ok(QuicConnection::new(connection, None, video_datagrams, diagnostics))
                    });
                }
                completed = pending.join_next(), if !pending.is_empty() => {
                    if let Some(completed) = completed {
                        return completed.map_err(|error| LuminaError::Transport(error.to_string()))?;
                    }
                }
            }
        }
    }
}

pub struct QuicClient {
    endpoint: Endpoint,
    diagnostics: Option<Arc<crate::quic_diagnostics::EndpointProbe>>,
}

impl QuicClient {
    pub fn new(config: QuicConfig, identity: &SelfSigned) -> Result<Self> {
        let cert = identity.cert();
        Self::with_trusted_cert(config, &cert)
    }

    pub fn with_trusted_cert(config: QuicConfig, cert: &CertificateDer<'static>) -> Result<Self> {
        let transport = tls::transport_config(config.enable_bbr, config.max_idle_timeout_ms);
        let client_config = tls::client_config_from_cert_with_transport(cert, transport)?;
        let (mut endpoint, diagnostics) = crate::quic_diagnostics::client(config.bind_addr)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        endpoint.set_default_client_config(client_config);
        Ok(Self {
            endpoint,
            diagnostics,
        })
    }

    /// For asking a computer that isn't paired yet: accepts its certificate and keeps it.
    pub fn first_contact(config: QuicConfig) -> Result<(Self, tls::ObservedCertificate)> {
        let transport = tls::transport_config(config.enable_bbr, config.max_idle_timeout_ms);
        let (client_config, seen) = tls::first_contact_client_config(transport)?;
        let (mut endpoint, diagnostics) = crate::quic_diagnostics::client(config.bind_addr)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        endpoint.set_default_client_config(client_config);
        Ok((
            Self {
                endpoint,
                diagnostics,
            },
            seen,
        ))
    }

    pub async fn connect(&self, remote: SocketAddr) -> Result<QuicConnection> {
        let (connecting, pending) = match &self.diagnostics {
            Some(probe) => {
                let (connecting, pending) =
                    probe.bind(|| self.endpoint.connect(remote, "lumina.local"));
                (connecting, Some(pending))
            }
            None => (self.endpoint.connect(remote, "lumina.local"), None),
        };
        let connection = connecting
            .map_err(|error| LuminaError::Transport(error.to_string()))?
            .await
            .map_err(connection_error)?;
        let diagnostics = pending.and_then(|pending| pending.connected(&connection));
        Ok(QuicConnection::new(
            connection,
            Some(self.endpoint.clone()),
            true,
            diagnostics,
        ))
    }
}

#[derive(Clone)]
pub struct QuicConnection {
    connection: Connection,
    // Client sessions own their endpoint's reactor drainage. Server sessions
    // must never wait for all the other viewers sharing the server endpoint.
    client_endpoint: Option<Endpoint>,
    features: Arc<SessionFeatures>,
    allow_video_datagrams: bool,
    diagnostics: Option<Arc<crate::quic_diagnostics::ConnectionProbe>>,
}

#[derive(Default)]
struct SessionFeatures {
    file_transfer_status: AtomicBool,
    video_receipts: AtomicBool,
    video_datagrams: AtomicBool,
    datagram_video_owned: AtomicBool,
}

impl QuicConnection {
    pub fn file_transfer_status_enabled(&self) -> bool {
        self.features.file_transfer_status.load(Ordering::Acquire)
    }

    fn new(
        connection: Connection,
        client_endpoint: Option<Endpoint>,
        allow_video_datagrams: bool,
        diagnostics: Option<Arc<crate::quic_diagnostics::ConnectionProbe>>,
    ) -> Self {
        Self {
            connection,
            client_endpoint,
            features: Arc::new(SessionFeatures::default()),
            allow_video_datagrams,
            diagnostics,
        }
    }

    /// TLS exporter value for this connection, one input to the "Ask to connect" security
    /// code (`lumina_crypto::access_sas`). Never shown on its own: on its own it could be
    /// ground by whoever chooses the last handshake value.
    pub fn access_channel_binding(&self) -> Result<[u8; 32]> {
        let mut binding = [0u8; 32];
        self.connection
            .export_keying_material(&mut binding, b"EXPORTER-Lumina-access-sas-v1", b"")
            .map_err(|_| LuminaError::Auth("Could not verify this connection".into()))?;
        Ok(binding)
    }

    pub fn remote_address(&self) -> SocketAddr {
        self.connection.remote_address()
    }

    /// Bound bytes accepted into Quinn's send buffer, separately from peer
    /// receive credit. Callers leave the normal transport default unchanged.
    pub fn set_send_buffer_limit(&self, bytes: u64) {
        self.connection.set_send_window(bytes);
    }

    pub async fn open_video_stream(&self) -> Result<VideoStream> {
        self.require_video_available()?;
        let (send, recv) = self.connection.open_bi().await.map_err(connection_error)?;
        VideoStream::new(send, recv, self, true).await
    }

    pub async fn accept_video_stream(&self) -> Result<VideoStream> {
        self.require_video_available()?;
        let (send, recv) = self
            .connection
            .accept_bi()
            .await
            .map_err(connection_error)?;
        VideoStream::new(send, recv, self, false).await
    }

    fn require_video_available(&self) -> Result<()> {
        if self.features.video_datagrams.load(Ordering::Acquire)
            && self.features.datagram_video_owned.load(Ordering::Acquire)
        {
            return Err(LuminaError::Transport(
                "video datagrams already have an owner; reconnect before replacing media".into(),
            ));
        }
        Ok(())
    }

    pub async fn open_control_stream(&self) -> Result<ControlStream> {
        let (send, recv) = self.connection.open_bi().await.map_err(connection_error)?;
        Ok(ControlStream::with_features(
            send,
            recv,
            self.features.clone(),
            self.connection
                .max_datagram_size()
                .is_some_and(|size| size >= 536)
                && self.allow_video_datagrams,
        ))
    }

    pub async fn accept_control_stream(&self) -> Result<ControlStream> {
        let (send, recv) = self
            .connection
            .accept_bi()
            .await
            .map_err(connection_error)?;
        Ok(ControlStream::with_features(
            send,
            recv,
            self.features.clone(),
            self.connection
                .max_datagram_size()
                .is_some_and(|size| size >= 536)
                && self.allow_video_datagrams,
        ))
    }
    /// Open a raw bidirectional QUIC stream, returning the unframed send/recv
    /// halves. Used by the viewer to open a TCP tunnel bi-stream.
    pub async fn open_bi_stream(&self) -> Result<(SendStream, RecvStream)> {
        self.connection
            .open_bi()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    /// Accept a raw bidirectional QUIC stream. Used by the host to receive
    /// incoming TCP tunnel bi-streams opened by the viewer.
    pub async fn accept_bi_stream(&self) -> Result<(SendStream, RecvStream)> {
        self.connection
            .accept_bi()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub fn rtt_ms(&self) -> f64 {
        self.connection.rtt().as_secs_f64() * 1000.0
    }

    /// Observe Quinn's terminal connection state without network I/O. A
    /// unreachable peer is terminal only after Quinn's normal idle timeout.
    pub fn is_closed(&self) -> bool {
        self.connection.close_reason().is_some()
    }

    /// Gracefully close the connection with an application error code.
    pub fn close(&self, error_code: u32, reason: &[u8]) {
        self.connection.close(error_code.into(), reason);
    }

    /// Explicitly deny a stale, wrong or revoked pairing without disclosing
    /// which device credential failed. The viewer must ask for approval again.
    pub fn close_authentication_failed(&self) {
        self.close(AUTHENTICATION_CLOSE_CODE, b"pairing required");
    }

    pub fn close_video_required(&self) {
        self.close(VIDEO_REQUIRED_CLOSE_CODE, b"video required");
    }

    /// Keep a client's endpoint running until its close packets have drained.
    /// The caller owns the deadline and must keep the reactor alive as well.
    pub async fn drain_client_endpoint(&self) {
        if let Some(endpoint) = self.client_endpoint.as_ref() {
            endpoint.wait_idle().await;
        }
    }
}

pub enum VideoEvent {
    Packet(VideoPacket),
    Discontinuity,
}

// A connection has one datagram video lifetime. Reopening on the same
// connection would let buffered fragments from the old sequence enter the new
// reader. Failed initialization releases the reservation; successful ownership
// stays consumed until a fresh authenticated connection is created.
struct DatagramOwner {
    features: Arc<SessionFeatures>,
    committed: bool,
}
impl Drop for DatagramOwner {
    fn drop(&mut self) {
        if !self.committed {
            self.features
                .datagram_video_owned
                .store(false, Ordering::Release);
        }
    }
}

enum VideoMedia {
    Reliable {
        send: SendStream,
        recv: RecvStream,
        feedback: crate::video_receipts::Feedback,
    },
    Datagrams {
        delivery: crate::datagram_video::Delivery,
        _owner: DatagramOwner,
    },
}

/// Longest one reliable video packet write may wait on peer flow control.
/// A viewer that stops reading would otherwise park the host's video pump
/// (and with it the session and its viewer slot) for as long as the QUIC
/// connection stays alive. Generous enough for a large keyframe on a slow
/// link; on expiry the video stream is reset and the send fails.
pub const VIDEO_WRITE_TIMEOUT: Duration = Duration::from_secs(10);

pub struct VideoStream {
    media: VideoMedia,
    connection: Connection,
    frame_rate: u32,
    write_timeout: Duration,
    trace_owner: u64,
    diagnostics: Option<Arc<crate::quic_diagnostics::ConnectionProbe>>,
}

impl VideoStream {
    async fn new(
        mut send: SendStream,
        mut recv: RecvStream,
        connection: &QuicConnection,
        sender: bool,
    ) -> Result<Self> {
        let stream_id = u64::from(send.id());
        let media = if connection.features.video_datagrams.load(Ordering::Acquire) {
            if connection
                .features
                .datagram_video_owned
                .swap(true, Ordering::AcqRel)
            {
                return Err(LuminaError::Transport(
                    "video datagrams already have an owner".into(),
                ));
            }
            let mut owner = DatagramOwner {
                features: connection.features.clone(),
                committed: false,
            };
            let delivery = if sender {
                send.write_all(crate::datagram_video::PREFACE)
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
                crate::datagram_video::Delivery::Sender(crate::datagram_video::Sender::new(
                    connection.connection.clone(),
                    recv,
                ))
            } else {
                let mut preface = [0; 4];
                recv.read_exact(&mut preface)
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
                if &preface != crate::datagram_video::PREFACE {
                    return Err(LuminaError::Transport(
                        "invalid datagram video preface".into(),
                    ));
                }
                crate::datagram_video::Delivery::Receiver(crate::datagram_video::Receiver::new(
                    connection.connection.clone(),
                    send,
                ))
            };
            owner.committed = true;
            tracing::info!("native video negotiated bounded FEC datagrams");
            VideoMedia::Datagrams {
                delivery,
                _owner: owner,
            }
        } else {
            VideoMedia::Reliable {
                send,
                recv,
                feedback: if connection.features.video_receipts.load(Ordering::Acquire) {
                    crate::video_receipts::Feedback::Unbound
                } else {
                    crate::video_receipts::Feedback::Disabled
                },
            }
        };
        let trace_owner = lumina_core::stage_trace::owner_id();
        if let Some(probe) = &connection.diagnostics {
            probe.stream(trace_owner, stream_id, sender);
        }
        Ok(Self {
            media,
            connection: connection.connection.clone(),
            frame_rate: 60,
            write_timeout: VIDEO_WRITE_TIMEOUT,
            trace_owner,
            diagnostics: connection.diagnostics.clone(),
        })
    }

    /// Local diagnostic ordinal; never transmitted or used for authorization.
    pub fn trace_owner(&self) -> u64 {
        self.trace_owner
    }

    pub fn take_keyframe_request(&self) -> bool {
        matches!(&self.media, VideoMedia::Datagrams { delivery: crate::datagram_video::Delivery::Sender(sender), .. } if sender.take_recovery_request())
    }

    /// An owned wait lets the host react while capture is static. Reliable
    /// media has no lossy recovery timer and leaves this branch pending.
    pub fn keyframe_recovery_wakeup(
        &self,
    ) -> impl std::future::Future<Output = ()> + Send + 'static {
        let wakeup = match &self.media {
            VideoMedia::Datagrams {
                delivery: crate::datagram_video::Delivery::Sender(sender),
                ..
            } => Some(sender.recovery_wakeup()),
            _ => None,
        };
        async move {
            match wakeup {
                Some(wakeup) => wakeup.await,
                None => std::future::pending().await,
            }
        }
    }

    pub fn retry_keyframe_recovery(&self) {
        if let VideoMedia::Datagrams {
            delivery: crate::datagram_video::Delivery::Sender(sender),
            ..
        } = &self.media
        {
            sender.retry_keyframe_recovery();
        }
    }

    /// Override [`VIDEO_WRITE_TIMEOUT`] for this stream.
    pub fn set_write_timeout(&mut self, timeout: Duration) {
        self.write_timeout = timeout;
    }

    pub fn set_frame_rate(&mut self, fps: u32) {
        self.frame_rate = fps.clamp(1, 240);
        if let Some(probe) = &self.diagnostics {
            probe.set_fps(self.frame_rate);
        }
    }

    /// A requested media pause is not a stalled viewer. Start a fresh liveness
    /// budget on resume while retaining sequence and partial receipt state.
    pub fn pause(&mut self) {
        match &mut self.media {
            VideoMedia::Datagrams {
                delivery: crate::datagram_video::Delivery::Sender(sender),
                ..
            } => sender.pause(),
            VideoMedia::Reliable {
                feedback: crate::video_receipts::Feedback::Sending(window),
                ..
            } => window.pause(),
            _ => {}
        }
    }

    /// Cancellation retains receipt progress. Datagram media only checks
    /// liveness; ordered media bounds its outstanding delivery window.
    pub async fn ready_for_packet(&mut self) -> Result<()> {
        match &mut self.media {
            VideoMedia::Datagrams {
                delivery: crate::datagram_video::Delivery::Sender(sender),
                ..
            } => sender.ready(),
            VideoMedia::Datagrams { .. } => {
                Err(LuminaError::Transport("video stream is a receiver".into()))
            }
            VideoMedia::Reliable { recv, feedback, .. } => {
                if matches!(feedback, crate::video_receipts::Feedback::Disabled) {
                    return Ok(());
                }
                let allowance =
                    crate::video_receipts::allowance(self.connection.rtt(), self.frame_rate);
                let span = Span::start(Stage::CreditWait, self.trace_owner, 0);
                let window = feedback.sender()?;
                let span = span.detail(window.trace_counters(allowance));
                let counters = window.trace_counters(allowance);
                if counters[0].saturating_sub(counters[1]) >= allowance {
                    if let Some(probe) = &self.diagnostics {
                        probe.snapshot(&self.connection);
                    }
                }
                let result = window
                    .ready(recv, allowance, self.trace_owner, self.diagnostics.as_ref())
                    .await;
                if span.exceeds(Duration::from_millis(40)) {
                    trace_connection_snapshot(&self.connection, self.trace_owner);
                }
                span.finish(
                    if result.is_ok() {
                        Outcome::Success
                    } else {
                        Outcome::Error
                    },
                    window.trace_counters(allowance),
                );
                if result.is_err() {
                    self.fail_feedback();
                }
                result
            }
        }
    }

    fn fail_feedback(&mut self) {
        if let VideoMedia::Reliable {
            send,
            recv,
            feedback,
        } = &mut self.media
        {
            *feedback = crate::video_receipts::Feedback::Failed;
            let _ = send.reset(1u32.into());
            let _ = recv.stop(1u32.into());
        }
    }

    /// False means a datagram frame expired; recover before sending dependent frames.
    pub async fn send_packet(&mut self, packet: &VideoPacket) -> Result<bool> {
        self.ready_for_packet().await?;
        match &mut self.media {
            VideoMedia::Datagrams {
                delivery: crate::datagram_video::Delivery::Sender(sender),
                ..
            } => sender.send(packet).await,
            VideoMedia::Datagrams { .. } => {
                Err(LuminaError::Transport("video stream is a receiver".into()))
            }
            VideoMedia::Reliable { send, feedback, .. } => {
                let span = Span::start(Stage::VideoWrite, self.trace_owner, packet.timestamp_us);
                let result =
                    match time::timeout(self.write_timeout, send.write_all(&packet.encode())).await
                    {
                        Ok(result) => result.map_err(|error| error.to_string()),
                        Err(_) => {
                            // A partially written packet cannot be resumed: reset
                            // the stream so the viewer observes a terminal error
                            // instead of a truncated record.
                            let _ = send.reset(1u32.into());
                            Err(format!(
                                "video write stalled for over {:?}: the viewer stopped reading",
                                self.write_timeout
                            ))
                        }
                    };
                if span.exceeds(Duration::from_millis(40)) {
                    trace_connection_snapshot(&self.connection, self.trace_owner);
                }
                span.finish(
                    if result.is_ok() {
                        Outcome::Success
                    } else {
                        Outcome::Error
                    },
                    [
                        packet.payload.len() as u64,
                        u64::from(packet.keyframe),
                        0,
                        0,
                    ],
                );
                result.map_err(LuminaError::Transport)?;
                if !matches!(feedback, crate::video_receipts::Feedback::Disabled) {
                    feedback.sender()?.sent()?;
                }
                Ok(true)
            }
        }
    }

    /// Consumers that do not expose a decoder queue still recover at a
    /// keyframe internally. FFI pumps use recv_event to invalidate queued work.
    pub async fn recv_packet(&mut self) -> Result<VideoPacket> {
        loop {
            if let VideoEvent::Packet(packet) = self.recv_event().await? {
                return Ok(packet);
            }
        }
    }

    pub async fn recv_event(&mut self) -> Result<VideoEvent> {
        let (send, recv, feedback) = match &mut self.media {
            VideoMedia::Datagrams {
                delivery: crate::datagram_video::Delivery::Receiver(receiver),
                ..
            } => return receiver.receive().await,
            VideoMedia::Datagrams { .. } => {
                return Err(LuminaError::Transport("video stream is a sender".into()));
            }
            VideoMedia::Reliable {
                send,
                recv,
                feedback,
            } => (send, recv, feedback),
        };
        if !matches!(feedback, crate::video_receipts::Feedback::Disabled) {
            feedback.receiver()?;
        }
        let header_span = Span::start(Stage::VideoHeaderRead, self.trace_owner, 0);
        let mut header = [0u8; 25];
        let result = recv.read_exact(&mut header).await;
        header_span
            .source_pts(if result.is_ok() {
                u64::from_le_bytes(header[5..13].try_into().unwrap())
            } else {
                0
            })
            .finish(
                if result.is_ok() {
                    Outcome::Success
                } else {
                    Outcome::Error
                },
                [
                    if result.is_ok() {
                        u64::from_le_bytes(header[5..13].try_into().unwrap())
                    } else {
                        0
                    },
                    25,
                    0,
                    0,
                ],
            );
        result.map_err(|error| LuminaError::Transport(error.to_string()))?;
        let payload_len = u32::from_le_bytes(header[21..25].try_into().unwrap()) as usize;
        if payload_len > lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES {
            return Err(LuminaError::Transport(format!(
                "video payload exceeds {} byte limit",
                lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES
            )));
        }
        let mut frame = Vec::with_capacity(25 + payload_len);
        frame.extend_from_slice(&header);
        frame.resize(25 + payload_len, 0);
        let body_span = Span::start(
            Stage::VideoBodyRead,
            self.trace_owner,
            u64::from_le_bytes(header[5..13].try_into().unwrap()),
        );
        let result = recv.read_exact(&mut frame[25..]).await;
        body_span.finish(
            if result.is_ok() {
                Outcome::Success
            } else {
                Outcome::Error
            },
            [
                u64::from_le_bytes(header[5..13].try_into().unwrap()),
                payload_len as u64,
                0,
                0,
            ],
        );
        result.map_err(|error| LuminaError::Transport(error.to_string()))?;
        let packet = VideoPacket::decode(&frame)?;
        if !matches!(feedback, crate::video_receipts::Feedback::Disabled) {
            let sequence = feedback.receiver()?;
            *sequence = sequence
                .checked_add(1)
                .ok_or_else(|| LuminaError::Transport("video receipt sequence exhausted".into()))?;
            if self.diagnostics.is_some() && crate::quic_diagnostics::enabled() {
                let offset = sequence.saturating_sub(1).saturating_mul(12);
                Span::start(Stage::ReceiptRange, self.trace_owner, packet.timestamp_us).finish(
                    Outcome::Success,
                    [
                        *sequence,
                        u64::from(send.id()),
                        offset,
                        offset.saturating_add(12),
                    ],
                );
            }
            let receipt_span =
                Span::start(Stage::ReceiptWrite, self.trace_owner, packet.timestamp_us);
            let result = send
                .write_all(&crate::video_receipts::record(*sequence))
                .await;
            receipt_span.finish(
                if result.is_ok() {
                    Outcome::Success
                } else {
                    Outcome::Error
                },
                [*sequence, 12, 0, 0],
            );
            if let Err(error) = result {
                self.fail_feedback();
                return Err(LuminaError::Transport(error.to_string()));
            }
        }
        Ok(VideoEvent::Packet(packet))
    }
}

fn trace_connection_snapshot(connection: &Connection, owner: u64) {
    let stats = connection.stats();
    Span::start(Stage::ConnectionStats, owner, 0).finish(
        Outcome::Success,
        [
            stats.path.rtt.as_micros() as u64,
            stats.path.cwnd,
            stats.path.lost_packets,
            stats.path.congestion_events,
        ],
    );
    Span::start(Stage::FlowCredit, owner, 0).finish(
        Outcome::Success,
        [
            stats.frame_tx.data_blocked,
            stats.frame_tx.stream_data_blocked,
            stats.frame_rx.data_blocked,
            stats.frame_rx.stream_data_blocked,
        ],
    );
}

/// A bidirectional control channel.
///
/// Starts in **plaintext** mode (used for the handshake). After the
/// authenticated ECDHE handshake both endpoints call [`enable_crypto`] with
/// per-direction keys; from then on every record is AEAD-sealed
/// (`u32 len || nonce || ciphertext+tag`). Plaintext mode also enforces a
/// payload cap ([`MAX_CONTROL_PAYLOAD_BYTES`]) to prevent OOM via hostile
pub struct ControlStream {
    send: Option<SendStream>,
    /// Shared outbound writer when this stream's send half is co-owned with
    /// spawned tasks (see [`ControlStream::split_sender`]).
    outbound: Option<std::sync::Arc<ControlOutbound>>,
    writer_owner: Option<ControlWriterOwner>,
    recv: RecvStream,
    seal: Option<Mutex<Encryptor>>,
    open: Option<Mutex<Decryptor>>,
    recv_buf: Vec<u8>,
    companion_deflate: bool,
    features: Option<Arc<SessionFeatures>>,
    datagram_support: bool,
}
/// Independently owned outbound half of an authenticated control stream.
/// Keeping it separate from [`ControlRecvHalf`] prevents an idle network read
/// from holding the sender lock and blocking input or file-transfer messages.
pub struct ControlSendHalf {
    send: SendStream,
    seal: Option<Mutex<Encryptor>>,
    companion_deflate: bool,
}

/// Independently owned inbound half of an authenticated control stream.
pub struct ControlRecvHalf {
    recv: RecvStream,
    open: Option<Mutex<Decryptor>>,
    recv_buf: Vec<u8>,
    companion_deflate: bool,
}

impl ControlStream {
    fn with_features(
        send: SendStream,
        recv: RecvStream,
        features: Arc<SessionFeatures>,
        datagram_support: bool,
    ) -> Self {
        let mut stream = Self::new(send, recv);
        stream.features = Some(features);
        stream.datagram_support = datagram_support;
        stream
    }
    pub fn new(send: SendStream, recv: RecvStream) -> Self {
        Self {
            send: Some(send),
            outbound: None,
            writer_owner: None,
            recv,
            seal: None,
            open: None,
            recv_buf: Vec::new(),
            companion_deflate: false,
            features: None,
            datagram_support: false,
        }
    }

    /// Switch the stream to AEAD-protected records using per-direction keys.
    /// `send_key` encrypts outbound records; `recv_key` decrypts inbound.
    pub fn enable_crypto(&mut self, send_key: &[u8; 32], recv_key: &[u8; 32]) {
        self.seal = Some(Mutex::new(Encryptor::new(send_key)));
        self.open = Some(Mutex::new(Decryptor::new(recv_key)));
    }

    pub fn crypto_enabled(&self) -> bool {
        self.seal.is_some()
    }

    /// Negotiation must finish before the stream's send ownership is split.
    pub(crate) fn enable_companion_deflate(&mut self) -> Result<()> {
        if !self.crypto_enabled() || self.outbound.is_some() {
            return Err(LuminaError::Auth(
                "compressed replies require an authenticated unsplit stream".into(),
            ));
        }
        self.companion_deflate = true;
        Ok(())
    }

    pub(crate) fn supports_video_datagrams(&self) -> bool {
        self.datagram_support && self.features.is_some()
    }

    pub(crate) fn enable_video_datagrams(&mut self) -> Result<()> {
        if !self.crypto_enabled() || self.outbound.is_some() || !self.supports_video_datagrams() {
            return Err(LuminaError::Auth(
                "video datagrams require an authenticated unsplit QUIC stream".into(),
            ));
        }
        self.features
            .as_ref()
            .unwrap()
            .video_datagrams
            .store(true, Ordering::Release);
        Ok(())
    }

    pub fn file_transfer_status_enabled(&self) -> bool {
        self.features
            .as_ref()
            .is_some_and(|features| features.file_transfer_status.load(Ordering::Acquire))
    }
    pub(crate) fn supports_file_transfer_status(&self) -> bool {
        self.features.is_some()
    }
    pub(crate) fn enable_file_transfer_status(&mut self) -> Result<()> {
        if !self.crypto_enabled() || self.outbound.is_some() {
            return Err(LuminaError::Auth(
                "file status requires an authenticated unsplit stream".into(),
            ));
        }
        self.features
            .as_ref()
            .ok_or_else(|| LuminaError::Transport("file status requires owned connection".into()))?
            .file_transfer_status
            .store(true, Ordering::Release);
        Ok(())
    }

    pub(crate) fn supports_video_receipts(&self) -> bool {
        self.features.is_some()
    }

    pub(crate) fn enable_video_receipts(&mut self) -> Result<()> {
        if !self.crypto_enabled() || self.outbound.is_some() {
            return Err(LuminaError::Auth(
                "video receipts require an authenticated unsplit stream".into(),
            ));
        }
        let features = self.features.as_ref().ok_or_else(|| {
            LuminaError::Transport("video receipts require a connection-owned stream".into())
        })?;
        features.video_receipts.store(true, Ordering::Release);
        Ok(())
    }

    /// Split off a priority send handle backed by a single writer task that
    /// owns the outbound half. `self` keeps receiving and can keep sending
    /// through the same writer, so every message — from the control loop or
    /// any spawned task — is written by ONE task in queue order. That keeps
    /// AEAD nonce counters strictly increasing on the wire (the peer's
    /// decryptor enforces it) while removing the old cross-task async mutex:
    /// senders enqueue and await a reply instead of holding a lock across
    /// socket writes, so a stalled bulk write can never lock out
    /// latency-sensitive control traffic.
    pub fn split_sender(&mut self) -> SharedControlSender {
        if let Some(outbound) = &self.outbound {
            // Already split: share the existing writer.
            return SharedControlSender(std::sync::Arc::clone(outbound));
        }
        let send_half = ControlSendHalf {
            send: self
                .send
                .take()
                .expect("split_sender on a stream with no owned sender"),
            seal: self.seal.take(),
            companion_deflate: self.companion_deflate,
        };
        let (request_tx, request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
        let demoted = DemotedSendQueue {
            inner: std::sync::Arc::new(DemotedQueueInner {
                queue: Mutex::new(VecDeque::new()),
                capacity: DEMOTED_QUEUE_CAPACITY,
                notified: Notify::new(),
            }),
        };
        let active = Arc::new(AtomicBool::new(true));
        let worker = tokio::spawn(run_outbound_writer(
            send_half,
            request_rx,
            demoted.clone(),
            active.clone(),
        ));
        self.writer_owner = Some(ControlWriterOwner {
            active: active.clone(),
            worker: worker.abort_handle(),
        });
        let outbound = std::sync::Arc::new(ControlOutbound {
            requests: request_tx,
            demoted,
            active,
        });
        self.outbound = Some(std::sync::Arc::clone(&outbound));
        SharedControlSender(outbound)
    }

    /// Handle to the demoted, bounded, drop-oldest outbound lane for
    /// latency-tolerant bulk records (host audio). Splits the sender first
    /// if no writer exists yet. Enqueueing never blocks and never awaits:
    /// a slow consumer can only make frames drop, never delay a control
    /// response or a lease ack.
    pub fn split_audio_sender(&mut self) -> DemotedSendQueue {
        self.split_sender().demoted()
    }

    pub fn into_split(mut self) -> (ControlSendHalf, ControlRecvHalf) {
        (
            ControlSendHalf {
                send: self
                    .send
                    .unwrap_or_else(|| panic!("into_split on a stream with no owned sender")),
                seal: self.seal.take(),
                companion_deflate: self.companion_deflate,
            },
            ControlRecvHalf {
                recv: self.recv,
                open: self.open,
                recv_buf: self.recv_buf,
                companion_deflate: self.companion_deflate,
            },
        )
    }
}

/// Bounded capacity of the demoted (audio) outbound queue: at a typical
/// 20 ms frame cadence this is ~0.6 s of audio before the oldest frames
/// start dropping.
pub const DEMOTED_QUEUE_CAPACITY: usize = 32;

/// How long the outbound writer may spend inside ONE demoted (audio)
/// record's write. Audio shares the control stream's record sequence with
/// priority control traffic, so while an audio write is parked on flow
/// control nothing else — input acks, lease acks, companion responses —
/// can leave the host. The bound converts "audio can freeze control
/// forever" into "audio stalls at most this long, then the writer fails
/// and the session unwinds honestly" (see [`run_outbound_writer`]).
pub const AUDIO_WRITE_TIMEOUT: Duration = Duration::from_secs(3);
/// A lost reader must not leave input, lease replies or file sends parked
/// forever. After a partial record times out, its stream cannot be reused.
pub const CONTROL_WRITE_TIMEOUT: Duration = Duration::from_secs(3);

/// Bounded capacity of the priority control-request queue. Fill-up only
/// back-pressures control senders (the loop stops until the writer drains),
/// it never drops.
const CONTROL_REQUEST_CAPACITY: usize = 64;

/// One prioritized outbound request: the message plus the reply channel the
/// caller awaits.
#[derive(Debug)]
struct OutboundRequest {
    message: ControlMessage,
    reply: oneshot::Sender<Result<()>>,
}

/// Bounded, drop-oldest queue for latency-tolerant bulk records (host audio)
/// sharing the control stream with latency-sensitive messages.
///
/// Audio keeps arriving as `MSG_AUDIO_FRAME` records on the control stream:
/// every consumer (browser viewer via the web gateway, Android FFI pumps,
/// the WebRTC path) parses it that way and drains only the control stream,
/// so a dedicated audio stream would be a coordinated wire-protocol bump on
/// both sides. This queue is the isolation that fits inside the existing
/// wire.
#[derive(Clone)]
pub struct DemotedSendQueue {
    inner: std::sync::Arc<DemotedQueueInner>,
}

struct DemotedQueueInner {
    queue: Mutex<VecDeque<ControlMessage>>,
    capacity: usize,
    notified: Notify,
}

impl DemotedSendQueue {
    /// Enqueue one message, dropping the oldest when full. Never blocks,
    /// never fails: bounded memory is the guarantee, frame loss is the
    /// backpressure.
    pub fn try_send(&self, message: ControlMessage) {
        let mut queue = self.inner.queue.lock();
        if queue.len() >= self.inner.capacity {
            queue.pop_front();
        }
        queue.push_back(message);
        drop(queue);
        // Single consumer (the outbound writer): one wakeup suffices.
        self.inner.notified.notify_one();
    }

    fn pop(&self) -> Option<ControlMessage> {
        self.inner.queue.lock().pop_front()
    }

    /// Wait for the next message. The wakeup is registered BEFORE re-checking
    /// the queue so a push between the pop attempt and the await can never
    /// be missed.
    async fn pop_async(&self) -> ControlMessage {
        loop {
            let notified = self.inner.notified.notified();
            if let Some(message) = self.pop() {
                return message;
            }
            notified.await;
        }
    }
}

/// Front-end of the single outbound writer task that owns a split control
/// stream's send half. Two lanes: priority requests (every control message)
/// and the demoted audio queue. The writer always drains priority first —
/// see [`pick_outbound`].
#[derive(Clone)]
pub struct ControlOutbound {
    requests: mpsc::Sender<OutboundRequest>,
    demoted: DemotedSendQueue,
    active: Arc<AtomicBool>,
}

/// Shared senders belong to the control receiver that created their writer.
/// Other connection legs must not keep its pending records alive after retire.
struct ControlWriterOwner {
    active: Arc<AtomicBool>,
    worker: tokio::task::AbortHandle,
}

impl Drop for ControlWriterOwner {
    fn drop(&mut self) {
        self.active.store(false, Ordering::Release);
        self.worker.abort();
    }
}

impl ControlOutbound {
    /// Queue `message` on the priority lane and await the writer's result.
    /// Fails when the writer task is gone (stream dead or session ending).
    pub async fn send_message(&self, message: &ControlMessage) -> Result<()> {
        if !self.active.load(Ordering::Acquire) {
            return Err(LuminaError::Transport("control owner ended".into()));
        }
        let (reply_tx, reply_rx) = oneshot::channel();
        self.requests
            .send(OutboundRequest {
                message: message.clone(),
                reply: reply_tx,
            })
            .await
            .map_err(|_| LuminaError::Transport("control writer stopped".into()))?;
        match reply_rx.await {
            Ok(result) => result,
            Err(_) => Err(LuminaError::Transport(
                "control writer dropped a pending send".into(),
            )),
        }
    }

    /// The demoted, bounded, drop-oldest lane for latency-tolerant bulk
    /// records (audio).
    pub fn demoted(&self) -> DemotedSendQueue {
        self.demoted.clone()
    }
}

/// Send-only handle to a control stream's outbound writer. Long-running
/// outbound flows (e.g. remote file downloads) hold one so they do not
/// stall other sends.
#[derive(Clone)]
pub struct SharedControlSender(std::sync::Arc<ControlOutbound>);

impl SharedControlSender {
    pub async fn send_message(&self, message: &ControlMessage) -> Result<()> {
        self.0.send_message(message).await
    }

    /// The demoted, bounded, drop-oldest lane (audio).
    pub fn demoted(&self) -> DemotedSendQueue {
        self.0.demoted()
    }
}

/// What the outbound writer should send next.
#[cfg_attr(test, derive(Debug))]
enum OutboundPick {
    Control(OutboundRequest),
    Demoted(ControlMessage),
    Closed,
}

/// Decision core of the outbound writer: a queued control message strictly
/// precedes any demoted frame, even one enqueued earlier. Kept as a pure
/// choice over the two queues so the priority rule is unit-testable without
/// a QUIC stream.
async fn pick_outbound(
    requests: &mut mpsc::Receiver<OutboundRequest>,
    demoted: &DemotedSendQueue,
) -> OutboundPick {
    match requests.try_recv() {
        Ok(request) => return OutboundPick::Control(request),
        Err(mpsc::error::TryRecvError::Disconnected) => return OutboundPick::Closed,
        Err(mpsc::error::TryRecvError::Empty) => {}
    }
    if let Some(message) = demoted.pop() {
        return OutboundPick::Demoted(message);
    }
    tokio::select! {
        biased;
        request = requests.recv() => match request {
            Some(request) => OutboundPick::Control(request),
            None => OutboundPick::Closed,
        },
        message = demoted.pop_async() => OutboundPick::Demoted(message),
    }
}

/// Injectable record sink for [`outbound_writer_loop`]: writes one whole
/// control record. Implemented by the production send half and by test
/// sinks (hanging, healthy, dead) so the lane guarantees are unit-testable
/// without a QUIC stream.
trait OutboundRecordSink: Send {
    fn write_record(&mut self, message: ControlMessage) -> impl Future<Output = Result<()>> + Send;
}

impl OutboundRecordSink for ControlSendHalf {
    async fn write_record(&mut self, message: ControlMessage) -> Result<()> {
        self.send_message(&message).await
    }
}

/// Single writer for a split control stream. Writes records in pick order,
/// which keeps the AEAD nonce sequence strictly increasing (required by the
/// peer's anti-replay decryptor). Exits on the first write error — the
/// stream is dead and every queued sender observes it via the reply or the
/// closed request channel — or when its control receiver is retired.
async fn run_outbound_writer(
    send: ControlSendHalf,
    requests: mpsc::Receiver<OutboundRequest>,
    demoted: DemotedSendQueue,
    active: Arc<AtomicBool>,
) {
    // A cancelled partial record must be reset, not gracefully finished by
    // SendStream::drop. The receiver can then reject it without accepting
    // leftover catalog/ack records from its retired session.
    struct OwnedSink {
        send: ControlSendHalf,
        active: Arc<AtomicBool>,
    }
    impl Drop for OwnedSink {
        fn drop(&mut self) {
            if !self.active.load(Ordering::Acquire) {
                let _ = self.send.send.reset(1u32.into());
            }
        }
    }
    impl OutboundRecordSink for OwnedSink {
        async fn write_record(&mut self, message: ControlMessage) -> Result<()> {
            self.send.write_record(message).await
        }
    }
    outbound_writer_loop(
        OwnedSink {
            send,
            active: active.clone(),
        },
        requests,
        demoted,
        Some(active),
    )
    .await
}

/// The outbound writer's lane loop, over an injectable record sink:
///
/// - **Queued priority**: a queued control record strictly precedes any
///   demoted frame, even one enqueued earlier (see [`pick_outbound`]).
/// - **Bounded stall → explicit failure**: one demoted record's write is
///   capped at [`AUDIO_WRITE_TIMEOUT`]. On timeout the record may already
///   be partially written, so the shared stream is NOT resumed and no
///   further record goes out through this writer: it fails itself and
///   exits, every queued priority sender observes "control writer
///   stopped", and the session unwinds through its control loop (input
///   released) instead of freezing indefinitely behind audio.
async fn outbound_writer_loop<S>(
    mut sink: S,
    mut requests: mpsc::Receiver<OutboundRequest>,
    demoted: DemotedSendQueue,
    active: Option<Arc<AtomicBool>>,
) where
    S: OutboundRecordSink,
{
    loop {
        if active
            .as_ref()
            .is_some_and(|active| !active.load(Ordering::Acquire))
        {
            break;
        }
        let next = pick_outbound(&mut requests, &demoted).await;
        if active
            .as_ref()
            .is_some_and(|active| !active.load(Ordering::Acquire))
        {
            break;
        }
        match next {
            OutboundPick::Control(request) => {
                let result =
                    time::timeout(CONTROL_WRITE_TIMEOUT, sink.write_record(request.message))
                        .await
                        .unwrap_or_else(|_| {
                            Err(LuminaError::Transport(
                                "control stream write stalled".into(),
                            ))
                        });
                // A dropped reply means the caller went away; the write has
                // still happened.
                let failed = result.is_err();
                let _ = request.reply.send(result);
                if failed {
                    break;
                }
            }
            OutboundPick::Demoted(message) => {
                match time::timeout(AUDIO_WRITE_TIMEOUT, sink.write_record(message)).await {
                    Ok(Ok(())) => {}
                    Ok(Err(_error)) => {
                        // Audio is lossy-tolerant: a failed demoted write
                        // ends the audio flow gracefully (the queue simply
                        // stops draining) without killing the session,
                        // whose control loop observes the same dead stream
                        // on its own next send.
                        break;
                    }
                    Err(_stalled) => {
                        tracing::warn!(
                            "audio record write stalled for over {AUDIO_WRITE_TIMEOUT:?}; \
                             failing the control writer so the session unwinds honestly"
                        );
                        break;
                    }
                }
            }
            OutboundPick::Closed => break,
        }
    }
}

impl ControlStream {
    pub async fn send_message(&mut self, message: &ControlMessage) -> Result<()> {
        if let Some(outbound) = &self.outbound {
            return outbound.send_message(message).await;
        }
        let send = self
            .send
            .as_mut()
            .ok_or_else(|| LuminaError::Transport("control stream has no sender".into()))?;
        write_control_record(send, self.seal.as_ref(), self.companion_deflate, message).await
    }

    pub async fn recv_message(&mut self) -> Result<ControlMessage> {
        recv_control_message(
            &mut self.recv,
            &mut self.recv_buf,
            self.open.as_ref(),
            self.companion_deflate,
        )
        .await
    }
}

/// Shared receive path for [`ControlStream`] (plaintext mode) — mirrors the
/// authenticated branch in [`ControlRecvHalf::recv_message`].
async fn recv_control_message(
    recv: &mut RecvStream,
    recv_buf: &mut Vec<u8>,
    open: Option<&Mutex<Decryptor>>,
    companion_deflate: bool,
) -> Result<ControlMessage> {
    loop {
        let (header_len, record_len) = if open.is_some() {
            if recv_buf.len() < 4 {
                (4, None)
            } else {
                let len = usize::try_from(u32::from_le_bytes(recv_buf[..4].try_into().unwrap()))
                    .map_err(|_| LuminaError::Transport("control record length overflow".into()))?;
                let max = lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES + MIN_RECORD_LEN;
                if len > max {
                    return Err(LuminaError::Transport(format!(
                        "control record exceeds {max} byte limit"
                    )));
                }
                (4, Some(len))
            }
        } else if recv_buf.len() < 9 {
            (9, None)
        } else {
            let len = usize::try_from(u32::from_le_bytes(recv_buf[5..9].try_into().unwrap()))
                .map_err(|_| LuminaError::Transport("control payload overflow".into()))?;
            if len > lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES {
                return Err(LuminaError::Transport(format!(
                    "control payload exceeds {} byte limit",
                    lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES
                )));
            }
            (9, Some(len))
        };
        if let Some(record_len) = record_len {
            if recv_buf.len() >= header_len + record_len {
                let record: Vec<u8> = recv_buf.drain(..header_len + record_len).collect();
                if let Some(open) = open {
                    let plaintext = open.lock().decrypt_packet(&record[header_len..])?;
                    return crate::control_compression::decode(&plaintext, companion_deflate);
                }
                return crate::control_compression::decode(&record, false);
            }
        }
        let max_buffer = if open.is_some() {
            4 + lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES + MIN_RECORD_LEN
        } else {
            9 + lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES
        };
        if recv_buf.len() >= max_buffer {
            return Err(LuminaError::Transport(
                "control record is incomplete or too large".into(),
            ));
        }
        let read = recv.read_buf(recv_buf).await.map_err(control_read_error)?;
        if read == 0 {
            return Err(LuminaError::Transport("control stream closed".into()));
        }
    }
}

impl ControlSendHalf {
    /// Cancel a writer whose record future was interrupted. The stream cannot
    /// safely accept another envelope after a partially written record.
    pub fn abort_pending_record(&mut self) {
        let _ = self.send.reset(quinn::VarInt::from_u32(0));
    }

    pub async fn send_message(&mut self, message: &ControlMessage) -> Result<()> {
        write_control_record(
            &mut self.send,
            self.seal.as_ref(),
            self.companion_deflate,
            message,
        )
        .await
    }
}

/// One record writer for shared and directly owned send halves. Reset on a
/// deadline instead of appending another record to a partially written envelope.
async fn write_control_record(
    send: &mut SendStream,
    seal: Option<&Mutex<Encryptor>>,
    companion_deflate: bool,
    message: &ControlMessage,
) -> Result<()> {
    let deadline = time::Instant::now() + CONTROL_WRITE_TIMEOUT;
    let encoded = crate::control_compression::encode(message, companion_deflate)?;
    if encoded.len() > lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES {
        return Err(LuminaError::Transport(
            "control record exceeds its byte limit".into(),
        ));
    }
    let ciphertext = seal.map(|seal| seal.lock().encrypt(&encoded)).transpose()?;
    let write = async {
        if let Some(ciphertext) = ciphertext.as_ref() {
            let length = u32::try_from(ciphertext.len())
                .map_err(|_| LuminaError::Transport("control record too large".into()))?;
            send.write_all(&length.to_le_bytes())
                .await
                .map_err(control_write_error)?;
            send.write_all(ciphertext)
                .await
                .map_err(control_write_error)
        } else {
            send.write_all(&encoded).await.map_err(control_write_error)
        }
    };
    match time::timeout_at(deadline, write).await {
        Ok(result) => result,
        Err(_) => {
            let _ = send.reset(quinn::VarInt::from_u32(0));
            Err(LuminaError::Transport(
                "control stream write stalled".into(),
            ))
        }
    }
}

impl ControlRecvHalf {
    pub async fn recv_message(&mut self) -> Result<ControlMessage> {
        match &self.open {
            Some(open) => {
                recv_control_message(
                    &mut self.recv,
                    &mut self.recv_buf,
                    Some(open),
                    self.companion_deflate,
                )
                .await
            }
            None => recv_control_message(&mut self.recv, &mut self.recv_buf, None, false).await,
        }
    }
}

/// Host-side TCP tunnel acceptor. Repeatedly accepts QUIC bi-streams, reads a
/// tunnel header, dials the requested target over TCP, and bridges both
/// directions. Returns when the QUIC connection stops accepting streams.
///
/// Each dialed target is bridged in its own task so one slow or stalled target
/// cannot block tunneling for the rest of the session.
///
/// `authorize` is consulted for every stream before its header is read or a
/// socket is dialed: a session whose tunnel grant is revoked mid-session can
/// no longer open new tunnels. Refused streams are stopped/reset.
pub async fn run_tunnel_acceptor<F>(connection: QuicConnection, authorize: F)
where
    F: Fn() -> bool + Send + 'static,
{
    /// Application error code for a refused tunnel stream.
    const TUNNEL_REFUSED: u32 = 0x4c55_5401;
    loop {
        let (mut send, mut recv) = match connection.accept_bi_stream().await {
            Ok(pair) => pair,
            Err(error) => {
                tracing::debug!("tunnel accept_bi ended: {error}");
                break;
            }
        };
        if !authorize() {
            tracing::warn!("tunnel stream refused: this device has no tunnel grant");
            let _ = recv.stop(TUNNEL_REFUSED.into());
            let _ = send.reset(TUNNEL_REFUSED.into());
            continue;
        }
        let target = match lumina_core::tunnel::read_tunnel_header(&mut recv).await {
            Ok(target) => target,
            Err(error) => {
                tracing::warn!("tunnel header invalid, dropping stream: {error}");
                continue;
            }
        };
        tracing::debug!("tunnel opened to {}:{}", target.0, target.1);
        tokio::spawn(bridge_tunnel(target, send, recv));
    }
}

/// Dial the tunnel target and bridge it to the QUIC stream until either side
/// closes or errors. On dial failure the stream is simply dropped, which the
/// viewer observes as a closed connection.
async fn bridge_tunnel((host, port): (String, u16), mut send: SendStream, mut recv: RecvStream) {
    let mut target = match tokio::net::TcpStream::connect((host.as_str(), port)).await {
        Ok(stream) => stream,
        Err(error) => {
            tracing::warn!("tunnel dial {host}:{port} failed: {error}");
            return;
        }
    };
    let (mut rd, mut wr) = target.split();
    let upstream = tokio::io::copy(&mut rd, &mut send);
    let downstream = tokio::io::copy(&mut recv, &mut wr);
    tokio::pin!(upstream, downstream);
    tokio::select! {
        _ = &mut upstream => {}
        _ = &mut downstream => {}
    }
}

#[cfg(test)]
mod tunnel_authorization_tests {
    use super::*;
    use std::sync::atomic::AtomicBool;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    async fn pair() -> (QuicServer, QuicConnection, QuicConnection) {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let config = QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..QuicConfig::default()
        };
        let server = QuicServer::new(config.clone()).unwrap();
        let client = QuicClient::with_trusted_cert(config, &server.identity().cert()).unwrap();
        let (host, viewer) = tokio::join!(
            server.accept(),
            client.connect(server.local_addr().unwrap())
        );
        (server, host.unwrap(), viewer.unwrap())
    }

    /// Open a tunnel stream to `target` and report whether bytes round-trip.
    async fn tunnel_echoes(viewer: &QuicConnection, target: SocketAddr) -> bool {
        let Ok((mut send, mut recv)) = viewer.open_bi_stream().await else {
            return false;
        };
        let header = lumina_core::tunnel::encode_tunnel_header("127.0.0.1", target.port());
        if send.write_all(&header).await.is_err() || send.write_all(b"ping").await.is_err() {
            return false;
        }
        let mut reply = [0u8; 4];
        matches!(
            time::timeout(Duration::from_secs(2), recv.read_exact(&mut reply)).await,
            Ok(Ok(_))
        ) && &reply == b"ping"
    }

    #[tokio::test]
    async fn every_tunnel_open_is_checked_against_the_live_grant() {
        let echo = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let target = echo.local_addr().unwrap();
        tokio::spawn(async move {
            while let Ok((mut socket, _)) = echo.accept().await {
                tokio::spawn(async move {
                    let mut buffer = [0u8; 4];
                    if socket.read_exact(&mut buffer).await.is_ok() {
                        let _ = socket.write_all(&buffer).await;
                    }
                });
            }
        });
        let (_server, host, viewer) = pair().await;
        let granted = Arc::new(AtomicBool::new(true));
        let grant = granted.clone();
        tokio::spawn(run_tunnel_acceptor(host, move || {
            grant.load(Ordering::SeqCst)
        }));

        assert!(tunnel_echoes(&viewer, target).await, "granted tunnel works");
        // Revoking the grant refuses the very next open on the same session.
        granted.store(false, Ordering::SeqCst);
        assert!(
            !tunnel_echoes(&viewer, target).await,
            "revoked grant must refuse"
        );
        granted.store(true, Ordering::SeqCst);
        assert!(
            tunnel_echoes(&viewer, target).await,
            "acceptor keeps serving"
        );
    }
}

#[cfg(test)]
mod outbound_tests {
    use super::*;

    #[tokio::test]
    async fn interrupted_control_record_reset_prevents_envelope_reuse() {
        let server = QuicServer::new(QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..QuicConfig::default()
        })
        .unwrap();
        // Constrain real peer credit so cancellation interrupts this record,
        // rather than merely timing an entirely buffered write.
        let mut transport = quinn::TransportConfig::default();
        transport.stream_receive_window(32u32.into());
        transport.receive_window(64u32.into());
        server.endpoint.set_server_config(Some(
            tls::server_config_with_transport(server.identity(), Arc::new(transport)).unwrap(),
        ));
        let address = server.local_addr().unwrap();
        let client = QuicClient::new(QuicConfig::client_for(address), server.identity()).unwrap();
        let (host, viewer) = tokio::join!(server.accept(), client.connect(address));
        let host = host.unwrap();
        let viewer = viewer.unwrap();
        viewer.set_send_buffer_limit(16);
        let control = viewer.open_control_stream().await.unwrap();
        let (mut writer, _) = control.into_split();
        let mut peer = host.accept_control_stream().await.unwrap();
        let record = ControlMessage {
            kind: lumina_core::control::MSG_CHAT,
            payload: vec![0x5a; 128],
        };
        assert!(
            time::timeout(Duration::from_millis(50), writer.send_message(&record))
                .await
                .is_err()
        );
        assert!(
            time::timeout(Duration::from_millis(10), peer.recv_message())
                .await
                .is_err()
        );
        assert!(
            !peer.recv_buf.is_empty(),
            "real interrupted record must have a received prefix"
        );
        assert!(
            peer.recv_buf.len() < record.encode().len(),
            "record must remain incomplete before reset"
        );
        writer.abort_pending_record();
        let recovery = ControlMessage {
            kind: lumina_core::control::MSG_REQUEST_KEYFRAME,
            payload: Vec::new(),
        };
        assert!(
            time::timeout(Duration::from_secs(1), writer.send_message(&recovery))
                .await
                .unwrap()
                .is_err(),
            "an interrupted envelope must never accept another control record"
        );
        assert!(
            time::timeout(Duration::from_secs(1), peer.recv_message())
                .await
                .unwrap()
                .is_err(),
            "peer must observe terminal reset rather than malformed record reuse"
        );
    }

    #[tokio::test]
    async fn reliable_video_write_to_a_viewer_that_stopped_reading_times_out() {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let server = QuicServer::new(QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..QuicConfig::default()
        })
        .unwrap();
        // Tiny viewer receive credit: the packet below can never be buffered.
        let mut transport = tls::transport_config(false, 30_000);
        Arc::get_mut(&mut transport)
            .unwrap()
            .stream_receive_window(1024u32.into())
            .receive_window(2048u32.into());
        let address = server.local_addr().unwrap();
        let mut endpoint = quinn::Endpoint::client("127.0.0.1:0".parse().unwrap()).unwrap();
        endpoint.set_default_client_config(
            tls::client_config_from_cert_with_transport(&server.identity().cert(), transport)
                .unwrap(),
        );
        let (host, viewer) = tokio::join!(
            server.accept(),
            endpoint.connect(address, "lumina.local").unwrap()
        );
        let host = host.unwrap();
        // The viewer keeps its connection alive but never reads video.
        let _viewer = viewer.unwrap();
        let mut video = host.open_video_stream().await.unwrap();
        video.set_write_timeout(Duration::from_millis(200));
        let started = std::time::Instant::now();
        let result = time::timeout(
            Duration::from_secs(5),
            video.send_packet(&VideoPacket {
                timestamp_us: 1,
                width: 16,
                height: 16,
                keyframe: true,
                encrypted: false,
                payload: vec![7; 256 * 1024],
            }),
        )
        .await
        .expect("a stalled video write must not hang past its write timeout");
        let error = result.expect_err("stalled write must fail");
        assert!(
            error.to_string().contains("stopped reading"),
            "unexpected error: {error}"
        );
        assert!(started.elapsed() < Duration::from_secs(2));
        assert!(
            !host.is_closed(),
            "the timeout fails the video stream, not the whole connection"
        );
    }

    struct ReceiptFixture {
        _server: QuicServer,
        _viewer: QuicConnection,
        video: VideoStream,
        peer_send: SendStream,
        _peer_recv: RecvStream,
    }

    async fn receipt_fixture() -> ReceiptFixture {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let config = QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..QuicConfig::default()
        };
        let server = QuicServer::new(config.clone()).unwrap();
        let client = QuicClient::with_trusted_cert(config, &server.identity().cert()).unwrap();
        let (host, viewer) = tokio::join!(
            server.accept(),
            client.connect(server.local_addr().unwrap())
        );
        let host = host.unwrap();
        let viewer = viewer.unwrap();
        // This IO seam isolates receipt cancellation; the authenticated
        // negotiation path has a separate end-to-end session regression.
        host.features.video_receipts.store(true, Ordering::Release);
        let mut video = host.open_video_stream().await.unwrap();
        video.set_frame_rate(1);
        for timestamp_us in 1..=2 {
            video
                .send_packet(&VideoPacket {
                    timestamp_us,
                    width: 16,
                    height: 16,
                    keyframe: timestamp_us == 1,
                    encrypted: false,
                    payload: vec![1; 32],
                })
                .await
                .unwrap();
        }
        let (peer_send, peer_recv) = viewer.accept_bi_stream().await.unwrap();
        ReceiptFixture {
            _server: server,
            _viewer: viewer,
            video,
            peer_send,
            _peer_recv: peer_recv,
        }
    }

    #[tokio::test]
    async fn reliable_video_does_not_acquire_a_lossy_keyframe_retry_timer() {
        let fixture = receipt_fixture().await;
        assert!(time::timeout(
            Duration::from_millis(20),
            fixture.video.keyframe_recovery_wakeup()
        )
        .await
        .is_err());
        fixture.video.retry_keyframe_recovery();
        assert!(!fixture.video.take_keyframe_request());
    }

    #[tokio::test]
    async fn cancelled_receipt_wait_preserves_partial_record() {
        let mut fixture = receipt_fixture().await;
        let receipt = crate::video_receipts::record(1);
        fixture.peer_send.write_all(&receipt[..6]).await.unwrap();
        assert!(
            time::timeout(Duration::from_millis(20), fixture.video.ready_for_packet())
                .await
                .is_err()
        );
        fixture.peer_send.write_all(&receipt[6..]).await.unwrap();
        time::timeout(Duration::from_secs(1), fixture.video.ready_for_packet())
            .await
            .unwrap()
            .unwrap();
    }

    #[tokio::test]
    async fn unsent_receipt_fails_the_video_stream_permanently() {
        let mut fixture = receipt_fixture().await;
        fixture
            .peer_send
            .write_all(&crate::video_receipts::record(3))
            .await
            .unwrap();
        assert!(fixture.video.ready_for_packet().await.is_err());
        assert!(fixture.video.ready_for_packet().await.is_err());
    }

    #[tokio::test]
    async fn missing_receipt_has_a_deadline_and_cannot_resume_a_partial_stream() {
        let mut fixture = receipt_fixture().await;
        let result = time::timeout(Duration::from_secs(6), fixture.video.ready_for_packet())
            .await
            .unwrap();
        assert!(result.is_err());
        assert!(fixture.video.ready_for_packet().await.is_err());
    }

    #[tokio::test]
    async fn duplicate_receipt_flood_cannot_extend_the_wait_budget() {
        let mut fixture = receipt_fixture().await;
        fixture
            .peer_send
            .write_all(&crate::video_receipts::record(1))
            .await
            .unwrap();
        fixture
            .video
            .send_packet(&VideoPacket {
                timestamp_us: 3,
                width: 16,
                height: 16,
                keyframe: false,
                encrypted: false,
                payload: vec![1; 32],
            })
            .await
            .unwrap();
        let mut peer_send = fixture.peer_send;
        let flood = tokio::spawn(async move {
            let duplicates = crate::video_receipts::record(1).repeat(2048);
            while peer_send.write_all(&duplicates).await.is_ok() {}
        });
        let result = time::timeout(Duration::from_secs(6), fixture.video.ready_for_packet()).await;
        flood.abort();
        assert!(result
            .expect("duplicate receipts must not reset the deadline")
            .is_err());
        assert!(fixture.video.ready_for_packet().await.is_err());
    }

    fn demoted_queue(capacity: usize) -> DemotedSendQueue {
        DemotedSendQueue {
            inner: std::sync::Arc::new(DemotedQueueInner {
                queue: Mutex::new(VecDeque::new()),
                capacity,
                notified: Notify::new(),
            }),
        }
    }

    fn chat(text: &str) -> ControlMessage {
        ControlMessage::chat(text, false)
    }

    #[tokio::test]
    async fn demoted_queue_drops_oldest_and_never_grows() {
        let queue = demoted_queue(4);
        // Each chat message embeds its construction timestamp, so expected
        // values are the very instances that were enqueued.
        let frames: Vec<ControlMessage> = (0..20)
            .map(|index| chat(&format!("frame-{index}")))
            .collect();
        // Enqueue far past capacity with NO consumer draining: the sender
        // must never block and memory must stay bounded at the capacity.
        for frame in &frames {
            queue.try_send(frame.clone());
        }
        let drained: Vec<ControlMessage> = std::iter::from_fn(|| queue.pop()).collect();
        assert_eq!(drained.len(), 4, "queue must cap at its capacity");
        // The NEWEST frames survive; the oldest were dropped.
        assert_eq!(drained[0], frames[16]);
        assert_eq!(drained[3], frames[19]);
    }

    #[tokio::test]
    async fn demoted_queue_wakes_the_waiting_consumer() {
        let queue = demoted_queue(4);
        let first_frame = chat("a-1");
        let second_frame = chat("a-2");
        let waiter = queue.clone();
        let task = tokio::spawn(async move {
            let first = waiter.pop_async().await;
            let second = waiter.pop_async().await;
            (first, second)
        });
        // Give the waiter a chance to park before producing (the wakeup is
        // registered before re-checking, so this is race-free either way).
        tokio::time::sleep(std::time::Duration::from_millis(10)).await;
        queue.try_send(first_frame.clone());
        queue.try_send(second_frame.clone());
        let (first, second) = task.await.expect("waiter");
        assert_eq!(first, first_frame);
        assert_eq!(second, second_frame);
    }

    #[tokio::test]
    async fn control_messages_precede_earlier_queued_audio() {
        let (request_tx, mut request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
        let queue = demoted_queue(8);
        let audio_one = chat("audio-1");
        let audio_two = chat("audio-2");
        let control = chat("lease-ack");
        // Audio is queued FIRST...
        queue.try_send(audio_one.clone());
        queue.try_send(audio_two.clone());
        let (reply_tx, _reply_rx) = oneshot::channel();
        request_tx
            .send(OutboundRequest {
                message: control.clone(),
                reply: reply_tx,
            })
            .await
            .expect("request enqueue");
        // ...yet the writer must pick the control message first.
        match pick_outbound(&mut request_rx, &queue).await {
            OutboundPick::Control(request) => {
                assert_eq!(request.message, control);
            }
            other => panic!("control must win the pick, got {other:?}"),
        }
        // Then the audio drains in FIFO order.
        match pick_outbound(&mut request_rx, &queue).await {
            OutboundPick::Demoted(message) => assert_eq!(message, audio_one),
            other => panic!("audio-1 must drain first, got {other:?}"),
        }
        match pick_outbound(&mut request_rx, &queue).await {
            OutboundPick::Demoted(message) => assert_eq!(message, audio_two),
            other => panic!("audio-2 must drain second, got {other:?}"),
        }
    }

    #[tokio::test]
    async fn pick_outbound_returns_demoted_when_no_control_is_queued() {
        let (request_tx, mut request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
        let queue = demoted_queue(8);
        let audio_only = chat("audio-only");
        let late_control = chat("late-control");
        queue.try_send(audio_only.clone());
        match pick_outbound(&mut request_rx, &queue).await {
            OutboundPick::Demoted(message) => assert_eq!(message, audio_only),
            other => panic!("audio must be picked when idle, got {other:?}"),
        }
        // Both lanes empty: the pick waits instead of spinning...
        let idle = tokio::time::timeout(std::time::Duration::from_millis(25), async {
            pick_outbound(&mut request_rx, &queue).await
        });
        // ...and a late control message still wins over a late audio frame.
        let late_audio = queue.clone();
        tokio::spawn(async move {
            tokio::time::sleep(std::time::Duration::from_millis(5)).await;
            late_audio.try_send(chat("late-audio"));
        });
        let (reply_tx, _reply_rx) = oneshot::channel();
        request_tx
            .send(OutboundRequest {
                message: late_control.clone(),
                reply: reply_tx,
            })
            .await
            .expect("request enqueue");
        match idle.await.expect("pick resolves") {
            OutboundPick::Control(request) => assert_eq!(request.message, late_control),
            other => panic!("late control must beat late audio, got {other:?}"),
        }
    }

    #[tokio::test]
    async fn pick_outbound_closes_when_all_handles_drop() {
        let (request_tx, mut request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
        let queue = demoted_queue(8);
        queue.try_send(chat("leftover-audio"));
        drop(request_tx);
        // All senders gone: the writer exits (the session is ending) rather
        // than spinning on leftover demoted frames.
        assert!(matches!(
            pick_outbound(&mut request_rx, &queue).await,
            OutboundPick::Closed
        ));
    }

    /// A record sink whose write never completes (a viewer that stopped
    /// draining the shared stream).
    struct HangingSink;

    impl OutboundRecordSink for HangingSink {
        async fn write_record(&mut self, _message: ControlMessage) -> Result<()> {
            std::future::pending().await
        }
    }

    /// A record sink that accepts every record.
    struct HealthySink;

    impl OutboundRecordSink for HealthySink {
        async fn write_record(&mut self, _message: ControlMessage) -> Result<()> {
            Ok(())
        }
    }

    /// A record sink whose stream is already dead.
    struct DeadSink;

    impl OutboundRecordSink for DeadSink {
        async fn write_record(&mut self, _message: ControlMessage) -> Result<()> {
            Err(LuminaError::Transport("stream closed".into()))
        }
    }

    #[tokio::test(start_paused = true)]
    async fn stalled_control_write_fails_current_and_queued_senders() {
        let (request_tx, request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
        let (current_reply, current_result) = oneshot::channel();
        let (queued_reply, queued_result) = oneshot::channel();
        request_tx
            .send(OutboundRequest {
                message: chat("stalled"),
                reply: current_reply,
            })
            .await
            .unwrap();
        request_tx
            .send(OutboundRequest {
                message: chat("queued"),
                reply: queued_reply,
            })
            .await
            .unwrap();
        let writer = tokio::spawn(outbound_writer_loop(
            HangingSink,
            request_rx,
            demoted_queue(8),
            None,
        ));
        time::timeout(Duration::from_secs(4), writer)
            .await
            .expect("a stalled priority record must terminate its writer")
            .unwrap();
        assert!(current_result.await.unwrap().is_err());
        assert!(
            queued_result.await.is_err(),
            "no queued record may follow a partial write"
        );
        assert!(request_tx.is_closed());
    }

    #[tokio::test(start_paused = true)]
    async fn stalled_audio_write_fails_the_writer_within_the_timeout() {
        // A viewer stops draining the shared stream: the audio record's
        // write never completes. The writer must not park on it forever —
        // within AUDIO_WRITE_TIMEOUT it fails itself, and the control
        // loop's next priority send observes the dead writer.
        let (request_tx, request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
        let queue = demoted_queue(8);
        queue.try_send(chat("audio-that-never-lands"));
        let writer = tokio::spawn(outbound_writer_loop(HangingSink, request_rx, queue, None));

        // Paused clock auto-advances through the timeout: the writer exits.
        // The outer bound only guards the test itself and sits beyond
        // AUDIO_WRITE_TIMEOUT so auto-advance reaches the writer's timer
        // first.
        tokio::time::timeout(std::time::Duration::from_secs(10), writer)
            .await
            .expect("the stalled audio write must end the writer within the bound")
            .expect("writer task joins cleanly");

        // The session's control lane now fails honestly: a queued priority
        // request cannot be served by the dead writer.
        let (reply_tx, reply_rx) = oneshot::channel();
        let enqueue = request_tx
            .send(OutboundRequest {
                message: chat("lease-ack"),
                reply: reply_tx,
            })
            .await;
        assert!(
            enqueue.is_err(),
            "the control writer must be gone after the audio stall"
        );
        drop(reply_rx);
    }

    #[tokio::test]
    async fn healthy_lanes_keep_draining_control_first() {
        // With a sink that completes, both lanes flow: the queued control
        // record is served (reply delivered) and the audio frames drain.
        let (request_tx, request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
        let queue = demoted_queue(8);
        queue.try_send(chat("audio-1"));
        let (reply_tx, reply_rx) = oneshot::channel();
        request_tx
            .send(OutboundRequest {
                message: chat("control-1"),
                reply: reply_tx,
            })
            .await
            .expect("request enqueue");
        let writer = tokio::spawn(outbound_writer_loop(HealthySink, request_rx, queue, None));
        reply_rx
            .await
            .expect("control reply")
            .expect("control write succeeds");
        writer.abort();
    }

    #[tokio::test]
    async fn audio_write_error_still_ends_the_writer() {
        // Pre-existing behavior under the new bound: a demoted write that
        // FAILS (dead stream) ends the audio flow and the writer; the
        // control loop observes the same dead stream on its next send.
        let (request_tx, request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
        let queue = demoted_queue(8);
        queue.try_send(chat("audio-on-dead-stream"));
        let writer = tokio::spawn(outbound_writer_loop(DeadSink, request_rx, queue, None));
        tokio::time::timeout(std::time::Duration::from_secs(1), writer)
            .await
            .expect("a failed demoted write must end the writer")
            .expect("writer task joins cleanly");
        drop(request_tx);
    }
}
