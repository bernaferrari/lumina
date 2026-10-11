//! Lumina relay — Rust production relay (device registry + WebRTC signaling).
//!
//! All logic lives in the [`lumina_relay`] library crate; this binary just wires
//! the runtime, opens the durable SQLite registry, and serves the router.

use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;

use anyhow::Context;
use parking_lot::RwLock;
use tracing::info;

use lumina_relay::routes::build_router;
use lumina_relay::sso::{required_groups_from_env, OidcConfig, OidcProvider};
use lumina_relay::sso_store::SsoStore;
use lumina_relay::state::{AppState, RelayEphemeralState, MAX_QUEUE_SIZE_DEFAULT};
use lumina_relay::store::RelayStore;
use lumina_relay::util::{
    devices_file_path, hydrate_open_sessions, relay_db_path, run_eviction_loop,
};

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::from_default_env())
        .init();

    let port: u16 = std::env::var("RELAY_PORT")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(8080);
    let bind_ip = std::env::var("RELAY_BIND_IP")
        .or_else(|error| match error {
            std::env::VarError::NotPresent => Ok("0.0.0.0".into()),
            _ => Err(error),
        })
        .context("Could not read RELAY_BIND_IP")?
        .parse::<IpAddr>()
        .context("RELAY_BIND_IP must be an IPv4 or IPv6 address")?;
    let web_root = std::env::var("LUMINA_WEB_ROOT").unwrap_or_else(|_| "../app/web".into());
    let devices_file = devices_file_path();
    let db_path = relay_db_path();
    let store = Arc::new(RelayStore::open(&db_path)?);
    store.migrate_from_json(&devices_file)?;
    let tls_cert = std::env::var("RELAY_TLS_CERT").ok();
    let tls_key = std::env::var("RELAY_TLS_KEY").ok();
    let tls_enabled = tls_cert.is_some() && tls_key.is_some();
    let public_scheme = std::env::var("RELAY_PUBLIC_SCHEME").unwrap_or_else(|_| {
        if tls_enabled {
            "https".into()
        } else {
            "http".into()
        }
    });
    let max_queue_size = std::env::var("RELAY_MAX_QUEUE_SIZE")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(MAX_QUEUE_SIZE_DEFAULT);
    // SSO / OpenID Connect: enabled only when all four RELAY_OIDC_* env vars
    // are set. When unset, `oidc` is `None` and the relay behaves exactly as
    // before. The SSO ownership store shares the registry DB file (WAL-safe).
    let oidc_config = OidcConfig::from_env();
    if oidc_config.is_some() {
        info!("SSO/OIDC enabled (issuer from RELAY_OIDC_ISSUER)");
    } else {
        info!("SSO/OIDC disabled (RELAY_OIDC_* env vars not set)");
    }
    let sso_store = Arc::new(SsoStore::open(&db_path)?);
    let sso_required_groups = required_groups_from_env();

    let state = AppState {
        store,
        ephemeral: Arc::new(RwLock::new(RelayEphemeralState::default())),
        web_root,
        public_scheme,
        tls_enabled,
        max_queue_size,
        registration_token: std::env::var("RELAY_REGISTRATION_TOKEN")
            .ok()
            .filter(|v| !v.trim().is_empty()),
        open_registration: std::env::var("RELAY_ALLOW_OPEN_REGISTRATION").as_deref() == Ok("1"),
        oidc: oidc_config.map(|c| Arc::new(OidcProvider::new(c))),
        sso_store,
        sso_required_groups,
    };
    let hydrated = hydrate_open_sessions(&state);
    if hydrated > 0 {
        info!("rehydrated {hydrated} open session(s) from SQLite into auth cache");
    }

    let app = build_router(state.clone(), true);
    // Background maintenance: evict unbounded ephemeral state.
    tokio::spawn(run_eviction_loop(state));
    let addr = SocketAddr::new(bind_ip, port);
    let make_service = app.into_make_service_with_connect_info::<SocketAddr>();

    match (tls_cert, tls_key) {
        (Some(cert_path), Some(key_path)) => {
            let tls =
                axum_server::tls_rustls::RustlsConfig::from_pem_file(cert_path, key_path).await?;
            info!("lumina-relay listening on https://{addr}");
            axum_server::bind_rustls(addr, tls)
                .serve(make_service)
                .await?;
        }
        _ => {
            info!("lumina-relay listening on http://{addr}");
            axum_server::bind(addr).serve(make_service).await?;
        }
    }
    Ok(())
}
