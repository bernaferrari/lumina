//! The explicit native viewer session object and its owned operations.

use super::*;

/// Explicit native viewer ownership for callers that need more than the
/// historical process-wide active-session facade.
///
/// Legacy exports remain available for compatibility, but new callers can
/// retain this object and address one registry-owned session without selecting
/// whichever session was most recently activated by another caller. Dropping
/// the object closes only its own session and invalidates its workers.
#[derive(uniffi::Object)]
pub struct NativeViewerSession {
    pub(super) lease: crate::engine::SessionLease,
    pub(super) video_recovery: Arc<crate::video_recovery::RecoveryGate>,
}

#[uniffi::export]
impl NativeViewerSession {
    #[uniffi::constructor]
    pub fn open(
        session_id: String,
        relay_endpoint: Option<String>,
        capabilities_json: String,
    ) -> Result<Arc<Self>, LuminaFfiError> {
        if session_id.trim().is_empty() || session_id.len() > 256 {
            return Err(LuminaFfiError::InvalidInput(
                "session id must be non-empty and bounded".into(),
            ));
        }
        let lease = ENGINE.lock().create_session();
        if let Err(error) =
            configure_session(&lease, session_id, relay_endpoint, &capabilities_json)
        {
            let _ = ENGINE.lock().close_session(&lease);
            return Err(error);
        }
        Ok(Arc::new(Self {
            lease,
            video_recovery: Arc::new(crate::video_recovery::RecoveryGate::default()),
        }))
    }

    /// Snapshot this viewer's latest decoded RGBA frame. Encoding belongs to
    /// the platform saver; the returned stride always describes raw pixels.
    pub fn capture_screenshot(&self) -> Result<crate::types::LuminaVideoFrame, LuminaFfiError> {
        let frame = ENGINE
            .lock()
            .with_session(&self.lease, |state| state.last_frame.clone())
            .flatten()
            .ok_or(LuminaFfiError::NotInitialized)?;
        crate::control_api::validate_screenshot_frame(&frame)?;
        Ok((*frame).clone())
    }

    /// Connect this exact session without changing the active legacy facade.
    pub fn connect(&self) -> Result<(), LuminaFfiError> {
        connect_for_session(self.lease.clone())
    }

    /// Admit one asynchronous keyframe request for this viewer. Bursts are
    /// coalesced; retirement cancels queued work without selecting a new peer.
    pub fn request_video_recovery(&self) -> Result<(), LuminaFfiError> {
        crate::video_recovery::request(&self.lease, &self.video_recovery)
    }

    /// Close only this session. A stale handle returns the normal typed
    /// NotInitialized error rather than affecting a replacement session.
    pub fn disconnect(&self) -> Result<(), LuminaFfiError> {
        crate::companion_api::clear_pending_companion_for_session(
            &self.lease,
            self.lease.generation(),
            "session disconnected",
        );
        #[cfg(feature = "webrtc")]
        crate::webrtc_transport::disconnect_for_session(&self.lease);
        crate::tunnel::clear_tunnels_for(&self.lease);
        crate::vpn::clear_vpn_for(&self.lease);
        let mut registry = ENGINE.lock();
        if !registry.close_session(&self.lease) {
            return Err(LuminaFfiError::NotInitialized);
        }
        Ok(())
    }

    /// Make this session the target of legacy free functions. This is an
    /// explicit compatibility operation; handle methods do not require it.
    pub fn activate(&self) -> Result<(), LuminaFfiError> {
        ENGINE
            .lock()
            .activate_session(&self.lease)
            .then_some(())
            .ok_or(LuminaFfiError::NotInitialized)
    }

    pub fn generation(&self) -> u64 {
        self.lease.generation()
    }

    pub fn is_active(&self) -> bool {
        let registry = ENGINE.lock();
        registry.owns_session(&self.lease)
    }

    pub fn is_connected(&self) -> bool {
        #[cfg(feature = "webrtc")]
        if crate::webrtc_transport::is_connected_for(&self.lease) {
            return true;
        }
        ENGINE
            .lock()
            .with_session(&self.lease, |state| {
                state.connection.is_connected()
                    && (state.negotiated_caps.transport != TransportKind::Quic
                        || state
                            .quic_connection
                            .as_ref()
                            .is_some_and(|peer| !peer.is_closed()))
            })
            .unwrap_or(false)
    }

    /// Scoped to this handle, even when another viewer is the active facade.
    pub fn connected_endpoint(&self) -> Option<String> {
        ENGINE
            .lock()
            .with_session(&self.lease, authenticated_quic_endpoint)
            .flatten()
    }

    pub fn negotiated_video_codec(&self) -> Option<String> {
        self.is_connected()
            .then(|| {
                ENGINE.lock().with_session(&self.lease, |state| {
                    match state.negotiated_caps.video_codec {
                        VideoCodec::Av1 => "AV1",
                        VideoCodec::Vp9 => "VP9",
                        VideoCodec::Vp8 => "VP8",
                        VideoCodec::H265 => "H265",
                        VideoCodec::H264 => "H264",
                    }
                    .to_owned()
                })
            })
            .flatten()
    }

    pub fn fetch_displays(&self) -> Result<Vec<LuminaDisplay>, LuminaFfiError> {
        #[cfg(feature = "webrtc")]
        if crate::webrtc_transport::is_connected_for(&self.lease) {
            return crate::webrtc_transport::fetch_displays_for(&self.lease);
        }
        fetch_displays_for(&self.lease)
    }

    pub fn send_chat(&self, text: String) -> Result<(), LuminaFfiError> {
        dispatch_control_message_for(&self.lease, ControlMessage::chat(text, false))
    }

    pub fn send_whiteboard(&self, paths_json: String) -> Result<(), LuminaFfiError> {
        let paths: Vec<lumina_core::control::WhiteboardPath> =
            serde_json::from_str(&paths_json).map_err(|_| LuminaFfiError::Transport)?;
        dispatch_control_message_for(&self.lease, ControlMessage::whiteboard(&paths))
    }

    pub fn request_switch_sides(&self) -> Result<(), LuminaFfiError> {
        dispatch_control_message_for(&self.lease, ControlMessage::switch_sides())?;
        ENGINE
            .lock()
            .with_session_mut(&self.lease, |state| {
                state.switched_sides = !state.switched_sides
            })
            .ok_or(LuminaFfiError::NotInitialized)
    }

    pub fn send_session_transfer(
        &self,
        transfer_id: String,
        from_device: String,
        to_device: String,
        message: Option<String>,
    ) -> Result<(), LuminaFfiError> {
        dispatch_control_message_for(
            &self.lease,
            ControlMessage::session_transfer(&lumina_core::control::SessionTransferPayload {
                transfer_id,
                from_device,
                to_device,
                message,
            }),
        )
    }

    pub fn start_vpn_tunnel(&self, config_json: String) -> Result<(), LuminaFfiError> {
        crate::vpn::start_vpn_tunnel_for(&self.lease, config_json)
    }

    pub fn stop_vpn_tunnel(&self) -> Result<(), LuminaFfiError> {
        crate::vpn::stop_vpn_tunnel_for(&self.lease)
    }

    pub fn tcp_tunnel_open(&self, local_port: u16) -> Result<String, LuminaFfiError> {
        crate::tunnel::tcp_tunnel_open_for(&self.lease, local_port)
    }

    pub fn tcp_tunnel_close(&self, tunnel_id: String) -> Result<(), LuminaFfiError> {
        crate::tunnel::tcp_tunnel_close_for(&self.lease, tunnel_id)
    }

    pub fn tcp_tunnel_list(&self) -> Result<Vec<String>, LuminaFfiError> {
        crate::tunnel::tcp_tunnel_list_for(&self.lease)
    }
}

#[cfg(any(feature = "mobile-vpx-decode", feature = "software-decode"))]
#[uniffi::export]
impl NativeViewerSession {
    pub fn create_mobile_video_decoder(
        &self,
    ) -> Result<Arc<crate::NativeMobileVideoDecoder>, LuminaFfiError> {
        crate::NativeMobileVideoDecoder::for_owner(self.lease.clone())
    }
}

#[cfg(feature = "webrtc")]
#[uniffi::export]
impl NativeViewerSession {
    pub fn webrtc_connect_viewer(
        &self,
        signaling_url: String,
        session_id: String,
        session_token: Option<String>,
        cert_path: String,
        stun_url: Option<String>,
    ) -> Result<(), LuminaFfiError> {
        self.require_session_id(&session_id)?;
        crate::webrtc_transport::webrtc_connect_viewer_for(
            self.lease.clone(),
            signaling_url,
            session_id,
            session_token,
            cert_path,
            stun_url,
        )
    }

    pub fn webrtc_connect_host(
        &self,
        signaling_url: String,
        session_id: String,
        session_token: Option<String>,
        stun_url: Option<String>,
    ) -> Result<(), LuminaFfiError> {
        self.require_session_id(&session_id)?;
        crate::webrtc_transport::webrtc_connect_host_for(
            self.lease.clone(),
            signaling_url,
            session_id,
            session_token,
            stun_url,
        )
    }

    pub fn webrtc_disconnect(&self) -> Result<(), LuminaFfiError> {
        self.require_session_id_alive()?;
        crate::webrtc_transport::disconnect_for_session(&self.lease);
        Ok(())
    }

    pub fn webrtc_is_connected(&self) -> bool {
        crate::webrtc_transport::is_connected_for(&self.lease)
    }

    pub fn webrtc_stop_pumps(&self) {
        crate::webrtc_transport::stop_pumps_for(&self.lease);
    }

    pub fn webrtc_start_encoded_frame_pump(
        &self,
        callback: Box<dyn EncodedPacketCallback>,
        metrics_callback: Box<dyn MetricsCallback>,
    ) -> Result<(), LuminaFfiError> {
        crate::webrtc_transport::webrtc_start_encoded_frame_pump_for(
            self.lease.clone(),
            callback,
            metrics_callback,
        )
    }

    pub fn webrtc_start_frame_pump(
        &self,
        frame_callback: Box<dyn FrameCallback>,
        metrics_callback: Box<dyn MetricsCallback>,
    ) -> Result<(), LuminaFfiError> {
        crate::webrtc_transport::webrtc_start_frame_pump_for(
            self.lease.clone(),
            frame_callback,
            metrics_callback,
        )
    }

    pub fn webrtc_start_control_pump(
        &self,
        clipboard_callback: Box<dyn ClipboardCallback>,
        file_callback: Box<dyn FileTransferCallback>,
        collab_callback: Box<dyn CollabCallback>,
        audio_callback: Box<dyn AudioCallback>,
        chat_callback: Box<dyn ChatCallback>,
    ) -> Result<(), LuminaFfiError> {
        crate::webrtc_transport::webrtc_start_control_pump_for(
            self.lease.clone(),
            clipboard_callback,
            file_callback,
            collab_callback,
            audio_callback,
            chat_callback,
        )
    }
}

#[uniffi::export]
impl NativeViewerSession {
    pub fn displays(&self) -> Result<Vec<LuminaDisplay>, LuminaFfiError> {
        #[cfg(feature = "webrtc")]
        if crate::webrtc_transport::is_connected_for(&self.lease) {
            return crate::webrtc_transport::get_displays_for(&self.lease);
        }
        ENGINE
            .lock()
            .with_session(&self.lease, |state| state.displays.clone())
            .ok_or(LuminaFfiError::NotInitialized)
    }

    pub fn set_credential(&self, credential: Option<String>) -> Result<(), LuminaFfiError> {
        ENGINE
            .lock()
            .with_session_mut(&self.lease, |state| {
                state.set_credential(credential.map(String::into_bytes));
            })
            .ok_or(LuminaFfiError::NotInitialized)
    }

    /// Send serialized semantic input through this handle's control stream.
    /// The legacy free function remains available, but cannot accidentally be
    /// used here because the captured lease is required at dispatch time.
    pub fn send_input(&self, serialized: String) -> Result<(), LuminaFfiError> {
        crate::engine::dispatch_control_message_for(&self.lease, ControlMessage::input(&serialized))
    }

    pub fn send_text_input(&self, text: String) -> Result<(), LuminaFfiError> {
        let payload = serde_json::json!({ "type": "text", "text": text }).to_string();
        self.send_input(payload)
    }

    pub fn send_power_action(&self, action: String) -> Result<(), LuminaFfiError> {
        dispatch_control_message_for(&self.lease, ControlMessage::power_action(&action))
    }

    pub fn send_stream_config(
        &self,
        max_width: u32,
        max_height: u32,
        bitrate_kbps: u32,
        max_fps: u32,
        color_space: String,
    ) -> Result<(), LuminaFfiError> {
        dispatch_control_message_for(
            &self.lease,
            ControlMessage::stream_config(&StreamConfigPayload {
                max_width,
                max_height,
                bitrate_kbps,
                max_fps,
                color_space,
            }),
        )
    }

    pub fn send_clipboard(&self, text: String) -> Result<(), LuminaFfiError> {
        dispatch_control_message_for(&self.lease, ControlMessage::clipboard(text))
    }

    pub fn send_clipboard_payload(
        &self,
        text: Option<String>,
        mime_type: Option<String>,
        image_data: Option<Vec<u8>>,
    ) -> Result<(), LuminaFfiError> {
        let payload = crate::control_api::build_clipboard_payload(text, mime_type, image_data)?;
        dispatch_control_message_for(&self.lease, ControlMessage::clipboard_payload(&payload))
    }

    pub fn send_collab_cursor(
        &self,
        participant_id: String,
        name: String,
        x: f32,
        y: f32,
        active: bool,
    ) -> Result<(), LuminaFfiError> {
        dispatch_control_message_for(
            &self.lease,
            ControlMessage::collab_cursor(&CollabCursorPayload {
                participant_id,
                name,
                x,
                y,
                active,
            }),
        )
    }

    pub fn set_reverse_scroll(&self, enabled: bool) -> Result<(), LuminaFfiError> {
        dispatch_control_message_for(&self.lease, ControlMessage::set_scroll_dir(enabled))
    }

    pub fn start_audio(&self) -> Result<(), LuminaFfiError> {
        ENGINE
            .lock()
            .with_session_mut(&self.lease, |state| state.audio_enabled = true)
            .ok_or(LuminaFfiError::NotInitialized)
    }

    pub fn stop_audio(&self) -> Result<(), LuminaFfiError> {
        ENGINE
            .lock()
            .with_session_mut(&self.lease, |state| state.audio_enabled = false)
            .ok_or(LuminaFfiError::NotInitialized)
    }

    pub fn send_audio(&self, samples: Vec<u8>) -> Result<(), LuminaFfiError> {
        let enabled = ENGINE
            .lock()
            .with_session(&self.lease, |state| state.audio_enabled)
            .ok_or(LuminaFfiError::NotInitialized)?;
        if !enabled {
            return Ok(());
        }
        let timestamp_us = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_micros() as u64)
            .unwrap_or(0);
        dispatch_control_message_for(
            &self.lease,
            ControlMessage::audio_frame(&AudioFramePayload {
                timestamp_us,
                sample_rate: 48_000,
                channels: 1,
                samples,
            }),
        )
    }

    pub fn send_viewer_video(
        &self,
        width: u32,
        height: u32,
        timestamp_us: u64,
        keyframe: bool,
        payload: Vec<u8>,
    ) -> Result<(), LuminaFfiError> {
        dispatch_control_message_for(
            &self.lease,
            ControlMessage::viewer_video(&ViewerVideoPayload {
                width,
                height,
                timestamp_us,
                keyframe,
                payload,
            }),
        )
    }

    pub fn fetch_remote_directory(
        &self,
        path: String,
    ) -> Result<LuminaRemoteDirListing, LuminaFfiError> {
        crate::file_api::fetch_remote_directory_for(&self.lease, path)
    }

    pub fn request_remote_file_download(&self, path: String) -> Result<String, LuminaFfiError> {
        crate::file_api::request_remote_file_download_for(&self.lease, path)
    }

    pub fn request_remote_folder_download(
        &self,
        path: String,
        cache_directory: String,
    ) -> Result<String, LuminaFfiError> {
        crate::file_api::request_remote_folder_download_for(&self.lease, path, cache_directory)
    }

    pub fn upload_folder(
        &self,
        path: String,
        destination: String,
    ) -> Result<String, LuminaFfiError> {
        crate::file_api::upload_folder_for(&self.lease, path, destination)
    }

    pub fn start_file_transfer(
        &self,
        path: String,
        direction: String,
        remote_path: Option<String>,
    ) -> Result<String, LuminaFfiError> {
        crate::file_api::start_file_transfer_for(&self.lease, path, direction, remote_path)
    }

    pub fn file_transfers(&self) -> Result<Vec<crate::types::LuminaFileTransfer>, LuminaFfiError> {
        crate::file_api::file_transfers_for(&self.lease)
    }

    pub fn cancel_file_transfer(&self, transfer_id: String) -> Result<(), LuminaFfiError> {
        crate::file_api::cancel_file_transfer_for(&self.lease, transfer_id)
    }

    /// Send a semantic desktop action through this session's control stream.
    /// The legacy companion export remains active-session based for old
    /// bindings; handle callers must retain the session lease while waiting
    /// for the correlated response.
    pub fn desktop_companion_request(&self, action_json: String) -> String {
        crate::companion_api::companion_request_for(&self.lease, action_json)
    }

    /// Select a display through this session rather than the process-wide
    /// compatibility facade.
    pub fn select_display(&self, index: u32) -> Result<(), LuminaFfiError> {
        let display_index = usize::try_from(index).map_err(|_| LuminaFfiError::Transport)?;
        dispatch_control_message_for(&self.lease, ControlMessage::select_display(display_index))
    }

    /// Host keyframe timestamp, or zero if the host selected the display but could not publish a picture.
    pub fn select_display_confirmed(
        &self,
        index: u32,
        display_name: String,
    ) -> Result<u64, LuminaFfiError> {
        crate::display_selection_api::select_display(&self.lease, index, display_name)
    }

    /// Register and start the decoded frame pump for this exact session.
    ///
    /// The callback is retained by the owning session state and every worker
    /// admission check uses this handle's lease, never the legacy active
    /// session facade.
    pub fn start_frame_pump(&self, callback: Box<dyn FrameCallback>) -> Result<(), LuminaFfiError> {
        crate::pumps::start_frame_pump_for(self.lease.clone(), callback)
    }

    /// Register and start the encoded frame pump for this exact session.
    pub fn start_encoded_frame_pump(
        &self,
        callback: Box<dyn EncodedPacketCallback>,
    ) -> Result<(), LuminaFfiError> {
        crate::pumps::start_encoded_frame_pump_for(self.lease.clone(), callback)
    }

    /// Register metrics delivery for this exact session.
    pub fn start_metrics_pump(
        &self,
        callback: Box<dyn MetricsCallback>,
    ) -> Result<(), LuminaFfiError> {
        crate::pumps::start_metrics_pump_for(self.lease.clone(), callback)
    }

    pub fn start_cursor_pump(
        &self,
        callback: Box<dyn crate::types::CursorCallback>,
    ) -> Result<(), LuminaFfiError> {
        ENGINE
            .lock()
            .with_session_mut(&self.lease, |state| {
                state.cursor_callback = Some(Arc::from(callback));
            })
            .ok_or(LuminaFfiError::NotInitialized)
    }

    /// Register and start control delivery for this exact session.
    pub fn start_control_pump(
        &self,
        clipboard_callback: Box<dyn ClipboardCallback>,
        file_callback: Box<dyn FileTransferCallback>,
        collab_callback: Box<dyn CollabCallback>,
        audio_callback: Box<dyn AudioCallback>,
        chat_callback: Box<dyn ChatCallback>,
    ) -> Result<(), LuminaFfiError> {
        crate::pumps::start_control_pump_for(
            self.lease.clone(),
            clipboard_callback,
            file_callback,
            collab_callback,
            audio_callback,
            chat_callback,
        )
    }
}

impl NativeViewerSession {
    #[cfg(feature = "webrtc")]
    pub(super) fn require_session_id_alive(&self) -> Result<(), LuminaFfiError> {
        ENGINE
            .lock()
            .owns_session(&self.lease)
            .then_some(())
            .ok_or(LuminaFfiError::NotInitialized)
    }

    #[cfg(feature = "webrtc")]
    pub(super) fn require_session_id(&self, session_id: &str) -> Result<(), LuminaFfiError> {
        let matches = ENGINE
            .lock()
            .with_session(&self.lease, |state| {
                state.session_id.as_deref() == Some(session_id)
            })
            .ok_or(LuminaFfiError::NotInitialized)?;
        if matches {
            Ok(())
        } else {
            Err(LuminaFfiError::InvalidInput(
                "session id does not match the native owner".into(),
            ))
        }
    }
}

impl Drop for NativeViewerSession {
    fn drop(&mut self) {
        crate::companion_api::clear_pending_companion_for_session(
            &self.lease,
            self.lease.generation(),
            "session dropped",
        );
        #[cfg(feature = "webrtc")]
        crate::webrtc_transport::disconnect_for_session(&self.lease);
        crate::tunnel::clear_tunnels_for(&self.lease);
        crate::vpn::clear_vpn_for(&self.lease);
        let _ = ENGINE.lock().close_session(&self.lease);
    }
}
