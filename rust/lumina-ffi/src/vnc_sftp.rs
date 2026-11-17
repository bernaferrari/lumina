use std::path::Path;
use std::sync::{Arc, Mutex};

use lumina_vnc::{SftpClient, SftpEntry};

use crate::LuminaFfiError;

#[derive(Default)]
pub(crate) struct SftpOwner {
    state: Mutex<SftpState>,
    opening: Mutex<()>,
}

#[derive(Default)]
struct SftpState {
    retired: bool,
    generation: u64,
    client: Option<Arc<Mutex<SftpClient>>>,
}

impl SftpOwner {
    pub(crate) fn open(
        &self,
        config: crate::vnc::LuminaVncSshConfig,
    ) -> Result<(), LuminaFfiError> {
        let generation = self.generation()?;
        let _opening = self.opening.lock().map_err(|_| LuminaFfiError::Transport)?;
        if self.generation()? != generation {
            return Err(LuminaFfiError::NotInitialized);
        }
        if self.client().is_ok() {
            return Ok(());
        }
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
        let mut state = self.state.lock().map_err(|_| LuminaFfiError::Transport)?;
        if state.retired || state.generation != generation {
            return Err(LuminaFfiError::NotInitialized);
        }
        state.client = Some(Arc::new(Mutex::new(client)));
        Ok(())
    }

    pub(crate) fn client(&self) -> Result<Arc<Mutex<SftpClient>>, LuminaFfiError> {
        self.state
            .lock()
            .map_err(|_| LuminaFfiError::Transport)?
            .client
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)
    }

    fn generation(&self) -> Result<u64, LuminaFfiError> {
        let state = self.state.lock().map_err(|_| LuminaFfiError::Transport)?;
        if state.retired {
            return Err(LuminaFfiError::NotInitialized);
        }
        Ok(state.generation)
    }

    pub(crate) fn require_current(
        &self,
        client: &Arc<Mutex<SftpClient>>,
    ) -> Result<(), LuminaFfiError> {
        let state = self.state.lock().map_err(|_| LuminaFfiError::Transport)?;
        if state
            .client
            .as_ref()
            .is_some_and(|active| Arc::ptr_eq(active, client))
        {
            Ok(())
        } else {
            Err(LuminaFfiError::NotInitialized)
        }
    }

    pub(crate) fn close(&self) {
        if let Ok(mut state) = self.state.lock() {
            state.generation = state.generation.wrapping_add(1);
            state.client = None;
        }
    }

    pub(crate) fn retire(&self) {
        if let Ok(mut state) = self.state.lock() {
            state.retired = true;
            state.client = None;
        }
    }
}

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
    crate::vnc::sftp_owner()?.open(config)
}

#[uniffi::export]
pub fn vnc_sftp_close() {
    if let Ok(owner) = crate::vnc::sftp_owner() {
        owner.close();
    }
}

#[uniffi::export]
pub fn vnc_sftp_is_open() -> bool {
    crate::vnc::sftp_owner()
        .and_then(|owner| owner.client())
        .is_ok()
}

#[uniffi::export]
pub fn vnc_sftp_list(path: String) -> Result<LuminaSftpListing, LuminaFfiError> {
    let owner = crate::vnc::sftp_owner()?;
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
pub fn vnc_sftp_download(remote_path: String, local_path: String) -> Result<u64, LuminaFfiError> {
    let owner = crate::vnc::sftp_owner()?;
    let handle = owner.client()?;
    let client = handle.lock().map_err(|_| LuminaFfiError::Transport)?;
    owner.require_current(&handle)?;
    client
        .download(&remote_path, Path::new(&local_path))
        .map_err(crate::errors::received_download_error)
}

#[uniffi::export]
pub fn vnc_sftp_upload(local_path: String, remote_path: String) -> Result<u64, LuminaFfiError> {
    let owner = crate::vnc::sftp_owner()?;
    let handle = owner.client()?;
    let client = handle.lock().map_err(|_| LuminaFfiError::Transport)?;
    owner.require_current(&handle)?;
    client
        .upload(Path::new(&local_path), &remote_path)
        .map_err(crate::errors::received_download_error)
}

#[uniffi::export]
pub fn vnc_sftp_read_bytes(remote_path: String, max_bytes: u64) -> Result<Vec<u8>, LuminaFfiError> {
    let owner = crate::vnc::sftp_owner()?;
    let handle = owner.client()?;
    let client = handle.lock().map_err(|_| LuminaFfiError::Transport)?;
    owner.require_current(&handle)?;
    client
        .read_bytes(&remote_path, max_bytes.max(1))
        .map_err(|_| LuminaFfiError::Transport)
}

#[uniffi::export]
pub fn vnc_sftp_upload_bytes(data: Vec<u8>, remote_path: String) -> Result<u64, LuminaFfiError> {
    let owner = crate::vnc::sftp_owner()?;
    let handle = owner.client()?;
    let client = handle.lock().map_err(|_| LuminaFfiError::Transport)?;
    owner.require_current(&handle)?;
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
    let owner = crate::vnc::sftp_owner()?;
    let handle = owner.client()?;
    let client = handle.lock().map_err(|_| LuminaFfiError::Transport)?;
    owner.require_current(&handle)?;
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
