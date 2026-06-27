use lumina_core::file_browser::DirListPayload;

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
pub struct LuminaRemoteDirListing {
    pub current_path: String,
    pub parent_path: Option<String>,
    pub entries: Vec<LuminaRemoteDirEntry>,
    pub shortcuts: Vec<LuminaRemoteDirShortcut>,
    pub error: Option<String>,
}

pub(crate) fn to_remote_listing(payload: DirListPayload) -> LuminaRemoteDirListing {
    LuminaRemoteDirListing {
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

#[uniffi::export(callback_interface)]
pub trait FileTransferCallback: Send + Sync {
    fn on_progress(&self, transfer_id: String, bytes_transferred: u64, total_bytes: u64);
}

#[uniffi::export(callback_interface)]
pub trait CollabCallback: Send + Sync {
    fn on_cursor(
        &self,
        participant_id: String,
        name: String,
        x: f32,
        y: f32,
        active: bool,
    );
    fn on_participant(&self, participant_id: String, name: String, joined: bool);
}

#[uniffi::export(callback_interface)]
pub trait AudioCallback: Send + Sync {
    fn on_audio_frame(
        &self,
        timestamp_us: u64,
        sample_rate: u32,
        channels: u8,
        samples: Vec<u8>,
    );
}

#[uniffi::export(callback_interface)]
pub trait ChatCallback: Send + Sync {
    fn on_chat(&self, text: String, from_host: bool, timestamp_us: u64);
}
