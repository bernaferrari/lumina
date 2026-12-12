//! Bounded host input/clipboard marshal queue and live-authority checks for
//! embedded mobile/desktop host sessions.

use std::collections::VecDeque;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::thread;

use parking_lot::Mutex;

use super::{
    HOST, HostGrantSnapshot, HostLifetime, NativeHostInputAdmission, host_grant_is_current,
};

#[uniffi::export(callback_interface)]
pub trait HostInputCallback: Send + Sync {
    fn on_input_json(&self, json: String, admission: Arc<NativeHostInputAdmission>);
}

/// Depth of the reversed-input marshal queue. Input events are high-rate
/// (pointer moves); the queue absorbs bursts while the Kotlin callback is
/// busy, and drops the *oldest* pending event (with a counter) at capacity so
/// the freshest gesture always reaches the host app next.
const HOST_INPUT_QUEUE_CAPACITY: usize = 256;
const HOST_INPUT_QUEUE_BYTES: usize = 8 * 1024 * 1024;

/// Bounded mailbox: one parking_lot mutex + condvar over a deque, with a
/// dropped-events counter. Producers only ever lock-push-notify (they never
/// block); the single drain thread waits on the condvar.
pub(super) struct HostInputQueue {
    pub(super) events: Mutex<VecDeque<HostInputEvent>>,
    ready: parking_lot::Condvar,
    dropped: AtomicU64,
    queued_bytes: AtomicUsize,
}

impl HostInputQueue {
    fn push(&self, event: HostInputEvent) {
        let mut events = self.events.lock();
        if event.json.len() > HOST_INPUT_QUEUE_BYTES {
            return;
        }
        while events.len() >= HOST_INPUT_QUEUE_CAPACITY
            || self
                .queued_bytes
                .load(Ordering::Relaxed)
                .saturating_add(event.json.len())
                > HOST_INPUT_QUEUE_BYTES
        {
            // Drop-oldest: the freshest gesture must be the next one the
            // host app sees, and the counter keeps the loss observable.
            if let Some(old) = events.pop_front() {
                self.queued_bytes
                    .fetch_sub(old.json.len(), Ordering::Relaxed);
                self.dropped.fetch_add(1, Ordering::Relaxed);
            }
        }
        self.queued_bytes
            .fetch_add(event.json.len(), Ordering::Relaxed);
        events.push_back(event);
        self.ready.notify_one();
    }

    fn pop(&self) -> HostInputEvent {
        let mut events = self.events.lock();
        loop {
            if let Some(event) = events.pop_front() {
                self.queued_bytes
                    .fetch_sub(event.json.len(), Ordering::Relaxed);
                return event;
            }
            self.ready.wait(&mut events);
        }
    }

    fn take_dropped(&self) -> u64 {
        self.dropped.swap(0, Ordering::Relaxed)
    }
}

pub(super) static HOST_INPUT_CALLBACK: std::sync::LazyLock<
    Mutex<Option<Arc<dyn HostInputCallback>>>,
> = std::sync::LazyLock::new(|| Mutex::new(None));

#[uniffi::export]
pub fn set_host_input_callback(callback: Box<dyn HostInputCallback>) {
    *HOST_INPUT_CALLBACK.lock() = Some(Arc::from(callback));
}

pub(super) static HOST_INPUT_QUEUE: std::sync::LazyLock<Arc<HostInputQueue>> =
    std::sync::LazyLock::new(|| {
        Arc::new(HostInputQueue {
            events: Mutex::new(VecDeque::new()),
            ready: parking_lot::Condvar::new(),
            dropped: AtomicU64::new(0),
            queued_bytes: AtomicUsize::new(0),
        })
    });

/// Guards the one-time spawn of the drain thread that owns callback
/// invocation. Started lazily on first reversed input so sessions that never
/// reverse control pay nothing.
static HOST_INPUT_DRAIN_STARTED: AtomicBool = AtomicBool::new(false);

fn ensure_host_input_drain_thread() {
    if HOST_INPUT_DRAIN_STARTED.swap(true, Ordering::SeqCst) {
        return;
    }
    let queue = Arc::clone(&HOST_INPUT_QUEUE);
    thread::spawn(move || {
        loop {
            let event = queue.pop();
            let dropped = queue.take_dropped();
            if dropped > 0 {
                tracing::warn!(
                    "host input callback lagged; dropped {dropped} oldest event(s) at capacity {}",
                    HOST_INPUT_QUEUE_CAPACITY
                );
            }
            let callback = HOST_INPUT_CALLBACK.lock().clone();
            match callback.filter(|_| event.authority.is_current()) {
                Some(callback) => {
                    callback.on_input_json(
                        event.json,
                        Arc::new(NativeHostInputAdmission {
                            authority: event.authority,
                        }),
                    );
                }
                _ => {
                    tracing::debug!("host input dropped (no injector registered)");
                }
            }
        }
    });
}

pub(super) struct HostInputEvent {
    pub(super) json: String,
    authority: HostInputAuthority,
}

pub(super) enum HostInputAuthority {
    Grant {
        grant: HostGrantSnapshot,
        scope: &'static str,
        connection: HostInputConnection,
    },
    ViewerTransport(crate::transport_registry::TransportLease),
}

pub(super) enum HostInputConnection {
    Direct {
        generation: u64,
        lifetime: Arc<HostLifetime>,
    },
    #[cfg(feature = "webrtc")]
    Transport(crate::transport_registry::TransportLease),
}

impl HostInputConnection {
    fn is_current(&self, scope: &str) -> bool {
        match self {
            Self::Direct {
                generation,
                lifetime,
            } => {
                let host = HOST.lock();
                !lifetime.stopped.load(Ordering::SeqCst)
                    && host.session_generation.load(Ordering::SeqCst) == *generation
                    && host.session.as_ref().is_some_and(|session| {
                        Arc::ptr_eq(&session.lifetime, lifetime)
                            && (scope != "input" || !session.switched_sides.load(Ordering::SeqCst))
                    })
            }
            #[cfg(feature = "webrtc")]
            Self::Transport(transport) => crate::engine::transport_is_current(transport),
        }
    }
}

impl HostInputAuthority {
    fn permits_json(&self, json: &str) -> bool {
        if json.len() > lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES {
            return false;
        }
        let Ok(value) = serde_json::from_str::<serde_json::Value>(json) else {
            return false;
        };
        let Some(kind) = value.get("type").and_then(serde_json::Value::as_str) else {
            return false;
        };
        if matches!(
            self,
            Self::Grant {
                scope: "clipboard",
                ..
            }
        ) {
            return kind == "clipboard";
        }
        match kind {
            "mouse_move" | "mouse_button" | "mouse_scroll" | "key" | "touch" | "stylus" => {
                json.len() <= 64 * 1024
            }
            "text" | "paste_text" => value
                .get("text")
                .and_then(serde_json::Value::as_str)
                .is_some_and(|text| {
                    !text.is_empty() && text.len() <= 16 * 1024 && !text.contains('\0')
                }),
            _ => false,
        }
    }

    pub(super) fn is_current(&self) -> bool {
        match self {
            Self::Grant {
                grant,
                scope,
                connection,
            } => {
                grant.allows(scope) && host_grant_is_current(grant) && connection.is_current(scope)
            }
            Self::ViewerTransport(transport) => crate::engine::transport_is_current(transport),
        }
    }
}

fn enqueue_host_input(json: String, authority: HostInputAuthority) {
    // Recheck at callback delivery: queued controls must not outlive the
    // invitation or authenticated reverse-control transport that accepted them.
    if authority.is_current() && authority.permits_json(&json) {
        ensure_host_input_drain_thread();
        HOST_INPUT_QUEUE.push(HostInputEvent { json, authority });
    }
}

#[cfg(feature = "webrtc")]
pub(crate) fn host_forward_granted_transport_input(
    json: String,
    grant: &HostGrantSnapshot,
    transport: crate::transport_registry::TransportLease,
) {
    enqueue_host_input(
        json,
        HostInputAuthority::Grant {
            grant: grant.clone(),
            scope: "input",
            connection: HostInputConnection::Transport(transport),
        },
    );
}

#[cfg(feature = "webrtc")]
pub(crate) fn host_forward_granted_transport_clipboard(
    text: String,
    grant: &HostGrantSnapshot,
    transport: crate::transport_registry::TransportLease,
) {
    enqueue_host_input(
        serde_json::json!({"type":"clipboard", "text":text}).to_string(),
        HostInputAuthority::Grant {
            grant: grant.clone(),
            scope: "clipboard",
            connection: HostInputConnection::Transport(transport),
        },
    );
}

pub(super) fn host_forward_granted_control(
    json: String,
    grant: &HostGrantSnapshot,
    scope: &'static str,
    generation: u64,
    lifetime: &Arc<HostLifetime>,
) {
    enqueue_host_input(
        json,
        HostInputAuthority::Grant {
            grant: grant.clone(),
            scope,
            connection: HostInputConnection::Direct {
                generation,
                lifetime: lifetime.clone(),
            },
        },
    );
}

pub(crate) fn host_forward_viewer_input(
    json: String,
    transport: crate::transport_registry::TransportLease,
) {
    enqueue_host_input(json, HostInputAuthority::ViewerTransport(transport));
}
