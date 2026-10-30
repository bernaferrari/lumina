//! Accept a new viewer while reaping prior sessions without canceling a handshake.
use lumina_transport::source_budget::{BudgetExceeded, SourceBudget};
use std::future::Future;
use tokio::task::{JoinError, JoinSet};

/// Connections that have completed TLS but not Lumina authentication
/// (including an access request waiting up to a minute for the owner).
pub(crate) const PRE_AUTH_TOTAL: usize = 32;
/// One source (IPv4 address / IPv6 /64) may hold this many of them.
pub(crate) const PRE_AUTH_PER_SOURCE: usize = 4;

/// The pre-authentication budget. It is separate from the viewer slots
/// (`--max-viewers`), which are taken only after authentication succeeds, so
/// unauthenticated peers can never lock paired devices out.
pub(crate) fn pre_auth_budget() -> SourceBudget {
    SourceBudget::new(PRE_AUTH_TOTAL, PRE_AUTH_PER_SOURCE)
}

pub(crate) fn pre_auth_rejection_reason(exceeded: BudgetExceeded) -> &'static str {
    match exceeded {
        BudgetExceeded::Total => "pre_auth_limit",
        BudgetExceeded::Source => "pre_auth_source_limit",
    }
}

pub(crate) async fn accept_while_reaping<F: Future, T: Send + 'static>(
    incoming: F,
    sessions: &mut JoinSet<T>,
    mut completed: impl FnMut(Result<T, JoinError>, bool),
) -> F::Output {
    tokio::pin!(incoming);
    loop {
        tokio::select! {
            result = &mut incoming => return result,
            result = sessions.join_next(), if !sessions.is_empty() => {
                if let Some(result) = result { completed(result, sessions.is_empty()); }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    };
    use tokio::sync::Notify;

    #[tokio::test]
    async fn session_completion_does_not_cancel_in_progress_accept() {
        let resumed = Arc::new(Notify::new());
        let mut sessions = JoinSet::new();
        sessions.spawn(async { 7 });
        let polls = AtomicUsize::new(0);
        let pending_accept = async {
            polls.fetch_add(1, Ordering::SeqCst);
            resumed.notified().await;
            42
        };
        let mut reaped = 0;
        let result = accept_while_reaping(pending_accept, &mut sessions, |result, empty| {
            assert_eq!(result.unwrap(), 7);
            assert!(empty);
            reaped += 1;
            resumed.notify_one();
        })
        .await;
        assert_eq!(result, 42);
        assert_eq!(reaped, 1);
        assert_eq!(polls.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn pre_auth_budget_is_per_source_and_separate_from_viewer_slots() {
        let viewer_slots = std::sync::Arc::new(tokio::sync::Semaphore::new(5));
        let budget = pre_auth_budget();
        let attacker: std::net::IpAddr = "203.0.113.9".parse().unwrap();
        let held: Vec<_> = (0..PRE_AUTH_PER_SOURCE)
            .map(|_| budget.try_acquire(attacker).unwrap())
            .collect();
        assert_eq!(
            budget.try_acquire(attacker).unwrap_err(),
            BudgetExceeded::Source
        );
        // Stalled unauthenticated peers consumed no viewer slot.
        assert_eq!(viewer_slots.available_permits(), 5);
        // A paired device from elsewhere still gets in and authenticates.
        let paired: std::net::IpAddr = "198.51.100.20".parse().unwrap();
        assert!(budget.try_acquire(paired).is_ok());
        assert!(viewer_slots.clone().try_acquire_owned().is_ok());
        drop(held);
        assert!(budget.try_acquire(attacker).is_ok());
    }

    #[tokio::test]
    async fn remaining_viewer_suppresses_last_viewer_policy() {
        let resumed = Arc::new(Notify::new());
        let mut sessions = JoinSet::new();
        sessions.spawn(async { 1 });
        sessions.spawn(std::future::pending::<i32>());
        accept_while_reaping(resumed.notified(), &mut sessions, |result, empty| {
            assert_eq!(result.unwrap(), 1);
            assert!(!empty);
            resumed.notify_one();
        })
        .await;
    }
}
