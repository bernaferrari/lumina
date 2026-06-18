use std::net::SocketAddr;

use lumina_core::control::ControlMessage;
use lumina_core::error::{LuminaError, Result};
use lumina_core::protocol::VideoPacket;
use quinn::rustls::pki_types::CertificateDer;
use quinn::{Connection, Endpoint, RecvStream, SendStream};
use tokio::sync::mpsc;

use crate::tls::{self, SelfSigned};

#[derive(Debug, Clone)]
pub struct QuicConfig {
    pub bind_addr: SocketAddr,
    pub max_idle_timeout_ms: u64,
    pub enable_bbr: bool,
    pub enable_fec: bool,
    pub alpn: String,
}

impl Default for QuicConfig {
    fn default() -> Self {
        Self {
            bind_addr: "0.0.0.0:4433".parse().expect("valid addr"),
            max_idle_timeout_ms: 30_000,
            enable_bbr: true,
            enable_fec: true,
            alpn: "lumina/1".to_string(),
        }
    }
}

pub struct QuicServer {
    endpoint: Endpoint,
    identity: SelfSigned,
    enable_fec: bool,
}

impl QuicServer {
    pub fn new(config: QuicConfig) -> Result<Self> {
        let identity = tls::generate_self_signed()?;
        let transport =
            tls::transport_config(config.enable_bbr, config.max_idle_timeout_ms);
        let server_config = tls::server_config_with_transport(&identity, transport)?;
        let endpoint = Endpoint::server(server_config, config.bind_addr)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(Self {
            endpoint,
            identity,
            enable_fec: config.enable_fec,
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

    pub async fn accept(&self) -> Result<QuicConnection> {
        let incoming = self
            .endpoint
            .accept()
            .await
            .ok_or_else(|| LuminaError::Transport("server endpoint closed".into()))?;
        let connection = incoming
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(QuicConnection::new(connection, self.enable_fec))
    }
}

pub struct QuicClient {
    endpoint: Endpoint,
    enable_fec: bool,
}

impl QuicClient {
    pub fn new(config: QuicConfig, identity: &SelfSigned) -> Result<Self> {
        let cert = identity.cert();
        Self::with_trusted_cert(config, &cert)
    }

    pub fn with_trusted_cert(config: QuicConfig, cert: &CertificateDer<'static>) -> Result<Self> {
        let transport =
            tls::transport_config(config.enable_bbr, config.max_idle_timeout_ms);
        let client_config = tls::client_config_from_cert_with_transport(cert, transport)?;
        let mut endpoint = Endpoint::client(config.bind_addr)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        endpoint.set_default_client_config(client_config);
        Ok(Self {
            endpoint,
            enable_fec: config.enable_fec,
        })
    }

    pub async fn connect(&self, remote: SocketAddr) -> Result<QuicConnection> {
        let connection = self
            .endpoint
            .connect(remote, "lumina.local")
            .map_err(|error| LuminaError::Transport(error.to_string()))?
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(QuicConnection::new(connection, self.enable_fec))
    }
}

#[derive(Clone)]
pub struct QuicConnection {
    connection: Connection,
    enable_fec: bool,
}

impl QuicConnection {
    fn new(connection: Connection, enable_fec: bool) -> Self {
        Self {
            connection,
            enable_fec,
        }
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
        Ok(VideoStream {
            send,
            recv,
            enable_fec: self.enable_fec,
        })
    }

    pub async fn accept_video_stream(&self) -> Result<VideoStream> {
        let (send, recv) = self
            .connection
            .accept_bi()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(VideoStream {
            send,
            recv,
            enable_fec: self.enable_fec,
        })
    }

    pub async fn open_control_stream(&self) -> Result<ControlStream> {
        let (send, recv) = self
            .connection
            .open_bi()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(ControlStream { send, recv })
    }

    pub async fn accept_control_stream(&self) -> Result<ControlStream> {
        let (send, recv) = self
            .connection
            .accept_bi()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(ControlStream { send, recv })
    }

    pub fn rtt_ms(&self) -> f64 {
        self.connection.rtt().as_secs_f64() * 1000.0
    }
}

pub struct VideoStream {
    send: SendStream,
    recv: RecvStream,
    enable_fec: bool,
}

impl VideoStream {
    pub async fn send_packet(&mut self, packet: &VideoPacket) -> Result<()> {
        let encoded = packet.encode();
        self.send
            .write_all(&encoded)
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        if self.enable_fec && packet.keyframe {
            self.send
                .write_all(&encoded)
                .await
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
        }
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

pub struct ControlStream {
    send: SendStream,
    recv: RecvStream,
}

impl ControlStream {
    pub async fn send_message(&mut self, message: &ControlMessage) -> Result<()> {
        let encoded = message.encode();
        self.send
            .write_all(&encoded)
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(())
    }

    pub async fn recv_message(&mut self) -> Result<ControlMessage> {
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
            if packet.timestamp_us <= last_timestamp {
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