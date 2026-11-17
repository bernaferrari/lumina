//! The embedded host side of a WebRTC session: grant-checked admission, its
//! control loop, and the media the host publishes to its viewer.

use super::*;

// The caller carries only an opaque handle to independently local capture authority.
#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(super) struct HostSessionAuthorization {
    pub(super) lumina_host_auth: u8,
    pub(super) session_token: String,
    pub(super) grant_id: String,
}

pub(super) fn host_session_authorization(
    token: Option<String>,
) -> Result<(Option<String>, crate::host::HostGrantSnapshot), LuminaFfiError> {
    let encoded = token.ok_or_else(|| {
        LuminaFfiError::InvalidInput("Copy a private invitation before accepting a viewer.".into())
    })?;
    if encoded.len() > 8192 {
        return Err(LuminaFfiError::AuthFailed);
    }
    let auth: HostSessionAuthorization =
        serde_json::from_str(&encoded).map_err(|_| LuminaFfiError::AuthFailed)?;
    if auth.lumina_host_auth != 2
        || auth.grant_id.is_empty()
        || auth.grant_id.len() > 128
        || auth.session_token.is_empty()
        || auth.session_token.len() > 4096
    {
        return Err(LuminaFfiError::AuthFailed);
    }
    let grant = crate::host::resolve_host_grant(&auth.grant_id)?;
    if !grant.allows("view") || !crate::host::host_grant_is_current(&grant) {
        return Err(LuminaFfiError::AuthFailed);
    }
    Ok((Some(auth.session_token), grant))
}

pub(crate) fn webrtc_connect_host_for(
    owner: crate::engine::SessionLease,
    signaling_url: String,
    session_id: String,
    session_token: Option<String>,
    stun_url: Option<String>,
) -> Result<(), LuminaFfiError> {
    let (session_token, grant) = host_session_authorization(session_token)?;
    let (session, gate_epoch) = begin_connect_for(owner)?;

    let guard = WebRtcConnectGuard {
        armed: true,
        session: session.clone(),
        disconnect_epoch: gate_epoch,
    };
    let runtime = Arc::new(Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?);
    let rtc_config = WebRtcConfig {
        signaling_url,
        session_id,
        session_token,
        stun_url,
    };
    let connection = Arc::new(
        runtime
            .block_on(WebRtcConnection::connect_host(rtc_config))
            .map_err(|_| LuminaFfiError::ConnectionFailed)?,
    );

    // Authenticated E2EE handshake before any control traffic is accepted:
    // an unauthenticated peer must never reach the input/file/clipboard loop
    // (mirrors relay_host.rs / the QUIC host in host.rs). The connection is
    // published only AFTER the handshake succeeds so a rejection cannot leave
    // a stale "connected" WEBRTC state behind.
    let video_key = {
        match runtime.block_on(lumina_transport::server_handshake_webrtc_bound(
            connection.as_ref(),
            &[(grant.id.clone(), grant.credential.clone())],
            // The invitation carries this identity's certificate, so a
            // pinned viewer can check the host behind the relay.
            crate::host::host_identity().as_deref(),
        )) {
            Ok(authenticated) => authenticated.secret.key(LABEL_VIDEO_S2C),
            Err(error) => {
                tracing::warn!("webrtc relay host: E2EE handshake rejected viewer");
                return Err(LuminaFfiError::from(error));
            }
        }
    };

    if !crate::host::host_grant_is_current(&grant) {
        runtime.block_on(connection.close());
        return Err(LuminaFfiError::AuthFailed);
    }

    {
        let (codec, limit) = crate::host::host_video_readiness()?;
        let mut io = lumina_transport::WebRtcHandshakeIo {
            connection: connection.as_ref(),
        };
        let accepted = runtime.block_on(async {
            tokio::select! {
                biased;
                _ = grant.cancelled() => Err(lumina_core::error::LuminaError::Auth("Invitation access ended.".into())),
                result = lumina_transport::session_intent::server_with_cursor_codec_and_profile(&mut io, true, codec, false, limit) => result,
            }
        });
        let profile = match accepted {
            Ok((true, _, Some(profile))) => profile,
            Ok(_) => {
                runtime.block_on(connection.close());
                return Err(LuminaFfiError::NegotiationFailed(
                    "Update Lumina on the viewing device to use screen sharing.".into(),
                ));
            }
            Err(error) => {
                runtime.block_on(connection.close());
                return Err(LuminaFfiError::NegotiationFailed(error.to_string()));
            }
        };
        if let Err(error) = crate::host::host_apply_granted_stream_config(&grant, &profile) {
            runtime.block_on(connection.close());
            return Err(error);
        }
    }

    if let Err(error) = crate::host::host_request_granted_keyframe(&grant) {
        runtime.block_on(connection.close());
        return Err(error);
    }

    let transport = crate::engine::ENGINE
        .lock()
        .install_transport(&session, NativeTransportKind::WebRtc)
        .ok_or(LuminaFfiError::ConnectionFailed)?;
    let published = {
        let mut registry = WEBRTC.lock();
        if let Some(state) = registry.state_for_mut(&session) {
            // Final re-validation under the same hold that publishes: a disconnect
            // that raced connect/handshake must win (mirrors session_api::connect).
            if state.disconnect_epoch != guard.disconnect_epoch {
                false
            } else {
                state.connection = Some(connection.clone());
                state.runtime = Some(runtime.clone());
                state.decryptor = None;
                state.encryptor = Some(Arc::new(Mutex::new(Encryptor::new(&video_key))));
                state.role = Some(WebRtcRole::Host);
                state.host_grant = Some(grant.clone());
                state.transport = Some(transport.clone());
                state.displays.clear();
                state.connecting = false; // published: hand off to teardown
                true
            }
        } else {
            false
        }
    };
    if !published {
        crate::engine::close_transport_and_files(&transport);
        return Err(LuminaFfiError::ConnectionFailed);
    }
    guard.complete();

    crate::pump_guard::spawn_pump("webrtc-host-control", Some(transport.clone()), move || {
        runtime.block_on(run_webrtc_host_control_loop(connection, transport, grant));
    });
    Ok(())
}

pub(super) struct GrantMonitor(pub(super) tokio::task::JoinHandle<()>);
impl Drop for GrantMonitor {
    fn drop(&mut self) {
        self.0.abort();
    }
}

pub(super) fn host_control_scope(kind: u8) -> Option<&'static str> {
    use lumina_core::control::*;
    match kind {
        #[cfg(unix)]
        lumina_core::control::MSG_FOLDER_REQUEST => Some("file_transfer"),
        MSG_LIST_DISPLAYS | MSG_SELECT_DISPLAY | MSG_STREAM_CONFIG | MSG_REQUEST_KEYFRAME => {
            Some("view")
        }
        MSG_INPUT => Some("input"),
        MSG_CLIPBOARD => Some("clipboard"),
        MSG_FILE_START
        | MSG_FILE_CHUNK
        | MSG_FILE_ACK
        | lumina_core::control::MSG_FILE_CANCEL
        | MSG_LIST_DIR
        | MSG_FILE_DOWNLOAD_REQUEST => Some("file_transfer"),
        _ => None,
    }
}

pub(super) async fn run_webrtc_host_control_loop(
    connection: Arc<WebRtcConnection>,
    transport: TransportLease,
    grant: crate::host::HostGrantSnapshot,
) {
    // A relay-only embedded host may never have called `start_host`.
    crate::host::private_paths::protect(None);
    let mut files = host_file_actor(&connection, &transport, &grant);
    let _monitor = spawn_grant_monitor(&connection, &grant);
    loop {
        if !host_session_is_current(&grant, &transport) {
            break;
        }
        let payload = tokio::select! {
            biased;
            _ = grant.cancelled() => break,
            _ = transport.cancelled() => break,
            _ = files.wait_finished() => break,
            payload = connection.recv_control() => match payload {
                Ok(bytes) => bytes,
                Err(_) => break,
            },
        };
        if !host_session_is_current(&grant, &transport) {
            break;
        }
        let message = match ControlMessage::decode(&payload) {
            Ok(message) => message,
            Err(_) => continue,
        };

        if !host_control_scope(message.kind).is_some_and(|scope| grant.allows(scope)) {
            continue;
        }
        // Recheck immediately before dispatch; queued records do not outlive local authority.
        if !crate::host::host_grant_is_current(&grant) {
            break;
        }
        match files.try_submit(&message, true) {
            Ok(true) => continue,
            Ok(false) => {}
            Err(_) => break,
        }
        if dispatch_host_control(&message, &connection, &transport, &grant)
            .await
            .is_break()
        {
            break;
        }
    }
    connection.close().await;
    if files.shutdown().await.is_err() {
        tracing::warn!("Owned WebRTC file actor cleanup could not be confirmed");
    }
    let retired = WEBRTC
        .lock()
        .state_for_transport_mut(&transport)
        .and_then(WebRtcEngineState::disconnect);
    if let Some(retired) = retired {
        crate::engine::close_transport_and_files(&retired);
    }
}

/// The host's file-transfer actor, admitting work only while the grant,
/// its file scope and this transport stay current.
fn host_file_actor(
    connection: &Arc<WebRtcConnection>,
    transport: &TransportLease,
    grant: &crate::host::HostGrantSnapshot,
) -> lumina_transport::file_transfers::FileTransferActor {
    let file_grant = grant.clone();
    let file_transport = transport.clone();
    let files = lumina_transport::file_transfers::FileTransferSession::new(
        lumina_transport::file_transfers::FileTransferSender::WebRtc(connection.clone()),
        connection.file_transfer_status_enabled(),
    )
    .with_admission_guard(Arc::new(move || {
        crate::host::host_grant_is_current(&file_grant)
            && file_grant.allows("file_transfer")
            && crate::engine::transport_is_current(&file_transport)
    }));
    lumina_transport::file_transfers::FileTransferActor::new(files)
}

/// Closes the connection as soon as the invitation grant is cancelled.
fn spawn_grant_monitor(
    connection: &Arc<WebRtcConnection>,
    grant: &crate::host::HostGrantSnapshot,
) -> GrantMonitor {
    let monitor_connection = connection.clone();
    let monitor_grant = grant.clone();
    GrantMonitor(tokio::spawn(async move {
        monitor_grant.cancelled().await;
        monitor_connection.close().await;
    }))
}

/// The grant, the transport lease and the published WebRTC state must all
/// still be current for this host session to keep serving its viewer.
fn host_session_is_current(
    grant: &crate::host::HostGrantSnapshot,
    transport: &TransportLease,
) -> bool {
    crate::host::host_grant_is_current(grant)
        && crate::engine::transport_is_current(transport)
        && WEBRTC.lock().state_for_transport(transport).is_some()
}

/// Handles one scope-checked viewer control message; `Break` ends the session.
async fn dispatch_host_control(
    message: &ControlMessage,
    connection: &WebRtcConnection,
    transport: &TransportLease,
    grant: &crate::host::HostGrantSnapshot,
) -> std::ops::ControlFlow<()> {
    use lumina_core::control::{
        MSG_CLIPBOARD, MSG_INPUT, MSG_LIST_DISPLAYS, MSG_REQUEST_KEYFRAME, MSG_SELECT_DISPLAY,
        MSG_STREAM_CONFIG,
    };
    use std::ops::ControlFlow;
    match message.kind {
        MSG_LIST_DISPLAYS => {
            return send_host_display_list(message, connection, transport, grant).await;
        }
        MSG_CLIPBOARD => {
            if let Ok(payload) = message.parse_clipboard() {
                // The capture owner queues clipboard work with its separate scope.
                // A viewer state's callbacks are not the local hosting authority.
                if payload.mime_type.is_none() && payload.image_base64.is_none() {
                    crate::host::host_forward_granted_transport_clipboard(
                        payload.text,
                        grant,
                        transport.clone(),
                    );
                }
            }
        }
        MSG_INPUT => {
            if let Ok(json) = message.parse_input_json() {
                // This route rejects switch-sides. A different direct
                // peer's direction cannot suppress this admitted input.
                crate::host::host_forward_granted_transport_input(json, grant, transport.clone());
            }
        }
        MSG_SELECT_DISPLAY => {
            return select_host_display(message, connection, transport, grant).await;
        }
        MSG_STREAM_CONFIG => {
            if let Ok(config) = message.parse_stream_config()
                && crate::host::host_apply_granted_stream_config(grant, &config).is_err()
            {
                return ControlFlow::Break(());
            }
        }
        MSG_REQUEST_KEYFRAME if crate::host::host_request_granted_keyframe(grant).is_err() => {
            return ControlFlow::Break(());
        }
        _ => {}
    }
    ControlFlow::Continue(())
}

async fn send_host_display_list(
    message: &ControlMessage,
    connection: &WebRtcConnection,
    transport: &TransportLease,
    grant: &crate::host::HostGrantSnapshot,
) -> std::ops::ControlFlow<()> {
    let displays = WEBRTC
        .lock()
        .state_for_transport(transport)
        .map(|state| state.displays.clone())
        .unwrap_or_default();
    let converted = displays
        .iter()
        .map(|display| lumina_core::control::DisplayInfo {
            index: usize::try_from(display.index).unwrap_or(0),
            width: display.width,
            height: display.height,
            name: display.name.clone(),
            primary: display.primary,
        })
        .collect::<Vec<_>>();
    if connection
        .send_control(&ControlMessage::display_list(&converted).encode())
        .await
        .is_err()
    {
        return std::ops::ControlFlow::Break(());
    }
    if message.requests_display_selection()
        && let Some(active) = crate::host::host_granted_selected_display(grant)
        && converted.iter().any(|display| display.index == active)
        && connection
            .send_control(&ControlMessage::observed_display(active).encode())
            .await
            .is_err()
    {
        return std::ops::ControlFlow::Break(());
    }
    std::ops::ControlFlow::Continue(())
}

async fn select_host_display(
    message: &ControlMessage,
    connection: &WebRtcConnection,
    transport: &TransportLease,
    grant: &crate::host::HostGrantSnapshot,
) -> std::ops::ControlFlow<()> {
    match message.parse_select_display() {
        Ok(request) => {
            let index = request.index;
            // Same shared app-host capture state as the QUIC host
            // path: the app-side capture loop polls
            // host_selected_display() and retargets its screen.
            // Without a published display list (the usual app-host
            // case) the app validates the index against its real
            // displays when it applies the selection.
            let display_count = WEBRTC
                .lock()
                .state_for_transport(transport)
                .map(|state| state.displays.len())
                .unwrap_or(0);
            let accepted = crate::host::display_selection_is_valid(index, display_count);
            if accepted {
                if crate::host::host_apply_granted_selected_display(grant, index).is_err() {
                    return std::ops::ControlFlow::Break(());
                }
            } else {
                tracing::warn!(
                    "rejecting out-of-range display selection {index} (have {display_count})"
                );
            }
            if let Some(reply) = ControlMessage::display_selection(&request, accepted)
                && connection.send_control(&reply.encode()).await.is_err()
            {
                return std::ops::ControlFlow::Break(());
            }
        }
        Err(_) => tracing::warn!("invalid display selection on webrtc host"),
    }
    std::ops::ControlFlow::Continue(())
}

pub(super) struct HostMediaAccess {
    pub(super) connection: Arc<WebRtcConnection>,
    pub(super) runtime: Arc<Runtime>,
    pub(super) transport: TransportLease,
    pub(super) encryptor: Arc<Mutex<Encryptor>>,
    pub(super) grant: crate::host::HostGrantSnapshot,
}

pub(super) fn current_host_media() -> Result<HostMediaAccess, LuminaFfiError> {
    // The capture owner is separate from whichever viewer facade is active.
    // Clone before consulting HOST/ENGINE to preserve flat registry lock order.
    let candidates: Vec<_> = WEBRTC
        .lock()
        .sessions
        .values()
        .filter_map(|state| {
            if state.role != Some(WebRtcRole::Host) {
                return None;
            }
            Some(HostMediaAccess {
                connection: state.connection.clone()?,
                runtime: state.runtime.clone()?,
                transport: state.transport.clone()?,
                encryptor: state.encryptor.clone()?,
                grant: state.host_grant.clone()?,
            })
        })
        .collect();
    let mut current = candidates.into_iter().filter(|candidate| {
        crate::host::host_grant_is_current(&candidate.grant)
            && candidate.grant.allows("view")
            && crate::engine::transport_is_current(&candidate.transport)
    });
    let owner = current.next().ok_or(LuminaFfiError::NotInitialized)?;
    if current.next().is_some() {
        return Err(LuminaFfiError::AlreadyConnected);
    }
    Ok(owner)
}

pub(crate) fn webrtc_host_is_connected() -> bool {
    current_host_media().is_ok()
}

pub(crate) fn webrtc_host_send_video_packet(
    mut packet: lumina_core::protocol::VideoPacket,
) -> Result<(), LuminaFfiError> {
    let owner = current_host_media()?;
    lumina_crypto::encrypt_video_packet(&mut owner.encryptor.lock(), &mut packet, &[])
        .map_err(LuminaFfiError::from)?;
    if !crate::host::host_grant_is_current(&owner.grant) {
        return Err(LuminaFfiError::AuthFailed);
    }
    let encoded = packet.encode();
    owner.runtime.block_on(async {
        tokio::select! {
            _ = owner.grant.cancelled() => Err(LuminaFfiError::AuthFailed),
            result = owner.connection.send_video(&encoded) => result.map_err(|_| LuminaFfiError::Transport),
        }
    })
}

pub(crate) fn webrtc_host_send_control(message: &ControlMessage) -> Result<(), LuminaFfiError> {
    let owner = current_host_media()?;
    let payload = message.encode();
    owner.runtime.block_on(async {
        tokio::select! {
            _ = owner.grant.cancelled() => Err(LuminaFfiError::AuthFailed),
            result = owner.connection.send_control(&payload) => result.map_err(|_| LuminaFfiError::Transport),
        }
    })
}
