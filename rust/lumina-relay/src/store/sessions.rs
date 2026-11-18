//! The durable session ledger, support codes and session history log.

use super::*;

/// Live metadata for a session row (status reporting + post-restart hydrate).
pub struct SessionRecord {
    pub session_id: String,
    pub device_id: String,
    /// Viewer-role session token (returned by connect / support-connect).
    pub token: String,
    /// Host-role session token (returned only by the device-authenticated
    /// pending poll). Empty for rows written before roles were enforced; the
    /// relay mints one on first use (see [`RelayStore::ensure_session_host_token`]).
    pub host_token: String,
    pub transport: String,
    pub started_at: f64,
    pub ended_at: Option<f64>,
    pub signaled: bool,
}

/// Append one session-history row and trim the log to the newest
/// [`MAX_SESSION_HISTORY`] rows, inside the caller's transaction.
pub(super) fn insert_log_row(
    tx: &rusqlite::Transaction<'_>,
    entry: &SessionLogEntry,
    tags_json: &str,
) -> rusqlite::Result<()> {
    tx.execute(
        "INSERT INTO session_history
            (timestamp, device_id, viewer_ip_hash, session_id, transport, started_at, ended_at, notes, tags)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
        params![
            entry.timestamp,
            entry.device_id,
            entry.viewer_ip_hash,
            entry.session_id,
            entry.transport,
            entry.started_at,
            entry.ended_at,
            entry.notes,
            tags_json,
        ],
    )?;
    tx.execute(
        "DELETE FROM session_history
         WHERE id NOT IN (
             SELECT id FROM session_history ORDER BY id DESC LIMIT ?1
         )",
        params![MAX_SESSION_HISTORY as i64],
    )?;
    Ok(())
}

/// Collect query rows, skipping (with a warning) individual rows whose sealed
/// secret cannot be opened — e.g. rows written under a rotated state key — so
/// one undecryptable row cannot take a whole listing down. Genuine SQLite
/// failures still propagate.
pub(super) fn collect_decodable<T>(
    rows: impl Iterator<Item = rusqlite::Result<T>>,
    kind: &str,
) -> StoreResult<Vec<T>> {
    let mut out = Vec::new();
    for row in rows {
        match row {
            Ok(value) => out.push(value),
            Err(rusqlite::Error::FromSqlConversionFailure(column, _, error)) => {
                tracing::warn!("skipping undecodable {kind} row (column {column}): {error}");
            }
            Err(error) => return Err(error.into()),
        }
    }
    Ok(out)
}

pub(super) fn row_to_session(
    row: &Row<'_>,
    secrets: &SecretCipher,
) -> rusqlite::Result<SessionRecord> {
    Ok(SessionRecord {
        session_id: row.get(0)?,
        device_id: row.get(1)?,
        token: decode_secret(row, 2, secrets)?,
        transport: row.get(3)?,
        started_at: row.get(4)?,
        ended_at: row.get(5)?,
        host_token: decode_secret(row, 6, secrets)?,
        signaled: row.get(7)?,
    })
}

pub(super) fn row_to_log(row: &Row<'_>) -> rusqlite::Result<SessionLogEntry> {
    let tags_json: String = row.get(8)?;
    let tags: Vec<String> = serde_json::from_str(&tags_json).unwrap_or_default();
    Ok(SessionLogEntry {
        timestamp: row.get(0)?,
        device_id: row.get(1)?,
        viewer_ip_hash: row.get(2)?,
        session_id: row.get(3)?,
        transport: row.get(4)?,
        started_at: row.get(5)?,
        ended_at: row.get(6)?,
        notes: row.get(7)?,
        tags,
    })
}

impl RelayStore {
    // --- sessions (durable ledger) -----------------------------------------

    /// Insert (or refresh) a session row without a host-role token. On
    /// conflict the token is updated and any prior `ended_at` is cleared, but
    /// `started_at`/`device_id` are kept. Rows written this way (tests,
    /// pre-role ledgers) get a host token minted on first use.
    pub fn insert_session(
        &self,
        session_id: &str,
        device_id: &str,
        token: &str,
        transport: &str,
        started_at: f64,
    ) -> StoreResult<()> {
        let token = self.secrets.seal(token)?;
        let conn = self.conn.lock()?;
        conn.execute(
            "INSERT INTO sessions (session_id, device_id, token, transport, started_at, ended_at)
             VALUES (?1, ?2, ?3, ?4, ?5, NULL)
             ON CONFLICT(session_id) DO UPDATE SET
                 token = excluded.token,
                 ended_at = NULL",
            params![session_id, device_id, token, transport, started_at],
        )?;
        Ok(())
    }

    /// Open a session durably: the ledger row and its session-history entry
    /// are written in one transaction, so either both exist or neither does.
    /// `token` is the viewer-role token, `host_token` the host-role token.
    pub fn insert_session_with_log(
        &self,
        token: &str,
        host_token: &str,
        entry: &SessionLogEntry,
    ) -> StoreResult<()> {
        let token = self.secrets.seal(token)?;
        let host_token = self.secrets.seal(host_token)?;
        let mut conn = self.conn.lock()?;
        let tx = conn.transaction()?;
        Self::write_session_and_log(&tx, &token, &host_token, entry)?;
        tx.commit()?;
        Ok(())
    }

    /// Commit support-code consumption together with the new session and log.
    pub fn open_support_session(
        &self,
        code: &str,
        viewer_token: &str,
        host_token: &str,
        entry: &SessionLogEntry,
    ) -> StoreResult<bool> {
        let viewer_token = self.secrets.seal(viewer_token)?;
        let host_token = self.secrets.seal(host_token)?;
        let mut conn = self.conn.lock()?;
        let tx = conn.transaction()?;
        let consumed = tx.execute(
            "DELETE FROM support_codes WHERE code = ?1 AND device_id = ?2 AND expires > ?3",
            params![code, entry.device_id, entry.timestamp],
        )?;
        if consumed == 0 {
            return Ok(false);
        }
        Self::write_session_and_log(&tx, &viewer_token, &host_token, entry)?;
        tx.commit()?;
        Ok(true)
    }

    fn write_session_and_log(
        tx: &rusqlite::Transaction<'_>,
        token: &str,
        host_token: &str,
        entry: &SessionLogEntry,
    ) -> StoreResult<()> {
        tx.execute(
            "INSERT INTO sessions
                 (session_id, device_id, token, transport, started_at, ended_at, host_token)
             VALUES (?1, ?2, ?3, ?4, ?5, NULL, ?6)
             ON CONFLICT(session_id) DO UPDATE SET
                 token = excluded.token,
                 host_token = excluded.host_token,
                 ended_at = NULL",
            params![
                entry.session_id,
                entry.device_id,
                token,
                entry.transport,
                entry.started_at,
                host_token
            ],
        )?;
        let tags = serde_json::to_string(&entry.tags).map_err(anyhow::Error::from)?;
        insert_log_row(tx, entry, &tags)?;
        Ok(())
    }

    pub fn get_session(&self, session_id: &str) -> StoreResult<Option<SessionRecord>> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "SELECT session_id, device_id, token, transport, started_at, ended_at, host_token, signaled
                 FROM sessions WHERE session_id = ?1",
                params![session_id],
                |row| row_to_session(row, &self.secrets),
            )
            .optional()?)
    }

    /// All sessions that have not been stamped `ended_at` — used to rehydrate
    /// the in-memory auth cache after a relay process restart.
    pub fn list_open_sessions(&self) -> StoreResult<Vec<SessionRecord>> {
        let conn = self.conn.lock()?;
        let mut stmt = conn.prepare(
            "SELECT session_id, device_id, token, transport, started_at, ended_at, host_token, signaled
             FROM sessions WHERE ended_at IS NULL",
        )?;
        let rows = stmt.query_map([], |row| row_to_session(row, &self.secrets))?;
        collect_decodable(rows, "session")
    }

    pub fn mark_session_signaled(&self, session_id: &str) -> StoreResult<()> {
        self.conn.lock()?.execute(
            "UPDATE sessions SET signaled = 1 WHERE session_id = ?1 AND ended_at IS NULL AND signaled = 0",
            params![session_id],
        )?;
        Ok(())
    }

    /// Give a pre-role session row a host-role token. Writes `candidate` only
    /// when the row has none yet and returns whichever token the row holds
    /// afterwards, so concurrent callers agree on one token. `None` when the
    /// session row does not exist.
    pub fn ensure_session_host_token(
        &self,
        session_id: &str,
        candidate: &str,
    ) -> StoreResult<Option<String>> {
        let sealed = self.secrets.seal(candidate)?;
        let conn = self.conn.lock()?;
        conn.execute(
            "UPDATE sessions SET host_token = ?2 WHERE session_id = ?1 AND host_token = ''",
            params![session_id, sealed],
        )?;
        let stored: Option<String> = conn
            .query_row(
                "SELECT host_token FROM sessions WHERE session_id = ?1",
                params![session_id],
                |row| row.get(0),
            )
            .optional()?;
        stored
            .map(|value| self.secrets.open(&value).map_err(StoreError::internal))
            .transpose()
    }

    /// Close the ledger and all matching history rows atomically and idempotently.
    pub fn end_session(&self, session_id: &str, ended_at: f64) -> StoreResult<()> {
        let mut conn = self.conn.lock()?;
        let tx = conn.transaction()?;
        tx.execute(
            "UPDATE sessions SET ended_at = ?2
             WHERE session_id = ?1 AND ended_at IS NULL",
            params![session_id, ended_at],
        )?;
        tx.execute(
            "UPDATE session_history SET ended_at = COALESCE(
                 (SELECT ended_at FROM sessions WHERE session_id = ?1), ?2
             ) WHERE session_id = ?1 AND ended_at IS NULL",
            params![session_id, ended_at],
        )?;
        tx.commit()?;
        Ok(())
    }

    // --- support codes -----------------------------------------------------

    /// Store a support code. Uses a plain `INSERT`, so a code that is already
    /// taken is never overwritten (which would silently re-point another
    /// device's live code). Returns `false` on a code collision so the caller
    /// can retry with a fresh code.
    pub fn insert_support_code(
        &self,
        code: &str,
        device_id: &str,
        password_hash: &str,
        expires: f64,
    ) -> StoreResult<bool> {
        let conn = self.conn.lock()?;
        match conn.execute(
            "INSERT INTO support_codes (code, device_id, password_hash, expires)
             VALUES (?1, ?2, ?3, ?4)",
            params![code, device_id, password_hash, expires],
        ) {
            Ok(_) => Ok(true),
            Err(error) if is_constraint_violation(&error) => Ok(false),
            Err(error) => Err(error.into()),
        }
    }

    /// Revoke all but the `keep` newest support codes of `device_id` (codes
    /// share one TTL, so the latest expiry is the newest code). Returns the
    /// number of codes removed.
    pub fn retain_newest_support_codes(&self, device_id: &str, keep: usize) -> StoreResult<usize> {
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "DELETE FROM support_codes WHERE device_id = ?1 AND code NOT IN (
                 SELECT code FROM support_codes WHERE device_id = ?1
                 ORDER BY expires DESC LIMIT ?2
             )",
            params![device_id, keep as i64],
        )?)
    }

    pub fn support_code_exists(&self, code: &str) -> StoreResult<bool> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "SELECT 1 FROM support_codes WHERE code = ?1",
                params![code],
                |_| Ok(()),
            )
            .optional()?
            .is_some())
    }

    /// Look up routing for a current code before attempting admission.
    pub fn support_code_device_id(&self, code: &str, now: f64) -> StoreResult<Option<String>> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "SELECT device_id FROM support_codes WHERE code = ?1 AND expires > ?2",
                params![code, now],
                |row| row.get(0),
            )
            .optional()?)
    }

    /// Atomically redeem a single-use support code that is still valid at
    /// `now`. One `DELETE … RETURNING` statement both checks the expiry and
    /// consumes the row, so two concurrent redeemers on different pooled
    /// connections can never both win: SQLite serializes the writes and the
    /// loser's DELETE matches no row. An expired code is never returned (it is
    /// left for the eviction sweep). Returns `(device_id, password_hash,
    /// expires)`.
    #[cfg(test)]
    pub fn take_support_code(
        &self,
        code: &str,
        now: f64,
    ) -> StoreResult<Option<(String, String, f64)>> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "DELETE FROM support_codes WHERE code = ?1 AND expires > ?2
                 RETURNING device_id, password_hash, expires",
                params![code, now],
                |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, String>(1)?,
                        row.get::<_, f64>(2)?,
                    ))
                },
            )
            .optional()?)
    }

    pub fn prune_expired_support_codes(&self, now: f64) -> StoreResult<usize> {
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "DELETE FROM support_codes WHERE expires <= ?1",
            params![now],
        )?)
    }

    // --- session history ---------------------------------------------------

    pub fn insert_session_log(&self, entry: &SessionLogEntry) -> StoreResult<()> {
        let tags = serde_json::to_string(&entry.tags).map_err(anyhow::Error::from)?;
        let mut conn = self.conn.lock()?;
        let tx = conn.transaction()?;
        insert_log_row(&tx, entry, &tags)?;
        tx.commit()?;
        Ok(())
    }

    /// Newest-first history rows (capped at `limit`).
    pub fn recent_session_logs(&self, limit: usize) -> StoreResult<Vec<SessionLogEntry>> {
        let conn = self.conn.lock()?;
        let mut stmt = conn.prepare(
            "SELECT timestamp, device_id, viewer_ip_hash, session_id, transport, started_at, ended_at, notes, tags
             FROM session_history ORDER BY id DESC LIMIT ?1",
        )?;
        let rows = stmt
            .query_map(params![limit as i64], row_to_log)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(rows)
    }

    /// Newest-first history rows belonging to one authenticated device.
    pub fn recent_session_logs_for_device(
        &self,
        device_id: &str,
        limit: usize,
    ) -> StoreResult<Vec<SessionLogEntry>> {
        let conn = self.conn.lock()?;
        let mut stmt = conn.prepare(
            "SELECT timestamp, device_id, viewer_ip_hash, session_id, transport, started_at, ended_at, notes, tags
             FROM session_history WHERE device_id = ?1 ORDER BY id DESC LIMIT ?2",
        )?;
        let rows = stmt
            .query_map(params![device_id, limit as i64], row_to_log)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(rows)
    }

    /// Newest matching row for a session id.
    pub fn find_session_log(&self, session_id: &str) -> StoreResult<Option<SessionLogEntry>> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "SELECT timestamp, device_id, viewer_ip_hash, session_id, transport, started_at, ended_at, notes, tags
                 FROM session_history WHERE session_id = ?1 ORDER BY id DESC LIMIT 1",
                params![session_id],
                row_to_log,
            )
            .optional()?)
    }

    /// Finalize `ended_at` for every still-open row whose session was pruned.
    pub fn finalize_session_logs(&self, session_ids: &[String], ended_at: f64) -> StoreResult<()> {
        if session_ids.is_empty() {
            return Ok(());
        }
        let mut conn = self.conn.lock()?;
        let tx = conn.transaction()?;
        for id in session_ids {
            tx.execute(
                "UPDATE session_history SET ended_at = ?2
                 WHERE session_id = ?1 AND ended_at IS NULL",
                params![id, ended_at],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// Update notes and/or tags on the newest history row for a session. Only
    /// the supplied fields are written; the other is left untouched. Returns
    /// `true` when a row was updated.
    pub fn update_session_notes(
        &self,
        session_id: &str,
        notes: Option<&str>,
        tags: Option<&[String]>,
    ) -> StoreResult<bool> {
        let tags_json = tags
            .map(serde_json::to_string)
            .transpose()
            .map_err(anyhow::Error::from)?;
        let conn = self.conn.lock()?;
        let newest = "id = (SELECT id FROM session_history
                       WHERE session_id = ?1 ORDER BY id DESC LIMIT 1)";
        let updated = match (notes, tags_json) {
            (Some(n), Some(t)) => conn.execute(
                &format!("UPDATE session_history SET notes = ?2, tags = ?3 WHERE {newest}"),
                params![session_id, n, t],
            )?,
            (Some(n), None) => conn.execute(
                &format!("UPDATE session_history SET notes = ?2 WHERE {newest}"),
                params![session_id, n],
            )?,
            (None, Some(t)) => conn.execute(
                &format!("UPDATE session_history SET tags = ?2 WHERE {newest}"),
                params![session_id, t],
            )?,
            (None, None) => 0,
        };
        Ok(updated == 1)
    }
}
