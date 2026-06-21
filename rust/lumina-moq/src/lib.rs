//! Lumina MOQ path — QUIC + [moq-lite] catalog tracks for video and control.
//!
//! WAN sessions use the relay only for session metadata; media flows over direct QUIC
//! to the host when reachable, or falls back to the same Lumina video/control streams
//! on a second QUIC connection tagged as MOQ in capabilities.

mod session;

pub use session::{MoqConfig, MoqConnection, MoqRole};