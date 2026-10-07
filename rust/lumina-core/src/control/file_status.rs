//! Typed file receiver responses; enabled only by authenticated session intent.
use super::{parse_json, validate_transfer_id, ControlMessage, MSG_FILE_ACK};
use crate::error::{LuminaError, Result};
use serde::{Deserialize, Serialize};

pub const MSG_FILE_CANCEL: u8 = 56;
pub const SESSION_FEATURE_FILE_TRANSFER_STATUS: &str = "file_transfer_status_v1";

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum FileTransferState {
    Accepted,
    Progress,
    Completed,
    Failed,
    Cancelled,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum FileTransferFailure {
    PermissionDenied,
    DestinationUnavailable,
    DestinationExists,
    SourceUnavailable,
    ReadFailed,
    WriteFailed,
    Incomplete,
    UnknownTransfer,
    InvalidTransfer,
    TooManyTransfers,
    TimedOut,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct FileTransferResponse {
    pub transfer_id: String,
    pub bytes_received: u64,
    pub total_bytes: u64,
    pub state: FileTransferState,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<FileTransferFailure>,
}

impl FileTransferResponse {
    pub fn validate(&self) -> Result<()> {
        validate_transfer_id(&self.transfer_id)?;
        let valid = self.bytes_received <= self.total_bytes
            && match self.state {
                FileTransferState::Accepted => self.bytes_received == 0 && self.error.is_none(),
                FileTransferState::Progress | FileTransferState::Cancelled => self.error.is_none(),
                FileTransferState::Completed => {
                    self.bytes_received == self.total_bytes && self.error.is_none()
                }
                FileTransferState::Failed => self.error.is_some(),
            };
        if !valid {
            return Err(LuminaError::Transport(
                "invalid file receiver response".into(),
            ));
        }
        Ok(())
    }

    pub fn is_terminal(&self) -> bool {
        matches!(
            self.state,
            FileTransferState::Completed | FileTransferState::Failed | FileTransferState::Cancelled
        )
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct FileTransferCancel {
    pub transfer_id: String,
}

impl ControlMessage {
    pub fn file_transfer_response(response: &FileTransferResponse) -> Self {
        Self {
            kind: MSG_FILE_ACK,
            payload: serde_json::to_vec(response).expect("file response serializes"),
        }
    }

    pub fn parse_file_transfer_response(&self) -> Result<FileTransferResponse> {
        let response: FileTransferResponse = parse_json(&self.payload)?;
        response.validate()?;
        Ok(response)
    }

    pub fn file_transfer_cancel(transfer_id: String) -> Self {
        Self {
            kind: MSG_FILE_CANCEL,
            payload: serde_json::to_vec(&FileTransferCancel { transfer_id })
                .expect("file cancel serializes"),
        }
    }

    pub fn parse_file_transfer_cancel(&self) -> Result<FileTransferCancel> {
        let request: FileTransferCancel = parse_json(&self.payload)?;
        validate_transfer_id(&request.transfer_id)?;
        Ok(request)
    }
}
