//! LuminaFlex relay — Rust production relay (device registry + WebRTC signaling).
//!
//! All logic lives in the [`lumina_relay`] library crate; this binary just wires
//! the runtime, opens the durable SQLite registry, and serves the router. The
//! former Python `relay-server.py` was archived under `scripts/archive/relay/`.

use std::net::SocketAddr;
use std::sync::Arc;

use parking_lot::RwLock;
use tracing::info;

use lumina_relay::routes::build_router;
use lumina_relay::state::{AppState, MAX_QUEUE_SIZE_DEFAULT, RelayEphemeralState};
use lumina_relay::store::RelayStore;
use lumina_relay::util::{devices_file_path, relay_db_path, run_eviction_loop};

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::from_default_env())
        .init();

    let port: u16 = std::env::var("RELAY_PORT")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(8080);
    let web_root = std::env::var("LUMINA_WEB_ROOT").unwrap_or_else(|_| "../app/web".into());
    let devices_file = devices_file_path();
    let db_path = relay_db_path();
    let store = Arc::new(RelayStore::open(&db_path)?);
    store.migrate_from_json(&devices_file)?;
    let tls_cert = std::env::var("RELAY_TLS_CERT").ok();
    let tls_key = std::env::var("RELAY_TLS_KEY").ok();
    let public_scheme = std::env::var("RELAY_PUBLIC_SCHEME").unwrap_or_else(|_| {
        if tls_cert.is_some() && tls_key.is_some() {
            "https".into()
        } else {
            "http".into()
        }
    });
    let max_queue_size = std::env::var("RELAY_MAX_QUEUE_SIZE")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(MAX_QUEUE_SIZE_DEFAULT);


    let state = AppState {
        store,
        ephemeral: Arc::new(RwLock::new(RelayEphemeralState::default())),
        web_root,
        public_scheme,
        max_queue_size,
    };

    let app = build_router(state.clone(), true);
    // Background maintenance: evict unbounded ephemeral state.
    tokio::spawn(run_eviction_loop(state));
    let addr = SocketAddr::from(([0, 0, 0, 0], port));
    let make_service = app.into_make_service_with_connect_info::<SocketAddr>();

    match (tls_cert, tls_key) {
        (Some(cert_path), Some(key_path)) => {
            let tls = axum_server::tls_rustls::RustlsConfig::from_pem_file(cert_path, key_path).await?;
            info!("lumina-relay listening on https://{addr}");
            axum_server::bind_rustls(addr, tls).serve(make_service).await?;
        }
        _ => {
            info!("lumina-relay listening on http://{addr}");
            axum_server::bind(addr).serve(make_service).await?;
        }
    }
    Ok(())
}
