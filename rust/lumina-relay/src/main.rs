//! Lumina relay — Rust production relay (device registry + WebRTC signaling).
//!
//! All logic lives in the [`lumina_relay`] library crate; this binary just wires
//! the runtime, opens the durable SQLite registry, and serves the router.
//!
//! Transport policy: the relay terminates TLS when `RELAY_TLS_CERT` and
//! `RELAY_TLS_KEY` are set. Without TLS it binds loopback by default and
//! refuses a non-loopback `RELAY_BIND_IP` unless the operator passes
//! `--insecure-http` (or sets `RELAY_INSECURE_HTTP=1`), which is only meant
//! for running behind a TLS-terminating reverse proxy.

use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;

use anyhow::Context;
use parking_lot::RwLock;
use tracing::{info, warn};

use lumina_relay::rate_limit::RateLimiter;
use lumina_relay::routes::build_router;
use lumina_relay::server::{
    ServerLimits, TransportPolicy, default_bind_ip, env_flag, serve, transport_policy,
};
use lumina_relay::sso::{OidcConfig, OidcProvider, required_groups_from_env};
use lumina_relay::sso_store::SsoStore;
use lumina_relay::state::{
    AppState, MAX_QUEUE_SIZE_DEFAULT, RelayEphemeralState, UNUSED_DEVICE_TTL_SEC_DEFAULT,
};
use lumina_relay::store::{RegistrationLimits, RelayStore};
use lumina_relay::util::{
    devices_file_path, hydrate_open_sessions, relay_db_path, run_eviction_loop,
};

const USAGE: &str = "usage: lumina-relay [--insecure-http]

Configuration is read from the environment (see docs/RELAY_DEMO.md and
deploy/relay/prod.env.example). --insecure-http (or RELAY_INSECURE_HTTP=1)
allows plain HTTP on a non-loopback RELAY_BIND_IP; use it only behind a
TLS-terminating reverse proxy.";

fn env_parse<T: std::str::FromStr>(key: &str) -> Option<T> {
    std::env::var(key)
        .ok()
        .and_then(|value| value.trim().parse().ok())
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::from_default_env())
        .init();

    let mut insecure_http = env_flag(std::env::var("RELAY_INSECURE_HTTP").ok().as_deref());
    for arg in std::env::args().skip(1) {
        match arg.as_str() {
            "--insecure-http" => insecure_http = true,
            "-h" | "--help" => {
                println!("{USAGE}");
                return Ok(());
            }
            other => anyhow::bail!("unknown argument {other:?}\n\n{USAGE}"),
        }
    }

    let port: u16 = env_parse("RELAY_PORT").unwrap_or(8080);
    let tls_cert = std::env::var("RELAY_TLS_CERT").ok();
    let tls_key = std::env::var("RELAY_TLS_KEY").ok();
    let tls_enabled = tls_cert.is_some() && tls_key.is_some();
    if tls_cert.is_some() != tls_key.is_some() {
        anyhow::bail!("RELAY_TLS_CERT and RELAY_TLS_KEY must be set together");
    }
    let bind_ip = match std::env::var("RELAY_BIND_IP") {
        Ok(value) => value
            .trim()
            .parse::<IpAddr>()
            .context("RELAY_BIND_IP must be an IPv4 or IPv6 address")?,
        Err(std::env::VarError::NotPresent) => default_bind_ip(tls_enabled),
        Err(error) => return Err(error).context("Could not read RELAY_BIND_IP"),
    };
    // Decide the transport before opening any state, so a refused
    // configuration has no side effects.
    let policy =
        transport_policy(bind_ip, tls_enabled, insecure_http).map_err(anyhow::Error::msg)?;
    if policy == TransportPolicy::InsecureHttp {
        warn!(
            "INSECURE: serving plain HTTP on non-loopback {bind_ip} because --insecure-http / \
             RELAY_INSECURE_HTTP=1 is set. Passwords and session tokens are unencrypted on \
             this hop; this is only safe behind a TLS-terminating reverse proxy on a trusted \
             network."
        );
    }

    let web_root = std::env::var("LUMINA_WEB_ROOT").unwrap_or_else(|_| "../app/web".into());
    let devices_file = devices_file_path();
    let db_path = relay_db_path();
    let store = Arc::new(RelayStore::open(&db_path)?);
    store.migrate_from_json(&devices_file)?;
    let public_scheme = std::env::var("RELAY_PUBLIC_SCHEME").unwrap_or_else(|_| {
        if tls_enabled {
            "https".into()
        } else {
            "http".into()
        }
    });
    let max_queue_size = env_parse("RELAY_MAX_QUEUE_SIZE").unwrap_or(MAX_QUEUE_SIZE_DEFAULT);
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
    let defaults = RegistrationLimits::default();
    let registration_limits = RegistrationLimits {
        max_devices: env_parse("RELAY_MAX_DEVICES").unwrap_or(defaults.max_devices),
        max_per_source: env_parse("RELAY_MAX_DEVICES_PER_SOURCE")
            .unwrap_or(defaults.max_per_source),
        source_window_secs: defaults.source_window_secs,
    };
    let db_connections = store.max_connections() as usize;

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
        oidc: oidc_config
            .map(OidcProvider::new)
            .transpose()
            .context("initialize OIDC HTTP client")?
            .map(Arc::new),
        sso_store,
        sso_required_groups,
        db_slots: Arc::new(tokio::sync::Semaphore::new(db_connections)),
        limiter: Arc::new(RateLimiter::new()),
        registration_limits,
        unused_device_ttl_secs: env_parse("RELAY_UNUSED_DEVICE_TTL_SECS")
            .filter(|ttl: &f64| *ttl > 0.0)
            .unwrap_or(UNUSED_DEVICE_TTL_SEC_DEFAULT),
    };
    let hydrated = hydrate_open_sessions(&state).context("rehydrating open sessions")?;
    if hydrated > 0 {
        info!("rehydrated {hydrated} open session(s) from SQLite into auth cache");
    }

    let app = build_router(state.clone(), true);
    // Background maintenance: evict unbounded ephemeral state.
    tokio::spawn(run_eviction_loop(state));
    let addr = SocketAddr::new(bind_ip, port);
    let listener =
        std::net::TcpListener::bind(addr).with_context(|| format!("binding relay to {addr}"))?;
    let limits = ServerLimits::from_env();

    let tls = match (tls_cert, tls_key) {
        (Some(cert_path), Some(key_path)) => {
            Some(axum_server::tls_rustls::RustlsConfig::from_pem_file(cert_path, key_path).await?)
        }
        _ => None,
    };
    let scheme = if tls.is_some() { "https" } else { "http" };
    info!(
        "lumina-relay listening on {scheme}://{addr} (max {} connections)",
        limits.max_connections
    );
    serve(listener, app, tls, limits).await?;
    Ok(())
}
