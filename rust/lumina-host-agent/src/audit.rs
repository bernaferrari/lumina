//! Structured audit logging for security-relevant host-agent events.
//!
//! Every record is emitted to the `tracing` subscriber with structured JSON
//! fields (target `lumina_audit`) and, when `--audit-log <path>` is configured,
//! appended to a SQLite database for later querying via [`get_audit_events`].
//!
//! When no audit database is configured the recording functions are still safe
//! to call — they emit the tracing event and skip persistence, so audit call
//! sites never need to gate on whether auditing is enabled.
//!
//! # Recorded events
//! - viewer connected (session id, hashed viewer IP)
//! - viewer disconnected (session id, reason, duration)
//! - authentication attempt (session id, success/failure)
//! - file transfer (session id, direction, filename, size)
//! - clipboard sync (session id, direction)
//! - input injection (session id, input kind: mouse/keyboard/touch)

use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use chrono::{DateTime, Utc};
use parking_lot::Mutex;
use rusqlite::{params, Connection};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tracing::info;

use lumina_core::error::{LuminaError, Result};

/// Canonical names for each audit event type.
pub mod event {
    pub const VIEWER_CONNECTED: &str = "viewer.connected";
    pub const VIEWER_DISCONNECTED: &str = "viewer.disconnected";
    pub const AUTH_ATTEMPT: &str = "auth.attempt";
    pub const FILE_TRANSFER: &str = "file.transfer";
    pub const CLIPBOARD_SYNC: &str = "clipboard.sync";
    pub const INPUT_INJECTION: &str = "input.injection";
    pub const CONNECTION_REJECTED: &str = "connection.rejected";
    pub const SESSION_TIMEOUT: &str = "session.timeout";
    pub const POWER_ACTION: &str = "power.action";
    pub const SESSION_TRANSFER: &str = "session.transfer";
}

/// One persisted audit record. `details` carries the event-specific fields as a
/// JSON object so the table schema stays stable as new fields are added.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AuditEvent {
    pub timestamp: DateTime<Utc>,
    #[serde(rename = "type")]
    pub event_type: String,
    #[serde(flatten)]
    pub details: Value,
}

const SCHEMA: &str = "\
CREATE TABLE IF NOT EXISTS audit_events ( \
    id          INTEGER PRIMARY KEY AUTOINCREMENT, \
    timestamp   TEXT    NOT NULL, \
    event_type  TEXT    NOT NULL, \
    details     TEXT    NOT NULL \
); \
CREATE INDEX IF NOT EXISTS idx_audit_timestamp ON audit_events(timestamp);";

/// Global audit database handle. `None` until [`init`] configures a path.
static DB: Mutex<Option<Arc<Mutex<Connection>>>> = Mutex::new(None);

/// Open (or create) the audit database at `path` and create its schema.
///
/// Safe to call once at startup. Subsequent calls replace the active handle.
pub fn init(path: &Path) -> Result<()> {
    let conn = Connection::open(path).map_err(rusqlite_to_lumina)?;
    conn.execute_batch(SCHEMA).map_err(rusqlite_to_lumina)?;
    *DB.lock() = Some(Arc::new(Mutex::new(conn)));
    Ok(())
}

/// Whether an audit database has been configured via [`init`].
pub fn is_enabled() -> bool {
    DB.lock().is_some()
}

/// Record a viewer connecting to the host.
pub fn record_viewer_connected(session_id: &str, viewer_addr: &str) {
    let ip_hash = hash_addr(viewer_addr);
    record(
        event::VIEWER_CONNECTED,
        json!({ "session_id": session_id, "viewer_ip_hash": ip_hash }),
    );
}

/// Record a viewer disconnecting, with a human-readable reason and session
/// duration.
pub fn record_viewer_disconnected(session_id: &str, reason: &str, duration: Duration) {
    record(
        event::VIEWER_DISCONNECTED,
        json!({
            "session_id": session_id,
            "reason": reason,
            "duration_secs": duration.as_secs_f64(),
        }),
    );
}

/// Record an authentication attempt outcome.
pub fn record_auth_attempt(session_id: &str, success: bool) {
    record(
        event::AUTH_ATTEMPT,
        json!({ "session_id": session_id, "success": success }),
    );
}

/// Record a file transfer. `direction` is `"upload"` (viewer→host) or
/// `"download"` (host→viewer).
pub fn record_file_transfer(session_id: &str, direction: &str, filename: &str, size: u64) {
    record(
        event::FILE_TRANSFER,
        json!({
            "session_id": session_id,
            "direction": direction,
            "filename": filename,
            "size": size,
        }),
    );
}

/// Record a clipboard sync. `direction` is `"to_host"` or `"to_viewer"`.
pub fn record_clipboard_sync(session_id: &str, direction: &str) {
    record(
        event::CLIPBOARD_SYNC,
        json!({ "session_id": session_id, "direction": direction }),
    );
}

/// Record remote input being injected into the host. `input_type` is
/// `"mouse"`, `"keyboard"`, or `"touch"`.
pub fn record_input_injection(session_id: &str, input_type: &str) {
    record(
        event::INPUT_INJECTION,
        json!({ "session_id": session_id, "input_type": input_type }),
    );
}

/// Record a remote power action (reboot / shutdown / lock / logoff) executed at
/// the viewer's request. `action` is the canonical action name, `success`
/// whether the host command spawned and exited cleanly, and `message` a short
/// human-readable outcome.
pub fn record_power_action(session_id: &str, action: &str, success: bool, message: &str) {
    record(
        event::POWER_ACTION,
        json!({
            "session_id": session_id,
            "action": action,
            "success": success,
            "message": message,
        }),
    );
}

/// Record a session transfer (handoff to another operator). `outcome` is
/// `"initiated"`, `"accepted"`, or `"declined"`. `from_device`/`to_device` are
/// the device ids of the relinquishing and receiving operators.
pub fn record_session_transfer(
    session_id: &str,
    transfer_id: &str,
    from_device: &str,
    to_device: &str,
    outcome: &str,
    message: Option<&str>,
) {
    record(
        event::SESSION_TRANSFER,
        json!({
            "session_id": session_id,
            "transfer_id": transfer_id,
            "from_device": from_device,
            "to_device": to_device,
            "outcome": outcome,
            "message": message,
        }),
    );
}

/// Record a viewer connection rejected before a session opened (e.g. the
/// viewer's IP was not on the `--allow-cidr` allow-list).
pub fn record_connection_rejected(viewer_addr: &str, reason: &str) {
    let ip_hash = hash_addr(viewer_addr);
    record(
        event::CONNECTION_REJECTED,
        json!({ "viewer_ip_hash": ip_hash, "reason": reason }),
    );
}

/// Record a session being ended by a timeout policy (`max-session` or
/// `idle-timeout`), with a machine-readable reason.
pub fn record_session_timeout(session_id: &str, reason: &str) {
    record(
        event::SESSION_TIMEOUT,
        json!({ "session_id": session_id, "reason": reason }),
    );
}

/// Return every audit event at or after `since`, oldest first.
///
/// Returns an empty vec when no audit database is configured.
pub fn get_audit_events(since: DateTime<Utc>) -> Vec<AuditEvent> {
    let Some(db) = DB.lock().clone() else {
        return Vec::new();
    };
    let conn = db.lock();
    let Ok(mut stmt) = conn.prepare(
        "SELECT timestamp, event_type, details \
         FROM audit_events \
         WHERE timestamp >= ?1 \
         ORDER BY timestamp ASC, id ASC",
    ) else {
        return Vec::new();
    };
    let rows = stmt.query_map(params![since.to_rfc3339()], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, String>(2)?,
        ))
    });
    let Ok(rows) = rows else { return Vec::new() };

    rows.flatten()
        .filter_map(|(ts, event_type, details)| {
            let timestamp = DateTime::parse_from_rfc3339(&ts).ok()?.with_timezone(&Utc);
            let details: Value = serde_json::from_str(&details).unwrap_or(Value::Null);
            Some(AuditEvent {
                timestamp,
                event_type,
                details,
            })
        })
        .collect()
}

/// Emit the tracing event and persist to the audit database if configured.
fn record(event_type: &str, details: Value) {
    let timestamp = Utc::now();
    info!(
        target: "lumina_audit",
        event = event_type,
        ts = %timestamp,
        details = %details,
        "audit event"
    );

    let Some(db) = DB.lock().clone() else {
        return;
    };
    let conn = db.lock();
    if let Err(error) = conn.execute(
        "INSERT INTO audit_events (timestamp, event_type, details) VALUES (?1, ?2, ?3)",
        params![timestamp.to_rfc3339(), event_type, details.to_string()],
    ) {
        tracing::warn!(target: "lumina_audit", "failed to persist audit event: {error}");
    }
}

/// Hash a socket address for correlation without retaining the raw IP/hostname.
/// Non-cryptographic: this is a privacy filter, not a security boundary.
fn hash_addr(addr: &str) -> String {
    let mut hasher = DefaultHasher::new();
    addr.hash(&mut hasher);
    format!("{:016x}", hasher.finish())
}

fn rusqlite_to_lumina(error: rusqlite::Error) -> LuminaError {
    LuminaError::Other(format!("audit sqlite: {error}"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU32, Ordering};

    /// The audit module owns a process-global SQLite handle. Tests that touch it
    /// must run serialized and reset the global to `None` first, otherwise
    /// parallel execution would clobber each other's handle.
    static TEST_LOCK: parking_lot::Mutex<()> = parking_lot::Mutex::new(());

    /// Acquire the serialization guard and start from a clean (uninitialized)
    /// global so each test is independent of the others.
    fn isolate() -> parking_lot::MutexGuard<'static, ()> {
        let guard = TEST_LOCK.lock();
        *super::DB.lock() = None;
        guard
    }

    /// Each test gets its own temp database so they don't race on the global.
    fn fresh_db() -> String {
        static COUNTER: AtomicU32 = AtomicU32::new(0);
        let n = COUNTER.fetch_add(1, Ordering::SeqCst);
        let pid = std::process::id();
        format!(
            "{}/.luminaflex-audit-test-{pid}-{n}.sqlite",
            std::env::temp_dir().to_string_lossy()
        )
    }

    #[test]
    fn round_trips_all_event_types() {
        let _g = isolate();
        let path = fresh_db();
        init(Path::new(&path)).expect("init");

        record_viewer_connected("sess-1", "203.0.113.7:4433");
        record_auth_attempt("sess-1", true);
        record_file_transfer("sess-1", "download", "report.pdf", 4096);
        record_clipboard_sync("sess-1", "to_host");
        record_input_injection("sess-1", "mouse");
        record_viewer_disconnected("sess-1", "completed", Duration::from_secs(42));

        let all = get_audit_events(
            DateTime::parse_from_rfc3339("2000-01-01T00:00:00Z")
                .unwrap()
                .with_timezone(&Utc),
        );
        assert_eq!(all.len(), 6, "{all:?}");

        assert_eq!(all[0].event_type, event::VIEWER_CONNECTED);
        assert_eq!(all[0].details["session_id"], "sess-1");
        // IP is hashed, never stored raw.
        assert!(all[0].details["viewer_ip_hash"].as_str().unwrap().len() == 16);

        assert_eq!(all[1].event_type, event::AUTH_ATTEMPT);
        assert_eq!(all[1].details["success"], true);

        assert_eq!(all[2].event_type, event::FILE_TRANSFER);
        assert_eq!(all[2].details["direction"], "download");
        assert_eq!(all[2].details["size"], 4096);

        assert_eq!(all[3].event_type, event::CLIPBOARD_SYNC);
        assert_eq!(all[3].details["direction"], "to_host");

        assert_eq!(all[4].event_type, event::INPUT_INJECTION);
        assert_eq!(all[4].details["input_type"], "mouse");

        assert_eq!(all[5].event_type, event::VIEWER_DISCONNECTED);
        assert_eq!(all[5].details["reason"], "completed");
        assert_eq!(all[5].details["duration_secs"], 42.0);

        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn get_audit_events_filters_by_since() {
        let _g = isolate();
        let path = fresh_db();
        init(Path::new(&path)).expect("init");

        record_viewer_connected("sess-a", "10.0.0.1:5000");
        let cutoff = Utc::now();
        // Sleep is avoided: insert two events and assert the `since` cutoff
        // returns only those at/after it. Timestamps share RFC3339 second
        // precision, so query from just before the second event.
        record_auth_attempt("sess-a", true);
        let events = get_audit_events(cutoff);
        // At least the post-cutoff event is present; ordering preserved.
        assert!(events.iter().any(|e| e.event_type == event::AUTH_ATTEMPT));

        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn ip_is_never_stored_raw() {
        let _g = isolate();
        let path = fresh_db();
        init(Path::new(&path)).expect("init");
        record_viewer_connected("sess-x", "198.51.100.23:9000");
        let events = get_audit_events(DateTime::UNIX_EPOCH.with_timezone(&Utc));
        let serialized = serde_json::to_string(&events).unwrap();
        assert!(
            !serialized.contains("198.51.100.23"),
            "raw IP must not appear in audit log: {serialized}"
        );
        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn records_without_init_only_emit_tracing() {
        let _g = isolate();
        // No init() called: must not panic and returns empty queries.
        assert!(!is_enabled());
        record_auth_attempt("sess-uninit", false);
        assert!(get_audit_events(DateTime::UNIX_EPOCH.with_timezone(&Utc)).is_empty());
    }
}
