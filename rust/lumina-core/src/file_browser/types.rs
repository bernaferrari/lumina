use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DirShortcut {
    pub id: String,
    pub label: String,
    pub path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DirEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct FolderTransferCapability {
    pub version: u32,
    pub download: bool,
    pub upload: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DirListPayload {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub request_id: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub folder_transfer: Option<FolderTransferCapability>,
    pub current_path: String,
    pub parent_path: Option<String>,
    pub entries: Vec<DirEntry>,
    pub shortcuts: Vec<DirShortcut>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// More entries exist than one listing carries ([`MAX_DIR_ENTRIES`]).
    /// Omitted when false, so older viewers see the same shape.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub truncated: bool,
}

impl DirListPayload {
    pub fn unreadable_response() -> Self {
        Self {
            request_id: None,
            folder_transfer: None,
            current_path: String::new(),
            parent_path: None,
            entries: Vec::new(),
            shortcuts: Vec::new(),
            error: Some("The host returned an unreadable directory listing".into()),
            truncated: false,
        }
    }
}

/// Entries one listing returns at most.
pub const MAX_DIR_ENTRIES: usize = 10_000;
/// Directory entries one listing examines at most, hidden ones included.
pub const MAX_DIR_SCAN: usize = 100_000;
/// Serialized entry bytes one listing carries at most, well under the 4 MiB
/// control payload limit.
pub const MAX_DIR_LIST_BYTES: usize = 3 * 1024 * 1024;

/// A single bounded directory response can span multiple ordered SCTP messages.
pub const DIR_LIST_PART_BYTES: usize = 48 * 1024;
const DIR_LIST_PART_HEADER_BYTES: usize = 8;

/// The one answer for a path that is missing, denied, protected or outside
/// home, so a listing never reveals whether some other path exists.
pub const LISTING_NOT_AVAILABLE: &str = "Not found or not available";
/// An allowed path that is a file, not a folder.
pub const LISTING_NOT_A_FOLDER: &str = "Not a folder";

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ListDirPayload {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub request_id: Option<u64>,
    pub path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct FileDownloadRequestPayload {
    pub path: String,
    pub transfer_id: String,
}

pub fn directory_parts(payload: &[u8]) -> impl Iterator<Item = crate::control::ControlMessage> {
    payload
        .chunks(DIR_LIST_PART_BYTES)
        .enumerate()
        .map(move |(index, bytes)| {
            let mut part = Vec::with_capacity(DIR_LIST_PART_HEADER_BYTES + bytes.len());
            part.extend_from_slice(&(payload.len() as u32).to_le_bytes());
            part.extend_from_slice(&((index * DIR_LIST_PART_BYTES) as u32).to_le_bytes());
            part.extend_from_slice(bytes);
            crate::control::ControlMessage {
                kind: crate::control::MSG_DIR_LIST_PART,
                payload: part,
            }
        })
}

#[derive(Default)]
pub struct DirectoryParts {
    expected: usize,
    received: Vec<u8>,
}

impl DirectoryParts {
    /// Parts are authenticated and delivered in order. Reject gaps, a changed
    /// total, and payloads outside the regular directory message budget.
    pub fn receive(&mut self, part: &[u8]) -> crate::error::Result<Option<Vec<u8>>> {
        use crate::error::LuminaError;
        let invalid = || LuminaError::Transport("invalid directory listing part".into());
        let Some((header, bytes)) = part.split_at_checked(DIR_LIST_PART_HEADER_BYTES) else {
            return Err(invalid());
        };
        let total = u32::from_le_bytes([header[0], header[1], header[2], header[3]]) as usize;
        let offset = u32::from_le_bytes([header[4], header[5], header[6], header[7]]) as usize;
        if offset == 0 {
            self.received.clear();
            self.expected = total;
        }
        if total != self.expected
            || total > crate::control::MAX_CONTROL_PAYLOAD_BYTES
            || offset != self.received.len()
            || offset >= total
            || bytes.len() != DIR_LIST_PART_BYTES.min(total - offset)
        {
            return Err(invalid());
        }
        self.received.extend_from_slice(bytes);
        Ok((self.received.len() == total).then(|| std::mem::take(&mut self.received)))
    }
}
