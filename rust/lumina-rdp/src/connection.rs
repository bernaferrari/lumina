//! RDP transport setup, TLS trust, CredSSP and cancellation before the session is live.
use std::io::{ErrorKind, Read, Write};
use std::net::{Shutdown, SocketAddr, TcpStream, ToSocketAddrs, UdpSocket};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, mpsc};
use std::time::{Duration, Instant};

use ironrdp::connector::{self, ClientConnector, ConnectionResult, Credentials};
use ironrdp::pdu::gcc::KeyboardType;
use ironrdp::pdu::rdp::capability_sets::MajorPlatformType;
use ironrdp::pdu::rdp::client_info::{CompressionType, PerformanceFlags, TimezoneInfo};
use ironrdp_blocking::Framed;
use ironrdp_dvc::DrdynvcClient;
use lumina_core::error::{LuminaError, Result};
use sspi::generator::NetworkRequest;
use sspi::network_client::{NetworkClient, NetworkProtocol};

use crate::channels::{RdpClipboardState, build_cliprdr, build_rdpdr};
use crate::display_control::{LuminaDisplayControl, RdpDisplayControlState};
use crate::tls::{self, TlsStream};

pub struct RdpConnectOptions {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: String,
    pub domain: Option<String>,
    pub width: u16,
    pub height: u16,
    /// Trust-on-first-use pin: when set, the server certificate's SHA-256
    /// fingerprint must match exactly or the TLS upgrade is refused.
    pub pinned_fingerprint: Option<String>,
}

pub(crate) fn connect_session(
    options: &RdpConnectOptions,
    clipboard: Arc<Mutex<RdpClipboardState>>,
    display_control: Arc<Mutex<RdpDisplayControlState>>,
    share_root: std::path::PathBuf,
    cancellation: &RdpConnectCancellation,
) -> Result<(ConnectionResult, UpgradedFramed, String)> {
    negotiate(
        options,
        clipboard,
        display_control,
        share_root,
        cancellation,
    )
    .map_err(
        |error| match error.downcast_ref::<tls::CertificateTrustError>() {
            Some(trust) => LuminaError::Config(trust.to_string()),
            None if error.chain().any(rdp_credentials_rejected) => {
                LuminaError::Auth("RDP credentials were rejected".into())
            }
            None => LuminaError::Other(error.to_string()),
        },
    )
}

fn build_config(options: &RdpConnectOptions) -> Result<connector::Config> {
    Ok(connector::Config {
        credentials: Credentials::UsernamePassword {
            username: options.username.clone(),
            password: options.password.clone(),
        },
        domain: options.domain.clone(),
        enable_tls: false,
        enable_credssp: true,
        keyboard_type: KeyboardType::IbmEnhanced,
        keyboard_subtype: 0,
        keyboard_layout: 0,
        keyboard_functional_keys_count: 12,
        ime_file_name: String::new(),
        dig_product_id: String::new(),
        desktop_size: connector::DesktopSize {
            width: options.width,
            height: options.height,
        },
        bitmap: None,
        client_build: 0,
        client_name: "Lumina".to_owned(),
        client_dir: "C:\\Windows\\System32\\mstscax.dll".to_owned(),
        #[cfg(windows)]
        platform: MajorPlatformType::WINDOWS,
        #[cfg(target_os = "macos")]
        platform: MajorPlatformType::MACINTOSH,
        #[cfg(target_os = "linux")]
        platform: MajorPlatformType::UNIX,
        #[cfg(not(any(windows, target_os = "macos", target_os = "linux")))]
        platform: MajorPlatformType::UNIX,
        enable_server_pointer: false,
        request_data: None,
        autologon: false,
        enable_audio_playback: false,
        compression_type: Some(CompressionType::Rdp61),
        pointer_software_rendering: true,
        multitransport_flags: None,
        performance_flags: PerformanceFlags::default(),
        desktop_scale_factor: 0,
        hardware_id: None,
        license_cache: None,
        timezone_info: TimezoneInfo::default(),
        alternate_shell: String::new(),
        work_dir: String::new(),
    })
}

type UpgradedFramed = Framed<TlsStream>;

fn rdp_credentials_rejected(error: &(dyn std::error::Error + 'static)) -> bool {
    if let Some(error) = error.downcast_ref::<connector::ConnectorError>() {
        match error.kind() {
            connector::ConnectorErrorKind::AccessDenied => return true,
            connector::ConnectorErrorKind::Credssp(error) => {
                return error.error_type == sspi::ErrorKind::LogonDenied;
            }
            _ => {}
        }
    }
    error
        .downcast_ref::<sspi::Error>()
        .is_some_and(|error| error.error_type == sspi::ErrorKind::LogonDenied)
}

/// Cancellation belongs to one connection attempt. Live sessions do not retain it.
#[derive(Default)]
pub struct RdpConnectCancellation {
    state: Mutex<ConnectState>,
    changed: std::sync::Condvar,
}

#[derive(Default)]
struct ConnectState {
    cancelled: bool,
    sockets: Vec<TcpStream>,
}

impl RdpConnectCancellation {
    pub fn cancel(&self) {
        let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
        state.cancelled = true;
        for socket in state.sockets.drain(..) {
            let _ = socket.shutdown(Shutdown::Both);
        }
        self.changed.notify_all();
    }

    pub fn check(&self) -> std::io::Result<()> {
        if self
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .cancelled
        {
            Err(std::io::Error::new(
                ErrorKind::Interrupted,
                "RDP connection was cancelled",
            ))
        } else {
            Ok(())
        }
    }

    fn track(&self, socket: &TcpStream) -> std::io::Result<TrackedSocket<'_>> {
        let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
        if state.cancelled {
            return Err(std::io::Error::new(
                ErrorKind::Interrupted,
                "RDP connection was cancelled",
            ));
        }
        let index = state.sockets.len();
        state.sockets.push(socket.try_clone()?);
        Ok(TrackedSocket {
            cancellation: self,
            index,
        })
    }

    fn check_until(&self, deadline: Instant) -> std::io::Result<Duration> {
        self.check()?;
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            Err(std::io::Error::new(
                ErrorKind::TimedOut,
                "RDP connection deadline expired",
            ))
        } else {
            Ok(remaining)
        }
    }

    fn wait(&self, duration: Duration) {
        let state = self.state.lock().unwrap_or_else(|error| error.into_inner());
        drop(
            self.changed
                .wait_timeout_while(state, duration, |state| !state.cancelled),
        );
    }
}

struct TrackedSocket<'a> {
    cancellation: &'a RdpConnectCancellation,
    index: usize,
}

impl Drop for TrackedSocket<'_> {
    fn drop(&mut self) {
        let mut state = self
            .cancellation
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        // The handshake is synchronous. Any nested authentication socket
        // leaves before its outer RDP socket.
        state.sockets.truncate(self.index);
    }
}

fn negotiate(
    options: &RdpConnectOptions,
    clipboard: Arc<Mutex<RdpClipboardState>>,
    display_control: Arc<Mutex<RdpDisplayControlState>>,
    share_root: std::path::PathBuf,
    cancellation: &RdpConnectCancellation,
) -> anyhow::Result<(ConnectionResult, UpgradedFramed, String)> {
    let config = build_config(options)?;
    let server_name = options.host.clone();
    let deadline = Instant::now() + Duration::from_secs(15);
    let tcp_stream = connect_tcp(&server_name, options.port, deadline, cancellation)?;
    let _tracked = cancellation.track(&tcp_stream)?;
    // The deadline covers all the socket-backed negotiation phases, even
    // when a server sends periodic data and socket inactivity never expires.
    let shutdown = tcp_stream.try_clone()?;
    let (handshake_done, receiver) = mpsc::channel::<()>();
    std::thread::Builder::new()
        .name("rdp-handshake-deadline".into())
        .spawn(move || {
            if matches!(
                receiver.recv_timeout(deadline.saturating_duration_since(Instant::now())),
                Err(mpsc::RecvTimeoutError::Timeout)
            ) {
                let _ = shutdown.shutdown(Shutdown::Both);
            }
        })?;
    let timeout = deadline
        .saturating_duration_since(Instant::now())
        .max(Duration::from_millis(1));
    tcp_stream.set_read_timeout(Some(timeout))?;
    tcp_stream.set_write_timeout(Some(timeout))?;
    let client_addr = tcp_stream.local_addr()?;

    let mut framed = Framed::new(tcp_stream);
    let drdynvc =
        DrdynvcClient::new().with_dynamic_channel(LuminaDisplayControl::new(display_control));
    let connector = ClientConnector::new(config, client_addr)
        .with_static_channel(build_cliprdr(clipboard))
        .with_static_channel(build_rdpdr(share_root))
        .with_static_channel(drdynvc);
    let mut connector = connector;
    let should_upgrade = ironrdp_blocking::connect_begin(&mut framed, &mut connector)?;
    let initial_stream = framed.into_inner_no_leftover();
    let (upgraded_stream, server_public_key, peer_fingerprint) = tls::upgrade_with_fingerprint(
        initial_stream,
        server_name.clone(),
        options.pinned_fingerprint.as_deref(),
    )?;
    let upgraded = ironrdp_blocking::mark_as_upgraded(should_upgrade, &mut connector);
    let mut upgraded_framed = Framed::new(upgraded_stream);
    let mut network_client = CredSspNetwork {
        deadline,
        cancellation,
    };
    let connection_result = ironrdp_blocking::connect_finalize(
        upgraded,
        connector,
        &mut upgraded_framed,
        &mut network_client,
        server_name.into(),
        server_public_key,
        None,
    )?;
    drop(handshake_done);
    cancellation.check_until(deadline)?;
    Ok((connection_result, upgraded_framed, peer_fingerprint))
}

// CredSSP can suspend on an external KDC while the RDP socket is idle.
struct CredSspNetwork<'a> {
    deadline: Instant,
    cancellation: &'a RdpConnectCancellation,
}

impl CredSspNetwork<'_> {
    const MAX_REPLY: usize = 4 * 1024 * 1024;

    fn remaining(&self) -> std::io::Result<Duration> {
        self.cancellation.check_until(self.deadline)
    }

    fn read_tcp(&self, stream: &mut TcpStream, mut buf: &mut [u8]) -> std::io::Result<()> {
        while !buf.is_empty() {
            stream.set_read_timeout(Some(self.remaining()?))?;
            let read = stream.read(buf)?;
            if read == 0 {
                return Err(std::io::Error::new(
                    ErrorKind::UnexpectedEof,
                    "KDC closed the connection",
                ));
            }
            buf = &mut buf[read..];
        }
        Ok(())
    }

    fn send(&self, request: &NetworkRequest) -> anyhow::Result<Vec<u8>> {
        match request.protocol {
            NetworkProtocol::Tcp => {
                let host = request
                    .url
                    .host_str()
                    .ok_or_else(|| anyhow::anyhow!("KDC host missing"))?;
                let mut stream = connect_tcp(
                    host.trim_matches(['[', ']']),
                    request.url.port().unwrap_or(88),
                    self.deadline,
                    self.cancellation,
                )?;
                let _tracked = self.cancellation.track(&stream)?;
                let mut data = request.data.as_slice();
                while !data.is_empty() {
                    stream.set_write_timeout(Some(self.remaining()?))?;
                    let written = stream.write(data)?;
                    anyhow::ensure!(written != 0, "KDC socket closed during write");
                    data = &data[written..];
                }
                let mut prefix = [0; 4];
                self.read_tcp(&mut stream, &mut prefix)?;
                let length = u32::from_be_bytes(prefix) as usize;
                anyhow::ensure!(length <= Self::MAX_REPLY, "KDC response too large");
                let mut reply = vec![0; length + prefix.len()];
                reply[..prefix.len()].copy_from_slice(&prefix);
                self.read_tcp(&mut stream, &mut reply[prefix.len()..])?;
                Ok(reply)
            }
            NetworkProtocol::Udp => {
                let host = request
                    .url
                    .host_str()
                    .ok_or_else(|| anyhow::anyhow!("KDC host missing"))?;
                let address = resolve_tcp(
                    host.trim_matches(['[', ']']),
                    request.url.port().unwrap_or(88),
                    self.deadline,
                    self.cancellation,
                )?
                .into_iter()
                .next()
                .ok_or_else(|| anyhow::anyhow!("KDC address missing"))?;
                let socket = UdpSocket::bind(if address.is_ipv6() {
                    "[::]:0"
                } else {
                    "0.0.0.0:0"
                })?;
                socket.connect(address)?;
                socket.set_write_timeout(Some(self.remaining()?))?;
                socket.send(&request.data)?;
                let mut payload = vec![0; 65_535 + 4];
                let n = loop {
                    socket
                        .set_read_timeout(Some(self.remaining()?.min(Duration::from_millis(40))))?;
                    match socket.recv(&mut payload[4..]) {
                        Ok(n) => break n,
                        Err(error)
                            if matches!(
                                error.kind(),
                                ErrorKind::TimedOut | ErrorKind::WouldBlock
                            ) => {}
                        Err(error) => return Err(error.into()),
                    }
                };
                payload[..4].copy_from_slice(&(n as u32).to_be_bytes());
                payload.truncate(n + 4);
                Ok(payload)
            }
            NetworkProtocol::Http | NetworkProtocol::Https => {
                let runtime = tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()?;
                let result = runtime.block_on(async {
                    tokio::select! {
                        result = async {
                            let client = reqwest::Client::builder().redirect(reqwest::redirect::Policy::none()).build()?;
                            let mut response = client.post(request.url.clone()).timeout(self.remaining()?)
                                .body(request.data.clone()).send().await?.error_for_status()?;
                            anyhow::ensure!(
                                !response.content_length().is_some_and(|length| length > Self::MAX_REPLY as u64),
                                "KDC proxy response too large"
                            );
                            let mut bytes = Vec::new();
                            while let Some(chunk) = response.chunk().await? {
                                anyhow::ensure!(
                                    bytes.len().checked_add(chunk.len()).is_some_and(|length| length <= Self::MAX_REPLY),
                                    "KDC proxy response too large"
                                );
                                bytes.extend_from_slice(&chunk);
                            }
                            Ok(bytes)
                        } => result,
                        error = async {
                            loop {
                                if let Err(error) = self.remaining() { break error }
                                tokio::time::sleep(Duration::from_millis(20)).await;
                            }
                        } => Err(error.into()),
                    }
                });
                runtime.shutdown_background();
                result
            }
        }
    }
}

impl NetworkClient for CredSspNetwork<'_> {
    fn send(&self, request: &NetworkRequest) -> sspi::Result<Vec<u8>> {
        self.send(request).map_err(|error| {
            sspi::Error::new(
                sspi::ErrorKind::NoAuthenticatingAuthority,
                error.to_string(),
            )
        })
    }
}

fn resolve_tcp(
    hostname: &str,
    port: u16,
    deadline: Instant,
    cancellation: &RdpConnectCancellation,
) -> anyhow::Result<Vec<SocketAddr>> {
    cancellation.check_until(deadline)?;
    if let Ok(ip) = hostname.parse() {
        return Ok(vec![SocketAddr::new(ip, port)]);
    }
    // System name resolution cannot be interrupted. Bound the number of
    // outstanding lookups, including those whose caller already timed out.
    static LOOKUPS: AtomicUsize = AtomicUsize::new(0);
    LOOKUPS
        .try_update(Ordering::AcqRel, Ordering::Acquire, |count| {
            (count < 4).then_some(count + 1)
        })
        .map_err(|_| anyhow::anyhow!("RDP name resolver is busy"))?;
    struct Lookup;
    impl Drop for Lookup {
        fn drop(&mut self) {
            LOOKUPS.fetch_sub(1, Ordering::AcqRel);
        }
    }
    let slot = Lookup;
    let hostname = hostname.to_owned();
    let (tx, rx) = mpsc::sync_channel(1);
    std::thread::Builder::new()
        .name("rdp-name-resolution".into())
        .spawn(move || {
            let _slot = slot;
            let resolved = (hostname.as_str(), port)
                .to_socket_addrs()
                .map(|addresses| addresses.collect());
            let _ = tx.send(resolved);
        })?;
    loop {
        match rx.recv_timeout(
            cancellation
                .check_until(deadline)?
                .min(Duration::from_millis(20)),
        ) {
            Ok(addresses) => return Ok(addresses?),
            Err(mpsc::RecvTimeoutError::Timeout) => {}
            Err(error) => return Err(error.into()),
        }
    }
}

fn connect_tcp(
    hostname: &str,
    port: u16,
    deadline: Instant,
    cancellation: &RdpConnectCancellation,
) -> anyhow::Result<TcpStream> {
    let mut last = None;
    for address in resolve_tcp(hostname, port, deadline, cancellation)? {
        cancellation.check_until(deadline)?;
        let address_deadline = deadline.min(Instant::now() + Duration::from_secs(3));
        match dial(address, address_deadline, cancellation) {
            Ok(stream) => return Ok(stream),
            Err(error) => last = Some(error),
        }
    }
    cancellation.check()?;
    Err(last.map_or_else(|| anyhow::anyhow!("RDP address unavailable"), Into::into))
}

fn dial(
    address: SocketAddr,
    deadline: Instant,
    cancellation: &RdpConnectCancellation,
) -> std::io::Result<TcpStream> {
    use socket2::{Domain, Protocol, Socket, Type};
    let socket = Socket::new(
        Domain::for_address(address),
        Type::STREAM,
        Some(Protocol::TCP),
    )?;
    socket.set_nonblocking(true)?;
    if let Err(error) = socket.connect(&address.into()) {
        #[cfg(unix)]
        let in_progress = error.raw_os_error() == Some(libc::EINPROGRESS);
        #[cfg(not(unix))]
        let in_progress = false;
        if !in_progress && error.kind() != ErrorKind::WouldBlock {
            return Err(error);
        }
    }
    let stream: TcpStream = socket.into();
    loop {
        let remaining = cancellation.check_until(deadline)?;
        if let Some(error) = stream.take_error()? {
            return Err(error);
        }
        if stream.peer_addr().is_ok() {
            stream.set_nonblocking(false)?;
            return Ok(stream);
        }
        cancellation.wait(remaining.min(Duration::from_millis(15)));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::RdpClient;

    #[test]
    fn cancellation_closes_a_stalled_rdp_handshake_socket() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let cancellation = Arc::new(RdpConnectCancellation::default());
        let owner = cancellation.clone();
        let (finished, result) = mpsc::channel();
        let worker = std::thread::spawn(move || {
            let connected = RdpClient::connect_cancellable(
                &RdpConnectOptions {
                    host: "127.0.0.1".into(),
                    port,
                    username: "fixture".into(),
                    password: String::new(),
                    domain: None,
                    width: 800,
                    height: 600,
                    pinned_fingerprint: None,
                },
                &owner,
            );
            finished.send(connected.is_err()).unwrap();
        });
        let (mut socket, _) = listener.accept().unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let mut negotiation = [0; 4];
        socket.read_exact(&mut negotiation).unwrap();
        cancellation.cancel();
        assert!(result.recv_timeout(Duration::from_secs(1)).unwrap());
        let mut rest = Vec::new();
        socket.read_to_end(&mut rest).unwrap();
        worker.join().unwrap();
    }

    #[test]
    fn cancellation_interrupts_a_stalled_credssp_http_proxy() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap())
            .parse()
            .unwrap();
        let cancellation = Arc::new(RdpConnectCancellation::default());
        let owner = cancellation.clone();
        let (finished, result) = mpsc::channel();
        let worker = std::thread::spawn(move || {
            let client = CredSspNetwork {
                deadline: Instant::now() + Duration::from_secs(15),
                cancellation: &owner,
            };
            let result = client.send(&NetworkRequest {
                protocol: NetworkProtocol::Http,
                url,
                data: vec![1],
            });
            finished.send(result.is_err()).unwrap();
        });
        let (mut socket, _) = listener.accept().unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let mut request = [0; 4];
        socket.read_exact(&mut request).unwrap();
        cancellation.cancel();
        assert!(result.recv_timeout(Duration::from_secs(1)).unwrap());
        worker.join().unwrap();
    }

    #[test]
    fn credssp_tcp_read_uses_the_connection_deadline() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let (release, wait) = mpsc::channel::<()>();
        let peer = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            // A partial header must not restart the full authentication budget.
            stream.write_all(&[0, 0]).unwrap();
            let _ = wait.recv_timeout(Duration::from_secs(2));
        });
        let started = Instant::now();
        let client = CredSspNetwork {
            deadline: started + Duration::from_millis(120),
            cancellation: &RdpConnectCancellation::default(),
        };
        let error = client
            .send(&NetworkRequest {
                protocol: NetworkProtocol::Tcp,
                url: format!("tcp://{address}").parse().unwrap(),
                data: Vec::new(),
            })
            .unwrap_err();
        let _ = release.send(());
        peer.join().unwrap();
        let error = error.downcast::<std::io::Error>().unwrap();
        assert!(matches!(
            error.kind(),
            ErrorKind::TimedOut | ErrorKind::WouldBlock
        ));
        assert!(started.elapsed() < Duration::from_secs(1));
    }

    #[test]
    fn connect_cancellation_checks_state_deadline_and_pre_cancelled_tracking() {
        let cancellation = RdpConnectCancellation::default();
        assert!(cancellation.check().is_ok());

        let past = Instant::now()
            .checked_sub(Duration::from_millis(1))
            .unwrap_or_else(Instant::now);
        assert_eq!(
            cancellation.check_until(past).unwrap_err().kind(),
            ErrorKind::TimedOut
        );

        let future = Instant::now() + Duration::from_secs(10);
        assert!(cancellation.check_until(future).is_ok());

        cancellation.cancel();
        assert_eq!(
            cancellation.check().unwrap_err().kind(),
            ErrorKind::Interrupted
        );
        assert_eq!(
            cancellation.check_until(future).unwrap_err().kind(),
            ErrorKind::Interrupted
        );

        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        assert_eq!(
            cancellation.track(&socket).err().unwrap().kind(),
            ErrorKind::Interrupted
        );
    }

    #[test]
    fn rdp_credentials_rejected_distinguishes_logon_failures_from_other_errors() {
        let logon_denied = sspi::Error::new(sspi::ErrorKind::LogonDenied, "bad password");
        assert!(rdp_credentials_rejected(&logon_denied));

        let other_sspi = sspi::Error::new(sspi::ErrorKind::InternalError, "other");
        assert!(!rdp_credentials_rejected(&other_sspi));

        let io_err = std::io::Error::new(ErrorKind::ConnectionReset, "reset");
        assert!(!rdp_credentials_rejected(&io_err));
    }
}
