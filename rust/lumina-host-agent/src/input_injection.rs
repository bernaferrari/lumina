use serde_json::Value;
use std::sync::mpsc::{sync_channel, SyncSender, TrySendError};
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc,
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

/// Owns the native input handle for one viewer session.
///
/// The control loop owns only a bounded sender. Native handles are created,
/// used and released on a dedicated worker thread, even if Tokio moves the
/// controlling task between threads.
pub struct InputInjector {
    owner: Option<NativeOwner>,
    reverse_scroll: bool,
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
    thread: Option<JoinHandle<()>>,
}

impl NativeOwner {
    fn start() -> Option<Self> {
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
    ) -> Option<Self> {
        let (tx, rx) = sync_channel(capacity);
        let cancelled = Arc::new(AtomicBool::new(false));
        let worker_cancelled = Arc::clone(&cancelled);
        let thread = std::thread::Builder::new()
            .name("lumina-input-owner".into())
            .spawn(move || {
                let mut backend = create();
                while let Ok(command) = rx.recv() {
                    if worker_cancelled.load(Ordering::Acquire) {
                        break;
                    }
                    dispatch(&mut backend, command);
                }
            })
            .map_err(|error| {
                warn!("failed to start input owner thread: {error}");
                error
            })
            .ok()?;
        Some(Self {
            tx,
            cancelled,
            thread: Some(thread),
        })
    }

    fn send(&self, command: InputCommand) {
        if self.cancelled.load(Ordering::Acquire) {
            return;
        }
        if let Err(error) = self.tx.try_send(command) {
            match error {
                TrySendError::Full(_) => {
                    self.cancelled.store(true, Ordering::Release);
                    warn!("input event queue full; disabling input for this session; worker will release held state");
                }
                TrySendError::Disconnected(_) => {
                    self.cancelled.store(true, Ordering::Release);
                    warn!("input owner stopped; disabling input for this session");
                }
            }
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
        }
    }

    pub fn set_reverse_scroll(&mut self, enabled: bool) {
        self.reverse_scroll = enabled;
    }

    /// Inject one remote input event using this session's native handle.
    pub fn inject_input(
        &mut self,
        json: &str,
        stream_width: u32,
        stream_height: u32,
        display_width: u32,
        display_height: u32,
    ) {
        if self.owner.is_none() {
            self.owner = NativeOwner::start();
        }
        if self.owner.is_none() {
            warn!("input event dropped because native owner is unavailable");
            return;
        }
        inject_input_with(
            self,
            json,
            stream_width,
            stream_height,
            display_width,
            display_height,
        );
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
) {
    let Ok(value) = serde_json::from_str::<Value>(json) else {
        warn!("invalid input JSON");
        return;
    };
    let Some(kind) = value.get("type").and_then(|v| v.as_str()) else {
        return;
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
            injector.owner.as_ref().unwrap().send(InputCommand::Move(
                (x as f64 * scale_x).round() as i32,
                (y as f64 * scale_y).round() as i32,
                display_width,
                display_height,
            ));
        }
        "mouse_button" => {
            let button = value.get("button").and_then(|v| v.as_i64()).unwrap_or(0) as u32;
            let pressed = value
                .get("pressed")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            injector
                .owner
                .as_ref()
                .unwrap()
                .send(InputCommand::Button(button, pressed));
        }
        "mouse_scroll" => {
            let raw_dx = value.get("dx").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
            let raw_dy = value.get("dy").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
            let dy = resolve_scroll_dy(raw_dy, injector.reverse_scroll);
            injector
                .owner
                .as_ref()
                .unwrap()
                .send(InputCommand::Scroll(raw_dx, dy));
        }
        "key" => {
            let code = value.get("code").and_then(|v| v.as_i64()).unwrap_or(0) as u32;
            let pressed = value
                .get("pressed")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            injector
                .owner
                .as_ref()
                .unwrap()
                .send(InputCommand::Key(code, pressed));
        }
        "text" => {
            if let Some(text) = value.get("text").and_then(|v| v.as_str()) {
                injector
                    .owner
                    .as_ref()
                    .unwrap()
                    .send(InputCommand::Text(text.to_owned()));
            }
        }
        "paste_text" => {
            if let Some(text) = value.get("text").and_then(|v| v.as_str()) {
                injector
                    .owner
                    .as_ref()
                    .unwrap()
                    .send(InputCommand::Paste(text.to_owned()));
            }
        }
        other => warn!("unsupported input type: {other}"),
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
        held: bool,
        gate: Option<std::sync::mpsc::Receiver<()>>,
    }

    impl FakeBackend {
        fn event(&self, event: &'static str) {
            self.events
                .send((event, std::thread::current().id()))
                .unwrap();
        }

        fn dispatch(&mut self, command: InputCommand) {
            match command {
                InputCommand::Key(_, true) => {
                    self.held = true;
                    self.event("press");
                    if let Some(gate) = self.gate.take() {
                        gate.recv().unwrap();
                    }
                }
                InputCommand::Key(_, false) => {
                    self.held = false;
                    self.event("release");
                }
                _ => self.event("move"),
            }
        }
    }

    impl Drop for FakeBackend {
        fn drop(&mut self) {
            if self.held {
                self.event("release");
            }
            self.event("drop");
        }
    }

    #[test]
    fn input_is_ordered_and_cleaned_up_on_its_owner_thread() {
        let (events, observed) = std::sync::mpsc::channel();
        let owner = NativeOwner::start_with(
            4,
            move || FakeBackend {
                events,
                held: false,
                gate: None,
            },
            FakeBackend::dispatch,
        )
        .unwrap();
        owner.send(InputCommand::Key(17, true));
        owner.send(InputCommand::Key(17, false));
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
    fn disconnect_releases_a_held_key() {
        let (events, observed) = std::sync::mpsc::channel();
        let owner = NativeOwner::start_with(
            4,
            move || FakeBackend {
                events,
                held: false,
                gate: None,
            },
            FakeBackend::dispatch,
        )
        .unwrap();
        owner.send(InputCommand::Key(17, true));
        assert_eq!(
            observed
                .recv_timeout(std::time::Duration::from_secs(2))
                .unwrap()
                .0,
            "press"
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
                held: false,
                gate: Some(gate),
            },
            FakeBackend::dispatch,
        )
        .unwrap();
        owner.send(InputCommand::Key(17, true));
        assert_eq!(
            observed
                .recv_timeout(std::time::Duration::from_secs(2))
                .unwrap()
                .0,
            "press"
        );
        owner.send(InputCommand::Move(1, 1, 10, 10));
        owner.send(InputCommand::Key(17, false)); // queue full: never lose release silently
        assert!(owner.cancelled.load(Ordering::Acquire));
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
        owner.send(InputCommand::Key(18, true)); // permanently disabled until reconnect
    }
}
