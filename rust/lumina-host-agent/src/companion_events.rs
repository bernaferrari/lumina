//! Hyprland event subscription, and the desktop revision and generation
//! counters it advances.

use super::*;

#[cfg(target_os = "linux")]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) enum CompositorEventKind {
    Focus,
    Workspace,
    Window,
    Output,
    Configuration,
    Other,
}

#[cfg(target_os = "linux")]
impl CompositorEventKind {
    pub(super) fn parse(line: &[u8]) -> Self {
        let Ok(line) = std::str::from_utf8(line) else {
            return Self::Other;
        };
        let name = line.split_once(">>").map(|(name, _)| name).unwrap_or(line);
        match name {
            "activewindow" | "activewindowv2" | "focusedmon" => Self::Focus,
            "workspace" | "workspacev2" | "moveworkspace" | "moveworkspacev2"
            | "createworkspace" | "destroyworkspace" | "renameworkspace" => Self::Workspace,
            "openwindow" | "openwindowv2" | "closewindow" | "closewindowv2" | "movewindow"
            | "movewindowv2" | "windowtitle" | "urgent" | "changefloatingmode" | "fullscreen"
            | "fullscreenstate" | "minimize" | "pin" => Self::Window,
            "monitoradded"
            | "monitoraddedv2"
            | "monitorremoved"
            | "monitorremovedv2"
            | "configreloaded"
            | "forcerendererreload" => Self::Output,
            "activelayout" | "submap" => Self::Configuration,
            _ => Self::Other,
        }
    }

    pub(super) fn requires_reconcile(self) -> bool {
        !matches!(self, Self::Other)
    }
}

#[cfg(target_os = "linux")]
#[derive(Default)]
pub(super) struct EventDrain {
    pub(super) relevant: bool,
    pub(super) overflowed: bool,
    pub(super) disconnected: bool,
}

#[cfg(target_os = "linux")]
pub(super) struct EventSubscription {
    pub(super) stream: UnixStream,
    pub(super) partial: Vec<u8>,
    pub(super) history: VecDeque<CompositorEventKind>,
}

#[cfg(target_os = "linux")]
impl EventSubscription {
    pub(super) fn connect() -> Option<Self> {
        let path = ipc_event_socket().ok()?;
        let stream = UnixStream::connect(path).ok()?;
        stream.set_nonblocking(true).ok()?;
        Some(Self {
            stream,
            partial: Vec::new(),
            history: VecDeque::with_capacity(MAX_EVENT_HISTORY),
        })
    }

    pub(super) fn drain(&mut self) -> EventDrain {
        let mut result = EventDrain::default();
        let mut bytes = [0u8; 4096];
        loop {
            match self.stream.read(&mut bytes) {
                Ok(0) => {
                    result.disconnected = true;
                    break;
                }
                Ok(read) => {
                    self.partial.extend_from_slice(&bytes[..read]);
                    if self.partial.len() > MAX_EVENT_BUFFER_BYTES {
                        self.partial.clear();
                        result.overflowed = true;
                    }
                }
                Err(error) if error.kind() == ErrorKind::WouldBlock => break,
                Err(_) => {
                    result.disconnected = true;
                    break;
                }
            }
        }

        while let Some(newline) = self.partial.iter().position(|byte| *byte == b'\n') {
            let line = self.partial.drain(..=newline).collect::<Vec<_>>();
            let line = line.strip_suffix(b"\n").unwrap_or(&line);
            let line = line.strip_suffix(b"\r").unwrap_or(line);
            if line.len() > MAX_EVENT_LINE_BYTES {
                result.overflowed = true;
                continue;
            }
            let kind = CompositorEventKind::parse(line);
            result.relevant |= kind.requires_reconcile();
            if self.history.len() >= MAX_EVENT_HISTORY {
                self.history.pop_front();
                result.overflowed = true;
            }
            self.history.push_back(kind);
        }
        if self.partial.len() > MAX_EVENT_LINE_BYTES {
            self.partial.clear();
            result.overflowed = true;
        }
        result
    }
}

#[cfg(target_os = "linux")]
pub(super) struct DesktopSync {
    pub(super) subscription: Option<EventSubscription>,
    pub(super) last_fingerprint: Option<u64>,
}

#[cfg(target_os = "linux")]
impl DesktopSync {
    pub(super) fn new() -> Self {
        Self {
            subscription: None,
            last_fingerprint: None,
        }
    }

    /// Connect before any authoritative query. If the event socket is not
    /// available, snapshots continue through the bounded low-frequency
    /// reconciliation path rather than claiming event support.
    pub(super) fn begin_snapshot(&mut self) {
        if self.subscription.is_none() {
            self.subscription = EventSubscription::connect();
        }
        let disconnected = self
            .subscription
            .as_mut()
            .map(|subscription| subscription.drain().disconnected)
            .unwrap_or(false);
        if disconnected {
            self.reset_generation();
        }
    }

    pub(super) fn drain_pending_events(&mut self) -> bool {
        let Some(drain) = self.subscription.as_mut().map(EventSubscription::drain) else {
            return false;
        };
        if drain.disconnected {
            self.reset_generation();
        }
        drain.relevant || drain.overflowed || drain.disconnected
    }

    pub(super) fn reset_generation(&mut self) {
        self.subscription = None;
        self.last_fingerprint = None;
        advance_desktop_generation();
    }

    pub(super) fn changed_during_snapshot(&mut self) -> bool {
        self.drain_pending_events()
    }

    pub(super) fn commit_fingerprint(&mut self, fingerprint: u64) -> u64 {
        if self.last_fingerprint != Some(fingerprint) {
            self.last_fingerprint = Some(fingerprint);
            next_desktop_revision();
        }
        DESKTOP_REVISION.load(Ordering::Acquire)
    }
}

#[cfg(target_os = "linux")]
pub(super) fn desktop_sync() -> &'static Mutex<DesktopSync> {
    static SYNC: OnceLock<Mutex<DesktopSync>> = OnceLock::new();
    SYNC.get_or_init(|| Mutex::new(DesktopSync::new()))
}

pub(super) fn desktop_generation() -> u64 {
    DESKTOP_GENERATION
        .get_or_init(|| AtomicU64::new(initial_desktop_generation()))
        .load(Ordering::Acquire)
}

pub(super) fn initial_desktop_generation() -> u64 {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|value| value.as_nanos() as u64)
        .unwrap_or(1);
    let pid = u64::from(std::process::id());
    let generation = nanos ^ pid.rotate_left(17);
    if generation == 0 {
        1
    } else {
        generation
    }
}

pub(super) fn advance_desktop_generation() -> u64 {
    let generation = DESKTOP_GENERATION
        .get_or_init(|| AtomicU64::new(initial_desktop_generation()))
        .try_update(Ordering::AcqRel, Ordering::Acquire, |current| {
            Some(current.saturating_add(1).max(1))
        })
        .unwrap_or_else(|current| current.saturating_add(1).max(1));
    DESKTOP_REVISION.store(0, Ordering::Release);
    generation
}

#[cfg(target_os = "linux")]
pub(super) fn next_desktop_revision() -> u64 {
    DESKTOP_REVISION
        .try_update(Ordering::AcqRel, Ordering::Acquire, |current| {
            Some(current.saturating_add(1))
        })
        .unwrap_or(u64::MAX)
}
