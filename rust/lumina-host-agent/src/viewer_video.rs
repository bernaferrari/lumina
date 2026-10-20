//! Viewer-owned configuration, encoder, keyframe requests and media lifetime.
use std::sync::{
    atomic::{AtomicBool, AtomicU64, Ordering},
    Arc,
};
use tokio::sync::broadcast;

use crate::{
    capture_fanout::CaptureFanout, encoder_runtime::EncoderRuntime, sharing_state::SharingState,
    stream_runtime::StreamRuntimeConfig,
};
use lumina_core::capabilities::VideoCodec;
use lumina_encode::video::{EncodedVideoFrame, EncoderPreference};

pub(crate) struct ViewerVideoFactory {
    pub capture: Arc<CaptureFanout>,
    pub display: Arc<crate::display_selection::DisplaySelection>,
    pub defaults: (u32, u32, u32, u32),
    pub codec: VideoCodec,
    pub speed: u8,
    pub preference: EncoderPreference,
    pub state: SharingState,
}
impl ViewerVideoFactory {
    pub fn open(
        &self,
        session_id: &str,
        profile: Option<lumina_core::control::StreamConfigPayload>,
    ) -> Result<ViewerVideo, String> {
        let (width, height, bitrate, fps) = profile
            .map(|p| (p.max_width, p.max_height, p.bitrate_kbps, p.max_fps))
            .unwrap_or(self.defaults);
        let settings = Arc::new(StreamRuntimeConfig::viewer(width, height, bitrate, fps));
        let (packets, _) = broadcast::channel(8);
        let runtime = Arc::new(EncoderRuntime::new(self.codec, self.preference));
        let registration = crate::encoder_runtime::register_session(session_id, runtime.clone());
        let mut video = self.start(settings, packets, runtime, self.state.viewer())?;
        video.registration = Some(registration);
        video.presence = Some(self.state.presence());
        Ok(video)
    }
    pub fn start(
        &self,
        settings: Arc<StreamRuntimeConfig>,
        packets: broadcast::Sender<EncodedVideoFrame>,
        runtime: Arc<EncoderRuntime>,
        state: SharingState,
    ) -> Result<ViewerVideo, String> {
        let stop = Arc::new(AtomicBool::new(false));
        let idle = Arc::new(AtomicU64::new(0));
        let video = ViewerVideo {
            settings: settings.clone(),
            packets: packets.clone(),
            idle: idle.clone(),
            stop: stop.clone(),
            registration: None,
            presence: None,
        };
        let display = self.display.clone();
        let capture = self.capture.clone();
        let speed = self.speed;
        let codec = self.codec;
        let preference = self.preference;
        let supervision = state.clone();
        std::thread::Builder::new()
            .name("lumina-viewer-encode".into())
            .spawn(move || {
                let stopped = stop.clone();
                let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    crate::encode_loop::run_encode_loop(crate::encode_loop::EncodeLoop {
                        display_index: display,
                        stream_config: settings,
                        packet_tx: packets,
                        speed_preset: speed,
                        video_codec: codec,
                        encoder_preference: preference,
                        encoder_runtime: runtime,
                        sharing_state: state,
                        desktop_idle_signal: idle,
                        shared_capture: capture,
                        stop,
                    })
                }));
                if !stopped.load(Ordering::Acquire) {
                    let status = crate::capture_policy::capture_worker_exit_status(outcome);
                    tracing::warn!(reason = ?status.reason, "viewer encoder stopped");
                    supervision.set_video(status);
                }
            })
            .map_err(|error| format!("failed to start viewer encoder: {error}"))?;
        Ok(video)
    }
}
pub(crate) struct ViewerVideo {
    pub settings: Arc<StreamRuntimeConfig>,
    pub packets: broadcast::Sender<EncodedVideoFrame>,
    pub idle: Arc<AtomicU64>,
    stop: Arc<AtomicBool>,
    registration: Option<crate::encoder_runtime::SessionEncoderRegistration>,
    /// Counts this viewer in state.json for as long as it watches.
    presence: Option<crate::sharing_state::ViewerPresence>,
}
impl Drop for ViewerVideo {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
    }
}
