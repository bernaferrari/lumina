use serde_json::Value;
use std::sync::mpsc::{sync_channel, SyncSender, TrySendError};
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, Mutex,
};
use std::thread::JoinHandle;
use tracing::warn;

#[cfg(target_os = "linux")]
mod uinput;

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

/// Result/status contract for the per-session native input owner.
///
/// Failure states are terminal for the current owner. Callers should surface
/// [`InputStatus::user_message`] to the viewer and reconnect/recreate the
/// session to recover. A terminal owner is never silently restarted because
/// doing so could leave an input edge in an unknown state.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum InputStatus {
    Accepted,
    Ignored,
    QueueOverflow,
    BackendStopped,
    BackendUnavailable,
}

impl InputStatus {
    pub const fn is_failure(self) -> bool {
        matches!(
            self,
            Self::QueueOverflow | Self::BackendStopped | Self::BackendUnavailable
        )
    }

    /// Stable, user-visible text for the host-to-viewer status event.
    pub const fn user_message(self) -> Option<&'static str> {
        match self {
            Self::QueueOverflow => Some(
                "Remote input stopped: the host input queue overflowed. Reconnect to resume control.",
            ),
            Self::BackendStopped => Some(
                "Remote input stopped: the native input backend exited. Reconnect to resume control.",
            ),
            Self::BackendUnavailable => Some(
                "Remote input unavailable: the host could not start its native input owner.",
            ),
            Self::Accepted | Self::Ignored => None,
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
    reverse_scroll: bool,
    pending_status: Option<InputStatus>,
    reported_status: Option<InputStatus>,
}

enum InputCommand {
    Move(i32, i32, u32, u32),
    Button(u32, bool),
    Scroll(i32, i32),
    Key(u32, bool),
    Text(String),
    Paste(String),
}

struct NativeOwner {
    tx: SyncSender<InputCommand>,
    cancelled: Arc<AtomicBool>,
    failure: Arc<Mutex<Option<InputStatus>>>,
    thread: Option<JoinHandle<()>>,
}

impl NativeOwner {
    fn start() -> Result<Self, InputStatus> {
        Self::start_with(
            256,
            platform::InputInjector::new,
            |backend, command| match command {
                InputCommand::Move(x, y, w, h) => backend.move_mouse(x, y, w, h),
                InputCommand::Button(button, pressed) => backend.button(button, pressed),
                InputCommand::Scroll(dx, dy) => backend.scroll(dx, dy),
                InputCommand::Key(code, pressed) => backend.key(code, pressed),
                InputCommand::Text(text) => backend.text(&text),
                InputCommand::Paste(text) => backend.paste_text(&text),
            },
        )
    }

    fn start_with<B: 'static>(
        capacity: usize,
        create: impl FnOnce() -> B + Send + 'static,
        dispatch: fn(&mut B, InputCommand),
    ) -> Result<Self, InputStatus> {
        let (tx, rx) = sync_channel(capacity);
        let cancelled = Arc::new(AtomicBool::new(false));
        let worker_cancelled = Arc::clone(&cancelled);
        let failure = Arc::new(Mutex::new(None));
        let worker_failure = Arc::clone(&failure);
        let thread = std::thread::Builder::new()
            .name("lumina-input-owner".into())
            .spawn(move || {
                let mut backend = create();
                while let Ok(command) = rx.recv() {
                    if worker_cancelled.load(Ordering::Acquire) {
                        break;
                    }
                    if std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                        dispatch(&mut backend, command);
                    }))
                    .is_err()
                    {
                        record_failure(&worker_failure, InputStatus::BackendStopped);
                        worker_cancelled.store(true, Ordering::Release);
                        warn!("native input backend stopped while dispatching an event");
                        break;
                    }
                }
            })
            .map_err(|error| {
                warn!("failed to start input owner thread: {error}");
                error
            })
            .map_err(|_| InputStatus::BackendUnavailable)?;
        Ok(Self {
            tx,
            cancelled,
            failure,
            thread: Some(thread),
        })
    }

    fn send(&self, command: InputCommand) -> Result<(), InputStatus> {
        if self.cancelled.load(Ordering::Acquire) {
            return Err(self.status().unwrap_or(InputStatus::BackendStopped));
        }
        if let Err(error) = self.tx.try_send(command) {
            let status = match error {
                TrySendError::Full(_) => InputStatus::QueueOverflow,
                TrySendError::Disconnected(_) => InputStatus::BackendStopped,
            };
            record_failure(&self.failure, status);
            self.cancelled.store(true, Ordering::Release);
            match status {
                InputStatus::QueueOverflow => warn!(
                    "input event queue full; disabling input for this session; worker will release held state"
                ),
                InputStatus::BackendStopped => {
                    warn!("input owner stopped; disabling input for this session")
                }
                InputStatus::Accepted | InputStatus::Ignored | InputStatus::BackendUnavailable => {}
            }
            return Err(status);
        }
        Ok(())
    }

    fn status(&self) -> Option<InputStatus> {
        self.failure.lock().ok().and_then(|failure| *failure)
    }
}

fn record_failure(failure: &Mutex<Option<InputStatus>>, status: InputStatus) {
    if let Ok(mut failure) = failure.lock() {
        if failure.is_none() {
            *failure = Some(status);
        }
    }
}

impl Drop for NativeOwner {
    fn drop(&mut self) {
        self.cancelled.store(true, Ordering::Release);
        // Dropping the sender wakes recv; the worker drops its backend, whose
        // Drop implementation releases any native state it owns. Never join:
        // a stalled native call must not block the Tokio session task.
        self.thread.take();
    }
}

impl InputInjector {
    pub fn new() -> Self {
        Self {
            owner: None,
            reverse_scroll: false,
            pending_status: None,
            reported_status: None,
        }
    }

    pub fn set_reverse_scroll(&mut self, enabled: bool) {
        self.reverse_scroll = enabled;
    }

    /// Drop the native owner without creating a replacement. This is used
    /// when host authorization is revoked or a control lease expires; the
    /// owner's destructor remains responsible for releasing held state.
    pub fn release_owner(&mut self) -> bool {
        let released = self.owner.take().is_some();
        if released {
            self.pending_status = None;
            self.reported_status = None;
        }
        released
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
        if self.owner.is_none() {
            match NativeOwner::start() {
                Ok(owner) => self.owner = Some(owner),
                Err(status) => {
                    warn!("input event dropped because native owner is unavailable");
                    self.pending_status = Some(status);
                    return status;
                }
            }
        }
        inject_input_with(
            self,
            json,
            stream_width,
            stream_height,
            display_width,
            display_height,
        )
    }

    /// Take the next terminal owner failure exactly once.
    pub fn take_status(&mut self) -> Option<InputStatus> {
        let status = self
            .pending_status
            .take()
            .or_else(|| self.owner.as_ref().and_then(NativeOwner::status))?;
        if !status.is_failure() || self.reported_status == Some(status) {
            return None;
        }
        self.reported_status = Some(status);
        Some(status)
    }
}

impl Drop for InputInjector {
    fn drop(&mut self) {
        // Signal cancellation; native cleanup happens on the owner thread.
        drop(self.owner.take());
    }
}

/// Inject a remote input event (JSON from the viewer) into the host OS.
/// Coordinates are in stream space and scaled to native display resolution.
fn inject_input_with(
    injector: &mut InputInjector,
    json: &str,
    stream_width: u32,
    stream_height: u32,
    display_width: u32,
    display_height: u32,
) -> InputStatus {
    let Ok(value) = serde_json::from_str::<Value>(json) else {
        warn!("invalid input JSON");
        return InputStatus::Ignored;
    };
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

    let scale_x = if stream_width > 0 {
        display_width as f64 / stream_width as f64
    } else {
        1.0
    };
    let scale_y = if stream_height > 0 {
        display_height as f64 / stream_height as f64
    } else {
        1.0
    };

    match kind {
        "mouse_move" => {
            let x = value.get("x").and_then(|v| v.as_i64()).unwrap_or(0);
            let y = value.get("y").and_then(|v| v.as_i64()).unwrap_or(0);
            enqueue(InputCommand::Move(
                (x as f64 * scale_x).round() as i32,
                (y as f64 * scale_y).round() as i32,
                display_width,
                display_height,
            ))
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
                enqueue(InputCommand::Text(text.to_owned()))
            } else {
                InputStatus::Ignored
            }
        }
        "paste_text" => {
            if let Some(text) = value.get("text").and_then(|v| v.as_str()) {
                enqueue(InputCommand::Paste(text.to_owned()))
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
    impl InputInjector {
        pub(super) fn new() -> Self {
            Self
        }
        pub(super) fn move_mouse(&mut self, _x: i32, _y: i32, _w: u32, _h: u32) {}
        pub(super) fn button(&mut self, _button: u32, _pressed: bool) {}
        pub(super) fn scroll(&mut self, _dx: i32, _dy: i32) {}
        pub(super) fn key(&mut self, _code: u32, _pressed: bool) {}
        pub(super) fn text(&mut self, _text: &str) {}
        pub(super) fn paste_text(&mut self, _text: &str) {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scroll_dy_is_negated_when_reversed() {
        assert_eq!(resolve_scroll_dy(3, false), 3);
        assert_eq!(resolve_scroll_dy(3, true), -3);
        assert_eq!(resolve_scroll_dy(0, true), 0);
        // -i32::MIN overflows; saturating_neg clamps to i32::MAX (no panic).
        assert_eq!(resolve_scroll_dy(i32::MIN, true), i32::MAX);
    }

    struct FakeBackend {
        events: std::sync::mpsc::Sender<(&'static str, std::thread::ThreadId)>,
        held_keys: Vec<u32>,
        held_buttons: Vec<u32>,
        gate: Option<std::sync::mpsc::Receiver<()>>,
        panic_on_key_press: bool,
    }

    impl FakeBackend {
        fn event(&self, event: &'static str) {
            self.events
                .send((event, std::thread::current().id()))
                .unwrap();
        }

        fn dispatch(&mut self, command: InputCommand) {
            match command {
                InputCommand::Key(code, true) => {
                    self.held_keys.push(code);
                    self.event("press");
                    if self.panic_on_key_press {
                        panic!("fake native input backend died");
                    }
                    if let Some(gate) = self.gate.take() {
                        gate.recv().unwrap();
                    }
                }
                InputCommand::Key(code, false) => {
                    self.held_keys.retain(|held| *held != code);
                    self.event("release");
                }
                InputCommand::Button(button, true) => {
                    self.held_buttons.push(button);
                    self.event("button_press");
                }
                InputCommand::Button(button, false) => {
                    self.held_buttons.retain(|held| *held != button);
                    self.event("button_release");
                }
                _ => self.event("move"),
            }
        }
    }

    impl Drop for FakeBackend {
        fn drop(&mut self) {
            for _ in std::mem::take(&mut self.held_keys) {
                self.event("release");
            }
            for _ in std::mem::take(&mut self.held_buttons) {
                self.event("button_release");
            }
            self.event("drop");
        }
    }

    fn fake_backend(
        events: std::sync::mpsc::Sender<(&'static str, std::thread::ThreadId)>,
    ) -> FakeBackend {
        FakeBackend {
            events,
            held_keys: Vec::new(),
            held_buttons: Vec::new(),
            gate: None,
            panic_on_key_press: false,
        }
    }

    #[test]
    fn failure_statuses_have_stable_user_visible_messages() {
        assert!(InputStatus::Accepted.user_message().is_none());
        assert_eq!(
            InputStatus::QueueOverflow.user_message(),
            Some(
                "Remote input stopped: the host input queue overflowed. Reconnect to resume control."
            )
        );
        assert_eq!(
            InputStatus::BackendStopped.user_message(),
            Some(
                "Remote input stopped: the native input backend exited. Reconnect to resume control."
            )
        );
        assert!(InputStatus::QueueOverflow.is_failure());
        assert!(!InputStatus::Ignored.is_failure());
    }

    #[test]
    fn input_is_ordered_and_cleaned_up_on_its_owner_thread() {
        let (events, observed) = std::sync::mpsc::channel();
        let owner = NativeOwner::start_with(4, move || fake_backend(events), FakeBackend::dispatch)
            .unwrap();
        owner.send(InputCommand::Key(17, true)).unwrap();
        owner.send(InputCommand::Key(17, false)).unwrap();
        let press = observed
            .recv_timeout(std::time::Duration::from_secs(2))
            .unwrap();
        let release = observed
            .recv_timeout(std::time::Duration::from_secs(2))
            .unwrap();
        assert_eq!(press.0, "press");
        assert_eq!(release.0, "release");
        assert_eq!(press.1, release.1);
        assert_ne!(press.1, std::thread::current().id());
        drop(owner);
        let cleanup = observed
            .recv_timeout(std::time::Duration::from_secs(2))
            .unwrap();
        assert_eq!(cleanup, ("drop", press.1));
    }

    #[test]
    fn disconnect_releases_held_keys_and_buttons() {
        let (events, observed) = std::sync::mpsc::channel();
        let owner = NativeOwner::start_with(4, move || fake_backend(events), FakeBackend::dispatch)
            .unwrap();
        owner.send(InputCommand::Key(17, true)).unwrap();
        assert_eq!(
            observed
                .recv_timeout(std::time::Duration::from_secs(2))
                .unwrap()
                .0,
            "press"
        );
        owner.send(InputCommand::Button(0, true)).unwrap();
        assert_eq!(
            observed
                .recv_timeout(std::time::Duration::from_secs(2))
                .unwrap()
                .0,
            "button_press"
        );
        drop(owner);
        assert_eq!(
            observed
                .recv_timeout(std::time::Duration::from_secs(2))
                .unwrap()
                .0,
            "release"
        );
        assert_eq!(
            observed
                .recv_timeout(std::time::Duration::from_secs(2))
                .unwrap()
                .0,
            "button_release"
        );
        assert_eq!(
            observed
                .recv_timeout(std::time::Duration::from_secs(2))
                .unwrap()
                .0,
            "drop"
        );
    }

    #[test]
    fn overflow_cancels_pending_events_and_releases_held_input() {
        let (events, observed) = std::sync::mpsc::channel();
        let (resume, gate) = std::sync::mpsc::channel();
        let owner = NativeOwner::start_with(
            1,
            move || FakeBackend {
                events,
                held_keys: Vec::new(),
                held_buttons: Vec::new(),
                gate: Some(gate),
                panic_on_key_press: false,
            },
            FakeBackend::dispatch,
        )
        .unwrap();
        owner.send(InputCommand::Key(17, true)).unwrap();
        assert_eq!(
            observed
                .recv_timeout(std::time::Duration::from_secs(2))
                .unwrap()
                .0,
            "press"
        );
        owner.send(InputCommand::Move(1, 1, 10, 10)).unwrap();
        assert_eq!(
            owner.send(InputCommand::Key(17, false)),
            Err(InputStatus::QueueOverflow)
        );
        assert!(owner.cancelled.load(Ordering::Acquire));
        assert_eq!(owner.status(), Some(InputStatus::QueueOverflow));
        resume.send(()).unwrap();
        assert_eq!(
            observed
                .recv_timeout(std::time::Duration::from_secs(2))
                .unwrap()
                .0,
            "release"
        );
        assert_eq!(
            observed
                .recv_timeout(std::time::Duration::from_secs(2))
                .unwrap()
                .0,
            "drop"
        );
        assert!(observed.try_recv().is_err()); // the pending movement was discarded
        assert_eq!(
            owner.send(InputCommand::Key(18, true)),
            Err(InputStatus::QueueOverflow)
        ); // permanently disabled until reconnect
    }

    #[test]
    fn backend_panic_reports_death_and_releases_held_key() {
        let (events, observed) = std::sync::mpsc::channel();
        let owner = NativeOwner::start_with(
            4,
            move || FakeBackend {
                events,
                held_keys: Vec::new(),
                held_buttons: Vec::new(),
                gate: None,
                panic_on_key_press: true,
            },
            FakeBackend::dispatch,
        )
        .unwrap();
        let mut injector = InputInjector {
            owner: Some(owner),
            reverse_scroll: false,
            pending_status: None,
            reported_status: None,
        };
        injector
            .owner
            .as_ref()
            .unwrap()
            .send(InputCommand::Key(17, true))
            .unwrap();
        assert_eq!(
            observed
                .recv_timeout(std::time::Duration::from_secs(2))
                .unwrap()
                .0,
            "press"
        );
        assert_eq!(
            observed
                .recv_timeout(std::time::Duration::from_secs(2))
                .unwrap()
                .0,
            "release"
        );
        assert_eq!(
            injector
                .owner
                .as_ref()
                .unwrap()
                .send(InputCommand::Move(1, 1, 10, 10)),
            Err(InputStatus::BackendStopped)
        );
        assert_eq!(injector.take_status(), Some(InputStatus::BackendStopped));
        assert_eq!(injector.take_status(), None);
        assert_eq!(
            observed
                .recv_timeout(std::time::Duration::from_secs(2))
                .unwrap()
                .0,
            "drop"
        );
    }

    #[test]
    fn releasing_an_empty_injector_is_a_noop() {
        let mut injector = InputInjector::new();
        assert!(!injector.release_owner());
        assert!(!injector.release_owner());
    }
}
