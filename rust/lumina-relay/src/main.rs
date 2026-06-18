//! LuminaFlex relay — Rust replacement for relay-server.py (device registry + sessions).

use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::routing::{get, post};
use axum::{Json, Router};
use parking_lot::Mutex;
use serde::{Deserialize, Serialize};
use tower_http::cors::CorsLayer;
use tower_http::services::ServeDir;
use tracing::info;

#[derive(Clone)]
struct AppState {
    devices: Arc<Mutex<HashMap<String, DeviceRecord>>>,
    sessions: Arc<Mutex<HashMap<String, String>>>,
    web_root: String,
}

#[derive(Clone)]
struct DeviceRecord {
    id: String,
    name: String,
    platform: String,
    public_key: String,
    last_seen: Instant,
}

#[derive(Deserialize)]
struct RegisterHostRequest {
    host_id: String,
    public_key: String,
}

#[derive(Serialize)]
struct RegisterHostResponse {
    token: String,
}

#[derive(Deserialize)]
struct RegisterDeviceRequest {
    name: String,
    platform: String,
    #[serde(default)]
    public_key: Option<String>,
}

#[derive(Serialize)]
struct RegisterDeviceResponse {
    id: String,
    password: String,
}

#[derive(Serialize)]
struct DeviceListItem {
    id: String,
    name: String,
    platform: String,
    online: bool,
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::from_default_env())
        .init();

    let port: u16 = std::env::var("RELAY_PORT")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(8080);
    let web_root = std::env::var("LUMINA_WEB_ROOT")
        .unwrap_or_else(|_| "../app/web".into());

    let state = AppState {
        devices: Arc::new(Mutex::new(HashMap::new())),
        sessions: Arc::new(Mutex::new(HashMap::new())),
        web_root,
    };

    let app = Router::new()
        .route("/health", get(|| async { "ok" }))
        .route("/v1/hosts/register", post(register_host))
        .route("/v1/devices/register", post(register_device))
        .route("/v1/devices", get(list_devices))
        .route("/v1/sessions", post(create_session))
        .route("/v1/sessions/{id}", get(get_session))
        .nest_service("/", ServeDir::new(state.web_root.clone()).append_index_html_on_directories(true))
        .layer(CorsLayer::permissive())
        .with_state(state);

    let addr = SocketAddr::from(([0, 0, 0, 0], port));
    info!("lumina-relay listening on http://{addr}");
    let listener = tokio::net::TcpListener::bind(addr).await?;
    axum::serve(listener, app).await?;
    Ok(())
}

async fn register_host(
    State(state): State<AppState>,
    Json(body): Json<RegisterHostRequest>,
) -> impl IntoResponse {
    let token = uuid::Uuid::new_v4().to_string();
    state.sessions.lock().insert(body.host_id.clone(), token.clone());
    state.devices.lock().insert(
        body.host_id.clone(),
        DeviceRecord {
            id: body.host_id.clone(),
            name: body.host_id.clone(),
            platform: "host".into(),
            public_key: body.public_key,
            last_seen: Instant::now(),
        },
    );
    Json(RegisterHostResponse { token })
}

async fn register_device(
    State(state): State<AppState>,
    Json(body): Json<RegisterDeviceRequest>,
) -> impl IntoResponse {
    let id: String = (100_000_000u32 + rand::random::<u32>() % 900_000_000).to_string();
    let password = format!("{:06}", rand::random::<u32>() % 1_000_000);
    state.devices.lock().insert(
        id.clone(),
        DeviceRecord {
            id: id.clone(),
            name: body.name,
            platform: body.platform,
            public_key: body.public_key.unwrap_or_default(),
            last_seen: Instant::now(),
        },
    );
    Json(RegisterDeviceResponse { id, password })
}

async fn list_devices(State(state): State<AppState>) -> Json<Vec<DeviceListItem>> {
    let now = Instant::now();
    let items = state
        .devices
        .lock()
        .values()
        .map(|device| DeviceListItem {
            id: device.id.clone(),
            name: device.name.clone(),
            platform: device.platform.clone(),
            online: now.duration_since(device.last_seen) < Duration::from_secs(90),
        })
        .collect();
    Json(items)
}

#[derive(Deserialize)]
struct CreateSessionRequest {
    host_id: String,
}

async fn create_session(
    State(state): State<AppState>,
    Json(body): Json<CreateSessionRequest>,
) -> impl IntoResponse {
    let token = state
        .sessions
        .lock()
        .get(&body.host_id)
        .cloned()
        .unwrap_or_else(|| uuid::Uuid::new_v4().to_string());
    Json(serde_json::json!({ "session_id": body.host_id, "token": token }))
}

async fn get_session(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> impl IntoResponse {
    match state.sessions.lock().get(&id) {
        Some(token) => (StatusCode::OK, Json(serde_json::json!({ "session_id": id, "token": token }))).into_response(),
        None => StatusCode::NOT_FOUND.into_response(),
    }
}