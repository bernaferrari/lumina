//! Background maintenance: evicting stale sessions, transfers, support codes,
//! unused devices, idle signaling rooms, and rate-limit buckets.

use std::collections::{HashMap, HashSet};
use std::time::Duration;

use crate::state::{
    AppState, ONLINE_TIMEOUT_SEC, PENDING_TRANSFER_TTL_SEC, PROMOTED_PICKUP_TTL_SEC,
    QUEUED_VIEWER_IDLE_TTL_SEC, RelayEphemeralState, SESSION_UNSIGNALED_EVICTION_SEC, SessionPhase,
    TransferRequest, WEBRTC_SIGNAL_TTL_SEC,
};

use super::now_epoch;
use super::session::{device_session_count, forget_session, promote_queued_viewer};

/// Bound retained signaling and queue entries.
fn prune_ephemeral_maps(e: &mut RelayEphemeralState, now: f64) {
    let RelayEphemeralState {
        sessions,
        viewer_queues,
        promoted_viewers,
        totp_last_steps,
        ..
    } = e;
    for session in sessions.values_mut() {
        if let Some(room) = &mut session.room
            && now - room.last_activity >= WEBRTC_SIGNAL_TTL_SEC
        {
            if room.restart_supported && room.answered {
                room.offer = None;
                room.answer = None;
                room.ice.clear();
            } else {
                session.room = None;
            }
        }
    }
    for queue in viewer_queues.values_mut() {
        queue.retain(|viewer| now - viewer.last_seen <= QUEUED_VIEWER_IDLE_TTL_SEC);
    }
    viewer_queues.retain(|_, queue| !queue.is_empty());
    promoted_viewers.retain(|_, promoted| {
        now - promoted.promoted_at <= PROMOTED_PICKUP_TTL_SEC
            && sessions
                .get(&promoted.session_id)
                .is_some_and(|session| session.phase == SessionPhase::Open)
    });
    // A step older than the skew window can no longer be replayed.
    let counter = now as u64 / crate::auth::TOTP_STEP_SEC;
    totp_last_steps.retain(|_, step| step.saturating_add(1) >= counter);
}

/// Drop expired support codes, never-used devices, stale sessions/tokens/
/// transports/activity, idle WebRTC rooms, and stale rate-limit buckets.
/// Called periodically by the relay on the blocking pool. Store failures are
/// logged (there is no caller to report them to) and the sweep continues with
/// the in-memory work; a session whose durable close failed stays open in the
/// ledger, and the pending close is retried on the next sweep.
pub fn evict_state(state: &AppState) {
    let now = now_epoch();

    // Support codes carry an absolute expiry timestamp.
    if let Err(error) = state.store.prune_expired_support_codes(now) {
        tracing::error!("support-code eviction failed: {error}");
    }
    // Registered-but-never-used devices (no heartbeat/refresh since creation).
    match state
        .store
        .prune_unused_devices(now, state.unused_device_ttl_secs)
    {
        Ok(0) => {}
        Ok(n) => tracing::info!("pruned {n} registered-but-unused device(s)"),
        Err(error) => tracing::error!("unused-device eviction failed: {error}"),
    }

    // WebRTC liveness belongs to each session. Device presence can still
    // support direct transports without a relay-side media lease — or when it is a
    // "ghost": opened, never exchanged a single SDP/ICE post, and older than
    // SESSION_UNSIGNALED_EVICTION_SEC no matter how often the host's pending
    // poll lists it. Collect the candidates under a brief read lock, then
    // query the durable store with NO in-memory lock held (SQLite calls must
    // never stall the relay's readers/writers).
    let candidates: Vec<_> = {
        let e = state.ephemeral.read();
        e.sessions
            .iter()
            .filter(|(_, session)| session.phase == SessionPhase::Open)
            .map(|(id, session)| {
                (
                    id.clone(),
                    session.device_id.clone(),
                    session.last_activity,
                    session.created_at,
                    session.signaled,
                    session.transport.eq_ignore_ascii_case("webrtc"),
                )
            })
            .collect()
    };
    let mut stale = Vec::new();
    let mut device_activity = HashMap::new();
    for (id, device_id, act, created, signaled, webrtc) in candidates {
        let dev_last = if webrtc {
            Some(0.0)
        } else {
            *device_activity.entry(device_id.clone()).or_insert_with(|| {
                match state.store.device_last_seen(&device_id) {
                    Ok(last) => Some(last.unwrap_or(0.0)),
                    Err(error) => {
                        tracing::warn!("eviction skipped on device {device_id}: {error}");
                        None
                    }
                }
            })
        };
        let Some(dev_last) = dev_last else { continue };
        if (!signaled && now - created > SESSION_UNSIGNALED_EVICTION_SEC)
            || ((signaled || !webrtc) && now - dev_last.max(act) > ONLINE_TIMEOUT_SEC)
        {
            stale.push((id, device_id, act, created, signaled));
        }
    }
    let pending = {
        let mut e = state.ephemeral.write();
        for (id, device, activity, created, signaled) in stale {
            let Some(session) = e.session_mut(&id) else {
                continue;
            };
            if session.device_id != device
                || session.created_at != created
                || session.last_activity != activity
                || session.signaled != signaled
            {
                continue;
            }
            session.phase = SessionPhase::Closing { ended_at: now };
            session.room = None;
            session.e2ee_secret = None;
        }
        e.sessions
            .iter()
            .filter_map(|(id, session)| {
                if let SessionPhase::Closing { ended_at } = session.phase {
                    Some((id.clone(), (session.device_id.clone(), ended_at)))
                } else {
                    None
                }
            })
            .collect::<Vec<_>>()
    };
    let mut stale_devices = HashSet::new();
    for (id, (device, ended_at)) in pending {
        // Keep the tombstone until the durable close commits.
        match state.store.end_session(&id, ended_at) {
            Ok(()) => {
                let mut e = state.ephemeral.write();
                if e.sessions
                    .get(&id)
                    .is_some_and(|session| session.phase == (SessionPhase::Closing { ended_at }))
                {
                    forget_session(&mut e, &id);
                    stale_devices.insert(device);
                }
            }
            Err(error) => tracing::error!("failed to persist evicted session {id}: {error}"),
        }
    }

    for device_id in &stale_devices {
        let still_active = device_session_count(&state.ephemeral.read(), device_id) != 0;
        if !still_active && let Err(error) = promote_queued_viewer(state, device_id) {
            tracing::error!("failed to promote queued viewer for {device_id}: {error}");
        }
    }

    expire_pending_transfers(state, now);

    // Orphaned per-session entries, idle signaling rooms, idle queue
    // entries and uncollected promotions; then stale rate-limit buckets.
    prune_ephemeral_maps(&mut state.ephemeral.write(), now);
    state.limiter.prune();
}

/// Expire session handoffs the target never resolved: in memory when the
/// transfer outlived [`PENDING_TRANSFER_TTL_SEC`] or its minted session is
/// gone (ghost sessions are reaped after two minutes), durably for rows older
/// than the TTL (including rows only the ledger still knows after a restart).
/// The minted session of a timed-out transfer is closed with it.
fn expire_pending_transfers(state: &AppState, now: f64) {
    let expired: Vec<TransferRequest> = {
        let mut e = state.ephemeral.write();
        let ids: Vec<String> = e
            .pending_transfers
            .iter()
            .filter(|(_, transfer)| {
                now - transfer.created_at > PENDING_TRANSFER_TTL_SEC
                    || e.sessions
                        .get(&transfer.new_session_id)
                        .is_none_or(|session| !session.occupies_slot())
            })
            .map(|(id, _)| id.clone())
            .collect();
        let expired: Vec<TransferRequest> = ids
            .iter()
            .filter_map(|id| e.pending_transfers.remove(id))
            .collect();
        for transfer in &expired {
            forget_session(&mut e, &transfer.new_session_id);
        }
        expired
    };
    for transfer in &expired {
        if let Err(error) = state
            .store
            .update_transfer_status(&transfer.transfer_id, "expired")
            .and_then(|_| state.store.end_session(&transfer.new_session_id, now))
        {
            tracing::error!(
                "failed to expire transfer {}: {error}",
                transfer.transfer_id
            );
        }
    }
    if let Err(error) = state
        .store
        .expire_pending_transfers(now - PENDING_TRANSFER_TTL_SEC)
    {
        tracing::error!("transfer ledger expiry failed: {error}");
    }
}

/// Background loop: periodically evict unbounded state on the blocking pool.
pub async fn run_eviction_loop(state: AppState) {
    let mut interval = tokio::time::interval(Duration::from_secs(30));
    loop {
        interval.tick().await;
        if let Err(error) = state
            .db(|s| {
                evict_state(s);
                Ok(())
            })
            .await
        {
            tracing::warn!("eviction sweep skipped: {error}");
        }
    }
}
