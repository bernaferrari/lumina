//! Configured limits belong to the session, independently of media backpressure.
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;

use lumina_transport::quic::QuicConnection;

/// Dropping a retired session stops its timer; the captured connection can
/// never close a replacement session or an unrelated viewer.
pub(crate) struct SessionTimeoutSupervisor(tokio::task::JoinHandle<()>);

impl SessionTimeoutSupervisor {
    pub(crate) fn start(
        connection: QuicConnection,
        session_id: String,
        session_start_millis: u64,
        last_input: Arc<AtomicU64>,
        max_session_millis: Option<u64>,
        idle_timeout_millis: Option<u64>,
    ) -> Option<Self> {
        if max_session_millis.is_none() && idle_timeout_millis.is_none() {
            return None;
        }
        Some(Self(tokio::spawn(async move {
            let mut ticker = tokio::time::interval(Duration::from_secs(1));
            ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
            loop {
                ticker.tick().await;
                if connection.is_closed() {
                    return;
                }
                if let Some(reason) = crate::check_session_timeouts(
                    session_start_millis,
                    last_input.load(Ordering::Relaxed),
                    max_session_millis,
                    idle_timeout_millis,
                ) {
                    tracing::warn!("disconnecting {session_id}: {reason}");
                    crate::audit::record_session_timeout(&session_id, reason);
                    connection.close(0, b"session_timeout");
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
