use std::fs::File;
use std::io::{BufRead, BufReader, ErrorKind, Read, Write};
use std::net::{TcpListener, TcpStream, ToSocketAddrs};
use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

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

impl SshTunnelConfig {
    fn connect_session(&self) -> Result<ssh2::Session> {
        connect_session(
            &self.host,
            self.port,
            &self.username,
            self.password.as_deref(),
            self.private_key_path.as_deref(),
        )
    }
}

/// Verify the server's host key before authenticating the client.
pub(crate) fn connect_session(
    host: &str,
    port: u16,
    username: &str,
    password: Option<&str>,
    private_key_path: Option<&str>,
) -> Result<ssh2::Session> {
    let host = host
        .strip_prefix('[')
        .and_then(|host| host.strip_suffix(']'))
        .unwrap_or(host);
    let tcp = connect_tcp(host, port)?;
    let mut session = ssh2::Session::new()
        .map_err(|error| LuminaError::Transport(format!("SSH session init failed: {error}")))?;
    session.set_tcp_stream(tcp);
    session.set_timeout(15_000);
    session
        .handshake()
        .map_err(|error| LuminaError::Transport(format!("SSH handshake failed: {error}")))?;

    verify_host_key(&session, host, port)?;
    authenticate(&session, username, password, private_key_path)?;

    if !session.authenticated() {
        return Err(LuminaError::Other("SSH authentication failed".into()));
    }
    session.set_timeout(0);
    Ok(session)
}

fn connect_tcp(host: &str, port: u16) -> Result<TcpStream> {
    let transport = |error| LuminaError::Transport(format!("SSH connect failed: {error}"));
    let addresses = (host, port).to_socket_addrs().map_err(transport)?;
    let deadline = Instant::now() + Duration::from_secs(15);
    let mut failure = LuminaError::Transport("SSH host did not resolve to an address".into());
    for address in addresses {
        let Some(remaining) = deadline.checked_duration_since(Instant::now()) else {
            break;
        };
        match TcpStream::connect_timeout(&address, remaining) {
            Ok(tcp) => return Ok(tcp),
            Err(error) => failure = transport(error),
        }
    }
    Err(failure)
}

fn verify_host_key(session: &ssh2::Session, host: &str, port: u16) -> Result<()> {
    let path = std::env::var_os("LUMINA_SSH_KNOWN_HOSTS")
        .filter(|path| !path.is_empty())
        .map(std::path::PathBuf::from)
        .or_else(|| std::env::home_dir().map(|home| home.join(".ssh/known_hosts")))
        .ok_or_else(|| LuminaError::Config("No SSH known_hosts file is configured".into()))?;
    let (key, _) = session
        .host_key()
        .ok_or_else(|| LuminaError::Config("The SSH server did not provide a host key".into()))?;
    let name = if port == 22 {
        host.to_owned()
    } else {
        format!("[{host}]:{port}")
    };
    let file_error = |error: &dyn std::fmt::Display| {
        LuminaError::Config(format!(
            "Could not read SSH known_hosts at {}: {error}",
            path.display()
        ))
    };
    let file = File::open(&path).map_err(|error| file_error(&error))?;
    let mut hosts = session.known_hosts().map_err(|error| {
        LuminaError::Config(format!(
            "Could not initialize SSH host verification: {error}"
        ))
    })?;
    for line in BufReader::new(file).lines() {
        let line = line.map_err(|error| file_error(&error))?;
        // libssh2 only parses direct host entries and can silently ignore markers.
        if line.trim_start().starts_with('@') {
            return Err(file_error(&"use a file containing direct host-key entries"));
        }
        hosts
            .read_str(&line, ssh2::KnownHostFileKind::OpenSSH)
            .map_err(|error| file_error(&error))?;
    }
    match hosts.check(&name, key) {
        ssh2::CheckResult::Match => Ok(()),
        ssh2::CheckResult::NotFound => Err(LuminaError::Config(format!(
            "SSH host key for {host}:{port} is unknown. Verify it and add it to {}.",
            path.display()
        ))),
        ssh2::CheckResult::Mismatch => Err(LuminaError::Config(format!(
            "SSH host key for {host}:{port} does not match {}.",
            path.display()
        ))),
        ssh2::CheckResult::Failure => Err(LuminaError::Config(
            "Could not verify the SSH host key".into(),
        )),
    }
}

fn authenticate(
    session: &ssh2::Session,
    username: &str,
    password: Option<&str>,
    private_key_path: Option<&str>,
) -> Result<()> {
    if let Some(path) = private_key_path {
        session
            .userauth_pubkey_file(username, None, Path::new(path), password)
            .map_err(|error| LuminaError::Transport(format!("SSH key auth failed: {error}")))?;
    } else if let Some(password) = password {
        session
            .userauth_password(username, password)
            .map_err(|error| {
                LuminaError::Transport(format!("SSH password auth failed: {error}"))
            })?;
    } else {
        return Err(LuminaError::Other(
            "SSH requires a password or private key".into(),
        ));
    }
    Ok(())
}

pub struct SshTunnel {
    _session: ssh2::Session,
    _channel: ssh2::Channel,
    stream: ssh2::Stream,
}

impl SshTunnel {
    pub fn connect(config: &SshTunnelConfig) -> Result<Self> {
        let session = config.connect_session()?;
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

    /// The tunnel's session, whose timeout bounds how long a read waits.
    pub(crate) fn session(&self) -> ssh2::Session {
        self._session.clone()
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

/// A background local TCP forward over SSH — equivalent to `ssh -L`.
///
/// Binds `127.0.0.1:local_port` and, for every accepted connection, opens a
/// `direct-tcpip` channel to `config.remote_host:config.remote_port` and pumps
/// bytes both ways. Dropping the handle stops accepting new connections;
/// in-flight connections drain until their peers close.
///
/// The underlying SSH session runs in **non-blocking** mode: libssh2 serializes
/// all calls for one session behind a mutex, so blocking reads would stall the
/// opposite direction. Non-blocking reads/writes return `WouldBlock` and we
/// poll briefly instead, which keeps a VNC/RDP handshake from deadlocking.
pub struct SshPortForward {
    local_port: u16,
    stop: Arc<AtomicBool>,
    join: Option<JoinHandle<()>>,
}

impl SshPortForward {
    /// Start forwarding `127.0.0.1:local_port` to the configured remote target.
    ///
    /// `local_port = 0` lets the OS pick a free port; read it back with
    /// [`SshPortForward::local_port`].
    pub fn open(config: &SshTunnelConfig, local_port: u16) -> Result<Self> {
        if config.remote_host.is_empty() {
            return Err(LuminaError::Other(
                "SSH local forward requires a target (remote) host".into(),
            ));
        }

        let listener = TcpListener::bind(("127.0.0.1", local_port)).map_err(|error| {
            LuminaError::Transport(format!(
                "SSH forward: bind 127.0.0.1:{local_port} failed: {error}"
            ))
        })?;
        let actual_port = listener
            .local_addr()
            .map(|addr| addr.port())
            .map_err(|error| LuminaError::Transport(format!("SSH forward: local addr: {error}")))?;
        listener.set_nonblocking(true).map_err(|error| {
            LuminaError::Transport(format!("SSH forward: non-blocking: {error}"))
        })?;

        let session = config.connect_session()?;
        // Non-blocking so neither pump direction can monopolize the session mutex.
        session.set_blocking(false);
        let session = Arc::new(session);

        let stop = Arc::new(AtomicBool::new(false));
        let stop_loop = Arc::clone(&stop);
        let host = config.remote_host.clone();
        let port = config.remote_port;
        let join = thread::Builder::new()
            .name("lumina-ssh-forward".into())
            .spawn(move || accept_loop(listener, session, host, port, stop_loop))
            .map_err(|error| {
                LuminaError::Transport(format!("SSH forward: spawn accept thread: {error}"))
            })?;

        tracing::info!(
            "SSH local forward 127.0.0.1:{actual_port} -> {}:{port} via {}",
            config.remote_host,
            config.host
        );
        Ok(Self {
            local_port: actual_port,
            stop,
            join: Some(join),
        })
    }

    /// The locally bound port (useful when `open` was given port `0`).
    pub fn local_port(&self) -> u16 {
        self.local_port
    }

    /// Explicitly stop the forwarder and wait for the accept thread to exit.
    pub fn close(mut self) {
        self.shutdown();
    }

    fn shutdown(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(handle) = self.join.take() {
            let _ = handle.join();
        }
    }
}

impl Drop for SshPortForward {
    fn drop(&mut self) {
        self.shutdown();
    }
}

/// Accept loop: runs on a dedicated thread, one connection thread per peer.
fn accept_loop(
    listener: TcpListener,
    session: Arc<ssh2::Session>,
    host: String,
    port: u16,
    stop: Arc<AtomicBool>,
) {
    while !stop.load(Ordering::Relaxed) {
        match listener.accept() {
            Ok((tcp, peer)) => {
                tracing::debug!("SSH forward: accepted connection from {peer}");
                let session = Arc::clone(&session);
                let host = host.clone();
                if thread::Builder::new()
                    .name("lumina-ssh-conn".into())
                    .spawn(move || {
                        if let Err(error) = forward_connection(session, &host, port, tcp) {
                            tracing::debug!("SSH forward connection ended: {error}");
                        }
                    })
                    .is_err()
                {
                    tracing::warn!("SSH forward: failed to spawn connection thread");
                }
            }
            Err(error) if error.kind() == ErrorKind::WouldBlock => {
                thread::sleep(Duration::from_millis(50));
            }
            Err(error) => {
                if !stop.load(Ordering::Relaxed) {
                    tracing::warn!("SSH forward accept error: {error}");
                    thread::sleep(Duration::from_millis(100));
                }
            }
        }
    }
}

/// Open a `direct-tcpip` channel to the target and pump bytes both directions
/// until either peer closes.
fn forward_connection(
    session: Arc<ssh2::Session>,
    host: &str,
    port: u16,
    tcp: TcpStream,
) -> std::io::Result<()> {
    tcp.set_nonblocking(true)?;
    let channel = open_channel(&session, host, port)?;

    let done = Arc::new(AtomicBool::new(false));

    // remote -> local: channel reads, tcp writes
    let tcp_write = tcp.try_clone()?;
    let chan_read = channel.clone();
    let done_remote = Arc::clone(&done);
    let remote_to_local = thread::Builder::new()
        .name("lumina-ssh-r2l".into())
        .spawn(move || pipe(Box::new(chan_read), Box::new(tcp_write), done_remote))
        .ok();

    // local -> remote: tcp reads, channel writes
    pipe(Box::new(tcp), Box::new(channel), Arc::clone(&done));

    if let Some(handle) = remote_to_local {
        let _ = handle.join();
    }
    Ok(())
}

/// Open a direct-tcpip channel, retrying while the non-blocking session reports
/// `WouldBlock` (channel setup itself can need a few transport round-trips).
fn open_channel(session: &ssh2::Session, host: &str, port: u16) -> std::io::Result<ssh2::Channel> {
    loop {
        match session.channel_direct_tcpip(host, port, None) {
            Ok(channel) => return Ok(channel),
            Err(error) => {
                let io_error = std::io::Error::from(error);
                if io_error.kind() == ErrorKind::WouldBlock {
                    thread::sleep(Duration::from_millis(5));
                    continue;
                }
                return Err(io_error);
            }
        }
    }
}

/// Copy bytes from `reader` to `writer` in non-blocking mode until either side
/// hits EOF/error, then signal `done` so the paired pump also stops.
///
/// Both pumps for a connection share the `done` flag: when one direction ends
/// (peer closed or transport error), the other direction is torn down promptly
/// on its next poll rather than waiting for its own EOF.
fn pipe(
    mut reader: Box<dyn Read + Send>,
    mut writer: Box<dyn Write + Send>,
    done: Arc<AtomicBool>,
) {
    let mut buf = [0u8; 16 * 1024];
    let mut pending: Vec<u8> = Vec::new();

    while !done.load(Ordering::Relaxed) {
        // Drain previously buffered bytes before pulling more.
        while !pending.is_empty() {
            match writer.write(&pending) {
                Ok(0) => {
                    done.store(true, Ordering::Relaxed);
                    return;
                }
                Ok(n) => {
                    pending.drain(..n);
                }
                Err(error) if error.kind() == ErrorKind::WouldBlock => break,
                Err(_) => {
                    done.store(true, Ordering::Relaxed);
                    return;
                }
            }
        }

        if pending.len() < buf.len() {
            match reader.read(&mut buf) {
                Ok(0) => {
                    done.store(true, Ordering::Relaxed);
                    return;
                }
                Ok(n) => pending.extend_from_slice(&buf[..n]),
                Err(error) if error.kind() == ErrorKind::WouldBlock => {}
                Err(_) => {
                    done.store(true, Ordering::Relaxed);
                    return;
                }
            }
        }

        if pending.is_empty() {
            // Nothing buffered and nothing to read right now — back off briefly.
            thread::sleep(Duration::from_millis(2));
        }
    }

    let _ = writer.flush();
}
