use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use lumina_rdp::{RdpClient, RdpConnectCancellation, RdpConnectOptions};

use crate::{LuminaFfiError, LuminaVideoFrame};

struct RdpSessionState {
    client: RdpClient,
    width: u16,
    height: u16,
    desktop_name: String,
    #[cfg(feature = "vnc-sftp")]
    sftp: std::sync::Arc<crate::vnc_sftp::SftpOwner>,
}

impl Drop for RdpSessionState {
    fn drop(&mut self) {
        self.client.local_share().retire();
        #[cfg(feature = "vnc-sftp")]
        self.sftp.retire();
    }
}

#[cfg(feature = "vnc-sftp")]
pub(crate) fn sftp_owner() -> Result<std::sync::Arc<crate::vnc_sftp::SftpOwner>, LuminaFfiError> {
    with_rdp(|state| Ok(state.sftp.clone()))
}

#[cfg(feature = "vnc-sftp")]
pub(crate) fn sftp_owner_for(
    generation: u64,
) -> Result<std::sync::Arc<crate::vnc_sftp::SftpOwner>, LuminaFfiError> {
    let guard = RDP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let slot = guard
        .as_ref()
        .filter(|slot| slot.generation == generation)
        .ok_or(LuminaFfiError::NotInitialized)?;
    Ok(slot.state.sftp.clone())
}

/// The legacy RDP surface predates native session handles and therefore still
/// exposes one active session.  Keep a monotonically increasing generation
/// beside it so a caller that captures a token cannot later tear down a
/// replacement session.  The old `rdp_disconnect` remains an intentionally
/// unguarded compatibility facade; new callers should use the tokenized pair
/// below until the whole RDP API can accept an owned handle.
struct SessionSlot<T> {
    generation: u64,
    state: T,
}

type RdpSessionSlot = SessionSlot<RdpSessionState>;

static RDP: Mutex<Option<RdpSessionSlot>> = Mutex::new(None);
static RDP_NEXT_GENERATION: AtomicU64 = AtomicU64::new(1);

#[derive(uniffi::Record, Clone)]
pub struct LuminaRdpSessionToken {
    pub generation: u64,
}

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

#[derive(uniffi::Object)]
pub struct RdpConnectAttempt {
    cancellation: RdpConnectCancellation,
    admission: Mutex<AttemptAdmission>,
}

#[derive(Default)]
struct AttemptAdmission {
    started: bool,
    generation: Option<u64>,
}

#[uniffi::export]
impl RdpConnectAttempt {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            cancellation: RdpConnectCancellation::default(),
            admission: Mutex::default(),
        })
    }

    pub fn connect(&self, config: LuminaRdpConnectConfig) -> Result<u64, LuminaFfiError> {
        {
            let mut admission = self
                .admission
                .lock()
                .map_err(|_| LuminaFfiError::Transport)?;
            if admission.started {
                return Err(LuminaFfiError::InvalidInput(
                    "RDP connection was already started".into(),
                ));
            }
            admission.started = true;
        }
        let state = dial_rdp(config, &self.cancellation)?;
        let mut admission = self
            .admission
            .lock()
            .map_err(|_| LuminaFfiError::Transport)?;
        self.cancellation
            .check()
            .map_err(|_| LuminaFfiError::ConnectionFailed)?;
        let generation = install_rdp(state)?;
        admission.generation = Some(generation);
        Ok(generation)
    }

    pub fn cancel(&self) {
        let mut admission = self
            .admission
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        self.cancellation.cancel();
        if let Some(generation) = admission.generation.take() {
            let _ = rdp_disconnect_for_session(LuminaRdpSessionToken { generation });
        }
    }
}

#[uniffi::export]
pub fn rdp_connect_config(config: LuminaRdpConnectConfig) -> Result<(), LuminaFfiError> {
    let state = dial_rdp(config, &RdpConnectCancellation::default())?;
    install_rdp(state).map(|_| ())
}

fn dial_rdp(
    config: LuminaRdpConnectConfig,
    cancellation: &RdpConnectCancellation,
) -> Result<RdpSessionState, LuminaFfiError> {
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
    let client =
        RdpClient::connect_cancellable(&options, cancellation).map_err(|error| match error {
            lumina_core::error::LuminaError::Config(message) => {
                LuminaFfiError::InvalidInput(message)
            }
            lumina_core::error::LuminaError::Auth(_) => LuminaFfiError::AuthFailed,
            _ => LuminaFfiError::ConnectionFailed,
        })?;
    let state = RdpSessionState {
        width: client.width(),
        height: client.height(),
        desktop_name: client.desktop_name().to_string(),
        client,
        #[cfg(feature = "vnc-sftp")]
        sftp: std::sync::Arc::new(crate::vnc_sftp::SftpOwner::default()),
    };
    Ok(state)
}

fn install_rdp(state: RdpSessionState) -> Result<u64, LuminaFfiError> {
    let generation = next_rdp_generation();
    *RDP.lock().map_err(|_| LuminaFfiError::Transport)? =
        Some(RdpSessionSlot { generation, state });
    Ok(generation)
}

/// Return the generation of the current legacy RDP session.
///
/// This is an additive ownership seam for callers that may reconnect
/// concurrently.  A token is only valid for the exact active generation and
/// is rejected after replacement or disconnect.
#[uniffi::export]
pub fn rdp_session_token() -> Result<LuminaRdpSessionToken, LuminaFfiError> {
    let guard = RDP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let slot = guard.as_ref().ok_or(LuminaFfiError::NotInitialized)?;
    Ok(LuminaRdpSessionToken {
        generation: slot.generation,
    })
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

/// Disconnect only the RDP session identified by `token`.
///
/// A stale token is deliberately reported as `NotInitialized` and leaves the
/// current session untouched.  This is the only safe close operation available
/// without changing every legacy RDP operation to accept an owned handle.
#[uniffi::export]
pub fn rdp_disconnect_for_session(token: LuminaRdpSessionToken) -> Result<(), LuminaFfiError> {
    let mut guard = RDP.lock().map_err(|_| LuminaFfiError::Transport)?;
    take_if_generation(&mut guard, token.generation)
        .map(|_| ())
        .ok_or(LuminaFfiError::NotInitialized)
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
            .refresh_updates()
            .map_err(|_| LuminaFfiError::Transport)?;
        state.width = state.client.width();
        state.height = state.client.height();
        Ok(())
    })
}

#[uniffi::export]
pub fn rdp_poll() -> Result<Option<LuminaVideoFrame>, LuminaFfiError> {
    let mut guard = RDP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let slot = guard.as_mut().ok_or(LuminaFfiError::NotInitialized)?;
    let updated = slot
        .state
        .client
        .poll_updates()
        .map_err(|_| LuminaFfiError::Transport)?;
    if !updated {
        return Ok(None);
    }
    slot.state.width = slot.state.client.width();
    slot.state.height = slot.state.client.height();
    let rgba = slot.state.client.copy_framebuffer_rgba();
    Ok(Some(LuminaVideoFrame {
        width: slot.state.width as u32,
        height: slot.state.height as u32,
        timestamp_us: 0,
        data: rgba,
        stride: (slot.state.width as u32) * 4,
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

#[uniffi::export]
pub fn rdp_send_text(text: String) -> Result<(), LuminaFfiError> {
    with_rdp_mut(|state| {
        state
            .client
            .send_text(&text)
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
    with_rdp(|_| {
        Err(LuminaFfiError::InvalidInput(format!(
            "RDP monitor {index} cannot be selected"
        )))
    })
}

#[uniffi::export]
pub fn rdp_resize_desktop_for_session(
    token: LuminaRdpSessionToken,
    width: u32,
    height: u32,
) -> Result<(), LuminaFfiError> {
    let mut guard = RDP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let slot = guard
        .as_mut()
        .filter(|slot| slot.generation == token.generation)
        .ok_or(LuminaFfiError::NotInitialized)?;
    slot.state
        .client
        .resize_desktop(width, height)
        .map_err(|_| LuminaFfiError::Transport)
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
    with_rdp(|_| Ok(Vec::new()))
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
    let share = with_rdp(|state| Ok(state.client.local_share()))?;
    let listing = share
        .list_directory(&path)
        .map_err(|_| LuminaFfiError::Transport)?;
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
}

#[uniffi::export]
pub fn rdp_share_read_bytes(
    remote_path: String,
    max_bytes: u64,
) -> Result<Vec<u8>, LuminaFfiError> {
    let share = with_rdp(|state| Ok(state.client.local_share()))?;
    share
        .read_file_bytes(&remote_path, max_bytes.max(1))
        .map_err(|_| LuminaFfiError::Transport)
}

#[uniffi::export]
pub fn rdp_share_write_bytes(data: Vec<u8>, remote_path: String) -> Result<u64, LuminaFfiError> {
    let share = with_rdp(|state| Ok(state.client.local_share()))?;
    share
        .write_file_bytes(&remote_path, &data)
        .map_err(crate::errors::received_download_error)
}

#[uniffi::export]
pub fn rdp_share_upload_local(
    local_path: String,
    remote_path: String,
) -> Result<u64, LuminaFfiError> {
    let share = with_rdp(|state| Ok(state.client.local_share()))?;
    share
        .upload_local_file(Path::new(&local_path), &remote_path)
        .map_err(crate::errors::received_download_error)
}

#[uniffi::export]
pub fn rdp_share_download(remote_path: String, local_path: String) -> Result<u64, LuminaFfiError> {
    let share = with_rdp(|state| Ok(state.client.local_share()))?;
    share
        .download_to_local(&remote_path, Path::new(&local_path))
        .map_err(crate::errors::received_download_error)
}

#[uniffi::export]
pub fn rdp_receive_file(
    generation: u64,
    path: String,
    file_name: String,
    local_path: String,
) -> Result<crate::received_download::LuminaDownloadReceipt, LuminaFfiError> {
    if let Some(remote_path) = path.strip_prefix("windows:") {
        #[cfg(feature = "vnc-sftp")]
        return {
            #[cfg(unix)]
            {
                let _ = local_path;
                sftp_owner_for(generation)?.receive(remote_path.trim_start_matches('/'), file_name)
            }
            #[cfg(not(unix))]
            {
                let _ = file_name;
                crate::rdp_sftp::rdp_sftp_download_owned(
                    generation,
                    remote_path.trim_start_matches('/').into(),
                    local_path,
                )
                .map(crate::received_download::saved_directly)
            }
        };
        #[cfg(not(feature = "vnc-sftp"))]
        {
            let _ = remote_path;
            return Err(LuminaFfiError::FileTransfer);
        }
    }
    let remote_path = path
        .strip_prefix("share:")
        .ok_or(LuminaFfiError::FileTransfer)?
        .trim_start_matches('/');
    let share = {
        let guard = RDP.lock().map_err(|_| LuminaFfiError::Transport)?;
        let active = guard
            .as_ref()
            .filter(|slot| slot.generation == generation)
            .ok_or(LuminaFfiError::NotInitialized)?;
        active.state.client.local_share()
    };
    #[cfg(unix)]
    {
        let _ = local_path;
        let download = crate::received_download::LocalDownload::reserve(file_name)?;
        let mut staged = share
            .read_download(remote_path, |reader, size| {
                download.read(reader, size, || true)
            })
            .map_err(crate::errors::received_download_error)?;
        let accepted = share
            .publish_if_active(|| staged.admit())
            .map_err(crate::errors::received_download_error)??;
        crate::received_download::await_publication(accepted)
    }
    #[cfg(not(unix))]
    {
        let _ = file_name;
        share
            .download_to_local(remote_path, Path::new(&local_path))
            .map(crate::received_download::saved_directly)
            .map_err(crate::errors::received_download_error)
    }
}

fn with_rdp<T>(
    f: impl FnOnce(&RdpSessionState) -> Result<T, LuminaFfiError>,
) -> Result<T, LuminaFfiError> {
    let guard = RDP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let slot = guard.as_ref().ok_or(LuminaFfiError::NotInitialized)?;
    f(&slot.state)
}

fn with_rdp_mut<T>(
    f: impl FnOnce(&mut RdpSessionState) -> Result<T, LuminaFfiError>,
) -> Result<T, LuminaFfiError> {
    let mut guard = RDP.lock().map_err(|_| LuminaFfiError::Transport)?;
    let slot = guard.as_mut().ok_or(LuminaFfiError::NotInitialized)?;
    f(&mut slot.state)
}

fn next_rdp_generation() -> u64 {
    RDP_NEXT_GENERATION
        .try_update(Ordering::Relaxed, Ordering::Relaxed, |generation| {
            Some(generation.wrapping_add(1).max(1))
        })
        .expect("generation update always returns a value")
}

fn take_if_generation<T>(slot: &mut Option<SessionSlot<T>>, generation: u64) -> Option<T> {
    if slot
        .as_ref()
        .is_some_and(|current| current.generation == generation)
    {
        slot.take().map(|current| current.state)
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn stale_generation_cannot_clear_replacement() {
        let mut slot = Some(super::SessionSlot {
            generation: 2,
            state: "replacement",
        });

        assert_eq!(super::take_if_generation(&mut slot, 1), None);
        assert_eq!(
            slot.as_ref().map(|current| current.state),
            Some("replacement")
        );
        assert_eq!(super::take_if_generation(&mut slot, 2), Some("replacement"));
        assert!(slot.is_none());
    }
}
