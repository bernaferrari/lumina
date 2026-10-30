//! Bounded read-only desktop refreshes. Input stays owned by the control loop;
//! reading catalogs must never park that loop behind compositor or icon work.
use std::collections::VecDeque;

use lumina_core::companion::{
    COMPANION_MAX_REQUEST_BYTES, CompanionActionKind, CompanionRequest, CompanionResponse,
};
use lumina_core::control::ControlMessage;
use tokio::sync::watch;
use tokio::task::JoinSet;

use crate::control::HostPermissions;
use crate::input_injection::InputInjector;

const MAX_PENDING: usize = 4;

pub(crate) struct SnapshotContext {
    pub media: watch::Sender<bool>,
    pub permissions: HostPermissions,
    pub host_policy: HostPermissions,
    pub video_available: bool,
    pub session_id: String,
}

struct Job {
    message: ControlMessage,
    context: SnapshotContext,
    notification_content: bool,
    request_id: String,
}

pub(crate) struct QueuedSnapshot {
    pub notification_content: bool,
    pub immediate_response: Option<CompanionResponse>,
}

#[derive(Default)]
pub(crate) struct SnapshotReplies {
    tasks: JoinSet<Option<CompanionResponse>>,
    queue: VecDeque<Job>,
    active_request_id: Option<String>,
}

impl SnapshotReplies {
    /// Supply a completed read through the normal production receive branch.
    /// The barrier lets an authenticated test acquire control before the read
    /// completes, without compositor work or a second outbound writer.
    #[cfg(test)]
    pub(crate) fn completed_for_test(
        response: CompanionResponse,
        ready: tokio::sync::oneshot::Receiver<()>,
    ) -> Self {
        let mut replies = Self {
            active_request_id: Some(response.request_id.clone()),
            ..Self::default()
        };
        replies.tasks.spawn(async move {
            ready.await.ok()?;
            Some(response)
        });
        replies
    }

    /// Only valid, read-only snapshots use this lane. All mutations retain
    /// the session's existing serialized dispatch, replay and input ownership.
    pub fn try_queue(
        &mut self,
        message: &ControlMessage,
        context: SnapshotContext,
    ) -> Option<QueuedSnapshot> {
        if message.kind != lumina_core::control::MSG_COMPANION_REQUEST
            || message.payload.len() > COMPANION_MAX_REQUEST_BYTES
        {
            return None;
        }
        let request: CompanionRequest = serde_json::from_slice(&message.payload).ok()?;
        if !matches!(
            request.action.kind(),
            CompanionActionKind::Snapshot | CompanionActionKind::Assets
        ) || request.correlation_id().is_err()
            || request.action.validate_wire().is_err()
        {
            return None;
        }
        let subscribed = request.action.subscribes_to_notification_content();
        let response = if self.queue.len() + self.tasks.len() >= MAX_PENDING {
            Some(CompanionResponse::rejected(
                request.request_id,
                "The computer is busy refreshing desktop details. Try again.",
            ))
        } else {
            self.queue.push_back(Job {
                message: message.clone(),
                context,
                notification_content: subscribed,
                request_id: request.request_id,
            });
            self.start_next();
            None
        };
        Some(QueuedSnapshot {
            notification_content: subscribed,
            immediate_response: response,
        })
    }

    fn start_next(&mut self) {
        if !self.tasks.is_empty() {
            return;
        }
        let Some(job) = self.queue.pop_front() else {
            return;
        };
        self.active_request_id = Some(job.request_id);
        self.tasks.spawn(async move {
            let context = job.context;
            // Snapshot authorization uses the normal dispatcher. This handle
            // stays idle: a snapshot never creates or uses a native input owner.
            let mut input = InputInjector::new();
            let mut replay =
                crate::companion_replay::CompanionReplayCache::new(&context.session_id);
            let mut subscribed = job.notification_content;
            crate::session_media::handle_companion(
                &job.message,
                &context.media,
                context.permissions,
                context.host_policy,
                context.video_available,
                &context.session_id,
                crate::session_media::companion_lease::global_registry(),
                &mut replay,
                &mut input,
                &mut subscribed,
            )
            .await
        });
    }

    /// JoinSet's receive is cancellation-safe inside the control select. Its
    /// Drop aborts outstanding jobs when the authenticated session ends; no
    /// detached task can write a delayed response into another connection.
    pub async fn next(&mut self) -> Option<CompanionResponse> {
        if self.tasks.is_empty() {
            std::future::pending::<()>().await;
        }
        let result = self.tasks.join_next().await?;
        let request_id = self
            .active_request_id
            .take()
            .expect("active snapshot request");
        self.start_next();
        match result {
            Ok(response) => response,
            Err(_) => Some(CompanionResponse::failed(
                request_id,
                "Desktop details could not be refreshed. Try again.",
            )),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn context() -> SnapshotContext {
        let (media, _) = watch::channel(false);
        let permissions = HostPermissions {
            view: false,
            input: false,
            clipboard: false,
            files: false,
            app_launch: false,
            theme: false,
            system: false,
            admin: false,
        };
        SnapshotContext {
            media,
            permissions,
            host_policy: permissions,
            video_available: false,
            session_id: "snapshot-test".into(),
        }
    }

    fn request(action: &str, id: &str) -> ControlMessage {
        ControlMessage {
            kind: lumina_core::control::MSG_COMPANION_REQUEST,
            payload: serde_json::to_vec(
                &serde_json::json!({"request_id":id, "action":{"type":action}}),
            )
            .unwrap(),
        }
    }

    #[tokio::test]
    async fn busy_snapshot_lane_never_accepts_mutations_and_remains_bounded() {
        let mut replies = SnapshotReplies::default();
        assert!(
            replies
                .try_queue(&request("remote_key", "key"), context())
                .is_none()
        );
        assert!(
            replies
                .try_queue(&request("control_lease", "lease"), context())
                .is_none()
        );
        assert!(
            replies
                .try_queue(&request("snapshot", ""), context())
                .is_none()
        );
        // A parked worker models compositor work. Queueing is synchronous and
        // never waits on it, so the control loop remains available for input.
        replies.active_request_id = Some("parked".into());
        replies.tasks.spawn(std::future::pending());
        for n in 0..MAX_PENDING - 1 {
            assert!(
                replies
                    .try_queue(&request("snapshot", &format!("read-{n}")), context())
                    .unwrap()
                    .immediate_response
                    .is_none()
            );
        }
        let overflow = replies
            .try_queue(&request("snapshot", "overflow"), context())
            .unwrap()
            .immediate_response
            .unwrap();
        assert_eq!(overflow.request_id, "overflow");
        assert!(overflow.error.is_some());
        assert_eq!(replies.tasks.len(), 1);
        assert_eq!(replies.queue.len(), MAX_PENDING - 1);
    }

    #[tokio::test]
    async fn asset_reads_use_the_read_lane_without_creating_input_work() {
        let mut replies = SnapshotReplies {
            active_request_id: Some("parked".into()),
            ..Default::default()
        };
        replies.tasks.spawn(std::future::pending());
        let queued = replies
            .try_queue(&request("assets", "icons"), context())
            .unwrap();
        assert!(queued.immediate_response.is_none());
        assert_eq!(replies.queue.len(), 1);
        assert_eq!(replies.tasks.len(), 1);
        assert!(
            replies
                .try_queue(&request("remote_key", "input"), context())
                .is_none()
        );
    }

    #[tokio::test]
    async fn worker_failure_is_correlated_and_session_drop_aborts_work() {
        let mut replies = SnapshotReplies {
            active_request_id: Some("failed-read".into()),
            ..Default::default()
        };
        replies.tasks.spawn(async {
            panic!("fixture failure");
        });
        let response = replies.next().await.unwrap();
        assert_eq!(response.request_id, "failed-read");
        assert!(response.error.is_some());
        let (started_tx, started_rx) = tokio::sync::oneshot::channel();
        let (ended_tx, ended_rx) = tokio::sync::oneshot::channel::<()>();
        replies.tasks.spawn(async move {
            let _guard = ended_tx;
            started_tx.send(()).unwrap();
            std::future::pending().await
        });
        started_rx.await.unwrap();
        drop(replies);
        assert!(
            tokio::time::timeout(std::time::Duration::from_secs(1), ended_rx)
                .await
                .unwrap()
                .is_err()
        );
    }
}
