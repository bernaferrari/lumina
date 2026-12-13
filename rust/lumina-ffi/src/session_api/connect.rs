//! Connecting a viewer: the in-flight guard, endpoint resolution, candidate
//! racing and the QUIC connect that publishes an authenticated session.

use super::*;

/// RAII in-flight-connect guard. `connect()` has many `?` early returns between
/// the gate check and the publish block; dropping this clears
/// the Connecting phase so one failed connect cannot permanently brick
/// future connects with `AlreadyConnected`.
pub(crate) struct ConnectGuard {
    pub(super) armed: bool,
    /// Disconnect epoch captured at gate time; if it moved by publish time the
    /// session was torn down mid-handshake and the state must not be published.
    pub(crate) disconnect_epoch: u64,
    pub(crate) session: crate::engine::SessionLease,
}

impl ConnectGuard {
    pub(crate) fn complete(mut self) {
        self.armed = false;
    }
}

impl Drop for ConnectGuard {
    fn drop(&mut self) {
        if !self.armed {
            return;
        }
        let mut state = ENGINE.lock();
        // A disconnect may already have allowed a newer attempt to start.
        // Finishing the old attempt must not clear the newer attempt's gate.
        state.clear_connecting_for(&self.session, self.disconnect_epoch);
    }
}

/// Serialize connects: reject while already connected or a connect is already
/// in flight, then arm the in-flight flag under the same lock hold. Returns the
/// captured disconnect epoch so the late publish can detect an interleaved
/// [`disconnect`].
#[cfg(test)]
pub(crate) fn begin_connect() -> Result<ConnectGuard, LuminaFfiError> {
    let mut state = ENGINE.lock();
    let Some(session) = state.current_session() else {
        if state.connection.is_busy() {
            return Err(LuminaFfiError::AlreadyConnected);
        }
        let generation = state.current_generation();
        let disconnect_epoch = state.arm_empty_connect();
        return Ok(ConnectGuard {
            armed: true,
            disconnect_epoch,
            session: crate::engine::SessionLease::detached(generation),
        });
    };
    let busy = state
        .with_session(&session, |session| session.connection.is_busy())
        .unwrap_or(false);
    if busy {
        return Err(LuminaFfiError::AlreadyConnected);
    }
    let disconnect_epoch = state
        .with_session_mut(&session, |session| {
            session.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connecting;
            session.disconnect_epoch
        })
        .expect("current session must remain registry-owned");
    Ok(ConnectGuard {
        armed: true,
        disconnect_epoch,
        session,
    })
}

pub(crate) fn begin_connect_for(
    session: crate::engine::SessionLease,
) -> Result<ConnectGuard, LuminaFfiError> {
    let mut state = ENGINE.lock();
    if !state.owns_session(&session) {
        return Err(LuminaFfiError::NotInitialized);
    }
    let busy = state
        .with_session(&session, |session| session.connection.is_busy())
        .unwrap_or(false);
    if busy {
        return Err(LuminaFfiError::AlreadyConnected);
    }
    let disconnect_epoch = state
        .with_session_mut(&session, |session| {
            session.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connecting;
            session.disconnect_epoch
        })
        .ok_or(LuminaFfiError::NotInitialized)?;
    Ok(ConnectGuard {
        armed: true,
        disconnect_epoch,
        session,
    })
}

pub(super) const MAX_ENDPOINT_CANDIDATES: usize = 4;

pub(super) async fn resolve_host_endpoints(
    endpoint: Option<&str>,
) -> Result<Vec<SocketAddr>, LuminaFfiError> {
    let Some(endpoint) = endpoint else {
        return Ok(vec![DEFAULT_HOST]);
    };
    if let Ok(address) = endpoint.parse::<std::net::SocketAddr>() {
        return Ok(vec![address]);
    }
    if endpoint.is_empty() || endpoint.len() > 320 || endpoint.chars().any(char::is_whitespace) {
        return Err(LuminaFfiError::ConnectionFailed);
    }
    let addresses = tokio::time::timeout(
        std::time::Duration::from_secs(3),
        tokio::net::lookup_host(endpoint),
    )
    .await
    .map_err(|_| LuminaFfiError::ConnectionFailed)?
    .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let mut addresses: Vec<_> = addresses.collect();
    addresses.sort_by_key(|address| address.is_ipv6());
    let mut seen = std::collections::HashSet::new();
    addresses.retain(|address| seen.insert(*address));
    addresses.truncate(MAX_ENDPOINT_CANDIDATES);
    if addresses.is_empty() {
        return Err(LuminaFfiError::ConnectionFailed);
    }
    Ok(addresses)
}

/// Routing hints never replace the trusted certificate. A stale hint cannot
/// erase the saved endpoint, and the bounded pool limits DNS and socket work.
pub(super) async fn resolve_host_route_candidates(
    endpoint: Option<&str>,
    hints: &[String],
) -> Result<Vec<SocketAddr>, LuminaFfiError> {
    if hints.is_empty() {
        return resolve_host_endpoints(endpoint).await;
    }
    // Resolve unique names concurrently. Sequential three-second lookups
    // could consume the entire twelve-second handshake budget before QUIC.
    let mut names = Vec::new();
    for hint in hints
        .iter()
        .take(MAX_ENDPOINT_CANDIDATES)
        .map(String::as_str)
    {
        if !hint.is_empty() && !names.contains(&hint) {
            names.push(hint);
        }
    }
    if let Some(primary) = endpoint
        && !names.contains(&primary)
    {
        names.truncate(MAX_ENDPOINT_CANDIDATES - 1);
        names.push(primary);
    }
    let mut pending = tokio::task::JoinSet::new();
    for (index, &hint) in names.iter().enumerate() {
        let name = hint.to_owned();
        pending.spawn(async move { (index, resolve_host_endpoints(Some(&name)).await) });
    }
    let mut results = vec![Vec::new(); names.len()];
    while let Some(result) = pending.join_next().await {
        if let Ok((index, Ok(addresses))) = result {
            results[index] = addresses;
        }
    }
    // Preserve preference order regardless of DNS completion order. Reserve
    // one slot per route first, then fill spare slots with alternate IPs.
    let mut routes = Vec::new();
    for addresses in &results {
        if let Some(address) = addresses.iter().find(|address| !routes.contains(*address)) {
            routes.push(*address);
        }
    }
    for address in results.into_iter().flatten() {
        if routes.len() == MAX_ENDPOINT_CANDIDATES {
            break;
        }
        if !routes.contains(&address) {
            routes.push(address);
        }
    }
    if routes.is_empty() {
        return Err(LuminaFfiError::ConnectionFailed);
    }
    Ok(routes)
}

/// Failed handshakes must not wait for an OS DNS worker during Runtime::drop.
/// Successful publication leaves an Arc in ENGINE, whose existing lifetime
/// management continues to own the connected reactor.
pub(super) struct ConnectRuntime(pub(super) Option<Arc<tokio::runtime::Runtime>>);

impl std::ops::Deref for ConnectRuntime {
    type Target = Arc<tokio::runtime::Runtime>;
    fn deref(&self) -> &Self::Target {
        self.0
            .as_ref()
            .expect("connection runtime is present until drop")
    }
}

impl Drop for ConnectRuntime {
    fn drop(&mut self) {
        if let Some(runtime) = self.0.take()
            && let Ok(runtime) = Arc::try_unwrap(runtime)
        {
            runtime.shutdown_background();
        }
    }
}

pub(super) const CONNECT_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(12);
pub(super) const CONNECT_CANCEL_POLL: std::time::Duration = std::time::Duration::from_millis(25);

/// One budget covers every network stage, including peers that establish TLS
/// but never authenticate, acknowledge the session intent, or open video.
pub(crate) async fn connection_step<T, E>(
    deadline: tokio::time::Instant,
    mut cancelled: impl FnMut() -> bool,
    operation: impl std::future::Future<Output = Result<T, E>>,
) -> Result<T, LuminaFfiError>
where
    E: Into<LuminaFfiError>,
{
    tokio::pin!(operation);
    loop {
        if cancelled() || tokio::time::Instant::now() >= deadline {
            return Err(LuminaFfiError::ConnectionFailed);
        }
        tokio::select! {
            biased;
            _ = tokio::time::sleep_until(deadline) => return Err(LuminaFfiError::ConnectionFailed),
            _ = tokio::time::sleep(CONNECT_CANCEL_POLL) => {},
            result = &mut operation => return result.map_err(Into::into),
        }
    }
}

/// Race a bounded pool against one deadline. Every production attempt uses
/// the same pinned DER; a blackholed route cannot delay a verified fast route.
/// JoinSet aborts losing attempts on return, timeout, cancellation or drop.
pub(super) async fn connect_endpoint_candidates<R, T, F, Fut>(
    attempts: Vec<(SocketAddr, T)>,
    deadline: tokio::time::Instant,
    mut cancelled: impl FnMut() -> bool,
    mut connect: F,
) -> Result<(SocketAddr, R), LuminaFfiError>
where
    R: Send + 'static,
    F: FnMut(SocketAddr, T) -> Fut,
    Fut: Future<Output = Result<R, LuminaFfiError>> + Send + 'static,
{
    let mut pending = tokio::task::JoinSet::new();
    for (address, resource) in attempts.into_iter().take(MAX_ENDPOINT_CANDIDATES) {
        if cancelled() || tokio::time::Instant::now() >= deadline {
            return Err(LuminaFfiError::ConnectionFailed);
        }
        let attempt = connect(address, resource);
        pending.spawn(async move { attempt.await.map(|connected| (address, connected)) });
    }
    let mut authentication_rejected = false;
    let result = connection_step(deadline, &mut cancelled, async {
        while let Some(attempt) = pending.join_next().await {
            match attempt {
                Ok(Ok(connected)) => return Ok(connected),
                Ok(Err(LuminaFfiError::AuthFailed)) => authentication_rejected = true,
                _ => {}
            }
        }
        Err(LuminaFfiError::ConnectionFailed)
    })
    .await;
    // Every candidate verifies the same pinned identity. A rejection by an
    // outdated route cannot cancel a concurrent route that proves that pin.
    if result.is_err() && authentication_rejected && !cancelled() {
        return Err(LuminaFfiError::AuthFailed);
    }
    result
}

pub(super) fn create_viewer_client(
    runtime: &tokio::runtime::Runtime,
    host_addr: SocketAddr,
    cert_der: &[u8],
) -> Result<QuicClient, LuminaFfiError> {
    let _runtime_guard = runtime.enter();
    QuicClient::with_trusted_cert(QuicConfig::client_for(host_addr), &cert_der.to_vec().into())
        .map_err(|_| LuminaFfiError::ConnectionFailed)
}

pub(super) async fn connect_quic_candidates(
    runtime: &tokio::runtime::Runtime,
    candidates: &[SocketAddr],
    cert_der: &[u8],
    deadline: tokio::time::Instant,
    mut cancelled: impl FnMut() -> bool,
) -> Result<(SocketAddr, lumina_transport::quic::QuicConnection), LuminaFfiError> {
    let mut attempts = Vec::with_capacity(candidates.len());
    for address in candidates.iter().copied().take(MAX_ENDPOINT_CANDIDATES) {
        if cancelled() {
            return Err(LuminaFfiError::ConnectionFailed);
        }
        // The exact same pinned DER certificate is used for every route. A
        // DNS/Tailscale address change changes only transport routing; it must
        // never weaken the host identity check.
        attempts.push((address, create_viewer_client(runtime, address, cert_der)?));
    }
    connect_endpoint_candidates(
        attempts,
        deadline,
        &mut cancelled,
        |address, client| async move {
            client
                .connect(address)
                .await
                .map_err(LuminaFfiError::from)
        },
    )
    .await
}

pub(super) fn connect_for_session(
    session: crate::engine::SessionLease,
) -> Result<(), LuminaFfiError> {
    connect_with_guard(begin_connect_for(session)?)
}

pub(super) fn connect_with_guard(guard: ConnectGuard) -> Result<(), LuminaFfiError> {
    let ConnectTarget {
        session_id,
        host_endpoint,
        host_route_hints,
        cert_path,
        negotiated_caps,
    } = connect_target(&guard.session)?;

    let runtime = ConnectRuntime(Some(Arc::new(
        tokio::runtime::Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?,
    )));
    let deadline = tokio::time::Instant::now() + CONNECT_TIMEOUT;
    let session = guard.session.clone();
    let mut cancelled = || {
        let state = ENGINE.lock();
        !state.session_is_current(&session, guard.disconnect_epoch)
    };
    let host_candidates = runtime.block_on(connection_step(
        deadline,
        &mut cancelled,
        resolve_host_route_candidates(host_endpoint.as_deref(), &host_route_hints),
    ))?;
    record_first_route(&session, guard.disconnect_epoch, &host_candidates)?;

    if negotiated_caps.transport == TransportKind::Moq {
        return crate::moq_transport::connect_moq_viewer_for(guard, Arc::clone(&runtime), deadline);
    }

    // A disconnect that raced the handshake must win: never publish into a
    // torn-down (or restarted) session.
    let res = {
        let state = ENGINE.lock();
        !state.session_is_current(&session, guard.disconnect_epoch)
    };
    if res {
        return Err(LuminaFfiError::ConnectionFailed);
    }

    let cert = tls::load_certificate(&cert_path).map_err(|_| LuminaFfiError::ConnectionFailed)?;
    // JNI/Swift callers enter from ordinary OS threads. Quinn discovers its
    // reactor while constructing the endpoint, before connect() is polled.
    let (host_addr, connection) = runtime.block_on(connect_quic_candidates(
        &runtime,
        &host_candidates,
        cert.as_ref(),
        deadline,
        &mut cancelled,
    ))?;
    ENGINE
        .lock()
        .with_session_mut(&session, |session| session.host_addr = Some(host_addr))
        .ok_or(LuminaFfiError::ConnectionFailed)?;
    let established = establish_quic_session(
        &runtime,
        deadline,
        &mut cancelled,
        &connection,
        cert.as_ref(),
        &session,
        &negotiated_caps,
    )?;

    // Publish the complete connected state atomically into the captured
    // registry-owned session, then release the registry lock before starting
    // any worker that may read it. `ENGINE` remains only the compatibility
    // entry point for the legacy exported API.
    {
        let mut state = ENGINE.lock();
        publish_connected(
            &mut state,
            &session,
            guard.disconnect_epoch,
            &session_id,
            &runtime,
            established,
        )?;
        guard.complete();
    }
    Ok(())
}

/// The session values a connect attempt reads once, up front.
struct ConnectTarget {
    session_id: String,
    host_endpoint: Option<String>,
    host_route_hints: Vec<String>,
    cert_path: PathBuf,
    negotiated_caps: CapabilitySet,
}

fn connect_target(session: &crate::engine::SessionLease) -> Result<ConnectTarget, LuminaFfiError> {
    let (session_id, host_endpoint, host_route_hints, cert_path, negotiated_caps) = {
        let state = ENGINE.lock();
        state
            .with_session(session, |session| {
                (
                    session.session_id.clone(),
                    session.host_endpoint.clone(),
                    session.host_candidates.clone(),
                    session.cert_path.clone(),
                    session.negotiated_caps.clone(),
                )
            })
            .ok_or(LuminaFfiError::NotInitialized)?
    };
    let session_id = session_id.ok_or(LuminaFfiError::NotInitialized)?;
    Ok(ConnectTarget {
        session_id,
        host_endpoint,
        host_route_hints,
        cert_path,
        negotiated_caps,
    })
}

/// Records the preferred resolved route, unless a disconnect already
/// retired this attempt.
fn record_first_route(
    session: &crate::engine::SessionLease,
    disconnect_epoch: u64,
    host_candidates: &[SocketAddr],
) -> Result<(), LuminaFfiError> {
    let mut state = ENGINE.lock();
    if !state.session_is_current(session, disconnect_epoch) {
        return Err(LuminaFfiError::ConnectionFailed);
    }
    state
        .with_session_mut(session, |session| {
            session.host_addr = host_candidates.first().copied();
        })
        .ok_or(LuminaFfiError::ConnectionFailed)?;
    Ok(())
}

/// What an authenticated QUIC session publishes into the registry.
struct EstablishedQuic {
    latency_ms: f64,
    quic_connection: lumina_transport::quic::QuicConnection,
    video_key: [u8; 32],
    selected_video_codec: Option<VideoCodec>,
    cursor_negotiated: bool,
    video_stream: Option<lumina_transport::quic::VideoStream>,
    displays: Vec<LuminaDisplay>,
    control_receiver: lumina_transport::quic::ControlRecvHalf,
    control: Arc<tokio::sync::Mutex<lumina_transport::quic::ControlSendHalf>>,
}

/// Opens control on a connected host, proves the credential, agrees on the
/// session intent, accepts video and reads the host's display list.
fn establish_quic_session<F: FnMut() -> bool>(
    runtime: &ConnectRuntime,
    deadline: tokio::time::Instant,
    cancelled: &mut F,
    connection: &lumina_transport::quic::QuicConnection,
    cert: &[u8],
    session: &crate::engine::SessionLease,
    negotiated_caps: &CapabilitySet,
) -> Result<EstablishedQuic, LuminaFfiError> {
    let latency_ms = connection.rtt_ms();
    let quic_connection = connection.clone();

    let mut control_stream = runtime.block_on(connection_step(
        deadline,
        &mut *cancelled,
        connection.open_control_stream(),
    ))?;

    // Authenticated E2EE handshake. The host refuses control if this viewer
    // cannot prove it knows the credential; on success the control stream is
    // switched to AEAD-protected records and a per-session video key is derived.
    // The bound handshake also checks the host's signature against the same
    // pin and binds the session to this TLS connection.
    let credential = ENGINE.lock().credential_for(session).unwrap_or_default();
    let host_pin = lumina_transport::HostPin::new(cert.to_vec())?;
    let video_key = runtime
        .block_on(connection_step(
            deadline,
            &mut *cancelled,
            lumina_transport::client_handshake_pinned(
                &mut control_stream,
                &quic_connection,
                &credential,
                &host_pin,
            ),
        ))?
        .key(LABEL_VIDEO_S2C);
    let companion_mode = ENGINE
        .lock()
        .with_session(session, |session| session.companion_mode)
        .ok_or(LuminaFfiError::ConnectionFailed)?;
    let (selected_video_codec, cursor_negotiated) = negotiate_session_intent(
        runtime,
        deadline,
        cancelled,
        &mut control_stream,
        session,
        negotiated_caps,
        companion_mode,
    )?;
    #[cfg(test)]
    connection_close_tests::observe_session_intent();
    let video_stream = if companion_mode {
        None
    } else {
        Some(runtime.block_on(connection_step(
            deadline,
            &mut *cancelled,
            connection.accept_video_stream(),
        ))?)
    };
    // Stream configuration is a shared host mutation. The app sends its agreed
    // profile only after explicitly acquiring this session's control lease;
    // a viewer must not silently change the host during read-only connection.

    let displays = receive_display_list(runtime, deadline, cancelled, &mut control_stream)?;
    let (control_sender, control_receiver) = control_stream.into_split()?;
    // The async-mutex seam: legacy dispatch sends through
    // engine::send_control_message, which queues on this mutex as a runtime
    // task under a bounded timeout instead of blocking FFI threads.
    let control = Arc::new(tokio::sync::Mutex::new(control_sender));
    Ok(EstablishedQuic {
        latency_ms,
        quic_connection,
        video_key,
        selected_video_codec,
        cursor_negotiated,
        video_stream,
        displays,
        control_receiver,
        control,
    })
}

/// Final re-validation under the same hold that publishes: a disconnect
/// that raced the handshake must win, so drop the fresh runtime/streams
/// instead of resurrecting a torn-down session.
fn publish_connected(
    state: &mut crate::engine::EngineRegistry,
    session: &crate::engine::SessionLease,
    disconnect_epoch: u64,
    session_id: &str,
    runtime: &ConnectRuntime,
    established: EstablishedQuic,
) -> Result<(), LuminaFfiError> {
    let EstablishedQuic {
        latency_ms,
        quic_connection,
        video_key,
        selected_video_codec,
        cursor_negotiated,
        video_stream,
        displays,
        control_receiver,
        control,
    } = established;
    state
        .with_session_mut(session, |session| {
            if session.disconnect_epoch != disconnect_epoch {
                return Err(LuminaFfiError::ConnectionFailed);
            }
            session
                .session_manager
                .set_state(session_id, SessionState::Connected)
                .map_err(|_| LuminaFfiError::ConnectionFailed)?;
            session.runtime = Some((*runtime).clone());
            session.video_stream = video_stream;
            session.cursor_negotiated = cursor_negotiated;
            session.control_stream = Some(control);
            session.control_receiver = Some(control_receiver);
            let session_lease = session.lease();
            session.control_generation = session_lease.generation();
            session.quic_connection = Some(quic_connection);
            let control_transport = session
                .install_transport(&session_lease, NativeTransportKind::Quic)
                .ok_or(LuminaFfiError::ConnectionFailed)?;
            session.control_transport = Some(control_transport);
            session.displays = displays;
            if let Some(codec) = selected_video_codec {
                session.negotiated_caps.video_codec = codec;
            }
            session.latency_ms = latency_ms;
            session.decryptor = Some(Arc::new(Mutex::new(Decryptor::new(&video_key))));
            session.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
            Ok(())
        })
        .ok_or(LuminaFfiError::ConnectionFailed)?
}

/// Agrees on session intent: a companion-only session takes no video, a
/// viewer session negotiates codec, cursor and stream profile (and records
/// the agreed profile on the session).
pub(super) fn negotiate_session_intent<F: FnMut() -> bool>(
    runtime: &ConnectRuntime,
    deadline: tokio::time::Instant,
    cancelled: &mut F,
    control_stream: &mut lumina_transport::quic::ControlStream,
    session: &crate::engine::SessionLease,
    negotiated_caps: &CapabilitySet,
    companion_mode: bool,
) -> Result<(Option<VideoCodec>, bool), LuminaFfiError> {
    let negotiated = if companion_mode {
        runtime.block_on(connection_step(
            deadline,
            &mut *cancelled,
            lumina_transport::session_intent::client(control_stream, false),
        ))?;
        (None, false)
    } else {
        let (codec, cursor_negotiated, profile) = runtime.block_on(connection_step(
            deadline,
            &mut *cancelled,
            lumina_transport::session_intent::client_with_cursor_codec_and_profile(
                control_stream,
                lumina_core::control::StreamConfigPayload {
                    max_width: negotiated_caps.max_width,
                    max_height: negotiated_caps.max_height,
                    bitrate_kbps: negotiated_caps.bitrate_kbps,
                    max_fps: negotiated_caps.max_fps,
                    color_space: "SRGB".into(),
                },
            ),
        ))?;
        ENGINE.lock().with_session_mut(session, |session| {
            session.negotiated_caps.max_width = profile.max_width;
            session.negotiated_caps.max_height = profile.max_height;
            session.negotiated_caps.max_fps = profile.max_fps;
            session.negotiated_caps.bitrate_kbps = profile.bitrate_kbps;
        });
        #[cfg(feature = "software-decode")]
        lumina_decode::VideoDecoder::try_new(codec).map_err(|error| {
            LuminaFfiError::NegotiationFailed(format!(
                "host selected {codec:?}, but this viewer cannot decode it: {error}"
            ))
        })?;
        (Some(codec), cursor_negotiated)
    };
    Ok(negotiated)
}

/// Receives the host's display list, which must be its first control message.
pub(super) fn receive_display_list<F: FnMut() -> bool>(
    runtime: &ConnectRuntime,
    deadline: tokio::time::Instant,
    cancelled: &mut F,
    control_stream: &mut lumina_transport::quic::ControlStream,
) -> Result<Vec<LuminaDisplay>, LuminaFfiError> {
    let display_message = runtime.block_on(connection_step(deadline, &mut *cancelled, async {
        tokio::time::timeout(
            std::time::Duration::from_secs(3),
            control_stream.recv_message(),
        )
        .await
        .map_err(|_| LuminaFfiError::ConnectionFailed)?
        .map_err(LuminaFfiError::from)
    }))?;
    if display_message.kind != MSG_DISPLAY_LIST {
        return Err(LuminaFfiError::ConnectionFailed);
    }
    let displays = display_message
        .parse_display_list()
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let displays = displays.iter().map(to_lumina_display).collect::<Vec<_>>();
    Ok(displays)
}
