use std::net::SocketAddr;

use axum::http::HeaderMap;
use base64::Engine;

use super::*;
use crate::state::{
    ONLINE_TIMEOUT_SEC, SESSION_UNSIGNALED_EVICTION_SEC, SessionLogEntry, SessionPhase,
};

include!(concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/tests/support/environment.rs"
));

// TURN_* / STUN_* env vars are process-global. Serialize the tests that
// mutate them so parallel `cargo test` threads don't race set/remove
// against each other's reads (mirrors file_transfer.rs TEST_GUARD).
static TEST_GUARD: parking_lot::Mutex<()> = parking_lot::Mutex::new(());

#[test]
fn restart_keeps_signaled_sessions_and_expires_abandoned_sessions() {
    let state = crate::routes::test_state();
    let started_at = now_epoch() - ONLINE_TIMEOUT_SEC - SESSION_UNSIGNALED_EVICTION_SEC - 1.0;
    for id in ["active", "abandoned"] {
        state
            .store
            .insert_session(id, "host", id, "WEBRTC", started_at)
            .unwrap();
    }
    state.store.mark_session_signaled("active").unwrap();

    assert_eq!(hydrate_open_sessions(&state).unwrap(), 2);
    evict_state(&state);
    let remaining = state.store.list_open_sessions().unwrap();
    assert_eq!(remaining.len(), 1);
    assert_eq!(remaining[0].session_id, "active");
    assert_eq!(
        state
            .ephemeral
            .read()
            .session("active")
            .map(|session| session.credentials.viewer.as_str()),
        Some("active")
    );
}

#[test]
fn pending_enumeration_does_not_renew_a_signaled_room() {
    let state = crate::routes::test_state();
    let now = now_epoch();
    state
        .store
        .upsert_device(&crate::state::DeviceRecord {
            id: "host".into(),
            name: "Fixture host".into(),
            platform: "linux".into(),
            public_key: String::new(),
            password_hash: String::new(),
            token: "device".into(),
            agreed_transport: "WEBRTC".into(),
            host_cert_b64: None,
            last_seen: now,
            pinned: false,
            totp_secret: None,
        })
        .unwrap();
    state
        .store
        .insert_session(
            "stale",
            "host",
            "viewer",
            "WEBRTC",
            now - ONLINE_TIMEOUT_SEC - 2.0,
        )
        .unwrap();
    state.store.mark_session_signaled("stale").unwrap();
    hydrate_open_sessions(&state).unwrap();
    state
        .ephemeral
        .write()
        .session_mut("stale")
        .unwrap()
        .last_activity = now - ONLINE_TIMEOUT_SEC - 1.0;
    assert!(!touch_session_unless_ghost(&state, "stale"));
    evict_state(&state);
    assert!(
        state
            .store
            .get_session("stale")
            .unwrap()
            .unwrap()
            .ended_at
            .is_some()
    );
}

#[tokio::test]
async fn failed_eviction_is_retried_without_reloading_the_open_session() {
    let state = crate::routes::test_state();
    let started = now_epoch() - SESSION_UNSIGNALED_EVICTION_SEC - 1.0;
    state
        .store
        .insert_session("stale", "host", "viewer", "WEBRTC", started)
        .unwrap();
    state
        .store
        .insert_session_log(&SessionLogEntry {
            timestamp: started,
            device_id: "host".into(),
            viewer_ip_hash: String::new(),
            session_id: "stale".into(),
            transport: "WEBRTC".into(),
            started_at: started,
            ended_at: None,
            notes: String::new(),
            tags: Vec::new(),
        })
        .unwrap();
    hydrate_open_sessions(&state).unwrap();
    state
        .store
        .execute_batch_for_tests(
            "CREATE TRIGGER fail_close BEFORE UPDATE OF ended_at ON session_history
             BEGIN SELECT RAISE(ABORT, 'temporary write failure'); END;",
        )
        .unwrap();

    evict_state(&state);
    assert!(
        state
            .ephemeral
            .read()
            .sessions
            .get("stale")
            .is_some_and(|session| matches!(session.phase, SessionPhase::Closing { .. }))
    );
    assert!(
        state
            .store
            .get_session("stale")
            .unwrap()
            .unwrap()
            .ended_at
            .is_none()
    );
    assert!(
        !validate_session_token(&state, "stale", "viewer")
            .await
            .unwrap()
    );

    state
        .store
        .execute_batch_for_tests("DROP TRIGGER fail_close;")
        .unwrap();
    evict_state(&state);
    assert!(!state.ephemeral.read().sessions.contains_key("stale"));
    let ended = state.store.get_session("stale").unwrap().unwrap().ended_at;
    assert!(ended.is_some());
    assert_eq!(
        state
            .store
            .find_session_log("stale")
            .unwrap()
            .unwrap()
            .ended_at,
        ended
    );
    assert!(
        !validate_session_token(&state, "stale", "viewer")
            .await
            .unwrap()
    );
}

#[test]
fn turn_rest_credentials_are_time_limited_and_hmac() {
    if isolated_environment(&[
        ("TURN_SECRET", Some("unit-test-secret")),
        ("TURN_CREDENTIAL", None),
    ]) {
        return;
    }
    let _guard = TEST_GUARD.lock();
    let (user, cred, expiry) = issue_turn_rest_credentials("device-abc").expect("rest creds");
    assert!(user.contains(':'), "username must be expiry:id, got {user}");
    let (exp_str, id) = user.split_once(':').unwrap();
    assert_eq!(id, "device-abc");
    let exp: u64 = exp_str.parse().unwrap();
    assert_eq!(exp, expiry);
    assert!(expiry > now_epoch() as u64);
    // Credential is standard base64 of 20-byte SHA1 HMAC.
    let raw = base64::engine::general_purpose::STANDARD
        .decode(&cred)
        .expect("base64");
    assert_eq!(raw.len(), 20);
    // Recompute and match.
    let key = ring::hmac::Key::new(
        ring::hmac::HMAC_SHA1_FOR_LEGACY_USE_ONLY,
        b"unit-test-secret",
    );
    let tag = ring::hmac::sign(&key, user.as_bytes());
    assert_eq!(tag.as_ref(), raw.as_slice());
}

#[test]
fn ice_servers_for_user_embeds_rest_creds_when_secret_set() {
    if isolated_environment(&[
        ("TURN_SECRET", Some("unit-test-secret")),
        (
            "TURN_URLS",
            Some("turn:127.0.0.1:3478?transport=udp,turn:127.0.0.1:3478?transport=tcp"),
        ),
        ("STUN_URLS", Some("stun:127.0.0.1:3478")),
    ]) {
        return;
    }
    let _guard = TEST_GUARD.lock();
    let servers = ice_servers_for_user("sess-1");
    assert!(servers.len() >= 2, "stun + turn");
    let turn = servers
        .iter()
        .find(|s| {
            s.get("urls").and_then(|u| u.as_array()).is_some_and(|a| {
                a.iter()
                    .any(|v| v.as_str().is_some_and(|s| s.starts_with("turn:")))
            })
        })
        .expect("turn entry");
    let username = turn.get("username").and_then(|v| v.as_str()).unwrap();
    assert!(username.starts_with(|c: char| c.is_ascii_digit()));
    assert!(username.contains("sess-1"));
    assert!(turn.get("credential").and_then(|v| v.as_str()).is_some());
}

mod rate_admission_tests {
    use std::net::SocketAddr;

    use axum::http::{HeaderMap, HeaderValue};

    use super::*;

    #[test]
    fn rotating_ipv6_interface_addresses_share_the_subnet_budget() {
        let state = crate::routes::test_state();
        assert!(!rate_limited(&state, "2001:db8:1234:5678::1", 2));
        assert!(!rate_limited(&state, "2001:db8:1234:5678::2", 2));
        assert!(rate_limited(&state, "2001:db8:1234:5678::ffff", 2));
        assert!(!rate_limited(&state, "2001:db8:1234:5679::1", 2));
    }

    #[test]
    fn ipv4_mapped_ipv6_cannot_bypass_ipv4_budget() {
        let state = crate::routes::test_state();
        assert!(!rate_limited(&state, "192.0.2.1", 1));
        assert!(rate_limited(&state, "::ffff:192.0.2.1", 1));
    }

    #[test]
    fn the_global_request_budget_cannot_be_bypassed_with_new_addresses() {
        let state = crate::routes::test_state();
        state
            .limiter
            .saturate_global_for_tests(crate::rate_limit::GLOBAL_BUDGET);
        assert!(rate_limited(&state, "192.0.2.200", 60));
    }

    #[test]
    fn registration_source_is_a_hash_of_the_network_not_the_address() {
        let a = registration_source("2001:db8:1:2::1");
        assert_eq!(a, registration_source("2001:db8:1:2:ffff::9"));
        assert_ne!(a, registration_source("2001:db8:1:3::1"));
        assert!(!a.contains("2001"));
        assert_eq!(
            registration_source("192.0.2.1"),
            registration_source("::ffff:192.0.2.1")
        );
    }

    fn forwarded(chain: &str) -> HeaderMap {
        let mut headers = HeaderMap::new();
        headers.insert("x-forwarded-for", HeaderValue::from_str(chain).unwrap());
        headers
    }

    #[test]
    fn forwarded_for_is_read_right_to_left_from_a_trusted_proxy() {
        let proxy: SocketAddr = "10.0.0.2:443".parse().unwrap();
        let trusted = parse_trusted_proxies("10.0.0.0/8");
        // A client-supplied left-most entry must not win: the proxy appended
        // the real peer on the right.
        assert_eq!(
            client_ip_with(&forwarded("6.6.6.6, 203.0.113.9"), Some(proxy), &trusted),
            "203.0.113.9"
        );
        // Chained trusted proxies are skipped.
        assert_eq!(
            client_ip_with(
                &forwarded("6.6.6.6, 203.0.113.9, 10.1.1.1"),
                Some(proxy),
                &trusted
            ),
            "203.0.113.9"
        );
        // An unparseable hop stops the walk at the last verified address.
        assert_eq!(
            client_ip_with(
                &forwarded("203.0.113.9, garbage, 10.1.1.1"),
                Some(proxy),
                &trusted
            ),
            "10.1.1.1"
        );
        // IPv4-mapped forms are canonicalized.
        assert_eq!(
            client_ip_with(&forwarded("::ffff:198.51.100.4"), Some(proxy), &trusted),
            "198.51.100.4"
        );
        // No header: the proxy itself.
        assert_eq!(
            client_ip_with(&HeaderMap::new(), Some(proxy), &trusted),
            "10.0.0.2"
        );
    }

    #[test]
    fn forwarded_for_is_ignored_without_a_configured_trusted_proxy() {
        let peer: SocketAddr = "198.51.100.7:5000".parse().unwrap();
        assert_eq!(
            client_ip_with(&forwarded("1.2.3.4"), Some(peer), &[]),
            "198.51.100.7"
        );
        let untrusted_peer: SocketAddr = "198.51.100.7:5000".parse().unwrap();
        let trusted = parse_trusted_proxies("10.0.0.0/8");
        assert_eq!(
            client_ip_with(&forwarded("1.2.3.4"), Some(untrusted_peer), &trusted),
            "198.51.100.7"
        );
    }
}

#[test]
fn relay_endpoint_rejects_malicious_host_headers_and_formats_ipv6_fallbacks() {
    use axum::http::HeaderValue;

    for host in [
        "evil.com/path",
        "user@evil.com",
        "evil.com?x=1",
        "evil.com#x",
        "evil.com x",
    ] {
        let mut headers = HeaderMap::new();
        headers.insert("host", HeaderValue::from_str(host).unwrap());
        assert_eq!(
            relay_endpoint(&headers, None, "http"),
            "http://localhost:8080"
        );
    }

    let peer: SocketAddr = "[::1]:8080".parse().unwrap();
    assert_eq!(
        relay_endpoint(&HeaderMap::new(), Some(peer), "http"),
        "http://[::1]:8080"
    );
    let mut headers = HeaderMap::new();
    headers.insert("host", HeaderValue::from_static("relay.example:8443"));
    assert_eq!(
        relay_endpoint(&headers, Some(peer), "https"),
        "https://relay.example:8443"
    );
}

#[test]
fn trusted_proxy_cidrs_reject_out_of_range_prefixes_and_canonicalize_exact_ips() {
    assert!(parse_trusted_proxies("10.0.0.0/33").is_empty());
    assert!(parse_trusted_proxies("::1/129").is_empty());
    assert_eq!(parse_trusted_proxies("10.0.0.0/32").len(), 1);
    assert_eq!(parse_trusted_proxies("::1/128").len(), 1);

    let exact = parse_trusted_proxies("::ffff:192.0.2.8");
    assert!(ip_trusted_by("192.0.2.8".parse().unwrap(), &exact));

    let mapped_cidr = parse_trusted_proxies("::ffff:192.0.2.0/120");
    assert!(ip_trusted_by("192.0.2.8".parse().unwrap(), &mapped_cidr));
    assert!(!ip_trusted_by("192.0.3.8".parse().unwrap(), &mapped_cidr));
}

#[test]
fn absent_stun_setting_keeps_relay_default() {
    if isolated_environment(&[
        ("STUN_URLS", None),
        ("STUN_URL", None),
        ("TURN_URLS", Some("")),
    ]) {
        return;
    }
    assert_eq!(configured_stun_urls(), ["stun:stun.l.google.com:19302"]);
    assert_eq!(ice_servers()[0]["urls"][0], "stun:stun.l.google.com:19302");
}

#[test]
fn explicit_empty_ice_settings_override_legacy_urls_for_host_only_sessions() {
    if isolated_environment(&[
        ("STUN_URLS", Some("")),
        ("STUN_URL", Some("stun:old.example")),
        ("TURN_URLS", Some("")),
        ("TURN_URL", Some("turn:old.example")),
    ]) {
        return;
    }
    assert!(configured_stun_urls().is_empty());
    assert!(configured_turn_urls().is_empty());
    assert!(ice_servers_for_user("session").is_empty());
}

#[test]
fn private_stun_setting_is_the_entire_advertisement() {
    if isolated_environment(&[
        ("STUN_URLS", None),
        ("STUN_URL", Some("stun:192.168.1.2:3478")),
        ("TURN_URLS", Some("")),
    ]) {
        return;
    }
    let servers = ice_servers();
    assert_eq!(servers.len(), 1);
    assert_eq!(servers[0]["urls"][0], "stun:192.168.1.2:3478");
}
