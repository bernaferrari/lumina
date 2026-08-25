use std::path::Path;
use std::sync::Mutex;

use lumina_rdp::{
    download_to_local, list_directory, read_file_bytes, upload_local_file, write_file_bytes,
    RdpClient, RdpConnectOptions,
};

use crate::{LuminaFfiError, LuminaVideoFrame};

struct RdpSessionState {
    client: RdpClient,
    width: u16,
    height: u16,
    desktop_name: String,
}

static RDP: Mutex<Option<RdpSessionState>> = Mutex::new(None);

#[derive(uniffi::Record, Clone)]
pub struct LuminaRdpConnectConfig {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: String,
    pub domain: Option<String>,
    pub width: u16,
    pub height: u16,
    /// Trust-on-first-use SHA-256 fingerprint pinned for this server; a
    /// mismatched certificate is refused during the TLS upgrade.
    pub pinned_fingerprint: Option<String>,
}

#[uniffi::export]
pub fn rdp_connect_config(config: LuminaRdpConnectConfig) -> Result<(), LuminaFfiError> {
    let options = RdpConnectOptions {
        host: config.host.clone(),
        port: config.port,
        username: config.username,
        password: config.password,
        domain: config.domain,
        width: config.width.max(800),
        height: config.height.max(600),
        pinned_fingerprint: config.pinned_fingerprint.clone(),
    };
    let client = RdpClient::connect(&options).map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let state = RdpSessionState {
        width: client.width(),
        height: client.height(),
        desktop_name: client.desktop_name().to_string(),
        client,
    };
    *RDP.lock().map_err(|_| LuminaFfiError::Transport)? = Some(state);
    Ok(())
}

#[uniffi::export]
pub fn rdp_peer_fingerprint() -> Result<Option<String>, LuminaFfiError> {
    with_rdp(|state| Ok(state.client.peer_fingerprint().map(str::to_string)))
}

#[uniffi::export]
pub fn rdp_disconnect() {
    if let Ok(mut guard) = RDP.lock() {
        *guard = None;
    }
}

#[uniffi::export]
pub fn rdp_width() -> Result<u32, LuminaFfiError> {
    with_rdp(|state| Ok(state.width as u32))
}

#[uniffi::export]
pub fn rdp_height() -> Result<u32, LuminaFfiError> {
    with_rdp(|state| Ok(state.height as u32))
}

#[uniffi::export]
pub fn rdp_desktop_name() -> Result<String, LuminaFfiError> {
    with_rdp(|state| Ok(state.desktop_name.clone()))
}

#[uniffi::export]
pub fn rdp_request_frame() -> Result<(), LuminaFfiError> {
    with_rdp_mut(|state| {
        state
            .client
            .poll_updates()
            .map_err(|_| LuminaFfiError::Transport)?;
        state.width = state.client.width();
        state.height = state.client.height();
        Ok(())
    })
}

#[uniffi::export]
pub fn rdp_poll() -> Result<Option<LuminaVideoFrame>, LuminaFfiError> {
    let mut guard = RDP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let state = guard.as_mut().ok_or(LuminaFfiError::NotInitialized)?;
    let updated = state
        .client
        .poll_updates()
        .map_err(|_| LuminaFfiError::Transport)?;
    if !updated {
        return Ok(None);
    }
    state.width = state.client.width();
    state.height = state.client.height();
    let rgba = state.client.copy_framebuffer_rgba();
    Ok(Some(LuminaVideoFrame {
        width: state.width as u32,
        height: state.height as u32,
        timestamp_us: 0,
        data: rgba,
        stride: (state.width as u32) * 4,
    }))
}

#[uniffi::export]
pub fn rdp_send_pointer(x: u16, y: u16, button_mask: u8) -> Result<(), LuminaFfiError> {
    with_rdp_mut(|state| {
        state
            .client
            .send_pointer_event(x, y, button_mask)
            .map_err(|_| LuminaFfiError::Transport)
    })
}

#[uniffi::export]
pub fn rdp_send_wheel(x: u16, y: u16, delta_x: i32, delta_y: i32) -> Result<(), LuminaFfiError> {
    with_rdp_mut(|state| {
        state
            .client
            .send_wheel_event(x, y, delta_x, delta_y)
            .map_err(|_| LuminaFfiError::Transport)
    })
}

#[uniffi::export]
pub fn rdp_send_key(key_code: u32, pressed: bool) -> Result<(), LuminaFfiError> {
    with_rdp_mut(|state| {
        state
            .client
            .send_key_event(key_code, pressed)
            .map_err(|_| LuminaFfiError::Transport)
    })
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaRdpDisplay {
    pub index: u32,
    pub width: u32,
    pub height: u32,
    pub name: String,
    pub primary: bool,
}

#[uniffi::export]
pub fn rdp_list_displays() -> Result<Vec<LuminaRdpDisplay>, LuminaFfiError> {
    with_rdp(|state| {
        Ok(state
            .client
            .displays()
            .iter()
            .map(|display| LuminaRdpDisplay {
                index: display.index,
                width: display.width,
                height: display.height,
                name: display.name.clone(),
                primary: display.primary,
            })
            .collect())
    })
}

#[uniffi::export]
pub fn rdp_select_display(index: u32) -> Result<(), LuminaFfiError> {
    with_rdp_mut(|state| {
        state
            .client
            .select_display(index)
            .map_err(|_| LuminaFfiError::Transport)
    })
}

#[uniffi::export]
pub fn rdp_send_clipboard_text(text: String) -> Result<(), LuminaFfiError> {
    with_rdp_mut(|state| {
        state
            .client
            .send_clipboard_text(text)
            .map_err(|_| LuminaFfiError::Transport)
    })
}

#[uniffi::export]
pub fn rdp_send_clipboard_image(
    data: Vec<u8>,
    mime_type: Option<String>,
) -> Result<(), LuminaFfiError> {
    with_rdp_mut(|state| {
        state
            .client
            .send_clipboard_image(data, mime_type.as_deref())
            .map_err(|_| LuminaFfiError::Transport)
    })
}

#[uniffi::export]
pub fn rdp_request_remote_clipboard() -> Result<(), LuminaFfiError> {
    with_rdp_mut(|state| {
        state
            .client
            .request_remote_clipboard()
            .map_err(|_| LuminaFfiError::Transport)
    })
}

#[uniffi::export]
pub fn rdp_poll_clipboard_text() -> Result<Option<String>, LuminaFfiError> {
    with_rdp_mut(|state| Ok(state.client.take_remote_clipboard_text()))
}

#[uniffi::export]
pub fn rdp_poll_clipboard_image() -> Result<Option<Vec<u8>>, LuminaFfiError> {
    with_rdp_mut(|state| Ok(state.client.take_remote_clipboard_image()))
}

#[uniffi::export]
pub fn rdp_poll_audio_pcm() -> Result<Vec<Vec<u8>>, LuminaFfiError> {
    with_rdp_mut(|state| Ok(state.client.take_audio_pcm()))
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaRdpShareEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaRdpShareListing {
    pub current_path: String,
    pub parent_path: Option<String>,
    pub entries: Vec<LuminaRdpShareEntry>,
}

#[uniffi::export]
pub fn rdp_share_list_directory(path: String) -> Result<LuminaRdpShareListing, LuminaFfiError> {
    with_rdp(|_| {
        let listing = list_directory(&path).map_err(|_| LuminaFfiError::Transport)?;
        Ok(LuminaRdpShareListing {
            current_path: listing.current_path,
            parent_path: listing.parent_path,
            entries: listing
                .entries
                .into_iter()
                .map(|entry| LuminaRdpShareEntry {
                    name: entry.name,
                    path: entry.path,
                    is_dir: entry.is_dir,
                    size_bytes: entry.size_bytes,
                })
                .collect(),
        })
    })
}

#[uniffi::export]
pub fn rdp_share_read_bytes(
    remote_path: String,
    max_bytes: u64,
) -> Result<Vec<u8>, LuminaFfiError> {
    with_rdp(|_| {
        read_file_bytes(&remote_path, max_bytes.max(1)).map_err(|_| LuminaFfiError::Transport)
    })
}

#[uniffi::export]
pub fn rdp_share_write_bytes(data: Vec<u8>, remote_path: String) -> Result<u64, LuminaFfiError> {
    with_rdp(|_| write_file_bytes(&remote_path, &data).map_err(|_| LuminaFfiError::Transport))
}

#[uniffi::export]
pub fn rdp_share_upload_local(
    local_path: String,
    remote_path: String,
) -> Result<u64, LuminaFfiError> {
    with_rdp(|_| {
        upload_local_file(Path::new(&local_path), &remote_path)
            .map_err(|_| LuminaFfiError::Transport)
    })
}

#[uniffi::export]
pub fn rdp_share_download(remote_path: String, local_path: String) -> Result<u64, LuminaFfiError> {
    with_rdp(|_| {
        download_to_local(&remote_path, Path::new(&local_path))
            .map_err(|_| LuminaFfiError::Transport)
    })
}

fn with_rdp<T>(
    f: impl FnOnce(&RdpSessionState) -> Result<T, LuminaFfiError>,
) -> Result<T, LuminaFfiError> {
    let guard = RDP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let state = guard.as_ref().ok_or(LuminaFfiError::NotInitialized)?;
    f(state)
}

fn with_rdp_mut<T>(
    f: impl FnOnce(&mut RdpSessionState) -> Result<T, LuminaFfiError>,
) -> Result<T, LuminaFfiError> {
    let mut guard = RDP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let state = guard.as_mut().ok_or(LuminaFfiError::NotInitialized)?;
    f(state)
}
