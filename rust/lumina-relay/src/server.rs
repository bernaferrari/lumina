//! Listener hardening and transport policy for the relay binary.
//!
//! - [`ConnectionLimitAcceptor`] caps open TCP connections; a connection that
//!   arrives when every slot is taken is closed immediately instead of being
//!   handed to hyper (so idle or slow clients cannot exhaust file descriptors).
//! - [`serve`] configures hyper with a header-read timeout (slowloris), bounded
//!   header sizes/counts and HTTP/2 stream limits, and wraps TLS around the
//!   connection limiter (TLS handshakes themselves time out after 10s inside
//!   `axum-server`'s rustls acceptor).
//! - [`TransportPolicy`] decides whether plain HTTP may be served: only on a
//!   loopback bind, or when the operator explicitly opted in (behind a
//!   TLS-terminating proxy) — never by default on a public interface.

use std::future::Future;
use std::io;
use std::net::{IpAddr, SocketAddr};
use std::pin::Pin;
use std::sync::Arc;
use std::task::{Context, Poll};
use std::time::Duration;

use axum::Router;
use axum_server::accept::{Accept, DefaultAcceptor};
use axum_server::tls_rustls::{RustlsAcceptor, RustlsConfig};
use hyper_util::rt::TokioTimer;
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio::sync::{OwnedSemaphorePermit, Semaphore};

/// Server-level resource limits.
#[derive(Clone, Debug)]
pub struct ServerLimits {
    /// Maximum simultaneously open client connections.
    pub max_connections: usize,
    /// A client must deliver a complete request header within this time.
    pub header_read_timeout: Duration,
    /// Maximum header count per request.
    pub max_headers: usize,
    /// Per-connection read buffer cap (bounds header bytes for HTTP/1).
    pub max_buf_size: usize,
    /// HTTP/2 concurrent streams per connection.
    pub max_concurrent_streams: u32,
}

impl Default for ServerLimits {
    fn default() -> Self {
        Self {
            max_connections: 1024,
            header_read_timeout: Duration::from_secs(10),
            max_headers: 64,
            max_buf_size: 64 * 1024,
            max_concurrent_streams: 64,
        }
    }
}

impl ServerLimits {
    /// Defaults overridden by `RELAY_MAX_CONNECTIONS` /
    /// `RELAY_HEADER_READ_TIMEOUT_SECS` when set to positive integers.
    pub fn from_env() -> Self {
        let mut limits = Self::default();
        if let Some(value) = positive_env("RELAY_MAX_CONNECTIONS") {
            limits.max_connections = value as usize;
        }
        if let Some(value) = positive_env("RELAY_HEADER_READ_TIMEOUT_SECS") {
            limits.header_read_timeout = Duration::from_secs(value);
        }
        limits
    }
}

fn positive_env(key: &str) -> Option<u64> {
    std::env::var(key)
        .ok()
        .and_then(|value| value.trim().parse::<u64>().ok())
        .filter(|value| *value > 0)
}

/// Accept wrapper that holds one semaphore permit per open connection.
#[derive(Clone)]
pub struct ConnectionLimitAcceptor<A> {
    inner: A,
    slots: Arc<Semaphore>,
}

impl<A> ConnectionLimitAcceptor<A> {
    pub fn new(inner: A, max_connections: usize) -> Self {
        Self {
            inner,
            slots: Arc::new(Semaphore::new(max_connections.max(1))),
        }
    }

    /// Free connection slots (diagnostics/tests).
    pub fn available(&self) -> usize {
        self.slots.available_permits()
    }
}

impl<A, I, S> Accept<I, S> for ConnectionLimitAcceptor<A>
where
    A: Accept<I, S>,
    A::Future: Send + 'static,
    A::Stream: Send + 'static,
    A::Service: Send + 'static,
{
    type Stream = LimitedStream<A::Stream>;
    type Service = A::Service;
    type Future = Pin<Box<dyn Future<Output = io::Result<(Self::Stream, Self::Service)>> + Send>>;

    fn accept(&self, stream: I, service: S) -> Self::Future {
        // Decide before doing any work for the connection: when full, the
        // stream is dropped (closed) right here.
        let Ok(permit) = Arc::clone(&self.slots).try_acquire_owned() else {
            drop(stream);
            tracing::debug!("connection refused: relay connection limit reached");
            return Box::pin(std::future::ready(Err(io::Error::other(
                "relay connection limit reached",
            ))));
        };
        let inner = self.inner.accept(stream, service);
        Box::pin(async move {
            let (stream, service) = inner.await?;
            Ok((
                LimitedStream {
                    inner: stream,
                    _permit: permit,
                },
                service,
            ))
        })
    }
}

/// A connection stream that releases its slot when dropped.
pub struct LimitedStream<S> {
    inner: S,
    _permit: OwnedSemaphorePermit,
}

impl<S: AsyncRead + Unpin> AsyncRead for LimitedStream<S> {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_read(cx, buf)
    }
}

impl<S: AsyncWrite + Unpin> AsyncWrite for LimitedStream<S> {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.inner).poll_write(cx, buf)
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_shutdown(cx)
    }

    fn poll_write_vectored(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        bufs: &[io::IoSlice<'_>],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.inner).poll_write_vectored(cx, bufs)
    }

    fn is_write_vectored(&self) -> bool {
        self.inner.is_write_vectored()
    }
}

fn configure<A, Acc>(server: &mut axum_server::Server<A, Acc>, limits: &ServerLimits)
where
    A: axum_server::Address,
{
    let builder = server.http_builder();
    builder
        .http1()
        .timer(TokioTimer::new())
        .header_read_timeout(limits.header_read_timeout)
        .max_headers(limits.max_headers)
        .max_buf_size(limits.max_buf_size.max(8192));
    builder
        .http2()
        .timer(TokioTimer::new())
        .max_concurrent_streams(limits.max_concurrent_streams)
        .max_header_list_size(16 * 1024)
        .keep_alive_interval(Duration::from_secs(30))
        .keep_alive_timeout(Duration::from_secs(10));
}

/// Serve `app` on an already-bound listener with the given limits, over TLS
/// when `tls` is set.
pub async fn serve(
    listener: std::net::TcpListener,
    app: Router,
    tls: Option<RustlsConfig>,
    limits: ServerLimits,
) -> io::Result<()> {
    listener.set_nonblocking(true)?;
    let make_service = app.into_make_service_with_connect_info::<SocketAddr>();
    let limited = ConnectionLimitAcceptor::new(DefaultAcceptor::new(), limits.max_connections);
    match tls {
        Some(config) => {
            let mut server = axum_server::from_tcp(listener)?
                .acceptor(RustlsAcceptor::new(config).acceptor(limited));
            configure(&mut server, &limits);
            server.serve(make_service).await
        }
        None => {
            let mut server = axum_server::from_tcp(listener)?.acceptor(limited);
            configure(&mut server, &limits);
            server.serve(make_service).await
        }
    }
}

/// How the relay may expose itself.
#[derive(Debug, PartialEq, Eq)]
pub enum TransportPolicy {
    /// TLS terminated by the relay.
    Tls,
    /// Plain HTTP on a loopback interface (local development / sidecar).
    LoopbackHttp,
    /// Plain HTTP on a non-loopback interface, explicitly requested (for
    /// example behind a TLS-terminating reverse proxy or inside a container
    /// whose published port is loopback-only).
    InsecureHttp,
}

/// Decide the transport. Plain HTTP on a non-loopback interface is refused
/// unless `insecure_http_opt_in` (`--insecure-http` / `RELAY_INSECURE_HTTP=1`).
pub fn transport_policy(
    bind_ip: IpAddr,
    tls_configured: bool,
    insecure_http_opt_in: bool,
) -> Result<TransportPolicy, String> {
    if tls_configured {
        return Ok(TransportPolicy::Tls);
    }
    if bind_ip.is_loopback() {
        return Ok(TransportPolicy::LoopbackHttp);
    }
    if insecure_http_opt_in {
        return Ok(TransportPolicy::InsecureHttp);
    }
    Err(format!(
        "refusing to serve plain HTTP on non-loopback address {bind_ip}: device \
         passwords, session tokens and enrollment credentials would cross the \
         network unencrypted. Set RELAY_TLS_CERT and RELAY_TLS_KEY, bind to \
         loopback (RELAY_BIND_IP=127.0.0.1), or — only behind a TLS-terminating \
         reverse proxy — pass --insecure-http (or RELAY_INSECURE_HTTP=1)."
    ))
}

/// Default bind address: every interface when the relay terminates TLS,
/// loopback otherwise (so an unconfigured relay is never publicly exposed in
/// plain text).
pub fn default_bind_ip(tls_configured: bool) -> IpAddr {
    if tls_configured {
        IpAddr::from([0, 0, 0, 0])
    } else {
        IpAddr::from([127, 0, 0, 1])
    }
}

/// `true` for `1`/`true`/`yes`/`on` (case-insensitive).
pub fn env_flag(value: Option<&str>) -> bool {
    value.is_some_and(|raw| {
        matches!(
            raw.trim().to_ascii_lowercase().as_str(),
            "1" | "true" | "yes" | "on"
        )
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    #[test]
    fn plain_http_is_refused_on_public_interfaces_without_explicit_opt_in() {
        let public: IpAddr = "0.0.0.0".parse().unwrap();
        let lan: IpAddr = "192.168.1.10".parse().unwrap();
        let v6_any: IpAddr = "::".parse().unwrap();
        let loopback: IpAddr = "127.0.0.1".parse().unwrap();
        let loopback6: IpAddr = "::1".parse().unwrap();
        for ip in [public, lan, v6_any] {
            assert!(transport_policy(ip, false, false).is_err(), "{ip}");
            assert_eq!(
                transport_policy(ip, false, true),
                Ok(TransportPolicy::InsecureHttp)
            );
            assert_eq!(transport_policy(ip, true, false), Ok(TransportPolicy::Tls));
        }
        for ip in [loopback, loopback6] {
            assert_eq!(
                transport_policy(ip, false, false),
                Ok(TransportPolicy::LoopbackHttp)
            );
        }
        assert!(default_bind_ip(false).is_loopback());
        assert!(default_bind_ip(true).is_unspecified());
    }

    #[test]
    fn env_flag_accepts_only_affirmative_values() {
        for yes in ["1", "true", "TRUE", " yes ", "on"] {
            assert!(env_flag(Some(yes)), "{yes}");
        }
        for no in ["0", "false", "", "no", "maybe"] {
            assert!(!env_flag(Some(no)), "{no}");
        }
        assert!(!env_flag(None));
    }

    async fn start(limits: ServerLimits) -> SocketAddr {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let app = Router::new().route("/health", axum::routing::get(|| async { "ok" }));
        tokio::spawn(serve(listener, app, None, limits));
        addr
    }

    async fn closed_within(stream: &mut tokio::net::TcpStream, deadline: Duration) -> bool {
        let mut buf = [0u8; 512];
        let started = tokio::time::Instant::now();
        loop {
            match tokio::time::timeout(deadline, stream.read(&mut buf)).await {
                Ok(Ok(0)) | Ok(Err(_)) => return true,
                // A 408 or similar before close is acceptable; keep reading.
                Ok(Ok(_)) if started.elapsed() < deadline => continue,
                _ => return false,
            }
        }
    }

    #[tokio::test]
    async fn connections_beyond_the_limit_are_closed_immediately() {
        let addr = start(ServerLimits {
            max_connections: 1,
            ..ServerLimits::default()
        })
        .await;
        let mut first = tokio::net::TcpStream::connect(addr).await.unwrap();
        // Give the server a moment to accept and register the first stream.
        first
            .write_all(b"GET /health HTTP/1.1\r\nHost: x\r\n\r\n")
            .await
            .unwrap();
        let mut buf = [0u8; 256];
        let n = first.read(&mut buf).await.unwrap();
        assert!(String::from_utf8_lossy(&buf[..n]).starts_with("HTTP/1.1 200"));

        let mut second = tokio::net::TcpStream::connect(addr).await.unwrap();
        let _ = second
            .write_all(b"GET /health HTTP/1.1\r\nHost: x\r\n\r\n")
            .await;
        assert!(
            closed_within(&mut second, Duration::from_secs(2)).await,
            "second connection must be refused while the first holds the only slot"
        );

        // Releasing the first connection frees its slot.
        drop(first);
        tokio::time::sleep(Duration::from_millis(100)).await;
        let mut third = tokio::net::TcpStream::connect(addr).await.unwrap();
        third
            .write_all(b"GET /health HTTP/1.1\r\nHost: x\r\n\r\n")
            .await
            .unwrap();
        let n = third.read(&mut buf).await.unwrap();
        assert!(String::from_utf8_lossy(&buf[..n]).starts_with("HTTP/1.1 200"));
    }

    #[tokio::test]
    async fn slow_header_senders_are_disconnected() {
        let addr = start(ServerLimits {
            header_read_timeout: Duration::from_millis(300),
            ..ServerLimits::default()
        })
        .await;
        let mut slow = tokio::net::TcpStream::connect(addr).await.unwrap();
        slow.write_all(b"GET /health HTTP/1.1\r\nHost: x\r\n")
            .await
            .unwrap();
        // Never finish the header block.
        assert!(
            closed_within(&mut slow, Duration::from_secs(3)).await,
            "an incomplete header must not hold the connection open"
        );
    }
}
