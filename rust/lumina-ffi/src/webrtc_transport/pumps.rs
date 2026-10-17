//! Viewer-side WebRTC pumps: encoded frames, decoded frames and control.

use std::ops::ControlFlow;

use super::*;

/// What a viewer video pump takes over from the session's WebRTC state.
pub(super) struct VideoPumpClaim {
    pub(super) connection: Arc<WebRtcConnection>,
    pub(super) runtime: Arc<Runtime>,
    pub(super) decryptor: Option<Arc<Mutex<Decryptor>>>,
    pub(super) transport: TransportLease,
    pub(super) stop: Arc<WebRtcPumpStop>,
    pub(super) video_rx: mpsc::Receiver<Vec<u8>>,
}

/// Claims the session's single video receiver for a new pump and installs
/// that pump's stop flag. `pump` names the pump in the refusal log.
pub(super) fn claim_video_pump(
    session: &crate::engine::SessionLease,
    pump: &str,
) -> Result<VideoPumpClaim, LuminaFfiError> {
    if !crate::engine::ENGINE.lock().owns_session(session) {
        return Err(LuminaFfiError::NotInitialized);
    }
    let (connection, runtime, decryptor, transport, stop, video_rx) = {
        let mut registry = WEBRTC.lock();
        let Some(state) = registry.state_for_mut(session) else {
            return Err(LuminaFfiError::NotInitialized);
        };
        let Some(connection) = state.connection.clone() else {
            return Err(LuminaFfiError::NotInitialized);
        };
        // Single active consumer: claim the connection's video receiver
        // before installing a new stop flag, so a rejected second start
        // cannot orphan the running pump's cancellation flag.
        let video_rx = match connection.take_video_receiver() {
            Ok(receiver) => receiver,
            Err(error) => {
                tracing::warn!("webrtc {pump} pump not started: {error}");
                return Err(LuminaFfiError::AlreadyConnected);
            }
        };
        let stop = Arc::new(WebRtcPumpStop::default());
        state.encoded_pump_stop = Some(Arc::clone(&stop));
        (
            connection,
            state.runtime.clone(),
            state.decryptor.clone(),
            state.transport.clone(),
            stop,
            video_rx,
        )
    };
    let Some(runtime) = runtime else {
        return Err(LuminaFfiError::NotInitialized);
    };
    let Some(transport) = transport else {
        return Err(LuminaFfiError::NotInitialized);
    };
    Ok(VideoPumpClaim {
        connection,
        runtime,
        decryptor,
        transport,
        stop,
        video_rx,
    })
}

pub(crate) fn webrtc_start_encoded_frame_pump_for(
    session: crate::engine::SessionLease,
    callback: Box<dyn EncodedPacketCallback>,
    metrics_callback: Box<dyn MetricsCallback>,
) -> Result<(), LuminaFfiError> {
    let VideoPumpClaim {
        connection,
        runtime,
        decryptor,
        transport,
        stop,
        video_rx,
    } = claim_video_pump(&session, "encoded-frame")?;
    let callback: Arc<dyn EncodedPacketCallback> = Arc::from(callback);
    let metrics_callback: Arc<dyn MetricsCallback> = Arc::from(metrics_callback);

    // Preserve encoded packet order. Replacing a pending interframe breaks the
    // decoder's reference chain, so use bounded backpressure instead.
    let (packet_tx, mut packet_rx) =
        mpsc::channel(lumina_transport::latest::ENCODED_QUEUE_CAPACITY);
    let metrics_connection = connection;
    let receive_transport = transport.clone();
    let consumer_stop = Arc::clone(&stop);

    crate::pump_guard::spawn_pump(
        "webrtc-encoded-receive",
        Some(receive_transport.clone()),
        move || {
            let mut video_rx = video_rx;
            // Oversized frames arrive as SCTP-sized chunks; stitch them back
            // together before decoding so the decoder sees whole packets.
            let mut reassembler = FrameReassembler::default();
            let recovery = crate::reference_chain::ChainRecovery::new(
                receive_transport.clone(),
                lumina_core::stage_trace::owner_id(),
            );
            runtime.block_on(async move {
            let mut chain = NativeWebRtcChain::new();
            let mut last_timestamp = None;
            loop {
                if stop.is_stopped() {
                    tracing::info!("webrtc encoded-frame pump stopped by request");
                    break;
                }
                if !crate::engine::transport_is_current(&receive_transport) {
                    break;
                }
                let encoded = tokio::select! {
                    biased;
                    _ = stop.cancelled() => break,
                    bytes = video_rx.recv() => match bytes { Some(bytes) => bytes, None => break },
                };
                if stop.is_stopped() {
                    break;
                }
                if !crate::engine::transport_is_current(&receive_transport) {
                    break;
                }
                let encoded = match reassembler.push(encoded) {
                    ReassemblyOutcome::Pending => continue,
                    ReassemblyOutcome::Complete(frame) => frame,
                    ReassemblyOutcome::Discontinuity { complete } => {
                        if !chain.rejected_access_unit(&recovery) {
                            break;
                        }
                        let Some(frame) = complete else {
                            continue;
                        };
                        frame
                    }
                };
                let mut packet = match lumina_core::protocol::VideoPacket::decode(&encoded) {
                    Ok(packet) => packet,
                    Err(_) => {
                        if !chain.rejected_access_unit(&recovery) {
                            break;
                        }
                        continue;
                    }
                };
                if let Some(decryptor) = decryptor.as_ref() {
                    if !viewer_pump::maybe_decrypt_packet(&mut packet, decryptor) {
                        if !chain.rejected_access_unit(&recovery) {
                            break;
                        }
                        continue;
                    }
                } else if packet.encrypted {
                    if !chain.rejected_access_unit(&recovery) {
                        break;
                    }
                    continue;
                }
                // Keep timestamp rejection at the SAME admission boundary as
                // reference-chain state. A keyframe discarded later cannot
                // authorize its dependents. None admits a valid initial PTS0.
                if last_timestamp.is_some_and(|last| packet.timestamp_us <= last) {
                    if !chain.rejected_access_unit(&recovery) {
                        break;
                    }
                    continue;
                }
                if !chain.admit(packet.keyframe) {
                    recovery.tick();
                    continue;
                }
                let timestamp = packet.timestamp_us;
                tokio::select! {
                    biased;
                    _ = stop.cancelled() => break,
                    result = packet_tx.send(packet) => if result.is_err() { break; },
                }
                // Only successful ordered queue admission advances freshness;
                // cancellation/closed consumer retires this chain instead.
                last_timestamp = Some(timestamp);
            }
        });
        },
    );

    crate::pump_guard::spawn_pump(
        "webrtc-encoded-delivery",
        Some(transport.clone()),
        move || {
            let mut sampler = StreamMetricsSampler::new(0.0);

            while let Some(packet) = packet_rx.blocking_recv() {
                if consumer_stop.is_stopped() || !crate::engine::transport_is_current(&transport) {
                    break;
                }
                sampler.record_queue_depth(
                    packet_rx.len(),
                    lumina_transport::latest::ENCODED_QUEUE_CAPACITY,
                );
                sampler.set_latency_ms(metrics_connection.rtt_ms());
                sampler.record_frame(packet.timestamp_us, packet.payload.len());
                callback.on_packet(LuminaEncodedPacket {
                    width: packet.width,
                    height: packet.height,
                    timestamp_us: packet.timestamp_us,
                    keyframe: packet.keyframe,
                    payload: packet.payload,
                });

                if let Some(snapshot) = sampler.maybe_snapshot(15) {
                    metrics_callback.on_metrics(snapshot.into());
                }
            }
        },
    );
    Ok(())
}

pub(super) struct NativeWebRtcChain {
    pub(super) needs_keyframe: bool,
    pub(super) epoch: u64,
}

impl NativeWebRtcChain {
    pub(super) fn new() -> Self {
        Self {
            needs_keyframe: true,
            epoch: 1,
        }
    }

    pub(super) fn rejected_access_unit(
        &mut self,
        recovery: &Arc<crate::reference_chain::ChainRecovery>,
    ) -> bool {
        if !self.needs_keyframe {
            let Some(epoch) = self.epoch.checked_add(1) else {
                return false;
            };
            self.epoch = epoch;
        }
        self.needs_keyframe = true;
        recovery.broken(self.epoch);
        true
    }

    pub(super) fn admit(&mut self, keyframe: bool) -> bool {
        lumina_transport::latest::accept_encoded_frame(&mut self.needs_keyframe, keyframe)
    }
}

pub(crate) fn webrtc_start_frame_pump_for(
    session: crate::engine::SessionLease,
    frame_callback: Box<dyn FrameCallback>,
    metrics_callback: Box<dyn MetricsCallback>,
) -> Result<(), LuminaFfiError> {
    let VideoPumpClaim {
        connection,
        runtime,
        decryptor,
        transport,
        stop,
        video_rx,
    } = claim_video_pump(&session, "frame")?;
    let frame_callback: Arc<dyn FrameCallback> = Arc::from(frame_callback);
    let metrics_callback: Arc<dyn MetricsCallback> = Arc::from(metrics_callback);

    #[cfg(not(feature = "software-decode"))]
    {
        let _ = (
            connection,
            runtime,
            decryptor,
            transport,
            frame_callback,
            metrics_callback,
            video_rx,
            stop,
        );
        Err(LuminaFfiError::InvalidInput(
            "decoded WebRTC video is not compiled into this build".into(),
        ))
    }

    #[cfg(feature = "software-decode")]
    {
        crate::pump_guard::spawn_pump("webrtc-video-decode", Some(transport.clone()), move || {
            let Some(negotiated_codec) = crate::ENGINE
                .lock()
                .with_session(&session, |state| state.negotiated_caps.video_codec)
            else {
                return;
            };
            let Ok(mut decoder) = VideoDecoder::try_new(negotiated_codec) else {
                tracing::error!(
                    "failed to create webrtc software {:?} decoder",
                    negotiated_codec
                );
                return;
            };
            let mut pump_state = viewer_pump::DecodePumpState::for_session(transport.session());
            let recovery = crate::reference_chain::ChainRecovery::new(
                transport.clone(),
                pump_state.trace_owner,
            );
            let mut chain = NativeWebRtcChain::new();
            let mut video_rx = video_rx;
            // Reassemble SCTP-sized chunks back into whole frames before decode
            // (mirrors the encoded-frame pump above).
            let mut reassembler = FrameReassembler::default();
            runtime.block_on(async move {
            loop {
                if stop.is_stopped() {
                    tracing::info!("webrtc frame pump stopped by request");
                    break;
                }
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
                let encoded = tokio::select! {
                    biased;
                    _ = stop.cancelled() => break,
                    bytes = video_rx.recv() => match bytes { Some(bytes) => bytes, None => break },
                };
                if stop.is_stopped() {
                    break;
                }
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
                let encoded = match reassembler.push(encoded) {
                    ReassemblyOutcome::Pending => continue,
                    ReassemblyOutcome::Complete(frame) => frame,
                    ReassemblyOutcome::Discontinuity { complete } => {
                        if !chain.rejected_access_unit(&recovery) {
                            break;
                        }
                        let Some(frame) = complete else {
                            continue;
                        };
                        frame
                    }
                };
                let mut packet = match lumina_core::protocol::VideoPacket::decode(&encoded) {
                    Ok(packet) => packet,
                    Err(_) => {
                        if !chain.rejected_access_unit(&recovery) {
                            break;
                        }
                        continue;
                    }
                };
                // Authenticate the complete AU before trusting its keyframe header.
                // Pending fragments and buffered decode are not known gaps; discarded
                // partials have already invalidated this exact chain above.
                let authenticated = if let Some(decryptor) = decryptor.as_deref() {
                    viewer_pump::maybe_decrypt_packet(&mut packet, decryptor)
                } else {
                    !packet.encrypted
                };
                if !authenticated {
                    if !chain.rejected_access_unit(&recovery) {
                        break;
                    }
                    continue;
                }
                if !chain.admit(packet.keyframe) {
                    recovery.tick();
                    continue;
                }
                let _ = crate::pumps::decode_owned_video_packet(
                    crate::pumps::DecodePacketContext {
                        epoch: chain.epoch,
                        transport_latency_ms: Some(connection.rtt_ms()),
                    },
                    &mut packet,
                    &mut decoder,
                    &frame_callback,
                    Some(&metrics_callback),
                    &mut pump_state,
                    &recovery,
                );
            }
        });
        });
        Ok(())
    }
}

pub(crate) fn webrtc_start_control_pump_for(
    session: crate::engine::SessionLease,
    clipboard_callback: Box<dyn ClipboardCallback>,
    file_callback: Box<dyn FileTransferCallback>,
    collab_callback: Box<dyn CollabCallback>,
    audio_callback: Box<dyn AudioCallback>,
    chat_callback: Box<dyn ChatCallback>,
) -> Result<(), LuminaFfiError> {
    let ControlPumpClaim {
        connection,
        runtime,
        transport,
        stop,
        file_tasks,
        file_sender,
    } = claim_control_pump(
        &session,
        ControlCallbacks {
            clipboard: Arc::from(clipboard_callback),
            file: Arc::from(file_callback),
            collab: Arc::from(collab_callback),
            audio: Arc::from(audio_callback),
            chat: Arc::from(chat_callback),
        },
    )?;
    crate::pump_guard::spawn_pump("webrtc-control", Some(transport.clone()), move || {
        runtime.block_on(async move {
            #[cfg(feature = "audio-encode")]
            let mut audio_decoder = crate::audio::SessionAudioDecoder::default();

            loop {
                if stop.is_stopped() {
                    tracing::info!("webrtc control pump stopped by request");
                    break;
                }
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
                let payload = tokio::select! {
                    biased;
                    _ = stop.cancelled() => break,
                    payload = connection.recv_control() => match payload { Ok(bytes) => bytes, Err(_) => break },
                };
                if stop.is_stopped() { break; }
                // A data-channel receive can complete after disconnect. The
                // transport lease, not the process-global WEBRTC callback
                // slots, decides whether this message is still admissible.
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
                let message = match ControlMessage::decode(&payload) {
                    Ok(message) => message,
                    Err(_) => continue,
                };
                let receiver = ControlReceiver {
                    session: &session,
                    transport: &transport,
                    file_tasks: &file_tasks,
                    file_sender: file_sender.as_ref(),
                    #[cfg(feature = "audio-encode")]
                    audio_decoder: &mut audio_decoder,
                };
                if receiver.dispatch(message).await.is_break() {
                    break;
                }
            }
            file_tasks.interrupt_transport(transport.generation());
            #[cfg(unix)]
            if file_tasks.retire_folder_transport(transport.generation()).await.is_err() {
                tracing::warn!("Owned folder cleanup is still finishing after WebRTC retirement");
            }
            file_tasks.notify();
        });
    });
    Ok(())
}

/// The callbacks a viewer control pump delivers its messages to.
pub(super) struct ControlCallbacks {
    pub(super) clipboard: Arc<dyn ClipboardCallback>,
    pub(super) file: Arc<dyn FileTransferCallback>,
    pub(super) collab: Arc<dyn CollabCallback>,
    pub(super) audio: Arc<dyn AudioCallback>,
    pub(super) chat: Arc<dyn ChatCallback>,
}

/// What the viewer control pump takes over from the session.
pub(super) struct ControlPumpClaim {
    pub(super) connection: Arc<WebRtcConnection>,
    pub(super) runtime: Arc<Runtime>,
    pub(super) transport: TransportLease,
    pub(super) stop: Arc<WebRtcPumpStop>,
    pub(super) file_tasks: Arc<crate::file_tasks::FileTasks>,
    pub(super) file_sender: Option<crate::file_api::FileControlSender>,
}

/// Installs the control callbacks and a stop flag for the session's single
/// control pump, and binds file transfers to its file callback.
pub(super) fn claim_control_pump(
    session: &crate::engine::SessionLease,
    callbacks: ControlCallbacks,
) -> Result<ControlPumpClaim, LuminaFfiError> {
    if !crate::engine::ENGINE.lock().owns_session(session) {
        return Err(LuminaFfiError::NotInitialized);
    }
    let ControlCallbacks {
        clipboard: clipboard_callback,
        file: file_callback,
        collab: collab_callback,
        audio: audio_callback,
        chat: chat_callback,
    } = callbacks;
    let (connection, runtime, transport, stop) = {
        let mut registry = WEBRTC.lock();
        let Some(state) = registry.state_for_mut(session) else {
            return Err(LuminaFfiError::NotInitialized);
        };
        if state.control_pump_stop.is_some() {
            return Err(LuminaFfiError::AlreadyConnected);
        }
        state.clipboard_callback = Some(clipboard_callback);
        state.file_callback = Some(file_callback.clone());
        state.collab_callback = Some(collab_callback);
        state.audio_callback = Some(audio_callback);
        state.chat_callback = Some(chat_callback);
        let stop = Arc::new(WebRtcPumpStop::default());
        state.control_pump_stop = Some(Arc::clone(&stop));
        (
            state.connection.clone(),
            state.runtime.clone(),
            state.transport.clone(),
            stop,
        )
    };
    let Some(connection) = connection else {
        return Err(LuminaFfiError::NotInitialized);
    };
    let Some(runtime) = runtime else {
        return Err(LuminaFfiError::NotInitialized);
    };
    let Some(transport) = transport else {
        return Err(LuminaFfiError::NotInitialized);
    };

    let file_tasks = crate::engine::ENGINE
        .lock()
        .with_session(session, |state| state.file_tasks.clone())
        .ok_or(LuminaFfiError::NotInitialized)?;
    file_tasks.set_callback(file_callback);
    let file_sender = crate::file_api::FileControlSender::capture(session).ok();
    Ok(ControlPumpClaim {
        connection,
        runtime,
        transport,
        stop,
        file_tasks,
        file_sender,
    })
}

/// One control pump's view of its session while it dispatches a message.
pub(super) struct ControlReceiver<'a> {
    pub(super) session: &'a crate::engine::SessionLease,
    pub(super) transport: &'a TransportLease,
    pub(super) file_tasks: &'a crate::file_tasks::FileTasks,
    pub(super) file_sender: Option<&'a crate::file_api::FileControlSender>,
    #[cfg(feature = "audio-encode")]
    pub(super) audio_decoder: &'a mut crate::audio::SessionAudioDecoder,
}

impl ControlReceiver<'_> {
    /// Delivers one control message to the session's callbacks and file
    /// tasks. `Break` ends the pump: the session state or the reply path
    /// is gone.
    pub(super) async fn dispatch(self, message: ControlMessage) -> ControlFlow<()> {
        let (clipboard, collab, audio, chat) = {
            let registry = WEBRTC.lock();
            let Some(state) = registry.state_for_transport(self.transport) else {
                return ControlFlow::Break(());
            };
            (
                state.clipboard_callback.clone(),
                state.collab_callback.clone(),
                state.audio_callback.clone(),
                state.chat_callback.clone(),
            )
        };

        #[cfg(unix)]
        if let Some(result) = self
            .file_tasks
            .route_folder_message(self.transport, &message)
            .await
        {
            if result.is_err() {
                return ControlFlow::Break(());
            }
            return ControlFlow::Continue(());
        }
        match message.kind {
            MSG_CLIPBOARD => {
                if let (Some(callback), Ok(payload)) = (clipboard, message.parse_clipboard()) {
                    crate::dispatch_clipboard_payload(&callback, payload);
                }
            }
            MSG_DISPLAY_LIST => {
                if let Ok(displays) = message.parse_display_list() {
                    let converted = displays.iter().map(crate::to_lumina_display).collect();
                    let mut registry = WEBRTC.lock();
                    let Some(state) = registry.state_for_transport_mut(self.transport) else {
                        return ControlFlow::Break(());
                    };
                    state.displays = converted;
                    // Complete a pending fetch_displays() request.
                    if let Some(sender) = state.pending_display_response.take() {
                        let _ = sender.send(state.displays.clone());
                    }
                }
            }
            MSG_COLLAB_CURSOR => {
                if let (Some(callback), Ok(payload)) = (collab, message.parse_collab_cursor()) {
                    callback.on_cursor(
                        payload.participant_id,
                        payload.name,
                        payload.x,
                        payload.y,
                        payload.active,
                    );
                }
            }
            MSG_COLLAB_PARTICIPANT => {
                if let (Some(callback), Ok(payload)) = (collab, message.parse_collab_participant())
                {
                    callback.on_participant(payload.participant_id, payload.name, payload.joined);
                }
            }
            MSG_AUDIO_FRAME => {
                let audio_enabled = crate::ENGINE
                    .lock()
                    .with_session(self.session, |state| state.audio_enabled)
                    .unwrap_or(false);
                if audio_enabled {
                    if let (Some(callback), Ok(payload)) = (audio, message.parse_audio_frame()) {
                        #[cfg(feature = "audio-encode")]
                        let samples = self
                            .audio_decoder
                            .decode(payload.sample_rate, payload.channels, &payload.samples)
                            .unwrap_or(payload.samples);
                        #[cfg(not(feature = "audio-encode"))]
                        let samples = payload.samples.clone();
                        callback.on_audio_frame(
                            payload.timestamp_us,
                            payload.sample_rate,
                            payload.channels,
                            samples,
                        );
                    }
                }
            }
            MSG_CHAT => {
                if let (Some(callback), Ok(payload)) = (chat, message.parse_chat()) {
                    callback.on_chat(payload.text, payload.from_host, payload.timestamp_us);
                }
            }
            MSG_FILE_START => {
                if let (Some(sender), Ok(start)) = (self.file_sender, message.parse_file_start()) {
                    let response = self.file_tasks.receive_start(self.transport, &start);
                    if sender
                        .send_async(ControlMessage::file_transfer_response(&response))
                        .await
                        .is_err()
                    {
                        return ControlFlow::Break(());
                    }
                }
            }
            MSG_FILE_CHUNK => {
                if let (Some(sender), Ok((id, offset, eof, data))) =
                    (self.file_sender, message.parse_file_chunk())
                {
                    let response =
                        self.file_tasks
                            .receive_chunk(self.transport, &id, offset, eof, &data);
                    if sender
                        .send_async(ControlMessage::file_transfer_response(&response))
                        .await
                        .is_err()
                    {
                        return ControlFlow::Break(());
                    }
                }
            }
            MSG_FILE_ACK => {
                if let Ok(response) = message.parse_file_transfer_response() {
                    self.file_tasks.response(self.transport, response);
                }
            }
            lumina_core::control::MSG_FILE_CANCEL => {
                if let (Some(sender), Ok(cancel)) =
                    (self.file_sender, message.parse_file_transfer_cancel())
                {
                    let response = self
                        .file_tasks
                        .receive_cancel(self.transport, &cancel.transfer_id);
                    if sender
                        .send_async(ControlMessage::file_transfer_response(&response))
                        .await
                        .is_err()
                    {
                        return ControlFlow::Break(());
                    }
                }
            }
            MSG_DIR_LIST => {
                if let Ok(listing) = message.parse_dir_list() {
                    #[cfg(unix)]
                    self.file_tasks
                        .observe_folder_capability(self.transport, listing.folder_transfer.clone());
                    if let Some(sender) = WEBRTC
                        .lock()
                        .state_for_transport_mut(self.transport)
                        .and_then(|state| state.pending_directory_response.take())
                    {
                        let _ = sender.send(listing);
                    }
                }
            }
            _ => {}
        }
        ControlFlow::Continue(())
    }
}
