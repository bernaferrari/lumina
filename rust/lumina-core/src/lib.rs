pub mod capabilities;
pub mod companion;
pub mod control;
pub mod encoder_state;
pub mod error;
pub mod ffi_boundary;
pub mod file_browser;
pub mod file_transfer;
#[cfg(unix)]
pub mod folder_transfer;
pub mod frame_layout;
pub mod host_authorization;
pub mod input_wire;
pub mod pipeline_latency;
pub mod protocol;
pub mod received_download;
pub mod session;
pub mod stage_trace;
pub mod stream_settings;
pub mod tunnel;
pub mod viewer_lifecycle;

pub use capabilities::{CapabilitySet, NegotiatedCapabilities, TransportKind, VideoCodec};
pub use control::{
    ClipboardPayload, ControlMessage, DisplayInfo, FILE_CHUNK_SIZE, FileAckPayload,
    FileStartPayload, MSG_CLIPBOARD, MSG_COMPANION_REQUEST, MSG_COMPANION_RESPONSE, MSG_DIR_LIST,
    MSG_DISPLAY_LIST, MSG_FILE_ACK, MSG_FILE_CHUNK, MSG_FILE_DOWNLOAD_REQUEST, MSG_FILE_START,
    MSG_LIST_DIR, MSG_LIST_DISPLAYS, MSG_POWER_ACTION, MSG_SELECT_DISPLAY, MSG_VPN_START,
    MSG_VPN_STOP, PowerActionPayload, SelectDisplayPayload, VpnConfig,
};
pub use error::LuminaError;
pub use file_browser::{
    DirEntry, DirListPayload, DirShortcut, FileDownloadRequestPayload, ListDirPayload,
    list_directory, open_download_file, resolve_shortcuts, resolve_upload_directory,
};
pub use file_transfer::{
    FileChunker, finish_transfer, incoming_directory, register_incoming_transfer,
    set_incoming_directory, transfer_file_name, transfer_total_bytes, transfer_written_bytes,
    write_incoming_chunk,
};
pub use protocol::{FLAG_KEYFRAME, PACKET_MAGIC, VideoPacket};
pub use session::{SessionConfig, SessionHandle, SessionManager, SessionState};

pub mod remote_cursor;
