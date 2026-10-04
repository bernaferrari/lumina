//! Bounded retry protection for authenticated semantic companion mutations.
//!
//! The cache is owned by one control loop, whose session id is minted after
//! authentication. An exact retry returns the already-computed response; it
//! never invokes a compositor operation a second time. A request id paired
//! with a different action is rejected while its entry is retained. The
//! cache intentionally does not cross reconnects: a new authenticated session
//! gets a new cache and cannot inherit an old session's mutation result.

use std::collections::VecDeque;

#[cfg(test)]
use lumina_core::companion::CompanionActionOutcome;
use lumina_core::companion::{
    CompanionActionFingerprint, CompanionCorrelationId, CompanionRequest, CompanionResponse,
};

/// Keep the replay window small enough that a long-lived viewer cannot grow
/// host memory by issuing unique request ids.
pub(crate) const MAX_REPLAY_ENTRIES: usize = 32;
/// A retry after this window is treated as a new request. Session ids are
/// still part of every key, so this expiry does not create cross-session hits.
pub(crate) const REPLAY_TTL_MILLIS: u64 = 30_000;

const REQUEST_ID_REUSE_ERROR: &str =
    "companion request id was reused with a different mutation payload";
const CACHE_SESSION_MISMATCH_ERROR: &str = "companion replay cache session mismatch";

#[derive(Debug, Clone, PartialEq, Eq)]
struct ReplayKey {
    session_id: String,
    request_id: CompanionCorrelationId,
    action: CompanionActionFingerprint,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct ReplayEntry {
    key: ReplayKey,
    response: CompanionResponse,
    expires_at_millis: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum ReplayDecision {
    /// No cached result exists; the caller may validate and execute the action.
    Execute,
    /// The action was already completed. The response may be sent as-is, but
    /// the compositor must not be invoked again.
    Replay(CompanionResponse),
    /// The correlation id is still reserved for another mutation payload.
    Reject(CompanionResponse),
}

#[derive(Debug)]
pub(crate) struct CompanionReplayCache {
    session_id: String,
    entries: VecDeque<ReplayEntry>,
}

impl CompanionReplayCache {
    pub(crate) fn new(session_id: &str) -> Self {
        Self {
            session_id: session_id.to_owned(),
            entries: VecDeque::with_capacity(MAX_REPLAY_ENTRIES),
        }
    }

    /// Inspect a mutation before dispatch. Read-only actions and lease
    /// commands are intentionally outside this cache; lease ownership remains
    /// governed by the existing lease registry.
    pub(crate) fn lookup(
        &mut self,
        session_id: &str,
        request: &CompanionRequest,
        now_millis: u64,
    ) -> ReplayDecision {
        if !is_replayable_mutation(request) {
            return ReplayDecision::Execute;
        }
        if self.session_id != session_id {
            return ReplayDecision::Reject(CompanionResponse::rejected(
                request.request_id.clone(),
                CACHE_SESSION_MISMATCH_ERROR,
            ));
        }

        self.expire(now_millis);
        let Ok(request_id) = request.correlation_id() else {
            // The control handler validates this before reaching the cache.
            // Fail closed without making the cache responsible for wire
            // validation or retaining an invalid key.
            return ReplayDecision::Execute;
        };
        let action = request.action.fingerprint();

        let Some(entry) = self.entries.iter().find(|entry| {
            entry.key.session_id == self.session_id && entry.key.request_id == request_id
        }) else {
            return ReplayDecision::Execute;
        };

        if entry.key.action == action {
            ReplayDecision::Replay(entry.response.clone())
        } else {
            ReplayDecision::Reject(CompanionResponse::rejected(
                request.request_id.clone(),
                REQUEST_ID_REUSE_ERROR,
            ))
        }
    }

    /// Record the completed handler response. Caching an error is intentional:
    /// a retry of a request whose execution outcome was uncertain must not
    /// issue a second toggle or destructive operation.
    pub(crate) fn record(
        &mut self,
        session_id: &str,
        request: &CompanionRequest,
        response: &CompanionResponse,
        now_millis: u64,
    ) {
        if !is_replayable_mutation(request) || self.session_id != session_id {
            return;
        }
        let Ok(request_id) = request.correlation_id() else {
            return;
        };
        self.expire(now_millis);
        let key = ReplayKey {
            session_id: session_id.to_owned(),
            request_id,
            action: request.action.fingerprint(),
        };

        // A caller should not record the same request twice, but replacing an
        // exact entry keeps the invariant deterministic if that changes later.
        if let Some(entry) = self.entries.iter_mut().find(|entry| entry.key == key) {
            entry.response = response.clone();
            entry.expires_at_millis = now_millis.saturating_add(REPLAY_TTL_MILLIS);
            return;
        }

        // Keep the original request-id reservation if a caller attempts to
        // record a conflicting payload; the conflict must remain rejectable.
        if self.entries.iter().any(|entry| {
            entry.key.session_id == key.session_id && entry.key.request_id == key.request_id
        }) {
            return;
        }

        if self.entries.len() >= MAX_REPLAY_ENTRIES {
            self.entries.pop_front();
        }
        self.entries.push_back(ReplayEntry {
            key,
            response: response.clone(),
            expires_at_millis: now_millis.saturating_add(REPLAY_TTL_MILLIS),
        });
    }

    fn expire(&mut self, now_millis: u64) {
        self.entries
            .retain(|entry| entry.expires_at_millis > now_millis);
    }

    #[cfg(test)]
    fn len(&self) -> usize {
        self.entries.len()
    }
}

pub(crate) fn is_replayable_mutation(request: &CompanionRequest) -> bool {
    request.action.policy().permission.requires_input_lease()
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_core::companion::CompanionAction;

    fn request(request_id: &str, action_type: &str, target: Option<&str>) -> CompanionRequest {
        CompanionRequest {
            request_id: request_id.into(),
            action: CompanionAction {
                action_type: action_type.into(),
                action_id: None,
                target: target.map(str::to_owned),
                generation: Some(7),
                revision: Some(11),
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
            },
        }
    }

    fn response(request_id: &str) -> CompanionResponse {
        CompanionResponse {
            request_id: request_id.into(),
            snapshot: None,
            error: None,
            outcome: Some(CompanionActionOutcome::Accepted),
            operation_id: None,
            limit_error: None,
            stale_destination: None,
            asset_batch: None,
        }
    }

    #[test]
    fn duplicate_mutation_replays_response_without_second_admission() {
        let mut cache = CompanionReplayCache::new("session-a");
        let request = request("request-1", "floating", None);
        let response = response("request-1");
        assert_eq!(
            cache.lookup("session-a", &request, 100),
            ReplayDecision::Execute
        );
        cache.record("session-a", &request, &response, 100);
        assert_eq!(cache.len(), 1);
        assert_eq!(
            cache.lookup("session-a", &request, 101),
            ReplayDecision::Replay(response)
        );
    }

    #[test]
    fn request_id_reuse_with_different_payload_is_rejected() {
        let mut cache = CompanionReplayCache::new("session-a");
        let original = request("request-1", "floating", None);
        cache.record("session-a", &original, &response("request-1"), 100);

        let reused = request("request-1", "fullscreen", None);
        let ReplayDecision::Reject(response) = cache.lookup("session-a", &reused, 101) else {
            panic!("request-id reuse must be rejected")
        };
        assert_eq!(response.request_id, "request-1");
        assert_eq!(response.error.as_deref(), Some(REQUEST_ID_REUSE_ERROR));
        assert_eq!(response.outcome, Some(CompanionActionOutcome::Rejected));
    }

    #[test]
    fn cache_is_bounded_and_expires_entries_at_the_deadline() {
        let mut cache = CompanionReplayCache::new("session-a");
        for index in 0..=MAX_REPLAY_ENTRIES {
            let request_id = format!("request-{index}");
            let request = request(&request_id, "workspace", Some("1"));
            cache.record("session-a", &request, &response(&request_id), 100);
        }
        assert_eq!(cache.len(), MAX_REPLAY_ENTRIES);
        assert_eq!(
            cache.lookup(
                "session-a",
                &request("request-0", "workspace", Some("1")),
                101,
            ),
            ReplayDecision::Execute
        );

        let retained = request("retained", "workspace", Some("1"));
        cache.record("session-a", &retained, &response("retained"), 100);
        assert_eq!(
            cache.lookup("session-a", &retained, 100 + REPLAY_TTL_MILLIS),
            ReplayDecision::Execute
        );
        assert_eq!(cache.len(), 0);
    }

    #[test]
    fn stale_snapshot_token_is_cached_as_a_non_replayable_result() {
        let mut cache = CompanionReplayCache::new("session-a");
        let stale = request("stale", "workspace", Some("1"));
        let rejected = CompanionResponse::rejected(
            "stale",
            "desktop state is stale; refresh the companion snapshot",
        );
        cache.record("session-a", &stale, &rejected, 100);
        assert_eq!(
            cache.lookup("session-a", &stale, 101),
            ReplayDecision::Replay(rejected)
        );
    }

    #[test]
    fn a_reconnected_session_cannot_reuse_an_old_session_cache() {
        let request = request("request-1", "floating", None);
        let mut old_session = CompanionReplayCache::new("session-old");
        old_session.record("session-old", &request, &response("request-1"), 100);

        let mut reconnected = CompanionReplayCache::new("session-new");
        assert_eq!(
            reconnected.lookup("session-new", &request, 101),
            ReplayDecision::Execute
        );
        assert_eq!(old_session.len(), 1);
    }
}
