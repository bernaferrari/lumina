use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::LazyLock;

use parking_lot::Mutex;

use crate::control::FileStartPayload;
use crate::error::{LuminaError, Result};

#[derive(Debug)]
struct ActiveTransfer {
    file_name: String,
    total_bytes: u64,
    path: PathBuf,
    file: File,
}

static INCOMING_DIR: LazyLock<Mutex<PathBuf>> =
    LazyLock::new(|| Mutex::new(PathBuf::from(".luminaflex/incoming")));

static ACTIVE_TRANSFERS: LazyLock<Mutex<HashMap<String, ActiveTransfer>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// Configure where received files are written (viewer downloads and host uploads).
pub fn set_incoming_directory(path: impl AsRef<Path>) -> Result<()> {
    let path = path.as_ref().to_path_buf();
    fs::create_dir_all(&path)?;
    *INCOMING_DIR.lock() = path;
    Ok(())
}

pub fn incoming_directory() -> Result<PathBuf> {
    let dir = INCOMING_DIR.lock().clone();
    fs::create_dir_all(&dir)?;
    Ok(dir)
}

pub fn register_incoming_transfer(start: &FileStartPayload) -> Result<PathBuf> {
    register_incoming_transfer_to(start, None)
}

pub fn register_incoming_transfer_to(
    start: &FileStartPayload,
    destination_dir: Option<&Path>,
) -> Result<PathBuf> {
    let dir = match destination_dir {
        Some(path) => {
            fs::create_dir_all(path)?;
            path.to_path_buf()
        }
        None => incoming_directory()?,
    };
    let safe_name = sanitize_file_name(&start.file_name);
    let unique_name = if destination_dir.is_some() {
        safe_name
    } else {
        format!("{}_{}", start.transfer_id, safe_name)
    };
    let path = dir.join(&unique_name);
    let file = OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(true)
        .open(&path)?;
    ACTIVE_TRANSFERS.lock().insert(
        start.transfer_id.clone(),
        ActiveTransfer {
            file_name: unique_name,
            total_bytes: start.total_bytes,
            path: path.clone(),
            file,
        },
    );
    Ok(path)
}

pub fn write_incoming_chunk(transfer_id: &str, offset: u64, data: &[u8]) -> Result<u64> {
    let mut transfers = ACTIVE_TRANSFERS.lock();
    let transfer = transfers
        .get_mut(transfer_id)
        .ok_or_else(|| LuminaError::Transport(format!("unknown transfer {transfer_id}")))?;

    transfer
        .file
        .seek(SeekFrom::Start(offset))
        .map_err(LuminaError::Io)?;
    transfer.file.write_all(data).map_err(LuminaError::Io)?;
    transfer.file.flush().map_err(LuminaError::Io)?;

    let chunk_len = u64::try_from(data.len()).unwrap_or(u64::MAX);
    Ok(offset.saturating_add(chunk_len))
}

pub fn transfer_total_bytes(transfer_id: &str) -> Option<u64> {
    ACTIVE_TRANSFERS
        .lock()
        .get(transfer_id)
        .map(|transfer| transfer.total_bytes)
}

pub fn transfer_file_name(transfer_id: &str) -> Option<String> {
    ACTIVE_TRANSFERS
        .lock()
        .get(transfer_id)
        .map(|transfer| transfer.file_name.clone())
}

pub fn finish_transfer(transfer_id: &str) -> Option<PathBuf> {
    ACTIVE_TRANSFERS
        .lock()
        .remove(transfer_id)
        .map(|transfer| transfer.path)
}

fn sanitize_file_name(name: &str) -> String {
    Path::new(name)
        .file_name()
        .and_then(|leaf| leaf.to_str())
        .unwrap_or("received.bin")
        .chars()
        .map(|ch| {
            if ch.is_ascii_alphanumeric() || ch == '.' || ch == '-' || ch == '_' {
                ch
            } else {
                '_'
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitizes_file_names() {
        assert_eq!(sanitize_file_name("../../etc/passwd"), "passwd");
        assert_eq!(sanitize_file_name("my doc (1).pdf"), "my_doc__1_.pdf");
    }
}