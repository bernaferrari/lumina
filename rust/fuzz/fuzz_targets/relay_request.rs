//! Relay HTTP surface: sequences of requests (JSON bodies, query strings,
//! path parameters, bearer tokens) through the real router over an
//! in-memory store, plus the relay's hand-written parsers (base32/TOTP,
//! trusted-proxy CIDRs, bearer and forwarded-for headers).
#![no_main]

use std::collections::HashMap;
use std::net::{IpAddr, Ipv6Addr, SocketAddr};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{LazyLock, Mutex};

use axum::body::Body;
use axum::extract::ConnectInfo;
use axum::http::{HeaderMap, HeaderValue, Request};
use libfuzzer_sys::fuzz_target;
use lumina_relay::auth::{base32_decode, base32_encode, totp_code, verify_totp};
use lumina_relay::routes::{build_router, test_state};
use lumina_relay::state::AppState;
use lumina_relay::util::{
    TrustedProxy, bearer_token, client_ip, ip_trusted_by, parse_trusted_proxies,
};
use tower::ServiceExt;

/// `(method, path template)`; `{}` takes the request's path parameter.
const ROUTES: &[(&str, &str)] = &[
    ("POST", "/v1/hosts/register"),
    ("POST", "/v1/devices/register"),
    ("POST", "/v1/devices/connect"),
    ("POST", "/v1/devices/heartbeat"),
    ("GET", "/v1/devices"),
    ("GET", "/v1/devices/pending"),
    ("GET", "/v1/devices/{}/queue"),
    ("POST", "/v1/devices/{}/pin"),
    ("POST", "/v1/devices/{}/2fa/enable"),
    ("POST", "/v1/devices/{}/2fa/disable"),
    ("POST", "/v1/devices/support-code"),
    ("POST", "/v1/devices/support-connect"),
    ("POST", "/v1/sessions"),
    ("GET", "/v1/sessions/history"),
    ("GET", "/v1/sessions/{}"),
    ("PUT", "/v1/sessions/{}/notes"),
    ("POST", "/v1/sessions/{}/transfer"),
    ("POST", "/v1/sessions/{}/close"),
    ("GET", "/v1/sessions/transfer/incoming"),
    ("POST", "/v1/sessions/transfer/{}/accept"),
    ("POST", "/v1/sessions/transfer/{}/decline"),
    ("GET", "/v1/webrtc/signal"),
    ("POST", "/v1/webrtc/signal"),
    ("GET", "/v1/webrtc/ice"),
    ("POST", "/v1/auth/magic-link/request"),
    ("GET", "/v1/auth/sso/config"),
    ("POST", "/v1/auth/sso/nonce"),
    ("POST", "/v1/auth/sso/verify"),
    ("GET", "/v1/auth/sso/callback"),
    ("GET", "/v1/api/devices"),
    ("POST", "/v1/api/sessions/create"),
    ("GET", "/v1/api/sessions/{}/status"),
    ("GET", "/v1/bootstrap"),
    ("GET", "/health"),
];

/// Response fields remembered so later requests can refer to them as `$name`.
const CAPTURED: &[&str] = &[
    "deviceId",
    "token",
    "password",
    "sessionId",
    "sessionToken",
    "code",
];

/// r2d2 pool workers outlive their pool by up to its reaper interval, so a
/// fresh store per input would leave thousands of idle threads behind. One
/// in-memory relay is shared and replaced every `STATE_REUSE` inputs; a
/// crash found here reproduces from its artifact alone in a fresh state.
const STATE_REUSE: usize = 256;

fn shared_state() -> AppState {
    static STATE: Mutex<Option<(usize, AppState)>> = Mutex::new(None);
    let mut slot = STATE.lock().unwrap_or_else(|poison| poison.into_inner());
    match slot.as_mut() {
        Some((uses, state)) if *uses < STATE_REUSE => {
            *uses += 1;
            state.clone()
        }
        _ => {
            let state = test_state();
            *slot = Some((1, state.clone()));
            state
        }
    }
}

static RUNTIME: LazyLock<tokio::runtime::Runtime> = LazyLock::new(|| {
    // Debug-assertion fuzz builds honour this; keeps scrypt at fuzzing speed.
    // SAFETY: libFuzzer initializes this target serially, before the current-thread
    // runtime is created; no other target callback runs concurrently.
    unsafe { std::env::set_var("LUMINA_TEST_SCRYPT_LOG_N", "8") };
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("fuzz runtime")
});

fuzz_target!(|data: &[u8]| {
    let Some((&mode, rest)) = data.split_first() else {
        return;
    };
    if mode % 4 == 0 {
        parsers(rest);
    } else {
        RUNTIME.block_on(requests(rest));
    }
});

fn parsers(data: &[u8]) {
    let text = String::from_utf8_lossy(data);
    if let Some(decoded) = base32_decode(&text) {
        let _ = totp_code(&text, 59);
        let (secret, code) = text.split_once(' ').unwrap_or((&text, "000000"));
        let _ = verify_totp(secret, code, u64::MAX);
        let _ = decoded;
    }
    // Base32 is lossless for every byte string.
    assert_eq!(base32_decode(&base32_encode(data)).as_deref(), Some(data));

    // Every parsed proxy entry trusts its own network address.
    for entry in parse_trusted_proxies(&text) {
        let ip = match entry {
            TrustedProxy::Exact(ip) => ip,
            TrustedProxy::V4 { net, .. } => IpAddr::from(net),
            TrustedProxy::V6 { net, .. } => IpAddr::from(net),
        };
        assert!(ip_trusted_by(ip, std::slice::from_ref(&entry)));
    }

    let mut headers = HeaderMap::new();
    if let Ok(value) = HeaderValue::from_bytes(data) {
        headers.insert("authorization", value.clone());
        headers.insert("x-forwarded-for", value);
    }
    if let Some(token) = bearer_token(&headers) {
        assert!(!token.is_empty() && token == token.trim());
    }
    let _ = client_ip(&headers, Some(([10, 0, 0, 1], 443).into()));
}

/// Records are `[route, len_lo, len_hi, bytes...]`; bytes split on NUL into
/// path parameter, query string, bearer token and JSON body.
async fn requests(mut data: &[u8]) {
    let app = build_router(shared_state(), false);
    // A distinct /64 per input keeps the shared relay's per-source rate limits
    // from turning every later request into a 429.
    static INPUTS: AtomicU64 = AtomicU64::new(0);
    let input = INPUTS.fetch_add(1, Ordering::Relaxed);
    let peer = SocketAddr::from((
        Ipv6Addr::new(
            0x2001,
            0xdb8,
            (input >> 16) as u16,
            input as u16,
            0,
            0,
            0,
            1,
        ),
        443,
    ));
    let mut captured: HashMap<&str, String> = HashMap::new();
    for _ in 0..8 {
        let Some((header, rest)) = data.split_first_chunk::<3>() else {
            break;
        };
        let len = usize::from(u16::from_le_bytes([header[1], header[2]])).min(rest.len());
        let (record, rest) = rest.split_at(len);
        data = rest;
        let (method, template) = ROUTES[usize::from(header[0]) % ROUTES.len()];
        let mut parts = record.splitn(4, |&byte| byte == 0);
        let mut next = || substitute(parts.next().unwrap_or_default(), &captured);
        let (param, query, token, body) = (next(), next(), next(), next());

        let mut uri = template.replace("{}", &encode(&param, false));
        if !query.is_empty() {
            uri.push('?');
            uri.push_str(&encode(&query, true));
        }
        let mut request = Request::builder().method(method).uri(uri);
        if !token.is_empty() {
            request = request.header("authorization", format!("Bearer {}", encode(&token, false)));
        }
        if !body.is_empty() {
            request = request.header("content-type", "application/json");
        }
        let Ok(mut request) = request.body(Body::from(body)) else {
            continue;
        };
        request.extensions_mut().insert(ConnectInfo(peer));
        let Ok(response) = app.clone().oneshot(request).await;
        let status = response.status();
        assert!(
            !status.is_server_error() || status.as_u16() == 503,
            "{status} from {template}"
        );
        let Ok(bytes) = axum::body::to_bytes(response.into_body(), 1 << 20).await else {
            continue;
        };
        if let Ok(serde_json::Value::Object(object)) = serde_json::from_slice(&bytes) {
            for key in CAPTURED {
                if let Some(value) = object.get(*key).and_then(|value| value.as_str()) {
                    captured.insert(key, value.to_owned());
                }
            }
        }
    }
}

/// Replace `$deviceId`-style references with values seen in earlier replies.
fn substitute(bytes: &[u8], captured: &HashMap<&str, String>) -> String {
    let mut text = String::from_utf8_lossy(bytes).into_owned();
    for (key, value) in captured {
        text = text.replace(&format!("${key}"), value);
    }
    text
}

/// Percent-encode everything outside the unreserved set (keeping `=`/`&` in
/// queries) so the fuzzer reaches handlers rather than URI rejection.
fn encode(text: &str, query: bool) -> String {
    let mut out = String::with_capacity(text.len());
    for byte in text.bytes() {
        if byte.is_ascii_alphanumeric()
            || matches!(byte, b'-' | b'_' | b'.' | b'~')
            || (query && matches!(byte, b'=' | b'&'))
        {
            out.push(char::from(byte));
        } else {
            out.push_str(&format!("%{byte:02X}"));
        }
    }
    out
}
