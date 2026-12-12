//! Native viewer session state, ownership registry and bounded control dispatch.

mod control_dispatch;
mod registry;
mod state;

#[cfg(test)]
#[path = "../control_deadline_tests.rs"]
mod control_deadline_tests;
#[cfg(test)]
mod tests;

use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Arc;

use lumina_core::control::DisplayInfo;
use parking_lot::Mutex;

use crate::types::LuminaDisplay;

#[cfg(feature = "webrtc")]
pub(crate) use control_dispatch::close_transport_and_files;
pub(crate) use control_dispatch::{
    dispatch_control_message_for, dispatch_control_message_for_transport,
    retire_closed_control_for, send_control_message, transport_is_current,
};
pub(crate) use lumina_core::viewer_lifecycle::SessionLease;
pub(crate) use registry::EngineRegistry;
pub(crate) use state::EngineState;

pub(crate) const DEFAULT_HOST: SocketAddr =
    SocketAddr::new(IpAddr::V4(Ipv4Addr::new(127, 0, 0, 1)), 4433);

/// Upper bound for one legacy control send, including time spent waiting
/// behind another in-flight send on the shared sender. A stalled peer must
/// surface as an FFI error, not wedge every caller on a lock.
pub(crate) const CONTROL_SEND_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(5);

pub(crate) static ENGINE: std::sync::LazyLock<Mutex<EngineRegistry>> =
    std::sync::LazyLock::new(|| Mutex::new(EngineRegistry::default()));

/// The FFI keeps one process-global registry for API compatibility. Legacy
/// exported functions dereference its active session, while internal workers
/// use their captured lease to resolve the owning state. Tests that exercise
/// exported lifecycle or companion functions therefore need one shared,
/// crate-wide critical section; a per-module lock is insufficient.
#[cfg(test)]
pub(crate) static ENGINE_TEST_GUARD: std::sync::LazyLock<Mutex<()>> =
    std::sync::LazyLock::new(|| Mutex::new(()));

#[cfg(test)]
pub(crate) fn lock_engine_tests() -> parking_lot::MutexGuard<'static, ()> {
    ENGINE_TEST_GUARD.lock()
}

pub(crate) fn to_lumina_display(info: &DisplayInfo) -> LuminaDisplay {
    LuminaDisplay {
        index: u32::try_from(info.index).unwrap_or(u32::MAX),
        width: info.width,
        height: info.height,
        name: info.name.clone(),
        primary: info.primary,
    }
}

/// Release a session runtime without blocking: the last owner shuts it down
/// in the background (`Runtime::drop` would wait for every blocking task, which
/// stalls disconnect when it runs under the ENGINE lock); shared owners just
/// drop their reference.
pub(crate) fn retire_runtime(runtime: Option<Arc<tokio::runtime::Runtime>>) {
    if let Some(runtime) = runtime
        && let Ok(runtime) = Arc::try_unwrap(runtime)
    {
        runtime.shutdown_background();
    }
}
