//! The native input owner thread: a bounded command queue drained by one
//! worker that creates, uses and releases the platform input handle.

use super::*;

/// Registered before a worker starts; retained until native cleanup completes.
#[derive(Clone)]
pub(crate) struct InputCleanup {
    pub(super) queue: Arc<InputQueue>,
    pub(super) done: Arc<AtomicBool>,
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

pub(super) struct NativeOwner {
    pub(super) queue: Arc<InputQueue>,
    pub(super) thread: Option<JoinHandle<()>>,
}

pub(super) struct InputQueue {
    pub(super) capacity: usize,
    pub(super) state: Mutex<QueueState>,
    pub(super) wake: Condvar,
    pub(super) cancelled: Arc<AtomicBool>,
    pub(super) failure: Arc<Mutex<Option<InputStatus>>>,
}

pub(super) struct QueueState {
    pub(super) commands: VecDeque<InputCommand>,
    pub(super) closed: bool,
}

pub(super) struct Startup {
    pub(super) result: Mutex<Option<Result<(), InputStatus>>>,
    pub(super) wake: Condvar,
}

impl InputQueue {
    pub(super) fn new(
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

    pub(super) fn send(&self, command: InputCommand) -> Result<(), InputStatus> {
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

    pub(super) fn recv(&self) -> Option<InputCommand> {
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

    fn discard_stale_gesture(&self) {
        if let Ok(mut state) = self.state.lock() {
            state.commands.retain(|command| {
                matches!(
                    command,
                    InputCommand::Text { .. }
                        | InputCommand::Paste { .. }
                        | InputCommand::KeyClick { .. }
                )
            });
        }
    }

    pub(super) fn fail(&self, status: InputStatus) {
        record_failure(&self.failure, status);
        self.cancelled.store(true, Ordering::Release);
        if let Ok(mut state) = self.state.lock() {
            state.commands.clear();
            state.closed = true;
        }
        self.wake.notify_all();
    }

    pub(super) fn close(&self) {
        self.cancelled.store(true, Ordering::Release);
        if let Ok(mut state) = self.state.lock() {
            state.commands.clear();
            state.closed = true;
        }
        self.wake.notify_all();
    }

    pub(super) fn status(&self) -> Option<InputStatus> {
        self.failure.lock().ok().and_then(|failure| *failure)
    }
}

/// A validated output changed between queueing and native delivery.
#[derive(Debug)]
pub(super) struct StaleOutputTarget;
impl std::fmt::Display for StaleOutputTarget {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("selected output geometry changed before input delivery")
    }
}
impl std::error::Error for StaleOutputTarget {}

/// Contract shared by every platform input backend.
///
/// Raw event writes return `io::Result` so the session-owned worker can
/// classify failures: [`std::io::ErrorKind::Unsupported`] marks an event the
/// backend cannot represent (droppable — the input stream stays alive),
/// while any other error is a device write failure that must stop the
/// session's input owner.
pub(super) trait InputBackend {
    fn move_mouse(&mut self, x: i32, y: i32, width: u32, height: u32) -> std::io::Result<()>;
    fn move_on_output(
        &mut self,
        _output: &str,
        point: output_mapping::InputPoint,
    ) -> std::io::Result<()> {
        self.move_mouse(point.x, point.y, point.width, point.height)
    }
    /// Release native held state when an output change cancels a gesture.
    fn cancel_gesture(&mut self) -> std::io::Result<()> {
        Ok(())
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
pub(super) fn event_write_outcome(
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
pub(super) fn dispatch_backend_event<B: InputBackend>(
    backend: &mut B,
    command: InputCommand,
    unsupported_events: &AtomicU64,
) -> Result<(), InputStatus> {
    match command {
        InputCommand::Move(x, y, w, h) => {
            event_write_outcome(unsupported_events, backend.move_mouse(x, y, w, h))
        }
        InputCommand::MoveOnOutput { output, point } => {
            match backend.move_on_output(&output, point) {
                Err(error)
                    if error
                        .get_ref()
                        .is_some_and(|cause| cause.is::<StaleOutputTarget>()) =>
                {
                    backend.cancel_gesture().map_err(|error| {
                        warn!("native input could not release a cancelled gesture: {error}");
                        InputStatus::BackendStopped
                    })?;
                    Err(InputStatus::StaleGeneration)
                }
                Err(error) if error.kind() == std::io::ErrorKind::Unsupported => {
                    // A raw click is unsafe without output-bound placement. The
                    // stopped owner's destructor releases any already-held buttons.
                    warn!("output-bound pointer is unavailable: {error}");
                    Err(InputStatus::BackendUnavailable)
                }
                result => event_write_outcome(unsupported_events, result),
            }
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
    pub(super) fn start(session_id: Option<&str>) -> Result<Self, InputStatus> {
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
    pub(super) fn start_with<B: 'static>(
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
    pub(super) fn start_with_result<B: 'static>(
        capacity: usize,
        create: impl FnOnce() -> Result<B, InputStatus> + Send + 'static,
        dispatch: impl Fn(&mut B, InputCommand) -> Result<(), InputStatus> + Send + 'static,
    ) -> Result<Self, InputStatus> {
        Self::start_with_result_registered(capacity, create, dispatch, |_| Ok(()))
    }

    pub(super) fn start_with_result_registered<B: 'static>(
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
                let mut pointer_ready = true;
                while let Some(command) = worker_queue.recv() {
                    if worker_cancelled.load(Ordering::Acquire) {
                        break;
                    }
                    if !pointer_ready
                        && matches!(
                            &command,
                            InputCommand::Button(..) | InputCommand::Scroll(..)
                        )
                    {
                        continue;
                    }
                    let positions_pointer = matches!(
                        &command,
                        InputCommand::Move(..) | InputCommand::MoveOnOutput { .. }
                    );
                    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                        dispatch(&mut backend, command)
                    })) {
                        Ok(Ok(())) => {
                            if positions_pointer {
                                pointer_ready = true;
                            }
                        }
                        Ok(Err(InputStatus::StaleGeneration)) => {
                            pointer_ready = false;
                            worker_queue.discard_stale_gesture();
                        }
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

    pub(super) fn send(&self, command: InputCommand) -> Result<(), InputStatus> {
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

    pub(super) fn send_text(&self, text: String, paste: bool) -> Result<(), InputStatus> {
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

    pub(super) fn send_key_click(&self, code: u32) -> Result<(), InputStatus> {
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

    pub(super) fn status(&self) -> Option<InputStatus> {
        self.queue.status()
    }
}

pub(super) fn map_text_error(error: std::io::Error) -> InputStatus {
    if error.kind() == std::io::ErrorKind::Unsupported {
        InputStatus::TextBackendUnavailable
    } else {
        InputStatus::BackendStopped
    }
}

pub(super) fn record_failure(failure: &Mutex<Option<InputStatus>>, status: InputStatus) {
    if let Ok(mut failure) = failure.lock()
        && failure.is_none()
    {
        *failure = Some(status);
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
