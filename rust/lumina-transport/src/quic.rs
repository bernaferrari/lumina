use std::collections::VecDeque;
use std::future::Future;
use std::net::SocketAddr;
use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
};
use std::time::Duration;

use lumina_core::control::{ControlMessage, ControlPhase};
use lumina_core::error::{LuminaError, Result};
use lumina_core::protocol::VideoPacket;
use lumina_core::stage_trace::{Outcome, Span, Stage};
use lumina_crypto::{Decryptor, Encryptor, MIN_RECORD_LEN};
use parking_lot::Mutex;
use quinn::rustls::pki_types::CertificateDer;
use quinn::{Connection, Endpoint, RecvStream, SendStream};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::sync::{Notify, mpsc, oneshot};
use tokio::time;

use crate::tls::{self, SelfSigned};

/// A pinned host rejected or revoked the viewer's pairing credential. Other
/// application close codes do not imply an authentication failure.
pub const AUTHENTICATION_CLOSE_CODE: u32 = 0x4c55_4d41;
/// TLS exporter label for the version 3 handshake's channel binding.
pub const HANDSHAKE_EXPORTER_LABEL: &[u8] = b"EXPORTER-Lumina-handshake-v3";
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
    let transport_code = match &error {
        quinn::ConnectionError::TransportError(transport) => Some(transport.code),
        quinn::ConnectionError::ConnectionClosed(close) => Some(close.error_code),
        _ => None,
    };
    if transport_code.is_some_and(|code| (0x100..=0x1ff).contains(&u64::from(code))) {
        // QUIC CRYPTO_ERROR carries a TLS alert, including certificate/pin
        // rejection. Never disguise it as a retryable route failure.
        return LuminaError::Auth("TLS authentication failed".into());
    }
    application_close_error(&error).unwrap_or_else(|| LuminaError::Transport(error.to_string()))
}

fn control_read_error(error: std::io::Error) -> LuminaError {
    // Tokio's read_buf retains Quinn's typed ReadError inside io::Error.
    // Inspect that type rather than guessing from a peer's reason string.
    if let Some(quinn::ReadError::ConnectionLost(connection)) = error
        .get_ref()
        .and_then(|error| error.downcast_ref::<quinn::ReadError>())
    {
        return connection_error(connection.clone());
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

mod control;
mod video;
pub use control::*;
pub use video::*;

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

    /// TLS exporter value bound into the version 3 session handshake, so the
    /// inner session cannot be spliced onto another TLS connection.
    pub fn handshake_channel_binding(&self) -> Result<[u8; 32]> {
        let mut binding = [0u8; 32];
        self.connection
            .export_keying_material(&mut binding, HANDSHAKE_EXPORTER_LABEL, b"")
            .map_err(|_| LuminaError::Auth("Could not verify this connection".into()))?;
        Ok(binding)
    }

    /// UDP datagrams received on this connection so far; a live peer's
    /// keep-alive acknowledgements keep it rising.
    pub fn datagrams_received(&self) -> u64 {
        self.connection.stats().udp_rx.datagrams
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

/// Bounds for one connection's tunnel acceptor.
#[derive(Debug, Clone, Copy)]
pub struct TunnelLimits {
    /// How long a new stream may take to deliver its header.
    pub header_timeout: Duration,
    /// How long resolving and dialing the target may take.
    pub dial_timeout: Duration,
    /// Tunnels open at once on one connection, including streams still
    /// sending their header.
    pub max_open: usize,
}

impl Default for TunnelLimits {
    fn default() -> Self {
        Self {
            header_timeout: Duration::from_secs(5),
            dial_timeout: Duration::from_secs(10),
            max_open: 16,
        }
    }
}

/// Application error code for a refused tunnel stream.
pub const TUNNEL_REFUSED: u32 = 0x4c55_5401;

/// Host-side TCP tunnel acceptor. Repeatedly accepts QUIC bi-streams and hands
/// each to its own task, which reads the tunnel header under
/// [`TunnelLimits::header_timeout`], checks the target, dials it and bridges
/// both directions. Returns when the QUIC connection stops accepting streams.
///
/// A silent or slow stream therefore never delays later tunnels, and at most
/// [`TunnelLimits::max_open`] tunnels exist at once; streams beyond that are
/// refused.
///
/// `authorize` is consulted for every stream before its header is read or a
/// socket is dialed: a session whose tunnel grant is revoked mid-session can
/// no longer open new tunnels. `permit_target` decides each resolved address;
/// the first permitted address is dialed, and a target with none is refused,
/// so a name cannot resolve its way past the policy. Refused streams are
/// stopped and reset.
pub async fn run_tunnel_acceptor<F, P>(
    connection: QuicConnection,
    authorize: F,
    permit_target: P,
    limits: TunnelLimits,
) where
    F: Fn() -> bool + Send + 'static,
    P: Fn(SocketAddr) -> bool + Send + Sync + 'static,
{
    let permit_target = Arc::new(permit_target);
    let open = Arc::new(tokio::sync::Semaphore::new(limits.max_open));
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
            refuse_tunnel(&mut send, &mut recv);
            continue;
        }
        let Ok(slot) = open.clone().try_acquire_owned() else {
            tracing::warn!(
                "tunnel stream refused: {} tunnels already open",
                limits.max_open
            );
            refuse_tunnel(&mut send, &mut recv);
            continue;
        };
        let permit_target = permit_target.clone();
        tokio::spawn(async move {
            let _slot = slot;
            let header = time::timeout(
                limits.header_timeout,
                lumina_core::tunnel::read_tunnel_header(&mut recv),
            )
            .await;
            let target = match header {
                Ok(Ok(target)) => target,
                Ok(Err(error)) => {
                    tracing::warn!("tunnel header invalid, dropping stream: {error}");
                    refuse_tunnel(&mut send, &mut recv);
                    return;
                }
                Err(_) => {
                    tracing::warn!("tunnel header not received in time, dropping stream");
                    refuse_tunnel(&mut send, &mut recv);
                    return;
                }
            };
            let Some(stream) =
                dial_tunnel_target(&target, permit_target.as_ref(), limits.dial_timeout).await
            else {
                refuse_tunnel(&mut send, &mut recv);
                return;
            };
            tracing::debug!("tunnel opened to {}:{}", target.0, target.1);
            bridge_tunnel(stream, send, recv).await;
        });
    }
}

fn refuse_tunnel(send: &mut SendStream, recv: &mut RecvStream) {
    let _ = recv.stop(TUNNEL_REFUSED.into());
    let _ = send.reset(TUNNEL_REFUSED.into());
}

/// Resolve the target and dial its first address the policy permits.
async fn dial_tunnel_target(
    (host, port): &(String, u16),
    permit_target: &(dyn Fn(SocketAddr) -> bool + Send + Sync),
    dial_timeout: Duration,
) -> Option<tokio::net::TcpStream> {
    let dial = async {
        let addresses = match tokio::net::lookup_host((host.as_str(), *port)).await {
            Ok(addresses) => addresses,
            Err(error) => {
                tracing::warn!("tunnel target {host}:{port} did not resolve: {error}");
                return None;
            }
        };
        let Some(address) = addresses
            .into_iter()
            .find(|address| permit_target(*address))
        else {
            tracing::warn!("tunnel to {host}:{port} refused: target not allowed on this host");
            return None;
        };
        match tokio::net::TcpStream::connect(address).await {
            Ok(stream) => Some(stream),
            Err(error) => {
                tracing::warn!("tunnel dial {host}:{port} failed: {error}");
                None
            }
        }
    };
    time::timeout(dial_timeout, dial).await.unwrap_or_else(|_| {
        tracing::warn!("tunnel dial {host}:{port} timed out");
        None
    })
}

/// Forward EOF independently in each direction, and stop both on error.
async fn bridge_tunnel(
    mut target: tokio::net::TcpStream,
    mut send: SendStream,
    mut recv: RecvStream,
) {
    let (mut rd, mut wr) = target.split();
    let upstream = async {
        tokio::io::copy(&mut rd, &mut send).await?;
        send.shutdown().await
    };
    let downstream = async {
        tokio::io::copy(&mut recv, &mut wr).await?;
        wr.shutdown().await
    };
    let _ = tokio::try_join!(upstream, downstream);
}

#[cfg(test)]
mod tunnel_authorization_tests;

#[cfg(test)]
mod outbound_tests;
