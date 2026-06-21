use std::net::SocketAddr;
use std::path::Path;
use std::sync::Arc;

use lumina_core::error::Result;
use lumina_transport::quic::{ControlStream, QuicClient, QuicConfig, QuicConnection, VideoStream};
use lumina_transport::tls;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MoqRole {
    Viewer,
    Host,
}

#[derive(Debug, Clone)]
pub struct MoqConfig {
    pub role: MoqRole,
    pub host_addr: SocketAddr,
    pub cert_path: std::path::PathBuf,
    pub session_id: String,
}

/// MOQ-labeled Lumina QUIC session (moq-lite catalog on top planned).
pub struct MoqConnection {
    pub role: MoqRole,
    connection: Arc<QuicConnection>,
    pub video: VideoStream,
    pub control: ControlStream,
}

impl MoqConnection {
    pub async fn connect_viewer(config: MoqConfig) -> Result<Self> {
        let cert = tls::load_certificate(&config.cert_path)?;
        let client = QuicClient::with_trusted_cert(QuicConfig::default(), &cert)?;
        let connection = Arc::new(client.connect(config.host_addr).await?);
        let video = connection.accept_video_stream().await?;
        let control = connection.accept_control_stream().await?;
        tracing::info!(
            "MOQ viewer session={} peer={}",
            config.session_id,
            config.host_addr
        );
        Ok(Self {
            role: MoqRole::Viewer,
            connection,
            video,
            control,
        })
    }

    pub async fn open_viewer(
        host_addr: SocketAddr,
        cert_path: &Path,
        session_id: &str,
    ) -> Result<Self> {
        Self::connect_viewer(MoqConfig {
            role: MoqRole::Viewer,
            host_addr,
            cert_path: cert_path.to_path_buf(),
            session_id: session_id.to_string(),
        })
        .await
    }

    pub fn quic_connection(&self) -> Arc<QuicConnection> {
        self.connection.clone()
    }
}