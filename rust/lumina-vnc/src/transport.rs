//! Owned VNC transport variants and the underlying read budget.
use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::time::{Duration, Instant};

use lumina_core::error::{LuminaError, Result};

use crate::protocol::VncEndpoint;
use crate::tls_stream::TlsVncStream;
#[cfg(feature = "ssh-tunnel")]
use crate::tunnel::{SshTunnel, SshTunnelConfig};

pub(crate) const MESSAGE_READ_TIMEOUT: Duration = Duration::from_secs(30);

// Intentionally kept flat: boxing the TLS stream would add a heap indirection on every transport read/write.
#[allow(clippy::large_enum_variant)]
pub(crate) enum VncTransport {
    Tcp(TcpStream),
    Tls(TlsVncStream),
    #[cfg(feature = "ssh-tunnel")]
    Ssh(SshTunnel),
    /// In-memory server bytes for rust/fuzz; never constructed by products.
    #[cfg(feature = "fuzzing")]
    Memory(Box<dyn MemoryStream>),
}

/// A second handle on the socket under the transport (also under TLS), for changing how long
/// a read may block.
pub(crate) enum ReadTimeout {
    Tcp(TcpStream),
    #[cfg(feature = "ssh-tunnel")]
    Ssh(ssh2::Session),
    /// Reads block for as long as the stream does.
    Unavailable,
}

impl ReadTimeout {
    pub(crate) fn for_transport(transport: &VncTransport) -> Result<Self> {
        Ok(match transport {
            VncTransport::Tcp(stream) => Self::Tcp(
                stream
                    .try_clone()
                    .map_err(|error| LuminaError::Transport(error.to_string()))?,
            ),
            VncTransport::Tls(_) => Self::Unavailable,
            #[cfg(feature = "ssh-tunnel")]
            VncTransport::Ssh(tunnel) => Self::Ssh(tunnel.session()),
            #[cfg(feature = "fuzzing")]
            VncTransport::Memory(_) => Self::Unavailable,
        })
    }

    /// `None` restores the timeout used inside a message.
    pub(crate) fn set(&self, wait: Option<Duration>) -> std::io::Result<()> {
        match self {
            Self::Tcp(stream) => {
                stream.set_read_timeout(Some(wait.unwrap_or(MESSAGE_READ_TIMEOUT)))
            }
            #[cfg(feature = "ssh-tunnel")]
            Self::Ssh(session) => {
                session.set_timeout(wait.unwrap_or(MESSAGE_READ_TIMEOUT).as_millis().max(1) as u32);
                Ok(())
            }
            Self::Unavailable => Ok(()),
        }
    }
}

#[cfg(feature = "fuzzing")]
pub(crate) trait MemoryStream: Read + Write + Send {}
#[cfg(feature = "fuzzing")]
impl<T: Read + Write + Send> MemoryStream for T {}

impl Read for VncTransport {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        match self {
            Self::Tcp(stream) => stream.read(buf),
            Self::Tls(stream) => stream.read(buf),
            #[cfg(feature = "ssh-tunnel")]
            Self::Ssh(tunnel) => tunnel.read(buf),
            #[cfg(feature = "fuzzing")]
            Self::Memory(stream) => stream.read(buf),
        }
    }
}

impl Write for VncTransport {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        match self {
            Self::Tcp(stream) => stream.write(buf),
            Self::Tls(stream) => stream.write(buf),
            #[cfg(feature = "ssh-tunnel")]
            Self::Ssh(tunnel) => tunnel.write(buf),
            #[cfg(feature = "fuzzing")]
            Self::Memory(stream) => stream.write(buf),
        }
    }

    fn flush(&mut self) -> std::io::Result<()> {
        match self {
            Self::Tcp(stream) => stream.flush(),
            Self::Tls(stream) => stream.flush(),
            #[cfg(feature = "ssh-tunnel")]
            Self::Ssh(tunnel) => tunnel.flush(),
            #[cfg(feature = "fuzzing")]
            Self::Memory(stream) => stream.flush(),
        }
    }
}

pub(crate) fn open_transport(
    endpoint: &VncEndpoint,
    ssh_tunnel: Option<&crate::protocol::SshTunnelOptions>,
) -> Result<VncTransport> {
    if let Some(ssh) = ssh_tunnel {
        #[cfg(feature = "ssh-tunnel")]
        {
            let config = SshTunnelConfig {
                host: ssh.host.clone(),
                port: ssh.port,
                username: ssh.username.clone(),
                password: ssh.password.clone(),
                private_key_path: ssh.private_key_path.clone(),
                host_key_fingerprint: ssh.host_key_fingerprint.clone(),
                remote_host: ssh
                    .remote_host
                    .clone()
                    .unwrap_or_else(|| endpoint.host.clone()),
                remote_port: ssh.remote_port.unwrap_or(endpoint.port),
            };
            let tunnel = SshTunnel::connect(&config)?;
            return Ok(VncTransport::Ssh(tunnel));
        }
        #[cfg(not(feature = "ssh-tunnel"))]
        {
            let _ = ssh;
            return Err(LuminaError::Other("SSH tunnel support not compiled".into()));
        }
    }

    let host = endpoint.host.trim_start_matches('[').trim_end_matches(']');
    let addresses: Vec<_> = (host, endpoint.port).to_socket_addrs()?.take(8).collect();
    let deadline = Instant::now() + Duration::from_secs(10);
    let mut last_error = LuminaError::Transport("VNC host did not resolve to an address".into());
    let mut connected = None;
    for (index, address) in addresses.iter().enumerate() {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            break;
        }
        let attempt_budget = remaining / (addresses.len() - index) as u32;
        match TcpStream::connect_timeout(address, attempt_budget) {
            Ok(stream) => {
                connected = Some(stream);
                break;
            }
            Err(error) => last_error = LuminaError::Transport(error.to_string()),
        }
    }
    let stream = connected.ok_or(last_error)?;
    stream
        .set_read_timeout(Some(Duration::from_secs(30)))
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    stream
        .set_write_timeout(Some(Duration::from_secs(10)))
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    stream
        .set_nodelay(true)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    Ok(VncTransport::Tcp(stream))
}
