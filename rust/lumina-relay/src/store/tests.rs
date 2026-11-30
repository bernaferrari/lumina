use super::*;
use crate::state::DeviceRecord;

fn rec(id: &str, name: &str, pinned: bool, totp: Option<&str>) -> DeviceRecord {
    DeviceRecord {
        id: id.into(),
        name: name.into(),
        platform: "macos".into(),
        public_key: "pk".into(),
        password_hash: "hash".into(),
        token: "tok".into(),
        agreed_transport: "WEBRTC".into(),
        host_cert_b64: Some("cert".into()),
        last_seen: 42.0,
        pinned,
        totp_secret: totp.map(str::to_string),
    }
}

fn log(session_id: &str, device_id: &str, timestamp: f64) -> SessionLogEntry {
    SessionLogEntry {
        timestamp,
        device_id: device_id.into(),
        viewer_ip_hash: "hash".into(),
        session_id: session_id.into(),
        transport: "WEBRTC".into(),
        started_at: timestamp,
        ended_at: None,
        notes: String::new(),
        tags: Vec::new(),
    }
}

fn temp_db(tag: &str) -> std::path::PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "lumina-store-{tag}-{}-{}",
        std::process::id(),
        uuid::Uuid::new_v4()
    ));
    std::fs::create_dir_all(&dir).unwrap();
    dir.join("relay.db")
}

#[test]
fn durable_credentials_are_aead_sealed_and_open_transparently() {
    let store = RelayStore::in_memory().unwrap();
    let device = rec("123456789", "sealed", false, Some("JBSWY3DPEHPK3PXP"));
    store.upsert_device(&device).unwrap();
    store
        .insert_session("session-1", &device.id, "session-token", "quic", 1.0)
        .unwrap();

    let conn = store.conn.lock().unwrap();
    let (raw_token, raw_totp): (String, String) = conn
        .query_row(
            "SELECT token, totp_secret FROM devices WHERE id = ?1",
            params![device.id],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .unwrap();
    let raw_session: String = conn
        .query_row(
            "SELECT token FROM sessions WHERE session_id = 'session-1'",
            [],
            |row| row.get(0),
        )
        .unwrap();
    drop(conn);

    assert!(raw_token.starts_with(SEALED_PREFIX));
    assert!(raw_totp.starts_with(SEALED_PREFIX));
    assert!(raw_session.starts_with(SEALED_PREFIX));
    assert!(!raw_token.contains(&device.token));
    let stored = store.get_device(&device.id).unwrap().unwrap();
    assert_eq!(stored.token, device.token);
    assert_eq!(stored.totp_secret, device.totp_secret);
    assert_eq!(
        store.get_session("session-1").unwrap().unwrap().token,
        "session-token"
    );
}

#[test]
fn truncated_sealed_records_fail_cleanly() {
    let cipher = SecretCipher::random();
    for len in 0..(SECRET_NONCE_LEN + 16) {
        let record = vec![0u8; len];
        let sealed = format!(
            "{SEALED_PREFIX}{}",
            base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(record)
        );
        assert!(cipher.open(&sealed).is_err(), "len {len}");
    }
}

#[test]
fn plaintext_migration_seals_multiple_batches_and_records_completion() {
    let path = temp_db("migration");
    let store = RelayStore::open(&path).unwrap();
    store
        .upsert_device(&rec("123456789", "host", false, Some("old-code")))
        .unwrap();
    store
        .execute_batch_for_tests(
            "DELETE FROM relay_migrations;
         UPDATE devices SET token = 'device-token', totp_secret = 'old-code';
         WITH RECURSIVE ids(i) AS (
             SELECT 1 UNION ALL SELECT i+1 FROM ids WHERE i < 270
         )
         INSERT INTO sessions (session_id, device_id, token, transport, started_at)
         SELECT printf('legacy-%04d', i), '123456789', 'viewer-token', 'WEBRTC', 1 FROM ids;",
        )
        .unwrap();
    drop(store);

    let migrated = RelayStore::open(&path).unwrap();
    assert_eq!(
        migrated.get_device("123456789").unwrap().unwrap().token,
        "device-token"
    );
    assert_eq!(
        migrated.get_session("legacy-0270").unwrap().unwrap().token,
        "viewer-token"
    );
    let conn = migrated.conn.lock().unwrap();
    let plaintext: i64 = conn
        .query_row(
            "SELECT count(*) FROM sessions WHERE token NOT LIKE 'lfsec:v1:%'",
            [],
            |row| row.get(0),
        )
        .unwrap();
    let versions: i64 = conn
        .query_row("SELECT count(*) FROM relay_migrations", [], |row| {
            row.get(0)
        })
        .unwrap();
    assert_eq!((plaintext, versions), (0, 1));
    drop(conn);
    drop(migrated);
    drop(RelayStore::open(&path).unwrap());
    std::fs::remove_dir_all(path.parent().unwrap()).unwrap();
}

#[test]
fn device_roundtrip_preserves_all_fields() {
    let store = RelayStore::in_memory().unwrap();
    store
        .upsert_device(&rec("111111111", "host", true, Some("SECRET")))
        .unwrap();
    let got = store.get_device("111111111").unwrap().unwrap();
    assert_eq!(got.name, "host");
    assert!(got.pinned);
    assert_eq!(got.totp_secret.as_deref(), Some("SECRET"));
    assert_eq!(got.host_cert_b64.as_deref(), Some("cert"));
    assert_eq!(got.last_seen, 42.0);
    assert!(store.device_exists("111111111").unwrap());
    assert!(!store.device_exists("nope").unwrap());
    assert!(store.device_last_seen("111111111").unwrap().is_some());

    // Mutations write through.
    assert!(store.set_device_pinned("111111111", false).unwrap());
    assert!(store.set_device_totp("111111111", None).unwrap());
    assert!(store.set_device_last_seen("111111111", 99.0).unwrap());
    let got = store.get_device("111111111").unwrap().unwrap();
    assert!(!got.pinned);
    assert!(got.totp_secret.is_none());
    assert_eq!(got.last_seen, 99.0);
    // Non-existent target -> no row touched.
    assert!(!store.set_device_pinned("zzz", true).unwrap());
}

#[test]
fn password_rotation_overwrites_hash() {
    let store = RelayStore::in_memory().unwrap();
    store
        .upsert_device(&rec("333333333", "host", false, None))
        .unwrap();
    let original = store.get_device("333333333").unwrap().unwrap();
    assert_eq!(original.password_hash, "hash");

    // Rotate to a real scrypt hash; the previous value is gone immediately.
    let new_hash = crate::auth::hash_password("new-secret");
    assert!(
        store
            .set_device_password_hash("333333333", &new_hash)
            .unwrap()
    );
    let rotated = store.get_device("333333333").unwrap().unwrap();
    assert_eq!(rotated.password_hash, new_hash);
    assert!(crate::auth::verify_password(
        "new-secret",
        &rotated.password_hash
    ));
    assert!(!crate::auth::verify_password(
        "stale-secret",
        &rotated.password_hash
    ));

    // Unknown device -> no row touched.
    assert!(
        !store
            .set_device_password_hash("missing", &new_hash)
            .unwrap()
    );
}

#[test]
fn reregister_is_atomic_and_token_gated() {
    let store = RelayStore::in_memory().unwrap();
    store
        .upsert_device(&rec("777777777", "owner", false, None))
        .unwrap();
    // Wrong token -> rejected, no mutation.
    assert_eq!(
        store
            .reregister_device("777777777", "evil", "linux", None, "wrong", 1.0)
            .unwrap(),
        ReregisterResult::InvalidToken
    );
    assert_eq!(
        store.get_device("777777777").unwrap().unwrap().name,
        "owner"
    );
    // Correct token -> updated; host_cert kept when None supplied.
    assert_eq!(
        store
            .reregister_device("777777777", "owner2", "ios", None, "tok", 2.0)
            .unwrap(),
        ReregisterResult::Ok
    );
    let got = store.get_device("777777777").unwrap().unwrap();
    assert_eq!(got.name, "owner2");
    assert_eq!(got.platform, "ios");
    assert_eq!(got.last_seen, 2.0);
    assert_eq!(got.host_cert_b64.as_deref(), Some("cert"));
    // Unknown id -> NotFound (caller creates fresh).
    assert_eq!(
        store
            .reregister_device("000000000", "x", "y", None, "tok", 0.0)
            .unwrap(),
        ReregisterResult::NotFound
    );
}

#[test]
fn write_failures_are_reported_not_swallowed() {
    let store = RelayStore::in_memory().unwrap();
    store
        .conn
        .lock()
        .unwrap()
        .execute_batch(
            "CREATE TRIGGER no_sessions BEFORE INSERT ON sessions
                 BEGIN SELECT RAISE(ABORT, 'disk full'); END;
                 CREATE TRIGGER no_history BEFORE INSERT ON session_history
                 BEGIN SELECT RAISE(ABORT, 'disk full'); END;",
        )
        .unwrap();
    let error = store
        .insert_session("s", "d", "t", "WEBRTC", 1.0)
        .unwrap_err();
    assert!(!error.is_busy(), "{error}");
    assert!(store.insert_session_log(&log("s", "d", 1.0)).is_err());
    assert!(
        store
            .insert_session_with_log("t", "h", &log("s", "d", 1.0))
            .is_err()
    );
    assert!(store.get_session("s").unwrap().is_none());
}

#[test]
fn session_and_history_rows_are_written_atomically() {
    let store = RelayStore::in_memory().unwrap();
    store
        .conn
        .lock()
        .unwrap()
        .execute_batch(
            "CREATE TRIGGER no_history BEFORE INSERT ON session_history
                 BEGIN SELECT RAISE(ABORT, 'disk full'); END;",
        )
        .unwrap();
    assert!(
        store
            .insert_session_with_log("t", "h", &log("s", "d", 1.0))
            .is_err()
    );
    // The ledger row must not survive the failed history insert.
    assert!(store.get_session("s").unwrap().is_none());
}

#[test]
fn support_code_survives_a_failed_session_transaction() {
    let store = RelayStore::in_memory().unwrap();
    store
        .insert_support_code("HELPER", "device", "unused", 20.0)
        .unwrap();
    store
        .conn
        .lock()
        .unwrap()
        .execute_batch(
            "CREATE TRIGGER no_history BEFORE INSERT ON session_history
         BEGIN SELECT RAISE(ABORT, 'disk full'); END;",
        )
        .unwrap();
    let entry = log("session", "device", 1.0);
    assert!(
        store
            .open_support_session("HELPER", "viewer", "host", &entry)
            .is_err()
    );
    assert!(store.support_code_exists("HELPER").unwrap());
    assert!(store.get_session("session").unwrap().is_none());

    store
        .conn
        .lock()
        .unwrap()
        .execute_batch("DROP TRIGGER no_history")
        .unwrap();
    assert!(
        store
            .open_support_session("HELPER", "viewer", "host", &entry)
            .unwrap()
    );
    assert!(!store.support_code_exists("HELPER").unwrap());
    assert!(store.get_session("session").unwrap().is_some());
}

#[test]
fn exhausted_pool_is_a_typed_busy_error_not_a_panic() {
    let path = temp_db("busy");
    let store = RelayStore::open(&path).unwrap();
    let held: Vec<_> = (0..store.max_connections())
        .map(|_| store.conn.lock().unwrap())
        .collect();
    let Err(error) = store.get_device("123") else {
        panic!("an exhausted pool must not yield a connection");
    };
    assert!(error.is_busy(), "{error}");
    drop(held);
    assert!(store.get_device("123").unwrap().is_none());
    let _ = std::fs::remove_dir_all(path.parent().unwrap());
}

#[test]
fn failed_delete_does_not_redeem_a_support_code() {
    let store = RelayStore::in_memory().unwrap();
    assert!(
        store
            .insert_support_code("ONE", "dev", "hash", 10.0)
            .unwrap()
    );
    store.conn.lock().unwrap().execute_batch("CREATE TRIGGER prevent_delete BEFORE DELETE ON support_codes BEGIN SELECT RAISE(ABORT, 'unavailable'); END;").unwrap();
    assert!(store.take_support_code("ONE", 1.0).is_err());
    assert!(store.support_code_exists("ONE").unwrap());
}

#[test]
fn support_codes_are_never_overwritten() {
    let store = RelayStore::in_memory().unwrap();
    assert!(store.insert_support_code("C", "dev-a", "ha", 10.0).unwrap());
    assert!(!store.insert_support_code("C", "dev-b", "hb", 10.0).unwrap());
    assert_eq!(
        store.take_support_code("C", 1.0).unwrap().unwrap().0,
        "dev-a"
    );
}

#[test]
fn expired_support_codes_cannot_be_redeemed() {
    let store = RelayStore::in_memory().unwrap();
    assert!(
        store
            .insert_support_code("OLD", "dev", "hash", 10.0)
            .unwrap()
    );
    // At/after expiry the atomic redeem matches nothing...
    assert!(store.take_support_code("OLD", 10.0).unwrap().is_none());
    assert!(store.take_support_code("OLD", 11.0).unwrap().is_none());
    // ...and leaves the row for the eviction sweep.
    assert!(store.support_code_exists("OLD").unwrap());
    assert_eq!(store.prune_expired_support_codes(11.0).unwrap(), 1);
}

#[test]
fn pooled_concurrent_redeemers_have_exactly_one_winner() {
    let path = temp_db("support-race");
    let store = std::sync::Arc::new(RelayStore::open(&path).unwrap());
    let racers = store.max_connections() as usize;
    for round in 0..24 {
        let code = format!("ONCE-{round}");
        assert!(
            store
                .insert_support_code(&code, "dev", "hash", 1e12)
                .unwrap()
        );
        let barrier = std::sync::Arc::new(std::sync::Barrier::new(racers));
        let outcomes: Vec<_> = std::thread::scope(|scope| {
            let handles: Vec<_> = (0..racers)
                .map(|_| {
                    let store = store.clone();
                    let code = code.clone();
                    let barrier = barrier.clone();
                    scope.spawn(move || {
                        barrier.wait();
                        store.take_support_code(&code, 1.0)
                    })
                })
                .collect();
            handles
                .into_iter()
                .map(|handle| handle.join().unwrap())
                .collect()
        });
        let winners = outcomes
            .iter()
            .filter(|outcome| matches!(outcome, Ok(Some(_))))
            .count();
        // A loser may see Busy under contention, never a second success.
        assert!(
            outcomes
                .iter()
                .all(|outcome| outcome.is_ok() || matches!(outcome, Err(error) if error.is_busy())),
            "unexpected redeem error"
        );
        assert_eq!(winners, 1, "support code redeemed more than once");
        assert!(!store.support_code_exists(&code).unwrap());
    }
    drop(store);
    let _ = std::fs::remove_dir_all(path.parent().unwrap());
}

#[test]
fn support_codes_are_consumed_atomically() {
    let store = RelayStore::in_memory().unwrap();
    assert!(
        store
            .insert_support_code("ABC123", "dev", "hash", 10.0)
            .unwrap()
    );
    assert!(store.support_code_exists("ABC123").unwrap());
    let taken = store.take_support_code("ABC123", 1.0).unwrap().unwrap();
    assert_eq!(taken, ("dev".into(), "hash".into(), 10.0));
    // Consumed -> gone.
    assert!(!store.support_code_exists("ABC123").unwrap());
    assert!(store.take_support_code("ABC123", 1.0).unwrap().is_none());
    // Expiry pruning.
    store.insert_support_code("OLD", "d", "h", 1.0).unwrap();
    store.insert_support_code("NEW", "d", "h", 100.0).unwrap();
    store.prune_expired_support_codes(50.0).unwrap();
    assert!(!store.support_code_exists("OLD").unwrap());
    assert!(store.support_code_exists("NEW").unwrap());
}

fn template(now: f64) -> DeviceRecord {
    DeviceRecord {
        last_seen: now,
        ..rec("", "web", false, None)
    }
}

fn sequential_ids() -> impl FnMut() -> String {
    let mut next = 100_000_000u64;
    move || {
        next += 1;
        next.to_string()
    }
}

#[test]
fn create_device_enforces_total_and_per_source_caps() {
    let store = RelayStore::in_memory().unwrap();
    let limits = RegistrationLimits {
        max_devices: 4,
        max_per_source: 2,
        source_window_secs: 100.0,
    };
    let mut ids = sequential_ids();
    let now = 1_000.0;
    for _ in 0..2 {
        assert!(matches!(
            store
                .create_device(&template(now), "net-a", &limits, &mut ids)
                .unwrap(),
            NewDeviceOutcome::Created(_)
        ));
    }
    assert_eq!(
        store
            .create_device(&template(now), "net-a", &limits, &mut ids)
            .unwrap(),
        NewDeviceOutcome::SourceCapReached
    );
    // The per-source window slides: registrations older than the window
    // no longer count against the source.
    assert!(matches!(
        store
            .create_device(&template(now + 101.0), "net-a", &limits, &mut ids)
            .unwrap(),
        NewDeviceOutcome::Created(_)
    ));
    assert!(matches!(
        store
            .create_device(&template(now), "net-b", &limits, &mut ids)
            .unwrap(),
        NewDeviceOutcome::Created(_)
    ));
    assert_eq!(
        store
            .create_device(&template(now), "net-c", &limits, &mut ids)
            .unwrap(),
        NewDeviceOutcome::TotalCapReached
    );
    assert_eq!(store.list_devices().unwrap().len(), 4);
}

#[test]
fn create_device_retries_id_collisions_instead_of_overwriting() {
    let store = RelayStore::in_memory().unwrap();
    store
        .upsert_device(&rec("555555555", "existing", false, None))
        .unwrap();
    let mut candidates = vec!["555555555".to_string(), "666666666".to_string()].into_iter();
    let outcome = store
        .create_device(
            &template(5.0),
            "net",
            &RegistrationLimits::default(),
            || candidates.next().unwrap(),
        )
        .unwrap();
    assert_eq!(outcome, NewDeviceOutcome::Created("666666666".into()));
    assert_eq!(
        store.get_device("555555555").unwrap().unwrap().name,
        "existing"
    );
}

#[test]
fn only_never_used_devices_are_pruned() {
    let store = RelayStore::in_memory().unwrap();
    let limits = RegistrationLimits::default();
    let created = |store: &RelayStore, id: &str, at: f64| {
        let mut once = Some(id.to_string());
        store
            .create_device(&template(at), "net", &limits, || once.take().unwrap())
            .unwrap()
    };
    created(&store, "100000001", 1_000.0); // never used, old
    created(&store, "100000002", 1_000.0); // used (heartbeat), old
    created(&store, "100000003", 1_000.0); // pinned, old
    created(&store, "100000004", 9_000.0); // never used, recent
    store.set_device_last_seen("100000002", 1_500.0).unwrap();
    store.set_device_pinned("100000003", true).unwrap();
    // A legacy/imported row (created_at = 0) is never pruned.
    store
        .upsert_device(&rec("100000005", "legacy", false, None))
        .unwrap();

    assert_eq!(store.prune_unused_devices(10_000.0, 3_600.0).unwrap(), 1);
    assert!(!store.device_exists("100000001").unwrap());
    for kept in ["100000002", "100000003", "100000004", "100000005"] {
        assert!(store.device_exists(kept).unwrap(), "{kept}");
    }
}

#[test]
fn session_history_is_newest_first_and_bounded() {
    let store = RelayStore::in_memory().unwrap();
    for i in 0..(MAX_SESSION_HISTORY + 50) {
        store
            .insert_session_log(&log(&format!("s{i}"), "dev", i as f64))
            .unwrap();
    }
    let recent = store.recent_session_logs(5).unwrap();
    assert_eq!(recent.len(), 5);
    // Newest first.
    assert_eq!(
        recent[0].session_id,
        format!("s{}", MAX_SESSION_HISTORY + 49)
    );
    // The cap trimmed the oldest; only MAX_SESSION_HISTORY rows survive.
    assert!(store.find_session_log("s0").unwrap().is_none());
    let newest = format!("s{}", MAX_SESSION_HISTORY + 49);
    assert!(store.find_session_log(&newest).unwrap().is_some());
    // Finalize stamps ended_at once.
    store
        .finalize_session_logs(std::slice::from_ref(&newest), 999.0)
        .unwrap();
    assert_eq!(
        store.find_session_log(&newest).unwrap().unwrap().ended_at,
        Some(999.0)
    );
}

#[test]
fn session_history_is_scoped_to_authenticated_device() {
    let store = RelayStore::in_memory().unwrap();
    for (session_id, device_id, timestamp) in [
        ("a-1", "device-a", 1.0),
        ("b-1", "device-b", 2.0),
        ("a-2", "device-a", 3.0),
    ] {
        store
            .insert_session_log(&log(session_id, device_id, timestamp))
            .unwrap();
    }

    let device_a = store
        .recent_session_logs_for_device("device-a", 10)
        .unwrap();

    assert_eq!(device_a.len(), 2);
    assert_eq!(device_a[0].session_id, "a-2");
    assert!(device_a.iter().all(|entry| entry.device_id == "device-a"));
}

#[test]
fn sessions_ledger_insert_get_end() {
    let store = RelayStore::in_memory().unwrap();
    store
        .insert_session("sess", "dev", "tok", "MOQ", 10.0)
        .unwrap();
    let row = store.get_session("sess").unwrap().unwrap();
    assert_eq!(row.device_id, "dev");
    assert_eq!(row.transport, "MOQ");
    assert_eq!(row.started_at, 10.0);
    assert!(row.ended_at.is_none());
    store.end_session("sess", 20.0).unwrap();
    assert_eq!(
        store.get_session("sess").unwrap().unwrap().ended_at,
        Some(20.0)
    );
    // Re-insert clears ended_at (session revived).
    store
        .insert_session("sess", "dev", "tok2", "MOQ", 10.0)
        .unwrap();
    assert!(
        store
            .get_session("sess")
            .unwrap()
            .unwrap()
            .ended_at
            .is_none()
    );
}

#[test]
fn list_open_sessions_skips_ended_and_returns_token() {
    let store = RelayStore::in_memory().unwrap();
    store
        .insert_session("live", "dev", "tok-live", "WEBRTC", 1.0)
        .unwrap();
    store
        .insert_session("done", "dev", "tok-done", "WEBRTC", 2.0)
        .unwrap();
    store.end_session("done", 3.0).unwrap();
    let open = store.list_open_sessions().unwrap();
    assert_eq!(open.len(), 1);
    assert_eq!(open[0].session_id, "live");
    assert_eq!(open[0].token, "tok-live");
    assert_eq!(open[0].device_id, "dev");
    assert_eq!(open[0].transport, "WEBRTC");
}

#[test]
fn migrate_from_json_imports_then_renames_to_bak() {
    let db_path = temp_db("mig");
    let dir = db_path.parent().unwrap().to_path_buf();
    let json_path = dir.join("devices.json");

    // A legacy registry exactly as the old code serialized it (camelCase serde
    // renames + an entry whose `id` field is empty and must be backfilled).
    let legacy = serde_json::json!({
        "111111111": {
            "id": "111111111", "name": "host-a", "platform": "macos",
            "public_key": "pk", "password_hash": "h", "token": "tok-a",
            "agreedTransport": "WEBRTC", "hostCertB64": "CERT", "lastSeen": 7.0,
            "pinned": true, "totp_secret": "SECRET"
        },
        "222222222": {
            "id": "", "name": "host-b", "platform": "linux",
            "password_hash": "h2", "token": "tok-b", "lastSeen": 8.0, "pinned": false
        }
    });
    std::fs::write(&json_path, legacy.to_string()).unwrap();

    let store = RelayStore::open(&db_path).unwrap();
    store.migrate_from_json(&json_path).unwrap();

    // Both rows imported; the empty `id` was backfilled from the map key.
    let a = store.get_device("111111111").unwrap().unwrap();
    assert_eq!(a.name, "host-a");
    assert!(a.pinned);
    assert_eq!(a.totp_secret.as_deref(), Some("SECRET"));
    let b = store.get_device("222222222").unwrap().unwrap();
    assert_eq!(b.name, "host-b");

    // The legacy file was renamed aside (.bak), original path gone.
    assert!(!json_path.exists());
    assert!(dir.join("devices.bak").exists());

    // Re-running migration is a no-op (no legacy file present).
    store.migrate_from_json(&json_path).unwrap();

    std::fs::remove_dir_all(&dir).ok();
}
