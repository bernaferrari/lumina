use std::collections::{HashMap, HashSet};
use std::io::{self, Write};

use serde::{Deserialize, Serialize};

use super::fs_ops::{invalid, valid_component, valid_components};

pub const MAX_FOLDER_ENTRIES: usize = 4096;
pub const MAX_FOLDER_DEPTH: usize = 64;
pub const MAX_FOLDER_MANIFEST_BYTES: usize = 2 * 1024 * 1024;
pub const MAX_FOLDER_PAGE_BYTES: usize = 48 * 1024;
const PAGE_PAYLOAD_BYTES: usize = MAX_FOLDER_PAGE_BYTES - 1024;

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum FolderEntryKind {
    Directory,
    File,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub struct FolderEntry {
    pub id: u32,
    pub components: Vec<String>,
    pub kind: FolderEntryKind,
    pub size: u64,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub struct FolderManifest {
    pub version: u32,
    pub root_name: String,
    pub entries: Vec<FolderEntry>,
    pub total_bytes: u64,
}

#[derive(Debug, Serialize)]
pub struct FolderManifestPage<'a> {
    pub version: u32,
    pub root_name: &'a str,
    pub total_entries: usize,
    pub total_bytes: u64,
    pub entries: &'a [FolderEntry],
    pub next_cursor: Option<usize>,
}

impl FolderManifest {
    /// The complete manifest must be validated before allocating destinations.
    pub fn validate(&self) -> io::Result<()> {
        if self.version != 1 || self.entries.len() > MAX_FOLDER_ENTRIES {
            return Err(invalid("Folder manifest exceeds supported limits"));
        }
        valid_component(&self.root_name)?;
        let mut ids = HashSet::new();
        let mut paths = HashMap::new();
        let mut bytes = 0u64;
        for entry in &self.entries {
            valid_components(&entry.components)?;
            if entry.id == 0 || !ids.insert(entry.id) {
                return Err(invalid("Duplicate folder entry identity"));
            }
            if paths
                .insert(entry.components.clone(), entry.kind.clone())
                .is_some()
            {
                return Err(invalid("Duplicate folder path"));
            }
            match entry.kind {
                FolderEntryKind::Directory if entry.size != 0 => {
                    return Err(invalid("A directory cannot declare file bytes"));
                }
                FolderEntryKind::File => {
                    bytes = bytes
                        .checked_add(entry.size)
                        .ok_or_else(|| invalid("Folder size overflow"))?;
                }
                FolderEntryKind::Directory => {}
            }
        }
        for entry in &self.entries {
            for depth in 1..entry.components.len() {
                if paths.get(&entry.components[..depth]) != Some(&FolderEntryKind::Directory) {
                    return Err(invalid("Missing or non-directory folder parent"));
                }
            }
        }
        if bytes != self.total_bytes
            || bytes > i64::MAX as u64
            || encoded_size(self)? > MAX_FOLDER_MANIFEST_BYTES
        {
            return Err(invalid("Folder manifest size is invalid"));
        }
        Ok(())
    }

    /// Reserves 1 KiB for the future authenticated control envelope/plan identity.
    /// The actual envelope must also enforce the final 48 KiB bound at integration.
    pub fn page(&self, cursor: usize) -> io::Result<FolderManifestPage<'_>> {
        if cursor > self.entries.len() {
            return Err(invalid("Folder page cursor is invalid"));
        }
        let header = FolderManifestPage {
            version: self.version,
            root_name: &self.root_name,
            total_entries: self.entries.len(),
            total_bytes: self.total_bytes,
            entries: &[],
            next_cursor: Some(MAX_FOLDER_ENTRIES),
        };
        let mut size = encoded_size(&header)?;
        let mut end = cursor;
        while end < self.entries.len() {
            let row = encoded_size(&self.entries[end])? + usize::from(end != cursor);
            let candidate = size
                .checked_add(row)
                .ok_or_else(|| invalid("Folder page size overflow"))?;
            if candidate > PAGE_PAYLOAD_BYTES {
                break;
            }
            size = candidate;
            end += 1;
        }
        if end == cursor && cursor != self.entries.len() {
            return Err(invalid("Folder entry exceeds the page limit"));
        }
        let page = FolderManifestPage {
            version: self.version,
            root_name: &self.root_name,
            total_entries: self.entries.len(),
            total_bytes: self.total_bytes,
            entries: &self.entries[cursor..end],
            next_cursor: (end < self.entries.len()).then_some(end),
        };
        if encoded_size(&page)? > PAGE_PAYLOAD_BYTES {
            return Err(invalid("Folder page exceeds its payload budget"));
        }
        Ok(page)
    }
}

struct CountBytes(usize);
impl Write for CountBytes {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.0 = self
            .0
            .checked_add(bytes.len())
            .ok_or_else(|| invalid("Manifest size overflow"))?;
        // Stop serialization immediately after the largest accepted metadata budget.
        if self.0 > MAX_FOLDER_MANIFEST_BYTES {
            return Err(invalid("Folder manifest exceeds 2 MiB"));
        }
        Ok(bytes.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

pub(super) fn encoded_size(value: &impl Serialize) -> io::Result<usize> {
    let mut count = CountBytes(0);
    serde_json::to_writer(&mut count, value).map_err(io::Error::other)?;
    Ok(count.0)
}
