mod auth;
mod client;
mod protocol;

pub use client::{VncClient, DEFAULT_PORT};
pub use protocol::{parse_vnc_endpoint, VncEndpoint};