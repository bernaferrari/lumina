//! Schema creation, column migrations and one-time data migrations.

use super::*;

pub(super) fn migrate_column(
    transaction: &rusqlite::Transaction<'_>,
    secrets: &SecretCipher,
    table: &str,
    id_column: &str,
    secret_column: &str,
) -> Result<()> {
    let predicate = format!("substr({secret_column}, 1, length(?1)) != ?1");
    let mut first = transaction.prepare(&format!(
        "SELECT {id_column}, {secret_column} FROM {table}
         WHERE {predicate} ORDER BY {id_column} LIMIT 256"
    ))?;
    let mut next = transaction.prepare(&format!(
        "SELECT {id_column}, {secret_column} FROM {table}
         WHERE {predicate} AND {id_column} > ?2 ORDER BY {id_column} LIMIT 256"
    ))?;
    let update = format!("UPDATE {table} SET {secret_column} = ?2 WHERE {id_column} = ?1");
    let decode = |row: &rusqlite::Row<'_>| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?));
    let mut after = None::<String>;
    loop {
        let rows = match &after {
            Some(last) => next.query_map(params![SEALED_PREFIX, last], decode)?,
            None => first.query_map(params![SEALED_PREFIX], decode)?,
        }
        .collect::<rusqlite::Result<Vec<_>>>()?;
        if rows.is_empty() {
            break;
        }
        for (id, value) in rows {
            transaction.execute(&update, params![id, secrets.seal(&value)?])?;
            after = Some(id);
        }
    }
    Ok(())
}

/// Add a column to an existing table if it is absent (idempotent migration so a
/// pre-existing database gains the new `session_history` columns in place).
pub(super) fn ensure_column(
    conn: &Connection,
    table: &str,
    column: &str,
    definition: &str,
) -> Result<()> {
    let present = conn
        .prepare(&format!("PRAGMA table_info({table})"))?
        .query_map([], |row| row.get::<_, String>(1))?
        .filter_map(Result::ok)
        .any(|name| name == column);
    if !present {
        conn.execute_batch(&format!(
            "ALTER TABLE {table} ADD COLUMN {column} {definition};"
        ))?;
    }
    Ok(())
}

impl RelayStore {
    /// Encrypt secret columns created by relay versions that predate the AEAD
    /// store. The transaction is idempotent and runs before the store is made
    /// available to request handlers.
    pub(super) fn migrate_plaintext_secrets(&self) -> Result<()> {
        let mut conn = self.conn.lock()?;
        let transaction =
            conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let migration = "seal-registry-secrets-v1";
        let applied: bool = transaction.query_row(
            "SELECT EXISTS(SELECT 1 FROM relay_migrations WHERE name = ?1)",
            [migration],
            |row| row.get(0),
        )?;
        if applied {
            return Ok(());
        }

        migrate_column(&transaction, &self.secrets, "devices", "id", "token")?;
        migrate_column(&transaction, &self.secrets, "devices", "id", "totp_secret")?;

        migrate_column(
            &transaction,
            &self.secrets,
            "sessions",
            "session_id",
            "token",
        )?;

        migrate_column(
            &transaction,
            &self.secrets,
            "session_transfers",
            "transfer_id",
            "new_session_token",
        )?;
        transaction.execute(
            "INSERT INTO relay_migrations (name) VALUES (?1)",
            [migration],
        )?;
        transaction.commit()?;
        Ok(())
    }

    pub(super) fn init(conn: &Connection) -> Result<()> {
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS relay_migrations (
                 name TEXT PRIMARY KEY
             );
             CREATE TABLE IF NOT EXISTS devices (
                 id               TEXT PRIMARY KEY,
                 name             TEXT NOT NULL,
                 platform         TEXT NOT NULL,
                 public_key       TEXT NOT NULL,
                 password_hash    TEXT NOT NULL,
                 token            TEXT NOT NULL,
                 agreed_transport TEXT NOT NULL,
                 host_cert_b64    TEXT,
                 totp_secret      TEXT,
                 pinned           INTEGER NOT NULL,
                 last_seen        REAL NOT NULL
             );
             CREATE TABLE IF NOT EXISTS sessions (
                 session_id TEXT PRIMARY KEY,
                 device_id  TEXT NOT NULL,
                 token      TEXT NOT NULL,
                 transport  TEXT NOT NULL,
                 started_at REAL NOT NULL,
                 ended_at   REAL
             );
             CREATE TABLE IF NOT EXISTS support_codes (
                 code          TEXT PRIMARY KEY,
                 device_id     TEXT NOT NULL,
                 password_hash TEXT NOT NULL,
                 expires       REAL NOT NULL
             );
            CREATE TABLE IF NOT EXISTS session_history (
                id             INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp      REAL NOT NULL,
                device_id      TEXT NOT NULL,
                viewer_ip_hash TEXT NOT NULL,
                session_id     TEXT NOT NULL,
                transport      TEXT NOT NULL,
                started_at     REAL NOT NULL,
                ended_at       REAL,
                notes          TEXT NOT NULL DEFAULT '',
                tags           TEXT NOT NULL DEFAULT ''
            );
             CREATE INDEX IF NOT EXISTS idx_session_history_session_id
                 ON session_history(session_id);
             CREATE TABLE IF NOT EXISTS session_transfers (
                 transfer_id TEXT PRIMARY KEY,
                 session_id  TEXT NOT NULL,
                 from_device TEXT NOT NULL,
                 to_device   TEXT NOT NULL,
                 message     TEXT NOT NULL DEFAULT '',
                 status      TEXT NOT NULL,
                 created_at  REAL NOT NULL,
                 new_session_id    TEXT NOT NULL DEFAULT '',
                 new_session_token TEXT NOT NULL DEFAULT ''
             );
             CREATE INDEX IF NOT EXISTS idx_session_transfers_session_id
                 ON session_transfers(session_id);",
        )?;
        // Idempotent column migration for pre-existing databases.
        // Host-role session token (sealed). Empty on rows that predate
        // signaling roles; a token is minted on first use.
        ensure_column(conn, "sessions", "host_token", "TEXT NOT NULL DEFAULT ''")?;
        ensure_column(conn, "sessions", "signaled", "INTEGER NOT NULL DEFAULT 0")?;
        ensure_column(conn, "session_history", "notes", "TEXT NOT NULL DEFAULT ''")?;
        ensure_column(conn, "session_history", "tags", "TEXT NOT NULL DEFAULT ''")?;
        ensure_column(
            conn,
            "session_transfers",
            "new_session_id",
            "TEXT NOT NULL DEFAULT ''",
        )?;
        ensure_column(
            conn,
            "session_transfers",
            "new_session_token",
            "TEXT NOT NULL DEFAULT ''",
        )?;
        // Registration provenance. `created_at = 0` marks rows that predate
        // this column (or were imported): they are never treated as
        // never-used and pruned. `registered_from` is a hash of the
        // registering network (IPv4 /32 or IPv6 /64), never a raw address.
        ensure_column(conn, "devices", "created_at", "REAL NOT NULL DEFAULT 0")?;
        ensure_column(
            conn,
            "devices",
            "registered_from",
            "TEXT NOT NULL DEFAULT ''",
        )?;
        conn.execute_batch(
            "CREATE INDEX IF NOT EXISTS idx_devices_registered_from
                 ON devices(registered_from, created_at);",
        )?;
        Ok(())
    }

    /// One-shot import of a legacy `devices.json` into the SQLite registry,
    /// then rename the file aside so it is never re-imported. No-op when the
    /// legacy file is absent.
    pub fn migrate_from_json(&self, json_path: &Path) -> Result<()> {
        if !json_path.exists() {
            return Ok(());
        }
        let raw = std::fs::read_to_string(json_path)
            .with_context(|| format!("reading legacy {}", json_path.display()))?;
        let devices: HashMap<String, DeviceRecord> = serde_json::from_str(&raw)
            .with_context(|| format!("parsing legacy {}", json_path.display()))?;
        let mut count = 0usize;
        for (id, mut record) in devices {
            if record.id.is_empty() {
                record.id.clone_from(&id);
            }
            self.upsert_device(&record)
                .with_context(|| format!("importing legacy device {}", record.id))?;
            count += 1;
        }
        let bak = json_path.with_extension("bak");
        std::fs::rename(json_path, &bak)
            .with_context(|| format!("renaming {} to {}", json_path.display(), bak.display()))?;
        tracing::info!(
            "migrated {count} device(s) from {} into SQLite",
            json_path.display()
        );
        Ok(())
    }
}
