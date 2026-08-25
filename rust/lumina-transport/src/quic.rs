use std::net::SocketAddr;

use lumina_core::control::ControlMessage;
use lumina_core::error::{LuminaError, Result};
use lumina_core::protocol::VideoPacket;
use lumina_crypto::{Decryptor, Encryptor, MIN_RECORD_LEN};
use parking_lot::Mutex;
use quinn::rustls::pki_types::CertificateDer;
use quinn::{Connection, Endpoint, RecvStream, SendStream};
use tokio::sync::mpsc;

use crate::tls::{self, SelfSigned};

#[derive(Debug, Clone)]
pub struct QuicConfig {
    pub bind_addr: SocketAddr,
    pub max_idle_timeout_ms: u64,
    pub enable_bbr: bool,
    pub alpn: String,
}

impl Default for QuicConfig {
    fn default() -> Self {
        Self {
            bind_addr: "0.0.0.0:4433".parse().expect("valid addr"),
            max_idle_timeout_ms: 30_000,
            enable_bbr: true,
            alpn: "lumina/1".to_string(),
        }
    }
}

pub struct QuicServer {
    endpoint: Endpoint,
    identity: SelfSigned,
}

impl QuicServer {
    pub fn new(config: QuicConfig) -> Result<Self> {
        let identity = tls::generate_self_signed()?;
        let transport = tls::transport_config(config.enable_bbr, config.max_idle_timeout_ms);
        let server_config = tls::server_config_with_transport(&identity, transport)?;
        let endpoint = Endpoint::server(server_config, config.bind_addr)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(Self { endpoint, identity })
    }

    pub fn local_addr(&self) -> Result<SocketAddr> {
        self.endpoint
            .local_addr()
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub fn identity(&self) -> &SelfSigned {
        &self.identity
    }

    pub async fn accept(&self) -> Result<QuicConnection> {
        let incoming = self
            .endpoint
            .accept()
            .await
            .ok_or_else(|| LuminaError::Transport("server endpoint closed".into()))?;
        let connection = incoming
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(QuicConnection::new(connection))
    }
}

pub struct QuicClient {
    endpoint: Endpoint,
}

impl QuicClient {
    pub fn new(config: QuicConfig, identity: &SelfSigned) -> Result<Self> {
        let cert = identity.cert();
        Self::with_trusted_cert(config, &cert)
    }

    pub fn with_trusted_cert(config: QuicConfig, cert: &CertificateDer<'static>) -> Result<Self> {
        let transport = tls::transport_config(config.enable_bbr, config.max_idle_timeout_ms);
        let client_config = tls::client_config_from_cert_with_transport(cert, transport)?;
        let mut endpoint = Endpoint::client(config.bind_addr)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        endpoint.set_default_client_config(client_config);
        Ok(Self { endpoint })
    }

    pub async fn connect(&self, remote: SocketAddr) -> Result<QuicConnection> {
        let connection = self
            .endpoint
            .connect(remote, "lumina.local")
            .map_err(|error| LuminaError::Transport(error.to_string()))?
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(QuicConnection::new(connection))
    }
}

#[derive(Clone)]
pub struct QuicConnection {
    connection: Connection,
}

impl QuicConnection {
    fn new(connection: Connection) -> Self {
        Self { connection }
    }

    pub fn remote_address(&self) -> SocketAddr {
        self.connection.remote_address()
    }

    pub async fn open_video_stream(&self) -> Result<VideoStream> {
        let (send, recv) = self
            .connection
            .open_bi()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(VideoStream { send, recv })
    }

    pub async fn accept_video_stream(&self) -> Result<VideoStream> {
        let (send, recv) = self
            .connection
            .accept_bi()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(VideoStream { send, recv })
    }

    pub async fn open_control_stream(&self) -> Result<ControlStream> {
        let (send, recv) = self
            .connection
            .open_bi()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(ControlStream::new(send, recv))
    }

    pub async fn accept_control_stream(&self) -> Result<ControlStream> {
        let (send, recv) = self
            .connection
            .accept_bi()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(ControlStream::new(send, recv))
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

    /// Gracefully close the connection with an application error code.
    pub fn close(&self, error_code: u32, reason: &[u8]) {
        self.connection.close(error_code.into(), reason);
    }
}

pub struct VideoStream {
    send: SendStream,
    recv: RecvStream,
}

impl VideoStream {
    pub async fn send_packet(&mut self, packet: &VideoPacket) -> Result<()> {
        let encoded = packet.encode();
        self.send
            .write_all(&encoded)
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(())
    }

    pub async fn recv_packet(&mut self) -> Result<VideoPacket> {
        let mut length_buf = [0u8; 25];
        self.recv
            .read_exact(&mut length_buf)
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        let len_bytes: [u8; 4] = length_buf[21..25]
            .try_into()
            .map_err(|_| LuminaError::Transport("payload length header truncated".into()))?;
        let payload_len = usize::try_from(u32::from_le_bytes(len_bytes))
            .map_err(|_| LuminaError::Transport("payload length overflow".into()))?;
        if payload_len > lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES {
            return Err(LuminaError::Transport(format!(
                "video payload exceeds {} byte limit",
                lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES
            )));
        }
        let mut payload = vec![0u8; payload_len];
        if payload_len > 0 {
            self.recv
                .read_exact(&mut payload)
                .await
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
        }
        let mut frame = Vec::with_capacity(25 + payload_len);
        frame.extend_from_slice(&length_buf);
        frame.extend_from_slice(&payload);
        VideoPacket::decode(&frame)
    }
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
    /// Shared sender when this stream's outbound half is co-owned with a
    /// spawned task (see [`ControlStream::from_shared_send`]).
    shared_send: Option<std::sync::Arc<tokio::sync::Mutex<ControlSendHalf>>>,
    recv: RecvStream,
    seal: Option<Mutex<Encryptor>>,
    open: Option<Mutex<Decryptor>>,
}
/// Independently owned outbound half of an authenticated control stream.
/// Keeping it separate from [`ControlRecvHalf`] prevents an idle network read
/// from holding the sender lock and blocking input or file-transfer messages.
pub struct ControlSendHalf {
    send: SendStream,
    seal: Option<Mutex<Encryptor>>,
}

/// Independently owned inbound half of an authenticated control stream.
pub struct ControlRecvHalf {
    recv: RecvStream,
    open: Option<Mutex<Decryptor>>,
}

impl ControlStream {
    pub fn new(send: SendStream, recv: RecvStream) -> Self {
        Self {
            send: Some(send),
            shared_send: None,
            recv,
            seal: None,
            open: None,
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

    /// Split off the sender as a shared handle, rebuilding `self` around it.
    /// Unlike [`into_split`] this works through a mutable reference: `self`
    /// keeps receiving, and both the stream and the returned sender share one
    /// outbound half behind an async mutex.
    pub fn split_sender(&mut self) -> SharedControlSender {
        if let Some(shared) = &self.shared_send {
            // Already split: share the existing encrypted half instead of
            // rebuilding one (a rebuild would panic on the taken owned sender).
            return SharedControlSender(std::sync::Arc::clone(shared));
        }
        let send_half = ControlSendHalf {
            send: self
                .send
                .take()
                .expect("split_sender on a stream with no owned sender"),
            seal: self.seal.take(),
        };
        self.shared_send = Some(std::sync::Arc::new(tokio::sync::Mutex::new(send_half)));
        SharedControlSender(self.shared_send.clone().expect("just set"))
    }

    pub fn into_split(mut self) -> (ControlSendHalf, ControlRecvHalf) {
        (
            ControlSendHalf {
                send: self
                    .send
                    .unwrap_or_else(|| panic!("into_split on a stream with no owned sender")),
                seal: self.seal.take(),
            },
            ControlRecvHalf {
                recv: self.recv,
                open: self.open,
            },
        )
    }

    /// Reassemble a stream around a *shared* sender. Used when one outbound
    /// flow (e.g. a long file download) runs in its own task: the control
    /// loop keeps the stream (and thus recv) while the download task holds a
    /// second handle to the same send half. Both serialize on the shared
    /// tokio mutex, so interleaved writes stay well-formed.
    pub fn from_shared_send(
        send: std::sync::Arc<tokio::sync::Mutex<ControlSendHalf>>,
        recv: ControlRecvHalf,
    ) -> Self {
        Self {
            shared_send: Some(send),
            send: None,
            recv: recv.recv,
            seal: None,
            open: recv.open,
        }
    }

    /// A send-only view of a shared sender, for a spawned task that only
    /// writes control messages.
    pub fn from_shared_send_only(
        send: std::sync::Arc<tokio::sync::Mutex<ControlSendHalf>>,
    ) -> SharedControlSender {
        SharedControlSender(send)
    }
}

/// Send-only handle to a control stream's outbound half, shared with the
/// owning [`ControlStream`] via an async mutex. Long-running outbound flows
/// (e.g. remote file downloads) hold one so they do not stall other sends.
pub struct SharedControlSender(std::sync::Arc<tokio::sync::Mutex<ControlSendHalf>>);

impl SharedControlSender {
    pub async fn send_message(&self, message: &ControlMessage) -> Result<()> {
        self.0.lock().await.send_message(message).await
    }
}

impl ControlStream {
    pub async fn send_message(&mut self, message: &ControlMessage) -> Result<()> {
        if let Some(shared) = &self.shared_send {
            return shared.lock().await.send_message(message).await;
        }
        let send = self
            .send
            .as_mut()
            .ok_or_else(|| LuminaError::Transport("control stream has no sender".into()))?;
        let encoded = message.encode();
        if encoded.len() > lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES {
            return Err(LuminaError::Transport(format!(
                "control payload exceeds {} byte limit",
                lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES
            )));
        }
        match &self.seal {
            Some(seal) => {
                let ciphertext = seal.lock().encrypt(&encoded)?;
                let len = u32::try_from(ciphertext.len())
                    .map_err(|_| LuminaError::Transport("control record too large".into()))?;
                send.write_all(&len.to_le_bytes())
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
                send.write_all(&ciphertext)
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
            }
            None => {
                send.write_all(&encoded)
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
            }
        }
        Ok(())
    }

    pub async fn recv_message(&mut self) -> Result<ControlMessage> {
        let open = self.open.take();
        let result = recv_control_message(&mut self.recv, open.as_ref()).await;
        self.open = open;
        result
    }
}

/// Shared receive path for [`ControlStream`] (plaintext mode) — mirrors the
/// authenticated branch in [`ControlRecvHalf::recv_message`].
async fn recv_control_message(
    recv: &mut RecvStream,
    _open: Option<&Mutex<Decryptor>>,
) -> Result<ControlMessage> {
    let mut header = [0u8; 9];
    recv.read_exact(&mut header)
        .await
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    let payload_len = usize::try_from(u32::from_le_bytes(
        header[5..9]
            .try_into()
            .map_err(|_| LuminaError::Transport("control length".into()))?,
    ))
    .map_err(|_| LuminaError::Transport("control payload overflow".into()))?;
    if payload_len > lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES {
        return Err(LuminaError::Transport(format!(
            "control payload exceeds {} byte limit",
            lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES
        )));
    }
    let mut payload = vec![0u8; payload_len];
    if payload_len > 0 {
        recv.read_exact(&mut payload)
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
    }
    let mut frame = Vec::with_capacity(9 + payload_len);
    frame.extend_from_slice(&header);
    frame.extend_from_slice(&payload);
    ControlMessage::decode(&frame)
}

impl ControlSendHalf {
    pub async fn send_message(&mut self, message: &ControlMessage) -> Result<()> {
        let encoded = message.encode();
        if encoded.len() > lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES {
            return Err(LuminaError::Transport(format!(
                "control payload exceeds {} byte limit",
                lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES
            )));
        }
        match &self.seal {
            Some(seal) => {
                let ciphertext = seal.lock().encrypt(&encoded)?;
                let len = u32::try_from(ciphertext.len())
                    .map_err(|_| LuminaError::Transport("control record too large".into()))?;
                self.send
                    .write_all(&len.to_le_bytes())
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
                self.send
                    .write_all(&ciphertext)
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
            }
            None => {
                self.send
                    .write_all(&encoded)
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
            }
        }
        Ok(())
    }
}

impl ControlRecvHalf {
    pub async fn recv_message(&mut self) -> Result<ControlMessage> {
        match &self.open {
            Some(open) => {
                let mut len_buf = [0u8; 4];
                self.recv
                    .read_exact(&mut len_buf)
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
                let record_len = usize::try_from(u32::from_le_bytes(len_buf))
                    .map_err(|_| LuminaError::Transport("control record length overflow".into()))?;
                let max = lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES + MIN_RECORD_LEN;
                if record_len > max {
                    return Err(LuminaError::Transport(format!(
                        "control record exceeds {max} byte limit"
                    )));
                }
                let mut ciphertext = vec![0u8; record_len];
                self.recv
                    .read_exact(&mut ciphertext)
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
                let plaintext = open.lock().decrypt_packet(&ciphertext)?;
                ControlMessage::decode(&plaintext)
            }
            None => {
                let mut header = [0u8; 9];
                self.recv
                    .read_exact(&mut header)
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
                let payload_len = usize::try_from(u32::from_le_bytes(
                    header[5..9]
                        .try_into()
                        .map_err(|_| LuminaError::Transport("control length".into()))?,
                ))
                .map_err(|_| LuminaError::Transport("control payload overflow".into()))?;
                if payload_len > lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES {
                    return Err(LuminaError::Transport(format!(
                        "control payload exceeds {} byte limit",
                        lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES
                    )));
                }
                let mut payload = vec![0u8; payload_len];
                if payload_len > 0 {
                    self.recv
                        .read_exact(&mut payload)
                        .await
                        .map_err(|error| LuminaError::Transport(error.to_string()))?;
                }
                let mut frame = Vec::with_capacity(9 + payload_len);
                frame.extend_from_slice(&header);
                frame.extend_from_slice(&payload);
                ControlMessage::decode(&frame)
            }
        }
    }
}

pub struct FrameReceiver {
    rx: mpsc::Receiver<VideoPacket>,
}

impl FrameReceiver {
    pub async fn recv(&mut self) -> Option<VideoPacket> {
        self.rx.recv().await
    }
}

pub fn spawn_receiver(mut stream: VideoStream, _buffer: usize) -> FrameReceiver {
    let (watch_tx, mut watch_rx) = tokio::sync::watch::channel(None::<VideoPacket>);
    let (tx, rx) = mpsc::channel(2);

    tokio::spawn(async move {
        loop {
            match stream.recv_packet().await {
                Ok(packet) => {
                    let _ = watch_tx.send(Some(packet));
                }
                Err(error) => {
                    tracing::warn!("video stream recv error: {error}");
                    break;
                }
            }
        }
    });

    tokio::spawn(async move {
        let mut last_timestamp = 0u64;
        loop {
            if watch_rx.changed().await.is_err() {
                break;
            }
            let packet = watch_rx.borrow().clone();
            let Some(packet) = packet else {
                continue;
            };
            if packet.timestamp_us < last_timestamp {
                continue;
            }
            last_timestamp = packet.timestamp_us;
            if tx.send(packet).await.is_err() {
                break;
            }
        }
    });

    FrameReceiver { rx }
}

/// Host-side TCP tunnel acceptor. Repeatedly accepts QUIC bi-streams, reads a
/// tunnel header, dials the requested target over TCP, and bridges both
/// directions. Returns when the QUIC connection stops accepting streams.
///
/// Each dialed target is bridged in its own task so one slow or stalled target
/// cannot block tunneling for the rest of the session.
pub async fn run_tunnel_acceptor(connection: QuicConnection) {
    loop {
        let (send, mut recv) = match connection.accept_bi_stream().await {
            Ok(pair) => pair,
            Err(error) => {
                tracing::debug!("tunnel accept_bi ended: {error}");
                break;
            }
        };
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
