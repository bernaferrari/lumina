use std::io::ErrorKind;
use std::net::{TcpStream, ToSocketAddrs};
use std::sync::{Arc, Mutex};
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
use sspi::network_client::reqwest_network_client::ReqwestNetworkClient;
use tracing::debug;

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
    desktop_name: String,
    clipboard: Arc<Mutex<RdpClipboardState>>,
    audio: Arc<Mutex<RdpAudioState>>,
    display_control: Arc<Mutex<RdpDisplayControlState>>,
    displays: Vec<RdpDisplayInfo>,
    selected_display: u32,
    /// SHA-256 fingerprint of the TLS peer certificate captured during the
    /// handshake so callers can persist it (trust-on-first-use).
    peer_fingerprint: Option<String>,
}

/// Maximum time a blocking drain keeps consuming a continuously busy stream
/// before returning.
const DRAIN_DEADLINE: Duration = Duration::from_secs(10);
/// Session read pacing: short `SO_RCVTIMEO` so update drains return promptly
/// when the server is quiet (connect-phase reads use a long blocking timeout).
const SESSION_READ_PACING: Duration = Duration::from_millis(50);

impl RdpClient {
    pub fn connect(options: &RdpConnectOptions) -> Result<Self> {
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
        )
        .map_err(|error| LuminaError::Other(error.to_string()))?;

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
            desktop_name,
            clipboard,
            audio,
            display_control,
            displays: Vec::new(),
            selected_display: 0,
            peer_fingerprint: Some(peer_fingerprint),
        };
        client.use_poll_paced_reads()?;
        client.drain_updates()?;

        client.query_displays()?;
        Ok(client)
    }

    /// SHA-256 fingerprint of the TLS peer certificate captured during the
    /// handshake so callers can persist it (trust-on-first-use).
    pub fn peer_fingerprint(&self) -> Option<&str> {
        self.peer_fingerprint.as_deref()
    }

    pub fn query_displays(&mut self) -> Result<()> {
        for _ in 0..64 {
            if self
                .display_control
                .lock()
                .map_err(|_| LuminaError::Other("display control lock poisoned".into()))?
                .ready
            {
                break;
            }
            self.drain_updates()?;
        }

        let control_state = self
            .display_control
            .lock()
            .map_err(|_| LuminaError::Other("display control lock poisoned".into()))?
            .clone();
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
        let (text_format, image_format) = {
            let guard = self
                .clipboard
                .lock()
                .map_err(|_| LuminaError::Other("clipboard lock poisoned".into()))?;
            (
                guard
                    .remote_text_format
                    .or_else(|| Some(unicode_text_format().id)),
                guard.remote_image_format,
            )
        };
        let mut pending = Vec::new();
        {
            let Some(cliprdr) = self.active_stage.get_svc_processor_mut::<CliprdrClient>() else {
                return Err(LuminaError::Other(
                    "RDP clipboard channel unavailable".into(),
                ));
            };
            if let Some(format) = text_format {
                pending.push(
                    cliprdr
                        .initiate_paste(format)
                        .map_err(|error| LuminaError::Other(error.to_string()))?,
                );
            }
            if let Some(format) = image_format {
                pending.push(
                    cliprdr
                        .initiate_paste(format)
                        .map_err(|error| LuminaError::Other(error.to_string()))?,
                );
            }
        }
        for messages in pending {
            self.write_svc_messages(messages)?;
        }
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

    fn drain_updates(&mut self) -> Result<bool> {
        let mut updated = false;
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

            updated = true;
            for output in outputs {
                match output {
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
        Ok(updated)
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
        let mut flags = PointerFlags::MOVE;
        if button_mask & 1 != 0 {
            flags |= PointerFlags::DOWN | PointerFlags::LEFT_BUTTON;
        }
        if button_mask & 2 != 0 {
            flags |= PointerFlags::DOWN | PointerFlags::RIGHT_BUTTON;
        }
        if button_mask & 4 != 0 {
            flags |= PointerFlags::DOWN | PointerFlags::MIDDLE_BUTTON_OR_WHEEL;
        }
        let event = FastPathInputEvent::MouseEvent(MousePdu {
            flags,
            number_of_wheel_rotation_units: 0,
            x_position: x,
            y_position: y,
        });
        self.send_fast_path(&[event])
    }

    pub fn send_key_event(&mut self, key_code: u32, pressed: bool) -> Result<()> {
        let scancode = checked_scancode(key_code)?;
        let flags = if pressed {
            KeyboardFlags::empty()
        } else {
            KeyboardFlags::RELEASE
        };
        let event = FastPathInputEvent::KeyboardEvent(flags, scancode);
        self.send_fast_path(&[event])
    }

    fn send_fast_path(&mut self, events: &[FastPathInputEvent]) -> Result<()> {
        let outputs = self
            .active_stage
            .process_fastpath_input(&mut self.image, events)
            .map_err(|error| LuminaError::Other(error.to_string()))?;
        for output in outputs {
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

fn connect_session(
    config: connector::Config,
    server_name: String,
    port: u16,
    clipboard: Arc<Mutex<RdpClipboardState>>,
    audio: Arc<Mutex<RdpAudioState>>,
    display_control: Arc<Mutex<RdpDisplayControlState>>,
    pinned_fingerprint: Option<&str>,
) -> anyhow::Result<(ConnectionResult, UpgradedFramed, String)> {
    let server_addr = lookup_addr(&server_name, port)?;
    debug!(%server_addr, "RDP target resolved");

    let tcp_stream = TcpStream::connect(server_addr)?;
    // Connect-phase reads must tolerate WAN round-trips; the session switches
    // to short poll-paced reads once the connection is active.
    tcp_stream.set_read_timeout(Some(Duration::from_secs(30)))?;
    tcp_stream.set_write_timeout(Some(Duration::from_secs(10)))?;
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
    let mut network_client = ReqwestNetworkClient;
    let connection_result = ironrdp_blocking::connect_finalize(
        upgraded,
        connector,
        &mut upgraded_framed,
        &mut network_client,
        server_name.into(),
        server_public_key,
        None,
    )?;
    Ok((connection_result, upgraded_framed, peer_fingerprint))
}

fn lookup_addr(hostname: &str, port: u16) -> anyhow::Result<std::net::SocketAddr> {
    (hostname, port)
        .to_socket_addrs()?
        .next()
        .ok_or_else(|| anyhow::anyhow!("socket address not found"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn key_codes_beyond_scancode_range_are_rejected() {
        assert_eq!(checked_scancode(0x1D).unwrap(), 0x1D);
        assert_eq!(checked_scancode(0xFF).unwrap(), 0xFF);
        assert!(checked_scancode(0x100).is_err());
        assert!(checked_scancode(u32::MAX).is_err());
    }
}
