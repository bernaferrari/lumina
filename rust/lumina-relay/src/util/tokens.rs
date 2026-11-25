//! Bearer token parsing, constant-time comparison, and device/session auth
//! validation.

use axum::http::HeaderMap;

use crate::state::{AppState, SessionCredentials, SessionPhase, SessionRole};
use crate::store::StoreResult;

use super::now_epoch;
use super::session::hydrate_session;

/// Constant-time byte comparison so token material is not leaked via timing.
pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    let len_eq = a.len() == b.len();
    let n = a.len().min(b.len());
    let mut diff: u8 = if len_eq { 0 } else { 1 };
    for i in 0..n {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

/// Extract an RFC 6750 bearer credential from the Authorization header.
/// Tokens in URL query strings are intentionally unsupported because URLs are
/// routinely retained by access logs, browser history, and monitoring tools.
pub fn bearer_token(headers: &HeaderMap) -> Option<&str> {
    headers
        .get(axum::http::header::AUTHORIZATION)?
        .to_str()
        .ok()?
        .strip_prefix("Bearer ")
        .map(str::trim)
        .filter(|token| !token.is_empty())
}

/// Validate a device owner bearer token (constant-time). Empty stored or
/// supplied tokens never match.
pub fn device_token_matches(stored: &str, supplied: &str) -> bool {
    let supplied = supplied.trim();
    !stored.is_empty()
        && !supplied.is_empty()
        && constant_time_eq(stored.as_bytes(), supplied.as_bytes())
}

/// Outcome of the in-memory half of a session-token check.
enum CachedToken {
    Valid(SessionRole),
    Invalid,
    Unknown(u64),
}

fn check_cached_token(state: &AppState, session_id: &str, token: &str) -> CachedToken {
    // Read lock only: a wrong or unknown token must never take the write lock.
    let e = state.ephemeral.read();
    let Some(session) = e.sessions.get(session_id) else {
        return CachedToken::Unknown(e.eviction_revision);
    };
    if session.phase != SessionPhase::Open {
        return CachedToken::Invalid;
    }
    match session_role(&session.credentials, token) {
        Some(role) => CachedToken::Valid(role),
        None if session.credentials.host.is_empty() => CachedToken::Unknown(e.eviction_revision),
        None => CachedToken::Invalid,
    }
}

fn session_role(credentials: &SessionCredentials, token: &str) -> Option<SessionRole> {
    let viewer_ok = constant_time_eq(credentials.viewer.as_bytes(), token.as_bytes());
    let host_ok = constant_time_eq(credentials.host.as_bytes(), token.as_bytes());
    match (viewer_ok, host_ok) {
        (true, false) => Some(SessionRole::Viewer),
        (false, true) => Some(SessionRole::Host),
        _ => None,
    }
}

/// Validate a session bearer token of either role.
///
/// See [`validate_session_role`]; this is the role-agnostic form used by the
/// endpoints both sides may call (signal reads, ICE servers, close, status).
pub async fn validate_session_token(
    state: &AppState,
    session_id: &str,
    token: &str,
) -> StoreResult<bool> {
    Ok(validate_session_role(state, session_id, token)
        .await?
        .is_some())
}

/// Validate a session bearer token and report which side holds it.
///
/// Every session has two tokens: the viewer token (returned to whoever opened
/// the session) and the host token (returned only to the host device's
/// authenticated pending poll). Fast path: the in-memory auth cache, checked
/// under a *read* lock; the write lock is taken only after a token matched, to
/// refresh activity. A session that is cached with different tokens is
/// rejected without touching SQLite. Slow path (cache miss, e.g. after a
/// restart): the durable ledger, read on the blocking pool; on success the
/// in-memory session is rehydrated so later signal polls stay hot. A ledger
/// row that predates host tokens gets one minted here.
pub async fn validate_session_role(
    state: &AppState,
    session_id: &str,
    token: &str,
) -> StoreResult<Option<SessionRole>> {
    if session_id.is_empty() || token.is_empty() {
        return Ok(None);
    }
    loop {
        let revision = match check_cached_token(state, session_id, token) {
            CachedToken::Valid(role) => {
                let mut e = state.ephemeral.write();
                let Some(session) = e.session_mut(session_id) else {
                    return Ok(None);
                };
                if session_role(&session.credentials, token) != Some(role) {
                    return Ok(None);
                }
                session.last_activity = now_epoch();
                return Ok(Some(role));
            }
            CachedToken::Invalid => return Ok(None),
            CachedToken::Unknown(revision) => revision,
        };
        let sid = session_id.to_string();
        let Some(mut row) = state.db(move |s| s.store.get_session(&sid)).await? else {
            return Ok(None);
        };
        if row.ended_at.is_some() {
            return Ok(None);
        }
        if row.host_token.is_empty() {
            let (sid, candidate) = (session_id.to_string(), uuid::Uuid::new_v4().to_string());
            match state
                .db(move |s| s.store.ensure_session_host_token(&sid, &candidate))
                .await?
            {
                Some(host_token) => row.host_token = host_token,
                None => return Ok(None),
            }
        }
        let viewer_ok = constant_time_eq(row.token.as_bytes(), token.as_bytes());
        let host_ok = constant_time_eq(row.host_token.as_bytes(), token.as_bytes());
        let role = match (viewer_ok, host_ok) {
            (true, false) => SessionRole::Viewer,
            (false, true) => SessionRole::Host,
            _ => return Ok(None),
        };
        let now = now_epoch();
        let mut e = state.ephemeral.write();
        if e.sessions
            .get(session_id)
            .is_some_and(|session| session.phase != SessionPhase::Open)
        {
            return Ok(None);
        }
        // A durable close may have committed since the ledger lookup.
        if revision != e.eviction_revision {
            continue;
        }
        match e.sessions.entry(session_id.to_string()) {
            std::collections::hash_map::Entry::Occupied(mut entry) => {
                let session = entry.get_mut();
                if session.credentials.host.is_empty() && session.credentials.viewer == row.token {
                    session.credentials.host = row.host_token;
                }
                if session_role(&session.credentials, token) != Some(role) {
                    return Ok(None);
                }
                session.last_activity = now;
            }
            std::collections::hash_map::Entry::Vacant(entry) => {
                entry.insert(hydrate_session(row, now, now));
            }
        }
        return Ok(Some(role));
    }
}

/// Resolve the caller's device id from a device token OR a session token.
/// Returns `Some(device_id)` on success, `None` when unauthenticated.
pub async fn resolve_authed_device(
    state: &AppState,
    device_id: Option<&str>,
    session_id: Option<&str>,
    token: Option<&str>,
) -> StoreResult<Option<String>> {
    let Some(token) = token.map(str::trim).filter(|t| !t.is_empty()) else {
        return Ok(None);
    };
    if let Some(sid) = session_id.map(str::trim).filter(|s| !s.is_empty()) {
        if validate_session_token(state, sid, token).await? {
            return Ok(state
                .ephemeral
                .read()
                .session(sid)
                .map(|session| session.device_id.clone()));
        }
        return Ok(None);
    }
    if let Some(did) = device_id.map(str::trim).filter(|s| !s.is_empty()) {
        let lookup = did.to_string();
        if let Some(record) = state.db(move |s| s.store.get_device(&lookup)).await?
            && device_token_matches(&record.token, token)
        {
            return Ok(Some(did.to_string()));
        }
    }
    Ok(None)
}
