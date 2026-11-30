use super::storage::V3_PREFIX;
use super::*;
use crate::trust_key::{KeySource, KeyStores};
use std::fs;
use std::path::Path;
use std::time::Instant;

fn identity() -> Vec<u8> {
    b"host-certificate".to_vec()
}

fn scopes() -> Vec<String> {
    vec!["view".into(), "input".into()]
}

#[test]
fn valid_primary_ignores_and_removes_interrupted_temporary_writes() {
    let root =
        std::env::temp_dir().join(format!("lumina-trust-partial-temp-{}", std::process::id()));
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store
        .enroll("phone", "Phone", "fixture-secret", &scopes())
        .unwrap();
    let live = LiveTrustState::new(
        DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap(),
        None,
    );
    let committed = fs::read(&path).unwrap();
    for interrupted in [
        b"lumina-trust:v2:!".as_slice(),
        b"lumina-trust:v2:",
        b"{truncated",
    ] {
        fs::write(recovery_path(&path), interrupted).unwrap();
        let reopened = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        assert_eq!(reopened.list().count(), 1);
        assert_eq!(fs::read(&path).unwrap(), committed);
        assert!(!recovery_path(&path).exists());
        fs::write(recovery_path(&path), interrupted).unwrap();
        live.refresh().unwrap();
        assert!(!live.session_revoked("phone"));
        assert!(!recovery_path(&path).exists());
    }
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn encrypted_primary_corruption_recovers_only_a_valid_same_host_candidate() {
    let root = std::env::temp_dir().join(format!(
        "lumina-trust-corrupt-primary-{}",
        std::process::id()
    ));
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store
        .enroll("phone", "Phone", "fixture-secret", &scopes())
        .unwrap();
    let committed = fs::read(&path).unwrap();
    let mut tampered = committed.clone();
    let last = tampered.len() - 1;
    tampered[last] = if tampered[last] == b'A' { b'B' } else { b'A' };
    for damaged in [
        b"lumina-trust:v2:!".to_vec(),
        b"lumina-trust:v2:".to_vec(),
        tampered,
    ] {
        fs::write(&path, &damaged).unwrap();
        fs::write(recovery_path(&path), &committed).unwrap();
        let recovered = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        assert_eq!(
            recovered.state.devices["phone"].credential,
            "fixture-secret"
        );
        assert!(!recovery_path(&path).exists());
    }
    let mut foreign = store.state.clone();
    foreign.host_certificate_b64 =
        base64::engine::general_purpose::STANDARD.encode(b"foreign-host");
    write_state_atomic(&path, &foreign).unwrap();
    let foreign_bytes = fs::read(&path).unwrap();
    fs::write(recovery_path(&path), &committed).unwrap();
    assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
    assert_eq!(fs::read(&path).unwrap(), foreign_bytes);
    // A foreign recovery cannot replace a damaged primary either.
    fs::write(&path, b"lumina-trust:v2:!").unwrap();
    fs::write(recovery_path(&path), &foreign_bytes).unwrap();
    assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
    assert_eq!(fs::read(&path).unwrap(), b"lumina-trust:v2:!");
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn independent_instances_preserve_grants_and_observe_revocation() {
    let root =
        std::env::temp_dir().join(format!("lumina-trust-transactions-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    let mut first = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    let mut stale = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    first.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
    stale.enroll("phone-b", "B", "secret-b", &scopes()).unwrap();
    assert_eq!(stale.list().count(), 2);

    // A store opened before enrollment must still be able to revoke it.
    first.revoke("phone-b").unwrap();
    assert!(stale.enroll("phone-b", "B", "new-b", &scopes()).is_err());
    assert!(stale.rotate("phone-b", "rotated-b").is_err());
    stale.rotate("phone-a", "rotated-a").unwrap();
    let final_store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    assert_eq!(final_store.list().count(), 2);
    assert_eq!(
        final_store.state.devices["phone-b"].status,
        TrustStatus::Revoked
    );
    assert_eq!(final_store.state.devices["phone-a"].credential, "rotated-a");
    assert_eq!(final_store.state.devices["phone-a"].credential_version, 2);
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn stale_writers_do_not_restore_deleted_or_replaced_stores() {
    let root = std::env::temp_dir().join(format!(
        "lumina-trust-transaction-identity-{}",
        std::process::id()
    ));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    let mut first = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    first.enroll("phone", "Phone", "secret", &scopes()).unwrap();
    let mut stale = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    first.delete("phone").unwrap();
    assert!(stale.rotate("phone", "new-secret").is_err());
    assert!(!stale.delete("phone").unwrap());
    fs::remove_file(&path).unwrap();
    assert!(stale.enroll("phone", "Phone", "secret", &scopes()).is_err());
    assert!(!path.exists());

    let replacement = DeviceTrustStore::load_or_migrate(&path, b"replacement-host", None).unwrap();
    assert!(stale.enroll("phone", "Phone", "secret", &scopes()).is_err());
    let fresh = DeviceTrustStore::load_or_migrate(&path, b"replacement-host", None).unwrap();
    assert_eq!(
        fresh.state.host_certificate_b64,
        replacement.state.host_certificate_b64
    );
    assert_eq!(fresh.list().count(), 0);
    fs::remove_dir_all(root).unwrap();
}

// Invoked by the process regression below. Environment belongs only to
// spawned children, never to the parallel test runner's global state.
#[test]
fn cross_process_transaction_worker() {
    let Some(root) = std::env::var_os("LUMINA_TRUST_TRANSACTION_FIXTURE") else {
        return;
    };
    let root = PathBuf::from(root);
    let operation = std::env::var("LUMINA_TRUST_TRANSACTION_OPERATION").unwrap();
    let mut store =
        DeviceTrustStore::load_or_migrate(root.join("device-trust.json"), &identity(), None)
            .unwrap();
    fs::write(root.join(format!("ready-{operation}")), []).unwrap();
    let started = Instant::now();
    while !root.join("go").exists() {
        assert!(
            started.elapsed() < Duration::from_secs(10),
            "parent never released transaction barrier"
        );
        std::thread::sleep(Duration::from_millis(5));
    }
    match operation.as_str() {
        "enroll-a" | "enroll-b" => {
            store
                .enroll(&operation, &operation, "new-fixture-secret", &scopes())
                .unwrap();
        }
        "revoke" => {
            store.revoke("revoked").unwrap();
        }
        "rotate" => {
            store.rotate("rotated", "rotated-fixture-secret").unwrap();
        }
        "delete" => {
            assert!(store.delete("deleted").unwrap());
        }
        _ => panic!("unknown fixture operation"),
    }
}

#[test]
fn cross_process_transactions_preserve_enrollment_revocation_rotation_and_deletion() {
    let root = std::env::temp_dir().join(format!(
        "lumina-trust-process-transactions-{}",
        std::process::id()
    ));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    let mut initial = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    for device in ["revoked", "rotated", "deleted"] {
        initial
            .enroll(device, device, "old-fixture-secret", &scopes())
            .unwrap();
    }
    let operations = ["enroll-a", "enroll-b", "revoke", "rotate", "delete"];
    let children: Vec<_> = operations
        .iter()
        .map(|operation| {
            std::process::Command::new(std::env::current_exe().unwrap())
                .args([
                    "--exact",
                    "trust_store::tests::cross_process_transaction_worker",
                    "--nocapture",
                ])
                .env("LUMINA_TRUST_TRANSACTION_FIXTURE", &root)
                .env("LUMINA_TRUST_TRANSACTION_OPERATION", operation)
                .stdout(std::process::Stdio::piped())
                .stderr(std::process::Stdio::piped())
                .spawn()
                .unwrap()
        })
        .collect();
    let started = Instant::now();
    // All stores must hold the same old snapshot before any writes start.
    while operations
        .iter()
        .any(|operation| !root.join(format!("ready-{operation}")).exists())
    {
        assert!(
            started.elapsed() < Duration::from_secs(10),
            "child failed to open fixture store"
        );
        std::thread::sleep(Duration::from_millis(5));
    }
    fs::write(root.join("go"), []).unwrap();
    for mut child in children {
        let started = Instant::now();
        while child.try_wait().unwrap().is_none() {
            if started.elapsed() >= Duration::from_secs(10) {
                let _ = child.kill();
                let _ = child.wait();
                panic!("fixture worker deadlocked during a trust transaction");
            }
            std::thread::sleep(Duration::from_millis(5));
        }
        let output = child.wait_with_output().unwrap();
        assert!(
            output.status.success(),
            "fixture worker failed: {} {}",
            String::from_utf8_lossy(&output.stdout),
            String::from_utf8_lossy(&output.stderr)
        );
    }
    let final_store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    assert_eq!(final_store.list().count(), 4);
    assert_eq!(
        final_store.state.devices["revoked"].status,
        TrustStatus::Revoked
    );
    assert_eq!(
        final_store.state.devices["rotated"].credential,
        "rotated-fixture-secret"
    );
    assert_eq!(final_store.state.devices["rotated"].credential_version, 2);
    assert!(!final_store.state.devices.contains_key("deleted"));
    assert!(final_store.state.devices.contains_key("enroll-a"));
    assert!(final_store.state.devices.contains_key("enroll-b"));
    assert_eq!(
        final_store.state.revision,
        initial.state.revision + operations.len() as u64
    );
    assert!(!recovery_path(&path).exists());
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn concurrent_first_open_and_recovery_share_the_store_transaction() {
    let root = std::env::temp_dir().join(format!(
        "lumina-trust-open-transactions-{}",
        std::process::id()
    ));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    for recover in [false, true] {
        if recover {
            let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
            store
                .enroll("phone", "Phone", "fixture-secret", &scopes())
                .unwrap();
            let committed = fs::read(&path).unwrap();
            fs::write(&path, b"{bad").unwrap();
            fs::write(recovery_path(&path), committed).unwrap();
        }
        let barrier = std::sync::Arc::new(std::sync::Barrier::new(4));
        let handles: Vec<_> = (0..4)
            .map(|_| {
                let path = path.clone();
                let barrier = barrier.clone();
                std::thread::spawn(move || {
                    barrier.wait();
                    DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap()
                })
            })
            .collect();
        for handle in handles {
            let store = handle.join().unwrap();
            assert_eq!(store.list().count(), usize::from(recover));
        }
        assert!(!recovery_path(&path).exists());
    }
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn durable_trust_seals_credentials_and_migrates_without_repairing() {
    let root = std::env::temp_dir().join(format!("lumina-trust-sealed-{}", std::process::id()));
    let path = root.join("device-trust.json");
    let _ = fs::remove_dir_all(&root);
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store
        .enroll("phone", "Phone", "must-not-appear-on-disk", &scopes())
        .unwrap();
    let raw = fs::read(&path).unwrap();
    assert!(!String::from_utf8_lossy(&raw).contains("must-not-appear-on-disk"));
    let recovered = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    assert_eq!(
        recovered.active_credentials()[0].credential,
        b"must-not-appear-on-disk"
    );
    // Once a sealed store exists, a plaintext file put in its place is
    // refused and left alone, even in a fresh process.
    let sealed = fs::read(&path).unwrap();
    fs::write(&path, serde_json::to_vec(&store.state).unwrap()).unwrap();
    crate::trust_store::forget_revision_anchors();
    assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
    fs::write(&path, &sealed).unwrap();
    // A store that was never sealed (no anchor anywhere) is still migrated
    // before it is admitted.
    let fresh_root = root.join("never-sealed");
    let fresh_path = fresh_root.join("device-trust.json");
    fs::create_dir_all(&fresh_root).unwrap();
    fs::write(&fresh_path, serde_json::to_vec(&store.state).unwrap()).unwrap();
    let migrated = DeviceTrustStore::load_or_migrate(&fresh_path, &identity(), None).unwrap();
    assert_eq!(
        migrated.active_credentials()[0].credential,
        b"must-not-appear-on-disk"
    );
    assert!(
        fs::read(&fresh_path)
            .unwrap()
            .starts_with(V3_PREFIX.as_bytes())
    );
    assert!(sealed.starts_with(V3_PREFIX.as_bytes()));
    assert!(!String::from_utf8_lossy(&sealed).contains("must-not-appear-on-disk"));
    // Losing the wrapping key fails closed and leaves the store intact.
    let header = parse_v3(&sealed).unwrap().unwrap();
    let key_file = KeyStores::for_store(&path).file_path(header.id);
    fs::remove_file(&key_file).unwrap();
    crate::trust_key::forget_cached_keys();
    assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
    assert_eq!(fs::read(&path).unwrap(), sealed);
    let _ = fs::remove_dir_all(root);
}

#[test]
fn a_store_rolled_back_to_an_earlier_sealed_copy_is_refused() {
    let root = std::env::temp_dir().join(format!("lumina-trust-rollback-{}", std::process::id()));
    let path = root.join("device-trust.json");
    let _ = fs::remove_dir_all(&root);
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store
        .enroll("phone", "Phone", "phone-secret", &scopes())
        .unwrap();
    let before_revocation = fs::read(&path).unwrap();
    store.revoke("phone").unwrap();
    let revoked = fs::read(&path).unwrap();

    // The earlier copy is sealed under the same key and decrypts fine, but
    // it would bring the revoked phone back.
    fs::write(&path, &before_revocation).unwrap();
    assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
    let live = LiveTrustState::new(
        {
            fs::write(&path, &revoked).unwrap();
            DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap()
        },
        None,
    );
    fs::write(&path, &before_revocation).unwrap();
    assert!(live.refresh().is_err(), "the running host refuses it");
    assert!(live.active_credentials().is_empty());
    // A fresh process finds the anchor kept with the key.
    crate::trust_store::forget_revision_anchors();
    crate::trust_key::forget_cached_keys();
    let error = DeviceTrustStore::load_or_migrate(&path, &identity(), None)
        .err()
        .expect("a restarted host refuses the rolled-back store")
        .to_string();
    assert!(error.contains("older"), "{error}");
    assert_eq!(
        fs::read(&path).unwrap(),
        before_revocation,
        "left untouched"
    );

    // Moving the store aside and pairing again works, and the old copy
    // stays refused afterwards.
    fs::remove_file(&path).unwrap();
    let mut fresh = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    assert_eq!(fresh.list().count(), 0);
    fresh
        .enroll("laptop", "Laptop", "laptop-secret", &scopes())
        .unwrap();
    fs::write(&path, &before_revocation).unwrap();
    crate::trust_store::forget_revision_anchors();
    assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
    let _ = fs::remove_dir_all(root);
}

fn v3_header_of(path: &Path) -> (KeySource, String) {
    let bytes = fs::read(path).unwrap();
    let header = parse_v3(&bytes).unwrap().unwrap();
    (header.source, header.id.to_owned())
}

#[test]
fn v2_stores_migrate_to_v3_and_retire_the_sibling_key() {
    let root = std::env::temp_dir().join(format!("lumina-trust-v2-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let mut devices = BTreeMap::new();
    let mut device = legacy_device("v2-secret".into());
    device.device_id = "phone".into();
    devices.insert("phone".to_owned(), device);
    let state = TrustState {
        schema: CURRENT_SCHEMA,
        revision: 3,
        host_certificate_b64: base64::engine::general_purpose::STANDARD.encode(identity()),
        devices,
    };
    let v2_key = [9u8; 32];
    fs::write(path.with_extension("key"), v2_key).unwrap();
    let sealed = lumina_crypto::vault::seal(&v2_key, &serde_json::to_vec(&state).unwrap()).unwrap();
    fs::write(
        &path,
        format!(
            "lumina-trust:v2:{}",
            base64::engine::general_purpose::STANDARD.encode(sealed)
        ),
    )
    .unwrap();

    let store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    assert_eq!(store.active_credentials()[0].credential, b"v2-secret");
    let (source, id) = v3_header_of(&path);
    assert_eq!(source, KeySource::File);
    // The wrapping key lives in its own key directory, the v2 sibling is gone.
    assert!(KeyStores::for_store(&path).file_path(&id).exists());
    assert!(!path.with_extension("key").exists());
    // And the migrated store keeps working across reloads and writes.
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store
        .enroll("laptop", "Laptop", "laptop-secret", &scopes())
        .unwrap();
    assert_eq!(v3_header_of(&path), (source, id));
    let _ = fs::remove_dir_all(root);
}

#[test]
fn decrypt_failures_are_explained_and_never_reset_trust() {
    let root = std::env::temp_dir().join(format!("lumina-trust-wrongkey-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store
        .enroll("phone", "Phone", "kept-secret", &scopes())
        .unwrap();
    let committed = fs::read(&path).unwrap();
    let (_, id) = v3_header_of(&path);

    // Model a backup containing the wrong key bytes under the correct ID.
    // Keep the header/binding intact so this exercises AEAD failure itself.
    let stores = KeyStores::for_store(&path);
    let key_file = stores.file_path(&id);
    let correct_key = fs::read(&key_file).unwrap();
    let other = stores.create().unwrap();
    fs::write(&key_file, other.bytes()).unwrap();
    crate::trust_key::forget_cached_keys();
    let error = match DeviceTrustStore::load_or_migrate(&path, &identity(), None) {
        Ok(_) => panic!("a store sealed under another key must not open"),
        Err(error) => error.to_string(),
    };
    assert!(error.contains("could not be decrypted"), "{error}");
    assert!(error.contains("Nothing was changed"), "{error}");
    assert_eq!(fs::read(&path).unwrap(), committed, "store untouched");

    // Restoring the original record recovers every device.
    fs::write(key_file, correct_key).unwrap();
    crate::trust_key::forget_cached_keys();
    let store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    assert_eq!(store.active_credentials()[0].credential, b"kept-secret");
    let _ = fs::remove_dir_all(root);
}

#[test]
fn legacy_password_is_migrated_without_replacing_host_identity() {
    let root = std::env::temp_dir().join(format!("lumina-trust-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    let store =
        DeviceTrustStore::load_or_migrate(&path, &identity(), Some("legacy-secret")).unwrap();
    assert_eq!(store.list().count(), 1);
    assert_eq!(store.active_credentials()[0].device_id, LEGACY_DEVICE_ID);
    let other = DeviceTrustStore::load_or_migrate(&path, b"different-host", Some("new-secret"));
    assert!(other.is_err());
    let _ = fs::remove_dir_all(root);
}

#[test]
fn revocation_and_rotation_are_scoped_to_one_device() {
    let root = std::env::temp_dir().join(format!("lumina-trust-scope-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone-a", "A", "old-a", &scopes()).unwrap();
    store.enroll("phone-b", "B", "old-b", &scopes()).unwrap();
    store.revoke("phone-a").unwrap();
    store.rotate("phone-b", "new-b").unwrap();

    let active = store.active_credentials();
    assert_eq!(active.len(), 1);
    assert_eq!(active[0].device_id, "phone-b");
    assert_eq!(active[0].credential, b"new-b");
    assert_eq!(
        store
            .list()
            .find(|record| record.device_id == "phone-a")
            .unwrap()
            .status,
        TrustStatus::Revoked
    );
    let _ = fs::remove_dir_all(root);
}

#[test]
fn valid_recovery_file_wins_when_primary_is_interrupted() {
    let root = std::env::temp_dir().join(format!("lumina-trust-recovery-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
    let committed = fs::read(&path).unwrap();
    fs::write(&path, b"{bad").unwrap();
    fs::write(recovery_path(&path), committed).unwrap();
    let recovered = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    assert_eq!(recovered.active_credentials()[0].credential, b"secret-a");
    assert!(!recovery_path(&path).exists());
    let _ = fs::remove_dir_all(root);
}

#[test]
fn live_view_sees_revocation_between_auth_and_next_tick() {
    let root = std::env::temp_dir().join(format!("lumina-trust-live-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
    let live = LiveTrustState::new(store, None);

    // Admission snapshot: the device is trusted.
    live.refresh().unwrap();
    assert!(!live.session_revoked("phone-a"));
    assert_eq!(live.active_credentials().len(), 1);

    // A separate CLI process revokes the device; the session's next
    // tick refreshes and must observe the revocation.
    let mut cli = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    cli.revoke("phone-a").unwrap();
    live.refresh().unwrap();
    assert!(live.session_revoked("phone-a"));
    assert!(live.active_credentials().is_empty());

    let _ = fs::remove_dir_all(root);
}

#[tokio::test]
async fn refresh_async_sees_revocation_without_blocking_admission() {
    let root = std::env::temp_dir().join(format!("lumina-trust-live-async-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
    let live = std::sync::Arc::new(LiveTrustState::new(store, None));

    live.refresh_async().await.unwrap();
    assert!(!live.session_revoked("phone-a"));
    let mut cli = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    cli.revoke("phone-a").unwrap();
    live.refresh_async().await.unwrap();
    assert!(live.session_revoked("phone-a"));
    assert!(live.active_credentials().is_empty());

    let _ = fs::remove_dir_all(root);
}

#[test]
fn live_view_treats_deleted_devices_as_revoked() {
    let root =
        std::env::temp_dir().join(format!("lumina-trust-live-delete-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
    let live = LiveTrustState::new(store, None);
    live.refresh().unwrap();
    assert!(!live.session_revoked("phone-a"));

    let mut cli = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    assert!(cli.delete("phone-a").unwrap());
    live.refresh().unwrap();
    assert!(live.session_revoked("phone-a"));

    let _ = fs::remove_dir_all(root);
}

#[test]
fn anonymous_seed_survives_while_store_stays_unconfigured() {
    let root = std::env::temp_dir().join(format!("lumina-trust-live-anon-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    // Anonymous mode: the store file was never written (no password,
    // no devices), so refresh keeps the synthetic credential.
    let path = root.join("device-trust.json");
    let store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    let seed = TrustedCredential {
        device_id: "anonymous".to_owned(),
        credential: Vec::new(),
        scopes: scopes(),
    };
    let live = LiveTrustState::new(store, Some(seed));
    live.refresh().unwrap();
    assert!(!live.session_revoked("anonymous"));
    assert_eq!(live.active_credentials().len(), 1);

    let _ = fs::remove_dir_all(root);
}

#[test]
fn configuring_the_store_retires_the_anonymous_seed_permanently() {
    let root =
        std::env::temp_dir().join(format!("lumina-trust-live-config-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    let seed = TrustedCredential {
        device_id: "anonymous".to_owned(),
        credential: Vec::new(),
        scopes: scopes(),
    };
    let live = LiveTrustState::new(store, Some(seed));

    // Enroll a real device from a separate CLI process.
    let mut cli = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    cli.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
    live.refresh().unwrap();
    assert!(live.session_revoked("anonymous"));
    assert_eq!(live.active_credentials()[0].device_id, "phone-a");

    // Deleting the last device must NOT re-enable anonymous admission.
    let mut cli = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    assert!(cli.delete("phone-a").unwrap());
    live.refresh().unwrap();
    assert!(live.session_revoked("anonymous"));
    assert!(live.active_credentials().is_empty());

    let _ = fs::remove_dir_all(root);
}

#[test]
fn unreadable_store_keeps_last_good_snapshot_for_sessions() {
    let root =
        std::env::temp_dir().join(format!("lumina-trust-live-corrupt-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
    let live = LiveTrustState::new(store, None);
    live.refresh().unwrap();
    assert!(!live.session_revoked("phone-a"));

    // A corrupt store (no recovery copy) delays revocation decisions
    // instead of disconnecting every session on a transient error.
    fs::write(&path, b"{bad").unwrap();
    assert!(live.refresh().is_err());
    assert!(!live.session_revoked("phone-a"));

    let _ = fs::remove_dir_all(root);
}

#[test]
fn exact_admitted_grant_keeps_only_the_bounded_read_failure_grace() {
    let root =
        std::env::temp_dir().join(format!("lumina-exact-grant-grace-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store
        .enroll("viewer", "Viewer", "fixture-secret", &scopes())
        .unwrap();
    let live = LiveTrustState::with_freshness_grace(store, None, Duration::from_millis(40));
    let admitted = live.active_credentials().pop().unwrap();
    assert!(live.grant_current(&admitted));
    fs::write(&path, b"{bad").unwrap();
    assert!(
        live.refresh().is_err(),
        "fresh admission must fail immediately"
    );
    assert!(
        live.grant_current(&admitted),
        "an admitted exact grant survives a transient read failure"
    );
    std::thread::sleep(Duration::from_millis(60));
    assert!(
        !live.grant_current(&admitted),
        "read failures cannot retain an admitted grant indefinitely"
    );
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn admission_denies_on_the_first_unreadable_configured_store() {
    let root =
        std::env::temp_dir().join(format!("lumina-trust-live-missing-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
    let live = LiveTrustState::new(store, None);
    live.refresh().unwrap();
    assert!(!live.session_revoked("phone-a"));

    // The store file disappears. Admission (refresh's error) must deny
    // on the FIRST failed read — no grace — while the already admitted
    // session survives on the freshness deadline (still warm here).
    fs::remove_file(&path).unwrap();
    let first = live.refresh().unwrap_err();
    assert!(
        first.to_string().contains("unreadable"),
        "admission error must name the unreadable store: {first}"
    );
    assert!(!live.session_revoked("phone-a"));
    // Repeated failures keep denying admission...
    assert!(live.refresh().is_err());

    let _ = fs::remove_dir_all(root);
}

#[cfg(unix)]
#[test]
fn permission_error_denies_admission_immediately() {
    use std::os::unix::fs::PermissionsExt;

    let root = std::env::temp_dir().join(format!("lumina-trust-live-perm-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
    let live = LiveTrustState::new(store, None);
    live.refresh().unwrap();
    assert!(!live.session_revoked("phone-a"));

    // The store directory denies search: the file cannot even be
    // stat'ed. The first refresh already denies admission; the session
    // deadline is what keeps the existing session alive.
    fs::set_permissions(&root, fs::Permissions::from_mode(0o000)).unwrap();
    assert!(live.refresh().is_err());
    assert!(!live.session_revoked("phone-a"));

    fs::set_permissions(&root, fs::Permissions::from_mode(0o700)).unwrap();
    let _ = fs::remove_dir_all(root);
}

#[test]
fn chmod_denying_reads_on_an_unchanged_file_expires_freshness() {
    use std::os::unix::fs::PermissionsExt;

    // The reviewer's scenario: mode changes do not update mtime, so the
    // old stat fast-path kept re-stamping freshness on an unreadable
    // store. With the fast path removed, a warm cache + chmod 000 must
    // deny admission on the very next refresh.
    let root = std::env::temp_dir().join(format!(
        "lumina-trust-chmod-{}-{:?}",
        std::process::id(),
        std::thread::current().id()
    ));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
    let live = LiveTrustState::new(store, None);
    live.refresh().unwrap();
    assert!(!live.session_revoked("phone-a"));

    // File itself denies reads while mtime/length stay identical.
    fs::set_permissions(&path, fs::Permissions::from_mode(0o000)).unwrap();
    assert!(
        live.refresh().is_err(),
        "unchanged stat must not prove readability"
    );

    fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
    let _ = fs::remove_dir_all(root);
}

#[test]
fn session_survives_within_grace_and_terminates_past_it() {
    let root = std::env::temp_dir().join(format!(
        "lumina-trust-live-deadline-{}-{:?}",
        std::process::id(),
        std::thread::current().id()
    ));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
    // A millisecond-scale grace makes the monotonic deadline observable
    // without sleeping for the production constant.
    let live = LiveTrustState::with_freshness_grace(store, None, Duration::from_millis(40));
    live.refresh().unwrap();
    assert!(!live.session_revoked("phone-a"));

    // The store becomes unreadable: within the deadline the last good
    // snapshot keeps the session (transient filesystem error).
    let committed = fs::read(&path).unwrap();
    fs::remove_file(&path).unwrap();
    assert!(live.refresh().is_err());
    assert!(!live.session_revoked("phone-a"));

    // Past the deadline with no successful read, every device counts
    // as revoked-equivalent: the session terminates honestly.
    std::thread::sleep(Duration::from_millis(60));
    assert!(live.session_revoked("phone-a"));

    let _ = fs::remove_dir_all(root);
    drop(committed);
}
#[test]
fn unconfigured_dev_store_stays_permissive_when_file_is_missing() {
    let root = std::env::temp_dir().join(format!(
        "lumina-trust-live-anon-missing-{}",
        std::process::id()
    ));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    // Anonymous mode: the store file was never written (no password,
    // no devices), so refresh keeps the synthetic credential.
    let path = root.join("device-trust.json");
    let store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    let seed = TrustedCredential {
        device_id: "anonymous".to_owned(),
        credential: Vec::new(),
        scopes: scopes(),
    };
    let live = LiveTrustState::new(store, Some(seed));
    live.refresh().unwrap();
    assert!(!live.session_revoked("anonymous"));

    fs::remove_file(&path).unwrap();

    // Never configured: even repeated failed reads stay permissive —
    // there is no snapshot whose loss could weaken admission, and no
    // freshness deadline to run out.
    for _ in 0..5 {
        assert!(live.refresh().is_ok());
    }
    assert!(!live.session_revoked("anonymous"));
    assert_eq!(live.active_credentials().len(), 1);

    let _ = fs::remove_dir_all(root);
}

#[test]
fn fresh_read_resets_the_freshness_deadline() {
    let root = std::env::temp_dir().join(format!(
        "lumina-trust-live-recover-{}-{:?}",
        std::process::id(),
        std::thread::current().id()
    ));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
    let live = LiveTrustState::with_freshness_grace(store, None, Duration::from_millis(40));
    live.refresh().unwrap();

    // Burn the deadline with an unreadable store...
    let committed = fs::read(&path).unwrap();
    fs::remove_file(&path).unwrap();
    std::thread::sleep(Duration::from_millis(60));
    assert!(live.refresh().is_err());
    assert!(live.session_revoked("phone-a"));

    // ...then the store comes back readable: a single successful read
    // re-stamps the clock and trust decisions resume from content.
    fs::write(&path, committed).unwrap();
    live.refresh().unwrap();
    assert!(!live.session_revoked("phone-a"));
    assert_eq!(live.active_credentials().len(), 1);
    // The deadline also starts over after recovery: a fresh failure is
    // again within grace immediately after the successful read.
    fs::remove_file(&path).unwrap();
    assert!(live.refresh().is_err());
    assert!(!live.session_revoked("phone-a"));

    let _ = fs::remove_dir_all(root);
}

#[test]
fn supplied_rotation_credentials_need_32_bytes_of_key_material() {
    // What the host itself generates always qualifies.
    let generated = crate::pairing_cli::generate_device_credential().unwrap();
    validate_supplied_credential(&generated).unwrap();
    // 32 random bytes as hex, url-safe base64 and padded base64.
    let bytes: Vec<u8> = (0u8..32)
        .map(|byte| byte.wrapping_mul(37).wrapping_add(11))
        .collect();
    let hex: String = bytes.iter().map(|byte| format!("{byte:02x}")).collect();
    validate_supplied_credential(&hex).unwrap();
    validate_supplied_credential(&base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(&bytes))
        .unwrap();
    validate_supplied_credential(&base64::engine::general_purpose::STANDARD.encode(&bytes))
        .unwrap();
    for weak in [
        "hunter2",
        "correct horse battery staple, but a passphrase",
        // 16 bytes of real randomness is still too short.
        &base64::engine::general_purpose::STANDARD.encode(&bytes[..16]),
        // Long but repetitive.
        &"A".repeat(64),
        &"01".repeat(40),
    ] {
        assert!(
            validate_supplied_credential(weak).is_err(),
            "{weak} must be rejected"
        );
    }
}

#[test]
fn rotation_never_prints_a_credential_read_from_a_file() {
    let path = PathBuf::from("/private/rotation.key");
    let supplied = rotation_report("phone", "from-file-secret", Some(&path));
    assert!(!supplied.contains("from-file-secret"));
    assert!(supplied.contains("/private/rotation.key"));
    let generated = rotation_report("phone", "fresh-secret", None);
    assert!(generated.contains("fresh-secret"));
}

#[test]
fn tunnel_opens_require_the_current_device_grant_to_carry_tunnels() {
    let root = std::env::temp_dir().join(format!("lumina-trust-tunnels-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    let mut with_tunnels = scopes();
    with_tunnels.push(TUNNELS_SCOPE.to_owned());
    store
        .enroll("viewer", "Viewer", "viewer-secret", &scopes())
        .unwrap();
    store
        .enroll("tunneler", "Tunneler", "tunnel-secret", &with_tunnels)
        .unwrap();
    let mut cli = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    let live = LiveTrustState::new(store, None);
    live.refresh().unwrap();
    let grant = |id: &str| {
        live.active_credentials()
            .into_iter()
            .find(|credential| credential.device_id == id)
            .unwrap()
    };
    // A device paired without the scope never gets tunnels.
    assert!(!tunnel_open_permitted(&live, &grant("viewer")));
    let admitted = grant("tunneler");
    assert!(tunnel_open_permitted(&live, &admitted));
    // Dropping the scope from the record denies the next open on the
    // already-admitted session...
    cli.enroll("tunneler", "Tunneler", "tunnel-secret", &scopes())
        .unwrap();
    live.refresh().unwrap();
    assert!(!tunnel_open_permitted(&live, &admitted));
    // ...and so does revocation.
    cli.enroll("tunneler", "Tunneler", "tunnel-secret", &with_tunnels)
        .unwrap();
    live.refresh().unwrap();
    assert!(tunnel_open_permitted(&live, &grant("tunneler")));
    cli.revoke("tunneler").unwrap();
    live.refresh().unwrap();
    assert!(!tunnel_open_permitted(&live, &admitted));
    let _ = fs::remove_dir_all(root);
}

// These faults occur at the real file-system operations, rather than replacing
// the transaction with a mock. A directory cannot be opened/renamed as a file.
#[test]
fn anchor_write_failure_does_not_commit_or_report_a_mutation() {
    let root =
        std::env::temp_dir().join(format!("lumina-trust-anchor-fail-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone", "Phone", "secret", &scopes()).unwrap();
    let committed = fs::read(&path).unwrap();
    let stores = KeyStores::for_store(&path);
    let anchor = fs::read_dir(&stores.file_dir)
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .find(|path| path.extension().is_some_and(|ext| ext == "anchor"))
        .unwrap();
    let blocked = anchor.with_extension("anchor.tmp");
    fs::create_dir(&blocked).unwrap();
    assert!(store.revoke("phone").is_err());
    assert_eq!(fs::read(&path).unwrap(), committed);
    assert_eq!(store.state.devices["phone"].status, TrustStatus::Active);
    forget_revision_anchors();
    assert!(store.rotate("phone", "replacement").is_err());
    assert_eq!(fs::read(&path).unwrap(), committed);
    fs::remove_dir(&blocked).unwrap();
    store.revoke("phone").unwrap();
    let revoked = fs::read(&path).unwrap();
    fs::write(&path, &committed).unwrap();
    forget_revision_anchors();
    assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
    fs::write(&path, revoked).unwrap();
    assert_eq!(
        DeviceTrustStore::load_or_migrate(&path, &identity(), None)
            .unwrap()
            .state
            .devices["phone"]
            .status,
        TrustStatus::Revoked
    );
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn durable_anchor_recovers_revocation_after_primary_rename_failure() {
    let root =
        std::env::temp_dir().join(format!("lumina-trust-rename-fail-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone", "Phone", "secret", &scopes()).unwrap();
    let committed = fs::read(&path).unwrap();
    let mut pending = store.state.clone();
    pending.revision += 1;
    pending.devices.get_mut("phone").unwrap().status = TrustStatus::Revoked;
    fs::remove_file(&path).unwrap();
    fs::create_dir(&path).unwrap();
    assert!(write_state_atomic(&path, &pending).is_err());
    assert!(recovery_path(&path).is_file());
    fs::remove_dir(&path).unwrap();
    fs::write(&path, &committed).unwrap();
    forget_revision_anchors();
    crate::trust_key::forget_cached_keys();
    // Model restart with the old primary and the durable staged transaction.
    let recovered = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    assert_eq!(
        recovered.state.devices["phone"].status,
        TrustStatus::Revoked
    );
    assert!(!recovery_path(&path).exists());
    fs::write(&path, &committed).unwrap();
    forget_revision_anchors();
    assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
    fs::remove_dir_all(root).unwrap();
}

#[test]
#[cfg(any(target_os = "macos", target_os = "linux"))]
fn fresh_store_uses_private_file_keys_when_os_anchor_is_unavailable() {
    let root =
        std::env::temp_dir().join(format!("lumina-trust-fresh-os-fail-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    crate::trust_key::with_failed_os_anchor_reads(|| {
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None)
            .expect("a fresh host must be able to use private file keys without an OS keyring");
        assert!(
            fs::read(&path)
                .unwrap()
                .starts_with(b"lumina-trust:v3:file:")
        );
        store.enroll("phone", "Phone", "secret", &scopes()).unwrap();
        let active = fs::read(&path).unwrap();
        store.revoke("phone").unwrap();
        let revoked = fs::read(&path).unwrap();
        forget_revision_anchors();
        crate::trust_key::forget_cached_keys();
        let restarted = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        assert_eq!(
            restarted.state.devices["phone"].status,
            TrustStatus::Revoked
        );
        fs::write(&path, active).unwrap();
        forget_revision_anchors();
        assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
        fs::write(&path, revoked).unwrap();
    });
    // A recovered OS service must not change the selected backend on restart.
    let current = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    assert_eq!(current.state.devices["phone"].status, TrustStatus::Revoked);
    assert!(
        fs::read(&path)
            .unwrap()
            .starts_with(b"lumina-trust:v3:file:")
    );
    fs::remove_dir_all(root).unwrap();
}

#[test]
#[cfg(any(target_os = "macos", target_os = "linux"))]
fn unavailable_existing_os_store_is_not_replaced_and_cannot_return_after_fresh_setup() {
    let root = std::env::temp_dir().join(format!("lumina-trust-os-reset-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let key_id = "0123456789abcdef0123456789abcdef";
    let key = [17; crate::trust_key::KEY_LEN];
    let source = crate::trust_key::remember_test_os_key(&path, key_id, key);
    let header = format!("{V3_PREFIX}{}:{key_id}:", source.tag());
    let state = TrustState {
        schema: CURRENT_SCHEMA,
        revision: 500,
        host_certificate_b64: base64::engine::general_purpose::STANDARD.encode(identity()),
        devices: BTreeMap::new(),
    };
    let sealed = lumina_crypto::vault::seal_with_aad(
        &key,
        header.as_bytes(),
        &serde_json::to_vec(&state).unwrap(),
    )
    .unwrap();
    let old = format!(
        "{header}{}",
        base64::engine::general_purpose::STANDARD.encode(sealed)
    );
    fs::write(&path, &old).unwrap();
    crate::trust_key::with_failed_os_anchor_reads(|| {
        assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
        assert_eq!(fs::read_to_string(&path).unwrap(), old);
        assert!(!recovery_path(&path).exists());
        // Deliberate removal allows fresh pairing, although the OS anchor's
        // old high revision cannot currently be read.
        fs::remove_file(&path).unwrap();
        let mut fresh = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        fresh
            .enroll("phone", "Phone", "new-secret", &scopes())
            .unwrap();
    });
    let current = fs::read(&path).unwrap();
    let current_header = v3_header_of(&path);
    assert_eq!(current_header.0, KeySource::File);
    forget_revision_anchors();
    // Keep the synthetic OS key cached to model a service that has recovered.
    // The binding must refuse the old store before querying its OS anchor.
    fs::write(&path, old).unwrap();
    let error = DeviceTrustStore::load_or_migrate(&path, &identity(), None)
        .err()
        .unwrap();
    assert!(
        error.to_string().contains("different wrapping key"),
        "{error:#}"
    );
    fs::write(&path, &current).unwrap();
    crate::trust_key::forget_cached_keys();
    let reopened = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    assert_eq!(reopened.state.devices["phone"].credential, "new-secret");
    assert_eq!(v3_header_of(&path), current_header);
    fs::remove_dir_all(root).unwrap();
}

#[test]
#[cfg(any(target_os = "macos", target_os = "linux"))]
fn fresh_setup_does_not_hide_a_malformed_os_anchor() {
    let root =
        std::env::temp_dir().join(format!("lumina-trust-malformed-os-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    crate::trust_key::with_malformed_os_anchor(|| {
        let error = DeviceTrustStore::load_or_migrate(&path, &identity(), None)
            .err()
            .unwrap();
        assert!(
            error.to_string().contains("revision record is corrupt"),
            "{error:#}"
        );
        assert!(!path.exists());
        assert!(!recovery_path(&path).exists());
    });
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn fresh_setup_does_not_hide_an_unreadable_file_anchor() {
    let root = std::env::temp_dir().join(format!(
        "lumina-trust-file-anchor-read-{}",
        std::process::id()
    ));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    let stores = KeyStores::for_store(&path);
    let anchor = fs::read_dir(&stores.file_dir)
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .find(|path| {
            path.extension()
                .is_some_and(|extension| extension == "anchor")
        })
        .unwrap();
    fs::remove_file(&path).unwrap();
    fs::remove_file(&anchor).unwrap();
    fs::create_dir(&anchor).unwrap();
    assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
    assert!(!path.exists());
    assert!(!recovery_path(&path).exists());
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn fresh_setup_requires_a_durable_key_binding_before_committing() {
    let root =
        std::env::temp_dir().join(format!("lumina-trust-binding-fail-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    let stores = KeyStores::for_store(&path);
    let binding = fs::read_dir(&stores.file_dir)
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .find(|path| {
            path.extension()
                .is_some_and(|extension| extension == "binding")
        })
        .unwrap();
    let anchor = fs::read_dir(&stores.file_dir)
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .find(|path| {
            path.extension()
                .is_some_and(|extension| extension == "anchor")
        })
        .unwrap();
    let revision = fs::read(&anchor).unwrap();
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(
            fs::metadata(&binding).unwrap().permissions().mode() & 0o777,
            0o600
        );
    }
    fs::remove_file(&path).unwrap();
    fs::remove_file(&binding).unwrap();
    fs::create_dir(&binding).unwrap();
    assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
    assert!(!path.exists());
    assert!(!recovery_path(&path).exists());
    assert_eq!(fs::read(&anchor).unwrap(), revision);
    fs::remove_dir_all(root).unwrap();
}

#[test]
#[cfg(any(target_os = "macos", target_os = "linux"))]
fn legacy_migration_refuses_an_unreadable_os_anchor() {
    let root = std::env::temp_dir().join(format!(
        "lumina-trust-legacy-os-fail-{}",
        std::process::id()
    ));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    fs::create_dir_all(&root).unwrap();
    let legacy = TrustState {
        schema: CURRENT_SCHEMA,
        revision: 1,
        host_certificate_b64: base64::engine::general_purpose::STANDARD.encode(identity()),
        devices: BTreeMap::new(),
    };
    let bytes = serde_json::to_vec(&legacy).unwrap();
    fs::write(&path, &bytes).unwrap();
    forget_revision_anchors();
    crate::trust_key::with_failed_os_anchor_reads(|| {
        for _ in 0..2 {
            assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
            assert_eq!(fs::read(&path).unwrap(), bytes);
            assert!(!recovery_path(&path).exists());
            forget_revision_anchors();
        }
    });
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn first_read_requires_a_durable_anchor() {
    let root = std::env::temp_dir().join(format!(
        "lumina-trust-first-anchor-fail-{}",
        std::process::id()
    ));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    let store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    let bytes = fs::read(&path).unwrap();
    let stores = KeyStores::for_store(&path);
    let anchor = fs::read_dir(&stores.file_dir)
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .find(|path| path.extension().is_some_and(|ext| ext == "anchor"))
        .unwrap();
    fs::remove_file(&anchor).unwrap();
    fs::create_dir(anchor.with_extension("anchor.tmp")).unwrap();
    forget_revision_anchors();
    for _ in 0..2 {
        assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
        assert_eq!(fs::read(&path).unwrap(), bytes);
    }
    drop(store);
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn reading_a_newer_store_repairs_an_older_durable_anchor_before_admission() {
    let root =
        std::env::temp_dir().join(format!("lumina-trust-anchor-repair-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    let path = root.join("device-trust.json");
    let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    store.enroll("phone", "Phone", "secret", &scopes()).unwrap();
    let active = fs::read(&path).unwrap();
    let previous_revision = store.state.revision;
    store.revoke("phone").unwrap();
    let stores = KeyStores::for_store(&path);
    stores
        .store_anchor(KeySource::File, &path, previous_revision)
        .unwrap();
    let anchor = fs::read_dir(&stores.file_dir)
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .find(|path| path.extension().is_some_and(|ext| ext == "anchor"))
        .unwrap();
    let blocked = anchor.with_extension("anchor.tmp");
    fs::create_dir(&blocked).unwrap();
    forget_revision_anchors();
    assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
    fs::remove_dir(&blocked).unwrap();
    let reopened = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
    assert_eq!(reopened.state.devices["phone"].status, TrustStatus::Revoked);
    fs::write(&path, active).unwrap();
    forget_revision_anchors();
    assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
    fs::remove_dir_all(root).unwrap();
}
