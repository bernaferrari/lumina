//! Bounded authenticated folder operations. File permission is still connection owned.
use super::{parse_json, validate_transfer_id, ControlMessage};
use crate::error::{LuminaError, Result};
use crate::folder_transfer::{
    FolderEntry, FolderManifest, MAX_FOLDER_ENTRIES, MAX_FOLDER_PAGE_BYTES,
};
use serde::{Deserialize, Serialize};

pub const MSG_FOLDER_REQUEST: u8 = 57;
pub const MSG_FOLDER_RESPONSE: u8 = 58;
// Maximum includes the control header and encrypted framing on both transports.
const ENVELOPE_RESERVE: usize = 9 + 28 + 4;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct FolderHeader {
    pub root_name: String,
    pub total_entries: u32,
    pub total_bytes: u64,
}
impl FolderHeader {
    pub fn validate(&self) -> Result<()> {
        if self.total_entries as usize > MAX_FOLDER_ENTRIES || self.total_bytes > i64::MAX as u64 {
            return Err(LuminaError::Transport(
                "Folder exceeds supported limits".into(),
            ));
        }
        FolderManifest {
            version: 1,
            root_name: self.root_name.clone(),
            entries: vec![],
            total_bytes: 0,
        }
        .validate()
        .map_err(LuminaError::Io)
    }
}
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "operation", rename_all = "snake_case", deny_unknown_fields)]
pub enum FolderOperation {
    PrepareDownload {
        path: String,
    },
    BeginUpload {
        destination: String,
        header: FolderHeader,
    },
    UploadPage {
        group_id: String,
        cursor: u32,
        entries: Vec<FolderEntry>,
    },
    SealUpload {
        group_id: String,
    },
    Page {
        group_id: String,
        cursor: u32,
    },
    DownloadEntry {
        group_id: String,
        entry_id: u32,
        transfer_id: String,
    },
    UploadEntry {
        group_id: String,
        entry_id: u32,
        transfer_id: String,
    },
    Finish {
        group_id: String,
    },
    Cancel {
        group_id: String,
    },
    CancelPending {
        request_id: String,
    },
}
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct FolderRequest {
    pub version: u32,
    pub request_id: String,
    pub operation: FolderOperation,
}
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum FolderFailure {
    PermissionDenied,
    SourceUnavailable,
    DestinationUnavailable,
    DestinationExists,
    InvalidManifest,
    UnknownGroup,
    InvalidEntry,
    Busy,
    Incomplete,
    TimedOut,
    ReadFailed,
    WriteFailed,
}
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum FolderConfirmation {
    Confirmed,
    PublishedUnconfirmed,
}
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "outcome", rename_all = "snake_case", deny_unknown_fields)]
pub enum FolderOutcome {
    Prepared {
        group_id: String,
        header: FolderHeader,
    },
    Manifest {
        group_id: String,
        cursor: u32,
        entries: Vec<FolderEntry>,
        next_cursor: Option<u32>,
    },
    Ready {
        group_id: String,
    },
    Bound {
        group_id: String,
        entry_id: u32,
        transfer_id: String,
    },
    Completed {
        group_id: String,
        total_bytes: u64,
        confirmation: FolderConfirmation,
    },
    Cancelled {
        group_id: String,
    },
    CancelledPending {
        request_id: String,
    },
    Failed {
        error: FolderFailure,
    },
}
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct FolderResponse {
    pub version: u32,
    pub request_id: String,
    pub outcome: FolderOutcome,
}
fn bad() -> LuminaError {
    LuminaError::Transport("Invalid folder operation".into())
}
fn path(value: &str) -> Result<()> {
    if value.is_empty() || value.len() > 4096 || value.chars().any(char::is_control) {
        return Err(bad());
    }
    Ok(())
}
fn id(value: &str) -> Result<()> {
    validate_transfer_id(value)
}
impl FolderRequest {
    pub fn validate(&self) -> Result<()> {
        if self.version != 1 {
            return Err(bad());
        }
        id(&self.request_id)?;
        match &self.operation {
            FolderOperation::PrepareDownload { path: value } => path(value)?,
            FolderOperation::BeginUpload {
                destination,
                header,
            } => {
                path(destination)?;
                header.validate()?;
            }
            FolderOperation::UploadPage {
                group_id,
                cursor,
                entries,
            } => {
                id(group_id)?;
                if *cursor as usize > MAX_FOLDER_ENTRIES
                    || entries.is_empty()
                    || entries.len() > MAX_FOLDER_ENTRIES - *cursor as usize
                {
                    return Err(bad());
                }
            }
            FolderOperation::Page { group_id, cursor } => {
                id(group_id)?;
                if *cursor as usize > MAX_FOLDER_ENTRIES {
                    return Err(bad());
                }
            }
            FolderOperation::DownloadEntry {
                group_id,
                entry_id,
                transfer_id,
            }
            | FolderOperation::UploadEntry {
                group_id,
                entry_id,
                transfer_id,
            } => {
                id(group_id)?;
                id(transfer_id)?;
                if *entry_id == 0 {
                    return Err(bad());
                }
            }
            FolderOperation::SealUpload { group_id }
            | FolderOperation::Finish { group_id }
            | FolderOperation::Cancel { group_id } => id(group_id)?,
            FolderOperation::CancelPending { request_id } => id(request_id)?,
        }
        bound(self)
    }
}
impl FolderResponse {
    pub fn validate(&self) -> Result<()> {
        if self.version != 1 {
            return Err(bad());
        }
        id(&self.request_id)?;
        match &self.outcome {
            FolderOutcome::Prepared { group_id, header } => {
                id(group_id)?;
                header.validate()?;
            }
            FolderOutcome::Manifest {
                group_id,
                cursor,
                entries,
                next_cursor,
            } => {
                id(group_id)?;
                let end = (*cursor as usize)
                    .checked_add(entries.len())
                    .ok_or_else(bad)?;
                if end > MAX_FOLDER_ENTRIES
                    || next_cursor.is_some_and(|next| next as usize != end || entries.is_empty())
                {
                    return Err(bad());
                }
            }
            FolderOutcome::Ready { group_id } | FolderOutcome::Cancelled { group_id } => {
                id(group_id)?
            }
            FolderOutcome::Bound {
                group_id,
                entry_id,
                transfer_id,
            } => {
                id(group_id)?;
                id(transfer_id)?;
                if *entry_id == 0 {
                    return Err(bad());
                }
            }
            FolderOutcome::Completed {
                group_id,
                total_bytes,
                ..
            } => {
                id(group_id)?;
                if *total_bytes > i64::MAX as u64 {
                    return Err(bad());
                }
            }
            FolderOutcome::CancelledPending { request_id } => id(request_id)?,
            FolderOutcome::Failed { .. } => {}
        }
        bound(self)
    }
}
fn bound(value: &impl Serialize) -> Result<()> {
    if serde_json::to_vec(value).map_err(|_| bad())?.len() + ENVELOPE_RESERVE
        > MAX_FOLDER_PAGE_BYTES
    {
        return Err(bad());
    }
    Ok(())
}
impl ControlMessage {
    pub fn folder_request(request: &FolderRequest) -> Result<Self> {
        request.validate()?;
        Ok(Self {
            kind: MSG_FOLDER_REQUEST,
            payload: serde_json::to_vec(request).map_err(|_| bad())?,
        })
    }
    pub fn parse_folder_request(&self) -> Result<FolderRequest> {
        if self.kind != MSG_FOLDER_REQUEST
            || self.payload.len() + ENVELOPE_RESERVE > MAX_FOLDER_PAGE_BYTES
        {
            return Err(bad());
        }
        let request: FolderRequest = parse_json(&self.payload)?;
        request.validate()?;
        Ok(request)
    }
    pub fn folder_response(response: &FolderResponse) -> Result<Self> {
        response.validate()?;
        Ok(Self {
            kind: MSG_FOLDER_RESPONSE,
            payload: serde_json::to_vec(response).map_err(|_| bad())?,
        })
    }
    pub fn parse_folder_response(&self) -> Result<FolderResponse> {
        if self.kind != MSG_FOLDER_RESPONSE
            || self.payload.len() + ENVELOPE_RESERVE > MAX_FOLDER_PAGE_BYTES
        {
            return Err(bad());
        }
        let response: FolderResponse = parse_json(&self.payload)?;
        response.validate()?;
        Ok(response)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn folder_wire_round_trip_preserves_unicode_and_rejects_unknown_version_fields_and_bad_cursor()
    {
        let request = FolderRequest {
            version: 1,
            request_id: "owned-request".into(),
            operation: FolderOperation::BeginUpload {
                destination: "/home/user/Downloads".into(),
                header: FolderHeader {
                    root_name: "旅行 📁".into(),
                    total_entries: 0,
                    total_bytes: 0,
                },
            },
        };
        assert_eq!(
            ControlMessage::folder_request(&request)
                .unwrap()
                .parse_folder_request()
                .unwrap(),
            request
        );
        let mut unsupported = request.clone();
        unsupported.version = 2;
        assert!(ControlMessage::folder_request(&unsupported).is_err());
        let message = ControlMessage { kind: MSG_FOLDER_REQUEST, payload: br#"{"version":1,"request_id":"owned","operation":{"operation":"page","group_id":"g","cursor":4097}}"#.to_vec() };
        assert!(message.parse_folder_request().is_err());
        let message = ControlMessage { kind: MSG_FOLDER_REQUEST, payload: br#"{"version":1,"request_id":"owned","extra":true,"operation":{"operation":"cancel","group_id":"g"}}"#.to_vec() };
        assert!(message.parse_folder_request().is_err());
    }
    #[test]
    fn malformed_folder_pages_and_full_encrypted_envelopes_are_bounded() {
        let mut request = FolderRequest {
            version: 1,
            request_id: "page".into(),
            operation: FolderOperation::UploadPage {
                group_id: "g".into(),
                cursor: 0,
                entries: vec![],
            },
        };
        assert!(request.validate().is_err());
        request.operation = FolderOperation::UploadPage {
            group_id: "g".into(),
            cursor: 0,
            entries: vec![FolderEntry {
                id: 1,
                components: vec!["a".repeat(MAX_FOLDER_PAGE_BYTES)],
                kind: crate::folder_transfer::FolderEntryKind::File,
                size: 0,
            }],
        };
        assert!(request.validate().is_err());
        let response = FolderResponse {
            version: 1,
            request_id: "page".into(),
            outcome: FolderOutcome::Manifest {
                group_id: "g".into(),
                cursor: 0,
                entries: vec![],
                next_cursor: Some(0),
            },
        };
        assert!(response.validate().is_err());
    }
}
