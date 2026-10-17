//! Lumina relay — production HTTP signaling + device registry library.
//!
//! The relay logic lives in a library so the integration tests under `tests/`
//! (the moved unit tests in `relay_unit.rs` and the subprocess e2e test in
//! `e2e_relay.rs`) can link against it. `src/main.rs` is a thin binary that
//! wires the runtime and serves the router.
//!
//! Module layout:
//! - [`auth`]  — password hashing, id/code generation, TOTP (RFC 6238).
//! - [`state`] — shared [`state::AppState`] (durable SQLite store + one in-memory
//!   `RwLock` of ephemeral maps) and the request/response DTOs.
//! - [`store`] — durable SQLite registry (devices, sessions, support codes,
//!   session-history log).
//! - [`rate_limit`] — per-network (IPv4 /32, IPv6 /64 + /48) rate limiter.
//! - [`util`]  — time, client-address resolution, ICE/endpoint helpers, eviction.
//! - [`server`] — listener limits (connections, header timeout) and TLS policy.
//! - [`routes`]— HTTP handlers, split by domain into submodules, plus
//!   [`routes::build_router`].

pub mod auth;
pub mod rate_limit;
pub mod routes;
pub mod server;
pub mod sso;
pub mod sso_store;
pub mod state;
pub mod store;
pub mod util;
