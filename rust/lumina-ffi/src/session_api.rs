//! Session lifecycle: initialize, connect/disconnect, display enumeration.

use std::future::Future;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;

use lumina_core::capabilities::{CapabilitySet, TransportKind, VideoCodec};
use lumina_core::control::{
    AudioFramePayload, CollabCursorPayload, ControlMessage, StreamConfigPayload,
    ViewerVideoPayload, MSG_DISPLAY_LIST,
};
use lumina_core::session::{SessionConfig, SessionState};
use lumina_crypto::{Decryptor, LABEL_VIDEO_S2C};
use lumina_transport::quic::{QuicClient, QuicConfig};
use lumina_transport::tls;
use parking_lot::Mutex;
use serde::Deserialize;

use crate::errors::LuminaFfiError;
use crate::transport_registry::NativeTransportKind;
use crate::types::{
    AudioCallback, ChatCallback, ClipboardCallback, CollabCallback, EncodedPacketCallback,
    FileTransferCallback, FrameCallback, LuminaDisplay, LuminaRemoteDirListing, MetricsCallback,
};
use crate::{
    client_handshake,
    engine::{
        dispatch_control_message, dispatch_control_message_for, send_control_message,
        to_lumina_display, DEFAULT_HOST, ENGINE,
    },
};

#[derive(Deserialize)]
struct CapabilityJson {
    #[serde(default)]
    host_addr: Option<String>,
    #[serde(default)]
    host_candidates: Vec<String>,
    #[serde(default)]
    cert_path: Option<String>,
    #[serde(default)]
    companion_mode: bool,
}

fn parse_capabilities(capabilities_json: &str) -> (CapabilitySet, CapabilityJson) {
    // shared/test-vectors/capabilities.json pins the Kotlin producer to this
    // schema; a mismatch must at least be visible rather than silently default.
    let caps: CapabilitySet = serde_json::from_str(capabilities_json).unwrap_or_else(|error| {
        tracing::warn!("capabilities JSON did not match CapabilitySet ({error}); using defaults");
        CapabilitySet::default()
    });
    let json: CapabilityJson = serde_json::from_str(capabilities_json).unwrap_or(CapabilityJson {
        host_addr: None,
        host_candidates: Vec::new(),
        cert_path: None,
        companion_mode: false,
    });
    (caps, json)
}

/// The authenticated host's active encoder codec, available after a QUIC
/// connection completes. Mobile decoders must use this instead of the
/// provisional codec supplied at initialize().
#[uniffi::export]
pub fn negotiated_video_codec() -> Option<String> {
    let state = ENGINE.lock();
    state.connection.is_connected().then(|| {
        match state.negotiated_caps.video_codec {
            VideoCodec::Av1 => "AV1",
            VideoCodec::Vp9 => "VP9",
            VideoCodec::Vp8 => "VP8",
            VideoCodec::H265 => "H265",
            VideoCodec::H264 => "H264",
        }
        .to_owned()
    })
}

/// Read only a published, authenticated QUIC peer. The requested address and
/// the winning TLS candidate are not yet proof of a completed session.
fn authenticated_quic_endpoint(state: &crate::engine::EngineState) -> Option<String> {
    if !state.connection.is_connected() || state.negotiated_caps.transport != TransportKind::Quic {
        return None;
    }
    state
        .quic_connection
        .as_ref()
        .filter(|peer| !peer.is_closed())
        .map(|peer| peer.remote_address().to_string())
}

#[uniffi::export]
pub fn connected_endpoint() -> Option<String> {
    authenticated_quic_endpoint(&ENGINE.lock())
}

fn configure_session(
    session: &crate::engine::SessionLease,
    session_id: String,
    relay_endpoint: Option<String>,
    capabilities_json: &str,
) -> Result<(), LuminaFfiError> {
    let (caps, json) = parse_capabilities(capabilities_json);
    let mut registry = ENGINE.lock();
    registry
        .with_session_mut(session, |state| {
            let _ = state.session_manager.create(SessionConfig {
                session_id: session_id.clone(),
                relay_endpoint,
                host_capabilities: caps.clone(),
                client_capabilities: caps.clone(),
            });
            state.session_id = Some(session_id);
            state.negotiated_caps = caps;
            state.companion_mode = json.companion_mode;
            state.host_addr = json.host_addr.as_ref().and_then(|value| value.parse().ok());
            state.host_endpoint = json.host_addr;
            state.host_candidates = json
                .host_candidates
                .into_iter()
                .take(MAX_ENDPOINT_CANDIDATES)
                .collect();
            if let Some(cert_path) = json.cert_path {
                state.cert_path = PathBuf::from(cert_path);
            }
        })
        .ok_or(LuminaFfiError::NotInitialized)
}

#[uniffi::export]
pub fn initialize(session_id: String, relay_endpoint: Option<String>, capabilities_json: String) {
    // `capabilities_json` must contain **Kotlin-agreed** caps (see TransportNegotiation + ConnectToHostUseCase).

    // Initialization is a session replacement boundary.  Wake old companion
    // callers first, then invalidate every native worker/callback lease before
    // publishing the new session configuration.
    crate::companion_api::clear_pending_companion("viewer session replaced");
    #[cfg(feature = "webrtc")]
    if let Some(previous) = ENGINE.lock().current_session() {
        crate::webrtc_transport::disconnect_for_session(&previous);
    }
    let session = ENGINE.lock().replace_session();
    // The legacy API historically had no fallible initialization result. The
    // replacement is always registry-owned here, so configuration cannot fail
    // unless another thread tears it down concurrently; in that case the
    // subsequent connect correctly reports NotInitialized.
    let _ = configure_session(&session, session_id, relay_endpoint, &capabilities_json);
}

/// Explicit native viewer ownership for callers that need more than the
/// historical process-wide active-session facade.
///
/// Legacy exports remain available for compatibility, but new callers can
/// retain this object and address one registry-owned session without selecting
/// whichever session was most recently activated by another caller. Dropping
/// the object closes only its own session and invalidates its workers.
#[derive(uniffi::Object)]
pub struct NativeViewerSession {
    lease: crate::engine::SessionLease,
    video_recovery: Arc<crate::video_recovery::RecoveryGate>,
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
    fn require_session_id_alive(&self) -> Result<(), LuminaFfiError> {
        ENGINE
            .lock()
            .owns_session(&self.lease)
            .then_some(())
            .ok_or(LuminaFfiError::NotInitialized)
    }

    #[cfg(feature = "webrtc")]
    fn require_session_id(&self, session_id: &str) -> Result<(), LuminaFfiError> {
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

#[uniffi::export]
pub fn cert_fingerprint_from_path(cert_path: String) -> Result<String, LuminaFfiError> {
    let cert = tls::load_certificate(&PathBuf::from(cert_path))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    // A 32-byte pin is already the SHA-256 fingerprint (see TrustedCertVerifier).
    if cert.as_ref().len() == 32 {
        return Ok(cert
            .as_ref()
            .iter()
            .map(|byte| format!("{byte:02x}"))
            .collect());
    }
    Ok(lumina_crypto::cert_fingerprint_hex(cert.as_ref()))
}

#[uniffi::export]
pub fn moq_connect() -> Result<(), LuminaFfiError> {
    crate::moq_transport::connect_moq_viewer()
}

/// Set the shared E2EE credential (device password / access code) the viewer
/// will prove during the handshake. `None` => ECDHE-only.
#[uniffi::export]
pub fn set_session_credential(credential: Option<String>) {
    ENGINE
        .lock()
        .set_credential(credential.map(String::into_bytes));
}

/// Snapshot of in-process pipeline stage timings. Not glass-to-glass.
#[uniffi::export]
pub fn pipeline_latency_snapshot_json() -> String {
    lumina_core::pipeline_latency::snapshot_json("viewer-session")
}

/// RAII in-flight-connect guard. `connect()` has many `?` early returns between
/// the gate check and the publish block; dropping this clears
/// the Connecting phase so one failed connect cannot permanently brick
/// future connects with `AlreadyConnected`.
pub(crate) struct ConnectGuard {
    armed: bool,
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

/// Bind the active session's decoder output to a view handle returned by
/// [`create_present_view`]. Unknown or destroyed handles are ignored.
#[uniffi::export]
pub fn attach_present_surface(handle: u64) {
    #[cfg(feature = "software-decode")]
    {
        if crate::present_views::resolve(handle).is_some() {
            crate::presentation::attach_current(handle);
        }
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = handle;
    }
}

#[uniffi::export]
pub fn detach_present_surface() {
    #[cfg(feature = "software-decode")]
    {
        crate::presentation::detach_current();
    }
}

/// Create a native view and return its registry handle (never its pointer),
/// or `0` when the platform has no native present path.
#[uniffi::export]
pub fn create_present_view() -> u64 {
    crate::present_views::create_native()
}

/// Release a view handle. Repeated or stale destroys are no-ops.
#[uniffi::export]
pub fn destroy_present_view(handle: u64) {
    crate::present_views::destroy(handle);
}

/// Host a view inside a platform parent view.
///
/// `parent` is the caller's live `NSView`/`UIView` address, which must stay
/// alive until this call returns; it is borrowed, never retained. An unknown
/// `view` handle is rejected without touching `parent`.
#[uniffi::export]
pub fn attach_present_view_to_parent(view: u64, parent: u64) -> bool {
    let Ok(parent) = usize::try_from(parent) else {
        return false;
    };
    if parent == 0 {
        return false;
    }
    let Some(target) = crate::present_views::resolve(view) else {
        return false;
    };
    // SAFETY: this UniFFI entry point's contract requires a live parent view
    // for the duration of the call.
    unsafe { target.attach_to_parent(parent as *mut std::ffi::c_void) }
}

const MAX_ENDPOINT_CANDIDATES: usize = 4;

async fn resolve_host_endpoints(endpoint: Option<&str>) -> Result<Vec<SocketAddr>, LuminaFfiError> {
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
    addresses.dedup();
    addresses.truncate(MAX_ENDPOINT_CANDIDATES);
    if addresses.is_empty() {
        return Err(LuminaFfiError::ConnectionFailed);
    }
    Ok(addresses)
}

/// Routing hints never replace the trusted certificate. A stale hint cannot
/// erase the saved endpoint, and the bounded pool limits DNS and socket work.
async fn resolve_host_route_candidates(
    endpoint: Option<&str>,
    hints: &[String],
) -> Result<Vec<SocketAddr>, LuminaFfiError> {
    if hints.is_empty() {
        return resolve_host_endpoints(endpoint).await;
    }
    let mut routes = Vec::new();
    // Reserve a route for the saved endpoint even with excess hints.
    let hints = hints.iter().take(MAX_ENDPOINT_CANDIDATES - 1);
    for hint in hints.map(String::as_str).chain(endpoint) {
        if let Ok(addresses) = resolve_host_endpoints(Some(hint)).await {
            for address in addresses {
                if !routes.contains(&address) {
                    routes.push(address);
                    break;
                }
            }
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
struct ConnectRuntime(Option<Arc<tokio::runtime::Runtime>>);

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
        if let Some(runtime) = self.0.take() {
            if let Ok(runtime) = Arc::try_unwrap(runtime) {
                runtime.shutdown_background();
            }
        }
    }
}

const CONNECT_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(12);
const CONNECT_CANCEL_POLL: std::time::Duration = std::time::Duration::from_millis(25);

/// One budget covers every network stage, including peers that establish TLS
/// but never authenticate, acknowledge the session intent, or open video.
async fn connection_step<T, E>(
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
async fn connect_endpoint_candidates<R, T, F, Fut>(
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
    connection_step(deadline, &mut cancelled, async {
        while let Some(attempt) = pending.join_next().await {
            match attempt {
                Ok(Ok(connected)) => return Ok(connected),
                Ok(Err(LuminaFfiError::AuthFailed)) => return Err(LuminaFfiError::AuthFailed),
                _ => {}
            }
        }
        Err(LuminaFfiError::ConnectionFailed)
    })
    .await
}

fn create_viewer_client(
    runtime: &tokio::runtime::Runtime,
    host_addr: SocketAddr,
    cert_der: &[u8],
) -> Result<QuicClient, LuminaFfiError> {
    let _runtime_guard = runtime.enter();
    QuicClient::with_trusted_cert(QuicConfig::client_for(host_addr), &cert_der.to_vec().into())
        .map_err(|_| LuminaFfiError::ConnectionFailed)
}

async fn connect_quic_candidates(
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

#[uniffi::export]
pub fn connect() -> Result<(), LuminaFfiError> {
    // Arm the in-flight flag under the lock BEFORE any network work (including
    // the MoQ delegation, which re-checks via this same flag) so concurrent
    // connects cannot race past the `connected` check.
    let guard = begin_connect()?;
    connect_with_guard(guard)
}

fn connect_for_session(session: crate::engine::SessionLease) -> Result<(), LuminaFfiError> {
    connect_with_guard(begin_connect_for(session)?)
}

fn connect_with_guard(guard: ConnectGuard) -> Result<(), LuminaFfiError> {
    let (session_id, host_endpoint, host_route_hints, cert_path, negotiated_caps) = {
        let state = ENGINE.lock();
        state
            .with_session(&guard.session, |session| {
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
    {
        let mut state = ENGINE.lock();
        if !state.session_is_current(&session, guard.disconnect_epoch) {
            return Err(LuminaFfiError::ConnectionFailed);
        }
        state
            .with_session_mut(&session, |session| {
                session.host_addr = host_candidates.first().copied();
            })
            .ok_or(LuminaFfiError::ConnectionFailed)?;
    }

    if negotiated_caps.transport == TransportKind::Moq {
        // connect_moq_viewer() arms this same in-flight gate itself, so our
        // guard must be dropped before delegating or its begin_connect()
        // deterministically fails with AlreadyConnected. Dropping early loses
        // nothing: `disconnect_epoch` is only consumed by the QUIC path below.
        drop(guard);
        return crate::moq_transport::connect_moq_viewer_for(session);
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
    let latency_ms = connection.rtt_ms();
    let quic_connection = connection.clone();

    let mut control_stream = runtime.block_on(connection_step(
        deadline,
        &mut cancelled,
        connection.open_control_stream(),
    ))?;

    // Authenticated E2EE handshake. The host refuses control if this viewer
    // cannot prove it knows the credential; on success the control stream is
    // switched to AEAD-protected records and a per-session video key is derived.
    let credential = ENGINE.lock().credential_for(&session).unwrap_or_default();
    let video_key = runtime
        .block_on(connection_step(
            deadline,
            &mut cancelled,
            client_handshake(&mut control_stream, &credential),
        ))?
        .key(LABEL_VIDEO_S2C);
    let companion_mode = ENGINE
        .lock()
        .with_session(&session, |session| session.companion_mode)
        .ok_or(LuminaFfiError::ConnectionFailed)?;
    let (selected_video_codec, cursor_negotiated) = if companion_mode {
        runtime.block_on(connection_step(
            deadline,
            &mut cancelled,
            lumina_transport::session_intent::client(&mut control_stream, false),
        ))?;
        (None, false)
    } else {
        let (codec, cursor_negotiated, profile) = runtime.block_on(connection_step(
            deadline,
            &mut cancelled,
            lumina_transport::session_intent::client_with_cursor_codec_and_profile(
                &mut control_stream,
                lumina_core::control::StreamConfigPayload {
                    max_width: negotiated_caps.max_width,
                    max_height: negotiated_caps.max_height,
                    bitrate_kbps: negotiated_caps.bitrate_kbps,
                    max_fps: negotiated_caps.max_fps,
                    color_space: "SRGB".into(),
                },
            ),
        ))?;
        ENGINE.lock().with_session_mut(&session, |session| {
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
    #[cfg(test)]
    connection_close_tests::observe_session_intent();
    let video_stream = if companion_mode {
        None
    } else {
        Some(runtime.block_on(connection_step(
            deadline,
            &mut cancelled,
            connection.accept_video_stream(),
        ))?)
    };
    // Stream configuration is a shared host mutation. The app sends its agreed
    // profile only after explicitly acquiring this session's control lease;
    // a viewer must not silently change the host during read-only connection.

    let display_message = runtime.block_on(connection_step(deadline, &mut cancelled, async {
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
    let (control_sender, control_receiver) = control_stream.into_split();
    // The async-mutex seam: legacy dispatch sends through
    // engine::send_control_message, which queues on this mutex as a runtime
    // task under a bounded timeout instead of blocking FFI threads.
    let control = Arc::new(tokio::sync::Mutex::new(control_sender));

    // Publish the complete connected state atomically into the captured
    // registry-owned session, then release the registry lock before starting
    // any worker that may read it. `ENGINE` remains only the compatibility
    // entry point for the legacy exported API.
    {
        let mut state = ENGINE.lock();
        // Final re-validation under the same hold that publishes: a disconnect
        // that raced the handshake must win, so drop the fresh runtime/streams
        // (locals) instead of resurrecting a torn-down session.
        state
            .with_session_mut(&session, |session| {
                if session.disconnect_epoch != guard.disconnect_epoch {
                    return Err(LuminaFfiError::ConnectionFailed);
                }
                session
                    .session_manager
                    .set_state(&session_id, SessionState::Connected)
                    .map_err(|_| LuminaFfiError::ConnectionFailed)?;
                session.runtime = Some(runtime.clone());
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
            .ok_or(LuminaFfiError::ConnectionFailed)??;
        guard.complete();
    }
    Ok(())
}

#[uniffi::export]
pub fn disconnect() -> Result<(), LuminaFfiError> {
    crate::companion_api::clear_pending_companion("session disconnected");
    crate::moq_transport::clear_moq_flag();
    #[cfg(feature = "webrtc")]
    if let Some(session) = ENGINE.lock().current_session() {
        crate::webrtc_transport::disconnect_for_session(&session);
    }
    let mut state = ENGINE.lock();
    // Invalidate any handshake, decoder, callback, or control worker still in
    // flight before clearing the resources it may have retained.
    state.invalidate_session();
    crate::tunnel::clear_all_tunnels();
    crate::vpn::clear_vpn();
    let runtime = state.runtime.take();
    drop(state);
    // Off the ENGINE lock, and never via Runtime::drop (which waits for
    // blocking tasks and would stall disconnect).
    crate::engine::retire_runtime(runtime);
    Ok(())
}

#[uniffi::export]
pub fn get_displays() -> Vec<LuminaDisplay> {
    #[cfg(feature = "webrtc")]
    if crate::webrtc_transport::is_connected() {
        return crate::webrtc_transport::get_displays();
    }
    ENGINE.lock().displays.clone()
}

#[uniffi::export]
pub fn fetch_displays() -> Result<Vec<LuminaDisplay>, LuminaFfiError> {
    #[cfg(feature = "webrtc")]
    if crate::webrtc_transport::is_connected() {
        return crate::webrtc_transport::fetch_displays();
    }
    let (runtime, control, response) = {
        let mut state = ENGINE.lock();
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let control = state
            .control_stream
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let (sender, response) = std::sync::mpsc::channel();
        state.pending_display_response = Some(sender);
        (runtime, control, response)
    };

    if let Err(error) = send_control_message(&runtime, &control, ControlMessage::list_displays()) {
        ENGINE.lock().pending_display_response = None;
        return Err(error);
    }
    let displays = response
        .recv_timeout(std::time::Duration::from_secs(3))
        .map_err(|_| {
            ENGINE.lock().pending_display_response = None;
            LuminaFfiError::Transport
        })?;
    let converted = displays.iter().map(to_lumina_display).collect::<Vec<_>>();
    ENGINE.lock().displays = converted.clone();
    Ok(converted)
}

fn fetch_displays_for(
    session: &crate::engine::SessionLease,
) -> Result<Vec<LuminaDisplay>, LuminaFfiError> {
    let response = ENGINE
        .lock()
        .with_session_mut(session, |state| {
            let (sender, response) = std::sync::mpsc::channel();
            if state.pending_display_response.is_some() {
                return Err(LuminaFfiError::AlreadyConnected);
            }
            state.pending_display_response = Some(sender);
            Ok(response)
        })
        .ok_or(LuminaFfiError::NotInitialized)??;
    if let Err(error) = dispatch_control_message_for(session, ControlMessage::list_displays()) {
        let _ = ENGINE
            .lock()
            .with_session_mut(session, |state| state.pending_display_response = None);
        return Err(error);
    }
    let displays = response
        .recv_timeout(std::time::Duration::from_secs(3))
        .map_err(|_| {
            let _ = ENGINE
                .lock()
                .with_session_mut(session, |state| state.pending_display_response = None);
            LuminaFfiError::Transport
        })?;
    let converted = displays.iter().map(to_lumina_display).collect::<Vec<_>>();
    ENGINE
        .lock()
        .with_session_mut(session, |state| state.displays = converted.clone())
        .ok_or(LuminaFfiError::NotInitialized)?;
    Ok(converted)
}

#[uniffi::export]
pub fn select_display(index: u32) -> Result<(), LuminaFfiError> {
    let display_index = usize::try_from(index).map_err(|_| LuminaFfiError::Transport)?;
    dispatch_control_message(ControlMessage::select_display(display_index))
}

#[cfg(test)]
mod tests {
    #[tokio::test]
    async fn host_resolution_accepts_dns_and_literals_but_never_invalid_fallback() {
        let literal = super::resolve_host_endpoints(Some("[::1]:4433"))
            .await
            .unwrap();
        assert_eq!(literal, vec!["[::1]:4433".parse::<SocketAddr>().unwrap()]);

        let dns = super::resolve_host_endpoints(Some("localhost:4433"))
            .await
            .unwrap();
        assert!(dns.iter().all(|address| address.ip().is_loopback()));
        assert!(dns.len() <= super::MAX_ENDPOINT_CANDIDATES);
        assert!(super::resolve_host_endpoints(Some("not a host:4433"))
            .await
            .is_err());
        assert!(super::resolve_host_endpoints(Some("")).await.is_err());
    }

    #[test]
    fn actual_quic_candidates_keep_certificate_pin_and_skip_silent_route() {
        use lumina_transport::quic::QuicServer;
        let _serial = crate::engine::lock_engine_tests();
        let runtime = tokio::runtime::Runtime::new().unwrap();
        runtime.block_on(async {
            let config = QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            };
            let identity = tls::generate_self_signed().unwrap();
            let pinned_der = identity.cert().as_ref().to_vec();
            let trusted =
                Arc::new(QuicServer::new_with_identity(config.clone(), identity).unwrap());
            let rogue = Arc::new(QuicServer::new(config).unwrap());
            let trusted_address = trusted.local_addr().unwrap();
            let rogue_address = rogue.local_addr().unwrap();
            let silent = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
            let rogue_server = rogue.clone();
            let reject = tokio::spawn(async move { rogue_server.accept().await });
            let mismatched = super::connect_quic_candidates(
                &runtime,
                &[rogue_address],
                &pinned_der,
                tokio::time::Instant::now() + std::time::Duration::from_secs(2),
                || false,
            )
            .await;
            assert!(
                mismatched.is_err(),
                "a responding QUIC listener with another certificate is never selected"
            );
            assert!(reject.await.unwrap().is_err());
            let trusted_server = trusted.clone();
            let accept = tokio::spawn(async move { trusted_server.accept().await });
            let rogue_server = rogue.clone();
            let reject = tokio::spawn(async move { rogue_server.accept().await });
            let result = tokio::time::timeout(
                std::time::Duration::from_millis(500),
                super::connect_quic_candidates(
                    &runtime,
                    &[silent.local_addr().unwrap(), rogue_address, trusted_address],
                    &pinned_der,
                    tokio::time::Instant::now() + std::time::Duration::from_secs(2),
                    || false,
                ),
            )
            .await
            .expect("silent UDP route must not delay the real trusted listener")
            .unwrap();
            assert_eq!(result.0, trusted_address);
            assert_eq!(result.1.remote_address(), trusted_address);
            let mut state = crate::engine::EngineState::default();
            state.host_addr = Some(silent.local_addr().unwrap());
            state.quic_connection = Some(result.1);
            state.negotiated_caps.transport = TransportKind::Quic;
            state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connecting;
            assert_eq!(super::authenticated_quic_endpoint(&state), None);
            state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
            assert_eq!(
                super::authenticated_quic_endpoint(&state),
                Some(trusted_address.to_string())
            );
            state.negotiated_caps.transport = TransportKind::Moq;
            assert_eq!(super::authenticated_quic_endpoint(&state), None);
            state.negotiated_caps.transport = TransportKind::Quic;
            state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Disconnected;
            assert_eq!(super::authenticated_quic_endpoint(&state), None);
            let accepted_peer = accept.await.unwrap().unwrap();
            reject.abort();
            let first =
                NativeViewerSession::open("connected-route".into(), None, "{}".into()).unwrap();
            let other = NativeViewerSession::open("other-route".into(), None, "{}".into()).unwrap();
            ENGINE
                .lock()
                .with_session_mut(&first.lease, |session| {
                    session.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
                    session.negotiated_caps.transport = TransportKind::Quic;
                    session.quic_connection = state.quic_connection.clone();
                })
                .unwrap();
            other.activate().unwrap();
            assert_eq!(
                first.connected_endpoint(),
                Some(trusted_address.to_string())
            );
            assert_eq!(other.connected_endpoint(), None);
            assert_eq!(
                super::connected_endpoint(),
                None,
                "the facade must not borrow another viewer's endpoint"
            );
            first.disconnect().unwrap();
            assert_eq!(first.connected_endpoint(), None);
            other.disconnect().unwrap();
            drop(accepted_peer);
        });
    }

    #[tokio::test]
    async fn native_route_hints_are_bounded_deduplicated_and_keep_saved_fallback() {
        let hints = vec![
            "127.0.0.1:4434".into(),
            "invalid host".into(),
            "127.0.0.1:4434".into(),
            "127.0.0.2:4434".into(),
        ];
        let addresses = super::resolve_host_route_candidates(Some("100.64.0.42:4434"), &hints)
            .await
            .unwrap();
        assert_eq!(
            addresses,
            vec![
                "127.0.0.1:4434".parse::<SocketAddr>().unwrap(),
                "100.64.0.42:4434".parse().unwrap()
            ]
        );
        let (_, parsed) = super::parse_capabilities(
            r#"{"host_addr":"100.64.0.42:4434","host_candidates":["127.0.0.1:4434"]}"#,
        );
        assert_eq!(parsed.host_candidates, vec!["127.0.0.1:4434"]);
    }

    #[tokio::test]
    async fn endpoint_candidates_fall_back_after_unreachable_first_route() {
        let unreachable = "127.0.0.1:1".parse().unwrap();
        let reachable = "100.64.0.42:4433".parse().unwrap();
        let attempted = Arc::new(Mutex::new(Vec::new()));
        let observed = attempted.clone();

        let result = super::connect_endpoint_candidates(
            vec![(unreachable, ()), (reachable, ())],
            tokio::time::Instant::now() + std::time::Duration::from_secs(1),
            || false,
            move |address, ()| {
                observed.lock().push(address);
                async move {
                    if address == unreachable {
                        Err(LuminaFfiError::ConnectionFailed)
                    } else {
                        Ok(address)
                    }
                }
            },
        )
        .await
        .unwrap();

        assert_eq!(result, (reachable, reachable));
        assert_eq!(*attempted.lock(), vec![unreachable, reachable]);
    }

    #[tokio::test]
    async fn endpoint_candidates_preserve_verified_pairing_rejection() {
        let rejected: SocketAddr = "127.0.0.1:4433".parse().unwrap();
        let result = super::connect_endpoint_candidates(
            vec![(rejected, ())],
            tokio::time::Instant::now() + std::time::Duration::from_secs(1),
            || false,
            |_, ()| async { Err::<(), _>(LuminaFfiError::AuthFailed) },
        )
        .await;
        assert!(matches!(result, Err(LuminaFfiError::AuthFailed)));
    }

    #[tokio::test]
    async fn endpoint_candidates_fast_route_does_not_wait_for_blackhole() {
        let unreachable: SocketAddr = "127.0.0.1:1".parse().unwrap();
        let reachable: SocketAddr = "100.64.0.42:4433".parse().unwrap();
        let result = tokio::time::timeout(
            std::time::Duration::from_millis(250),
            super::connect_endpoint_candidates(
                vec![(unreachable, ()), (reachable, ())],
                tokio::time::Instant::now() + std::time::Duration::from_secs(1),
                || false,
                move |address, ()| async move {
                    if address == unreachable {
                        std::future::pending::<Result<SocketAddr, LuminaFfiError>>().await
                    } else {
                        Ok(address)
                    }
                },
            ),
        )
        .await
        .expect("a verified fast route must not wait for a blackholed route")
        .unwrap();
        assert_eq!(result, (reachable, reachable));
    }

    #[tokio::test]
    async fn endpoint_candidate_fallback_cancels_a_pending_route() {
        use std::sync::atomic::{AtomicBool, Ordering};

        let cancelled = Arc::new(AtomicBool::new(false));
        let trigger = cancelled.clone();
        tokio::spawn(async move {
            tokio::time::sleep(std::time::Duration::from_millis(5)).await;
            trigger.store(true, Ordering::SeqCst);
        });
        let attempted = Arc::new(Mutex::new(Vec::new()));
        let observed = attempted.clone();
        let result = tokio::time::timeout(
            std::time::Duration::from_secs(1),
            super::connect_endpoint_candidates(
                vec![
                    ("127.0.0.1:1".parse().unwrap(), ()),
                    ("[::1]:4433".parse().unwrap(), ()),
                ],
                tokio::time::Instant::now() + CONNECT_TIMEOUT,
                || cancelled.load(Ordering::SeqCst),
                move |address, ()| {
                    observed.lock().push(address);
                    std::future::pending::<Result<SocketAddr, LuminaFfiError>>()
                },
            ),
        )
        .await
        .expect("cancellation must interrupt candidate fallback");

        assert!(result.is_err());
        assert_eq!(attempted.lock().len(), 2);
    }

    #[test]
    fn explicit_viewer_handles_keep_state_and_teardown_scoped() {
        let _test_guard = crate::engine::lock_engine_tests();
        let first = NativeViewerSession::open("first".into(), None, "{}".into()).unwrap();
        let second = NativeViewerSession::open("second".into(), None, "{}".into()).unwrap();

        assert_ne!(first.generation(), second.generation());
        assert_eq!(first.connected_endpoint(), None);
        assert_eq!(second.connected_endpoint(), None);
        first.set_credential(Some("first-secret".into())).unwrap();
        second.set_credential(Some("second-secret".into())).unwrap();

        first.disconnect().unwrap();
        assert_eq!(first.connected_endpoint(), None);
        assert!(!first.is_active());
        assert!(second.is_active());
        assert!(second.set_credential(None).is_ok());
        assert!(matches!(
            first.set_credential(None),
            Err(LuminaFfiError::NotInitialized)
        ));

        second.disconnect().unwrap();
    }

    #[test]
    fn legacy_initialize_replaces_only_the_active_explicit_session() {
        let _test_guard = crate::engine::lock_engine_tests();
        let active = NativeViewerSession::open("active".into(), None, "{}".into()).unwrap();
        let survivor = NativeViewerSession::open("survivor".into(), None, "{}".into()).unwrap();
        active.activate().unwrap();

        initialize("replacement".into(), None, "{}".into());

        assert!(!active.is_active());
        assert!(survivor.is_active());
        survivor.disconnect().unwrap();
        disconnect().unwrap();
    }

    use super::*;
    use crate::engine::lock_engine_tests;
    use crate::types::{LuminaEncodedPacket, LuminaStreamMetrics, LuminaVideoFrame};
    use std::sync::atomic::{AtomicUsize, Ordering};

    struct RecordingMetricsCallback(Arc<AtomicUsize>);

    impl MetricsCallback for RecordingMetricsCallback {
        fn on_metrics(&self, _metrics: LuminaStreamMetrics) {
            self.0.fetch_add(1, Ordering::SeqCst);
        }
    }

    struct NoopFrameCallback;

    impl FrameCallback for NoopFrameCallback {
        fn on_frame(&self, _frame: LuminaVideoFrame) {}
    }

    struct NoopEncodedPacketCallback;

    impl EncodedPacketCallback for NoopEncodedPacketCallback {
        fn on_packet(&self, _packet: LuminaEncodedPacket) {}
    }

    struct NoopClipboardCallback;

    impl ClipboardCallback for NoopClipboardCallback {
        fn on_clipboard(&self, _text: String) {}
        fn on_clipboard_image(&self, _mime_type: String, _data: Vec<u8>) {}
    }

    struct NoopFileTransferCallback;

    impl FileTransferCallback for NoopFileTransferCallback {
        fn on_transfers_changed(&self, _transfers: Vec<crate::types::LuminaFileTransfer>) {}
    }

    struct NoopCollabCallback;

    impl CollabCallback for NoopCollabCallback {
        fn on_cursor(
            &self,
            _participant_id: String,
            _name: String,
            _x: f32,
            _y: f32,
            _active: bool,
        ) {
        }

        fn on_participant(&self, _participant_id: String, _name: String, _joined: bool) {}
    }

    struct NoopAudioCallback;

    impl AudioCallback for NoopAudioCallback {
        fn on_audio_frame(
            &self,
            _timestamp_us: u64,
            _sample_rate: u32,
            _channels: u8,
            _samples: Vec<u8>,
        ) {
        }
    }

    struct NoopChatCallback;

    impl ChatCallback for NoopChatCallback {
        fn on_chat(&self, _text: String, _from_host: bool, _timestamp_us: u64) {}
    }

    fn empty_metrics() -> LuminaStreamMetrics {
        LuminaStreamMetrics {
            latency_ms: 0.0,
            fps: 0.0,
            bitrate_kbps: 0.0,
            packet_loss: 0.0,
            jitter_ms: 0.0,
            delivered_frames: 0,
            delivered_fps: 0.0,
            decoded_frames: 0,
            decoded_fps: 0.0,
            presented_frames: 0,
            presented_fps: 0.0,
            frame_age_ms: 0.0,
            queue_depth: 0,
            queue_capacity: 0,
            backpressure_ms: 0.0,
            backpressure_events: 0,
            desktop_idle_healthy: false,
        }
    }

    #[test]
    fn screenshots_return_raw_pixels_from_exact_owner_and_reject_closed_sessions() {
        let _guard = lock_engine_tests();
        let first =
            NativeViewerSession::open("screenshot-first".into(), None, "{}".into()).unwrap();
        let second =
            NativeViewerSession::open("screenshot-second".into(), None, "{}".into()).unwrap();
        assert!(matches!(
            first.capture_screenshot(),
            Err(LuminaFfiError::NotInitialized)
        ));
        for (session, color) in [(&first, 17), (&second, 29)] {
            ENGINE
                .lock()
                .with_session_mut(&session.lease, |state| {
                    state.last_frame = Some(Arc::new(crate::types::LuminaVideoFrame {
                        width: 2,
                        height: 2,
                        timestamp_us: 42,
                        stride: 8,
                        data: vec![color; 16],
                    }));
                })
                .unwrap();
        }
        second.activate().unwrap();
        assert_eq!(first.capture_screenshot().unwrap().data, vec![17; 16]);
        assert_eq!(second.capture_screenshot().unwrap().stride, 8);
        first.disconnect().unwrap();
        assert!(matches!(
            first.capture_screenshot(),
            Err(LuminaFfiError::NotInitialized)
        ));
        assert_eq!(second.capture_screenshot().unwrap().data, vec![29; 16]);
        second.disconnect().unwrap();
    }

    #[test]
    fn explicit_pump_registration_is_lease_scoped_and_rejects_closed_sessions() {
        let _test_guard = lock_engine_tests();
        let first = NativeViewerSession::open("pump-first".into(), None, "{}".into()).unwrap();
        let second = NativeViewerSession::open("pump-second".into(), None, "{}".into()).unwrap();
        let first_hits = Arc::new(AtomicUsize::new(0));
        let second_hits = Arc::new(AtomicUsize::new(0));

        first
            .start_metrics_pump(Box::new(RecordingMetricsCallback(first_hits.clone())))
            .unwrap();
        second
            .start_metrics_pump(Box::new(RecordingMetricsCallback(second_hits.clone())))
            .unwrap();

        let callbacks = ENGINE.lock();
        callbacks
            .with_session(&first.lease, |state| {
                state
                    .metrics_callback
                    .as_ref()
                    .unwrap()
                    .on_metrics(empty_metrics());
            })
            .unwrap();
        callbacks
            .with_session(&second.lease, |state| {
                state
                    .metrics_callback
                    .as_ref()
                    .unwrap()
                    .on_metrics(empty_metrics());
            })
            .unwrap();
        drop(callbacks);

        assert_eq!(first_hits.load(Ordering::SeqCst), 1);
        assert_eq!(second_hits.load(Ordering::SeqCst), 1);

        first.disconnect().unwrap();
        assert!(matches!(
            first.start_frame_pump(Box::new(NoopFrameCallback)),
            Err(LuminaFfiError::NotInitialized)
        ));
        assert!(matches!(
            first.start_encoded_frame_pump(Box::new(NoopEncodedPacketCallback)),
            Err(LuminaFfiError::NotInitialized)
        ));
        assert!(matches!(
            first.start_metrics_pump(Box::new(RecordingMetricsCallback(first_hits.clone()))),
            Err(LuminaFfiError::NotInitialized)
        ));
        assert!(matches!(
            first.start_control_pump(
                Box::new(NoopClipboardCallback),
                Box::new(NoopFileTransferCallback),
                Box::new(NoopCollabCallback),
                Box::new(NoopAudioCallback),
                Box::new(NoopChatCallback),
            ),
            Err(LuminaFfiError::NotInitialized)
        ));

        assert!(second.is_active());
        second.disconnect().unwrap();
    }

    #[test]
    fn owned_audio_state_does_not_cross_session_boundaries() {
        let _test_guard = lock_engine_tests();
        let first = NativeViewerSession::open("audio-first".into(), None, "{}".into()).unwrap();
        let second = NativeViewerSession::open("audio-second".into(), None, "{}".into()).unwrap();

        first.start_audio().unwrap();
        assert_eq!(
            ENGINE
                .lock()
                .with_session(&first.lease, |state| state.audio_enabled),
            Some(true)
        );
        assert_eq!(
            ENGINE
                .lock()
                .with_session(&second.lease, |state| state.audio_enabled),
            Some(false)
        );

        second.stop_audio().unwrap();
        first.disconnect().unwrap();
        second.disconnect().unwrap();
    }

    #[test]
    fn failed_attempt_does_not_wait_for_blocking_dns_worker() {
        let runtime = ConnectRuntime(Some(Arc::new(tokio::runtime::Runtime::new().unwrap())));
        let (started_tx, started_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        runtime.spawn_blocking(move || {
            started_tx.send(()).unwrap();
            let _ = release_rx.recv_timeout(std::time::Duration::from_secs(2));
        });
        started_rx
            .recv_timeout(std::time::Duration::from_secs(1))
            .unwrap();
        let (dropped_tx, dropped_rx) = std::sync::mpsc::channel();
        let join = std::thread::spawn(move || {
            drop(runtime);
            dropped_tx.send(()).unwrap();
        });
        let result = dropped_rx.recv_timeout(std::time::Duration::from_secs(1));
        let _ = release_tx.send(());
        join.join().unwrap();
        assert!(
            result.is_ok(),
            "a stuck resolver must not hold the connection caller"
        );
    }

    #[tokio::test]
    async fn silent_peer_exhausts_connection_budget() {
        let deadline = tokio::time::Instant::now() + std::time::Duration::from_millis(20);
        let result = connection_step(
            deadline,
            || false,
            std::future::pending::<Result<(), LuminaFfiError>>(),
        )
        .await;
        assert!(matches!(result, Err(LuminaFfiError::ConnectionFailed)));
    }

    #[tokio::test]
    async fn later_handshake_stage_cannot_reset_expired_budget() {
        let deadline = tokio::time::Instant::now();
        let mut polled = false;
        let result = connection_step(deadline, || false, async {
            polled = true;
            Ok::<_, LuminaFfiError>(())
        })
        .await;
        assert!(result.is_err());
        assert!(!polled, "an exhausted attempt must not begin another stage");
    }

    #[tokio::test]
    async fn disconnect_interrupts_a_silent_handshake() {
        use std::sync::atomic::{AtomicBool, Ordering};
        let cancelled = Arc::new(AtomicBool::new(false));
        let trigger = cancelled.clone();
        tokio::spawn(async move {
            tokio::time::sleep(std::time::Duration::from_millis(5)).await;
            trigger.store(true, Ordering::SeqCst);
        });
        let result = tokio::time::timeout(
            std::time::Duration::from_secs(1),
            connection_step(
                tokio::time::Instant::now() + CONNECT_TIMEOUT,
                || cancelled.load(Ordering::SeqCst),
                std::future::pending::<Result<(), LuminaFfiError>>(),
            ),
        )
        .await
        .expect("disconnect must not wait for the full handshake budget");
        assert!(result.is_err());
    }

    #[test]
    fn completed_guard_releases_ownership_without_reentering_the_held_registry_lock() {
        let _serial = lock_engine_tests();
        let session = ENGINE.lock().create_session();
        let guard = begin_connect_for(session.clone()).unwrap();
        let mut registry = ENGINE.lock();
        registry
            .with_session_mut(&session, |state| {
                state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
            })
            .unwrap();
        // Publication holds this lock. Completing must only disarm cleanup and
        // release the guard's lease, rather than lock the registry again or leak it.
        guard.complete();
        assert!(registry
            .with_session(&session, |state| state.connection.is_connected())
            .unwrap());
        assert!(registry.close_session(&session));
        assert!(!session.is_active());
    }

    #[test]
    fn old_attempt_cannot_release_new_attempt_gate() {
        let _serial = lock_engine_tests();
        let epoch = ENGINE.lock().disconnect_epoch;
        let old = begin_connect().unwrap();
        {
            let mut state = ENGINE.lock();
            state.disconnect_epoch += 1;
            state.connection.cancel_connect();
        }
        let new = begin_connect().unwrap();
        drop(old);
        assert!(ENGINE.lock().connection.is_connecting());
        assert!(matches!(
            begin_connect(),
            Err(LuminaFfiError::AlreadyConnected)
        ));
        drop(new);
        let mut state = ENGINE.lock();
        assert!(!state.connection.is_connecting());
        state.disconnect_epoch = epoch;
    }

    #[test]
    fn connect_guard_drop_targets_its_captured_session_after_active_switch() {
        let _serial = lock_engine_tests();
        let first = {
            let mut registry = ENGINE.lock();
            registry.invalidate_session();
            registry.replace_session()
        };
        let guard = begin_connect().expect("first session should arm");
        let second = {
            let mut registry = ENGINE.lock();
            let second = registry.create_session();
            assert!(registry.activate_session(&second));
            assert_eq!(
                registry.with_session(&first, |session| session.connection.is_connecting()),
                Some(true)
            );
            assert_eq!(
                registry.with_session(&second, |session| session.connection.is_connecting()),
                Some(false)
            );

            second
        };
        drop(guard);
        {
            let mut registry = ENGINE.lock();
            assert_eq!(
                registry.with_session(&first, |session| session.connection.is_connecting()),
                Some(false)
            );
            assert!(registry.close_session(&first));
            assert!(registry.close_session(&second));
        }
        assert!(ENGINE.lock().current_session().is_none());
    }

    #[test]
    fn viewer_endpoint_can_be_created_from_a_foreign_thread() {
        // Mirrors JNI/Swift entry: no Tokio context is current on this thread.
        assert!(tokio::runtime::Handle::try_current().is_err());
        let runtime = tokio::runtime::Runtime::new().unwrap();
        let identity = tls::generate_self_signed().unwrap();
        let client = create_viewer_client(
            &runtime,
            "127.0.0.1:4433".parse().unwrap(),
            identity.cert().as_ref(),
        );
        assert!(
            client.is_ok(),
            "FFI endpoint construction must enter its reactor"
        );
    }

    #[test]
    fn initialize_parses_capabilities_json_and_ignores_unknown_fields() {
        let _guard = lock_engine_tests();
        initialize(
            "test-session-parse".into(),
            None,
            r#"{"transport":"QUIC","video_codec":"H264","audio_codec":"OPUS","bidirectional_audio":false,"bidirectional_video":false,"file_transfer":true,"clipboard_files":false,"collaboration":false,"recording":false,"printing":false,"max_fps":60,"max_width":1920,"max_height":1080,"e2ee":true,"unknown_field":1}"#
                .into(),
        );
        {
            let state = ENGINE.lock();
            assert_eq!(state.session_id.as_deref(), Some("test-session-parse"));
            assert_eq!(state.negotiated_caps.transport, TransportKind::Quic);
            assert_eq!(state.negotiated_caps.max_fps, 60);
            assert_eq!(state.negotiated_caps.max_width, 1920);
            assert_eq!(state.negotiated_caps.bitrate_kbps, 12_000); // serde default
        }
    }

    #[test]
    fn initializing_dns_endpoint_discards_previous_resolved_address() {
        let _guard = lock_engine_tests();
        initialize(
            "literal-host".into(),
            None,
            r#"{"host_addr":"127.0.0.1:4444"}"#.into(),
        );
        assert!(ENGINE.lock().host_addr.is_some());
        initialize(
            "dns-host".into(),
            None,
            r#"{"host_addr":"omarchy.example.ts.net:4444"}"#.into(),
        );
        {
            let state = ENGINE.lock();
            assert_eq!(
                state.host_endpoint.as_deref(),
                Some("omarchy.example.ts.net:4444")
            );
            assert!(state.host_addr.is_none());
        }
        initialize("reset-host".into(), None, "{}".into());
    }

    #[test]
    fn initialize_falls_back_to_default_caps_on_garbage() {
        let _guard = lock_engine_tests();
        let before = ENGINE.lock().negotiated_caps.clone();
        initialize("test-session-garbage".into(), None, "not json".into());
        {
            let state = ENGINE.lock();
            assert_eq!(state.session_id.as_deref(), Some("test-session-garbage"));
            assert_eq!(
                state.negotiated_caps.transport,
                CapabilitySet::default().transport
            );
        }
        // Restore shared engine state so other tests start clean.
        let mut state = ENGINE.lock();
        state.negotiated_caps = before;
        state.session_id = None;
    }

    #[test]
    fn begin_connect_rejects_while_connected_or_connecting() {
        let _guard = lock_engine_tests();
        // Pre-set the in-flight flag exactly as a concurrent connect would.
        {
            let mut state = ENGINE.lock();
            state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connecting;
        }
        assert!(matches!(
            begin_connect(),
            Err(LuminaFfiError::AlreadyConnected)
        ));
        {
            let mut state = ENGINE.lock();
            state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
        }
        assert!(matches!(
            begin_connect(),
            Err(LuminaFfiError::AlreadyConnected)
        ));
        // Restore shared engine state so other tests start clean.
        let mut state = ENGINE.lock();
        state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Disconnected;
    }

    #[test]
    fn connect_guard_drop_clears_in_flight_flag() {
        let _guard = lock_engine_tests();
        let guard = begin_connect().expect("gate should arm on a fresh engine");
        assert!(ENGINE.lock().connection.is_connecting());
        drop(guard);
        assert!(!ENGINE.lock().connection.is_connecting());
        // A failed connect must not brick future connects with AlreadyConnected.
        let _guard = begin_connect().expect("re-arm after drop");
        assert!(ENGINE.lock().connection.is_connecting());
        // Restore shared engine state so other tests start clean.
        ENGINE.lock().connection.cancel_connect();
    }

    #[test]
    fn disconnect_epoch_bump_refuses_stale_publish() {
        let _guard = lock_engine_tests();
        let epoch_before = ENGINE.lock().disconnect_epoch;
        let guard = begin_connect().expect("gate should arm");
        assert_eq!(guard.disconnect_epoch, epoch_before);
        // Simulate a disconnect racing an in-flight handshake: it bumps the
        // epoch under the same lock, so the publish-time comparison in
        // connect() (`state.disconnect_epoch != guard.disconnect_epoch`)
        // must fail and refuse to publish stale state.
        {
            let mut state = ENGINE.lock();
            state.disconnect_epoch += 1;
            state.connection.cancel_connect();
        }
        assert_ne!(ENGINE.lock().disconnect_epoch, guard.disconnect_epoch);
        drop(guard);
        assert!(!ENGINE.lock().connection.is_connecting());
        // Restore shared engine state so other tests start clean.
        let mut state = ENGINE.lock();
        state.disconnect_epoch = epoch_before;
        state.connection.cancel_connect();
    }
}

#[cfg(test)]
#[path = "session_api/connection_close_tests.rs"]
mod connection_close_tests;

#[cfg(test)]
#[path = "session_api/capability_fixture_tests.rs"]
mod capability_fixture_tests;
