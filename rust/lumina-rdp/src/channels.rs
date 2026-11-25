//! RDP virtual channels: clipboard (CLIPRDR), audio (RDPSND), drive redirect (RDPDR).

use std::sync::OnceLock;
use std::sync::{Arc, Mutex};
use std::time::Instant;

use ironrdp::cliprdr::CliprdrClient;
use ironrdp::cliprdr::backend::CliprdrBackend;
use ironrdp::cliprdr::pdu::{
    ClipboardFormat, ClipboardFormatId, ClipboardGeneralCapabilityFlags, FileContentsRequest,
    FileContentsResponse, FormatDataRequest, FormatDataResponse, LockDataId,
    OwnedFormatDataResponse,
};

use ironrdp::rdpdr::Rdpdr;

use crate::rdpdr_backend::LuminaRdpdrBackend;
use ironrdp_core::impl_as_any;
use tracing::debug;

const CF_UNICODETEXT: u32 = 13;
const CF_DIB: u32 = 8;

#[derive(Debug, Default, Clone)]
pub struct RdpClipboardState {
    pub local_text: Option<String>,
    pub local_image_dib: Option<Vec<u8>>,
    pub remote_text: Option<String>,
    pub remote_image_png: Option<Vec<u8>>,
    pub pending_submit: Option<OwnedFormatDataResponse>,
    pub pending_paste_format: Option<ClipboardFormatId>,
    pub remote_formats_changed: bool,
    pub remote_text_format: Option<ClipboardFormatId>,
    pub remote_image_format: Option<ClipboardFormatId>,
}

#[derive(Debug)]
pub struct LuminaCliprdrBackend {
    state: Arc<Mutex<RdpClipboardState>>,
}

impl LuminaCliprdrBackend {
    pub fn new(state: Arc<Mutex<RdpClipboardState>>) -> Self {
        Self { state }
    }
}

impl_as_any!(LuminaCliprdrBackend);

impl CliprdrBackend for LuminaCliprdrBackend {
    fn temporary_directory(&self) -> &str {
        ".lumina-cliprdr"
    }

    fn now_ms(&self) -> u64 {
        static EPOCH: OnceLock<Instant> = OnceLock::new();
        let epoch = EPOCH.get_or_init(Instant::now);
        u64::try_from(epoch.elapsed().as_millis()).unwrap_or(u64::MAX)
    }

    fn client_capabilities(&self) -> ClipboardGeneralCapabilityFlags {
        ClipboardGeneralCapabilityFlags::USE_LONG_FORMAT_NAMES
    }

    fn on_ready(&mut self) {
        debug!("RDP clipboard channel ready");
    }

    fn on_process_negotiated_capabilities(
        &mut self,
        _capabilities: ClipboardGeneralCapabilityFlags,
    ) {
    }

    fn on_request_format_list(&mut self) {}

    fn on_remote_copy(&mut self, available_formats: &[ClipboardFormat]) {
        if let Ok(mut guard) = self.state.lock() {
            guard.remote_formats_changed = true;
            guard.remote_text_format = available_formats
                .iter()
                .find(|fmt| fmt.id.0 == CF_UNICODETEXT)
                .map(|fmt| fmt.id);
            guard.remote_image_format = available_formats
                .iter()
                .find(|fmt| fmt.id.0 == CF_DIB)
                .map(|fmt| fmt.id);
        }
    }

    fn on_format_data_request(&mut self, request: FormatDataRequest) {
        let Ok(mut guard) = self.state.lock() else {
            return;
        };
        if request.format.0 == CF_UNICODETEXT {
            let Some(text) = guard.local_text.clone() else {
                return;
            };
            let payload = text
                .encode_utf16()
                .chain(std::iter::once(0))
                .flat_map(u16::to_le_bytes)
                .collect::<Vec<u8>>();
            guard.pending_submit = Some(OwnedFormatDataResponse::new_data(payload));
            return;
        }
        if request.format.0 == CF_DIB {
            let Some(dib) = guard.local_image_dib.clone() else {
                return;
            };
            guard.pending_submit = Some(OwnedFormatDataResponse::new_data(dib));
        }
    }

    fn on_format_data_response(&mut self, response: FormatDataResponse<'_>) {
        let Ok(mut state) = self.state.lock() else {
            return;
        };
        let format = state.pending_paste_format.take();
        if state.remote_formats_changed {
            return;
        }
        match format.map(|format| format.0) {
            Some(CF_UNICODETEXT) if !response.is_error() => {
                state.remote_text = response.to_unicode_string().ok();
            }
            Some(CF_DIB) => {
                if !response.is_error() {
                    state.remote_image_png =
                        crate::clipboard_image::decode_dib_to_png(response.data()).ok();
                }
                if state.remote_image_png.is_none() && state.remote_text_format.is_some() {
                    state.remote_image_format = None;
                    state.remote_formats_changed = true;
                }
            }
            _ => {}
        }
    }

    fn on_file_contents_request(&mut self, _request: FileContentsRequest) {}

    fn on_file_contents_response(&mut self, _response: FileContentsResponse<'_>) {}

    fn on_remote_file_list(
        &mut self,
        _files: &[ironrdp::cliprdr::pdu::FileDescriptor],
        _lock_id: Option<u32>,
    ) {
    }

    fn on_lock(&mut self, _id: LockDataId) {}

    fn on_unlock(&mut self, _id: LockDataId) {}

    fn on_outgoing_locks_expired(&mut self, _ids: &[LockDataId]) {}

    fn on_outgoing_locks_cleared(&mut self, _ids: &[LockDataId]) {}
}

pub fn build_cliprdr(state: Arc<Mutex<RdpClipboardState>>) -> CliprdrClient {
    CliprdrClient::new(Box::new(LuminaCliprdrBackend::new(state)))
}

pub fn build_rdpdr(root: std::path::PathBuf) -> Rdpdr {
    let backend = LuminaRdpdrBackend::new(vec![(1, root)]);
    Rdpdr::new(Box::new(backend), "Lumina".to_owned())
        .with_drives(Some(vec![(1, "Lumina".to_owned())]))
        // Printer channel stub: announce capability but backend returns NOT_SUPPORTED.
        .with_printer(2, "Lumina".to_owned())
}

pub fn unicode_text_format() -> ClipboardFormat {
    ClipboardFormat::new(ClipboardFormatId::new(CF_UNICODETEXT))
}

pub fn dib_image_format() -> ClipboardFormat {
    ClipboardFormat::new(ClipboardFormatId::new(CF_DIB))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn clipboard_reply_uses_its_requested_format() {
        let state = Arc::new(Mutex::new(RdpClipboardState {
            pending_paste_format: Some(ClipboardFormatId::new(CF_DIB)),
            remote_text_format: Some(ClipboardFormatId::new(CF_UNICODETEXT)),
            ..Default::default()
        }));
        let mut backend = LuminaCliprdrBackend::new(state.clone());
        // This is valid UTF-16 but is not the bitmap we requested.
        backend.on_format_data_response(FormatDataResponse::new_data([b'a', 0, 0, 0].as_slice()));
        {
            let mut current = state.lock().unwrap();
            assert!(current.remote_text.is_none());
            assert!(current.remote_image_png.is_none());
            assert!(current.remote_formats_changed);
            assert!(current.pending_paste_format.is_none());
            current.pending_paste_format = current.remote_text_format;
            current.remote_formats_changed = false;
        }
        backend.on_format_data_response(FormatDataResponse::new_data([b'a', 0, 0, 0].as_slice()));
        let current = state.lock().unwrap();
        assert_eq!(current.remote_text.as_deref(), Some("a"));
        assert!(current.remote_image_png.is_none());
    }

    #[test]
    fn remote_copy_tracks_available_text_and_dib_formats() {
        let state = Arc::new(Mutex::new(RdpClipboardState::default()));
        let mut backend = LuminaCliprdrBackend::new(state.clone());
        assert_eq!(backend.temporary_directory(), ".lumina-cliprdr");
        assert!(
            backend
                .client_capabilities()
                .contains(ClipboardGeneralCapabilityFlags::USE_LONG_FORMAT_NAMES)
        );

        backend.on_remote_copy(&[unicode_text_format(), dib_image_format()]);
        {
            let guard = state.lock().unwrap();
            assert!(guard.remote_formats_changed);
            assert_eq!(
                guard.remote_text_format,
                Some(ClipboardFormatId::new(CF_UNICODETEXT))
            );
            assert_eq!(
                guard.remote_image_format,
                Some(ClipboardFormatId::new(CF_DIB))
            );
        }

        // Subsequent remote copy with only an unknown format clears both known handles.
        backend.on_remote_copy(&[ClipboardFormat::new(ClipboardFormatId::new(999))]);
        let guard = state.lock().unwrap();
        assert!(guard.remote_formats_changed);
        assert!(guard.remote_text_format.is_none());
        assert!(guard.remote_image_format.is_none());
    }

    #[test]
    fn format_data_request_encodes_utf16le_with_nul_and_submits_dib_bytes() {
        let state = Arc::new(Mutex::new(RdpClipboardState {
            local_text: Some("Hi 🌍".into()),
            local_image_dib: Some(vec![0xDE, 0xAD, 0xBE, 0xEF]),
            ..Default::default()
        }));
        let mut backend = LuminaCliprdrBackend::new(state.clone());

        backend.on_format_data_request(FormatDataRequest {
            format: ClipboardFormatId::new(CF_UNICODETEXT),
        });
        let submitted = state
            .lock()
            .unwrap()
            .pending_submit
            .take()
            .expect("UTF-16LE response");
        assert_eq!(submitted.to_unicode_string().unwrap(), "Hi 🌍");

        backend.on_format_data_request(FormatDataRequest {
            format: ClipboardFormatId::new(CF_DIB),
        });
        let submitted_dib = state
            .lock()
            .unwrap()
            .pending_submit
            .take()
            .expect("DIB response");
        assert_eq!(submitted_dib.data(), &[0xDE, 0xAD, 0xBE, 0xEF]);

        // Unhandled format leaves pending_submit empty.
        backend.on_format_data_request(FormatDataRequest {
            format: ClipboardFormatId::new(42),
        });
        assert!(state.lock().unwrap().pending_submit.is_none());
    }

    #[test]
    fn stale_format_data_response_is_ignored_and_valid_dib_decodes_to_png() {
        let state = Arc::new(Mutex::new(RdpClipboardState {
            pending_paste_format: Some(ClipboardFormatId::new(CF_UNICODETEXT)),
            remote_formats_changed: true,
            ..Default::default()
        }));
        let mut backend = LuminaCliprdrBackend::new(state.clone());

        // Stale response after newer remote_copy must be discarded.
        backend.on_format_data_response(FormatDataResponse::new_data([b'x', 0, 0, 0].as_slice()));
        {
            let mut guard = state.lock().unwrap();
            assert!(guard.remote_text.is_none());
            assert!(guard.pending_paste_format.is_none());
            guard.remote_formats_changed = false;
            guard.pending_paste_format = Some(ClipboardFormatId::new(CF_DIB));
        }

        // Valid 1x1 24bpp DIB decodes into PNG bytes.
        let mut dib = vec![0u8; 44];
        dib[0..4].copy_from_slice(&40i32.to_le_bytes());
        dib[4..8].copy_from_slice(&1i32.to_le_bytes());
        dib[8..12].copy_from_slice(&1i32.to_le_bytes());
        dib[12..14].copy_from_slice(&1u16.to_le_bytes());
        dib[14..16].copy_from_slice(&24u16.to_le_bytes());
        dib[40..43].copy_from_slice(&[0x10, 0x20, 0x30]);

        backend.on_format_data_response(FormatDataResponse::new_data(dib.as_slice()));
        let png = state
            .lock()
            .unwrap()
            .remote_image_png
            .take()
            .expect("decoded PNG");
        assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));

        // Error response for CF_DIB falls back to text when text format is available.
        {
            let mut guard = state.lock().unwrap();
            guard.pending_paste_format = Some(ClipboardFormatId::new(CF_DIB));
            guard.remote_image_format = Some(ClipboardFormatId::new(CF_DIB));
            guard.remote_text_format = Some(ClipboardFormatId::new(CF_UNICODETEXT));
        }
        backend.on_format_data_response(FormatDataResponse::new_error());
        let guard = state.lock().unwrap();
        assert!(guard.remote_image_format.is_none());
        assert!(guard.remote_formats_changed);
    }

    #[test]
    fn channel_builders_initialize_cliprdr_and_rdpdr() {
        let state = Arc::new(Mutex::new(RdpClipboardState::default()));
        let _cliprdr = build_cliprdr(state);
        let _rdpdr = build_rdpdr(std::env::temp_dir());
    }
}
