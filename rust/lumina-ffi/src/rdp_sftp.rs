use std::path::Path;

use crate::LuminaFfiError;
use crate::vnc_sftp::{LuminaSftpEntry, LuminaSftpListing, LuminaSshExecResult};

#[uniffi::export]
pub fn rdp_sftp_open(config: crate::vnc::LuminaVncSshConfig) -> Result<(), LuminaFfiError> {
    crate::rdp::sftp_owner()?.open(config)
}

#[uniffi::export]
pub fn rdp_sftp_open_owned(
    generation: u64,
    config: crate::vnc::LuminaVncSshConfig,
) -> Result<(), LuminaFfiError> {
    crate::rdp::sftp_owner_for(generation)?.open(config)
}

#[uniffi::export]
pub fn rdp_sftp_is_open_owned(generation: u64) -> bool {
    crate::rdp::sftp_owner_for(generation)
        .and_then(|owner| owner.client())
        .is_ok()
}

#[uniffi::export]
pub fn rdp_sftp_close() {
    if let Ok(owner) = crate::rdp::sftp_owner() {
        owner.close();
    }
}

#[uniffi::export]
pub fn rdp_sftp_is_open() -> bool {
    crate::rdp::sftp_owner()
        .and_then(|owner| owner.client())
        .is_ok()
}

#[uniffi::export]
pub fn rdp_sftp_list(path: String) -> Result<LuminaSftpListing, LuminaFfiError> {
    list(crate::rdp::sftp_owner()?, path)
}

#[uniffi::export]
pub fn rdp_sftp_list_owned(
    generation: u64,
    path: String,
) -> Result<LuminaSftpListing, LuminaFfiError> {
    list(crate::rdp::sftp_owner_for(generation)?, path)
}

fn list(
    owner: std::sync::Arc<crate::vnc_sftp::SftpOwner>,
    path: String,
) -> Result<LuminaSftpListing, LuminaFfiError> {
    let handle = owner.client()?;
    let client = handle.lock().map_err(|_| LuminaFfiError::Transport)?;
    owner.require_current(&handle)?;
    let current = if path.is_empty() {
        ".".to_string()
    } else {
        path
    };
    let entries = client
        .list_directory(&current)
        .map_err(|_| LuminaFfiError::Transport)?
        .into_iter()
        .map(to_entry)
        .collect();
    let parent_path = parent_of(&current);
    Ok(LuminaSftpListing {
        current_path: current,
        parent_path,
        entries,
    })
}

#[uniffi::export]
pub fn rdp_sftp_download(remote_path: String, local_path: String) -> Result<u64, LuminaFfiError> {
    download(crate::rdp::sftp_owner()?, remote_path, local_path)
}

#[uniffi::export]
pub fn rdp_sftp_download_owned(
    generation: u64,
    remote_path: String,
    local_path: String,
) -> Result<u64, LuminaFfiError> {
    download(
        crate::rdp::sftp_owner_for(generation)?,
        remote_path,
        local_path,
    )
}

fn download(
    owner: std::sync::Arc<crate::vnc_sftp::SftpOwner>,
    remote_path: String,
    local_path: String,
) -> Result<u64, LuminaFfiError> {
    let handle = owner.client()?;
    let client = handle.lock().map_err(|_| LuminaFfiError::Transport)?;
    owner.require_current(&handle)?;
    client
        .download(&remote_path, Path::new(&local_path))
        .map_err(crate::errors::received_download_error)
}

#[uniffi::export]
pub fn rdp_sftp_upload(local_path: String, remote_path: String) -> Result<u64, LuminaFfiError> {
    upload(crate::rdp::sftp_owner()?, local_path, remote_path)
}

#[uniffi::export]
pub fn rdp_sftp_upload_owned(
    generation: u64,
    local_path: String,
    remote_path: String,
) -> Result<u64, LuminaFfiError> {
    upload(
        crate::rdp::sftp_owner_for(generation)?,
        local_path,
        remote_path,
    )
}

fn upload(
    owner: std::sync::Arc<crate::vnc_sftp::SftpOwner>,
    local_path: String,
    remote_path: String,
) -> Result<u64, LuminaFfiError> {
    let handle = owner.client()?;
    let client = handle.lock().map_err(|_| LuminaFfiError::Transport)?;
    owner.require_current(&handle)?;
    client
        .upload(Path::new(&local_path), &remote_path)
        .map_err(crate::errors::received_download_error)
}

#[uniffi::export]
pub fn rdp_sftp_read_bytes(remote_path: String, max_bytes: u64) -> Result<Vec<u8>, LuminaFfiError> {
    let owner = crate::rdp::sftp_owner()?;
    let handle = owner.client()?;
    let client = handle.lock().map_err(|_| LuminaFfiError::Transport)?;
    owner.require_current(&handle)?;
    client
        .read_bytes(&remote_path, max_bytes.max(1))
        .map_err(|_| LuminaFfiError::Transport)
}

#[uniffi::export]
pub fn rdp_sftp_upload_bytes(data: Vec<u8>, remote_path: String) -> Result<u64, LuminaFfiError> {
    let owner = crate::rdp::sftp_owner()?;
    let handle = owner.client()?;
    let client = handle.lock().map_err(|_| LuminaFfiError::Transport)?;
    owner.require_current(&handle)?;
    client
        .upload_bytes(&data, &remote_path)
        .map_err(|_| LuminaFfiError::Transport)
}

#[uniffi::export]
pub fn rdp_ssh_exec(command: String) -> Result<LuminaSshExecResult, LuminaFfiError> {
    let owner = crate::rdp::sftp_owner()?;
    let handle = owner.client()?;
    let client = handle.lock().map_err(|_| LuminaFfiError::Transport)?;
    owner.require_current(&handle)?;
    let (exit_code, output) = client
        .exec(&command)
        .map_err(|_| LuminaFfiError::Transport)?;
    Ok(LuminaSshExecResult { exit_code, output })
}

fn to_entry(entry: lumina_vnc::SftpEntry) -> LuminaSftpEntry {
    LuminaSftpEntry {
        name: entry.name,
        path: entry.path,
        is_dir: entry.is_dir,
        size_bytes: entry.size_bytes,
    }
}

fn parent_of(path: &str) -> Option<String> {
    if path == "." || path == "/" || path.is_empty() {
        return None;
    }
    let trimmed = path.trim_end_matches('/');
    let parent = trimmed
        .rsplit_once('/')
        .map(|(head, _)| head)
        .unwrap_or(".");
    if parent.is_empty() {
        Some("/".to_string())
    } else {
        Some(parent.to_string())
    }
}
