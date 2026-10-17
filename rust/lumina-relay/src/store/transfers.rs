//! The session file-transfer handoff ledger.

use super::*;

/// A persisted session-transfer (handoff) request. `status` is one of
/// `"pending"`, `"accepted"`, `"declined"`, `"expired"` or `"superseded"`.
pub struct TransferRecord {
    pub transfer_id: String,
    pub session_id: String,
    pub from_device: String,
    pub to_device: String,
    pub message: String,
    pub status: String,
    pub created_at: f64,
    pub new_session_id: String,
    pub new_session_token: String,
}

pub(super) fn row_to_transfer(
    row: &Row<'_>,
    secrets: &SecretCipher,
) -> rusqlite::Result<TransferRecord> {
    Ok(TransferRecord {
        transfer_id: row.get(0)?,
        session_id: row.get(1)?,
        from_device: row.get(2)?,
        to_device: row.get(3)?,
        message: row.get(4)?,
        status: row.get(5)?,
        created_at: row.get(6)?,
        new_session_id: row.get(7)?,
        new_session_token: decode_secret(row, 8, secrets)?,
    })
}

impl RelayStore {
    // --- session transfers (handoff ledger) -------------------------------

    /// Record a new session transfer as `pending`. Idempotent per `transfer_id`
    /// (a re-insert replaces the row).
    pub fn record_transfer(&self, record: &TransferRecord) -> StoreResult<()> {
        let new_session_token = self.secrets.seal(&record.new_session_token)?;
        let conn = self.conn.lock()?;
        conn.execute(
            "INSERT OR REPLACE INTO session_transfers
                (transfer_id, session_id, from_device, to_device, message, status, created_at,
                 new_session_id, new_session_token)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
            params![
                record.transfer_id,
                record.session_id,
                record.from_device,
                record.to_device,
                record.message,
                record.status,
                record.created_at,
                record.new_session_id,
                new_session_token
            ],
        )?;
        Ok(())
    }

    /// Fetch a transfer by id.
    pub fn get_transfer(&self, transfer_id: &str) -> StoreResult<Option<TransferRecord>> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "SELECT transfer_id, session_id, from_device, to_device, message, status, created_at,
                        new_session_id, new_session_token
                 FROM session_transfers WHERE transfer_id = ?1",
                params![transfer_id],
                |row| row_to_transfer(row, &self.secrets),
            )
            .optional()?)
    }

    /// Every pending transfer targeting `to_device` created after
    /// `created_after` (newest-first), so a viewer can poll for incoming
    /// handoffs without seeing ones that already timed out.
    pub fn pending_transfers_for(
        &self,
        to_device: &str,
        created_after: f64,
    ) -> StoreResult<Vec<TransferRecord>> {
        let conn = self.conn.lock()?;
        let mut stmt = conn.prepare(
            "SELECT transfer_id, session_id, from_device, to_device, message, status, created_at,
                    new_session_id, new_session_token
             FROM session_transfers
             WHERE to_device = ?1 AND status = 'pending' AND created_at > ?2
             ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map(params![to_device, created_after], |row| {
            row_to_transfer(row, &self.secrets)
        })?;
        collect_decodable(rows, "transfer")
    }

    /// Whether `session_id` is tied up in an unexpired pending handoff, either
    /// as the session being handed off or as the session a handoff minted.
    pub fn session_in_pending_transfer(
        &self,
        session_id: &str,
        created_after: f64,
    ) -> StoreResult<bool> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "SELECT 1 FROM session_transfers
                 WHERE status = 'pending' AND created_at > ?2
                   AND (session_id = ?1 OR new_session_id = ?1)
                 LIMIT 1",
                params![session_id, created_after],
                |_| Ok(()),
            )
            .optional()?
            .is_some())
    }

    /// Mark pending transfers created at or before `created_before` as
    /// `expired`. Returns the number of rows updated.
    pub fn expire_pending_transfers(&self, created_before: f64) -> StoreResult<usize> {
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "UPDATE session_transfers SET status = 'expired'
             WHERE status = 'pending' AND created_at <= ?1",
            params![created_before],
        )?)
    }

    /// Advance a transfer's status. Only the first caller wins (the row must
    /// still be `pending`), preventing a double-accept/double-decline. Returns
    /// `true` when a row was updated.
    pub fn update_transfer_status(&self, transfer_id: &str, status: &str) -> StoreResult<bool> {
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "UPDATE session_transfers SET status = ?2
             WHERE transfer_id = ?1 AND status = 'pending'",
            params![transfer_id, status],
        )? == 1)
    }

    /// Mark every still-pending transfer for a session as superseded (e.g. when
    /// the session ends). Returns the count of rows updated.
    pub fn supersede_transfers_for_session(&self, session_id: &str) -> StoreResult<usize> {
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "UPDATE session_transfers SET status = 'superseded'
             WHERE session_id = ?1 AND status = 'pending'",
            params![session_id],
        )?)
    }

    /// Recent transfers for a session (newest-first), used to surface handoffs
    /// alongside the session-history log.
    pub fn transfers_for_session(&self, session_id: &str) -> StoreResult<Vec<TransferRecord>> {
        let conn = self.conn.lock()?;
        let mut stmt = conn.prepare(
            "SELECT transfer_id, session_id, from_device, to_device, message, status, created_at,
                    new_session_id, new_session_token
             FROM session_transfers WHERE session_id = ?1
             ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map(params![session_id], |row| {
            row_to_transfer(row, &self.secrets)
        })?;
        collect_decodable(rows, "transfer")
    }
}
