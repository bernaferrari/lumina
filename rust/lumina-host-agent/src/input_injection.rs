use serde_json::Value;
use std::collections::VecDeque;
use std::sync::{
    Arc, Condvar, Mutex,
    atomic::{AtomicBool, AtomicU64, Ordering},
    mpsc::{SyncSender, sync_channel},
};
use std::thread::JoinHandle;
use std::time::Duration;
use tracing::warn;

use crate::output_mapping;

#[cfg(unix)]
mod hyprland_pointer;
mod owner;
pub(crate) use owner::InputCleanup;
use owner::*;
#[cfg(test)]
mod ownership_cleanup_tests;
#[cfg(feature = "e2e-test-hooks")]
mod recording;
#[cfg(target_os = "linux")]
mod uinput;
#[cfg(any(target_os = "linux", all(test, unix)))]
mod wayland_clipboard;
#[cfg(target_os = "linux")]
mod wayland_pointer;

/// Upper bound for a client-carried reference dimension (`ref_width`/
/// `ref_height`). A reference outside 1..=16384 is not sane geometry: the
/// payload falls back to the legacy stream-space interpretation instead of
/// misplacing the pointer against a garbage frame.
const MAX_CARRIED_REFERENCE_DIMENSION: u64 = 16_384;

/// Negate vertical scroll delta when reverse-scroll is requested. Kept as a
/// free function so the inversion logic is unit-testable without the OS
/// injection layer.
pub(crate) fn resolve_scroll_dy(raw_dy: i32, reversed: bool) -> i32 {
    if reversed {
        raw_dy.saturating_neg()
    } else {
        raw_dy
    }
}

/// Translate native desktop coordinates into one desktop-wide ABS device.
#[cfg(any(target_os = "linux", test))]
fn desktop_absolute_target(
    x: i32,
    y: i32,
    (origin_x, origin_y, width, height): (i32, i32, u32, u32),
) -> std::io::Result<(i32, i32, u32, u32)> {
    let local_x = i64::from(x) - i64::from(origin_x);
    let local_y = i64::from(y) - i64::from(origin_y);
    if width == 0
        || height == 0
        || local_x < 0
        || local_y < 0
        || local_x >= i64::from(width)
        || local_y >= i64::from(height)
        || local_x > i64::from(i32::MAX)
        || local_y > i64::from(i32::MAX)
    {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "native pointer is outside desktop geometry",
        ));
    }
    Ok((local_x as i32, local_y as i32, width, height))
}

/// Result/status contract for the per-session native input owner.
///
/// Failure states are terminal for the current owner. Callers should surface
/// [`InputStatus::user_message`] to the viewer and reconnect/recreate the
/// session to recover. A terminal owner is never silently restarted because
/// doing so could leave an input edge in an unknown state.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum InputStatus {
    Accepted,
    Ready,
    Ignored,
    StaleGeneration,
    QueueOverflow,
    BackendStopped,
    BackendUnavailable,
    TextBackendUnavailable,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum InputFailureReason {
    QueueOverflow,
    BackendStopped,
    BackendUnavailable,
    TextBackendUnavailable,
}

impl InputFailureReason {
    pub const fn code(self) -> &'static str {
        match self {
            Self::QueueOverflow => "queue_overflow",
            Self::BackendStopped => "backend_stopped",
            Self::BackendUnavailable => "backend_unavailable",
            Self::TextBackendUnavailable => "text_backend_unavailable",
        }
    }

    pub const fn user_message(self) -> &'static str {
        match self {
            Self::QueueOverflow => {
                "Remote input stopped: the host input queue overflowed. Reconnect to resume control."
            }
            Self::BackendStopped => {
                "Remote input stopped: the native input backend exited. Reconnect to resume control."
            }
            Self::BackendUnavailable => {
                "Remote input unavailable: the host could not start its native input owner."
            }
            Self::TextBackendUnavailable => {
                "Remote text unavailable: the host has no safe Unicode input backend."
            }
        }
    }

    const fn status(self) -> InputStatus {
        match self {
            Self::QueueOverflow => InputStatus::QueueOverflow,
            Self::BackendStopped => InputStatus::BackendStopped,
            Self::BackendUnavailable => InputStatus::BackendUnavailable,
            Self::TextBackendUnavailable => InputStatus::TextBackendUnavailable,
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct InputFailedEvent {
    pub reason: InputFailureReason,
    /// Recreating the session owner is a deliberate recovery action. The
    /// failed owner is never silently restarted in-place.
    pub recoverable: bool,
}

impl InputFailedEvent {
    pub const fn code(self) -> &'static str {
        self.reason.code()
    }

    /// Stable control payload text. It retains a machine-readable event
    /// prefix while remaining useful to older callers that only expose chat.
    pub fn wire_message(self) -> String {
        format!(
            "input_failed code={} recoverable={} message={}",
            self.code(),
            self.recoverable,
            self.reason.user_message()
        )
    }
}

#[cfg(test)]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum InputState {
    Idle,
    Active,
    Failed(InputFailedEvent),
}

impl InputStatus {
    pub const fn is_failure(self) -> bool {
        matches!(
            self,
            Self::QueueOverflow
                | Self::BackendStopped
                | Self::BackendUnavailable
                | Self::TextBackendUnavailable
        )
    }

    /// Stable, user-visible text for the host-to-viewer status event.
    pub const fn user_message(self) -> Option<&'static str> {
        match self {
            Self::QueueOverflow => Some(InputFailureReason::QueueOverflow.user_message()),
            Self::BackendStopped => Some(InputFailureReason::BackendStopped.user_message()),
            Self::BackendUnavailable => Some(InputFailureReason::BackendUnavailable.user_message()),
            Self::TextBackendUnavailable => {
                Some(InputFailureReason::TextBackendUnavailable.user_message())
            }
            Self::Accepted | Self::Ready | Self::Ignored | Self::StaleGeneration => None,
        }
    }

    const fn failure_reason(self) -> Option<InputFailureReason> {
        match self {
            Self::QueueOverflow => Some(InputFailureReason::QueueOverflow),
            Self::BackendStopped => Some(InputFailureReason::BackendStopped),
            Self::BackendUnavailable => Some(InputFailureReason::BackendUnavailable),
            Self::TextBackendUnavailable => Some(InputFailureReason::TextBackendUnavailable),
            Self::Accepted | Self::Ready | Self::Ignored | Self::StaleGeneration => None,
        }
    }
}

/// Owns the native input handle for one viewer session.
///
/// The control loop owns only a bounded sender. Native handles are created,
/// used and released on a dedicated worker thread, even if Tokio moves the
/// controlling task between threads.
pub struct InputInjector {
    owner: Option<NativeOwner>,
    session_id: Option<String>,
    reverse_scroll: bool,
    pending_status: Option<InputStatus>,
    failure: Option<InputFailedEvent>,
    failure_reported: bool,
    operation_failure: Option<InputFailedEvent>,
}

enum InputCommand {
    Move(i32, i32, u32, u32),
    MoveOnOutput {
        output: String,
        point: output_mapping::InputPoint,
    },
    Button(u32, bool),
    Scroll(i32, i32),
    Key(u32, bool),
    KeyClick {
        code: u32,
        reply: SyncSender<Result<(), InputStatus>>,
    },
    Text {
        text: String,
        reply: Option<SyncSender<Result<(), InputStatus>>>,
    },
    Paste {
        text: String,
        reply: Option<SyncSender<Result<(), InputStatus>>>,
    },
}

const MAX_TEXT_BYTES: usize = 16 * 1024;
const TEXT_OPERATION_TIMEOUT: Duration = Duration::from_secs(3);
const NAVIGATION_OPERATION_TIMEOUT: Duration = Duration::from_secs(1);
const OWNER_STARTUP_TIMEOUT: Duration = Duration::from_secs(3);

fn validate_text(text: &str) -> bool {
    !text.is_empty() && text.len() <= MAX_TEXT_BYTES && !text.contains('\0')
}

impl InputInjector {
    pub fn new() -> Self {
        Self {
            owner: None,
            session_id: None,
            reverse_scroll: false,
            pending_status: None,
            failure: None,
            failure_reported: false,
            operation_failure: None,
        }
    }

    /// Construct a terminal injector after its owning worker could not return
    /// the original state to the control loop. The owner has already been
    /// dropped by that point; retaining the failure lets the caller emit the
    /// same actionable event as a queue or native-backend failure.
    pub(crate) fn failed(reason: InputFailureReason) -> Self {
        Self {
            owner: None,
            session_id: None,
            reverse_scroll: false,
            pending_status: None,
            failure: Some(InputFailedEvent {
                reason,
                recoverable: true,
            }),
            failure_reported: false,
            operation_failure: None,
        }
    }

    pub(crate) fn new_for_session(session_id: &str) -> Self {
        let mut input = Self::new();
        input.bind_session(session_id);
        input
    }

    pub(crate) fn bind_session(&mut self, session_id: &str) {
        self.session_id = Some(session_id.to_owned());
    }

    pub fn set_reverse_scroll(&mut self, enabled: bool) {
        self.reverse_scroll = enabled;
    }

    /// Return whether this host can expose the Linux uinput navigation path.
    /// This is intentionally a conservative access check; the session-owned
    /// worker still performs the authoritative device-registration handshake
    /// before acknowledging a key click.
    pub(crate) fn remote_navigation_available() -> bool {
        platform::InputInjector::remote_navigation_available()
    }

    /// Drop the native owner without creating a replacement. This is used
    /// when host authorization is revoked or a control lease expires; the
    /// owner's destructor remains responsible for releasing held state.
    pub fn release_owner(&mut self) -> bool {
        let had_state = self.owner.is_some()
            || self.failure.is_some()
            || self.pending_status.is_some()
            || self.operation_failure.is_some();
        self.owner.take();
        if had_state {
            self.pending_status = None;
            self.failure = None;
            self.failure_reported = false;
            self.operation_failure = None;
        }
        had_state
    }

    fn refresh_failure(&mut self) {
        if self.failure.is_some() {
            return;
        }
        let status = self
            .pending_status
            .take()
            .or_else(|| self.owner.as_ref().and_then(NativeOwner::status));
        if let Some(status) = status
            && let Some(reason) = status.failure_reason()
        {
            // A failed owner is never reused. Dropping it also initiates
            // backend-owned held-state cleanup before recovery is allowed.
            self.owner.take();
            self.failure = Some(InputFailedEvent {
                reason,
                recoverable: true,
            });
        }
    }

    fn ensure_ready(&mut self) -> InputStatus {
        self.refresh_failure();
        if let Some(failure) = self.failure {
            return failure.reason.status();
        }
        if self.owner.is_some() {
            return InputStatus::Ready;
        }
        match NativeOwner::start(self.session_id.as_deref()) {
            Ok(owner) => {
                self.owner = Some(owner);
                InputStatus::Ready
            }
            Err(status) => {
                warn!("input event dropped because native owner is unavailable");
                self.pending_status = Some(status);
                self.refresh_failure();
                status
            }
        }
    }

    /// Inject one remote input event using this session's native handle.
    pub fn inject_input(
        &mut self,
        json: &str,
        stream_width: u32,
        stream_height: u32,
        display_width: u32,
        display_height: u32,
    ) -> InputStatus {
        let Some(mapping) = output_mapping::legacy_mapping(
            stream_width,
            stream_height,
            display_width,
            display_height,
        ) else {
            return InputStatus::Ignored;
        };
        let Ok(value) = serde_json::from_str(json) else {
            return InputStatus::Ignored;
        };
        self.inject_input_with_mapping(&value, &mapping)
    }

    /// Inject using the stable compositor output selected by the control
    /// path. The output index is resolved to a name before mapping; it is not
    /// retained as identity.
    pub(crate) fn inject_input_for_output(
        &mut self,
        value: &Value,
        stream_width: u32,
        stream_height: u32,
        display_width: u32,
        display_height: u32,
        output_name: &str,
    ) -> InputStatus {
        let Some(mapping) = output_mapping::mapping_for_identity(
            output_name,
            display_width,
            display_height,
            stream_width,
            stream_height,
            stream_width,
            stream_height,
        ) else {
            if self.failure.is_none() {
                self.release_owner();
                self.pending_status = Some(InputStatus::BackendUnavailable);
                self.refresh_failure();
                warn!("selected output lacks verified native input geometry");
            }
            return InputStatus::BackendUnavailable;
        };
        self.inject_input_with_mapping(value, &mapping)
    }

    fn inject_input_with_mapping(
        &mut self,
        value: &Value,
        mapping: &output_mapping::OutputMapping,
    ) -> InputStatus {
        let readiness = self.ensure_ready();
        if readiness.is_failure() {
            return readiness;
        }
        let status = inject_input_with(self, value, mapping);
        if status == InputStatus::TextBackendUnavailable {
            self.operation_failure = status.failure_reason().map(|reason| InputFailedEvent {
                reason,
                recoverable: true,
            });
        } else if status.is_failure() {
            self.pending_status = Some(status);
            self.refresh_failure();
        }
        status
    }

    /// Inject one of the fixed companion navigation keys as a bounded,
    /// acknowledged press/release pair. The pair is dispatched by the
    /// session-owned worker so a disconnect still releases any held state.
    pub(crate) fn inject_remote_navigation_key(&mut self, key: &str) -> InputStatus {
        let Some(code) = navigation_key_code(key) else {
            return InputStatus::Ignored;
        };
        let readiness = self.ensure_ready();
        if readiness.is_failure() {
            return readiness;
        }
        let owner = self
            .owner
            .as_ref()
            .expect("owner initialized before navigation dispatch");
        match owner.send_key_click(code) {
            Ok(()) => InputStatus::Accepted,
            Err(status) => {
                self.pending_status = Some(status);
                self.refresh_failure();
                status
            }
        }
    }

    /// Inspect owner state in fixtures. Production observes `take_failure`
    /// and deliberately releases or recreates the owning session.
    #[cfg(test)]
    pub fn state(&mut self) -> InputState {
        self.refresh_failure();
        match self.failure {
            Some(failure) => InputState::Failed(failure),
            None if self.owner.is_some() => InputState::Active,
            None => InputState::Idle,
        }
    }

    /// Take the terminal owner failure exactly once for control/API callers.
    pub fn take_failure(&mut self) -> Option<InputFailedEvent> {
        self.refresh_failure();
        if self.failure_reported {
            return self.operation_failure.take();
        }
        self.failure_reported = self.failure.is_some();
        self.failure.or_else(|| self.operation_failure.take())
    }
}

impl Drop for InputInjector {
    fn drop(&mut self) {
        // Signal cancellation; native cleanup happens on the owner thread.
        drop(self.owner.take());
    }
}

/// The reference frame a `mouse_move` payload carries for its absolute
/// position (`ref_width`/`ref_height`), as (width, height) in f64 pixels.
///
/// Both fields must be present, integral, and in 1..=[MAX_CARRIED_REFERENCE_DIMENSION];
/// anything else — a missing half, a zero, a float, an absurd panel size —
/// yields None and the position falls back to the legacy stream-space
/// interpretation. Rejecting (rather than clamping) a bogus reference keeps
/// a malformed payload from silently misplacing the pointer.
fn carried_reference(value: &Value) -> Option<(f64, f64)> {
    let width = value.get("ref_width").and_then(Value::as_u64)?;
    let height = value.get("ref_height").and_then(Value::as_u64)?;
    if width == 0
        || height == 0
        || width > MAX_CARRIED_REFERENCE_DIMENSION
        || height > MAX_CARRIED_REFERENCE_DIMENSION
    {
        return None;
    }
    Some((width as f64, height as f64))
}

/// Inject a remote input event (JSON from the viewer) into the host OS.
///
/// Absolute mouse coordinates are read in the frame the payload carries: a
/// `mouse_move` with sane `ref_width`/`ref_height` (both present, both in
/// 1..=[MAX_CARRIED_REFERENCE_DIMENSION]) is mapped FROM that client
/// reference frame into the selected display via
/// [`OutputMapping::reference_to_input`]; a payload without the reference
/// fields keeps the legacy interpretation — coordinates in the host's
/// stream-configuration space, scaled to the native display resolution.
///
/// Relative pointer motion is deliberately NOT carried on this wire: the
/// native input queue has no relative move command (the Linux uinput device
/// registers relative axes for wheels only, and the enigo backends inject
/// absolute positions), and a `mouse_move_relative` type would be silently
/// dropped by every existing host. Viewers accumulate relative motion into
/// absolute-with-reference moves instead.
fn inject_input_with(
    injector: &mut InputInjector,
    value: &Value,
    mapping: &output_mapping::OutputMapping,
) -> InputStatus {
    let Some(kind) = value.get("type").and_then(|v| v.as_str()) else {
        return InputStatus::Ignored;
    };

    let owner = injector
        .owner
        .as_ref()
        .expect("owner initialized before dispatch");
    let enqueue = |command| match owner.send(command) {
        Ok(()) => InputStatus::Accepted,
        Err(status) => status,
    };

    match kind {
        "mouse_move" => {
            let x = value.get("x").and_then(Value::as_f64).unwrap_or(0.0);
            let y = value.get("y").and_then(Value::as_f64).unwrap_or(0.0);
            let expected_generation = value
                .get("frame_generation")
                .or_else(|| value.get("generation"))
                .and_then(Value::as_u64);
            if value
                .get("output_id")
                .or_else(|| value.get("output"))
                .and_then(Value::as_str)
                .is_some_and(|identity| identity != mapping.identity.as_str())
            {
                return InputStatus::StaleGeneration;
            }
            let point = match carried_reference(value) {
                // The client carried its reference frame: map FROM it.
                Some((reference_width, reference_height)) => mapping.reference_to_input(
                    x,
                    y,
                    reference_width,
                    reference_height,
                    expected_generation,
                ),
                // Legacy payload: the position is in stream space.
                None => mapping.stream_to_input(x, y, expected_generation),
            };
            match point {
                Ok(point) if mapping.compositor_geometry => enqueue(InputCommand::MoveOnOutput {
                    output: mapping.identity.as_str().to_owned(),
                    point,
                }),
                Ok(point) => enqueue(InputCommand::Move(
                    point.desktop_x,
                    point.desktop_y,
                    point.width,
                    point.height,
                )),
                Err(output_mapping::MappingError::StaleGeneration) => InputStatus::StaleGeneration,
                Err(_) => InputStatus::Ignored,
            }
        }
        "mouse_button" => {
            let button = value.get("button").and_then(|v| v.as_i64()).unwrap_or(0) as u32;
            let pressed = value
                .get("pressed")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            enqueue(InputCommand::Button(button, pressed))
        }
        "mouse_scroll" => {
            let raw_dx = value.get("dx").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
            let raw_dy = value.get("dy").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
            let dy = resolve_scroll_dy(raw_dy, injector.reverse_scroll);
            enqueue(InputCommand::Scroll(raw_dx, dy))
        }
        "key" => {
            let code = value.get("code").and_then(|v| v.as_i64()).unwrap_or(0) as u32;
            let pressed = value
                .get("pressed")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            enqueue(InputCommand::Key(code, pressed))
        }
        "text" => {
            if let Some(text) = value.get("text").and_then(|v| v.as_str()) {
                if validate_text(text) {
                    match owner.send_text(text.to_owned(), false) {
                        Ok(()) => InputStatus::Accepted,
                        Err(status) => status,
                    }
                } else {
                    warn!("rejected invalid or oversized text input");
                    InputStatus::Ignored
                }
            } else {
                InputStatus::Ignored
            }
        }
        "paste_text" => {
            if let Some(text) = value.get("text").and_then(|v| v.as_str()) {
                if validate_text(text) {
                    match owner.send_text(text.to_owned(), true) {
                        Ok(()) => InputStatus::Accepted,
                        Err(status) => status,
                    }
                } else {
                    warn!("rejected invalid or oversized paste input");
                    InputStatus::Ignored
                }
            } else {
                InputStatus::Ignored
            }
        }
        other => {
            warn!("unsupported input type: {other}");
            InputStatus::Ignored
        }
    }
}

fn navigation_key_code(key: &str) -> Option<u32> {
    match key {
        "up" => Some(38),
        "down" => Some(40),
        "left" => Some(37),
        "right" => Some(39),
        "enter" => Some(13),
        "escape" => Some(27),
        "tab" => Some(9),
        "backspace" => Some(8),
        _ => None,
    }
}

#[cfg(any(target_os = "macos", target_os = "windows"))]
use enigo_platform as platform;

#[cfg(any(target_os = "macos", target_os = "windows", target_os = "linux"))]
mod enigo_platform;

#[cfg(target_os = "linux")]
#[path = "input_injection/linux.rs"]
mod platform;

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
mod platform {
    pub(super) struct InputInjector;
    impl super::InputBackend for InputInjector {
        fn move_mouse(&mut self, _x: i32, _y: i32, _w: u32, _h: u32) -> std::io::Result<()> {
            Ok(())
        }
        fn button(&mut self, _button: u32, _pressed: bool) -> std::io::Result<()> {
            Ok(())
        }
        fn scroll(&mut self, _dx: i32, _dy: i32) -> std::io::Result<()> {
            Ok(())
        }
        fn key(&mut self, _code: u32, _pressed: bool) -> std::io::Result<()> {
            Ok(())
        }
        fn key_click(&mut self, _code: u32) -> std::io::Result<()> {
            Err(std::io::Error::new(
                std::io::ErrorKind::Unsupported,
                "remote navigation is unavailable",
            ))
        }
        fn text(&mut self, _text: &str) -> std::io::Result<()> {
            Ok(())
        }
        fn paste_text(&mut self, _text: &str) -> std::io::Result<()> {
            Ok(())
        }
    }
    impl InputInjector {
        pub(super) fn new() -> std::io::Result<Self> {
            Ok(Self)
        }
        pub(super) fn remote_navigation_available() -> bool {
            false
        }
    }
}

#[cfg(test)]
mod tests;
