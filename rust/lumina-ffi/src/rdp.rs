use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use lumina_rdp::{RdpClient, RdpConnectCancellation, RdpConnectOptions};

use crate::{LuminaFfiError, LuminaVideoFrame};

struct RdpSessionState {
    client: RdpClient,
    width: u16,
    height: u16,
    desktop_name: String,
    #[cfg(feature = "vnc-sftp")]
    sftp: Arc<crate::vnc_sftp::SftpOwner>,
}

impl Drop for RdpSessionState {
    fn drop(&mut self) {
        self.client.local_share().retire();
        #[cfg(feature = "vnc-sftp")]
        self.sftp.retire();
    }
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

#[derive(uniffi::Record, Clone)]
pub struct LuminaRdpDisplay {
    pub index: u32,
    pub width: u32,
    pub height: u32,
    pub name: String,
    pub primary: bool,
}

#[derive(uniffi::Record)]
pub struct LuminaRdpDesktop {
    pub width: u32,
    pub height: u32,
    pub name: String,
    pub displays: Vec<LuminaRdpDisplay>,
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

#[derive(uniffi::Object)]
pub struct NativeRdpSession {
    state: Mutex<Option<RdpSessionState>>,
    share: lumina_rdp::RdpLocalShare,
    closed: AtomicBool,
    #[cfg(feature = "vnc-sftp")]
    sftp: Arc<crate::vnc_sftp::SftpOwner>,
}

impl NativeRdpSession {
    fn new(state: RdpSessionState) -> Self {
        Self {
            share: state.client.local_share(),
            #[cfg(feature = "vnc-sftp")]
            sftp: state.sftp.clone(),
            state: Mutex::new(Some(state)),
            closed: AtomicBool::new(false),
        }
    }

    fn with_state<T>(
        &self,
        operation: impl FnOnce(&mut RdpSessionState) -> Result<T, LuminaFfiError>,
    ) -> Result<T, LuminaFfiError> {
        let mut guard = self.state.lock().unwrap_or_else(|error| error.into_inner());
        operation(guard.as_mut().ok_or(LuminaFfiError::NotInitialized)?)
    }

    fn ensure_open(&self) -> Result<(), LuminaFfiError> {
        if self.closed.load(Ordering::Acquire) {
            Err(LuminaFfiError::NotInitialized)
        } else {
            Ok(())
        }
    }

    fn share_transport_error(&self, error: lumina_core::error::LuminaError) -> LuminaFfiError {
        if self.closed.load(Ordering::Acquire) || share_retired(&error) {
            LuminaFfiError::NotInitialized
        } else {
            LuminaFfiError::Transport
        }
    }

    fn share_download_error(&self, error: lumina_core::error::LuminaError) -> LuminaFfiError {
        if self.closed.load(Ordering::Acquire) || share_retired(&error) {
            LuminaFfiError::NotInitialized
        } else {
            crate::errors::received_download_error(error)
        }
    }
}

fn share_retired(error: &lumina_core::error::LuminaError) -> bool {
    match error {
        lumina_core::error::LuminaError::Io(error) => {
            error.to_string().contains("RDP share session ended")
        }
        _ => false,
    }
}

#[uniffi::export]
impl NativeRdpSession {
    pub fn disconnect(&self) {
        self.closed.store(true, Ordering::Release);
        self.share.retire();
        #[cfg(feature = "vnc-sftp")]
        self.sftp.retire();
        self.state
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .take();
    }

    pub fn desktop(&self) -> Result<LuminaRdpDesktop, LuminaFfiError> {
        self.with_state(|state| {
            Ok(LuminaRdpDesktop {
                width: u32::from(state.width),
                height: u32::from(state.height),
                name: state.desktop_name.clone(),
                displays: displays_for(&state.client),
            })
        })
    }

    pub fn peer_fingerprint(&self) -> Result<Option<String>, LuminaFfiError> {
        self.with_state(|state| Ok(state.client.peer_fingerprint().map(str::to_string)))
    }

    pub fn request_frame(&self) -> Result<(), LuminaFfiError> {
        self.with_state(|state| {
            state
                .client
                .refresh_updates()
                .map_err(|_| LuminaFfiError::Transport)?;
            state.width = state.client.width();
            state.height = state.client.height();
            Ok(())
        })
    }

    pub fn poll(&self) -> Result<Option<LuminaVideoFrame>, LuminaFfiError> {
        self.with_state(|state| {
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
                width: u32::from(state.width),
                height: u32::from(state.height),
                timestamp_us: 0,
                data: rgba,
                stride: u32::from(state.width) * 4,
            }))
        })
    }

    pub fn send_pointer(&self, x: u16, y: u16, button_mask: u8) -> Result<(), LuminaFfiError> {
        self.with_state(|state| {
            state
                .client
                .send_pointer_event(x, y, button_mask)
                .map_err(|_| LuminaFfiError::Transport)
        })
    }

    pub fn send_wheel(
        &self,
        x: u16,
        y: u16,
        delta_x: i32,
        delta_y: i32,
    ) -> Result<(), LuminaFfiError> {
        self.with_state(|state| {
            state
                .client
                .send_wheel_event(x, y, delta_x, delta_y)
                .map_err(|_| LuminaFfiError::Transport)
        })
    }

    pub fn send_key(&self, key_code: u32, pressed: bool) -> Result<(), LuminaFfiError> {
        self.with_state(|state| {
            state
                .client
                .send_key_event(key_code, pressed)
                .map_err(|_| LuminaFfiError::Transport)
        })
    }

    pub fn send_text(&self, text: String) -> Result<(), LuminaFfiError> {
        self.with_state(|state| {
            state
                .client
                .send_text(&text)
                .map_err(|_| LuminaFfiError::Transport)
        })
    }

    pub fn resize_desktop(&self, width: u32, height: u32) -> Result<(), LuminaFfiError> {
        self.with_state(|state| {
            state
                .client
                .resize_desktop(width, height)
                .map_err(|_| LuminaFfiError::Transport)
        })
    }

    pub fn send_clipboard_text(&self, text: String) -> Result<(), LuminaFfiError> {
        self.with_state(|state| {
            state
                .client
                .send_clipboard_text(text)
                .map_err(|_| LuminaFfiError::Transport)
        })
    }

    pub fn send_clipboard_image(
        &self,
        data: Vec<u8>,
        mime_type: Option<String>,
    ) -> Result<(), LuminaFfiError> {
        self.with_state(|state| {
            state
                .client
                .send_clipboard_image(data, mime_type.as_deref())
                .map_err(|_| LuminaFfiError::Transport)
        })
    }

    pub fn request_remote_clipboard(&self) -> Result<(), LuminaFfiError> {
        self.with_state(|state| {
            state
                .client
                .request_remote_clipboard()
                .map_err(|_| LuminaFfiError::Transport)
        })
    }

    pub fn poll_clipboard_text(&self) -> Result<Option<String>, LuminaFfiError> {
        self.with_state(|state| Ok(state.client.take_remote_clipboard_text()))
    }

    pub fn poll_clipboard_image(&self) -> Result<Option<Vec<u8>>, LuminaFfiError> {
        self.with_state(|state| Ok(state.client.take_remote_clipboard_image()))
    }

    pub fn share_list_directory(
        &self,
        path: String,
    ) -> Result<LuminaRdpShareListing, LuminaFfiError> {
        self.ensure_open()?;
        let listing = self
            .share
            .list_directory(&path)
            .map_err(|error| self.share_transport_error(error))?;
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

    pub fn share_read_bytes(
        &self,
        remote_path: String,
        max_bytes: u64,
    ) -> Result<Vec<u8>, LuminaFfiError> {
        self.ensure_open()?;
        self.share
            .read_file_bytes(&remote_path, max_bytes.max(1))
            .map_err(|error| self.share_transport_error(error))
    }

    pub fn share_write_bytes(
        &self,
        data: Vec<u8>,
        remote_path: String,
    ) -> Result<u64, LuminaFfiError> {
        self.ensure_open()?;
        self.share
            .write_file_bytes(&remote_path, &data)
            .map_err(|error| self.share_download_error(error))
    }

    pub fn share_upload_local(
        &self,
        local_path: String,
        remote_path: String,
    ) -> Result<u64, LuminaFfiError> {
        self.ensure_open()?;
        self.share
            .upload_local_file(Path::new(&local_path), &remote_path)
            .map_err(|error| self.share_download_error(error))
    }

    pub fn share_download(
        &self,
        remote_path: String,
        local_path: String,
    ) -> Result<u64, LuminaFfiError> {
        self.ensure_open()?;
        self.share
            .download_to_local(&remote_path, Path::new(&local_path))
            .map_err(|error| self.share_download_error(error))
    }

    pub fn receive_file(
        &self,
        path: String,
        file_name: String,
        local_path: String,
    ) -> Result<crate::received_download::LuminaDownloadReceipt, LuminaFfiError> {
        self.ensure_open()?;
        if let Some(remote_path) = path.strip_prefix("windows:") {
            #[cfg(feature = "vnc-sftp")]
            {
                let remote_path = remote_path.trim_start_matches('/');
                #[cfg(unix)]
                {
                    let _ = local_path;
                    return self.sftp.receive(remote_path, file_name);
                }
                #[cfg(not(unix))]
                {
                    let _ = file_name;
                    return self
                        .sftp_download(remote_path.into(), local_path)
                        .map(crate::received_download::saved_directly);
                }
            }
            #[cfg(not(feature = "vnc-sftp"))]
            {
                let _ = (remote_path, file_name, local_path);
                return Err(LuminaFfiError::FileTransfer);
            }
        }
        let remote_path = path
            .strip_prefix("share:")
            .ok_or(LuminaFfiError::FileTransfer)?
            .trim_start_matches('/');
        #[cfg(unix)]
        {
            let _ = local_path;
            let download = crate::received_download::LocalDownload::reserve(file_name)?;
            let mut staged = self
                .share
                .read_download(remote_path, |reader, size| {
                    download.read(reader, size, || {
                        !self.closed.load(Ordering::Acquire) && !share_is_retired(&self.share)
                    })
                })
                .map_err(|error| self.share_download_error(error))?;
            let accepted = self
                .share
                .publish_if_active(|| staged.admit())
                .map_err(|error| self.share_download_error(error))??;
            crate::received_download::await_publication(accepted)
        }
        #[cfg(not(unix))]
        {
            let _ = file_name;
            self.share
                .download_to_local(remote_path, Path::new(&local_path))
                .map(crate::received_download::saved_directly)
                .map_err(|error| self.share_download_error(error))
        }
    }
}

#[cfg(unix)]
fn share_is_retired(share: &lumina_rdp::RdpLocalShare) -> bool {
    share.publish_if_active(|| ()).is_err()
}

#[cfg(feature = "vnc-sftp")]
#[uniffi::export]
impl NativeRdpSession {
    pub fn sftp_open(&self, config: crate::vnc::LuminaVncSshConfig) -> Result<(), LuminaFfiError> {
        self.sftp.open(config)
    }

    pub fn sftp_close(&self) {
        self.sftp.close();
    }

    pub fn sftp_is_open(&self) -> bool {
        self.sftp.client().is_ok()
    }

    pub fn sftp_list(
        &self,
        path: String,
    ) -> Result<crate::vnc_sftp::LuminaSftpListing, LuminaFfiError> {
        self.sftp
            .with_client(|client| crate::vnc_sftp::list_at(client, path))
    }

    pub fn sftp_download(
        &self,
        remote_path: String,
        local_path: String,
    ) -> Result<u64, LuminaFfiError> {
        self.sftp.with_client(|client| {
            client
                .download(&remote_path, Path::new(&local_path))
                .map_err(crate::errors::received_download_error)
        })
    }

    pub fn sftp_upload(
        &self,
        local_path: String,
        remote_path: String,
    ) -> Result<u64, LuminaFfiError> {
        self.sftp.with_client(|client| {
            client
                .upload(Path::new(&local_path), &remote_path)
                .map_err(crate::errors::received_download_error)
        })
    }

    pub fn sftp_read_bytes(
        &self,
        remote_path: String,
        max_bytes: u64,
    ) -> Result<Vec<u8>, LuminaFfiError> {
        self.sftp.with_client(|client| {
            client
                .read_bytes(&remote_path, max_bytes.max(1))
                .map_err(LuminaFfiError::from)
        })
    }

    pub fn sftp_upload_bytes(
        &self,
        data: Vec<u8>,
        remote_path: String,
    ) -> Result<u64, LuminaFfiError> {
        self.sftp.with_client(|client| {
            client
                .upload_bytes(&data, &remote_path)
                .map_err(LuminaFfiError::from)
        })
    }

    pub fn ssh_exec(
        &self,
        command: String,
    ) -> Result<crate::vnc_sftp::LuminaSshExecResult, LuminaFfiError> {
        self.sftp
            .with_client(|client| crate::vnc_sftp::exec_on(client, command))
    }
}

fn displays_for(client: &RdpClient) -> Vec<LuminaRdpDisplay> {
    client
        .displays()
        .iter()
        .map(|display| LuminaRdpDisplay {
            index: display.index,
            width: display.width,
            height: display.height,
            name: display.name.clone(),
            primary: display.primary,
        })
        .collect()
}

#[derive(uniffi::Object)]
pub struct RdpConnectAttempt {
    cancellation: RdpConnectCancellation,
    admission: Mutex<AttemptAdmission>,
}

#[derive(Default)]
struct AttemptAdmission {
    started: bool,
    session: Option<Arc<NativeRdpSession>>,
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

    pub fn connect(
        &self,
        config: LuminaRdpConnectConfig,
    ) -> Result<Arc<NativeRdpSession>, LuminaFfiError> {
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
            .unwrap_or_else(|error| error.into_inner());
        self.cancellation
            .check()
            .map_err(|_| LuminaFfiError::ConnectionFailed)?;
        let session = Arc::new(NativeRdpSession::new(state));
        admission.session = Some(Arc::clone(&session));
        Ok(session)
    }

    pub fn cancel(&self) {
        let mut admission = self
            .admission
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        self.cancellation.cancel();
        if let Some(session) = admission.session.take() {
            session.disconnect();
        }
    }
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
    Ok(RdpSessionState {
        width: client.width(),
        height: client.height(),
        desktop_name: client.desktop_name().to_string(),
        client,
        #[cfg(feature = "vnc-sftp")]
        sftp: Arc::new(crate::vnc_sftp::SftpOwner::default()),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn config() -> LuminaRdpConnectConfig {
        LuminaRdpConnectConfig {
            host: "127.0.0.1".into(),
            port: 1,
            username: "fixture".into(),
            password: String::new(),
            domain: None,
            width: 800,
            height: 600,
            pinned_fingerprint: None,
        }
    }

    #[test]
    fn connect_attempt_rejects_a_second_start_even_after_failure() {
        let attempt = RdpConnectAttempt::new();
        assert!(attempt.connect(config()).is_err());
        let Err(LuminaFfiError::InvalidInput(message)) = attempt.connect(config()) else {
            panic!("second connection start must be rejected");
        };
        assert_eq!(message, "RDP connection was already started");
    }

    #[test]
    fn cancel_before_connect_makes_the_attempt_fail() {
        let attempt = RdpConnectAttempt::new();
        attempt.cancel();
        assert!(attempt.connect(config()).is_err());
    }

    #[test]
    fn retired_share_errors_are_reported_as_session_ownership_loss() {
        let error =
            lumina_core::error::LuminaError::Io(std::io::Error::other("RDP share session ended"));
        assert!(share_retired(&error));
    }
}
