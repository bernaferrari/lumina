use std::io::{ErrorKind, Read, Write};
use std::net::{Shutdown, SocketAddr, TcpStream, ToSocketAddrs, UdpSocket};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, mpsc};
use std::time::{Duration, Instant};

use ironrdp::cliprdr::CliprdrClient;
use ironrdp::connector::{self, ClientConnector, ConnectionResult, Credentials};
use ironrdp::graphics::image_processing::PixelFormat;
use ironrdp::pdu::gcc::KeyboardType;
use ironrdp::pdu::input::MousePdu;
use ironrdp::pdu::input::fast_path::{FastPathInputEvent, KeyboardFlags};
use ironrdp::pdu::input::mouse::PointerFlags;
use ironrdp::pdu::rdp::capability_sets::MajorPlatformType;
use ironrdp::pdu::rdp::client_info::{CompressionType, PerformanceFlags, TimezoneInfo};
use ironrdp::rdpdr::Rdpdr;
use ironrdp::session::image::DecodedImage;
use ironrdp::session::{ActiveStage, ActiveStageBuilder, ActiveStageOutput};
use ironrdp_blocking::Framed;
use ironrdp_dvc::DrdynvcClient;
use ironrdp_svc::{SvcProcessor, SvcProcessorMessages};
use lumina_core::error::{LuminaError, Result};
use sspi::generator::NetworkRequest;
use sspi::network_client::{NetworkClient, NetworkProtocol};

use crate::channels::{
    RdpAudioState, RdpClipboardState, build_cliprdr, build_rdpdr, build_rdpsnd, dib_image_format,
    unicode_text_format,
};
use crate::display_control::{
    LuminaDisplayControl, RdpDisplayControlState, new_display_control_state, populate_displays,
};
use crate::rdpdr_backend::LuminaRdpdrBackend;
use crate::tls::{self, TlsStream};

pub struct RdpConnectOptions {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: String,
    pub domain: Option<String>,
    pub width: u16,
    pub height: u16,
    /// Trust-on-first-use pin: when set, the server certificate's SHA-256
    /// fingerprint must match exactly or the TLS upgrade is refused.
    pub pinned_fingerprint: Option<String>,
}

pub struct RdpDisplayInfo {
    pub index: u32,
    pub width: u32,
    pub height: u32,
    pub name: String,
    pub primary: bool,
}

pub struct RdpClient {
    framed: Framed<TlsStream>,
    active_stage: ActiveStage,
    image: DecodedImage,
    frame_pending: bool,
    pointer_buttons: u8,
    desktop_name: String,
    clipboard: Arc<Mutex<RdpClipboardState>>,
    audio: Arc<Mutex<RdpAudioState>>,
    display_control: Arc<Mutex<RdpDisplayControlState>>,
    displays: Vec<RdpDisplayInfo>,
    selected_display: u32,
    display_control_ready: bool,
    /// SHA-256 fingerprint of the TLS peer certificate captured during the
    /// handshake so callers can persist it (trust-on-first-use).
    peer_fingerprint: Option<String>,
}

/// Maximum time a blocking drain keeps consuming a continuously busy stream
/// before returning.
const DRAIN_DEADLINE: Duration = Duration::from_millis(16);
/// Session read pacing: short `SO_RCVTIMEO` so update drains return promptly
/// when the server is quiet (connect-phase reads use a long blocking timeout).
const SESSION_READ_PACING: Duration = Duration::from_millis(8);

impl RdpClient {
    pub fn connect(options: &RdpConnectOptions) -> Result<Self> {
        Self::connect_cancellable(options, &RdpConnectCancellation::default())
    }

    pub fn connect_cancellable(
        options: &RdpConnectOptions,
        cancellation: &RdpConnectCancellation,
    ) -> Result<Self> {
        let connector_config = build_config(options)?;
        let clipboard = Arc::new(Mutex::new(RdpClipboardState::default()));
        let audio = Arc::new(Mutex::new(RdpAudioState::default()));
        let display_control = new_display_control_state();

        let (connection_result, framed, peer_fingerprint) = connect_session(
            connector_config,
            options.host.clone(),
            options.port,
            clipboard.clone(),
            audio.clone(),
            display_control.clone(),
            options.pinned_fingerprint.as_deref(),
            cancellation,
        )
        .map_err(
            |error| match error.downcast_ref::<tls::CertificateTrustError>() {
                Some(trust) => LuminaError::Config(trust.to_string()),
                None if error.chain().any(rdp_credentials_rejected) => {
                    LuminaError::Auth("RDP credentials were rejected".into())
                }
                None => LuminaError::Other(error.to_string()),
            },
        )?;

        let image = DecodedImage::new(
            PixelFormat::RgbA32,
            connection_result.desktop_size.width,
            connection_result.desktop_size.height,
        );
        let active_stage = ActiveStageBuilder {
            static_channels: connection_result.static_channels,
            user_channel_id: connection_result.user_channel_id,
            io_channel_id: connection_result.io_channel_id,
            message_channel_id: connection_result.message_channel_id,
            share_id: connection_result.share_id,
            compression_type: connection_result.compression_type,
            enable_server_pointer: connection_result.enable_server_pointer,
            pointer_software_rendering: connection_result.pointer_software_rendering,
        }
        .build();
        let desktop_name = options.host.clone();
        let mut client = Self {
            framed,
            active_stage,
            image,
            frame_pending: false,
            pointer_buttons: 0,
            desktop_name,
            clipboard,
            audio,
            display_control,
            displays: Vec::new(),
            selected_display: 0,
            display_control_ready: false,
            peer_fingerprint: Some(peer_fingerprint),
        };
        client.use_poll_paced_reads()?;
        client.query_displays()?;
        Ok(client)
    }

    /// SHA-256 fingerprint of the TLS peer certificate captured during the
    /// handshake so callers can persist it (trust-on-first-use).
    pub fn peer_fingerprint(&self) -> Option<&str> {
        self.peer_fingerprint.as_deref()
    }

    pub fn query_displays(&mut self) -> Result<()> {
        let control_state = self
            .display_control
            .lock()
            .map_err(|_| LuminaError::Other("display control lock poisoned".into()))?
            .clone();
        self.display_control_ready = control_state.ready;
        let width = self.image.width() as u32;
        let height = self.image.height() as u32;
        self.displays = populate_displays(&control_state, width, height, &self.desktop_name)
            .into_iter()
            .map(|monitor| RdpDisplayInfo {
                index: monitor.index,
                width: monitor.width,
                height: monitor.height,
                name: monitor.name,
                primary: monitor.primary,
            })
            .collect();

        if self.displays.is_empty() {
            self.displays = vec![RdpDisplayInfo {
                index: 0,
                width,
                height,
                name: self.desktop_name.clone(),
                primary: true,
            }];
        }
        Ok(())
    }

    pub fn width(&self) -> u16 {
        self.image.width()
    }

    pub fn height(&self) -> u16 {
        self.image.height()
    }

    pub fn desktop_name(&self) -> &str {
        &self.desktop_name
    }

    pub fn displays(&self) -> &[RdpDisplayInfo] {
        &self.displays
    }

    pub fn copy_framebuffer_rgba(&self) -> Vec<u8> {
        self.image.data().to_vec()
    }

    pub fn poll_updates(&mut self) -> Result<bool> {
        if !self.frame_pending {
            self.drain_updates()?;
            if !self.display_control_ready
                && self.display_control.lock().is_ok_and(|state| state.ready)
            {
                self.query_displays()?;
            }
        }
        Ok(std::mem::take(&mut self.frame_pending))
    }

    pub fn refresh_updates(&mut self) -> Result<()> {
        self.drain_updates()
    }

    pub fn take_remote_clipboard_text(&mut self) -> Option<String> {
        self.clipboard
            .lock()
            .ok()
            .and_then(|mut guard| guard.remote_text.take())
    }

    pub fn take_remote_clipboard_image(&mut self) -> Option<Vec<u8>> {
        self.clipboard
            .lock()
            .ok()
            .and_then(|mut guard| guard.remote_image_png.take())
    }

    pub fn take_audio_pcm(&mut self) -> Vec<Vec<u8>> {
        self.audio
            .lock()
            .ok()
            .map(|mut guard| std::mem::take(&mut guard.pcm_frames))
            .unwrap_or_default()
    }

    pub fn send_clipboard_text(&mut self, text: String) -> Result<()> {
        {
            let mut guard = self
                .clipboard
                .lock()
                .map_err(|_| LuminaError::Other("clipboard lock poisoned".into()))?;
            guard.local_text = Some(text);
            guard.local_image_dib = None;
        }
        let Some(cliprdr) = self.active_stage.get_svc_processor_mut::<CliprdrClient>() else {
            return Err(LuminaError::Other(
                "RDP clipboard channel unavailable".into(),
            ));
        };
        let messages = cliprdr
            .initiate_copy(&[unicode_text_format()])
            .map_err(|error| LuminaError::Other(error.to_string()))?;
        self.write_svc_messages(messages)?;
        Ok(())
    }

    pub fn send_clipboard_image(&mut self, bytes: Vec<u8>, mime: Option<&str>) -> Result<()> {
        let dib = crate::clipboard_image::encode_image_as_dib(&bytes, mime)?;
        {
            let mut guard = self
                .clipboard
                .lock()
                .map_err(|_| LuminaError::Other("clipboard lock poisoned".into()))?;
            guard.local_image_dib = Some(dib);
            guard.local_text = None;
        }
        let Some(cliprdr) = self.active_stage.get_svc_processor_mut::<CliprdrClient>() else {
            return Err(LuminaError::Other(
                "RDP clipboard channel unavailable".into(),
            ));
        };
        let messages = cliprdr
            .initiate_copy(&[dib_image_format()])
            .map_err(|error| LuminaError::Other(error.to_string()))?;
        self.write_svc_messages(messages)?;
        Ok(())
    }

    pub fn request_remote_clipboard(&mut self) -> Result<()> {
        let format = {
            let mut clipboard = self
                .clipboard
                .lock()
                .map_err(|_| LuminaError::Other("clipboard lock poisoned".into()))?;
            if clipboard.pending_paste_format.is_some()
                || !std::mem::take(&mut clipboard.remote_formats_changed)
            {
                return Ok(());
            }
            let format = clipboard
                .remote_image_format
                .or(clipboard.remote_text_format);
            clipboard.pending_paste_format = format;
            format
        };
        let Some(format) = format else {
            return Ok(());
        };
        let Some(cliprdr) = self.active_stage.get_svc_processor_mut::<CliprdrClient>() else {
            return Ok(());
        };
        let messages = cliprdr
            .initiate_paste(format)
            .map_err(|error| LuminaError::Other(error.to_string()))?;
        self.write_svc_messages(messages)?;
        Ok(())
    }

    pub fn select_display(&mut self, index: u32) -> Result<()> {
        let display = self
            .displays
            .iter()
            .find(|display| display.index == index)
            .ok_or_else(|| LuminaError::Other(format!("RDP display {index} not found")))?;
        let width = display.width;
        let height = display.height;
        let Some(encoded) = self.active_stage.encode_resize(width, height, None, None) else {
            return Err(LuminaError::Other(
                "RDP display control channel unavailable".into(),
            ));
        };
        let frame = encoded.map_err(|error| LuminaError::Other(error.to_string()))?;
        self.framed
            .write_all(&frame)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        self.selected_display = index;
        Ok(())
    }

    fn flush_clipboard_responses(&mut self) -> Result<()> {
        let pending = self
            .clipboard
            .lock()
            .ok()
            .and_then(|mut guard| guard.pending_submit.take());
        let Some(response) = pending else {
            return Ok(());
        };
        let Some(cliprdr) = self.active_stage.get_svc_processor_mut::<CliprdrClient>() else {
            return Ok(());
        };
        let messages = cliprdr
            .submit_format_data(response)
            .map_err(|error| LuminaError::Other(error.to_string()))?;
        self.write_svc_messages(messages)?;
        Ok(())
    }

    fn write_svc_messages<C: SvcProcessor + 'static>(
        &mut self,
        messages: SvcProcessorMessages<C>,
    ) -> Result<()> {
        let frame = self
            .active_stage
            .process_svc_processor_messages(messages)
            .map_err(|error| LuminaError::Other(error.to_string()))?;
        self.framed
            .write_all(&frame)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(())
    }

    /// Switches the session socket from connect-phase blocking reads to short
    /// paced reads, so update drains return when the server is quiet while
    /// writes stay blocking under their write timeout.
    fn use_poll_paced_reads(&mut self) -> Result<()> {
        self.framed
            .get_inner_mut()
            .0
            .sock
            .set_read_timeout(Some(SESSION_READ_PACING))
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    fn drain_updates(&mut self) -> Result<()> {
        let deadline = Instant::now() + DRAIN_DEADLINE;
        loop {
            let (action, payload) = match self.framed.read_pdu() {
                Ok(pair) => pair,
                // Quiet socket: the pacing read timed out without data.
                Err(error)
                    if matches!(error.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) =>
                {
                    break;
                }
                Err(error) => {
                    return Err(LuminaError::Transport(error.to_string()));
                }
            };

            let outputs = self
                .active_stage
                .process(&mut self.image, action, &payload)
                .map_err(|error| LuminaError::Other(error.to_string()))?;

            for output in outputs {
                match output {
                    ActiveStageOutput::GraphicsUpdate(_) => self.frame_pending = true,
                    ActiveStageOutput::ResponseFrame(frame) => {
                        self.framed
                            .write_all(&frame)
                            .map_err(|error| LuminaError::Transport(error.to_string()))?;
                    }
                    ActiveStageOutput::Terminate(_) => {
                        return Err(LuminaError::Other("RDP session terminated".into()));
                    }
                    _ => {}
                }
            }
            self.flush_clipboard_responses()?;
            self.flush_scard_responses()?;
            if Instant::now() >= deadline {
                break;
            }
        }
        self.flush_clipboard_responses()?;
        self.flush_scard_responses()?;
        Ok(())
    }

    fn flush_scard_responses(&mut self) -> Result<()> {
        let pending = self
            .active_stage
            .get_svc_processor_mut::<Rdpdr>()
            .and_then(|rdpdr| rdpdr.downcast_backend_mut::<LuminaRdpdrBackend>())
            .map(|backend| backend.take_pending_scard_messages())
            .unwrap_or_default();
        if pending.is_empty() {
            return Ok(());
        }
        self.write_svc_messages::<Rdpdr>(SvcProcessorMessages::from(pending))?;
        Ok(())
    }

    pub fn send_wheel_event(&mut self, x: u16, y: u16, delta_x: i32, delta_y: i32) -> Result<()> {
        if delta_y != 0 {
            let units = wheel_units(delta_y);
            let flags = PointerFlags::MOVE | PointerFlags::VERTICAL_WHEEL;
            let event = FastPathInputEvent::MouseEvent(MousePdu {
                flags,
                number_of_wheel_rotation_units: units,
                x_position: x,
                y_position: y,
            });
            self.send_fast_path(&[event])?;
        }
        if delta_x != 0 {
            let units = wheel_units(delta_x);
            let flags = PointerFlags::MOVE | PointerFlags::HORIZONTAL_WHEEL;
            let event = FastPathInputEvent::MouseEvent(MousePdu {
                flags,
                number_of_wheel_rotation_units: units,
                x_position: x,
                y_position: y,
            });
            self.send_fast_path(&[event])?;
        }
        Ok(())
    }

    pub fn send_pointer_event(&mut self, x: u16, y: u16, button_mask: u8) -> Result<()> {
        let buttons = button_mask & 7;
        let (events, count) = pointer_events(x, y, self.pointer_buttons, buttons);
        self.send_fast_path(&events[..count])?;
        self.pointer_buttons = buttons;
        Ok(())
    }

    pub fn send_text(&mut self, text: &str) -> Result<()> {
        let mut events = Vec::with_capacity(128);
        for unit in text.encode_utf16() {
            events.push(FastPathInputEvent::UnicodeKeyboardEvent(
                KeyboardFlags::empty(),
                unit,
            ));
            events.push(FastPathInputEvent::UnicodeKeyboardEvent(
                KeyboardFlags::RELEASE,
                unit,
            ));
            if events.len() == 128 {
                self.send_fast_path(&events)?;
                events.clear();
            }
        }
        if !events.is_empty() {
            self.send_fast_path(&events)?;
        }
        Ok(())
    }

    pub fn send_key_event(&mut self, key_code: u32, pressed: bool) -> Result<()> {
        let mut flags = match key_code >> 8 {
            0 => KeyboardFlags::empty(),
            0xe0 => KeyboardFlags::EXTENDED,
            0xe1 => KeyboardFlags::EXTENDED1,
            _ => return Err(LuminaError::Config("invalid RDP scan code".into())),
        };
        let scancode = checked_scancode(key_code & 0xff)?;
        if !pressed {
            flags |= KeyboardFlags::RELEASE;
        }
        let event = FastPathInputEvent::KeyboardEvent(flags, scancode);
        self.send_fast_path(&[event])
    }

    fn send_fast_path(&mut self, events: &[FastPathInputEvent]) -> Result<()> {
        let outputs = self
            .active_stage
            .process_fastpath_input(&mut self.image, events)
            .map_err(|error| LuminaError::Other(error.to_string()))?;
        for output in outputs {
            if matches!(output, ActiveStageOutput::GraphicsUpdate(_)) {
                self.frame_pending = true;
            }
            if let ActiveStageOutput::ResponseFrame(frame) = output {
                self.framed
                    .write_all(&frame)
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
            }
        }
        Ok(())
    }
}

fn build_config(options: &RdpConnectOptions) -> Result<connector::Config> {
    Ok(connector::Config {
        credentials: Credentials::UsernamePassword {
            username: options.username.clone(),
            password: options.password.clone(),
        },
        domain: options.domain.clone(),
        enable_tls: false,
        enable_credssp: true,
        keyboard_type: KeyboardType::IbmEnhanced,
        keyboard_subtype: 0,
        keyboard_layout: 0,
        keyboard_functional_keys_count: 12,
        ime_file_name: String::new(),
        dig_product_id: String::new(),
        desktop_size: connector::DesktopSize {
            width: options.width,
            height: options.height,
        },
        bitmap: None,
        client_build: 0,
        client_name: "Lumina".to_owned(),
        client_dir: "C:\\Windows\\System32\\mstscax.dll".to_owned(),
        #[cfg(windows)]
        platform: MajorPlatformType::WINDOWS,
        #[cfg(target_os = "macos")]
        platform: MajorPlatformType::MACINTOSH,
        #[cfg(target_os = "linux")]
        platform: MajorPlatformType::UNIX,
        #[cfg(not(any(windows, target_os = "macos", target_os = "linux")))]
        platform: MajorPlatformType::UNIX,
        enable_server_pointer: false,
        request_data: None,
        autologon: false,
        enable_audio_playback: true,
        compression_type: Some(CompressionType::Rdp61),
        pointer_software_rendering: true,
        multitransport_flags: None,
        performance_flags: PerformanceFlags::default(),
        desktop_scale_factor: 0,
        hardware_id: None,
        license_cache: None,
        timezone_info: TimezoneInfo::default(),
        alternate_shell: String::new(),
        work_dir: String::new(),
    })
}

type UpgradedFramed = Framed<TlsStream>;

fn wheel_units(delta: i32) -> i16 {
    let units = delta.saturating_mul(120);
    units.clamp(-127, 127) as i16
}

fn pointer_events(x: u16, y: u16, previous: u8, current: u8) -> ([FastPathInputEvent; 4], usize) {
    let pointer = |flags| {
        FastPathInputEvent::MouseEvent(MousePdu {
            flags,
            number_of_wheel_rotation_units: 0,
            x_position: x,
            y_position: y,
        })
    };
    let mut events = std::array::from_fn(|_| pointer(PointerFlags::MOVE));
    let mut count = 1;
    for (bit, button) in [
        (1, PointerFlags::LEFT_BUTTON),
        (2, PointerFlags::RIGHT_BUTTON),
        (4, PointerFlags::MIDDLE_BUTTON_OR_WHEEL),
    ] {
        if (previous ^ current) & bit != 0 {
            let flags = if current & bit != 0 {
                button | PointerFlags::DOWN
            } else {
                button
            };
            events[count] = pointer(flags);
            count += 1;
        }
    }
    (events, count)
}

/// RDP fast-path keyboard events carry an 8-bit scancode; wider codes are
/// rejected instead of being silently truncated.
fn checked_scancode(key_code: u32) -> Result<u8> {
    if key_code > 0xFF {
        return Err(LuminaError::Other(format!(
            "invalid key code {key_code:#x}"
        )));
    }
    Ok(key_code as u8)
}

fn rdp_credentials_rejected(error: &(dyn std::error::Error + 'static)) -> bool {
    if let Some(error) = error.downcast_ref::<connector::ConnectorError>() {
        match error.kind() {
            connector::ConnectorErrorKind::AccessDenied => return true,
            connector::ConnectorErrorKind::Credssp(error) => {
                return error.error_type == sspi::ErrorKind::LogonDenied;
            }
            _ => {}
        }
    }
    error
        .downcast_ref::<sspi::Error>()
        .is_some_and(|error| error.error_type == sspi::ErrorKind::LogonDenied)
}

/// Cancellation belongs to one connection attempt. Live sessions do not retain it.
#[derive(Default)]
pub struct RdpConnectCancellation {
    state: Mutex<ConnectState>,
    changed: std::sync::Condvar,
}

#[derive(Default)]
struct ConnectState {
    cancelled: bool,
    sockets: Vec<TcpStream>,
}

impl RdpConnectCancellation {
    pub fn cancel(&self) {
        let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
        state.cancelled = true;
        for socket in state.sockets.drain(..) {
            let _ = socket.shutdown(Shutdown::Both);
        }
        self.changed.notify_all();
    }

    pub fn check(&self) -> std::io::Result<()> {
        if self
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .cancelled
        {
            Err(std::io::Error::new(
                ErrorKind::Interrupted,
                "RDP connection was cancelled",
            ))
        } else {
            Ok(())
        }
    }

    fn track(&self, socket: &TcpStream) -> std::io::Result<TrackedSocket<'_>> {
        let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
        if state.cancelled {
            return Err(std::io::Error::new(
                ErrorKind::Interrupted,
                "RDP connection was cancelled",
            ));
        }
        let index = state.sockets.len();
        state.sockets.push(socket.try_clone()?);
        Ok(TrackedSocket {
            cancellation: self,
            index,
        })
    }

    fn check_until(&self, deadline: Instant) -> std::io::Result<Duration> {
        self.check()?;
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            Err(std::io::Error::new(
                ErrorKind::TimedOut,
                "RDP connection deadline expired",
            ))
        } else {
            Ok(remaining)
        }
    }

    fn wait(&self, duration: Duration) {
        let state = self.state.lock().unwrap_or_else(|error| error.into_inner());
        drop(
            self.changed
                .wait_timeout_while(state, duration, |state| !state.cancelled),
        );
    }
}

struct TrackedSocket<'a> {
    cancellation: &'a RdpConnectCancellation,
    index: usize,
}

impl Drop for TrackedSocket<'_> {
    fn drop(&mut self) {
        let mut state = self
            .cancellation
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        // The handshake is synchronous. Any nested authentication socket
        // leaves before its outer RDP socket.
        state.sockets.truncate(self.index);
    }
}

fn connect_session(
    config: connector::Config,
    server_name: String,
    port: u16,
    clipboard: Arc<Mutex<RdpClipboardState>>,
    audio: Arc<Mutex<RdpAudioState>>,
    display_control: Arc<Mutex<RdpDisplayControlState>>,
    pinned_fingerprint: Option<&str>,
    cancellation: &RdpConnectCancellation,
) -> anyhow::Result<(ConnectionResult, UpgradedFramed, String)> {
    let deadline = Instant::now() + Duration::from_secs(15);
    let tcp_stream = connect_tcp(&server_name, port, deadline, cancellation)?;
    let _tracked = cancellation.track(&tcp_stream)?;
    // The deadline covers all the socket-backed negotiation phases, even
    // when a server sends periodic data and socket inactivity never expires.
    let shutdown = tcp_stream.try_clone()?;
    let (handshake_done, receiver) = mpsc::channel::<()>();
    std::thread::Builder::new()
        .name("rdp-handshake-deadline".into())
        .spawn(move || {
            if matches!(
                receiver.recv_timeout(deadline.saturating_duration_since(Instant::now())),
                Err(mpsc::RecvTimeoutError::Timeout)
            ) {
                let _ = shutdown.shutdown(Shutdown::Both);
            }
        })?;
    let timeout = deadline
        .saturating_duration_since(Instant::now())
        .max(Duration::from_millis(1));
    tcp_stream.set_read_timeout(Some(timeout))?;
    tcp_stream.set_write_timeout(Some(timeout))?;
    let client_addr = tcp_stream.local_addr()?;

    let mut framed = Framed::new(tcp_stream);
    let drdynvc =
        DrdynvcClient::new().with_dynamic_channel(LuminaDisplayControl::new(display_control));
    let connector = ClientConnector::new(config, client_addr)
        .with_static_channel(build_cliprdr(clipboard))
        .with_static_channel(build_rdpdr())
        .with_static_channel(build_rdpsnd(audio))
        .with_static_channel(drdynvc);
    let mut connector = connector;
    let should_upgrade = ironrdp_blocking::connect_begin(&mut framed, &mut connector)?;
    let initial_stream = framed.into_inner_no_leftover();
    let (upgraded_stream, server_public_key, peer_fingerprint) =
        tls::upgrade_with_fingerprint(initial_stream, server_name.clone(), pinned_fingerprint)?;
    let upgraded = ironrdp_blocking::mark_as_upgraded(should_upgrade, &mut connector);
    let mut upgraded_framed = Framed::new(upgraded_stream);
    let mut network_client = CredSspNetwork {
        deadline,
        cancellation,
    };
    let connection_result = ironrdp_blocking::connect_finalize(
        upgraded,
        connector,
        &mut upgraded_framed,
        &mut network_client,
        server_name.into(),
        server_public_key,
        None,
    )?;
    drop(handshake_done);
    cancellation.check_until(deadline)?;
    Ok((connection_result, upgraded_framed, peer_fingerprint))
}

// CredSSP can suspend on an external KDC while the RDP socket is idle.
struct CredSspNetwork<'a> {
    deadline: Instant,
    cancellation: &'a RdpConnectCancellation,
}

impl CredSspNetwork<'_> {
    const MAX_REPLY: usize = 4 * 1024 * 1024;

    fn remaining(&self) -> std::io::Result<Duration> {
        self.cancellation.check_until(self.deadline)
    }

    fn read_tcp(&self, stream: &mut TcpStream, mut buf: &mut [u8]) -> std::io::Result<()> {
        while !buf.is_empty() {
            stream.set_read_timeout(Some(self.remaining()?))?;
            let read = stream.read(buf)?;
            if read == 0 {
                return Err(std::io::Error::new(
                    ErrorKind::UnexpectedEof,
                    "KDC closed the connection",
                ));
            }
            buf = &mut buf[read..];
        }
        Ok(())
    }

    fn send(&self, request: &NetworkRequest) -> anyhow::Result<Vec<u8>> {
        match request.protocol {
            NetworkProtocol::Tcp => {
                let host = request
                    .url
                    .host_str()
                    .ok_or_else(|| anyhow::anyhow!("KDC host missing"))?;
                let mut stream = connect_tcp(
                    host.trim_matches(['[', ']']),
                    request.url.port().unwrap_or(88),
                    self.deadline,
                    self.cancellation,
                )?;
                let _tracked = self.cancellation.track(&stream)?;
                let mut data = request.data.as_slice();
                while !data.is_empty() {
                    stream.set_write_timeout(Some(self.remaining()?))?;
                    let written = stream.write(data)?;
                    anyhow::ensure!(written != 0, "KDC socket closed during write");
                    data = &data[written..];
                }
                let mut prefix = [0; 4];
                self.read_tcp(&mut stream, &mut prefix)?;
                let length = u32::from_be_bytes(prefix) as usize;
                anyhow::ensure!(length <= Self::MAX_REPLY, "KDC response too large");
                let mut reply = vec![0; length + prefix.len()];
                reply[..prefix.len()].copy_from_slice(&prefix);
                self.read_tcp(&mut stream, &mut reply[prefix.len()..])?;
                Ok(reply)
            }
            NetworkProtocol::Udp => {
                let host = request
                    .url
                    .host_str()
                    .ok_or_else(|| anyhow::anyhow!("KDC host missing"))?;
                let address = resolve_tcp(
                    host.trim_matches(['[', ']']),
                    request.url.port().unwrap_or(88),
                    self.deadline,
                    self.cancellation,
                )?
                .into_iter()
                .next()
                .ok_or_else(|| anyhow::anyhow!("KDC address missing"))?;
                let socket = UdpSocket::bind(if address.is_ipv6() {
                    "[::]:0"
                } else {
                    "0.0.0.0:0"
                })?;
                socket.connect(address)?;
                socket.set_write_timeout(Some(self.remaining()?))?;
                socket.send(&request.data)?;
                let mut payload = vec![0; 65_535 + 4];
                let n = loop {
                    socket
                        .set_read_timeout(Some(self.remaining()?.min(Duration::from_millis(40))))?;
                    match socket.recv(&mut payload[4..]) {
                        Ok(n) => break n,
                        Err(error)
                            if matches!(
                                error.kind(),
                                ErrorKind::TimedOut | ErrorKind::WouldBlock
                            ) => {}
                        Err(error) => return Err(error.into()),
                    }
                };
                payload[..4].copy_from_slice(&(n as u32).to_be_bytes());
                payload.truncate(n + 4);
                Ok(payload)
            }
            NetworkProtocol::Http | NetworkProtocol::Https => {
                let runtime = tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()?;
                let result = runtime.block_on(async {
                    tokio::select! {
                        result = async {
                            let client = reqwest::Client::builder().redirect(reqwest::redirect::Policy::none()).build()?;
                            let mut response = client.post(request.url.clone()).timeout(self.remaining()?)
                                .body(request.data.clone()).send().await?.error_for_status()?;
                            let mut bytes = Vec::new();
                            while let Some(chunk) = response.chunk().await? {
                                anyhow::ensure!(bytes.len() + chunk.len() <= Self::MAX_REPLY, "KDC proxy response too large");
                                bytes.extend_from_slice(&chunk);
                            }
                            Ok(bytes)
                        } => result,
                        error = async {
                            loop {
                                if let Err(error) = self.remaining() { break error }
                                tokio::time::sleep(Duration::from_millis(20)).await;
                            }
                        } => Err(error.into()),
                    }
                });
                runtime.shutdown_background();
                result
            }
        }
    }
}

impl NetworkClient for CredSspNetwork<'_> {
    fn send(&self, request: &NetworkRequest) -> sspi::Result<Vec<u8>> {
        self.send(request).map_err(|error| {
            sspi::Error::new(
                sspi::ErrorKind::NoAuthenticatingAuthority,
                error.to_string(),
            )
        })
    }
}

fn resolve_tcp(
    hostname: &str,
    port: u16,
    deadline: Instant,
    cancellation: &RdpConnectCancellation,
) -> anyhow::Result<Vec<SocketAddr>> {
    cancellation.check_until(deadline)?;
    if let Ok(ip) = hostname.parse() {
        return Ok(vec![SocketAddr::new(ip, port)]);
    }
    // System name resolution cannot be interrupted. Bound the number of
    // outstanding lookups, including those whose caller already timed out.
    static LOOKUPS: AtomicUsize = AtomicUsize::new(0);
    LOOKUPS
        .try_update(Ordering::AcqRel, Ordering::Acquire, |count| {
            (count < 4).then_some(count + 1)
        })
        .map_err(|_| anyhow::anyhow!("RDP name resolver is busy"))?;
    struct Lookup;
    impl Drop for Lookup {
        fn drop(&mut self) {
            LOOKUPS.fetch_sub(1, Ordering::AcqRel);
        }
    }
    let slot = Lookup;
    let hostname = hostname.to_owned();
    let (tx, rx) = mpsc::sync_channel(1);
    std::thread::Builder::new()
        .name("rdp-name-resolution".into())
        .spawn(move || {
            let _slot = slot;
            let resolved = (hostname.as_str(), port)
                .to_socket_addrs()
                .map(|addresses| addresses.collect());
            let _ = tx.send(resolved);
        })?;
    loop {
        match rx.recv_timeout(
            cancellation
                .check_until(deadline)?
                .min(Duration::from_millis(20)),
        ) {
            Ok(addresses) => return Ok(addresses?),
            Err(mpsc::RecvTimeoutError::Timeout) => {}
            Err(error) => return Err(error.into()),
        }
    }
}

fn connect_tcp(
    hostname: &str,
    port: u16,
    deadline: Instant,
    cancellation: &RdpConnectCancellation,
) -> anyhow::Result<TcpStream> {
    let mut last = None;
    for address in resolve_tcp(hostname, port, deadline, cancellation)? {
        cancellation.check_until(deadline)?;
        let address_deadline = deadline.min(Instant::now() + Duration::from_secs(3));
        match dial(address, address_deadline, cancellation) {
            Ok(stream) => return Ok(stream),
            Err(error) => last = Some(error),
        }
    }
    cancellation.check()?;
    Err(last.map_or_else(|| anyhow::anyhow!("RDP address unavailable"), Into::into))
}

fn dial(
    address: SocketAddr,
    deadline: Instant,
    cancellation: &RdpConnectCancellation,
) -> std::io::Result<TcpStream> {
    use socket2::{Domain, Protocol, Socket, Type};
    let socket = Socket::new(
        Domain::for_address(address),
        Type::STREAM,
        Some(Protocol::TCP),
    )?;
    socket.set_nonblocking(true)?;
    if let Err(error) = socket.connect(&address.into()) {
        #[cfg(unix)]
        let in_progress = error.raw_os_error() == Some(libc::EINPROGRESS);
        #[cfg(not(unix))]
        let in_progress = false;
        if !in_progress && error.kind() != ErrorKind::WouldBlock {
            return Err(error);
        }
    }
    let stream: TcpStream = socket.into();
    loop {
        let remaining = cancellation.check_until(deadline)?;
        if let Some(error) = stream.take_error()? {
            return Err(error);
        }
        if stream.peer_addr().is_ok() {
            stream.set_nonblocking(false)?;
            return Ok(stream);
        }
        cancellation.wait(remaining.min(Duration::from_millis(15)));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cancellation_closes_a_stalled_rdp_handshake_socket() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let cancellation = Arc::new(RdpConnectCancellation::default());
        let owner = cancellation.clone();
        let (finished, result) = mpsc::channel();
        let worker = std::thread::spawn(move || {
            let connected = RdpClient::connect_cancellable(
                &RdpConnectOptions {
                    host: "127.0.0.1".into(),
                    port,
                    username: "fixture".into(),
                    password: String::new(),
                    domain: None,
                    width: 800,
                    height: 600,
                    pinned_fingerprint: None,
                },
                &owner,
            );
            finished.send(connected.is_err()).unwrap();
        });
        let (mut socket, _) = listener.accept().unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let mut negotiation = [0; 4];
        socket.read_exact(&mut negotiation).unwrap();
        cancellation.cancel();
        assert!(result.recv_timeout(Duration::from_secs(1)).unwrap());
        let mut rest = Vec::new();
        socket.read_to_end(&mut rest).unwrap();
        worker.join().unwrap();
    }

    #[test]
    fn cancellation_interrupts_a_stalled_credssp_http_proxy() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap())
            .parse()
            .unwrap();
        let cancellation = Arc::new(RdpConnectCancellation::default());
        let owner = cancellation.clone();
        let (finished, result) = mpsc::channel();
        let worker = std::thread::spawn(move || {
            let client = CredSspNetwork {
                deadline: Instant::now() + Duration::from_secs(15),
                cancellation: &owner,
            };
            let result = client.send(&NetworkRequest {
                protocol: NetworkProtocol::Http,
                url,
                data: vec![1],
            });
            finished.send(result.is_err()).unwrap();
        });
        let (mut socket, _) = listener.accept().unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let mut request = [0; 4];
        socket.read_exact(&mut request).unwrap();
        cancellation.cancel();
        assert!(result.recv_timeout(Duration::from_secs(1)).unwrap());
        worker.join().unwrap();
    }

    #[test]
    fn credssp_tcp_read_uses_the_connection_deadline() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let (release, wait) = mpsc::channel::<()>();
        let peer = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            // A partial header must not restart the full authentication budget.
            stream.write_all(&[0, 0]).unwrap();
            let _ = wait.recv_timeout(Duration::from_secs(2));
        });
        let started = Instant::now();
        let client = CredSspNetwork {
            deadline: started + Duration::from_millis(120),
            cancellation: &RdpConnectCancellation::default(),
        };
        let error = client
            .send(&NetworkRequest {
                protocol: NetworkProtocol::Tcp,
                url: format!("tcp://{address}").parse().unwrap(),
                data: Vec::new(),
            })
            .unwrap_err();
        let _ = release.send(());
        peer.join().unwrap();
        let error = error.downcast::<std::io::Error>().unwrap();
        assert!(matches!(
            error.kind(),
            ErrorKind::TimedOut | ErrorKind::WouldBlock
        ));
        assert!(started.elapsed() < Duration::from_secs(1));
    }

    #[test]
    fn pointer_releases_only_the_button_that_changed() {
        let flags = |previous, current| {
            let (events, count) = pointer_events(17, 33, previous, current);
            events
                .into_iter()
                .take(count)
                .map(|event| match event {
                    FastPathInputEvent::MouseEvent(mouse) => {
                        assert_eq!((mouse.x_position, mouse.y_position), (17, 33));
                        mouse.flags
                    }
                    _ => panic!("expected pointer event"),
                })
                .collect::<Vec<_>>()
        };
        assert_eq!(
            flags(0, 1),
            [
                PointerFlags::MOVE,
                PointerFlags::LEFT_BUTTON | PointerFlags::DOWN
            ]
        );
        assert_eq!(flags(3, 2), [PointerFlags::MOVE, PointerFlags::LEFT_BUTTON]);
        assert_eq!(flags(2, 2), [PointerFlags::MOVE]);
    }

    #[test]
    fn key_codes_beyond_scancode_range_are_rejected() {
        assert_eq!(checked_scancode(0x1D).unwrap(), 0x1D);
        assert_eq!(checked_scancode(0xFF).unwrap(), 0xFF);
        assert!(checked_scancode(0x100).is_err());
        assert!(checked_scancode(u32::MAX).is_err());
    }
}
