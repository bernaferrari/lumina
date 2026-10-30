//! End-to-end integration test for the `lumina-relay` device pipeline.
//!
//! Spawns the real `lumina-relay` binary (built by Cargo for the test run) on an
//! ephemeral port with an isolated SQLite registry, then exercises the full
//! device lifecycle over HTTP:
//!
//! 1. `POST /v1/devices/register`  → `deviceId` + `token`
//! 2. `POST /v1/devices/heartbeat` → `ok`
//! 3. `POST /v1/devices/connect`   → `sessionId` + `token`
//! 4. `GET  /v1/devices`           → device is listed & online
//! 5. `POST /v1/webrtc/signal`     → signaling room created (offer round-trips)
//!
//! This is the single most valuable relay test: it proves the whole HTTP → auth
//! → SQLite registry → session/WebRTC pipeline works together. No system
//! dependencies are required beyond the binary itself, so it runs on any
//! platform.

use std::net::TcpListener;
use std::process::Stdio;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::{Value, json};
use tokio::io::{AsyncBufReadExt, AsyncRead, BufReader};
use tokio::process::{Child, Command};

/// Pick a free TCP port on the loopback interface.
///
/// Binds an ephemeral listener, reads the OS-assigned port, then drops the
/// listener so the relay can bind it. There is an inherent (tiny) TOCTOU race
/// between the drop and the relay's bind; [`Relay::wait_ready`] detects a bind
/// collision as a premature child exit and reports it clearly instead of
/// silently timing out.
fn free_port() -> u16 {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind ephemeral port");
    let port = listener.local_addr().expect("read local addr").port();
    drop(listener);
    port
}

/// Spawn a task that copies `stream` line-by-line into the shared log buffer.
/// Draining both pipes prevents the relay from blocking on a full pipe and lets
/// us surface its output when the test fails.
fn spawn_drain<R>(stream: R, log: Arc<Mutex<String>>)
where
    R: AsyncRead + Unpin + Send + 'static,
{
    tokio::spawn(async move {
        let mut lines = BufReader::new(stream).lines();
        while let Ok(Some(line)) = lines.next_line().await {
            let mut buf = log.lock().expect("log lock");
            buf.push_str(&line);
            buf.push('\n');
        }
    });
}

/// A running relay subprocess and the base URL to reach it.
struct Relay {
    base_url: String,
    child: Child,
    /// Captured child stdout+stderr, printed on failure for diagnostics.
    log: Arc<Mutex<String>>,
}

impl Relay {
    async fn spawn() -> Self {
        let bin = std::env::var("CARGO_BIN_EXE_lumina-relay")
            .expect("CARGO_BIN_EXE_lumina-relay is set for integration tests");

        let port = free_port();
        // Isolate the SQLite registry + legacy devices file in a unique temp
        // dir so parallel test runs never share state.
        let dir =
            std::env::temp_dir().join(format!("lumina-relay-e2e-{}-{port}", std::process::id()));
        std::fs::create_dir_all(&dir).expect("create temp dir");

        let mut command = Command::new(&bin);
        command
            .env("RELAY_PORT", port.to_string())
            .env("RELAY_REGISTRATION_TOKEN", "e2e-enrollment-admin")
            .env("RELAY_DB_FILE", dir.join("relay.db"))
            // Pointing at a non-existent file is intentional: migrate_from_json
            // is a no-op when the path is absent, so no stale devices leak in.
            .env("RELAY_DEVICES_FILE", dir.join("devices.json"))
            .env("LUMINA_WEB_ROOT", &dir)
            // Debug scrypt is intentionally slow enough to make a 10-second
            // HTTP deadline flaky under a full workspace test. The reduced
            // cost is accepted only by debug builds and is encoded in the
            // stored hash so verification still exercises the real path.
            .env("LUMINA_TEST_SCRYPT_LOG_N", "8")
            .env("RUST_LOG", "info")
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(true);

        let mut child = command.spawn().expect("spawn lumina-relay");
        let log = Arc::new(Mutex::new(String::new()));

        // Drain stdout/stderr into the log buffer so the relay never blocks on
        // a full pipe and we can surface its output on failure.
        if let Some(stream) = child.stdout.take() {
            spawn_drain(stream, log.clone());
        }
        if let Some(stream) = child.stderr.take() {
            spawn_drain(stream, log.clone());
        }

        Self {
            base_url: format!("http://127.0.0.1:{port}"),
            child,
            log,
        }
    }

    /// Poll `/health` until the relay accepts connections, failing fast if the
    /// child exits first (e.g. the ephemeral port was stolen between bind/drop).
    async fn wait_ready(&mut self, client: &reqwest::Client) {
        let deadline = Instant::now() + Duration::from_secs(20);
        loop {
            if Instant::now() > deadline {
                self.fail("relay did not become ready within 20s");
            }
            if let Ok(Some(status)) = self.child.try_wait() {
                self.fail(&format!("relay exited prematurely ({status})"));
            }
            match client.get(format!("{}/health", self.base_url)).send().await {
                Ok(resp) if resp.status().is_success() => return,
                _ => tokio::time::sleep(Duration::from_millis(100)).await,
            }
        }
    }

    /// Reap the subprocess cleanly; the `kill_on_drop` guard covers the panic
    /// path.
    async fn shutdown(&mut self) {
        let _ = self.child.start_kill();
        let _ = tokio::time::timeout(Duration::from_secs(5), self.child.wait()).await;
    }

    fn fail(&self, msg: &str) -> ! {
        let log = self.log.lock().expect("log lock").clone();
        panic!("{msg} @ {}\n--- relay output ---\n{log}", self.base_url);
    }
}

#[tokio::test]
async fn e2e_relay_device_pipeline() {
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(10))
        .build()
        .expect("build reqwest client");

    let mut relay = Relay::spawn().await;
    relay.wait_ready(&client).await;

    // Health.
    let health: Value = client
        .get(format!("{}/health", relay.base_url))
        .send()
        .await
        .expect("GET /health")
        .json()
        .await
        .expect("health json");
    assert_eq!(health["ok"], json!(true), "health reports ok: {health}");

    // 1. Register a device → deviceId + token + password.
    let reg: Value = client
        .post(format!("{}/v1/devices/register", relay.base_url))
        .bearer_auth("e2e-enrollment-admin")
        .json(&json!({ "name": "e2e-host", "platform": "test" }))
        .send()
        .await
        .expect("POST /v1/devices/register")
        .error_for_status()
        .expect("register status")
        .json()
        .await
        .expect("register json");
    let device_id = reg["deviceId"]
        .as_str()
        .filter(|s| !s.is_empty())
        .expect("deviceId returned")
        .to_string();
    let device_token = reg["token"]
        .as_str()
        .filter(|s| !s.is_empty())
        .expect("device token returned")
        .to_string();
    let password = reg["password"]
        .as_str()
        .filter(|s| !s.is_empty())
        .expect("password returned")
        .to_string();

    // 2. Heartbeat → ok.
    let hb: Value = client
        .post(format!("{}/v1/devices/heartbeat", relay.base_url))
        .json(&json!({ "deviceId": device_id, "token": device_token }))
        .send()
        .await
        .expect("POST /v1/devices/heartbeat")
        .error_for_status()
        .expect("heartbeat status")
        .json()
        .await
        .expect("heartbeat json");
    assert_eq!(hb["ok"], json!(true), "heartbeat ok: {hb}");

    // 3. Connect → sessionId + session token.
    let conn: Value = client
        .post(format!("{}/v1/devices/connect", relay.base_url))
        .json(&json!({ "deviceId": device_id, "password": password }))
        .send()
        .await
        .expect("POST /v1/devices/connect")
        .error_for_status()
        .expect("connect status")
        .json()
        .await
        .expect("connect json");
    let session_id = conn["sessionId"]
        .as_str()
        .filter(|s| !s.is_empty())
        .expect("sessionId returned")
        .to_string();
    let session_token = conn["token"]
        .as_str()
        .filter(|s| !s.is_empty())
        .expect("session token returned")
        .to_string();

    // 4. List devices → our device is present and online.
    let list: Value = client
        .get(format!(
            "{}/v1/devices?deviceId={}",
            relay.base_url, device_id
        ))
        .bearer_auth(&device_token)
        .send()
        .await
        .expect("GET /v1/devices")
        .error_for_status()
        .expect("list status")
        .json()
        .await
        .expect("list json");
    let devices = list["devices"]
        .as_array()
        .expect("`devices` array in list response");
    let listed = devices
        .iter()
        .find(|d| d["id"].as_str() == Some(&device_id))
        .unwrap_or_else(|| panic!("registered device missing from list: {list}"));
    assert_eq!(
        listed["online"],
        json!(true),
        "device listed as online: {list}"
    );

    // 5. WebRTC signaling → room created. POST an offer, then GET it back to
    //    prove the room actually stored it (not just a 200).
    let offer = "v=0\r\no=- 459150 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n";
    let sig: Value = client
        .post(format!("{}/v1/webrtc/signal", relay.base_url))
        .json(&json!({
            "sessionId": session_id,
            "token": session_token,
            "role": "offer",
            "sdp": offer,
        }))
        .send()
        .await
        .expect("POST /v1/webrtc/signal")
        .error_for_status()
        .expect("signal status")
        .json()
        .await
        .expect("signal json");
    assert_eq!(sig["ok"], json!(true), "signal ok: {sig}");

    let fetched: Value = client
        .get(format!(
            "{}/v1/webrtc/signal?sessionId={}&role=offer",
            relay.base_url, session_id
        ))
        .bearer_auth(&session_token)
        .send()
        .await
        .expect("GET /v1/webrtc/signal")
        .error_for_status()
        .expect("signal-get status")
        .json()
        .await
        .expect("signal-get json");
    assert_eq!(
        fetched["sdp"].as_str(),
        Some(offer),
        "offer round-tripped through signaling room: {fetched}"
    );

    relay.shutdown().await;
}

/// Without TLS the binary must refuse a public bind unless the operator
/// explicitly opts into plain HTTP; it must fail before opening any state.
#[tokio::test]
async fn e2e_relay_refuses_plain_http_on_public_interfaces() {
    let bin = std::env::var("CARGO_BIN_EXE_lumina-relay")
        .expect("CARGO_BIN_EXE_lumina-relay is set for integration tests");
    let dir = std::env::temp_dir().join(format!(
        "lumina-relay-e2e-policy-{}-{}",
        std::process::id(),
        free_port()
    ));
    std::fs::create_dir_all(&dir).expect("create temp dir");
    let output = Command::new(&bin)
        .env("RELAY_BIND_IP", "0.0.0.0")
        .env("RELAY_PORT", free_port().to_string())
        .env("RELAY_DB_FILE", dir.join("relay.db"))
        .env("RELAY_DEVICES_FILE", dir.join("devices.json"))
        .env_remove("RELAY_TLS_CERT")
        .env_remove("RELAY_TLS_KEY")
        .env_remove("RELAY_INSECURE_HTTP")
        .stdin(Stdio::null())
        .kill_on_drop(true)
        .output();
    let output = tokio::time::timeout(Duration::from_secs(20), output)
        .await
        .expect("relay must exit promptly")
        .expect("run lumina-relay");
    assert!(!output.status.success(), "public plain-HTTP bind must fail");
    let stderr = String::from_utf8_lossy(&output.stderr);
    assert!(
        stderr.contains("--insecure-http"),
        "error must explain the opt-in, got: {stderr}"
    );
    assert!(
        !dir.join("relay.db").exists(),
        "a refused configuration must not create state"
    );
    std::fs::remove_dir_all(&dir).ok();
}
