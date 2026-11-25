//! ControlMessage frame codec and typed message constructors.

use crate::error::{LuminaError, Result};

use super::constants::*;
use super::payloads::*;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ControlMessage {
    pub kind: u8,
    pub payload: Vec<u8>,
}

impl ControlMessage {
    pub fn companion_request(payload: &crate::companion::CompanionRequest) -> Self {
        Self {
            kind: MSG_COMPANION_REQUEST,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn companion_response(payload: &crate::companion::CompanionResponse) -> Self {
        Self {
            kind: MSG_COMPANION_RESPONSE,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn clipboard(text: impl Into<String>) -> Self {
        Self::clipboard_payload(&ClipboardPayload::text_only(text))
    }

    pub fn clipboard_payload(payload: &ClipboardPayload) -> Self {
        Self {
            kind: MSG_CLIPBOARD,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn list_displays() -> Self {
        Self {
            kind: MSG_LIST_DISPLAYS,
            payload: Vec::new(),
        }
    }

    /// Browser viewers opt in to an observed selection after the list.
    pub fn requests_display_selection(&self) -> bool {
        self.kind == MSG_LIST_DISPLAYS && self.payload == [1]
    }

    pub fn observed_display(index: usize) -> Self {
        Self::display_selection_message(DisplaySelectionPayload {
            index,
            request_id: 0,
            accepted: true,
            first_frame_us: None,
        })
    }

    /// The host's idle-but-healthy production statement
    /// ([`MSG_DESKTOP_IDLE`]); no payload.
    pub fn desktop_idle_healthy() -> Self {
        Self {
            kind: MSG_DESKTOP_IDLE,
            payload: Vec::new(),
        }
    }

    pub fn display_list(displays: &[DisplayInfo]) -> Self {
        let payload = serde_json::to_vec(displays).unwrap_or_default();
        Self {
            kind: MSG_DISPLAY_LIST,
            payload,
        }
    }

    pub fn select_display(index: usize) -> Self {
        let payload = serde_json::to_vec(&SelectDisplayPayload {
            index,
            request_id: None,
            display_name: None,
            frame_proof: true,
        })
        .unwrap_or_default();
        Self {
            kind: MSG_SELECT_DISPLAY,
            payload,
        }
    }

    pub fn select_display_proven(index: usize, name: String, request_id: u32) -> Self {
        let payload = serde_json::to_vec(&SelectDisplayPayload {
            index,
            request_id: Some(request_id),
            display_name: Some(name),
            frame_proof: true,
        })
        .unwrap_or_default();
        Self {
            kind: MSG_SELECT_DISPLAY_PROVEN,
            payload,
        }
    }

    pub fn display_selection(request: &SelectDisplayPayload, accepted: bool) -> Option<Self> {
        Self::display_selection_with_frame(request, accepted, None)
    }

    pub fn display_selection_with_frame(
        request: &SelectDisplayPayload,
        accepted: bool,
        first_frame_us: Option<u64>,
    ) -> Option<Self> {
        Some(Self::display_selection_message(DisplaySelectionPayload {
            index: request.index,
            request_id: request.request_id?,
            accepted,
            first_frame_us,
        }))
    }

    fn display_selection_message(selection: DisplaySelectionPayload) -> Self {
        Self {
            kind: MSG_DISPLAY_SELECTION,
            payload: serde_json::to_vec(&selection).unwrap_or_default(),
        }
    }

    pub fn list_dir(path: impl Into<String>) -> Self {
        Self::list_dir_request(path, None)
    }

    pub fn list_dir_request(path: impl Into<String>, request_id: Option<u64>) -> Self {
        let payload = serde_json::to_vec(&crate::file_browser::ListDirPayload {
            path: path.into(),
            request_id,
        })
        .unwrap_or_default();
        Self {
            kind: MSG_LIST_DIR,
            payload,
        }
    }

    pub fn dir_list(payload: &crate::file_browser::DirListPayload) -> Self {
        Self {
            kind: MSG_DIR_LIST,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn file_download_request(path: impl Into<String>, transfer_id: impl Into<String>) -> Self {
        let payload = serde_json::to_vec(&crate::file_browser::FileDownloadRequestPayload {
            path: path.into(),
            transfer_id: transfer_id.into(),
        })
        .unwrap_or_default();
        Self {
            kind: MSG_FILE_DOWNLOAD_REQUEST,
            payload,
        }
    }

    pub fn file_start(payload: &FileStartPayload) -> Self {
        Self {
            kind: MSG_FILE_START,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn file_chunk(transfer_id: &str, offset: u64, data: &[u8], eof: bool) -> Self {
        let id_bytes = transfer_id.as_bytes();
        let id_len = u32::try_from(id_bytes.len()).unwrap_or(u32::MAX);
        let mut payload = Vec::with_capacity(13 + id_bytes.len() + data.len());
        payload.extend_from_slice(&id_len.to_le_bytes());
        payload.extend_from_slice(id_bytes);
        payload.extend_from_slice(&offset.to_le_bytes());
        payload.push(u8::from(eof));
        payload.extend_from_slice(data);
        Self {
            kind: MSG_FILE_CHUNK,
            payload,
        }
    }

    pub fn collab_cursor(payload: &CollabCursorPayload) -> Self {
        Self {
            kind: MSG_COLLAB_CURSOR,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn collab_participant(payload: &CollabParticipantPayload) -> Self {
        Self {
            kind: MSG_COLLAB_PARTICIPANT,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn audio_frame(payload: &AudioFramePayload) -> Self {
        Self {
            kind: MSG_AUDIO_FRAME,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn viewer_video(payload: &ViewerVideoPayload) -> Self {
        Self {
            kind: MSG_VIEWER_VIDEO,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn stream_config(payload: &StreamConfigPayload) -> Self {
        Self {
            kind: MSG_STREAM_CONFIG,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn input(serialized: impl AsRef<str>) -> Self {
        Self {
            kind: MSG_INPUT,
            payload: serialized.as_ref().as_bytes().to_vec(),
        }
    }

    pub fn set_scroll_dir(reversed: bool) -> Self {
        let payload = serde_json::to_vec(&ScrollDirectionPayload { reversed }).unwrap_or_default();
        Self {
            kind: MSG_SET_SCROLL_DIR,
            payload,
        }
    }

    /// Build a remote power-action request. `action` is `"reboot"`, `"shutdown"`,
    /// `"lock"`, or `"logoff"`.
    pub fn power_action(action: &str) -> Self {
        let payload = serde_json::to_vec(&PowerActionPayload {
            action: action.to_owned(),
        })
        .unwrap_or_default();
        Self {
            kind: MSG_POWER_ACTION,
            payload,
        }
    }

    pub fn chat(text: impl Into<String>, from_host: bool) -> Self {
        let timestamp_us = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_micros() as u64)
            .unwrap_or(0);
        Self {
            kind: MSG_CHAT,
            payload: serde_json::to_vec(&ChatMessagePayload {
                text: text.into(),
                timestamp_us,
                from_host,
            })
            .unwrap_or_default(),
        }
    }

    /// Build a switch-sides (reverse-control) signal — an empty payload whose
    /// receipt toggles the input direction on both peers.
    pub fn switch_sides() -> Self {
        Self {
            kind: MSG_SWITCH_SIDES,
            payload: Vec::new(),
        }
    }

    pub fn file_ack(transfer_id: impl Into<String>, bytes_received: u64) -> Self {
        let payload = serde_json::to_vec(&FileAckPayload {
            transfer_id: transfer_id.into(),
            bytes_received,
        })
        .unwrap_or_default();
        Self {
            kind: MSG_FILE_ACK,
            payload,
        }
    }

    pub fn viewer_waiting(payload: &ViewerWaitingPayload) -> Self {
        Self {
            kind: MSG_VIEWER_WAITING,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn permission_request(payload: &PermissionRequestPayload) -> Self {
        Self {
            kind: MSG_PERMISSION_REQUEST,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn permission_response(payload: &PermissionResponsePayload) -> Self {
        Self {
            kind: MSG_PERMISSION_RESPONSE,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn session_transfer(payload: &SessionTransferPayload) -> Self {
        Self {
            kind: MSG_SESSION_TRANSFER,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn transfer_accept(payload: &SessionTransferPayload) -> Self {
        Self {
            kind: MSG_TRANSFER_ACCEPT,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn transfer_decline(payload: &SessionTransferPayload) -> Self {
        Self {
            kind: MSG_TRANSFER_DECLINE,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    /// Build a [`MSG_VPN_START`] request carrying the tunnel configuration.
    pub fn vpn_start(config: &VpnConfig) -> Self {
        Self {
            kind: MSG_VPN_START,
            payload: serde_json::to_vec(config).unwrap_or_default(),
        }
    }

    /// Build a [`MSG_VPN_STOP`] signal — empty payload.
    pub fn vpn_stop() -> Self {
        Self {
            kind: MSG_VPN_STOP,
            payload: Vec::new(),
        }
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut buf = Vec::with_capacity(9 + self.payload.len());
        buf.extend_from_slice(&CONTROL_MAGIC);
        buf.push(self.kind);
        buf.extend_from_slice(
            &u32::try_from(self.payload.len())
                .unwrap_or(u32::MAX)
                .to_le_bytes(),
        );
        buf.extend_from_slice(&self.payload);
        buf
    }

    pub fn decode(bytes: &[u8]) -> Result<Self> {
        if bytes.len() < 9 {
            return Err(LuminaError::Transport("control packet too short".into()));
        }
        if bytes[..4] != CONTROL_MAGIC {
            return Err(LuminaError::Transport("invalid control magic".into()));
        }
        let kind = bytes[4];
        let payload_len = usize::try_from(u32::from_le_bytes(
            bytes[5..9]
                .try_into()
                .map_err(|_| LuminaError::Transport("control length".into()))?,
        ))
        .map_err(|_| LuminaError::Transport("control payload overflow".into()))?;
        if payload_len > MAX_CONTROL_PAYLOAD_BYTES {
            return Err(LuminaError::Transport(
                "control payload exceeds configured limit".into(),
            ));
        }
        let frame_len = 9usize
            .checked_add(payload_len)
            .ok_or_else(|| LuminaError::Transport("control frame length overflow".into()))?;
        if bytes.len() < frame_len {
            return Err(LuminaError::Transport("truncated control payload".into()));
        }
        if bytes.len() != frame_len {
            return Err(LuminaError::Transport(
                "trailing bytes after control payload".into(),
            ));
        }
        Ok(Self {
            kind,
            payload: bytes[9..9 + payload_len].to_vec(),
        })
    }

    /// [`decode`](Self::decode), then refuse a frame that does not belong to
    /// `phase` (see [`ControlPhase`]).
    pub fn decode_in(bytes: &[u8], phase: ControlPhase) -> Result<Self> {
        phase.check_frame(bytes)?;
        let message = Self::decode(bytes)?;
        phase.check(message.kind, message.payload.len())?;
        Ok(message)
    }
}
