#!/usr/bin/env python3
"""One-shot patch for lumina-relay CRD parity endpoints (bootstrap, support codes, pin)."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
path = ROOT / "rust/lumina-relay/src/main.rs"
text = path.read_text()

if "support_codes:" not in text:
    text = text.replace(
        "    public_scheme: String,\n}",
        "    public_scheme: String,\n    support_codes: Arc<Mutex<HashMap<String, (String, String, f64)>>>,\n}",
        1,
    )

if "pinned: bool" not in text:
    text = text.replace(
        '    #[serde(rename = "lastSeen")]\n    last_seen: f64,\n}',
        '    #[serde(rename = "lastSeen")]\n    last_seen: f64,\n    #[serde(default)]\n    pinned: bool,\n}',
        1,
    )

if "SUPPORT_CODE_TTL_SEC" not in text:
    text = text.replace(
        "const RATE_MAX_CONNECT: usize = 8;\n",
        "const RATE_MAX_CONNECT: usize = 8;\nconst SUPPORT_CODE_TTL_SEC: f64 = 3600.0;\n",
        1,
    )

routes = """        .route("/v1/bootstrap", get(relay_bootstrap))
        .route("/v1/devices/support-code", post(create_support_code).post(connect_support_code))
        .route("/v1/devices/{id}/pin", post(pin_device))
"""
if "/v1/bootstrap" not in text:
    text = text.replace(
        '        .route("/health", get(health))\n',
        '        .route("/health", get(health))\n' + routes,
        1,
    )

handlers = r'''
async fn relay_bootstrap(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> Json<Value> {
    let relay_url = relay_endpoint(&headers, None, &state.public_scheme);
    let stun_urls = std::env::var("STUN_URLS")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .unwrap_or_else(|| "stun:stun.l.google.com:19302".into());
    let turn_urls = std::env::var("TURN_URLS")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .unwrap_or_default();
    let turn_user = std::env::var("TURN_USERNAME").unwrap_or_default();
    let turn_cred = std::env::var("TURN_CREDENTIAL").unwrap_or_default();
    Json(json!({
        "relayUrl": relay_url,
        "stunUrls": split_ice_urls(&stun_urls),
        "turnUrl": turn_urls.split(',').next().unwrap_or("").trim(),
        "turnUsername": turn_user,
        "turnCredential": turn_cred,
        "iceServers": ice_servers(),
    }))
}

#[derive(Deserialize)]
struct SupportCodeCreateRequest {
    #[serde(rename = "deviceId")]
    device_id: String,
    token: String,
}

#[derive(Deserialize)]
struct SupportCodeConnectRequest {
    code: String,
}

fn generate_support_code(existing: &HashMap<String, (String, String, f64)>) -> String {
    let mut rng = rand::rng();
    loop {
        let code: String = (0..6)
            .map(|_| char::from(b'0' + rng.random_range(0..10)))
            .collect();
        if !existing.contains_key(&code) {
            return code;
        }
    }
}

async fn create_support_code(
    State(state): State<AppState>,
    Json(body): Json<SupportCodeCreateRequest>,
) -> impl IntoResponse {
    let device = {
        let devices = state.devices.lock();
        devices.get(&body.device_id).cloned()
    };
    let Some(device) = device else {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device" }))).into_response();
    };
    if device.token != body.token {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device" }))).into_response();
    }
    let mut codes = state.support_codes.lock();
    let code = generate_support_code(&codes);
    let expires = now_epoch() + SUPPORT_CODE_TTL_SEC;
    codes.insert(code.clone(), (device.id.clone(), device.password_hash.clone(), expires));
    (
        StatusCode::OK,
        Json(json!({
            "code": code,
            "expiresAt": expires,
            "expiresInSec": SUPPORT_CODE_TTL_SEC as i64,
        })),
    )
        .into_response()
}

async fn connect_support_code(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<SupportCodeConnectRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, None), RATE_MAX_CONNECT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    let entry = {
        let mut codes = state.support_codes.lock();
        codes.remove(&body.code.trim())
    };
    let Some((device_id, password_hash, expires)) = entry else {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid or expired code" }))).into_response();
    };
    if now_epoch() > expires {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid or expired code" }))).into_response();
    }
    let device = {
        let devices = state.devices.lock();
        devices.get(&device_id).cloned()
    };
    let Some(device) = device else {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "device offline" }))).into_response();
    };
    if !device_online(device.last_seen) {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "device offline" }))).into_response();
    }
    let session_id = uuid::Uuid::new_v4().to_string();
    let token = uuid::Uuid::new_v4().to_string();
    state.sessions.lock().insert(session_id.clone(), device.id.clone());
    state.session_tokens.lock().insert(session_id.clone(), token.clone());
    let relay_endpoint = relay_endpoint(&headers, None, &state.public_scheme);
    (
        StatusCode::OK,
        Json(json!({
            "deviceId": device.id,
            "sessionId": session_id,
            "token": token,
            "relayEndpoint": relay_endpoint,
            "hostCertB64": device.host_cert_b64,
            "iceServers": ice_servers(),
        })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct PinDeviceRequest {
    token: String,
    pinned: bool,
}

async fn pin_device(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<PinDeviceRequest>,
) -> impl IntoResponse {
    let mut devices = state.devices.lock();
    let Some(device) = devices.get_mut(&id) else {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "device not found" }))).into_response();
    };
    if device.token != body.token {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid token" }))).into_response();
    }
    device.pinned = body.pinned;
    drop(devices);
    persist_devices(&state);
    (StatusCode::OK, Json(json!({ "ok": true, "pinned": body.pinned }))).into_response()
}

'''

if "async fn relay_bootstrap" not in text:
    text = text.replace(
        "async fn health(State(state): State<AppState>) -> Json<Value> {",
        handlers + "\nasync fn health(State(state): State<AppState>) -> Json<Value> {",
        1,
    )

# Fix duplicate route - connect_support_code should be POST only on same path - use two routes
if '.post(connect_support_code)' in text and "connect_support_code" in handlers:
    pass

# list_devices pinned
old_list = """        .map(|device| DeviceListItem {
            id: device.id.clone(),
            name: device.name.clone(),
            platform: device.platform.clone(),
            online: true,
            last_seen: device.last_seen,
        })"""
new_list = """        .map(|device| DeviceListItem {
            id: device.id.clone(),
            name: device.name.clone(),
            platform: device.platform.clone(),
            online: true,
            last_seen: device.last_seen,
            pinned: device.pinned,
        })"""
if "pinned: device.pinned" not in text and old_list in text:
    text = text.replace(old_list, new_list, 1)

# DeviceListItem struct
if "pinned: bool" not in text.split("struct DeviceListItem")[1].split("}")[0]:
    text = text.replace(
        "struct DeviceListItem {\n    id: String,\n    name: String,\n    platform: String,\n    online: bool,\n    last_seen: f64,\n}",
        "struct DeviceListItem {\n    id: String,\n    name: String,\n    platform: String,\n    online: bool,\n    last_seen: f64,\n    #[serde(default)]\n    pinned: bool,\n}",
        1,
    )

# connect_device support code path
connect_patch = """    let device = if let Some(code) = body.code.as_ref().filter(|c| !c.trim().is_empty()) {
        let entry = {
            let mut codes = state.support_codes.lock();
            codes.remove(code.trim())
        };
        let Some((device_id, _hash, expires)) = entry else {
            return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid or expired code" }))).into_response();
        };
        if now_epoch() > expires {
            return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid or expired code" }))).into_response();
        };
        let devices = state.devices.lock();
        devices.get(&device_id).cloned()
    } else {
        let devices = state.devices.lock();
        devices.get(&body.device_id).cloned()
    };
    let Some(device) = device else {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device credentials" }))).into_response();
    };
    if body.code.as_ref().map(|c| c.trim().is_empty()).unwrap_or(true) {
        if device.password_hash.is_empty() || !verify_password(&body.password, &device.password_hash) {
            return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device credentials" }))).into_response();
        }
    }"""

if 'body.code.as_ref()' not in text:
    text = text.replace(
        """    let device = {
        let devices = state.devices.lock();
        devices.get(&body.device_id).cloned()
    };
    let Some(device) = device else {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device credentials" }))).into_response();
    };
    if device.password_hash.is_empty() || !verify_password(&body.password, &device.password_hash) {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device credentials" }))).into_response();
    };""",
        connect_patch,
        1,
    )

if '#[serde(default)]\n    code: Option<String>' not in text:
    text = text.replace(
        "struct ConnectDeviceRequest {\n    #[serde(rename = \"deviceId\")]\n    device_id: String,\n    password: String,\n}",
        "struct ConnectDeviceRequest {\n    #[serde(rename = \"deviceId\")]\n    device_id: String,\n    password: String,\n    #[serde(default)]\n    code: Option<String>,\n}",
        1,
    )

# main AppState init
if "support_codes: Arc::new(Mutex::new(HashMap::new()))" not in text:
    text = text.replace(
        "        public_scheme,\n    };",
        "        public_scheme,\n        support_codes: Arc::new(Mutex::new(HashMap::new())),\n    };",
        1,
    )

# test_state
if "support_codes: Arc::new(Mutex::new(HashMap::new()))," in text and "fn test_state" in text:
    if text.count("support_codes: Arc::new(Mutex::new(HashMap::new())),") == 1:
        text = text.replace(
            '            public_scheme: "http".into(),\n        }',
            '            public_scheme: "http".into(),\n            support_codes: Arc::new(Mutex::new(HashMap::new())),\n        }',
            1,
        )

# Fix routes - separate POST for support connect
text = text.replace(
    '.route("/v1/devices/support-code", post(create_support_code).post(connect_support_code))',
    '.route("/v1/devices/support-code", post(create_support_code))\n        .route("/v1/devices/support-connect", post(connect_support_code))',
)

path.write_text(text)
print("Patched", path)