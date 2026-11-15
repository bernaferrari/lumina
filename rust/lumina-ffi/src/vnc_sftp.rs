use std::path::Path;
use std::sync::Mutex;

use lumina_vnc::{SftpClient, SftpEntry};

use crate::LuminaFfiError;

static SFTP: Mutex<Option<SftpClient>> = Mutex::new(None);

#[derive(uniffi::Record, Clone)]
pub struct LuminaSftpEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaSftpListing {
    pub current_path: String,
    pub parent_path: Option<String>,
    pub entries: Vec<LuminaSftpEntry>,
}

#[uniffi::export]
pub fn vnc_sftp_open(config: crate::vnc::LuminaVncSshConfig) -> Result<(), LuminaFfiError> {
    let options = lumina_vnc::SshTunnelOptions {
        host: config.host,
        port: config.port,
        username: config.username,
        password: config.password,
        private_key_path: config.private_key_path,
        host_key_fingerprint: config.host_key_fingerprint,
        remote_host: config.remote_host,
        remote_port: config.remote_port,
    };
    let client = SftpClient::connect(&options).map_err(crate::vnc::vnc_connection_error)?;
    *SFTP.lock().map_err(|_| LuminaFfiError::Transport)? = Some(client);
    Ok(())
}

#[uniffi::export]
pub fn vnc_sftp_close() {
    if let Ok(mut guard) = SFTP.lock() {
        *guard = None;
    }
}

#[uniffi::export]
pub fn vnc_sftp_is_open() -> bool {
    SFTP.lock()
        .ok()
        .and_then(|guard| guard.as_ref().map(|_| true))
        .unwrap_or(false)
}

#[uniffi::export]
pub fn vnc_sftp_list(path: String) -> Result<LuminaSftpListing, LuminaFfiError> {
    let guard = SFTP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let client = guard.as_ref().ok_or(LuminaFfiError::NotInitialized)?;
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
pub fn vnc_sftp_download(remote_path: String, local_path: String) -> Result<u64, LuminaFfiError> {
    let guard = SFTP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let client = guard.as_ref().ok_or(LuminaFfiError::NotInitialized)?;
    client
        .download(&remote_path, Path::new(&local_path))
        .map_err(crate::errors::received_download_error)
}

#[uniffi::export]
pub fn vnc_sftp_upload(local_path: String, remote_path: String) -> Result<u64, LuminaFfiError> {
    let guard = SFTP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let client = guard.as_ref().ok_or(LuminaFfiError::NotInitialized)?;
    client
        .upload(Path::new(&local_path), &remote_path)
        .map_err(|_| LuminaFfiError::Transport)
}

#[uniffi::export]
pub fn vnc_sftp_read_bytes(remote_path: String, max_bytes: u64) -> Result<Vec<u8>, LuminaFfiError> {
    let guard = SFTP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let client = guard.as_ref().ok_or(LuminaFfiError::NotInitialized)?;
    client
        .read_bytes(&remote_path, max_bytes.max(1))
        .map_err(|_| LuminaFfiError::Transport)
}

#[uniffi::export]
pub fn vnc_sftp_upload_bytes(data: Vec<u8>, remote_path: String) -> Result<u64, LuminaFfiError> {
    let guard = SFTP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let client = guard.as_ref().ok_or(LuminaFfiError::NotInitialized)?;
    client
        .upload_bytes(&data, &remote_path)
        .map_err(|_| LuminaFfiError::Transport)
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaSshExecResult {
    pub exit_code: i32,
    pub output: String,
}

#[uniffi::export]
pub fn vnc_ssh_exec(command: String) -> Result<LuminaSshExecResult, LuminaFfiError> {
    let guard = SFTP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let client = guard.as_ref().ok_or(LuminaFfiError::NotInitialized)?;
    let (exit_code, output) = client
        .exec(&command)
        .map_err(|_| LuminaFfiError::Transport)?;
    Ok(LuminaSshExecResult { exit_code, output })
}

fn to_entry(entry: SftpEntry) -> LuminaSftpEntry {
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
