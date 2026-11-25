use std::io::ErrorKind;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use ironrdp::cliprdr::CliprdrClient;
use ironrdp::graphics::image_processing::PixelFormat;
use ironrdp::pdu::input::MousePdu;
use ironrdp::pdu::input::fast_path::{FastPathInputEvent, KeyboardFlags};
use ironrdp::pdu::input::mouse::PointerFlags;
use ironrdp::rdpdr::Rdpdr;
use ironrdp::session::image::DecodedImage;
use ironrdp::session::{ActiveStage, ActiveStageBuilder, ActiveStageOutput};
use ironrdp_blocking::Framed;
use ironrdp_svc::{SvcProcessor, SvcProcessorMessages};
use lumina_core::error::{LuminaError, Result};

use crate::channels::{RdpClipboardState, dib_image_format, unicode_text_format};
use crate::connection::{RdpConnectCancellation, RdpConnectOptions, connect_session};
use crate::display_control::{
    RdpDisplayControlState, new_display_control_state, populate_displays,
};
use crate::rdpdr_backend::LuminaRdpdrBackend;
use crate::tls::TlsStream;

pub struct RdpDisplayInfo {
    pub index: u32,
    pub width: u32,
    pub height: u32,
    pub name: String,
    pub primary: bool,
}

pub struct RdpClient {
    share: crate::share::RdpLocalShare,
    framed: Framed<TlsStream>,
    active_stage: ActiveStage,
    image: DecodedImage,
    frame_pending: bool,
    pointer_buttons: u8,
    desktop_name: String,
    clipboard: Arc<Mutex<RdpClipboardState>>,
    display_control: Arc<Mutex<RdpDisplayControlState>>,
    displays: Vec<RdpDisplayInfo>,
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
        let clipboard = Arc::new(Mutex::new(RdpClipboardState::default()));
        let display_control = new_display_control_state();
        let share_root = crate::share::share_root();

        let (connection_result, framed, peer_fingerprint) = connect_session(
            options,
            clipboard.clone(),
            display_control.clone(),
            share_root.clone(),
            cancellation,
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
            share: crate::share::RdpLocalShare::new(share_root),
            framed,
            active_stage,
            image,
            frame_pending: false,
            pointer_buttons: 0,
            desktop_name,
            clipboard,
            display_control,
            displays: Vec::new(),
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

    pub fn local_share(&self) -> crate::share::RdpLocalShare {
        self.share.clone()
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

    pub fn resize_desktop(&mut self, width: u32, height: u32) -> Result<()> {
        let Some(encoded) = self.active_stage.encode_resize(width, height, None, None) else {
            return Err(LuminaError::Other(
                "RDP display control channel unavailable".into(),
            ));
        };
        let frame = encoded.map_err(|error| LuminaError::Other(error.to_string()))?;
        self.framed
            .write_all(&frame)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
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

#[cfg(test)]
mod tests {
    use super::*;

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

    #[test]
    fn wheel_units_saturates_and_clamps_to_rdp_wheel_bounds() {
        assert_eq!(wheel_units(0), 0);
        assert_eq!(wheel_units(1), 120);
        assert_eq!(wheel_units(-1), -120);
        assert_eq!(wheel_units(2), 127);
        assert_eq!(wheel_units(-2), -127);
        assert_eq!(wheel_units(i32::MAX), 127);
        assert_eq!(wheel_units(i32::MIN), -127);
    }

    #[test]
    fn pointer_events_emit_all_simultaneous_button_transitions() {
        let (events, count) = pointer_events(10, 20, 0, 7);
        assert_eq!(count, 4);
        let flags: Vec<PointerFlags> = events
            .into_iter()
            .take(count)
            .map(|event| match event {
                FastPathInputEvent::MouseEvent(mouse) => mouse.flags,
                _ => panic!("expected mouse event"),
            })
            .collect();
        assert_eq!(
            flags,
            [
                PointerFlags::MOVE,
                PointerFlags::LEFT_BUTTON | PointerFlags::DOWN,
                PointerFlags::RIGHT_BUTTON | PointerFlags::DOWN,
                PointerFlags::MIDDLE_BUTTON_OR_WHEEL | PointerFlags::DOWN,
            ]
        );
    }
}
