//! Per-viewer media state, independent from semantic desktop control.
use lumina_core::companion::{CompanionRequest, CompanionResponse};
use lumina_core::control::ControlMessage;
use tokio::sync::watch;

pub(crate) async fn handle_companion(
    message: &ControlMessage,
    media: &watch::Sender<bool>,
    allow_input: bool,
    video_available: bool,
) -> Option<CompanionResponse> {
    if message.payload.len() > 4096 {
        return None;
    }
    let mut request: CompanionRequest = serde_json::from_slice(&message.payload).ok()?;
    if request.request_id.is_empty() || request.request_id.len() > 128 {
        return None;
    }
    if request.action.action_type == "video" {
        let enabled = match request.action.target.as_deref() {
            Some("true") => true,
            Some("false") => false,
            _ => {
                return Some(CompanionResponse::error(
                    request.request_id,
                    "video target must be true or false",
                ))
            }
        };
        if enabled && !video_available {
            return Some(CompanionResponse::error(
                request.request_id,
                "Screen sharing is provided by Sunshine on this host",
            ));
        }
        // Media viewing does not grant input; watch-only viewers may choose it.
        media.send_replace(enabled);
        request.action.action_type = "snapshot".into();
        request.action.target = None;
    }
    let mut response = crate::companion::handle(request, allow_input).await;
    if let Some(snapshot) = response.snapshot.as_mut() {
        snapshot.video_enabled = *media.borrow();
    }
    Some(response)
}

/// A detached control task must not outlive its owning session on send failure.
pub(crate) struct SessionGuard {
    connection: lumina_transport::quic::QuicConnection,
    control: tokio::task::AbortHandle,
}
impl SessionGuard {
    pub(crate) fn new(
        connection: lumina_transport::quic::QuicConnection,
        control: tokio::task::AbortHandle,
    ) -> Self {
        Self {
            connection,
            control,
        }
    }
}
impl Drop for SessionGuard {
    fn drop(&mut self) {
        self.connection.close(0, b"session ended");
        self.control.abort();
    }
}
