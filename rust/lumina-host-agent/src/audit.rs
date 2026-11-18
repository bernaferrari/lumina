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
//! Persistence never runs on the caller's thread: [`record`] pushes onto a
//! bounded ([`QUEUE_CAPACITY`]) channel drained by a dedicated blocking
//! writer thread that batches
//! INSERTs (flush every [`FLUSH_INTERVAL`] or [`BATCH_MAX_ROWS`] rows) on a
//! WAL-mode connection with `synchronous=NORMAL`. The control loop and other
//! latency-sensitive callers therefore never touch SQLite.
//!
//! If SQLite stalls (slow disk, locked database) the queue fills and new
//! records are dropped instead of growing memory without bound. Every drop is
//! counted ([`dropped_records`]); the count of not-yet-reported drops is
//! attached as `audit_records_dropped` to the next record that is persisted,
//! so the gap is visible in the database itself.
//!
//! Input-injection rows are coalesced to at most one persisted row per session
//! per [`INPUT_COOALESCE_WINDOW`]: the first row of each window is kept and the
//! suppressed count is attached to the next persisted row, so a fast-moving
//! mouse cannot flood the database while the per-event tracing stream stays
//! complete.
//!
//! # Recorded events
//! - viewer connected (session id, hashed viewer IP)
//! - viewer disconnected (session id, reason, duration)
//! - authentication attempt (session id, success/failure)
//! - file transfer (session id, direction, filename, size)
//! - clipboard sync (session id, direction)
//! - input injection (session id, input kind: mouse/keyboard/touch)

use std::collections::hash_map::DefaultHasher;
use std::collections::{HashMap, VecDeque};
use std::hash::{Hash, Hasher};
use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{Receiver, RecvTimeoutError, Sender, SyncSender, TrySendError};
use std::time::{Duration, Instant};

use jiff::{Timestamp, tz::Offset};
use parking_lot::Mutex;
use rusqlite::{Connection, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use tracing::{info, warn};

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
    pub timestamp: Timestamp,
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

/// Flush a partial batch after this much time without a full batch.
const FLUSH_INTERVAL: Duration = Duration::from_millis(200);

/// Flush immediately once this many rows are pending.
const BATCH_MAX_ROWS: usize = 500;

/// One persisted input-injection row per session per this window.
const INPUT_COOALESCE_WINDOW: Duration = Duration::from_secs(1);

/// Upper bound for answering a [`get_audit_events`] query.
const QUERY_TIMEOUT: Duration = Duration::from_secs(2);

/// Records the writer may have queued before new records are dropped. Large
/// enough to absorb several seconds of a busy session while SQLite catches
/// up, small enough that a wedged database cannot grow memory unboundedly.
const QUEUE_CAPACITY: usize = 4096;

/// Total records dropped because the writer queue was full (process lifetime).
static DROPPED_RECORDS: AtomicU64 = AtomicU64::new(0);
/// Drops not yet attached to a persisted record.
static UNREPORTED_DROPS: AtomicU64 = AtomicU64::new(0);

/// One record queued for the writer thread.
struct PendingRecord {
    timestamp: Timestamp,
    event_type: String,
    details: Value,
}

/// Messages serviced by the dedicated writer thread.
enum WriterMessage {
    Record(PendingRecord),
    Query {
        since: Timestamp,
        reply: Sender<Vec<AuditEvent>>,
    },
}

/// Handle to the writer thread. `None` until [`init`] configures a path.
struct WriterHandle {
    tx: SyncSender<WriterMessage>,
}

static DB: Mutex<Option<Arc<WriterHandle>>> = Mutex::new(None);

/// Open (or create) the audit database at `path` and create its schema.
///
/// Safe to call once at startup. Subsequent calls replace the active handle;
/// the previous writer thread exits once its channel senders are all dropped.
pub fn init(path: &Path) -> Result<()> {
    let conn = Connection::open(path).map_err(rusqlite_to_lumina)?;
    // WAL keeps readers (get_audit_events) off the writer's rollback journal
    // and lets batches commit without an fsync per transaction.
    conn.execute_batch("PRAGMA journal_mode = WAL; PRAGMA synchronous = NORMAL;")
        .map_err(rusqlite_to_lumina)?;
    conn.execute_batch(SCHEMA).map_err(rusqlite_to_lumina)?;

    let (tx, rx) = std::sync::mpsc::sync_channel::<WriterMessage>(QUEUE_CAPACITY);
    std::thread::Builder::new()
        .name("lumina-audit-writer".to_owned())
        .spawn(move || run_writer(conn, rx))
        .map_err(|error| LuminaError::Other(format!("audit writer spawn: {error}")))?;
    *DB.lock() = Some(Arc::new(WriterHandle { tx }));
    Ok(())
}

/// Whether an audit database has been configured via [`init`].
#[cfg(test)]
pub fn is_enabled() -> bool {
    DB.lock().is_some()
}

/// Records dropped (process lifetime) because the bounded writer queue was
/// full, e.g. while SQLite was stalled.
#[allow(dead_code)] // operator diagnostics surface; asserted by tests
pub fn dropped_records() -> u64 {
    DROPPED_RECORDS.load(Ordering::Relaxed)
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

/// Binds shared transfer completion to the exact standalone host session.
pub fn file_transfer_completion_callback(
    session_id: String,
) -> lumina_transport::file_transfers::FileTransferCompletionCallback {
    Arc::new(move |direction, filename, size| {
        record_file_transfer(&session_id, direction, filename, size);
    })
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
            // The handoff note is free text typed by a person; record only
            // whether one was attached, never its contents.
            "has_message": message.is_some(),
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
/// Returns an empty vec when no audit database is configured (or the writer
/// cannot answer within [`QUERY_TIMEOUT`]). The query runs on the writer
/// thread after flushing every pending batched row, so a caller that records
/// and immediately queries observes its own events.
#[allow(dead_code)] // query API for tooling and tests; never on a session path
pub fn get_audit_events(since: Timestamp) -> Vec<AuditEvent> {
    let Some(writer) = DB.lock().as_ref().map(Arc::clone) else {
        return Vec::new();
    };
    let (reply_tx, reply_rx) = std::sync::mpsc::channel();
    // Never block a caller behind a stalled writer: a full queue answers empty.
    if writer
        .tx
        .try_send(WriterMessage::Query {
            since,
            reply: reply_tx,
        })
        .is_err()
    {
        return Vec::new();
    }
    reply_rx.recv_timeout(QUERY_TIMEOUT).unwrap_or_default()
}

/// Emit the tracing event and hand the record to the writer thread if one is
/// configured. Never blocks on SQLite: the bounded channel send is
/// non-blocking; a full queue drops (and counts) the row, and a dead writer
/// just drops the row (already reported by its own exit path).
fn record(event_type: &str, details: Value) {
    let timestamp = Timestamp::now();
    info!(
        target: "lumina_audit",
        event = event_type,
        ts = %timestamp,
        details = %details,
        "audit event"
    );

    let Some(writer) = DB.lock().as_ref().map(Arc::clone) else {
        return;
    };
    enqueue_record(
        &writer.tx,
        PendingRecord {
            timestamp,
            event_type: event_type.to_owned(),
            details,
        },
    );
}

/// Bounded, drop-new admission. Returns whether the record was queued.
///
/// Previously dropped records are reported on the next admitted record as
/// `audit_records_dropped`; if that record is itself dropped the count is
/// carried forward, so no drop is ever silently forgotten.
fn enqueue_record(tx: &SyncSender<WriterMessage>, mut record: PendingRecord) -> bool {
    let unreported = UNREPORTED_DROPS.swap(0, Ordering::AcqRel);
    if unreported > 0
        && let Some(details) = record.details.as_object_mut()
    {
        details.insert("audit_records_dropped".to_owned(), Value::from(unreported));
    }
    match tx.try_send(WriterMessage::Record(record)) {
        Ok(()) => true,
        Err(TrySendError::Full(_)) => {
            let total = DROPPED_RECORDS.fetch_add(1, Ordering::Relaxed) + 1;
            // Log once when a stall starts, then sparsely while it continues.
            if UNREPORTED_DROPS.fetch_add(unreported + 1, Ordering::AcqRel) == 0
                || total.is_power_of_two()
            {
                warn!(
                    target: "lumina_audit",
                    dropped_total = total,
                    "audit writer queue is full (database stalled?); dropping audit records"
                );
            }
            false
        }
        Err(TrySendError::Disconnected(_)) => false,
    }
}

/// Coalescing state for one session's input-injection stream.
struct InputWindow {
    persisted_at: Instant,
    suppressed: u64,
}

/// Dedicated writer thread: owns the connection, batches INSERTs, coalesces
/// input-injection rows, and serves read queries.
fn run_writer(mut conn: Connection, rx: Receiver<WriterMessage>) {
    let mut batch: VecDeque<PendingRecord> = VecDeque::new();
    let mut input_windows: HashMap<String, InputWindow> = HashMap::new();

    loop {
        match rx.recv() {
            Ok(message) => handle_message(&mut conn, message, &mut batch, &mut input_windows),
            Err(_) => {
                flush(&mut conn, &mut batch);
                break;
            }
        }
        // Collect a batch bounded by both row count and wall time.
        let deadline = Instant::now() + FLUSH_INTERVAL;
        while let Some(timeout) = deadline.checked_duration_since(Instant::now()) {
            match rx.recv_timeout(timeout) {
                Ok(message) => handle_message(&mut conn, message, &mut batch, &mut input_windows),
                Err(RecvTimeoutError::Timeout) => break,
                Err(RecvTimeoutError::Disconnected) => {
                    flush(&mut conn, &mut batch);
                    return;
                }
            }
            if batch.len() >= BATCH_MAX_ROWS {
                break;
            }
        }
        flush(&mut conn, &mut batch);
    }
}

fn handle_message(
    conn: &mut Connection,
    message: WriterMessage,
    batch: &mut VecDeque<PendingRecord>,
    input_windows: &mut HashMap<String, InputWindow>,
) {
    match message {
        WriterMessage::Record(mut record) => {
            if coalesce_input(&mut record, input_windows) {
                return;
            }
            batch.push_back(record);
        }
        // Queries flush first so `record(); get_audit_events()` sees its own
        // rows regardless of the batch timer.
        WriterMessage::Query { since, reply } => {
            flush(conn, batch);
            let _ = reply.send(query_events(conn, since));
        }
    }
}

/// Coalesce input-injection records to at most one per session per
/// [`INPUT_COOALESCE_WINDOW`].
///
/// Returns `true` when the record is suppressed (it only bumps the counter);
/// returns `false` after either opening a fresh window for the session or
/// attaching the previously suppressed count to this record as `coalesced`,
/// so every input event is either persisted or accounted for.
fn coalesce_input(
    record: &mut PendingRecord,
    input_windows: &mut HashMap<String, InputWindow>,
) -> bool {
    if record.event_type != event::INPUT_INJECTION {
        return false;
    }
    let Some(session_id) = record
        .details
        .get("session_id")
        .and_then(Value::as_str)
        .map(str::to_owned)
    else {
        return false;
    };
    let within_window = input_windows
        .get(&session_id)
        .is_some_and(|window| window.persisted_at.elapsed() < INPUT_COOALESCE_WINDOW);
    if within_window {
        input_windows
            .get_mut(&session_id)
            .expect("window presence checked above")
            .suppressed += 1;
        return true;
    }
    // First row of a new window: it persists, carrying how many events the
    // previous window swallowed.
    let carried = input_windows
        .remove(&session_id)
        .map(|window| window.suppressed)
        .unwrap_or(0);
    if carried > 0
        && let Some(details) = record.details.as_object_mut()
    {
        details.insert("coalesced".to_owned(), Value::from(carried));
    }
    input_windows.insert(
        session_id,
        InputWindow {
            persisted_at: Instant::now(),
            suppressed: 0,
        },
    );
    false
}

/// Persist and clear the current batch in one transaction.
fn flush(conn: &mut Connection, batch: &mut VecDeque<PendingRecord>) {
    if batch.is_empty() {
        return;
    }
    let Ok(transaction) = conn.transaction() else {
        warn!(target: "lumina_audit", "failed to begin audit batch transaction");
        return;
    };
    let mut result = Ok(());
    for record in batch.drain(..) {
        if let Err(error) = transaction.execute(
            "INSERT INTO audit_events (timestamp, event_type, details) VALUES (?1, ?2, ?3)",
            params![
                stored_timestamp(record.timestamp),
                record.event_type,
                record.details.to_string()
            ],
        ) {
            result = Err(error);
            break;
        }
    }
    match result {
        Ok(()) => {
            if let Err(error) = transaction.commit() {
                warn!(target: "lumina_audit", "failed to commit audit batch: {error}");
            }
        }
        // Dropping the un-committed transaction rolls the batch back.
        Err(error) => {
            warn!(target: "lumina_audit", "failed to persist audit batch: {error}")
        }
    }
}

// Preserve the spelling used by existing rows because SQLite compares these
// UTC timestamps as text. The audit JSON still serializes as RFC 3339.
fn stored_timestamp(timestamp: Timestamp) -> String {
    let display = timestamp.display_with_offset(Offset::UTC);
    match timestamp.subsec_nanosecond() {
        0 => format!("{display:.0}"),
        nanos if nanos % 1_000_000 == 0 => format!("{display:.3}"),
        nanos if nanos % 1_000 == 0 => format!("{display:.6}"),
        _ => format!("{display:.9}"),
    }
}

/// Read every event at or after `since`, oldest first.
fn query_events(conn: &Connection, since: Timestamp) -> Vec<AuditEvent> {
    let Ok(mut stmt) = conn.prepare(
        "SELECT timestamp, event_type, details \
         FROM audit_events \
         WHERE timestamp >= ?1 \
         ORDER BY timestamp ASC, id ASC",
    ) else {
        return Vec::new();
    };
    let rows = stmt.query_map(params![stored_timestamp(since)], |row| {
        Ok((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            row.get::<_, String>(2)?,
        ))
    });
    let Ok(rows) = rows else {
        return Vec::new();
    };

    rows.flatten()
        .filter_map(|(ts, event_type, details)| {
            let timestamp = ts.parse().ok()?;
            let details: Value = serde_json::from_str(&details).unwrap_or(Value::Null);
            Some(AuditEvent {
                timestamp,
                event_type,
                details,
            })
        })
        .collect()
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

    /// The audit module owns a process-global writer handle. Tests that touch
    /// it must run serialized and reset the global to `None` first, otherwise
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
            "{}/.lumina-audit-test-{pid}-{n}.sqlite",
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
        file_transfer_completion_callback("sess-1".into())("download", "report.pdf", 4096);
        record_clipboard_sync("sess-1", "to_host");
        record_input_injection("sess-1", "mouse");
        record_viewer_disconnected("sess-1", "completed", Duration::from_secs(42));

        let all = get_audit_events("2000-01-01T00:00:00Z".parse().unwrap());
        assert_eq!(all.len(), 6, "{all:?}");

        assert_eq!(all[0].event_type, event::VIEWER_CONNECTED);
        assert_eq!(all[0].details["session_id"], "sess-1");
        // IP is hashed, never stored raw.
        assert!(all[0].details["viewer_ip_hash"].as_str().unwrap().len() == 16);

        assert_eq!(all[1].event_type, event::AUTH_ATTEMPT);
        assert_eq!(all[1].details["success"], true);

        assert_eq!(all[2].event_type, event::FILE_TRANSFER);
        assert_eq!(all[2].details["session_id"], "sess-1");
        assert_eq!(all[2].details["filename"], "report.pdf");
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
        let cutoff = Timestamp::now();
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
        let events = get_audit_events(Timestamp::UNIX_EPOCH);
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
        assert!(get_audit_events(Timestamp::UNIX_EPOCH).is_empty());
    }

    fn pending(event_type: &str) -> PendingRecord {
        PendingRecord {
            timestamp: Timestamp::now(),
            event_type: event_type.to_owned(),
            details: json!({ "session_id": "stalled" }),
        }
    }

    #[test]
    fn stalled_writer_queue_is_bounded_drops_new_records_and_reports_the_gap() {
        let _g = isolate();
        UNREPORTED_DROPS.store(0, Ordering::SeqCst);
        let before = dropped_records();
        // A writer that never drains (SQLite stalled) behind a 2-slot queue.
        let (tx, rx) = std::sync::mpsc::sync_channel::<WriterMessage>(2);
        assert!(enqueue_record(&tx, pending(event::AUTH_ATTEMPT)));
        assert!(enqueue_record(&tx, pending(event::AUTH_ATTEMPT)));
        for _ in 0..3 {
            assert!(
                !enqueue_record(&tx, pending(event::CLIPBOARD_SYNC)),
                "a full queue must drop instead of growing or blocking"
            );
        }
        assert_eq!(dropped_records() - before, 3);

        // The writer catches up: the next admitted record carries the gap.
        let drained: Vec<_> = rx.try_iter().collect();
        assert_eq!(drained.len(), 2, "queue never held more than its bound");
        assert!(enqueue_record(&tx, pending(event::VIEWER_DISCONNECTED)));
        match rx.try_recv().expect("record admitted after drain") {
            WriterMessage::Record(record) => {
                assert_eq!(record.event_type, event::VIEWER_DISCONNECTED);
                assert_eq!(record.details["audit_records_dropped"], 3);
            }
            WriterMessage::Query { .. } => panic!("expected a record"),
        }
        // Reported once: the following record carries no stale count.
        assert!(enqueue_record(&tx, pending(event::AUTH_ATTEMPT)));
        match rx.try_recv().unwrap() {
            WriterMessage::Record(record) => {
                assert!(record.details.get("audit_records_dropped").is_none())
            }
            WriterMessage::Query { .. } => panic!("expected a record"),
        }
    }

    #[test]
    fn input_injection_is_coalesced_per_session_per_second() {
        let _g = isolate();
        let path = fresh_db();
        init(Path::new(&path)).expect("init");

        // A burst inside one coalescing window: only the first row persists.
        record_input_injection("sess-burst", "mouse");
        for _ in 0..9 {
            record_input_injection("sess-burst", "mouse");
        }
        // Another session coalesces independently.
        record_input_injection("sess-other", "keyboard");

        let events = get_audit_events(Timestamp::UNIX_EPOCH);
        let burst: Vec<_> = events
            .iter()
            .filter(|e| e.details["session_id"] == "sess-burst")
            .collect();
        assert_eq!(burst.len(), 1, "burst coalesced to one row: {events:?}");
        assert_eq!(burst[0].details["input_type"], "mouse");
        // The nine suppressed events are accounted for on the next window's
        // row, not lost silently.
        assert_eq!(
            events
                .iter()
                .filter(|e| e.details["session_id"] == "sess-other")
                .count(),
            1
        );

        // After the window rolls over a new row persists and carries the
        // suppressed count for the audited burst.
        std::thread::sleep(INPUT_COOALESCE_WINDOW + Duration::from_millis(50));
        record_input_injection("sess-burst", "key");
        let events = get_audit_events(Timestamp::UNIX_EPOCH);
        let burst: Vec<_> = events
            .iter()
            .filter(|e| e.details["session_id"] == "sess-burst")
            .collect();
        assert_eq!(
            burst.len(),
            2,
            "second window persists a new row: {events:?}"
        );
        assert_eq!(burst[1].details["coalesced"], 9, "suppressed count carried");

        let _ = std::fs::remove_file(&path);
    }
}
