use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, Weak};
use std::time::Duration;

#[cfg(feature = "vnc-sftp")]
use lumina_vnc::{SshPortForward, SshTunnelConfig};
use lumina_vnc::{
    SshTunnelOptions, VncAuthMode, VncClient, VncConnectOptions, VncDisplay, VncEndpoint,
    VncInputQueue,
};

use crate::{LuminaFfiError, LuminaVideoFrame};

struct VncSessionState {
    client: VncClient,
    desktop_name: String,
    delivered_cursor_revision: u64,
    input: Arc<VncInputQueue>,
    #[cfg(feature = "vnc-sftp")]
    sftp: std::sync::Arc<crate::vnc_sftp::SftpOwner>,
}

impl Drop for VncSessionState {
    fn drop(&mut self) {
        self.input.close();
        #[cfg(feature = "vnc-sftp")]
        self.sftp.retire();
    }
}

#[cfg(feature = "vnc-sftp")]
pub(crate) fn sftp_owner() -> Result<std::sync::Arc<crate::vnc_sftp::SftpOwner>, LuminaFfiError> {
    with_vnc(|state| Ok(state.sftp.clone()))
}

/// The legacy VNC surface predates native session handles and therefore still
/// exposes one active session.  Keep a monotonically increasing generation
/// beside it so a caller that captures a token cannot later tear down a
/// replacement session.  The old `vnc_disconnect` remains an intentionally
/// unguarded compatibility facade; new callers should use the tokenized pair
/// below until the whole VNC API can accept an owned handle.
struct SessionSlot<T> {
    generation: u64,
    state: T,
}

type VncSessionSlot = SessionSlot<VncSessionState>;

static VNC: Mutex<Option<VncSessionSlot>> = Mutex::new(None);
static VNC_INPUT: Mutex<Option<(u64, Weak<VncInputQueue>)>> = Mutex::new(None);
static VNC_NEXT_GENERATION: AtomicU64 = AtomicU64::new(1);

#[derive(uniffi::Record, Clone)]
pub struct LuminaVncSessionToken {
    pub generation: u64,
}
/// Open SSH local forwards (`ssh -L`) keyed by id. Gated behind `vnc-sftp`
/// (same feature as SFTP — both pull in `ssh2`).
#[cfg(feature = "vnc-sftp")]
static SSH_TUNNELS: std::sync::LazyLock<Mutex<std::collections::HashMap<u32, SshPortForward>>> =
    std::sync::LazyLock::new(|| Mutex::new(std::collections::HashMap::new()));

#[cfg(feature = "vnc-sftp")]
static SSH_TUNNEL_NEXT_ID: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(1);

#[derive(uniffi::Record, Clone)]
pub struct LuminaVncSshConfig {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: Option<String>,
    pub private_key_path: Option<String>,
    pub host_key_fingerprint: Option<String>,
    pub remote_host: Option<String>,
    pub remote_port: Option<u16>,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaVncConnectConfig {
    pub endpoint: String,
    pub password: Option<String>,
    pub username: Option<String>,
    /// AUTO | VNC_PASSWORD | MACOS_LOGIN | NONE
    pub auth_mode: String,
    pub ssh: Option<LuminaVncSshConfig>,
    pub use_tls: bool,
    /// Trust-on-first-use SHA-256 fingerprint pinned for this server; a
    /// mismatched certificate is refused during the TLS upgrade.
    pub pinned_fingerprint: Option<String>,
}

#[uniffi::export(callback_interface)]
pub trait LuminaVncClipboardCallback: Send + Sync {
    fn on_clipboard(&self, text: String);
    fn on_clipboard_image(&self, mime_type: String, data: Vec<u8>);
}

#[uniffi::export]
pub fn vnc_connect(endpoint: String, password: Option<String>) -> Result<(), LuminaFfiError> {
    vnc_connect_config(LuminaVncConnectConfig {
        endpoint,
        password,
        username: None,
        auth_mode: "AUTO".into(),
        ssh: None,
        use_tls: false,
        pinned_fingerprint: None,
    })
}

#[uniffi::export]
pub fn vnc_connect_config(config: LuminaVncConnectConfig) -> Result<(), LuminaFfiError> {
    let state = dial(config)?;
    let input = state.input.clone();
    let generation = next_vnc_generation();
    let mut slot = lock_vnc();
    *slot = Some(VncSessionSlot { generation, state });
    *VNC_INPUT.lock().unwrap() = Some((generation, Arc::downgrade(&input)));
    Ok(())
}

fn dial(config: LuminaVncConnectConfig) -> Result<VncSessionState, LuminaFfiError> {
    let options = build_connect_options(&config)?;
    // A rejected sign-in stays a sign-in failure (AuthFailed), so the app asks for the
    // credentials again; everything else is still a connection failure.
    let mut client = VncClient::connect_options(&options).map_err(|error| {
        tracing::debug!("VNC connect failed: {error}");
        vnc_connection_error(error)
    })?;
    let input = client.attach_input_queue();
    Ok(VncSessionState {
        delivered_cursor_revision: 0,
        input,
        desktop_name: client.desktop_name().to_string(),
        client,
        #[cfg(feature = "vnc-sftp")]
        sftp: std::sync::Arc::new(crate::vnc_sftp::SftpOwner::default()),
    })
}

#[derive(uniffi::Record)]
pub struct LuminaVncDesktop {
    pub width: u32,
    pub height: u32,
    pub name: String,
    pub displays: Vec<crate::LuminaDisplay>,
}

#[derive(uniffi::Record)]
pub struct LuminaVncFrame {
    pub picture: LuminaVideoFrame,
    pub viewport_revision: u64,
}

/// A viewer connection and its input queue and SSH sidecar. No owned method
/// resolves through the legacy active slot, even after another viewer connects.
#[derive(uniffi::Object)]
pub struct NativeVncSession {
    state: Mutex<Option<VncSessionState>>,
    input: Arc<VncInputQueue>,
    #[cfg(feature = "vnc-sftp")]
    sftp: Arc<crate::vnc_sftp::SftpOwner>,
}

#[uniffi::export]
impl NativeVncSession {
    #[uniffi::constructor]
    pub fn open(config: LuminaVncConnectConfig) -> Result<Arc<Self>, LuminaFfiError> {
        let mut state = dial(config)?;
        state
            .client
            .track_presented_viewport()
            .map_err(LuminaFfiError::from)?;
        Ok(Arc::new(Self {
            input: state.input.clone(),
            #[cfg(feature = "vnc-sftp")]
            sftp: state.sftp.clone(),
            state: Mutex::new(Some(state)),
        }))
    }

    pub fn disconnect(&self) {
        self.input.close();
        #[cfg(feature = "vnc-sftp")]
        self.sftp.retire();
        self.state
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .take();
    }

    pub fn desktop(&self) -> Result<LuminaVncDesktop, LuminaFfiError> {
        self.with_state(|state| {
            Ok(LuminaVncDesktop {
                width: u32::from(state.client.width()),
                height: u32::from(state.client.height()),
                name: state.desktop_name.clone(),
                displays: displays_for(&state.client),
            })
        })
    }

    pub fn select_display(&self, index: u32) -> Result<(), LuminaFfiError> {
        self.with_state(|state| {
            state
                .client
                .select_display(index as usize)
                .map_err(LuminaFfiError::from)
        })
    }

    pub fn poll(
        &self,
        clipboard_callback: Box<dyn LuminaVncClipboardCallback>,
    ) -> Result<Option<LuminaVncFrame>, LuminaFfiError> {
        let (frame, clipboard) = self.with_state(|state| {
            state
                .client
                .request_framebuffer_update(true)
                .map_err(LuminaFfiError::from)?;
            let (frame, clipboard) = poll_session(state)?;
            Ok((
                frame.map(|picture| LuminaVncFrame {
                    picture,
                    viewport_revision: state.client.viewport_revision(),
                }),
                clipboard,
            ))
        })?;
        deliver_clipboard(clipboard, clipboard_callback.as_ref());
        Ok(frame)
    }

    pub fn cursor_change(&self) -> Result<Option<LuminaVncCursor>, LuminaFfiError> {
        self.with_state(|state| Ok(take_cursor_change(state)))
    }

    pub fn send_pointer(
        &self,
        x: u16,
        y: u16,
        buttons: u8,
        viewport_revision: u64,
    ) -> Result<(), LuminaFfiError> {
        self.enqueue(|input| input.pointer_at(viewport_revision, x, y, buttons))
    }

    pub fn send_key(
        &self,
        symbol: u32,
        pressed: bool,
        viewport_revision: u64,
    ) -> Result<(), LuminaFfiError> {
        self.enqueue(|input| input.key_at(viewport_revision, symbol, pressed))
    }

    pub fn send_clipboard(&self, text: String) -> Result<(), LuminaFfiError> {
        self.with_state(|state| {
            state
                .client
                .send_client_cut_text(&text)
                .map_err(LuminaFfiError::from)
        })
    }

    pub fn send_clipboard_image(
        &self,
        data: Vec<u8>,
        mime: Option<String>,
    ) -> Result<(), LuminaFfiError> {
        self.with_state(|state| {
            state
                .client
                .send_client_clipboard_image(&data, mime.as_deref())
                .map_err(LuminaFfiError::from)
        })
    }
}

#[cfg(feature = "vnc-sftp")]
#[uniffi::export]
impl NativeVncSession {
    pub fn sftp_open(&self, config: LuminaVncSshConfig) -> Result<(), LuminaFfiError> {
        self.sftp.open(config)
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
                .download(&remote_path, std::path::Path::new(&local_path))
                .map_err(crate::errors::received_download_error)
        })
    }

    pub fn sftp_receive(
        &self,
        remote_path: String,
        file_name: String,
        local_path: String,
    ) -> Result<crate::received_download::LuminaDownloadReceipt, LuminaFfiError> {
        #[cfg(unix)]
        {
            let _ = local_path;
            self.sftp.receive(&remote_path, file_name)
        }
        #[cfg(not(unix))]
        {
            let _ = file_name;
            self.sftp_download(remote_path, local_path)
                .map(crate::received_download::saved_directly)
        }
    }

    pub fn sftp_upload(
        &self,
        local_path: String,
        remote_path: String,
    ) -> Result<u64, LuminaFfiError> {
        self.sftp.with_client(|client| {
            client
                .upload(std::path::Path::new(&local_path), &remote_path)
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

impl NativeVncSession {
    fn with_state<T>(
        &self,
        operation: impl FnOnce(&mut VncSessionState) -> Result<T, LuminaFfiError>,
    ) -> Result<T, LuminaFfiError> {
        let mut guard = self.state.lock().map_err(|_| LuminaFfiError::Transport)?;
        operation(guard.as_mut().ok_or(LuminaFfiError::NotInitialized)?)
    }

    fn enqueue(
        &self,
        enqueue: impl FnOnce(&VncInputQueue) -> lumina_core::error::Result<()>,
    ) -> Result<(), LuminaFfiError> {
        enqueue(&self.input).map_err(LuminaFfiError::from)?;
        if let Ok(mut guard) = self.state.try_lock()
            && let Some(state) = guard.as_mut()
        {
            state.client.flush_input().map_err(LuminaFfiError::from)?;
        }
        Ok(())
    }
}

pub(crate) fn vnc_connection_error(error: lumina_core::error::LuminaError) -> LuminaFfiError {
    match error {
        lumina_core::error::LuminaError::Config(message) => LuminaFfiError::InvalidInput(message),
        error => LuminaFfiError::from(error),
    }
}

/// Return the generation of the current legacy VNC session.
///
/// This is an additive ownership seam for callers that may reconnect
/// concurrently.  A token is only valid for the exact active generation and
/// is rejected after replacement or disconnect.
#[uniffi::export]
pub fn vnc_session_token() -> Result<LuminaVncSessionToken, LuminaFfiError> {
    let guard = lock_vnc();
    let slot = guard.as_ref().ok_or(LuminaFfiError::NotInitialized)?;
    Ok(LuminaVncSessionToken {
        generation: slot.generation,
    })
}

#[uniffi::export]
pub fn vnc_disconnect() {
    close_input(None);
    *lock_vnc() = None;
}

/// Disconnect only the VNC session identified by `token`.
///
/// A stale token is deliberately reported as `NotInitialized` and leaves the
/// current session untouched.  This is the only safe close operation available
/// without changing every legacy VNC operation to accept an owned handle.
#[uniffi::export]
pub fn vnc_disconnect_for_session(token: LuminaVncSessionToken) -> Result<(), LuminaFfiError> {
    close_input(Some(token.generation));
    let mut guard = lock_vnc();
    take_if_generation(&mut guard, token.generation)
        .map(|_| ())
        .ok_or(LuminaFfiError::NotInitialized)
}

#[uniffi::export]
pub fn vnc_width() -> Result<u32, LuminaFfiError> {
    with_vnc(|state| Ok(state.client.width() as u32))
}

#[uniffi::export]
pub fn vnc_height() -> Result<u32, LuminaFfiError> {
    with_vnc(|state| Ok(state.client.height() as u32))
}

#[uniffi::export]
pub fn vnc_desktop_name() -> Result<String, LuminaFfiError> {
    with_vnc(|state| Ok(state.desktop_name.clone()))
}

#[uniffi::export]
pub fn vnc_peer_fingerprint() -> Result<Option<String>, LuminaFfiError> {
    with_vnc(|state| Ok(state.client.peer_fingerprint().map(str::to_string)))
}

#[uniffi::export]
pub fn vnc_list_displays() -> Result<Vec<crate::LuminaDisplay>, LuminaFfiError> {
    with_vnc(|state| Ok(displays_for(&state.client)))
}

fn displays_for(client: &VncClient) -> Vec<crate::LuminaDisplay> {
    client
        .displays()
        .iter()
        .enumerate()
        .map(|(index, display)| to_lumina_display(index, display))
        .collect()
}

#[uniffi::export]
pub fn vnc_select_display(index: u32) -> Result<(), LuminaFfiError> {
    with_vnc_mut(|state| {
        state
            .client
            .select_display(index as usize)
            .map_err(|_| LuminaFfiError::Transport)?;
        Ok(())
    })
}

#[uniffi::export]
pub fn vnc_request_frame() -> Result<(), LuminaFfiError> {
    with_vnc_mut(|state| {
        state
            .client
            .request_framebuffer_update(true)
            .map_err(|_| LuminaFfiError::Transport)
    })
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaVncCursor {
    pub width: u32,
    pub height: u32,
    pub hotspot_x: u16,
    pub hotspot_y: u16,
    pub rgba: Vec<u8>,
}

#[uniffi::export]
pub fn vnc_cursor_rgba() -> Result<Option<LuminaVncCursor>, LuminaFfiError> {
    with_vnc(|state| Ok(copy_cursor(&state.client)))
}

/// Delivers each cursor update once. An empty cursor clears the previous shape.
#[uniffi::export]
pub fn vnc_take_cursor_change() -> Result<Option<LuminaVncCursor>, LuminaFfiError> {
    with_vnc_mut(|state| Ok(take_cursor_change(state)))
}

fn take_cursor_change(state: &mut VncSessionState) -> Option<LuminaVncCursor> {
    let revision = state.client.cursor_revision();
    if revision == state.delivered_cursor_revision {
        return None;
    }
    state.delivered_cursor_revision = revision;
    Some(copy_cursor(&state.client).unwrap_or(LuminaVncCursor {
        width: 0,
        height: 0,
        hotspot_x: 0,
        hotspot_y: 0,
        rgba: Vec::new(),
    }))
}

fn copy_cursor(client: &VncClient) -> Option<LuminaVncCursor> {
    client.cursor_state().map(|cursor| LuminaVncCursor {
        width: cursor.width as u32,
        height: cursor.height as u32,
        hotspot_x: cursor.hotspot_x,
        hotspot_y: cursor.hotspot_y,
        rgba: cursor.rgba.clone(),
    })
}

/// Input can be flushed at the same interval during a stalled message body.
const VNC_POLL_WAIT: Duration = Duration::from_millis(20);

/// Reads the next server message if one starts soon; `None` when there was no new picture,
/// including when the server had nothing to send.
#[uniffi::export]
pub fn vnc_poll(
    clipboard_callback: Box<dyn LuminaVncClipboardCallback>,
) -> Result<Option<LuminaVideoFrame>, LuminaFfiError> {
    let mut guard = lock_vnc();
    let slot = guard.as_mut().ok_or(LuminaFfiError::NotInitialized)?;
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        poll_session(&mut slot.state)
    }));
    let (frame, clipboard) = match result {
        Ok(frame) => frame?,
        Err(_) => {
            *guard = None;
            tracing::error!("VNC poll panicked; discarded the affected session");
            return Err(LuminaFfiError::Transport);
        }
    };
    drop(guard);
    deliver_clipboard(clipboard, clipboard_callback.as_ref());
    Ok(frame)
}

fn poll_session(
    state: &mut VncSessionState,
) -> Result<
    (
        Option<LuminaVideoFrame>,
        Option<lumina_vnc::ExtendedClipboardData>,
    ),
    LuminaFfiError,
> {
    let mut frame_size = None;
    let mut clipboard = None;
    state
        .client
        .poll_server_message(
            VNC_POLL_WAIT,
            &mut |_, width, height| frame_size = Some((width, height)),
            &mut |data| clipboard = Some(data),
        )
        .map_err(|error| {
            tracing::debug!("VNC session ended: {error}");
            LuminaFfiError::Transport
        })?;
    let frame = frame_size.map(|(width, height)| LuminaVideoFrame {
        width: u32::from(width),
        height: u32::from(height),
        timestamp_us: 0,
        data: state.client.copy_framebuffer_rgba(),
        stride: u32::from(width) * 4,
    });
    Ok((frame, clipboard))
}

fn deliver_clipboard(
    clipboard: Option<lumina_vnc::ExtendedClipboardData>,
    clipboard_callback: &dyn LuminaVncClipboardCallback,
) {
    if let Some(data) = clipboard {
        if let Some(text) = data.text.filter(|text| !text.is_empty()) {
            clipboard_callback.on_clipboard(text);
        }
        if let Some(image) = data.image_png {
            clipboard_callback.on_clipboard_image("image/png".into(), image);
        }
    }
}

#[uniffi::export]
pub fn vnc_send_pointer(x: u16, y: u16, button_mask: u8) -> Result<(), LuminaFfiError> {
    send_input(|input| input.pointer(x, y, button_mask))
}

#[uniffi::export]
pub fn vnc_send_key(key_sym: u32, pressed: bool) -> Result<(), LuminaFfiError> {
    send_input(|input| input.key(key_sym, pressed))
}

fn send_input(
    enqueue: impl FnOnce(&VncInputQueue) -> lumina_core::error::Result<()>,
) -> Result<(), LuminaFfiError> {
    let (generation, input) = current_input().ok_or(LuminaFfiError::NotInitialized)?;
    enqueue(&input).map_err(LuminaFfiError::from)?;
    if let Ok(mut guard) = VNC.try_lock()
        && let Some(slot) = guard.as_mut().filter(|slot| slot.generation == generation)
    {
        slot.state
            .client
            .flush_input()
            .map_err(LuminaFfiError::from)?;
    }
    Ok(())
}

fn current_input() -> Option<(u64, Arc<VncInputQueue>)> {
    let guard = VNC_INPUT.lock().unwrap();
    let (generation, input) = guard.as_ref()?;
    Some((*generation, input.upgrade()?))
}

fn close_input(generation: Option<u64>) {
    if let Some((current, input)) = current_input()
        && generation.is_none_or(|expected| expected == current)
    {
        input.close();
    }
}

#[uniffi::export]
pub fn vnc_send_clipboard(text: String) -> Result<(), LuminaFfiError> {
    with_vnc_mut(|state| {
        state
            .client
            .send_client_cut_text(&text)
            .map_err(|_| LuminaFfiError::Transport)
    })
}

#[uniffi::export]
pub fn vnc_send_clipboard_image(
    data: Vec<u8>,
    mime_type: Option<String>,
) -> Result<(), LuminaFfiError> {
    with_vnc_mut(|state| {
        state
            .client
            .send_client_clipboard_image(&data, mime_type.as_deref())
            .map_err(|_| LuminaFfiError::Transport)
    })
}

/// Open a local TCP port forwarded to `target_host:target_port` over SSH —
/// equivalent to `ssh -L 127.0.0.1:local_port:target_host:target_port ssh_host`.
///
/// Connect a third-party VNC/RDP/web client to `127.0.0.1:<local_port>` and its
/// traffic is transparently tunneled through the SSH host in `config`.
/// Returns the tunnel id to pass to [`ssh_tunnel_close`].
#[cfg(feature = "vnc-sftp")]
#[uniffi::export]
pub fn ssh_tunnel_open(
    config: LuminaVncSshConfig,
    target_host: String,
    target_port: u16,
    local_port: u16,
) -> Result<u32, LuminaFfiError> {
    let tunnel_config = SshTunnelConfig {
        host: config.host,
        port: config.port,
        username: config.username,
        password: config.password,
        private_key_path: config.private_key_path,
        host_key_fingerprint: config.host_key_fingerprint,
        remote_host: target_host,
        remote_port: target_port,
    };
    let forward = SshPortForward::open(&tunnel_config, local_port).map_err(vnc_connection_error)?;
    let id = SSH_TUNNEL_NEXT_ID.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let mut tunnels = SSH_TUNNELS.lock().map_err(|_| LuminaFfiError::Transport)?;
    tunnels.insert(id, forward);
    Ok(id)
}

/// The locally bound port for tunnel `id` (useful after `ssh_tunnel_open` with
/// `local_port = 0`, where the OS picks a free port).
#[cfg(feature = "vnc-sftp")]
#[uniffi::export]
pub fn ssh_tunnel_local_port(id: u32) -> Result<u16, LuminaFfiError> {
    let tunnels = SSH_TUNNELS.lock().map_err(|_| LuminaFfiError::Transport)?;
    let forward = tunnels.get(&id).ok_or(LuminaFfiError::NotInitialized)?;
    Ok(forward.local_port())
}

/// Stop and remove a tunnel opened with [`ssh_tunnel_open`]. Active forwarded
/// connections drain until their peers close.
#[cfg(feature = "vnc-sftp")]
#[uniffi::export]
pub fn ssh_tunnel_close(id: u32) -> Result<(), LuminaFfiError> {
    let mut tunnels = SSH_TUNNELS.lock().map_err(|_| LuminaFfiError::Transport)?;
    tunnels.remove(&id).ok_or(LuminaFfiError::NotInitialized)?;
    Ok(())
}

fn build_connect_options(
    config: &LuminaVncConnectConfig,
) -> Result<VncConnectOptions, LuminaFfiError> {
    let endpoint = lumina_vnc::parse_vnc_endpoint(&config.endpoint, lumina_vnc::DEFAULT_PORT)
        .ok_or(LuminaFfiError::ConnectionFailed)?;
    let password = config.password.clone().or(endpoint.password.clone());
    Ok(VncConnectOptions {
        endpoint: VncEndpoint {
            host: endpoint.host,
            port: endpoint.port,
            password: endpoint.password,
        },
        password,
        username: config.username.clone(),
        auth_mode: parse_auth_mode(&config.auth_mode),
        ssh_tunnel: config.ssh.as_ref().map(|ssh| SshTunnelOptions {
            host: ssh.host.clone(),
            port: ssh.port,
            username: ssh.username.clone(),
            password: ssh.password.clone(),
            private_key_path: ssh.private_key_path.clone(),
            host_key_fingerprint: ssh.host_key_fingerprint.clone(),
            remote_host: ssh.remote_host.clone(),
            remote_port: ssh.remote_port,
        }),
        use_tls: config.use_tls,
        pinned_fingerprint: config.pinned_fingerprint.clone(),
    })
}

fn parse_auth_mode(raw: &str) -> VncAuthMode {
    match raw.to_ascii_uppercase().as_str() {
        "VNC_PASSWORD" => VncAuthMode::VncPassword,
        "MACOS_LOGIN" => VncAuthMode::MacosLogin,
        "NONE" => VncAuthMode::None,
        _ => VncAuthMode::Auto,
    }
}

fn to_lumina_display(index: usize, display: &VncDisplay) -> crate::LuminaDisplay {
    crate::LuminaDisplay {
        index: index as u32,
        width: display.width as u32,
        height: display.height as u32,
        name: display.name.clone(),
        primary: display.primary,
    }
}

fn lock_vnc() -> MutexGuard<'static, Option<VncSessionSlot>> {
    VNC.lock().unwrap_or_else(|poisoned| {
        let mut guard = poisoned.into_inner();
        *guard = None;
        VNC.clear_poison();
        tracing::error!("Discarded an inconsistent VNC session");
        guard
    })
}

fn with_vnc<T>(
    operation: impl FnOnce(&VncSessionState) -> Result<T, LuminaFfiError>,
) -> Result<T, LuminaFfiError> {
    let guard = lock_vnc();
    let slot = guard.as_ref().ok_or(LuminaFfiError::NotInitialized)?;
    operation(&slot.state)
}

fn with_vnc_mut<T>(
    operation: impl FnOnce(&mut VncSessionState) -> Result<T, LuminaFfiError>,
) -> Result<T, LuminaFfiError> {
    let mut guard = lock_vnc();
    let slot = guard.as_mut().ok_or(LuminaFfiError::NotInitialized)?;
    operation(&mut slot.state)
}

fn next_vnc_generation() -> u64 {
    VNC_NEXT_GENERATION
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
    use super::*;
    use std::io::{Read, Write};
    use std::net::{TcpListener, TcpStream};
    use std::time::Duration;

    fn open_loopback(name: &'static str) -> (Arc<NativeVncSession>, TcpStream) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let endpoint = listener.local_addr().unwrap().to_string();
        let peer = std::thread::spawn(move || {
            let (mut peer, _) = listener.accept().unwrap();
            peer.set_read_timeout(Some(Duration::from_secs(2))).unwrap();

            const VERSION: &[u8; 12] = b"RFB 003.008\n";
            peer.write_all(VERSION).unwrap();
            let mut version = [0; 12];
            peer.read_exact(&mut version).unwrap();
            assert_eq!(&version, VERSION);
            peer.write_all(&[1, 1]).unwrap();
            let mut choice = [0];
            peer.read_exact(&mut choice).unwrap();
            assert_eq!(choice, [1]);
            peer.write_all(&0u32.to_be_bytes()).unwrap();
            peer.read_exact(&mut choice).unwrap();

            let mut init = [0; 24];
            init[..4].copy_from_slice(&[0, 8, 0, 8]);
            init[4..17].copy_from_slice(&[32, 24, 0, 1, 0, 255, 0, 255, 0, 255, 0, 8, 16]);
            init[20..24].copy_from_slice(&(name.len() as u32).to_be_bytes());
            peer.write_all(&init).unwrap();
            peer.write_all(name.as_bytes()).unwrap();

            let mut setup = [0; 24];
            peer.read_exact(&mut setup).unwrap();
            assert_eq!(setup[0], 0); // SetPixelFormat
            assert_eq!(setup[20], 2); // SetEncodings
            let encodings = usize::from(u16::from_be_bytes([setup[22], setup[23]]));
            peer.read_exact(&mut vec![0; encodings * 4]).unwrap();
            peer
        });
        let session = NativeVncSession::open(LuminaVncConnectConfig {
            endpoint,
            password: None,
            username: None,
            auth_mode: "none".into(),
            ssh: None,
            use_tls: false,
            pinned_fingerprint: None,
        })
        .unwrap();
        (session, peer.join().unwrap())
    }

    #[test]
    fn retired_viewer_operations_cannot_reach_another_live_vnc_peer() {
        let (old, mut old_peer) = open_loopback("old host");
        let (current, mut current_peer) = open_loopback("current host");
        assert_eq!(old.desktop().unwrap().name, "old host");
        assert_eq!(current.desktop().unwrap().name, "current host");
        old.disconnect();

        assert!(old.send_pointer(1, 2, 1, 1).is_err());
        assert!(old.send_key(0x61, true, 1).is_err());
        assert!(old.send_clipboard("stale".into()).is_err());
        assert!(old.select_display(0).is_err());
        assert!(old.cursor_change().is_err());
        assert!(old.desktop().is_err());
        #[cfg(feature = "vnc-sftp")]
        assert!(old.sftp_list(".".into()).is_err());

        let clipboard = "  two peers, one active clipboard\n";
        current.send_clipboard(clipboard.into()).unwrap();
        let mut header = [0; 8];
        current_peer.read_exact(&mut header).unwrap();
        assert_eq!(header[0], 6); // ClientCutText
        assert_eq!(&header[4..8], &(clipboard.len() as u32).to_be_bytes());
        let mut payload = vec![0; clipboard.len()];
        current_peer.read_exact(&mut payload).unwrap();
        assert_eq!(payload, clipboard.as_bytes());
        assert_eq!(old_peer.read(&mut [0]).unwrap(), 0);
    }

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
