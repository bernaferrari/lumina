use std::io::{Read, Write};
use std::net::TcpStream;
use std::path::Path;
use std::time::Duration;

use lumina_core::error::{LuminaError, Result};

#[derive(Debug, Clone)]
pub struct SshTunnelConfig {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: Option<String>,
    pub private_key_path: Option<String>,
    pub remote_host: String,
    pub remote_port: u16,
}

pub struct SshTunnel {
    _session: ssh2::Session,
    _channel: ssh2::Channel,
    stream: ssh2::Stream,
}

impl SshTunnel {
    pub fn connect(config: &SshTunnelConfig) -> Result<Self> {
        let addr = format!("{}:{}", config.host, config.port);
        let tcp = TcpStream::connect_timeout(
            &addr
                .parse()
                .map_err(|error: std::net::AddrParseError| LuminaError::Transport(error.to_string()))?,
            Duration::from_secs(15),
        )
        .map_err(|error| LuminaError::Transport(format!("SSH connect failed: {error}")))?;

        let mut session = ssh2::Session::new()
            .map_err(|error| LuminaError::Transport(format!("SSH session init failed: {error}")))?;
        session.set_tcp_stream(tcp);
        session
            .handshake()
            .map_err(|error| LuminaError::Transport(format!("SSH handshake failed: {error}")))?;

        if let Some(path) = config.private_key_path.as_deref() {
            session
                .userauth_pubkey_file(
                    &config.username,
                    None,
                    Path::new(path),
                    config.password.as_deref(),
                )
                .map_err(|error| LuminaError::Transport(format!("SSH key auth failed: {error}")))?;
        } else if let Some(password) = config.password.as_deref() {
            session
                .userauth_password(&config.username, password)
                .map_err(|error| LuminaError::Transport(format!("SSH password auth failed: {error}")))?;
        } else {
            return Err(LuminaError::Other(
                "SSH tunnel requires password or private key".into(),
            ));
        }

        if !session.authenticated() {
            return Err(LuminaError::Other("SSH authentication failed".into()));
        }

        let channel = session
            .channel_direct_tcpip(&config.remote_host, config.remote_port, None)
            .map_err(|error| LuminaError::Transport(format!("SSH forward failed: {error}")))?;
        let stream = channel.stream(0);

        Ok(Self {
            _session: session,
            _channel: channel,
            stream,
        })
    }
}

impl Read for SshTunnel {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        self.stream.read(buf)
    }
}

impl Write for SshTunnel {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        self.stream.write(buf)
    }

    fn flush(&mut self) -> std::io::Result<()> {
        self.stream.flush()
    }
}