//! Accept a new viewer while reaping prior sessions without canceling a handshake.
use std::future::Future;
use tokio::task::{JoinError, JoinSet};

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
        atomic::{AtomicUsize, Ordering},
        Arc,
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
