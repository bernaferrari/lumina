//! Configured limits belong to the session, independently of media backpressure.
//!
//! Every transport (direct QUIC, MoQ control-only, relay WebRTC) runs the
//! shared control dispatcher, which owns one [`SessionLimits`] and its
//! [`SessionTimeoutSupervisor`]; the transport only supplies how to close
//! itself. `--max-session` and `--idle-timeout` therefore apply uniformly.
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;

/// Transport-specific way to end one session. Must not block.
pub(crate) type SessionCloser = Arc<dyn Fn() + Send + Sync>;

/// Host policy from `--max-session-minutes` / `--idle-timeout-minutes`.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(crate) struct SessionLimitPolicy {
    pub max_session_millis: Option<u64>,
    pub idle_timeout_millis: Option<u64>,
}

impl SessionLimitPolicy {
    /// Clocks for a session that started at `started_millis` (UNIX millis).
    pub(crate) fn start(self, started_millis: u64) -> SessionLimits {
        SessionLimits {
            started_millis,
            policy: self,
            last_input: Arc::new(AtomicU64::new(started_millis)),
        }
    }

    pub(crate) fn start_now(self) -> SessionLimits {
        self.start(crate::now_millis())
    }
}

/// One session's limit clocks. Clones share the same input-activity clock.
#[derive(Clone, Debug)]
pub(crate) struct SessionLimits {
    started_millis: u64,
    policy: SessionLimitPolicy,
    last_input: Arc<AtomicU64>,
}

impl SessionLimits {
    #[cfg(test)]
    pub(crate) fn unlimited() -> Self {
        SessionLimitPolicy::default().start_now()
    }

    /// Real viewer activity: refreshes the idle-timeout clock.
    pub(crate) fn record_input(&self) {
        self.last_input
            .store(crate::now_millis(), Ordering::Relaxed);
    }

    #[cfg(test)]
    pub(crate) fn last_input_millis(&self) -> u64 {
        self.last_input.load(Ordering::Relaxed)
    }

    /// The first exceeded limit, if any.
    pub(crate) fn exceeded(&self) -> Option<&'static str> {
        crate::check_session_timeouts(
            self.started_millis,
            self.last_input.load(Ordering::Relaxed),
            self.policy.max_session_millis,
            self.policy.idle_timeout_millis,
        )
    }

    /// Enforce the limits on a dedicated task that closes the session via
    /// `close`. `None` when both limits are disabled.
    pub(crate) fn supervise(
        &self,
        session_id: &str,
        close: SessionCloser,
    ) -> Option<SessionTimeoutSupervisor> {
        SessionTimeoutSupervisor::start(self.clone(), session_id.to_owned(), close)
    }
}

/// Dropping a retired session stops its timer; the captured closer can
/// never close a replacement session or an unrelated viewer.
pub(crate) struct SessionTimeoutSupervisor(tokio::task::JoinHandle<()>);

/// How often the limits are evaluated.
const CHECK_INTERVAL: Duration = Duration::from_secs(1);

impl SessionTimeoutSupervisor {
    fn start(limits: SessionLimits, session_id: String, close: SessionCloser) -> Option<Self> {
        if limits.policy.max_session_millis.is_none() && limits.policy.idle_timeout_millis.is_none()
        {
            return None;
        }
        Some(Self(tokio::spawn(async move {
            let mut ticker = tokio::time::interval(CHECK_INTERVAL);
            ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
            loop {
                ticker.tick().await;
                if let Some(reason) = limits.exceeded() {
                    tracing::warn!("disconnecting {session_id}: {reason}");
                    crate::audit::record_session_timeout(&session_id, reason);
                    close();
                    return;
                }
            }
        })))
    }
}

impl Drop for SessionTimeoutSupervisor {
    fn drop(&mut self) {
        self.0.abort();
    }
}

#[cfg(test)]
mod tests;
