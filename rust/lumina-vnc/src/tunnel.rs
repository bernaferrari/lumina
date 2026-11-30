use std::fs::File;
use std::io::{BufRead, BufReader, ErrorKind, Read, Write};
use std::net::{TcpListener, TcpStream, ToSocketAddrs};
use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use base64::{Engine as _, engine::general_purpose::STANDARD_NO_PAD};
use lumina_core::error::{LuminaError, Result};

#[derive(Debug, Clone)]
pub struct SshTunnelConfig {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: Option<String>,
    pub private_key_path: Option<String>,
    pub host_key_fingerprint: Option<String>,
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
            self.host_key_fingerprint.as_deref(),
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
    host_key_fingerprint: Option<&str>,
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

    verify_host_key(&session, host, port, host_key_fingerprint)?;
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

fn verify_host_key(
    session: &ssh2::Session,
    host: &str,
    port: u16,
    pinned: Option<&str>,
) -> Result<()> {
    let (key, _) = session
        .host_key()
        .ok_or_else(|| LuminaError::Config("The SSH server did not provide a host key".into()))?;
    let path = std::env::var_os("LUMINA_SSH_KNOWN_HOSTS")
        .filter(|path| !path.is_empty())
        .map(std::path::PathBuf::from)
        .or_else(|| {
            if cfg!(any(target_os = "android", target_os = "ios")) {
                None
            } else {
                std::env::home_dir().map(|home| home.join(".ssh/known_hosts"))
            }
        });
    verify_presented_host_key(session, host, port, key, pinned, path.as_deref())
}

fn verify_presented_host_key(
    session: &ssh2::Session,
    host: &str,
    port: u16,
    key: &[u8],
    pinned: Option<&str>,
    path: Option<&Path>,
) -> Result<()> {
    let fingerprint = host_key_fingerprint(key);
    let pinned = pinned.map(str::trim).filter(|pin| !pin.is_empty());
    if let Some(pin) = pinned
        && pin != fingerprint
    {
        return Err(LuminaError::Config(format!(
            "SSH host key changed. The server reports {fingerprint}. Verify the new fingerprint before updating this computer's SSH settings."
        )));
    }
    let untrusted = || {
        LuminaError::Config(format!(
            "SSH host key needs verification. The server reports {fingerprint}. Verify it with the server administrator and save it in this computer's SSH settings."
        ))
    };
    let Some(path) = path else {
        return if pinned.is_some() {
            Ok(())
        } else {
            Err(untrusted())
        };
    };
    let file = match File::open(path) {
        Ok(file) => file,
        Err(error) if error.kind() == ErrorKind::NotFound => {
            return if pinned.is_some() {
                Ok(())
            } else {
                Err(untrusted())
            };
        }
        Err(error) => {
            return Err(LuminaError::Config(format!(
                "Could not read SSH known_hosts at {}: {error}",
                path.display()
            )));
        }
    };
    let name = if port == 22 {
        host.to_owned()
    } else {
        format!("[{host}]:{port}")
    };
    let result = check_known_hosts(session, BufReader::new(file), &name, key, pinned.is_some())?;
    match result {
        ssh2::CheckResult::Match => Ok(()),
        ssh2::CheckResult::NotFound => Err(untrusted()),
        ssh2::CheckResult::Mismatch => Err(LuminaError::Config(format!(
            "SSH host key for {name} does not match {}. The server reports {fingerprint}. Verify the new key before updating the trusted entry.",
            path.display()
        ))),
        ssh2::CheckResult::Failure => Err(LuminaError::Config(
            "Could not verify the SSH host key".into(),
        )),
    }
}

fn host_key_fingerprint(key: &[u8]) -> String {
    let digest = ring::digest::digest(&ring::digest::SHA256, key);
    format!("SHA256:{}", STANDARD_NO_PAD.encode(digest))
}

fn check_known_hosts(
    session: &ssh2::Session,
    file: impl BufRead,
    name: &str,
    key: &[u8],
    pin_matches: bool,
) -> Result<ssh2::CheckResult> {
    let file_error = |error: &dyn std::fmt::Display| {
        LuminaError::Config(format!("Could not read SSH known_hosts: {error}"))
    };
    let mut hosts = session.known_hosts().map_err(|error| {
        LuminaError::Config(format!(
            "Could not initialize SSH host verification: {error}"
        ))
    })?;
    let encoded_key = STANDARD_NO_PAD.encode(key);
    for line in file.lines() {
        let line = line.map_err(|error| file_error(&error))?;
        let mut fields = line.split_ascii_whitespace();
        match fields.next() {
            Some("@revoked") => {
                // Never accept a key listed as revoked, even when the profile pins it.
                if fields
                    .nth(2)
                    .is_some_and(|key| key.trim_end_matches('=') == encoded_key)
                {
                    return Err(LuminaError::Config(
                        "The SSH server's host key is revoked.".into(),
                    ));
                }
            }
            // libssh2 verifies direct keys. CA entries cannot establish trust here.
            Some(marker) if marker.starts_with('@') => {}
            Some(_) if !pin_matches => hosts
                .read_str(&line, ssh2::KnownHostFileKind::OpenSSH)
                .map_err(|error| file_error(&error))?,
            _ => {}
        }
    }
    Ok(if pin_matches {
        ssh2::CheckResult::Match
    } else {
        hosts.check(name, key)
    })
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

const MAX_FORWARD_CONNECTIONS: usize = 64;
const OPEN_CHANNEL_TIMEOUT: Duration = Duration::from_secs(15);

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
        self.stop.store(true, Ordering::Release);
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

struct ActiveGuard {
    active: Arc<AtomicUsize>,
}

impl ActiveGuard {
    fn try_new(active: &Arc<AtomicUsize>) -> Option<Self> {
        active
            .try_update(Ordering::AcqRel, Ordering::Acquire, |count| {
                (count < MAX_FORWARD_CONNECTIONS).then_some(count + 1)
            })
            .ok()
            .map(|_| Self {
                active: Arc::clone(active),
            })
    }
}

impl Drop for ActiveGuard {
    fn drop(&mut self) {
        self.active.fetch_sub(1, Ordering::AcqRel);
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
    let active = Arc::new(AtomicUsize::new(0));
    while !stop.load(Ordering::Acquire) {
        match listener.accept() {
            Ok((tcp, peer)) => {
                tracing::debug!("SSH forward: accepted connection from {peer}");
                let Some(active_guard) = ActiveGuard::try_new(&active) else {
                    tracing::warn!(
                        "SSH forward: connection limit {MAX_FORWARD_CONNECTIONS} reached; dropping {peer}"
                    );
                    drop(tcp);
                    continue;
                };
                let session = Arc::clone(&session);
                let host = host.clone();
                let stop_connection = Arc::clone(&stop);
                if thread::Builder::new()
                    .name("lumina-ssh-conn".into())
                    .spawn(move || {
                        let _active_guard = active_guard;
                        if let Err(error) =
                            forward_connection(session, &host, port, tcp, stop_connection)
                        {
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
                if !stop.load(Ordering::Acquire) {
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
    stop: Arc<AtomicBool>,
) -> std::io::Result<()> {
    tcp.set_nonblocking(true)?;
    let channel = open_channel(&session, host, port, &stop)?;

    let done = Arc::new(AtomicBool::new(false));

    // remote -> local: channel reads, tcp writes
    let tcp_write = tcp.try_clone()?;
    let chan_read = channel.clone();
    let done_remote = Arc::clone(&done);
    let stop_remote = Arc::clone(&stop);
    let remote_to_local = thread::Builder::new()
        .name("lumina-ssh-r2l".into())
        .spawn(move || {
            pipe(
                Box::new(chan_read),
                Box::new(tcp_write),
                done_remote,
                stop_remote,
            )
        })
        .ok();

    // local -> remote: tcp reads, channel writes
    pipe(
        Box::new(tcp),
        Box::new(channel),
        Arc::clone(&done),
        Arc::clone(&stop),
    );

    if let Some(handle) = remote_to_local {
        let _ = handle.join();
    }
    Ok(())
}

/// Open a direct-tcpip channel, retrying while the non-blocking session reports
/// `WouldBlock` (channel setup itself can need a few transport round-trips).
fn open_channel(
    session: &ssh2::Session,
    host: &str,
    port: u16,
    stop: &AtomicBool,
) -> std::io::Result<ssh2::Channel> {
    let deadline = Instant::now() + OPEN_CHANNEL_TIMEOUT;
    loop {
        if stop.load(Ordering::Acquire) {
            return Err(std::io::Error::new(
                ErrorKind::Interrupted,
                "SSH forward stopped",
            ));
        }
        if Instant::now() >= deadline {
            return Err(std::io::Error::new(
                ErrorKind::TimedOut,
                "SSH channel open timed out",
            ));
        }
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
    stop: Arc<AtomicBool>,
) {
    let mut buf = [0u8; 16 * 1024];
    let mut pending: Vec<u8> = Vec::new();

    'pump: while !done.load(Ordering::Acquire) && !stop.load(Ordering::Acquire) {
        let mut made_progress = false;

        // Drain previously buffered bytes before pulling more.
        while !pending.is_empty() {
            match writer.write(&pending) {
                Ok(0) => break 'pump,
                Ok(n) => {
                    made_progress = true;
                    pending.drain(..n);
                }
                Err(error) if error.kind() == ErrorKind::WouldBlock => break,
                Err(_) => break 'pump,
            }
        }

        if pending.len() < buf.len() {
            match reader.read(&mut buf) {
                Ok(0) => break 'pump,
                Ok(n) => {
                    made_progress = true;
                    pending.extend_from_slice(&buf[..n]);
                }
                Err(error) if error.kind() == ErrorKind::WouldBlock => {}
                Err(_) => break 'pump,
            }
        }

        if !made_progress {
            // A stalled writer with buffered bytes must still yield the CPU.
            thread::sleep(Duration::from_millis(2));
        }
    }

    done.store(true, Ordering::Release);
    let _ = writer.flush();
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    // An SSH Ed25519 public-key blob in wire format.
    fn test_key() -> Vec<u8> {
        let mut key = b"\0\0\0\x0bssh-ed25519\0\0\0\x20".to_vec();
        key.extend_from_slice(&[7; 32]);
        key
    }

    #[test]
    fn mobile_profile_requires_an_exact_pin_without_a_trust_file() {
        let session = ssh2::Session::new().unwrap();
        let key = test_key();
        let fingerprint = host_key_fingerprint(&key);
        assert_eq!(
            fingerprint,
            "SHA256:gNSIRW+2Iyiuvsdp/bgjy38bvWHw6wQm3tuoXrl3WjQ"
        );
        let verify =
            |pin| verify_presented_host_key(&session, "desktop.local", 22, &key, pin, None);
        assert!(verify(None).unwrap_err().to_string().contains(&fingerprint));
        assert!(verify(Some(&fingerprint)).is_ok());
        assert!(
            verify(Some("SHA256:other"))
                .unwrap_err()
                .to_string()
                .contains("host key changed")
        );
    }

    #[test]
    fn marked_desktop_entries_preserve_direct_trust_and_revocation() {
        let session = ssh2::Session::new().unwrap();
        let key = test_key();
        let encoded = STANDARD_NO_PAD.encode(&key);
        let direct = format!(
            "@cert-authority *.local ssh-ed25519 {encoded}\n[desktop.local]:2222 ssh-ed25519 {encoded}\n"
        );
        let verify = |entries: &str, pin_matches| {
            check_known_hosts(
                &session,
                Cursor::new(entries),
                "[desktop.local]:2222",
                &key,
                pin_matches,
            )
        };
        assert!(matches!(
            verify(&direct, false).unwrap(),
            ssh2::CheckResult::Match
        ));
        let revoked = format!("{direct}@revoked * ssh-ed25519 {encoded}\n");
        for pin_matches in [false, true] {
            assert!(
                verify(&revoked, pin_matches)
                    .unwrap_err()
                    .to_string()
                    .contains("revoked")
            );
        }
    }

    struct OneShotWouldBlockReader {
        data: Option<&'static [u8]>,
    }

    impl Read for OneShotWouldBlockReader {
        fn read(&mut self, bytes: &mut [u8]) -> std::io::Result<usize> {
            if let Some(data) = self.data.take() {
                bytes[..data.len()].copy_from_slice(data);
                Ok(data.len())
            } else {
                Err(std::io::Error::new(ErrorKind::WouldBlock, "stalled reader"))
            }
        }
    }

    struct StalledWriter {
        attempts: Arc<AtomicUsize>,
    }

    impl Write for StalledWriter {
        fn write(&mut self, _bytes: &[u8]) -> std::io::Result<usize> {
            self.attempts.fetch_add(1, Ordering::Relaxed);
            Err(std::io::Error::new(ErrorKind::WouldBlock, "stalled writer"))
        }

        fn flush(&mut self) -> std::io::Result<()> {
            Ok(())
        }
    }

    #[test]
    fn pipe_stops_promptly_when_stop_is_set_even_with_stalled_writer() {
        let done = Arc::new(AtomicBool::new(false));
        let stop = Arc::new(AtomicBool::new(false));
        let attempts = Arc::new(AtomicUsize::new(0));
        let pipe_done = Arc::clone(&done);
        let pipe_stop = Arc::clone(&stop);
        let pipe_attempts = Arc::clone(&attempts);
        let handle = thread::spawn(move || {
            pipe(
                Box::new(OneShotWouldBlockReader {
                    data: Some(b"test"),
                }),
                Box::new(StalledWriter {
                    attempts: pipe_attempts,
                }),
                pipe_done,
                pipe_stop,
            )
        });
        thread::sleep(Duration::from_millis(20));
        stop.store(true, Ordering::Release);
        let started = Instant::now();
        handle.join().expect("pipe exits instead of deadlocking");
        assert!(started.elapsed() < Duration::from_secs(1));
        assert!(done.load(Ordering::Acquire));
        assert!(attempts.load(Ordering::Relaxed) < 200);
    }
}
