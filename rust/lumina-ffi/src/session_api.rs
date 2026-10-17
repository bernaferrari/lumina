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

mod connect;
mod viewer_session;
pub(crate) use connect::begin_connect_for;
pub use connect::connect;
use connect::*;
pub use viewer_session::NativeViewerSession;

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
mod tests;

#[cfg(test)]
#[path = "session_api/connection_close_tests.rs"]
mod connection_close_tests;

#[cfg(test)]
#[path = "session_api/capability_fixture_tests.rs"]
mod capability_fixture_tests;
