//! Typed payload parsers on [`super::ControlMessage`] using bounded JSON validation.

use crate::error::{LuminaError, Result};

use super::constants::{FILE_CHUNK_SIZE, MAX_FILE_PATH_BYTES, MAX_TRANSFER_ID_BYTES};
use super::json::{self, parse_json, validate_json_shape};
use super::message::ControlMessage;
use super::payloads::*;

impl ControlMessage {
    pub fn parse_clipboard(&self) -> Result<ClipboardPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_companion_response(&self) -> Result<crate::companion::CompanionResponse> {
        let response: crate::companion::CompanionResponse = parse_json(&self.payload)?;
        response
            .validate()
            .map_err(LuminaError::Transport)
            .map(|()| response)
    }

    pub fn clipboard_text(&self) -> Result<String> {
        Ok(self.parse_clipboard()?.text)
    }

    pub fn parse_display_list(&self) -> Result<Vec<DisplayInfo>> {
        parse_json(&self.payload)
    }

    pub fn parse_select_display_index(&self) -> Result<usize> {
        Ok(self.parse_select_display()?.index)
    }

    pub fn parse_select_display(&self) -> Result<SelectDisplayPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_display_selection(&self) -> Result<DisplaySelectionPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_file_start(&self) -> Result<FileStartPayload> {
        let payload: FileStartPayload = parse_json(&self.payload)?;
        payload.validate()?;
        Ok(payload)
    }

    pub fn parse_file_ack(&self) -> Result<FileAckPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_collab_cursor(&self) -> Result<CollabCursorPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_collab_participant(&self) -> Result<CollabParticipantPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_audio_frame(&self) -> Result<AudioFramePayload> {
        parse_json(&self.payload)
    }

    pub fn parse_viewer_video(&self) -> Result<ViewerVideoPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_stream_config(&self) -> Result<StreamConfigPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_input_json(&self) -> Result<String> {
        validate_json_shape(&self.payload)?;
        String::from_utf8(self.payload.clone())
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub fn parse_scroll_dir(&self) -> Result<bool> {
        let payload: ScrollDirectionPayload = parse_json(&self.payload)?;
        Ok(payload.reversed)
    }

    pub fn parse_power_action(&self) -> Result<PowerActionPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_chat(&self) -> Result<ChatMessagePayload> {
        parse_json(&self.payload)
    }

    pub fn parse_list_dir(&self) -> Result<crate::file_browser::ListDirPayload> {
        let payload: crate::file_browser::ListDirPayload = parse_json(&self.payload)?;
        validate_text_field("directory path", &payload.path, MAX_FILE_PATH_BYTES, true)?;
        Ok(payload)
    }

    pub fn parse_dir_list(&self) -> Result<crate::file_browser::DirListPayload> {
        json::validate_json_sequences(&self.payload, crate::file_browser::MAX_DIR_ENTRIES)?;
        serde_json::from_slice(&self.payload)
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub fn parse_file_download_request(
        &self,
    ) -> Result<crate::file_browser::FileDownloadRequestPayload> {
        let payload: crate::file_browser::FileDownloadRequestPayload = parse_json(&self.payload)?;
        validate_text_field("download path", &payload.path, MAX_FILE_PATH_BYTES, false)?;
        validate_transfer_id(&payload.transfer_id)?;
        Ok(payload)
    }

    pub fn parse_file_chunk(&self) -> Result<(String, u64, bool, Vec<u8>)> {
        if self.payload.len() < 13 {
            return Err(LuminaError::Transport("file chunk too short".into()));
        }
        let id_len = usize::try_from(u32::from_le_bytes(
            self.payload[0..4]
                .try_into()
                .map_err(|_| LuminaError::Transport("chunk id length".into()))?,
        ))
        .map_err(|_| LuminaError::Transport("chunk id overflow".into()))?;
        if id_len == 0 || id_len > MAX_TRANSFER_ID_BYTES {
            return Err(LuminaError::Transport(
                "file chunk transfer id exceeds configured limit".into(),
            ));
        }
        if self.payload.len() < 4 + id_len + 9 {
            return Err(LuminaError::Transport("truncated file chunk".into()));
        }
        let transfer_id = String::from_utf8(self.payload[4..4 + id_len].to_vec())
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        if transfer_id.chars().any(char::is_control) {
            return Err(LuminaError::Transport(
                "file chunk transfer id contains control characters".into(),
            ));
        }
        let offset_start = 4 + id_len;
        let offset = u64::from_le_bytes(
            self.payload[offset_start..offset_start + 8]
                .try_into()
                .map_err(|_| LuminaError::Transport("chunk offset".into()))?,
        );
        let eof = match self.payload[offset_start + 8] {
            0 => false,
            1 => true,
            _ => {
                return Err(LuminaError::Transport(
                    "file chunk eof flag is not a boolean".into(),
                ));
            }
        };
        let data = self.payload[offset_start + 9..].to_vec();
        if data.len() > FILE_CHUNK_SIZE {
            return Err(LuminaError::Transport(
                "file chunk exceeds configured limit".into(),
            ));
        }
        Ok((transfer_id, offset, eof, data))
    }

    pub fn parse_viewer_waiting(&self) -> Result<ViewerWaitingPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_permission_request(&self) -> Result<PermissionRequestPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_permission_response(&self) -> Result<PermissionResponsePayload> {
        parse_json(&self.payload)
    }

    pub fn parse_session_transfer(&self) -> Result<SessionTransferPayload> {
        if self.payload.len() > SESSION_TRANSFER_MAX_BYTES {
            return Err(LuminaError::Transport(
                "session transfer payload exceeds its limit".into(),
            ));
        }
        let payload: SessionTransferPayload = parse_json(&self.payload)?;
        payload.validate().map_err(LuminaError::Transport)?;
        Ok(payload)
    }

    /// Parse the [`VpnConfig`] carried by a [`super::MSG_VPN_START`] message.
    pub fn parse_vpn_config(&self) -> Result<VpnConfig> {
        parse_json(&self.payload)
    }
}
