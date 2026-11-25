use lumina_core::control::{ControlMessage, MSG_INPUT, MSG_SET_SCROLL_DIR, MSG_STREAM_CONFIG};
use tracing::warn;

use crate::input_injection;
use crate::session_media::companion_lease;
use crate::stream_runtime::StreamRuntimeConfig;

use super::{HostPermissions, now_millis};

/// The admission gate every non-companion message passes, on every
/// transport: raw input needs the input permission AND the control lease;
/// shared desktop/video mutations need the lease. Returns false (after
/// releasing held input when the lease is gone) for a rejected message.
pub(crate) fn admit_control_message(
    message: &ControlMessage,
    permissions: HostPermissions,
    stream_config: &StreamRuntimeConfig,
    leases: &companion_lease::CompanionLeaseRegistry,
    session_id: &str,
    input: &mut input_injection::InputInjector,
) -> bool {
    if message.kind == MSG_INPUT {
        let owns_lease = leases.can_mutate(session_id, now_millis());
        if !raw_input_authorized(permissions, owns_lease) {
            if !owns_lease {
                release_input_if_control_lease_lost(input, leases, session_id);
            }
            // Keep the permission gate fail-closed and add ownership as a
            // second requirement: a read-only session never reaches InputInjector.
            warn!(session = %session_id, "raw input rejected: input permission and companion control lease are required");
            return false;
        }
    }
    if control_message_requires_lease(message.kind)
        && !(message.kind == MSG_STREAM_CONFIG && stream_config.viewer_owned())
        && !leases.can_mutate(session_id, now_millis())
    {
        release_input_if_control_lease_lost(input, leases, session_id);
        warn!(session = %session_id, kind = message.kind, "control mutation rejected: companion control lease is not owned");
        return false;
    }
    true
}

pub(crate) fn raw_input_authorized(permissions: HostPermissions, owns_lease: bool) -> bool {
    permissions.input && owns_lease
}

pub(crate) fn take_input_failure_message(
    input: &mut input_injection::InputInjector,
) -> Option<ControlMessage> {
    input
        .take_failure()
        .map(|event| ControlMessage::chat(event.wire_message(), true))
}

/// Mutations that affect shared desktop/video control state must be issued by
/// the current companion controller on every transport. File and clipboard
/// permissions remain separate capabilities and do not grant desktop control.
pub(crate) fn control_message_requires_lease(kind: u8) -> bool {
    matches!(kind, MSG_SET_SCROLL_DIR | MSG_STREAM_CONFIG)
}

pub(crate) fn release_input_if_control_lease_lost(
    input: &mut input_injection::InputInjector,
    leases: &companion_lease::CompanionLeaseRegistry,
    session_id: &str,
) {
    if !leases.can_mutate(session_id, now_millis()) {
        // Dropping the per-session owner invokes worker-owned cleanup and
        // releases every held key/button, including when the lease expired
        // without a new input packet. Do not recreate an owner for observers.
        input.release_owner();
    }
}
