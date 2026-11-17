use lumina_core::file_browser::DirListPayload;
use lumina_transport::StreamMetricsSnapshot;

#[derive(uniffi::Record, Clone)]
pub struct LuminaVideoFrame {
    pub width: u32,
    pub height: u32,
    pub timestamp_us: u64,
    pub data: Vec<u8>,
    pub stride: u32,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaEncodedPacket {
    pub width: u32,
    pub height: u32,
    pub timestamp_us: u64,
    pub keyframe: bool,
    pub payload: Vec<u8>,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaStreamMetrics {
    pub latency_ms: f64,
    pub fps: f64,
    pub bitrate_kbps: f64,
    pub packet_loss: f64,
    pub jitter_ms: f64,
    pub delivered_frames: u64,
    pub delivered_fps: f64,
    pub decoded_frames: u64,
    pub decoded_fps: f64,
    pub presented_frames: u64,
    pub presented_fps: f64,
    pub frame_age_ms: f64,
    pub queue_depth: u32,
    pub queue_capacity: u32,
    pub backpressure_ms: f64,
    pub backpressure_events: u64,
    /// True only on the relayed host idle-but-healthy production statement;
    /// every measured snapshot carries false (additive optional signal).
    pub desktop_idle_healthy: bool,
}

impl From<StreamMetricsSnapshot> for LuminaStreamMetrics {
    fn from(snapshot: StreamMetricsSnapshot) -> Self {
        Self {
            latency_ms: snapshot.latency_ms,
            fps: snapshot.fps,
            bitrate_kbps: snapshot.bitrate_kbps,
            packet_loss: snapshot.packet_loss,
            jitter_ms: snapshot.jitter_ms,
            delivered_frames: snapshot.delivered_frames,
            delivered_fps: snapshot.delivered_fps,
            decoded_frames: snapshot.decoded_frames,
            decoded_fps: snapshot.decoded_fps,
            presented_frames: snapshot.presented_frames,
            presented_fps: snapshot.presented_fps,
            frame_age_ms: snapshot.frame_age_ms,
            queue_depth: snapshot.queue_depth,
            queue_capacity: snapshot.queue_capacity,
            backpressure_ms: snapshot.backpressure_ms,
            backpressure_events: snapshot.backpressure_events,
            desktop_idle_healthy: snapshot.desktop_idle_healthy,
        }
    }
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaDisplay {
    pub index: u32,
    pub width: u32,
    pub height: u32,
    pub name: String,
    pub primary: bool,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaRemoteDirShortcut {
    pub id: String,
    pub label: String,
    pub path: String,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaRemoteDirEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaFolderTransferCapability {
    pub version: u32,
    pub download: bool,
    pub upload: bool,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaRemoteDirListing {
    pub truncated: bool,
    pub folder_transfer: Option<LuminaFolderTransferCapability>,
    pub current_path: String,
    pub parent_path: Option<String>,
    pub entries: Vec<LuminaRemoteDirEntry>,
    pub shortcuts: Vec<LuminaRemoteDirShortcut>,
    pub error: Option<String>,
}

pub(crate) fn to_remote_listing(payload: DirListPayload) -> LuminaRemoteDirListing {
    LuminaRemoteDirListing {
        truncated: payload.truncated,
        folder_transfer: payload
            .folder_transfer
            .map(|capability| LuminaFolderTransferCapability {
                version: capability.version,
                download: capability.download,
                upload: capability.upload,
            }),
        current_path: payload.current_path,
        parent_path: payload.parent_path,
        entries: payload
            .entries
            .into_iter()
            .map(|entry| LuminaRemoteDirEntry {
                name: entry.name,
                path: entry.path,
                is_dir: entry.is_dir,
                size_bytes: entry.size_bytes,
            })
            .collect(),
        shortcuts: payload
            .shortcuts
            .into_iter()
            .map(|shortcut| LuminaRemoteDirShortcut {
                id: shortcut.id,
                label: shortcut.label,
                path: shortcut.path,
            })
            .collect(),
        error: payload.error,
    }
}

#[uniffi::export(callback_interface)]
pub trait FrameCallback: Send + Sync {
    fn on_frame(&self, frame: LuminaVideoFrame);
}

#[uniffi::export(callback_interface)]
pub trait EncodedPacketCallback: Send + Sync {
    fn on_packet(&self, packet: LuminaEncodedPacket);
}

#[uniffi::export(callback_interface)]
pub trait MetricsCallback: Send + Sync {
    fn on_metrics(&self, metrics: LuminaStreamMetrics);
}

#[uniffi::export(callback_interface)]
pub trait ClipboardCallback: Send + Sync {
    fn on_clipboard(&self, text: String);
    fn on_clipboard_image(&self, mime_type: String, data: Vec<u8>);
}

#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum LuminaFileTransferState {
    Pending,
    Transferring,
    WaitingForReceiver,
    /// Genuine EOF accepted by app-owned receipt finishing; never cancellable remotely.
    SavingReceivedFile,
    Cancelling,
    Completed,
    Cancelled,
    Failed,
    Interrupted,
}
impl LuminaFileTransferState {
    pub(crate) fn is_terminal(self) -> bool {
        matches!(
            self,
            Self::Completed | Self::Cancelled | Self::Failed | Self::Interrupted
        )
    }
}
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum LuminaFileTransferFailure {
    PermissionDenied,
    DestinationUnavailable,
    DestinationExists,
    SourceReadFailed,
    WriteFailed,
    Incomplete,
    PeerUpdateRequired,
    Disconnected,
    TimedOut,
    InvalidResponse,
}
impl From<lumina_core::control::FileTransferFailure> for LuminaFileTransferFailure {
    fn from(failure: lumina_core::control::FileTransferFailure) -> Self {
        use lumina_core::control::FileTransferFailure as Wire;
        match failure {
            Wire::PermissionDenied => Self::PermissionDenied,
            Wire::DestinationUnavailable => Self::DestinationUnavailable,
            Wire::DestinationExists => Self::DestinationExists,
            Wire::SourceUnavailable | Wire::ReadFailed => Self::SourceReadFailed,
            Wire::WriteFailed => Self::WriteFailed,
            Wire::Incomplete => Self::Incomplete,
            Wire::TimedOut => Self::TimedOut,
            Wire::UnknownTransfer | Wire::InvalidTransfer | Wire::TooManyTransfers => {
                Self::InvalidResponse
            }
        }
    }
}
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum LuminaFileTransferDirection {
    Upload,
    Download,
}
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum LuminaFolderConfirmation {
    Confirmed,
    PublishedUnconfirmed,
}

#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum LuminaTransferItemKind {
    File,
    Folder,
}

#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct LuminaFileTransfer {
    pub item_kind: LuminaTransferItemKind,
    pub folder_confirmation: Option<LuminaFolderConfirmation>,
    pub received_folder_token: Option<String>,
    pub transfer_id: String,
    pub bytes_transferred: u64,
    pub total_bytes: u64,
    pub state: LuminaFileTransferState,
    pub error: Option<LuminaFileTransferFailure>,
    pub file_name: String,
    pub direction: LuminaFileTransferDirection,
    pub can_cancel: bool,
    /// An opaque app-owned completion token; never received from the wire or tied to a live session.
    pub received_file_token: Option<String>,
}

#[uniffi::export(callback_interface)]
pub trait FileTransferCallback: Send + Sync {
    fn on_transfers_changed(&self, transfers: Vec<LuminaFileTransfer>);
}

#[uniffi::export(callback_interface)]
pub trait CollabCallback: Send + Sync {
    fn on_cursor(&self, participant_id: String, name: String, x: f32, y: f32, active: bool);
    fn on_participant(&self, participant_id: String, name: String, joined: bool);
}

#[uniffi::export(callback_interface)]
pub trait AudioCallback: Send + Sync {
    fn on_audio_frame(&self, timestamp_us: u64, sample_rate: u32, channels: u8, samples: Vec<u8>);
}

#[uniffi::export(callback_interface)]
pub trait ChatCallback: Send + Sync {
    fn on_chat(&self, text: String, from_host: bool, timestamp_us: u64);
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaRemoteCursor {
    pub display_index: u32,
    pub visible: bool,
    pub x: f32,
    pub y: f32,
    pub width: u32,
    pub height: u32,
    pub hotspot_x: u32,
    pub hotspot_y: u32,
    pub rgba: Vec<u8>,
    pub reset: bool,
}
impl From<lumina_core::remote_cursor::RemoteCursorUpdate> for LuminaRemoteCursor {
    fn from(u: lumina_core::remote_cursor::RemoteCursorUpdate) -> Self {
        let (width, height, hotspot_x, hotspot_y, rgba) = u
            .shape
            .map(|s| (s.width, s.height, s.hotspot_x, s.hotspot_y, s.rgba))
            .unwrap_or_default();
        Self {
            display_index: u.display_index,
            visible: u.visible,
            x: u.x,
            y: u.y,
            width,
            height,
            hotspot_x,
            hotspot_y,
            rgba,
            reset: u.reset,
        }
    }
}
#[uniffi::export(callback_interface)]
pub trait CursorCallback: Send + Sync {
    fn on_remote_cursor(&self, cursor: LuminaRemoteCursor);
}
