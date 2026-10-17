#![allow(clippy::await_holding_lock)]

// Transport connect paths: `moq_transport`, `webrtc_transport`, QUIC in `session_api::connect()`.
// See docs/design/transport-architecture.md.

mod access_api;
mod audio;
mod companion_api;
mod control_api;
mod discovery;
mod engine;
mod errors;
mod file_api;
mod file_tasks;
mod frame_c;
mod host;
mod host_packets;
mod moq_transport;
mod present_c;
mod present_views;
#[cfg(feature = "software-decode")]
mod presentation;
mod pumps;
mod rdp;
#[cfg(feature = "vnc-sftp")]
mod rdp_sftp;
mod received_catalog;
mod received_file;
mod received_folder;
mod reference_chain;
mod runtime_identity;
mod secret;
mod session_api;
mod sunshine_api;
mod transport_registry;
mod tunnel;
mod types;
mod video_recovery;
mod viewer_pump;
mod vnc;
#[cfg(feature = "vnc-sftp")]
mod vnc_sftp;
mod vpn;

#[cfg(any(feature = "mobile-vpx-decode", feature = "software-decode"))]
mod vpx_decode;

#[cfg(feature = "webrtc")]
mod webrtc_transport;

// Re-export public UniFFI surface so sibling modules (`vnc`, `moq_transport`, etc.) and
// generated bindings keep stable `crate::…` paths.
pub use companion_api::*;
pub use control_api::*;
pub use errors::LuminaFfiError;
pub use file_api::*;
pub use host::{
    configure_host_video, create_host_invitation, host_relay_authorization,
    host_take_keyframe_request, revoke_host_invitation, NativeHostInputAdmission,
};
pub use pumps::*;
pub use received_catalog::{
    activate_local_received_catalog, open_local_received_catalog, LocalReceivedCatalog,
    LuminaReceivedCatalogFile, LuminaReceivedCatalogSnapshot, ReceivedCatalogCallback,
};
pub use received_file::{forget_local_received_file, open_local_received_file, ReceivedFile};
pub use received_folder::*;
pub use runtime_identity::*;
pub use secret::*;
pub use session_api::*;
pub use sunshine_api::*;
pub use types::*;
pub use vpn::*;

#[cfg(any(feature = "mobile-vpx-decode", feature = "software-decode"))]
pub use vpx_decode::*;

// Internal engine state / helpers used across transport modules.
#[cfg(feature = "webrtc")]
pub(crate) use control_api::dispatch_clipboard_payload;
pub(crate) use engine::{to_lumina_display, ENGINE};
pub(crate) use lumina_transport::handshake::{client_handshake, server_handshake};

uniffi::setup_scaffolding!();
