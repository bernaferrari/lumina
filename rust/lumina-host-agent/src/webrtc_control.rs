//! Relay viewers' control channel: the shared dispatcher over WebRTC.
//!
//! There is no relay-specific message handling any more. Every message
//! type, permission check, lease rule, input-activity update, input-failure
//! report and session limit is the same code direct QUIC and MoQ sessions
//! run (`control::run_control_loop`); only the transport edge differs.

use std::sync::Arc;
use std::sync::atomic::AtomicU64;

use lumina_encode::EncodedAudioFrame;
use lumina_transport::webrtc::WebRtcConnection;
use tokio::sync::broadcast;
use tracing::warn;

use crate::control::{self, HostPermissions};
use crate::control_transport::WebRtcControl;
use crate::power_action::DisconnectPowerAction;
use crate::session_limits::SessionLimits;
use crate::stream_runtime::StreamRuntimeConfig;

/// Per-viewer inputs for one relay control session.
pub(crate) struct RelayControl {
    pub display_index: Arc<crate::display_selection::DisplaySelection>,
    pub stream_config: Arc<StreamRuntimeConfig>,
    pub audio_rx: broadcast::Receiver<EncodedAudioFrame>,
    pub session_id: String,
    pub device: Option<crate::session_media::companion_lease::DeviceClaim>,
    pub permissions: HostPermissions,
    pub host_policy: HostPermissions,
    pub limits: SessionLimits,
    /// This viewer's video subscription (companion `video` actions toggle it).
    pub media: tokio::sync::watch::Sender<bool>,
    pub video_available: bool,
    pub desktop_idle_signal: Arc<AtomicU64>,
}

/// The dispatcher configuration a relay viewer runs with. Relay viewers get
/// no power actions or VPN (those need operator opt-in on a direct link).
pub(crate) fn relay_control_session(relay: RelayControl) -> control::ControlSession {
    let video_available = relay.video_available;
    control::ControlSession {
        display_index: relay.display_index,
        stream_config: relay.stream_config,
        on_disconnect: DisconnectPowerAction::None,
        session_id: relay.session_id,
        device: relay.device,
        audio_rx: relay.audio_rx,
        limits: relay.limits,
        allow_power_actions: false,
        enable_vpn: false,
        permissions: relay.permissions,
        host_policy: relay.host_policy,
        companion_media: Some((relay.media, video_available)),
        desktop_idle_signal: relay.desktop_idle_signal,
        cursor_rx: None,
    }
}

pub(crate) async fn run_webrtc_control_loop(
    connection: Arc<WebRtcConnection>,
    relay: RelayControl,
) {
    let session_id = relay.session_id.clone();
    if let Err(error) =
        control::run_control_loop(WebRtcControl::new(connection), relay_control_session(relay))
            .await
    {
        warn!("relay WebRTC control session {session_id} ended: {error}");
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn permissions(view: bool) -> HostPermissions {
        HostPermissions {
            view,
            input: true,
            clipboard: true,
            files: true,
            app_launch: false,
            theme: false,
            system: false,
            admin: true,
        }
    }

    #[test]
    fn relay_sessions_carry_the_host_limit_policy_and_safe_defaults() {
        let limits = crate::session_limits::SessionLimitPolicy {
            max_session_millis: Some(60_000),
            idle_timeout_millis: Some(30_000),
        }
        .start(1_000);
        let (media, _) = tokio::sync::watch::channel(true);
        let (_audio, audio_rx) = broadcast::channel(1);
        let session = relay_control_session(RelayControl {
            display_index: Arc::new(crate::display_selection::DisplaySelection::new(0)),
            stream_config: Arc::new(StreamRuntimeConfig::viewer(640, 360, 1000, 30)),
            audio_rx,
            session_id: "relay-limits".into(),
            device: None,
            permissions: permissions(true),
            host_policy: permissions(true),
            limits,
            media,
            video_available: true,
            desktop_idle_signal: Arc::new(AtomicU64::new(0)),
        });
        // The configured limits reach the shared dispatcher unchanged: a
        // session that started at t=1s is far past a 60 s maximum now.
        assert_eq!(session.limits.exceeded(), Some("max_session_exceeded"));
        assert!(!session.allow_power_actions);
        assert!(!session.enable_vpn);
        assert!(matches!(session.on_disconnect, DisconnectPowerAction::None));
        assert!(
            session
                .companion_media
                .as_ref()
                .is_some_and(|(_, video)| *video)
        );
    }
}
