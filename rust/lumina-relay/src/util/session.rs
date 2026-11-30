//! Session admission, persistence, restart hydration, and queue promotion.

use crate::state::{
    AppState, LiveSession, MAX_OPEN_SESSIONS, MAX_SESSIONS_PER_DEVICE, PromotedSession,
    RelayEphemeralState, SESSION_UNSIGNALED_TOUCH_GRACE_SEC, SessionCredentials, SessionLogEntry,
    SessionPhase,
};
use crate::store::{SessionRecord, StoreResult};

use super::network::hash_viewer_ip;
use super::now_epoch;

/// Pending enumeration gives an unsignaled invitation a short admission grace.
pub fn touch_session_unless_ghost(state: &AppState, session_id: &str) -> bool {
    let now = now_epoch();
    let mut e = state.ephemeral.write();
    let Some(session) = e.session_mut(session_id) else {
        return false;
    };
    if session.signaled || now - session.created_at > SESSION_UNSIGNALED_TOUCH_GRACE_SEC {
        return false;
    }
    session.last_activity = now;
    true
}

/// Refusal from [`reserve_session`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionRefusal {
    /// The device already has [`MAX_SESSIONS_PER_DEVICE`] open sessions.
    DeviceCap,
    /// The relay already holds [`MAX_OPEN_SESSIONS`] open sessions.
    RelayCap,
}

/// Open sessions currently bound to `device_id`.
pub fn device_session_count(e: &RelayEphemeralState, device_id: &str) -> usize {
    e.sessions
        .values()
        .filter(|session| session.occupies_slot() && session.device_id == device_id)
        .count()
}

/// Reserve a freshly minted session without exposing its credentials, unless
/// the device already has [`MAX_SESSIONS_PER_DEVICE`] open sessions or the
/// relay [`MAX_OPEN_SESSIONS`]. The caps are checked under the caller's write
/// guard, so concurrent openers cannot overshoot them.
pub fn reserve_session(
    e: &mut RelayEphemeralState,
    session_id: &str,
    device_id: &str,
    credentials: &SessionCredentials,
    transport: &str,
    now: f64,
) -> Result<(), SessionRefusal> {
    if e.sessions.len() >= MAX_OPEN_SESSIONS {
        return Err(SessionRefusal::RelayCap);
    }
    if device_session_count(e, device_id) >= MAX_SESSIONS_PER_DEVICE {
        return Err(SessionRefusal::DeviceCap);
    }
    e.sessions.insert(
        session_id.to_string(),
        LiveSession {
            device_id: device_id.to_string(),
            credentials: credentials.clone(),
            transport: transport.to_string(),
            phase: SessionPhase::Opening,
            created_at: now,
            last_activity: now,
            signaled: false,
            e2ee_secret: None,
            room: None,
        },
    );
    Ok(())
}

/// Remove a retired or failed admission.
pub fn forget_session(e: &mut RelayEphemeralState, session_id: &str) {
    e.sessions.remove(session_id);
    // A ledger lookup that started before this close must read it again.
    e.eviction_revision = e.eviction_revision.wrapping_add(1);
}

/// Durably record a reserved session and publish it after commit:
/// the ledger row and its session-history entry are written in one
/// transaction. On failure the reservation is rolled back, so a request whose
/// write failed never leaves a phantom session behind (and the caller answers
/// 5xx instead of a success the relay cannot honour after a restart).
pub async fn persist_session(
    state: &AppState,
    session_id: &str,
    device_id: &str,
    credentials: &SessionCredentials,
    transport: &str,
    viewer_ip: &str,
) -> StoreResult<()> {
    let now = now_epoch();
    let entry = SessionLogEntry {
        timestamp: now,
        device_id: device_id.to_string(),
        viewer_ip_hash: hash_viewer_ip(viewer_ip),
        session_id: session_id.to_string(),
        transport: transport.to_string(),
        started_at: now,
        ended_at: None,
        notes: String::new(),
        tags: Vec::new(),
    };
    let creds = credentials.clone();
    let written = state
        .db(move |s| {
            let written = s
                .store
                .insert_session_with_log(&creds.viewer, &creds.host, &entry);
            let mut ephemeral = s.ephemeral.write();
            if written.is_ok() {
                ephemeral.publish_open(&entry.session_id);
            } else {
                forget_session(&mut ephemeral, &entry.session_id);
            }
            written
        })
        .await;
    if let Err(error) = &written {
        tracing::error!(session_id, "failed to persist new session: {error}");
        forget_session(&mut state.ephemeral.write(), session_id);
    }
    written
}

/// Rebuild the in-memory session auth cache from durable open session rows.
///
/// After a process restart the SQLite `sessions` table still holds live tokens,
/// but `RelayEphemeralState` starts empty — without this, every in-flight
/// viewer loses signal/heartbeat auth until they reconnect. Signaling rooms and
/// rate buckets intentionally stay empty (they are not durable).
pub fn hydrate_open_sessions(state: &AppState) -> StoreResult<usize> {
    let mut open = state.store.list_open_sessions()?;
    if open.is_empty() {
        return Ok(0);
    }
    // Rows written before signaling roles have no host token: mint one now
    // so the host's next pending poll receives a host-role credential.
    for row in open.iter_mut().filter(|row| row.host_token.is_empty()) {
        let candidate = uuid::Uuid::new_v4().to_string();
        if let Some(host_token) = state
            .store
            .ensure_session_host_token(&row.session_id, &candidate)?
        {
            row.host_token = host_token;
        }
    }
    let now = now_epoch();
    let mut e = state.ephemeral.write();
    let mut n = 0usize;
    for row in open {
        let id = row.session_id.clone();
        let activity = if row.signaled {
            now
        } else {
            row.started_at.max(0.0).min(now)
        };
        e.sessions.insert(id, hydrate_session(row, activity, now));
        n += 1;
    }
    Ok(n)
}

pub(super) fn hydrate_session(row: SessionRecord, activity: f64, now: f64) -> LiveSession {
    LiveSession {
        device_id: row.device_id,
        credentials: SessionCredentials {
            viewer: row.token,
            host: row.host_token,
        },
        transport: row.transport,
        phase: SessionPhase::Open,
        created_at: row.started_at.max(0.0).min(now),
        last_activity: activity,
        signaled: row.signaled,
        e2ee_secret: None,
        room: None,
    }
}

/// When a device has no active session, promote the head of its connection
/// queue into a live session. The promoted viewer retrieves its credentials on
/// the next `GET /v1/devices/{id}/queue` poll (then the entry is consumed).
///
/// Blocking (writes SQLite): call it from the blocking pool. The durable rows
/// are written before the session becomes visible; if that write fails the
/// viewer is put back at the head of its queue and the error is returned.
pub fn promote_queued_viewer(state: &AppState, device_id: &str) -> StoreResult<()> {
    let now = now_epoch();
    let session_id = uuid::Uuid::new_v4().to_string();
    let credentials = SessionCredentials::mint();
    let (viewer, transport) = {
        let mut e = state.ephemeral.write();
        if device_session_count(&e, device_id) != 0 {
            return Ok(());
        }
        let Some(head) = e
            .viewer_queues
            .get(device_id)
            .and_then(|queue| queue.first())
        else {
            return Ok(());
        };
        let transport = if head.transport.is_empty() {
            "WEBRTC".into()
        } else {
            head.transport.clone()
        };
        if reserve_session(
            &mut e,
            &session_id,
            device_id,
            &credentials,
            &transport,
            now,
        )
        .is_err()
        {
            return Ok(());
        }
        let Some(queue) = e.viewer_queues.get_mut(device_id) else {
            forget_session(&mut e, &session_id);
            return Ok(());
        };
        if queue.is_empty() {
            e.viewer_queues.remove(device_id);
            forget_session(&mut e, &session_id);
            return Ok(());
        }
        let viewer = queue.remove(0);
        if queue.is_empty() {
            e.viewer_queues.remove(device_id);
        }
        (viewer, transport)
    };
    let entry = SessionLogEntry {
        timestamp: now,
        device_id: device_id.to_string(),
        viewer_ip_hash: viewer.viewer_ip_hash.clone(),
        session_id: session_id.clone(),
        transport,
        started_at: now,
        ended_at: None,
        notes: String::new(),
        tags: Vec::new(),
    };
    let written =
        state
            .store
            .insert_session_with_log(&credentials.viewer, &credentials.host, &entry);
    let mut e = state.ephemeral.write();
    if let Err(error) = written {
        forget_session(&mut e, &session_id);
        e.viewer_queues
            .entry(device_id.to_string())
            .or_default()
            .insert(0, viewer);
        return Err(error);
    }
    e.publish_open(&session_id);
    let viewer_id = viewer.viewer_id;
    e.promoted_viewers.insert(
        viewer_id.clone(),
        PromotedSession {
            session_id,
            token: credentials.viewer,
            viewer_token: viewer.token,
            promoted_at: now,
        },
    );
    tracing::info!("promoted queued viewer {viewer_id} for device {device_id}");
    Ok(())
}
