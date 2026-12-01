//! Open a Gliff stdio channel only after verifying the SSH host key.
use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::time::{Duration, Instant};

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("SSH network error: {0}")]
    Network(#[from] std::io::Error),
    #[error("SSH error: {0}")]
    Ssh(#[from] ssh2::Error),
    #[error("SSH server did not present a SHA-256 host key")]
    MissingHostKey,
    #[error("SSH host key does not match the verified fingerprint")]
    HostKeyMismatch,
    #[error("SSH authentication failed")]
    Authentication,
    #[error("SSH server presented an unsupported host-key type")]
    UnsupportedHostKey,
}

/// The caller must obtain and verify this fingerprint independently, then
/// persist it for this host. Passwords are never included in error messages.
pub struct Config<'a> {
    pub host: &'a str,
    pub port: u16,
    pub username: &'a str,
    pub password: &'a str,
    pub host_key_sha256: [u8; 32],
    pub host_key_algorithm: HostKeyAlgorithm,
    pub software_capture: bool,
}

fn server_command(software_capture: bool) -> &'static str {
    if software_capture {
        "gliff-server --stdio --capture shm --video cpu"
    } else {
        "gliff-server --stdio"
    }
}

/// The key type belongs with its fingerprint: SSH may otherwise negotiate a
/// different host key than the one the user checked.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HostKeyAlgorithm {
    Ed25519,
    Rsa,
    EcdsaP256,
    EcdsaP384,
    EcdsaP521,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct HostKey {
    pub algorithm: HostKeyAlgorithm,
    pub sha256: [u8; 32],
}

fn open_socket(host: &str, port: u16) -> Result<TcpStream, Error> {
    let addresses: Vec<_> = (host, port).to_socket_addrs()?.collect();
    let deadline = Instant::now() + Duration::from_secs(10);
    let mut last_error = None;
    for address in addresses {
        let Some(remaining) = deadline.checked_duration_since(Instant::now()) else {
            break;
        };
        match TcpStream::connect_timeout(&address, remaining.min(Duration::from_secs(5))) {
            Ok(socket) => return Ok(socket),
            Err(error) => last_error = Some(error),
        }
    }
    Err(last_error
        .unwrap_or_else(|| {
            std::io::Error::new(std::io::ErrorKind::TimedOut, "SSH connect timed out")
        })
        .into())
}

/// Observe the host key without sending credentials. The application must
/// confirm it with the user and pass it to `Channel::connect`, which checks
/// the key again on the authenticated connection.
pub fn probe(host: &str, port: u16) -> Result<HostKey, Error> {
    let mut session = ssh2::Session::new()?;
    session.method_pref(
        ssh2::MethodType::HostKey,
        "ssh-ed25519,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256,ssh-rsa",
    )?;
    session.set_tcp_stream(open_socket(host, port)?);
    session.set_timeout(15_000);
    session.handshake()?;
    let (_, kind) = session.host_key().ok_or(Error::MissingHostKey)?;
    let algorithm = match kind {
        ssh2::HostKeyType::Ed25519 => HostKeyAlgorithm::Ed25519,
        ssh2::HostKeyType::Rsa => HostKeyAlgorithm::Rsa,
        ssh2::HostKeyType::Ecdsa256 => HostKeyAlgorithm::EcdsaP256,
        ssh2::HostKeyType::Ecdsa384 => HostKeyAlgorithm::EcdsaP384,
        ssh2::HostKeyType::Ecdsa521 => HostKeyAlgorithm::EcdsaP521,
        _ => return Err(Error::UnsupportedHostKey),
    };
    let sha256 = session
        .host_key_hash(ssh2::HashType::Sha256)
        .ok_or(Error::MissingHostKey)?
        .try_into()
        .map_err(|_| Error::MissingHostKey)?;
    Ok(HostKey { algorithm, sha256 })
}

impl HostKeyAlgorithm {
    fn preference(self) -> &'static str {
        match self {
            Self::Ed25519 => "ssh-ed25519",
            Self::Rsa => "rsa-sha2-512,rsa-sha2-256,ssh-rsa",
            Self::EcdsaP256 => "ecdsa-sha2-nistp256",
            Self::EcdsaP384 => "ecdsa-sha2-nistp384",
            Self::EcdsaP521 => "ecdsa-sha2-nistp521",
        }
    }
}

pub struct Channel {
    channel: ssh2::Channel,
    session: ssh2::Session,
}

impl Channel {
    pub fn connect(config: &Config<'_>) -> Result<Self, Error> {
        let socket = open_socket(config.host, config.port)?;
        let mut session = ssh2::Session::new()?;
        session.method_pref(
            ssh2::MethodType::HostKey,
            config.host_key_algorithm.preference(),
        )?;
        session.set_tcp_stream(socket);
        session.set_timeout(15_000);
        session.handshake()?;
        let fingerprint = session
            .host_key_hash(ssh2::HashType::Sha256)
            .ok_or(Error::MissingHostKey)?;
        if fingerprint != config.host_key_sha256 {
            return Err(Error::HostKeyMismatch);
        }
        session
            .userauth_password(config.username, config.password)
            .map_err(|_| Error::Authentication)?;
        if !session.authenticated() {
            return Err(Error::Authentication);
        }
        let mut channel = session.channel_session()?;
        // The binary protocol is stdout; server diagnostics must neither
        // corrupt it nor fill an unread SSH stderr window.
        channel.handle_extended_data(ssh2::ExtendedData::Ignore)?;
        channel.exec(server_command(config.software_capture))?;
        Ok(Self { channel, session })
    }

    /// Nonblocking operation lets one worker move bytes in both directions
    /// without an idle read holding libssh2's session lock.
    pub fn set_nonblocking(&self) {
        self.session.set_blocking(false);
    }
}
impl Read for Channel {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        self.channel.read(buf)
    }
}
impl Write for Channel {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        self.channel.write(buf)
    }
    fn flush(&mut self) -> std::io::Result<()> {
        self.channel.flush()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;

    #[test]
    fn server_command_selects_opt_in_software_capture() {
        assert_eq!(server_command(false), "gliff-server --stdio");
        assert_eq!(
            server_command(true),
            "gliff-server --stdio --capture shm --video cpu"
        );
    }

    #[test]
    fn host_key_algorithm_preferences_match_openssh_names() {
        assert_eq!(HostKeyAlgorithm::Ed25519.preference(), "ssh-ed25519");
        assert_eq!(
            HostKeyAlgorithm::Rsa.preference(),
            "rsa-sha2-512,rsa-sha2-256,ssh-rsa"
        );
        assert_eq!(
            HostKeyAlgorithm::EcdsaP256.preference(),
            "ecdsa-sha2-nistp256"
        );
        assert_eq!(
            HostKeyAlgorithm::EcdsaP384.preference(),
            "ecdsa-sha2-nistp384"
        );
        assert_eq!(
            HostKeyAlgorithm::EcdsaP521.preference(),
            "ecdsa-sha2-nistp521"
        );
    }

    #[test]
    fn error_variants_format_safely() {
        assert!(Error::MissingHostKey.to_string().contains("SHA-256"));
        assert!(Error::HostKeyMismatch.to_string().contains("fingerprint"));
        assert!(Error::Authentication.to_string().contains("authentication"));
        assert!(
            Error::UnsupportedHostKey
                .to_string()
                .contains("unsupported")
        );
    }

    #[test]
    fn probe_and_connect_reject_closed_loopback_port() {
        // Bind and drop an ephemeral port so connections are promptly refused.
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);

        assert!(matches!(probe("127.0.0.1", port), Err(Error::Network(_))));

        let secret = "super-secret-password-never-in-errors";
        let err = Channel::connect(&Config {
            host: "127.0.0.1",
            port,
            username: "tester",
            password: secret,
            host_key_sha256: [0xAB; 32],
            host_key_algorithm: HostKeyAlgorithm::Ed25519,
            software_capture: false,
        })
        .err()
        .expect("refused port must fail");
        assert!(matches!(err, Error::Network(_)));
        assert!(!err.to_string().contains(secret));
    }

    #[test]
    fn probe_and_connect_fail_on_non_ssh_peer_without_leaking_password() {
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = std::thread::spawn(move || {
            for _ in 0..2 {
                if let Ok((mut stream, _)) = listener.accept() {
                    let _ = stream.write_all(b"HTTP/1.1 400 Bad Request\r\n\r\n");
                }
            }
        });

        let probe_err = probe("127.0.0.1", port).unwrap_err();
        assert!(matches!(probe_err, Error::Ssh(_)), "{probe_err}");

        let secret = "top-secret-ssh-pw-991";
        let connect_err = Channel::connect(&Config {
            host: "127.0.0.1",
            port,
            username: "tester",
            password: secret,
            host_key_sha256: [0x11; 32],
            host_key_algorithm: HostKeyAlgorithm::Ed25519,
            software_capture: false,
        })
        .err()
        .expect("non-SSH banner must fail handshake");
        assert!(matches!(connect_err, Error::Ssh(_)), "{connect_err}");
        assert!(!connect_err.to_string().contains(secret));

        server.join().unwrap();
    }
}
