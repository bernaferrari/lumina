//! Correlated display control and its first-picture confirmation.
use std::time::Duration;

use lumina_core::control::{
    ControlMessage, DisplayInfo, MSG_SELECT_DISPLAY_PROVEN, SelectDisplayPayload,
};
use lumina_core::error::Result;
use tokio::time;
use tracing::{info, warn};

use super::DispatchContext;
use super::companion_outbound::CompanionOutbound;
use crate::{display_selection::DisplaySelection, input_injection};

#[derive(Default)]
pub(super) struct DisplayControl {
    legacy_display_catalog: Vec<DisplayInfo>,
    display_presentation: Option<PendingDisplayPresentation>,
}

struct PendingDisplayPresentation {
    request: SelectDisplayPayload,
    generation: u64,
    deadline: time::Instant,
}

impl DisplayControl {
    pub(super) fn remember_initial_catalog(&mut self, catalog: Vec<DisplayInfo>) {
        self.legacy_display_catalog = catalog;
    }

    pub(super) fn poll(
        &mut self,
        selected: &DisplaySelection,
        outbound: &CompanionOutbound,
    ) -> Result<()> {
        if let Some(pending) = &self.display_presentation {
            let frame = selected.first_frame_for(pending.generation);
            if frame.is_some() || time::Instant::now() >= pending.deadline {
                let pending = self
                    .display_presentation
                    .take()
                    .expect("pending display presentation");
                if let Some(reply) =
                    ControlMessage::display_selection_with_frame(&pending.request, true, frame)
                {
                    outbound.enqueue_message(reply)?;
                }
            }
        }
        Ok(())
    }

    pub(super) fn select(
        &mut self,
        message: &ControlMessage,
        context: &DispatchContext<'_>,
        input: &mut input_injection::InputInjector,
        outbound: &CompanionOutbound,
        video_subscribed: bool,
    ) -> Result<bool> {
        let request = match message.parse_select_display() {
            Ok(request) => request,
            Err(error) => {
                warn!("invalid display selection: {error}");
                return Ok(false);
            }
        };
        let needs_presentation = message.kind == MSG_SELECT_DISPLAY_PROVEN;
        let can_confirm = !needs_presentation
            || (request.request_id.is_some_and(|id| id != 0)
                && request.display_name.is_some()
                && video_subscribed);
        let accepted = can_confirm
            && select_display(
                &request,
                context,
                &self.legacy_display_catalog,
                needs_presentation,
            );
        if accepted {
            input.release_owner();
            context.stream_config.request_keyframe();
            if let Some(previous) = self.display_presentation.take()
                && let Some(reply) = ControlMessage::display_selection(&previous.request, false)
            {
                outbound.enqueue_message(reply)?;
            }
            if needs_presentation {
                self.display_presentation = Some(PendingDisplayPresentation {
                    request,
                    generation: context.display_index.request().generation,
                    deadline: time::Instant::now() + Duration::from_secs(4),
                });
                return Ok(true);
            }
        }
        if let Some(reply) = ControlMessage::display_selection(&request, accepted) {
            outbound.enqueue_message(reply)?;
        }
        Ok(accepted)
    }
}

pub(super) fn available_displays() -> Vec<lumina_core::control::DisplayInfo> {
    if lumina_capture::portal_view_only() {
        return Vec::new();
    }
    crate::output_metadata::snapshot().displays.clone()
}

fn select_display(
    request: &SelectDisplayPayload,
    context: &DispatchContext<'_>,
    legacy_display_catalog: &[lumina_core::control::DisplayInfo],
    require_unique_name: bool,
) -> bool {
    let index = request.index;
    let catalog = crate::output_metadata::snapshot();
    let expected_name = request.display_name.as_deref().or_else(|| {
        legacy_display_catalog
            .iter()
            .find(|display| display.index == index)
            .map(|display| display.name.as_str())
    });
    let accepted = request.frame_proof
        && !lumina_capture::portal_view_only()
        && expected_name.is_some_and(|name| {
            let mut matches = catalog
                .displays
                .iter()
                .filter(|display| display.name == name);
            if name.is_empty() {
                false
            } else if require_unique_name {
                matches.next().is_some_and(|display| display.index == index)
                    && matches.next().is_none()
            } else {
                matches.any(|display| display.index == index)
            }
        })
        && context.display_index.select_from_catalog(index, &catalog);
    if accepted {
        info!("viewer selected display {index}");
    } else {
        warn!("rejecting unavailable display selection {index}");
    }
    accepted
}
