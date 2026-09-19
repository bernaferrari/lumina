//! Compatibility wrapper for the companion snapshot's legacy viewport field.
//!
//! The implementation lives in the host-agent output mapping seam so capture
//! metadata and native input use the same identity and transform.

pub(super) fn from_monitors(
    monitors: &serde_json::Value,
    workspace: Option<i32>,
) -> Option<lumina_core::companion::DesktopCompanionViewport> {
    crate::output_mapping::from_monitors(monitors, workspace)
}
