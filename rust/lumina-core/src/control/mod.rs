//! Control-channel wire framing, message kinds, phase enforcement, and typed payloads.

mod constants;
mod file_status;
#[cfg(unix)]
mod folder_status;
mod json;
mod message;
mod parsers;
mod payloads;
mod session_open;

pub use constants::*;
pub use file_status::*;
#[cfg(unix)]
pub use folder_status::*;
/// Bounded JSON parsing for payloads read before authentication (handshake).
pub use json::parse_json as parse_bounded_json;
pub use message::*;
pub use payloads::*;
pub use session_open::*;

// Re-imported for `control/json.rs`, `file_status.rs`, and `folder_status.rs`,
// which pull these items via `super`.
use std::fmt;

use json::parse_json;
use payloads::validate_transfer_id;
use serde::de::{
    DeserializeOwned, Deserializer, Error as DeError, IgnoredAny, MapAccess, SeqAccess, Visitor,
};

use crate::error::{LuminaError, Result};

/// JSON is byte-bounded by the enclosing control frame, but a large number of
/// tiny array/object values can otherwise amplify into much larger typed
/// allocations. These limits are applied before deserializing wire payloads.
const MAX_JSON_DEPTH: usize = 64;
const MAX_JSON_NODES: usize = 65_536;
const MAX_JSON_COLLECTION_ITEMS: usize = 4_096;

#[cfg(test)]
mod tests;
