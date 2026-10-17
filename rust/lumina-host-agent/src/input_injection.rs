use serde_json::Value;
use std::collections::VecDeque;
use std::sync::{
    atomic::{AtomicBool, AtomicU64, Ordering},
    mpsc::{sync_channel, SyncSender},
    Arc, Condvar, Mutex,
};
use std::thread::JoinHandle;
use std::time::Duration;
use tracing::warn;

use crate::output_mapping;

#[cfg(unix)]
mod hyprland_pointer;
#[cfg(test)]
mod ownership_cleanup_tests;
#[cfg(feature = "e2e-test-hooks")]
mod recording;
#[cfg(target_os = "linux")]
mod uinput;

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

/// Registered before a worker starts; retained until native cleanup completes.
#[derive(Clone)]
pub(crate) struct InputCleanup {
    queue: Arc<InputQueue>,
    done: Arc<AtomicBool>,
}
impl std::fmt::Debug for InputCleanup {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("InputCleanup")
            .field("done", &self.is_done())
            .finish()
    }
}
impl InputCleanup {
    pub(crate) fn is_done(&self) -> bool {
        self.done.load(Ordering::Acquire)
    }
    pub(crate) fn retire(&self) {
        self.queue.close();
    }
}

struct NativeOwner {
    queue: Arc<InputQueue>,
    thread: Option<JoinHandle<()>>,
}

struct InputQueue {
    capacity: usize,
    state: Mutex<QueueState>,
    wake: Condvar,
    cancelled: Arc<AtomicBool>,
    failure: Arc<Mutex<Option<InputStatus>>>,
}

struct QueueState {
    commands: VecDeque<InputCommand>,
    closed: bool,
}

struct Startup {
    result: Mutex<Option<Result<(), InputStatus>>>,
    wake: Condvar,
}

impl InputQueue {
    fn new(
        capacity: usize,
        cancelled: Arc<AtomicBool>,
        failure: Arc<Mutex<Option<InputStatus>>>,
    ) -> Self {
        Self {
            capacity: capacity.max(1),
            state: Mutex::new(QueueState {
                commands: VecDeque::new(),
                closed: false,
            }),
            wake: Condvar::new(),
            cancelled,
            failure,
        }
    }

    fn send(&self, command: InputCommand) -> Result<(), InputStatus> {
        if self.cancelled.load(Ordering::Acquire) {
            return Err(self.status().unwrap_or(InputStatus::BackendStopped));
        }

        let mut state = self.state.lock().map_err(|_| InputStatus::BackendStopped)?;
        if state.closed || self.cancelled.load(Ordering::Acquire) {
            return Err(self.status().unwrap_or(InputStatus::BackendStopped));
        }

        // Motion is the only lossy/coalescible command. Replacing the
        // trailing motion preserves ordering across every key/button edge.
        if matches!(
            &command,
            InputCommand::Move(..) | InputCommand::MoveOnOutput { .. }
        ) && matches!(
            state.commands.back(),
            Some(InputCommand::Move(..) | InputCommand::MoveOnOutput { .. })
        ) {
            *state.commands.back_mut().expect("motion was just matched") = command;
            return Ok(());
        }

        if state.commands.len() < self.capacity {
            state.commands.push_back(command);
            self.wake.notify_one();
            return Ok(());
        }

        drop(state);
        self.fail(InputStatus::QueueOverflow);
        Err(InputStatus::QueueOverflow)
    }

    fn recv(&self) -> Option<InputCommand> {
        let mut state = self.state.lock().ok()?;
        loop {
            if let Some(command) = state.commands.pop_front() {
                return Some(command);
            }
            if state.closed || self.cancelled.load(Ordering::Acquire) {
                return None;
            }
            state = self.wake.wait(state).ok()?;
        }
    }

    fn fail(&self, status: InputStatus) {
        record_failure(&self.failure, status);
        self.cancelled.store(true, Ordering::Release);
        if let Ok(mut state) = self.state.lock() {
            state.commands.clear();
            state.closed = true;
        }
        self.wake.notify_all();
    }

    fn close(&self) {
        self.cancelled.store(true, Ordering::Release);
        if let Ok(mut state) = self.state.lock() {
            state.commands.clear();
            state.closed = true;
        }
        self.wake.notify_all();
    }

    fn status(&self) -> Option<InputStatus> {
        self.failure.lock().ok().and_then(|failure| *failure)
    }
}

/// Contract shared by every platform input backend.
///
/// Raw event writes return `io::Result` so the session-owned worker can
/// classify failures: [`std::io::ErrorKind::Unsupported`] marks an event the
/// backend cannot represent (droppable — the input stream stays alive),
/// while any other error is a device write failure that must stop the
/// session's input owner.
trait InputBackend {
    fn move_mouse(&mut self, x: i32, y: i32, width: u32, height: u32) -> std::io::Result<()>;
    fn move_on_output(
        &mut self,
        _output: &str,
        point: output_mapping::InputPoint,
    ) -> std::io::Result<()> {
        self.move_mouse(point.x, point.y, point.width, point.height)
    }
    fn button(&mut self, button: u32, pressed: bool) -> std::io::Result<()>;
    fn scroll(&mut self, dx: i32, dy: i32) -> std::io::Result<()>;
    fn key(&mut self, code: u32, pressed: bool) -> std::io::Result<()>;
    fn key_click(&mut self, code: u32) -> std::io::Result<()>;
    fn text(&mut self, text: &str) -> std::io::Result<()>;
    fn paste_text(&mut self, text: &str) -> std::io::Result<()>;
}

/// Classify one raw event write for the worker loop.
///
/// Unsupported events are dropped without failing the owner; every other
/// write error is terminal for the session's input (the worker then stops
/// accepting input and the backend's destructor releases held state on the
/// owner thread).
fn event_write_outcome(
    unsupported_events: &AtomicU64,
    result: std::io::Result<()>,
) -> Result<(), InputStatus> {
    match result {
        Ok(()) => Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::Unsupported => {
            let dropped = unsupported_events.fetch_add(1, Ordering::Relaxed);
            if dropped == 0 {
                warn!(
                    "native input backend cannot represent an input event ({error}); \
                     later unsupported events are counted silently"
                );
            }
            Ok(())
        }
        Err(error) => {
            warn!("native input device write failed: {error}");
            Err(InputStatus::BackendStopped)
        }
    }
}

/// Dispatch one command against a platform backend, classifying write
/// failures through [`event_write_outcome`].
fn dispatch_backend_event<B: InputBackend>(
    backend: &mut B,
    command: InputCommand,
    unsupported_events: &AtomicU64,
) -> Result<(), InputStatus> {
    match command {
        InputCommand::Move(x, y, w, h) => {
            event_write_outcome(unsupported_events, backend.move_mouse(x, y, w, h))
        }
        InputCommand::MoveOnOutput { output, point } => {
            event_write_outcome(unsupported_events, backend.move_on_output(&output, point))
        }
        InputCommand::Button(button, pressed) => {
            event_write_outcome(unsupported_events, backend.button(button, pressed))
        }
        InputCommand::Scroll(dx, dy) => {
            event_write_outcome(unsupported_events, backend.scroll(dx, dy))
        }
        InputCommand::Key(code, pressed) => {
            event_write_outcome(unsupported_events, backend.key(code, pressed))
        }
        InputCommand::KeyClick { code, reply } => {
            // Unsupported navigation keys are dropped, not fatal: an X11
            // session without uinput simply cannot serve this click.
            let result = backend.key_click(code).map_err(|error| {
                if error.kind() == std::io::ErrorKind::Unsupported {
                    InputStatus::Ignored
                } else {
                    InputStatus::BackendStopped
                }
            });
            let _ = reply.send(result);
            result
        }
        InputCommand::Text { text, reply } => {
            let result = backend.text(&text).map_err(map_text_error);
            if let Some(reply) = reply {
                let _ = reply.send(result);
            }
            result
        }
        InputCommand::Paste { text, reply } => {
            let result = backend.paste_text(&text).map_err(map_text_error);
            if let Some(reply) = reply {
                let _ = reply.send(result);
            }
            result
        }
    }
}

impl NativeOwner {
    fn start(session_id: Option<&str>) -> Result<Self, InputStatus> {
        // Counts droppable unsupported events for this owner: the first is
        // logged, later ones only counted.
        let unsupported_events = Arc::new(AtomicU64::new(0));
        let worker_unsupported = Arc::clone(&unsupported_events);
        let register = |cleanup: InputCleanup| match session_id {
            Some(session) => crate::session_media::companion_lease::global_registry()
                .register_input_cleanup(session, cleanup, crate::now_millis())
                .map_err(|_| InputStatus::BackendUnavailable),
            None => Ok(()),
        };
        #[cfg(feature = "e2e-test-hooks")]
        if let Some(path) = crate::e2e_hooks::input_log() {
            return Self::start_with_result_registered(
                256,
                move || {
                    recording::RecordingInput::open(&path).map_err(|error| {
                        warn!("test input recorder unavailable: {error}");
                        InputStatus::BackendUnavailable
                    })
                },
                move |backend, command| {
                    dispatch_backend_event(backend, command, &worker_unsupported)
                },
                register,
            );
        }
        Self::start_with_result_registered(
            256,
            || {
                platform::InputInjector::new().map_err(|error| {
                    warn!("native input initialization failed: {error}");
                    InputStatus::BackendUnavailable
                })
            },
            move |backend, command| dispatch_backend_event(backend, command, &worker_unsupported),
            register,
        )
    }

    #[cfg(test)]
    fn start_with<B: 'static>(
        capacity: usize,
        create: impl FnOnce() -> B + Send + 'static,
        dispatch: fn(&mut B, InputCommand),
    ) -> Result<Self, InputStatus> {
        Self::start_with_result(
            capacity,
            move || Ok(create()),
            move |backend, command| {
                let reply = match &command {
                    InputCommand::Text { reply, .. } | InputCommand::Paste { reply, .. } => {
                        reply.clone()
                    }
                    _ => None,
                };
                dispatch(backend, command);
                if let Some(reply) = reply {
                    let _ = reply.send(Ok(()));
                }
                Ok(())
            },
        )
    }

    #[cfg(test)]
    fn start_with_result<B: 'static>(
        capacity: usize,
        create: impl FnOnce() -> Result<B, InputStatus> + Send + 'static,
        dispatch: impl Fn(&mut B, InputCommand) -> Result<(), InputStatus> + Send + 'static,
    ) -> Result<Self, InputStatus> {
        Self::start_with_result_registered(capacity, create, dispatch, |_| Ok(()))
    }

    fn start_with_result_registered<B: 'static>(
        capacity: usize,
        create: impl FnOnce() -> Result<B, InputStatus> + Send + 'static,
        dispatch: impl Fn(&mut B, InputCommand) -> Result<(), InputStatus> + Send + 'static,
        register: impl FnOnce(InputCleanup) -> Result<(), InputStatus>,
    ) -> Result<Self, InputStatus> {
        let cancelled = Arc::new(AtomicBool::new(false));
        let worker_cancelled = Arc::clone(&cancelled);
        let failure = Arc::new(Mutex::new(None));
        let startup = Arc::new(Startup {
            result: Mutex::new(None),
            wake: Condvar::new(),
        });
        let worker_startup = Arc::clone(&startup);
        let queue = Arc::new(InputQueue::new(
            capacity,
            Arc::clone(&cancelled),
            Arc::clone(&failure),
        ));
        let cleanup_done = Arc::new(AtomicBool::new(false));
        let cleanup = InputCleanup {
            queue: queue.clone(),
            done: cleanup_done.clone(),
        };
        if let Err(status) = register(cleanup) {
            cleanup_done.store(true, Ordering::Release);
            queue.close();
            return Err(status);
        }
        let worker_cleanup_done = cleanup_done.clone();
        let worker_queue = Arc::clone(&queue);
        let thread = std::thread::Builder::new()
            .name("lumina-input-owner".into())
            .spawn(move || {
                let mut backend =
                    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(create)) {
                        Ok(Ok(backend)) => {
                            if let Ok(mut result) = worker_startup.result.lock() {
                                *result = Some(Ok(()));
                                worker_startup.wake.notify_all();
                            }
                            backend
                        }
                        Ok(Err(status)) => {
                            if let Ok(mut result) = worker_startup.result.lock() {
                                *result = Some(Err(status));
                                worker_startup.wake.notify_all();
                            }
                            worker_cleanup_done.store(true, Ordering::Release);
                            worker_queue.fail(status);
                            warn!("native input backend failed during initialization");
                            return;
                        }
                        Err(_) => {
                            if let Ok(mut result) = worker_startup.result.lock() {
                                *result = Some(Err(InputStatus::BackendUnavailable));
                                worker_startup.wake.notify_all();
                            }
                            worker_cleanup_done.store(true, Ordering::Release);
                            worker_queue.fail(InputStatus::BackendUnavailable);
                            warn!("native input backend failed during initialization");
                            return;
                        }
                    };
                while let Some(command) = worker_queue.recv() {
                    if worker_cancelled.load(Ordering::Acquire) {
                        break;
                    }
                    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                        dispatch(&mut backend, command)
                    })) {
                        Ok(Ok(())) => {}
                        Ok(Err(InputStatus::TextBackendUnavailable)) => {
                            warn!("native Unicode text backend is unavailable for this input");
                        }
                        // Unsupported (unrepresentable) events were dropped
                        // and counted by the dispatcher; the owner survives.
                        Ok(Err(InputStatus::Ignored)) => {}
                        Ok(Err(status)) => {
                            worker_queue.fail(status);
                            warn!("native input backend rejected an input event: {status:?}");
                            break;
                        }
                        Err(_) => {
                            worker_queue.fail(InputStatus::BackendStopped);
                            warn!("native input backend stopped while dispatching an event");
                            break;
                        }
                    }
                }
                // Never acknowledge retirement before the native backend has
                // finished all its held-key/button releases. A panicking Drop
                // stays fail-closed rather than admitting a replacement.
                drop(backend);
                worker_cleanup_done.store(true, Ordering::Release);
            })
            .map_err(|error| {
                cleanup_done.store(true, Ordering::Release);
                warn!("failed to start input owner thread: {error}");
                error
            })
            .map_err(|_| InputStatus::BackendUnavailable)?;
        let startup_result = startup.result.lock().map_err(|_| {
            queue.fail(InputStatus::BackendUnavailable);
            InputStatus::BackendUnavailable
        })?;
        let (startup_result, _) = startup
            .wake
            .wait_timeout_while(startup_result, OWNER_STARTUP_TIMEOUT, |result| {
                result.is_none()
            })
            .map_err(|_| {
                queue.fail(InputStatus::BackendUnavailable);
                InputStatus::BackendUnavailable
            })?;
        match *startup_result {
            Some(Ok(())) => {}
            Some(Err(status)) => {
                queue.fail(status);
                return Err(status);
            }
            None => {
                queue.fail(InputStatus::BackendUnavailable);
                return Err(InputStatus::BackendUnavailable);
            }
        }
        Ok(Self {
            queue,
            thread: Some(thread),
        })
    }

    fn send(&self, command: InputCommand) -> Result<(), InputStatus> {
        let result = self.queue.send(command);
        if let Err(status) = result {
            match status {
                InputStatus::QueueOverflow => warn!(
                    "input event queue full; disabling input for this session; worker will release held state"
                ),
                InputStatus::BackendStopped | InputStatus::BackendUnavailable => {
                    warn!("input owner stopped; disabling input for this session")
                }
                InputStatus::TextBackendUnavailable => {
                    warn!("native Unicode text backend is unavailable")
                }
                InputStatus::Accepted
                | InputStatus::Ready
                | InputStatus::Ignored
                | InputStatus::StaleGeneration => {}
            }
            return Err(status);
        }
        Ok(())
    }

    fn send_text(&self, text: String, paste: bool) -> Result<(), InputStatus> {
        let (reply, result) = sync_channel(1);
        let command = if paste {
            InputCommand::Paste {
                text,
                reply: Some(reply),
            }
        } else {
            InputCommand::Text {
                text,
                reply: Some(reply),
            }
        };
        self.send(command)?;
        match result.recv_timeout(TEXT_OPERATION_TIMEOUT) {
            Ok(result) => result,
            Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {
                self.queue.fail(InputStatus::BackendStopped);
                Err(InputStatus::BackendStopped)
            }
            Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => {
                Err(self.status().unwrap_or(InputStatus::BackendStopped))
            }
        }
    }

    fn send_key_click(&self, code: u32) -> Result<(), InputStatus> {
        let (reply, result) = sync_channel(1);
        self.send(InputCommand::KeyClick { code, reply })?;
        match result.recv_timeout(NAVIGATION_OPERATION_TIMEOUT) {
            Ok(result) => result,
            Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {
                self.queue.fail(InputStatus::BackendStopped);
                Err(InputStatus::BackendStopped)
            }
            Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => {
                Err(self.status().unwrap_or(InputStatus::BackendStopped))
            }
        }
    }

    fn status(&self) -> Option<InputStatus> {
        self.queue.status()
    }
}

fn map_text_error(error: std::io::Error) -> InputStatus {
    if error.kind() == std::io::ErrorKind::Unsupported {
        InputStatus::TextBackendUnavailable
    } else {
        InputStatus::BackendStopped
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
        self.queue.close();
        // Closing the queue wakes the worker; its backend drops on that owner
        // thread and releases every held native key/button. Never join: a
        // stalled native call must not block the Tokio session task.
        self.thread.take();
    }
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
        if let Some(status) = status {
            if let Some(reason) = status.failure_reason() {
                // A failed owner is never reused. Dropping it also initiates
                // backend-owned held-state cleanup before recovery is allowed.
                self.owner.take();
                self.failure = Some(InputFailedEvent {
                    reason,
                    recoverable: true,
                });
            }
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
        self.inject_input_with_mapping(json, &mapping)
    }

    /// Inject using the stable compositor output selected by the control
    /// path. The output index is resolved to a name before mapping; it is not
    /// retained as identity.
    pub(crate) fn inject_input_for_output(
        &mut self,
        json: &str,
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
        )
        .or_else(|| {
            if std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE").is_some() {
                return None;
            }
            output_mapping::legacy_mapping(
                stream_width,
                stream_height,
                display_width,
                display_height,
            )
        }) else {
            self.release_owner();
            return InputStatus::StaleGeneration;
        };
        self.inject_input_with_mapping(json, &mapping)
    }

    fn inject_input_with_mapping(
        &mut self,
        json: &str,
        mapping: &output_mapping::OutputMapping,
    ) -> InputStatus {
        let readiness = self.ensure_ready();
        if readiness.is_failure() {
            return readiness;
        }
        let status = inject_input_with(self, json, mapping);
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
    json: &str,
    mapping: &output_mapping::OutputMapping,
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
            let point = match carried_reference(&value) {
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
                    point.x,
                    point.y,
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
mod tests {
    #[test]
    fn shared_kotlin_wire_fixtures_reach_the_native_input_owner() {
        let fixtures: Vec<Value> = serde_json::from_str(include_str!(
            "../../../docs/protocol/fixtures/input-events.json"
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
            let status =
                injector.inject_input(payload, 1920, 1080, *display_width, *display_height);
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
}
