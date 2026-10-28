#[test]
fn shared_kotlin_wire_fixtures_reach_the_native_input_owner() {
    let fixtures: Vec<Value> = serde_json::from_str(include_str!(
        "../../../../docs/protocol/fixtures/input-events.json"
    ))
    .unwrap();
    let (events, observed) = std::sync::mpsc::channel();
    let owner = NativeOwner::start_with(16, move || events, |events, command| {
        let event = match command {
            InputCommand::Move(x,y,width,height) => serde_json::json!({"type":"mouse_move", "x":x,"y":y,"ref_width":width,"ref_height":height}),
            InputCommand::Button(button,pressed) => serde_json::json!({"type":"mouse_button", "button":button,"pressed":pressed}),
            InputCommand::Scroll(dx,dy) => serde_json::json!({"type":"mouse_scroll", "dx":dx,"dy":dy}),
            InputCommand::Key(code,pressed) => serde_json::json!({"type":"key", "code":code,"pressed":pressed}),
            InputCommand::Text { text, reply } => {
                if let Some(reply) = reply { reply.send(Ok(())).unwrap(); }
                serde_json::json!({"type":"text", "text":text})
            },
            InputCommand::Paste { text, reply } => {
                if let Some(reply) = reply { reply.send(Ok(())).unwrap(); }
                serde_json::json!({"type":"paste_text", "text":text})
            },
            _ => panic!("Unexpected fixture command"),
        };
        events.send(event).unwrap();
    }).unwrap();
    let mut injector = InputInjector {
        owner: Some(owner),
        session_id: None,
        reverse_scroll: false,
        pending_status: None,
        failure: None,
        failure_reported: false,
        operation_failure: None,
    };
    for fixture in fixtures {
        let wire = &fixture["wire"];
        assert_eq!(
            injector.inject_input(&wire.to_string(), 1920, 1080, 1920, 1080),
            InputStatus::Accepted,
            "{}",
            fixture["name"]
        );
        let actual = observed.recv_timeout(Duration::from_secs(2)).unwrap();
        let mut expected = wire.clone();
        // Physical modifiers arrive as balanced key-down/up events; the
        // redundant client modifier bitmap is not an injected native key.
        expected.as_object_mut().unwrap().remove("mods");
        assert_eq!(actual, expected, "{}", fixture["name"]);
    }
}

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
    assert!(InputStatus::Ready.user_message().is_none());
    assert_eq!(
        InputStatus::QueueOverflow.user_message(),
        Some("Remote input stopped: the host input queue overflowed. Reconnect to resume control.")
    );
    assert_eq!(
        InputStatus::BackendStopped.user_message(),
        Some("Remote input stopped: the native input backend exited. Reconnect to resume control.")
    );
    assert!(InputStatus::QueueOverflow.is_failure());
    assert_eq!(
        InputStatus::TextBackendUnavailable.user_message(),
        Some("Remote text unavailable: the host has no safe Unicode input backend.")
    );
    assert!(!InputStatus::Ignored.is_failure());

    let event = InputFailedEvent {
        reason: InputFailureReason::QueueOverflow,
        recoverable: true,
    };
    assert_eq!(event.code(), "queue_overflow");
    assert_eq!(
        event.wire_message(),
        "input_failed code=queue_overflow recoverable=true message=Remote input stopped: the host input queue overflowed. Reconnect to resume control."
    );
}

#[test]
fn text_validation_accepts_unicode_accents_emoji_and_multiline() {
    for text in ["café", "Olá 👋🏽", "line one\nline two\r\n世界"] {
        assert!(validate_text(text));
    }
}

#[test]
fn text_validation_rejects_unbounded_or_unsafe_input() {
    assert!(!validate_text(""));
    assert!(!validate_text("nul\0byte"));
    assert!(!validate_text(&"x".repeat(MAX_TEXT_BYTES + 1)));
}

#[test]
fn companion_navigation_is_an_exact_allowlist_of_single_keys() {
    for (key, code) in [
        ("up", 38),
        ("down", 40),
        ("left", 37),
        ("right", 39),
        ("enter", 13),
        ("escape", 27),
        ("tab", 9),
        ("backspace", 8),
    ] {
        assert_eq!(navigation_key_code(key), Some(code));
    }
    for key in ["", "ctrl+a", "super+left", "menu", "enter;shutdown"] {
        assert_eq!(navigation_key_code(key), None);
    }
}

#[test]
fn acknowledged_navigation_click_has_one_press_and_one_release() {
    let (events, observed) = std::sync::mpsc::channel();
    let events = Arc::new(events);
    let backend_events = Arc::clone(&events);
    let dispatch_events = Arc::clone(&events);
    let owner = NativeOwner::start_with_result(
        4,
        move || Ok(backend_events),
        move |_events, command| match command {
            InputCommand::KeyClick { code, reply } => {
                dispatch_events.send((code, true)).unwrap();
                dispatch_events.send((code, false)).unwrap();
                let _ = reply.send(Ok(()));
                Ok(())
            }
            _ => Ok(()),
        },
    )
    .unwrap();
    assert_eq!(owner.send_key_click(38), Ok(()));
    assert_eq!(observed.recv().unwrap(), (38, true));
    assert_eq!(observed.recv().unwrap(), (38, false));
}

fn reject_text_backend(_backend: &mut (), command: InputCommand) -> Result<(), InputStatus> {
    match command {
        InputCommand::Text { reply, .. } | InputCommand::Paste { reply, .. } => {
            let result = Err(InputStatus::TextBackendUnavailable);
            if let Some(reply) = reply {
                let _ = reply.send(result);
            }
            result
        }
        _ => Ok(()),
    }
}

#[test]
fn unsupported_text_backend_is_returned_explicitly() {
    let owner = NativeOwner::start_with_result(4, || Ok(()), reject_text_backend).unwrap();
    assert_eq!(
        owner.send_text("café\n👋".into(), false),
        Err(InputStatus::TextBackendUnavailable)
    );
    assert_eq!(owner.status(), None);
    assert_eq!(owner.send(InputCommand::Key(17, true)), Ok(()));
}

#[test]
fn unsupported_text_does_not_disarm_key_input() {
    let owner = NativeOwner::start_with_result(4, || Ok(()), reject_text_backend).unwrap();
    let mut injector = InputInjector {
        owner: Some(owner),
        session_id: None,
        reverse_scroll: false,
        pending_status: None,
        failure: None,
        failure_reported: false,
        operation_failure: None,
    };
    assert_eq!(
        injector.inject_input(
            r#"{"type":"text","text":"café 👋\n世界"}"#,
            100,
            100,
            100,
            100,
        ),
        InputStatus::TextBackendUnavailable
    );
    assert_eq!(injector.state(), InputState::Active);
    assert_eq!(
        injector.take_failure(),
        Some(InputFailedEvent {
            reason: InputFailureReason::TextBackendUnavailable,
            recoverable: true,
        })
    );
    assert_eq!(injector.state(), InputState::Active);
    assert_eq!(
        injector.inject_input(
            r#"{"type":"key","code":65,"pressed":true}"#,
            100,
            100,
            100,
            100,
        ),
        InputStatus::Accepted
    );
}

#[derive(Debug, PartialEq, Eq)]
enum MotionObserved {
    KeyPress,
    Move(i32, i32),
    KeyRelease,
}

struct MotionBackend {
    events: std::sync::mpsc::Sender<MotionObserved>,
    gate: Option<std::sync::mpsc::Receiver<()>>,
}

fn dispatch_motion(backend: &mut MotionBackend, command: InputCommand) {
    match command {
        InputCommand::Key(_, true) => {
            backend.events.send(MotionObserved::KeyPress).unwrap();
            if let Some(gate) = backend.gate.take() {
                gate.recv().unwrap();
                gate.recv().unwrap();
            }
        }
        InputCommand::Move(x, y, _, _) => {
            backend.events.send(MotionObserved::Move(x, y)).unwrap();
        }
        InputCommand::Key(_, false) => {
            backend.events.send(MotionObserved::KeyRelease).unwrap();
        }
        _ => {}
    }
}

#[test]
fn coalesces_only_trailing_motion_and_preserves_key_edges() {
    let (events, observed) = std::sync::mpsc::channel();
    let (resume, gate) = std::sync::mpsc::channel();
    let owner = NativeOwner::start_with(
        8,
        move || MotionBackend {
            events,
            gate: Some(gate),
        },
        dispatch_motion,
    )
    .unwrap();

    owner.send(InputCommand::Key(17, true)).unwrap();
    assert_eq!(
        observed
            .recv_timeout(std::time::Duration::from_secs(2))
            .unwrap(),
        MotionObserved::KeyPress
    );

    owner.send(InputCommand::Move(10, 20, 100, 100)).unwrap();
    owner.send(InputCommand::Move(30, 40, 100, 100)).unwrap();
    assert_eq!(owner.status(), None);
    resume.send(()).unwrap();
    resume.send(()).unwrap();

    assert_eq!(
        observed
            .recv_timeout(std::time::Duration::from_secs(2))
            .unwrap(),
        MotionObserved::Move(30, 40)
    );
    assert!(observed.try_recv().is_err());

    owner.send(InputCommand::Key(17, false)).unwrap();
    assert_eq!(
        observed
            .recv_timeout(std::time::Duration::from_secs(2))
            .unwrap(),
        MotionObserved::KeyRelease
    );
    drop(owner);
}

#[test]
fn input_is_ordered_and_cleaned_up_on_its_owner_thread() {
    let (events, observed) = std::sync::mpsc::channel();
    let owner =
        NativeOwner::start_with(4, move || fake_backend(events), FakeBackend::dispatch).unwrap();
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
    let owner =
        NativeOwner::start_with(4, move || fake_backend(events), FakeBackend::dispatch).unwrap();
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
    assert!(owner.queue.cancelled.load(Ordering::Acquire));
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
fn injector_surfaces_overflow_and_detaches_failed_owner() {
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
    let mut injector = InputInjector {
        owner: Some(owner),
        session_id: None,
        reverse_scroll: false,
        pending_status: None,
        failure: None,
        failure_reported: false,
        operation_failure: None,
    };
    injector
        .owner
        .as_ref()
        .unwrap()
        .send(InputCommand::Key(17, true))
        .unwrap();
    assert_eq!(
        observed.recv_timeout(Duration::from_secs(2)).unwrap().0,
        "press"
    );
    injector
        .owner
        .as_ref()
        .unwrap()
        .send(InputCommand::Move(1, 1, 10, 10))
        .unwrap();
    assert_eq!(
        injector
            .owner
            .as_ref()
            .unwrap()
            .send(InputCommand::Key(17, false)),
        Err(InputStatus::QueueOverflow)
    );
    assert_eq!(
        injector.take_failure(),
        Some(InputFailedEvent {
            reason: InputFailureReason::QueueOverflow,
            recoverable: true,
        })
    );
    assert!(injector.owner.is_none());
    assert_eq!(
        injector.state(),
        InputState::Failed(InputFailedEvent {
            reason: InputFailureReason::QueueOverflow,
            recoverable: true,
        })
    );
    resume.send(()).unwrap();
    assert_eq!(
        observed.recv_timeout(Duration::from_secs(2)).unwrap().0,
        "release"
    );
    assert_eq!(
        observed.recv_timeout(Duration::from_secs(2)).unwrap().0,
        "drop"
    );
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
        session_id: None,
        reverse_scroll: false,
        pending_status: None,
        failure: None,
        failure_reported: false,
        operation_failure: None,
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
    assert_eq!(
        injector.take_failure(),
        Some(InputFailedEvent {
            reason: InputFailureReason::BackendStopped,
            recoverable: true,
        })
    );
    assert_eq!(injector.take_failure(), None);
    assert_eq!(
        injector.state(),
        InputState::Failed(InputFailedEvent {
            reason: InputFailureReason::BackendStopped,
            recoverable: true,
        })
    );
    assert!(injector.release_owner());
    assert_eq!(injector.state(), InputState::Idle);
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

/// Fake platform backend exercising the real worker dispatch path.
/// Release writes fail like a dead device (BrokenPipe); presses either
/// succeed or come back Unsupported (unrepresentable event).
struct FakeDeviceBackend {
    events: std::sync::mpsc::Sender<&'static str>,
    held_keys: Vec<u32>,
    fail_key_releases: bool,
    unsupported_key_codes: Vec<u32>,
}

impl FakeDeviceBackend {
    fn event(&self, event: &'static str) {
        self.events.send(event).unwrap();
    }
}

impl InputBackend for FakeDeviceBackend {
    fn move_on_output(
        &mut self,
        output: &str,
        _point: output_mapping::InputPoint,
    ) -> std::io::Result<()> {
        if output == "stale" {
            Err(std::io::Error::new(
                std::io::ErrorKind::InvalidInput,
                StaleOutputTarget,
            ))
        } else {
            self.event("move");
            Ok(())
        }
    }
    fn cancel_gesture(&mut self) -> std::io::Result<()> {
        if self.fail_key_releases {
            return Err(std::io::Error::new(
                std::io::ErrorKind::BrokenPipe,
                "device write failed",
            ));
        }
        for _ in std::mem::take(&mut self.held_keys) {
            self.event("release");
        }
        Ok(())
    }

    fn move_mouse(&mut self, _x: i32, _y: i32, _w: u32, _h: u32) -> std::io::Result<()> {
        self.event("move");
        Ok(())
    }

    fn button(&mut self, _button: u32, _pressed: bool) -> std::io::Result<()> {
        self.event("button");
        Ok(())
    }

    fn scroll(&mut self, _dx: i32, _dy: i32) -> std::io::Result<()> {
        self.event("scroll");
        Ok(())
    }

    fn key(&mut self, code: u32, pressed: bool) -> std::io::Result<()> {
        if self.unsupported_key_codes.contains(&code) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::Unsupported,
                format!("unmapped key code {code}"),
            ));
        }
        if pressed {
            self.held_keys.push(code);
            self.event("press");
            Ok(())
        } else if self.fail_key_releases {
            // A failed release must leave the key held so the backend's
            // destructor still releases it (mirrors enigo/uinput).
            Err(std::io::Error::new(
                std::io::ErrorKind::BrokenPipe,
                "device write failed",
            ))
        } else {
            self.held_keys.retain(|held| *held != code);
            self.event("release");
            Ok(())
        }
    }

    fn key_click(&mut self, _code: u32) -> std::io::Result<()> {
        Err(std::io::Error::new(
            std::io::ErrorKind::Unsupported,
            "no navigation on this fake",
        ))
    }

    fn text(&mut self, _text: &str) -> std::io::Result<()> {
        Ok(())
    }

    fn paste_text(&mut self, _text: &str) -> std::io::Result<()> {
        Ok(())
    }
}

impl Drop for FakeDeviceBackend {
    fn drop(&mut self) {
        for _ in std::mem::take(&mut self.held_keys) {
            self.event("release");
        }
        self.event("drop");
    }
}

fn dispatch_real(
    backend: &mut FakeDeviceBackend,
    command: InputCommand,
) -> Result<(), InputStatus> {
    // The exact closure NativeOwner::start() installs for platform
    // backends, so these tests exercise the production dispatch path.
    static UNSUPPORTED: AtomicU64 = AtomicU64::new(0);
    dispatch_backend_event(backend, command, &UNSUPPORTED)
}

#[test]
fn event_write_outcome_classifies_droppable_vs_device_errors() {
    let counter = AtomicU64::new(0);
    assert_eq!(event_write_outcome(&counter, Ok(())), Ok(()));
    // Unsupported events are dropped, not fatal, and counted.
    assert_eq!(
        event_write_outcome(
            &counter,
            Err(std::io::Error::new(std::io::ErrorKind::Unsupported, "x"))
        ),
        Ok(())
    );
    assert_eq!(counter.load(Ordering::Relaxed), 1);
    // Device write errors are terminal for the session's input owner.
    assert_eq!(
        event_write_outcome(
            &counter,
            Err(std::io::Error::new(std::io::ErrorKind::BrokenPipe, "dev"))
        ),
        Err(InputStatus::BackendStopped)
    );
    assert_eq!(counter.load(Ordering::Relaxed), 1);
}

#[test]
fn device_write_failure_reports_failure_releases_and_rejects_input() {
    let (events, observed) = std::sync::mpsc::channel();
    let owner = NativeOwner::start_with_result(
        8,
        move || {
            Ok(FakeDeviceBackend {
                events,
                held_keys: Vec::new(),
                fail_key_releases: true,
                unsupported_key_codes: Vec::new(),
            })
        },
        dispatch_real,
    )
    .unwrap();
    let mut injector = InputInjector {
        owner: Some(owner),
        session_id: None,
        reverse_scroll: false,
        pending_status: None,
        failure: None,
        failure_reported: false,
        operation_failure: None,
    };

    // A key press succeeds and is held by the backend.
    assert_eq!(
        injector.inject_input(
            r#"{"type":"key","code":17,"pressed":true}"#,
            100,
            100,
            100,
            100
        ),
        InputStatus::Accepted
    );
    assert_eq!(
        observed.recv_timeout(Duration::from_secs(2)).unwrap(),
        "press"
    );

    // The key release write fails (device error): the worker fails the
    // owner, the backend's destructor releases the still-held key, and
    // the session stops accepting input.
    assert_eq!(
        injector.inject_input(
            r#"{"type":"key","code":17,"pressed":false}"#,
            100,
            100,
            100,
            100
        ),
        InputStatus::Accepted
    );
    // The write failure propagates asynchronously from the worker; wait
    // for the terminal owner failure to surface.
    let mut surfaced = None;
    for _ in 0..250 {
        if let Some(event) = injector.take_failure() {
            surfaced = Some(event);
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    assert_eq!(
        surfaced,
        Some(InputFailedEvent {
            reason: InputFailureReason::BackendStopped,
            recoverable: true,
        })
    );
    assert!(injector.owner.is_none());
    assert_eq!(
        injector.inject_input(
            r#"{"type":"key","code":17,"pressed":true}"#,
            100,
            100,
            100,
            100
        ),
        InputStatus::BackendStopped
    );
    assert_eq!(
        injector.state(),
        InputState::Failed(InputFailedEvent {
            reason: InputFailureReason::BackendStopped,
            recoverable: true,
        })
    );
    // Held input was released through the backend's release path.
    assert_eq!(
        observed.recv_timeout(Duration::from_secs(2)).unwrap(),
        "release"
    );
    assert_eq!(
        observed.recv_timeout(Duration::from_secs(2)).unwrap(),
        "drop"
    );
}

#[test]
fn unsupported_event_is_dropped_without_killing_input() {
    let (events, observed) = std::sync::mpsc::channel();
    let owner = NativeOwner::start_with_result(
        8,
        move || {
            Ok(FakeDeviceBackend {
                events,
                held_keys: Vec::new(),
                fail_key_releases: false,
                unsupported_key_codes: vec![999],
            })
        },
        dispatch_real,
    )
    .unwrap();
    let mut injector = InputInjector {
        owner: Some(owner),
        session_id: None,
        reverse_scroll: false,
        pending_status: None,
        failure: None,
        failure_reported: false,
        operation_failure: None,
    };

    // The backend cannot represent key 999: dropped, counted, logged
    // once — never a session input failure.
    assert_eq!(
        injector.inject_input(
            r#"{"type":"key","code":999,"pressed":true}"#,
            100,
            100,
            100,
            100
        ),
        InputStatus::Accepted
    );
    // A supported key still flows through the same owner.
    assert_eq!(
        injector.inject_input(
            r#"{"type":"key","code":65,"pressed":true}"#,
            100,
            100,
            100,
            100
        ),
        InputStatus::Accepted
    );
    assert_eq!(
        observed.recv_timeout(Duration::from_secs(2)).unwrap(),
        "press"
    );
    assert_eq!(injector.state(), InputState::Active);
    assert_eq!(injector.take_failure(), None);
    assert!(
        observed.try_recv().is_err(),
        "key 999 must not reach the device"
    );

    // Unsupported navigation clicks are dropped too, not fatal.
    assert_eq!(
        injector.inject_remote_navigation_key("up"),
        InputStatus::Ignored
    );
    assert_eq!(injector.state(), InputState::Active);
}

/// The final native coordinates injected for each golden payload: the
/// SAME table the Kotlin serializer-side twin asserts byte-for-byte
/// (shared/ui/src/commonTest/kotlin/com/lumina/ui/viewmodel/session/
/// SessionInputCoordinateContractTest.kt). Stream config is 1920×1080 in
/// every row; carried rows map FROM their reference frame, legacy rows
/// stay in stream space.
#[test]
fn carried_reference_golden_vectors_map_identically_on_both_sides_of_the_wire() {
    // (wire payload, display, expected native Move)
    // Golden fixture row: name, ref dims, stream-space (x, y), carried reference.
    type GoldenVector<'a> = (&'a str, u32, u32, (i32, i32, u32, u32));
    let vectors: &[GoldenVector<'_>] = &[
        // 1920×1080 reference onto 3840×2160
        (
            r#"{"type":"mouse_move","x":960,"y":540,"ref_width":1920,"ref_height":1080}"#,
            3840,
            2160,
            (1920, 1080, 3840, 2160),
        ),
        (
            r#"{"type":"mouse_move","x":480,"y":270,"ref_width":1920,"ref_height":1080}"#,
            3840,
            2160,
            (960, 540, 3840, 2160),
        ),
        (
            r#"{"type":"mouse_move","x":1919,"y":1079,"ref_width":1920,"ref_height":1080}"#,
            3840,
            2160,
            (3838, 2158, 3840, 2160),
        ),
        // 1920×1080 reference onto 1280×720
        (
            r#"{"type":"mouse_move","x":960,"y":540,"ref_width":1920,"ref_height":1080}"#,
            1280,
            720,
            (640, 360, 1280, 720),
        ),
        (
            r#"{"type":"mouse_move","x":480,"y":270,"ref_width":1920,"ref_height":1080}"#,
            1280,
            720,
            (320, 180, 1280, 720),
        ),
        (
            r#"{"type":"mouse_move","x":1919,"y":1079,"ref_width":1920,"ref_height":1080}"#,
            1280,
            720,
            (1279, 719, 1280, 720),
        ),
        // 2560×1440 reference onto 2560×1440 (identity; legacy stream
        // space would place these at 1707/853/…)
        (
            r#"{"type":"mouse_move","x":1280,"y":720,"ref_width":2560,"ref_height":1440}"#,
            2560,
            1440,
            (1280, 720, 2560, 1440),
        ),
        (
            r#"{"type":"mouse_move","x":640,"y":360,"ref_width":2560,"ref_height":1440}"#,
            2560,
            1440,
            (640, 360, 2560, 1440),
        ),
        (
            r#"{"type":"mouse_move","x":2559,"y":1439,"ref_width":2560,"ref_height":1440}"#,
            2560,
            1440,
            (2559, 1439, 2560, 1440),
        ),
        // The reviewer's misalignment repro: display-sized 3840×2160
        // reference against a 1920×1080 stream config. Legacy read the
        // x=1920 position in stream space (far-right clamp) and dropped
        // x=2880 as outside the 1920-wide content rect.
        (
            r#"{"type":"mouse_move","x":1920,"y":540,"ref_width":3840,"ref_height":2160}"#,
            3840,
            2160,
            (1920, 540, 3840, 2160),
        ),
        (
            r#"{"type":"mouse_move","x":2880,"y":540,"ref_width":3840,"ref_height":2160}"#,
            3840,
            2160,
            (2880, 540, 3840, 2160),
        ),
        // Legacy payloads (no reference fields) keep the exact
        // stream-space interpretation.
        (
            r#"{"type":"mouse_move","x":960,"y":540}"#,
            3840,
            2160,
            (1920, 1080, 3840, 2160),
        ),
        (
            r#"{"type":"mouse_move","x":1919,"y":1079}"#,
            3840,
            2160,
            (3838, 2158, 3840, 2160),
        ),
    ];

    let (events, observed) = std::sync::mpsc::channel();
    let owner = NativeOwner::start_with(
        16,
        move || events,
        |events, command| {
            if let InputCommand::Move(x, y, width, height) = command {
                events.send((x, y, width, height)).unwrap();
            }
        },
    )
    .unwrap();
    let mut injector = InputInjector {
        owner: Some(owner),
        session_id: None,
        reverse_scroll: false,
        pending_status: None,
        failure: None,
        failure_reported: false,
        operation_failure: None,
    };

    for (payload, display_width, display_height, expected) in vectors {
        let status = injector.inject_input(payload, 1920, 1080, *display_width, *display_height);
        assert_eq!(status, InputStatus::Accepted, "payload: {payload}");
        let injected = observed
            .recv_timeout(Duration::from_secs(2))
            .unwrap_or_else(|_| panic!("no native move for payload: {payload}"));
        assert_eq!(injected, *expected, "payload: {payload}");
    }
}

/// A legacy position outside the stream's content rectangle is ignored
/// (the reviewer's x=2880 against a 1920-wide stream config), while the
/// same position in a carried 3840-wide reference lands exactly where the
/// client pointed.
#[test]
fn legacy_positions_outside_the_stream_content_are_ignored() {
    let (events, observed) = std::sync::mpsc::channel();
    let owner = NativeOwner::start_with(
        4,
        move || events,
        |events, command| {
            if let InputCommand::Move(x, y, width, height) = command {
                events.send((x, y, width, height)).unwrap();
            }
        },
    )
    .unwrap();
    let mut injector = InputInjector {
        owner: Some(owner),
        session_id: None,
        reverse_scroll: false,
        pending_status: None,
        failure: None,
        failure_reported: false,
        operation_failure: None,
    };

    assert_eq!(
        injector.inject_input(
            r#"{"type":"mouse_move","x":2880,"y":540}"#,
            1920,
            1080,
            3840,
            2160
        ),
        InputStatus::Ignored,
        "2880 is outside the 1920-wide legacy content rect"
    );
    assert!(observed.try_recv().is_err(), "nothing reaches the device");
}

#[test]
fn malformed_carried_references_fall_back_to_the_stream_space_interpretation() {
    let fallbacks = [
        // Missing half of the pair.
        r#"{"type":"mouse_move","x":960,"y":540,"ref_width":1920}"#,
        // Zero and oversized dimensions.
        r#"{"type":"mouse_move","x":960,"y":540,"ref_width":0,"ref_height":1080}"#,
        r#"{"type":"mouse_move","x":960,"y":540,"ref_width":1920,"ref_height":999999}"#,
        // Non-integral dimensions.
        r#"{"type":"mouse_move","x":960,"y":540,"ref_width":1920.5,"ref_height":1080}"#,
        // Negative dimensions parse as i64, not u64.
        r#"{"type":"mouse_move","x":960,"y":540,"ref_width":-1920,"ref_height":1080}"#,
    ];

    let (events, observed) = std::sync::mpsc::channel();
    let owner = NativeOwner::start_with(
        4,
        move || events,
        |events, command| {
            if let InputCommand::Move(x, y, width, height) = command {
                events.send((x, y, width, height)).unwrap();
            }
        },
    )
    .unwrap();
    let mut injector = InputInjector {
        owner: Some(owner),
        session_id: None,
        reverse_scroll: false,
        pending_status: None,
        failure: None,
        failure_reported: false,
        operation_failure: None,
    };

    for payload in fallbacks {
        let status = injector.inject_input(payload, 1920, 1080, 3840, 2160);
        assert_eq!(status, InputStatus::Accepted, "payload: {payload}");
        let injected = observed
            .recv_timeout(Duration::from_secs(2))
            .unwrap_or_else(|_| panic!("no native move for payload: {payload}"));
        // Every malformed reference degrades to the legacy mapping of
        // (960, 540) in 1920×1080 stream space onto the 3840×2160 display.
        assert_eq!(injected, (1920, 1080, 3840, 2160), "payload: {payload}");
    }
}

#[test]
fn stale_output_releases_held_state_and_owner_resumes_after_fresh_motion() {
    let (events, received) = std::sync::mpsc::channel();
    let owner = NativeOwner::start_with_result(
        16,
        move || {
            Ok(FakeDeviceBackend {
                events,
                held_keys: Vec::new(),
                fail_key_releases: false,
                unsupported_key_codes: Vec::new(),
            })
        },
        dispatch_real,
    )
    .unwrap();
    owner.send(InputCommand::Key(16, true)).unwrap();
    assert_eq!(
        received.recv_timeout(Duration::from_secs(1)).unwrap(),
        "press"
    );
    let point = output_mapping::InputPoint {
        x: 2,
        y: 3,
        width: 100,
        height: 100,
        desktop_x: 2,
        desktop_y: 3,
    };
    owner
        .send(InputCommand::MoveOnOutput {
            output: "stale".into(),
            point,
        })
        .unwrap();
    assert_eq!(
        received.recv_timeout(Duration::from_secs(1)).unwrap(),
        "release"
    );
    // An acknowledged non-pointer operation fences cancellation before the fresh gesture.
    assert_eq!(owner.send_key_click(1), Err(InputStatus::Ignored));
    assert_eq!(owner.status(), None);
    owner.send(InputCommand::Button(0, true)).unwrap();
    owner.send(InputCommand::Move(8, 9, 100, 100)).unwrap();
    owner.send(InputCommand::Button(0, true)).unwrap();
    assert_eq!(
        received.recv_timeout(Duration::from_secs(1)).unwrap(),
        "move"
    );
    assert_eq!(
        received.recv_timeout(Duration::from_secs(1)).unwrap(),
        "button"
    );
    assert!(received.try_recv().is_err());
}

#[test]
fn stale_output_discards_queued_clicks_scroll_and_modifier_edges() {
    let (events, received) = std::sync::mpsc::channel();
    let (entered, entering) = std::sync::mpsc::channel();
    let (release, blocked) = std::sync::mpsc::channel();
    // Dispatch closures are Fn, so contain the receiver in a mutex.
    let blocked = Mutex::new(blocked);
    let owner = NativeOwner::start_with_result(
        16,
        move || {
            Ok(FakeDeviceBackend {
                events,
                held_keys: Vec::new(),
                fail_key_releases: false,
                unsupported_key_codes: Vec::new(),
            })
        },
        move |backend, command| {
            if matches!(&command, InputCommand::MoveOnOutput { output, .. } if output == "stale") {
                entered.send(()).unwrap();
                blocked
                    .lock()
                    .unwrap()
                    .recv_timeout(Duration::from_secs(1))
                    .unwrap();
            }
            dispatch_real(backend, command)
        },
    )
    .unwrap();
    owner.send(InputCommand::Key(16, true)).unwrap();
    assert_eq!(
        received.recv_timeout(Duration::from_secs(1)).unwrap(),
        "press"
    );
    let point = output_mapping::InputPoint {
        x: 2,
        y: 3,
        width: 100,
        height: 100,
        desktop_x: 2,
        desktop_y: 3,
    };
    owner
        .send(InputCommand::MoveOnOutput {
            output: "stale".into(),
            point,
        })
        .unwrap();
    entering.recv_timeout(Duration::from_secs(1)).unwrap();
    owner.send(InputCommand::Button(0, true)).unwrap();
    owner.send(InputCommand::Scroll(0, 1)).unwrap();
    owner.send(InputCommand::Key(17, true)).unwrap();
    owner.send(InputCommand::Button(0, false)).unwrap();
    release.send(()).unwrap();
    assert_eq!(
        received.recv_timeout(Duration::from_secs(1)).unwrap(),
        "release"
    );
    assert_eq!(owner.send_key_click(1), Err(InputStatus::Ignored));
    assert!(
        received.try_recv().is_err(),
        "stale gesture edges must not reach native input"
    );
    assert_eq!(owner.status(), None);
}

#[test]
fn stale_geometry_is_terminal_if_releasing_held_state_fails() {
    let (events, _received) = std::sync::mpsc::channel();
    let mut backend = FakeDeviceBackend {
        events,
        held_keys: vec![16],
        fail_key_releases: true,
        unsupported_key_codes: Vec::new(),
    };
    let point = output_mapping::InputPoint {
        x: 2,
        y: 3,
        width: 100,
        height: 100,
        desktop_x: 2,
        desktop_y: 3,
    };
    assert_eq!(
        dispatch_real(
            &mut backend,
            InputCommand::MoveOnOutput {
                output: "stale".into(),
                point
            }
        ),
        Err(InputStatus::BackendStopped)
    );
    assert_eq!(
        backend.held_keys,
        vec![16],
        "failed releases stay tracked for Drop"
    );
}

#[test]
fn desktop_absolute_target_uses_whole_desktop_extent_and_negative_origin() {
    let bounds = (-1920, -200, 4480, 1640);
    assert_eq!(
        desktop_absolute_target(-960, 340, bounds).unwrap(),
        (960, 540, 4480, 1640)
    );
    assert_eq!(
        desktop_absolute_target(1280, 520, bounds).unwrap(),
        (3200, 720, 4480, 1640)
    );
    assert!(desktop_absolute_target(-1921, 340, bounds).is_err());
    assert!(desktop_absolute_target(2560, 520, bounds).is_err());
}
