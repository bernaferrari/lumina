//! Viewer-side SOCKS5 proxy: routes arbitrary TCP connections through the
//! active QUIC session to the host-side dialer (see
//! [`lumina_transport::quic::run_tunnel_acceptor`]).
//!
//! Only the SOCKS5 CONNECT method is supported, with no authentication. Each
//! accepted connection opens a fresh QUIC bi-stream, writes a tunnel header
//! (`magic + host:port`), and bridges both directions with `tokio::io::copy`.

use std::collections::HashMap;
use std::net::{Ipv4Addr, Ipv6Addr};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

use lumina_core::tunnel::encode_tunnel_header;
use parking_lot::Mutex;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

use crate::{
    LuminaFfiError,
    engine::{ENGINE, SessionLease},
};

/// SOCKS5 protocol version.
const SOCKS_VERSION: u8 = 0x05;
const MAX_SOCKS5_CONNECTIONS: usize = 128;
const SOCKS5_HANDSHAKE_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(10);
const METHOD_NO_ACCEPTABLE: [u8; 2] = [SOCKS_VERSION, 0xFF];
const REPLY_GENERAL_FAILURE: [u8; 10] = [SOCKS_VERSION, 0x01, 0x00, 0x01, 0, 0, 0, 0, 0, 0];
/// SOCKS5 CONNECT command.
const CMD_CONNECT: u8 = 0x01;
/// SOCKS5 address types.
const ATYP_IPV4: u8 = 0x01;
const ATYP_DOMAIN: u8 = 0x03;
const ATYP_IPV6: u8 = 0x04;

/// Success reply (no auth) sent during method negotiation.
const METHOD_NO_AUTH: [u8; 2] = [SOCKS_VERSION, 0x00];
/// Generic SOCKS5 success reply: VER REP RSV ATYP=IPv4 BND.ADDR=0.0.0.0 BND.PORT=0.
const REPLY_SUCCESS: [u8; 10] = [SOCKS_VERSION, 0x00, 0x00, ATYP_IPV4, 0, 0, 0, 0, 0, 0];
/// Reply for an unsupported command (e.g. BIND/UDP ASSOCIATE).
const REPLY_CMD_NOT_SUPPORTED: [u8; 10] = [SOCKS_VERSION, 0x07, 0x00, ATYP_IPV4, 0, 0, 0, 0, 0, 0];

/// Active tunnels keyed by id (`socks_{port}`), each with a shutdown flag.
struct ViewerTunnel {
    owner: SessionLease,
    shutdown: Arc<AtomicBool>,
    task: tokio::task::AbortHandle,
}

static TUNNELS: std::sync::LazyLock<Mutex<HashMap<String, ViewerTunnel>>> =
    std::sync::LazyLock::new(|| Mutex::new(HashMap::new()));

fn tunnel_id(local_port: u16) -> String {
    format!("socks_{local_port}")
}

/// Open a SOCKS5 proxy listening on `127.0.0.1:{local_port}` for the owning
/// viewer session. Each accepted SOCKS5 CONNECT request is routed over a fresh
/// QUIC bi-stream to the remote host, which dials the requested target. Returns
/// the tunnel id.
pub(crate) fn tcp_tunnel_open_for(
    owner: &SessionLease,
    local_port: u16,
) -> Result<String, LuminaFfiError> {
    let (connection, runtime) = ENGINE
        .lock()
        .with_session(owner, |state| {
            let connection = state
                .quic_connection
                .clone()
                .ok_or(LuminaFfiError::NotInitialized)?;
            let runtime = state
                .runtime
                .clone()
                .ok_or(LuminaFfiError::NotInitialized)?;
            Ok::<_, LuminaFfiError>((connection, runtime))
        })
        .ok_or(LuminaFfiError::NotInitialized)??;
    let std_listener = std::net::TcpListener::bind(("127.0.0.1", local_port))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let bound_port = std_listener
        .local_addr()
        .map_err(|_| LuminaFfiError::ConnectionFailed)?
        .port();
    std_listener
        .set_nonblocking(true)
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let listener = {
        let _entered = runtime.enter();
        TcpListener::from_std(std_listener).map_err(|_| LuminaFfiError::ConnectionFailed)?
    };
    let id = format!("{}_{}", owner.generation(), tunnel_id(bound_port));
    let shutdown = Arc::new(AtomicBool::new(false));
    let mut tunnels = TUNNELS.lock();
    if tunnels
        .values()
        .filter(|entry| entry.owner.same_identity(owner))
        .count()
        >= 16
        || tunnels.contains_key(&id)
    {
        return Err(LuminaFfiError::AlreadyConnected);
    }
    let id_for_cleanup = id.clone();
    let task_shutdown = Arc::clone(&shutdown);
    let task = runtime.spawn(async move {
        accept_socks5_loop(listener, connection, Arc::clone(&task_shutdown)).await;
        let mut tunnels = TUNNELS.lock();
        if tunnels
            .get(&id_for_cleanup)
            .is_some_and(|entry| Arc::ptr_eq(&entry.shutdown, &task_shutdown))
        {
            tunnels.remove(&id_for_cleanup);
        }
    });
    tunnels.insert(
        id.clone(),
        ViewerTunnel {
            owner: owner.clone(),
            shutdown,
            task: task.abort_handle(),
        },
    );
    drop(tunnels);
    // A disconnect may have raced setup after resources were cloned.
    if !ENGINE.lock().owns_session(owner) {
        clear_tunnels_for(owner);
        return Err(LuminaFfiError::NotInitialized);
    }
    Ok(id)
}

pub(crate) fn tcp_tunnel_close_for(
    owner: &SessionLease,
    tunnel_id: String,
) -> Result<(), LuminaFfiError> {
    if !ENGINE.lock().owns_session(owner) {
        return Err(LuminaFfiError::NotInitialized);
    }
    let mut tunnels = TUNNELS.lock();
    if tunnels
        .get(&tunnel_id)
        .is_some_and(|entry| !entry.owner.same_identity(owner))
    {
        return Err(LuminaFfiError::NotInitialized);
    }
    if let Some(tunnel) = tunnels.remove(&tunnel_id) {
        tunnel.shutdown.store(true, Ordering::SeqCst);
        tunnel.task.abort();
    }
    Ok(())
}

pub(crate) fn tcp_tunnel_list_for(owner: &SessionLease) -> Result<Vec<String>, LuminaFfiError> {
    if !ENGINE.lock().owns_session(owner) {
        return Err(LuminaFfiError::NotInitialized);
    }
    Ok(TUNNELS
        .lock()
        .iter()
        .filter(|(_, entry)| entry.owner.same_identity(owner))
        .map(|(id, _)| id.clone())
        .collect())
}

pub(crate) fn clear_tunnels_for(owner: &SessionLease) {
    TUNNELS.lock().retain(|_, entry| {
        if entry.owner.same_identity(owner) {
            entry.shutdown.store(true, Ordering::SeqCst);
            entry.task.abort();
            false
        } else {
            true
        }
    });
}

#[cfg(test)]
pub(crate) fn clear_all_tunnels() {
    for entry in std::mem::take(&mut *TUNNELS.lock()).into_values() {
        entry.shutdown.store(true, Ordering::SeqCst);
        entry.task.abort();
    }
}

async fn accept_socks5_loop(
    listener: TcpListener,
    connection: lumina_transport::quic::QuicConnection,
    shutdown: Arc<AtomicBool>,
) {
    let mut children = tokio::task::JoinSet::new();
    let permits = Arc::new(tokio::sync::Semaphore::new(MAX_SOCKS5_CONNECTIONS));
    loop {
        if shutdown.load(Ordering::SeqCst) {
            break;
        }
        let accepted = tokio::select! {
            accepted = listener.accept() => accepted,
            _ = children.join_next(), if !children.is_empty() => continue,
        };
        let tcp = match accepted {
            Ok((stream, _)) => stream,
            Err(error) => {
                tracing::warn!("socks5 accept failed: {error}");
                continue;
            }
        };
        let Ok(permit) = permits.clone().try_acquire_owned() else {
            tracing::debug!("dropping socks5 connection beyond concurrency cap");
            continue;
        };
        let conn = connection.clone();
        children.spawn(async move {
            let _permit = permit;
            if let Err(error) = handle_socks5(tcp, conn).await {
                tracing::debug!("socks5 connection ended: {error}");
            }
        });
    }
}

/// Negotiate the SOCKS5 greeting and CONNECT request, returning `(host, port)`.
async fn negotiate_socks5_connect(tcp: &mut TcpStream) -> std::io::Result<(String, u16)> {
    // 1. Greeting: VER NMETHODS METHODS...
    let mut greeting = [0u8; 2];
    tcp.read_exact(&mut greeting).await?;
    if greeting[0] != SOCKS_VERSION || greeting[1] == 0 {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "not a SOCKS5 greeting",
        ));
    }
    let mut methods = vec![0u8; greeting[1] as usize];
    tcp.read_exact(&mut methods).await?;
    if !methods.contains(&0x00) {
        let _ = tcp.write_all(&METHOD_NO_ACCEPTABLE).await;
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "SOCKS5 NO_AUTH method was not offered",
        ));
    }
    tcp.write_all(&METHOD_NO_AUTH).await?;

    // 2. Request: VER CMD RSV ATYP DST.ADDR DST.PORT
    let mut req = [0u8; 4];
    tcp.read_exact(&mut req).await?;
    if req[0] != SOCKS_VERSION {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "not a SOCKS5 request",
        ));
    }
    if req[1] != CMD_CONNECT {
        // Only CONNECT is supported.
        let _ = tcp.write_all(&REPLY_CMD_NOT_SUPPORTED).await;
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "only SOCKS5 CONNECT is supported",
        ));
    }
    let host = read_socks5_address(tcp, req[3]).await?;
    let mut port_buf = [0u8; 2];
    tcp.read_exact(&mut port_buf).await?;
    let port = u16::from_be_bytes(port_buf);
    if port == 0 {
        let _ = tcp.write_all(&REPLY_GENERAL_FAILURE).await;
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "SOCKS5 port cannot be zero",
        ));
    }
    Ok((host, port))
}

/// Perform the SOCKS5 handshake on `tcp`, then bridge to a fresh QUIC tunnel
/// stream opened on `connection`.
async fn handle_socks5(
    mut tcp: TcpStream,
    connection: lumina_transport::quic::QuicConnection,
) -> std::io::Result<()> {
    let handshake = async {
        let (host, port) = negotiate_socks5_connect(&mut tcp).await?;

        // 3. Open a QUIC bi-stream and send the tunnel header.
        let (mut send, recv) = connection
            .open_bi_stream()
            .await
            .map_err(|error| std::io::Error::other(error.to_string()))?;
        send.write_all(&encode_tunnel_header(&host, port)).await?;

        // 4. Success reply, then bridge until either side closes.
        tcp.write_all(&REPLY_SUCCESS).await?;
        Ok::<_, std::io::Error>((send, recv))
    };
    let (send, recv) = match tokio::time::timeout(SOCKS5_HANDSHAKE_TIMEOUT, handshake).await {
        Err(_) => {
            return Err(std::io::Error::new(
                std::io::ErrorKind::TimedOut,
                "SOCKS5 handshake timed out",
            ));
        }
        Ok(result) => result?,
    };
    bridge(tcp, send, recv).await;
    Ok(())
}

/// Read the DST.ADDR field of a SOCKS5 request for the given address type.
async fn read_socks5_address(tcp: &mut TcpStream, atyp: u8) -> std::io::Result<String> {
    match atyp {
        ATYP_IPV4 => {
            let mut buf = [0u8; 4];
            tcp.read_exact(&mut buf).await?;
            Ok(Ipv4Addr::from(buf).to_string())
        }
        ATYP_DOMAIN => {
            let mut len = [0u8; 1];
            tcp.read_exact(&mut len).await?;
            if len[0] == 0 {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::InvalidData,
                    "empty SOCKS5 domain",
                ));
            }
            let mut buf = vec![0u8; len[0] as usize];
            tcp.read_exact(&mut buf).await?;
            String::from_utf8(buf)
                .map_err(|_| std::io::Error::new(std::io::ErrorKind::InvalidData, "invalid domain"))
        }
        ATYP_IPV6 => {
            let mut buf = [0u8; 16];
            tcp.read_exact(&mut buf).await?;
            Ok(Ipv6Addr::from(buf).to_string())
        }
        other => Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            format!("unsupported SOCKS5 address type: 0x{other:02x}"),
        )),
    }
}

/// Bridge a SOCKS5 TCP connection with a QUIC tunnel stream until either
/// direction completes or errors.
async fn bridge<S, R>(tcp: TcpStream, mut send: S, mut recv: R)
where
    S: AsyncWrite + Unpin,
    R: AsyncRead + Unpin,
{
    let (mut tcp_read, mut tcp_write) = tcp.into_split();
    let client_to_tunnel = async {
        tokio::io::copy(&mut tcp_read, &mut send).await?;
        send.shutdown().await
    };
    let tunnel_to_client = async {
        tokio::io::copy(&mut recv, &mut tcp_write).await?;
        tcp_write.shutdown().await
    };
    let _ = tokio::try_join!(client_to_tunnel, tunnel_to_client);
}

#[cfg(test)]
mod tests {
    use super::{METHOD_NO_ACCEPTABLE, REPLY_GENERAL_FAILURE, bridge, negotiate_socks5_connect};
    use tokio::io::{AsyncReadExt, AsyncWriteExt, duplex};
    use tokio::net::{TcpListener, TcpStream};

    #[tokio::test]
    async fn socks5_rejects_missing_no_auth_empty_domain_and_zero_port() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        // Greeting without NO_AUTH replies with 0x05 0xFF.
        let accept = tokio::spawn(async move {
            let mut server = listener.accept().await.unwrap().0;
            let first = negotiate_socks5_connect(&mut server).await;
            let mut server = listener.accept().await.unwrap().0;
            let second = negotiate_socks5_connect(&mut server).await;
            let mut server = listener.accept().await.unwrap().0;
            let third = negotiate_socks5_connect(&mut server).await;
            (first, second, third)
        });

        let mut client1 = TcpStream::connect(addr).await.unwrap();
        client1.write_all(&[0x05, 0x01, 0x02]).await.unwrap();
        let mut reply1 = [0u8; 2];
        client1.read_exact(&mut reply1).await.unwrap();
        assert_eq!(reply1, METHOD_NO_ACCEPTABLE);

        // Empty domain name fails.
        let mut client2 = TcpStream::connect(addr).await.unwrap();
        client2
            .write_all(&[0x05, 0x01, 0x00, 0x05, 0x01, 0x00, 0x03, 0x00, 0x00, 0x50])
            .await
            .unwrap();
        let mut method2 = [0u8; 2];
        client2.read_exact(&mut method2).await.unwrap();
        assert_eq!(method2, [0x05, 0x00]);

        // Zero port returns general failure reply.
        let mut client3 = TcpStream::connect(addr).await.unwrap();
        client3
            .write_all(&[
                0x05, 0x01, 0x00, 0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1, 0x00, 0x00,
            ])
            .await
            .unwrap();
        let mut method3 = [0u8; 2];
        client3.read_exact(&mut method3).await.unwrap();
        let mut reply3 = [0u8; 10];
        client3.read_exact(&mut reply3).await.unwrap();
        assert_eq!(reply3, REPLY_GENERAL_FAILURE);

        let (first, second, third) = accept.await.unwrap();
        assert!(first.is_err());
        assert!(second.is_err());
        assert!(third.is_err());
    }

    #[tokio::test]
    async fn bridge_preserves_reverse_response_after_client_half_close() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let accept = tokio::spawn(async move { listener.accept().await.unwrap().0 });
        let mut client = TcpStream::connect(addr).await.unwrap();
        let server = accept.await.unwrap();
        let (mut tunnel_client, tunnel_server) = duplex(4096);
        let (tunnel_read, tunnel_write) = tokio::io::split(tunnel_server);
        let bridge_task =
            tokio::spawn(async move { bridge(server, tunnel_write, tunnel_read).await });
        client.write_all(b"ping").await.unwrap();
        client.shutdown().await.unwrap();
        let mut request = [0u8; 4];
        tunnel_client.read_exact(&mut request).await.unwrap();
        assert_eq!(&request, b"ping");
        tunnel_client.write_all(b"pong").await.unwrap();
        tunnel_client.shutdown().await.unwrap();
        let mut response = Vec::new();
        client.read_to_end(&mut response).await.unwrap();
        assert_eq!(response, b"pong");
        bridge_task.await.unwrap();
    }
}
