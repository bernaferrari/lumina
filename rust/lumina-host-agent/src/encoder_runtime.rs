//! Lease-authorized encoder requests; the capture owner commits only opened
//! backends. Failed/superseded requests never discard the working encoder.
use lumina_core::encoder_state::{EncoderConfig, EncoderMode, EncoderState};
use lumina_core::{capabilities::VideoCodec, companion::StreamPerformanceSnapshot};
use lumina_encode::video::{EncoderPreference, VideoEncoderBackend};
use parking_lot::Mutex;
use std::collections::HashMap;
use std::{
    sync::{Arc, OnceLock, Weak},
    time::{Duration, Instant},
};

static RUNTIME: OnceLock<Arc<EncoderRuntime>> = OnceLock::new();
pub fn register(runtime: Arc<EncoderRuntime>) {
    let _ = RUNTIME.set(runtime);
}
pub fn snapshot() -> Option<StreamPerformanceSnapshot> {
    RUNTIME.get().map(|runtime| runtime.snapshot())
}
pub fn request(mode: &str) -> Result<(), String> {
    RUNTIME
        .get()
        .ok_or("encoder comparison is unavailable on this host")?
        .request(mode)
}

pub fn activity(action: &str) -> Result<(), String> {
    RUNTIME
        .get()
        .ok_or("encoder comparison is unavailable on this host")?
        .activity(action)
}

static SESSIONS: OnceLock<Mutex<HashMap<String, Weak<EncoderRuntime>>>> = OnceLock::new();
pub(crate) struct SessionEncoderRegistration(String);
pub(crate) fn register_session(
    session: &str,
    runtime: Arc<EncoderRuntime>,
) -> SessionEncoderRegistration {
    SESSIONS
        .get_or_init(Mutex::default)
        .lock()
        .insert(session.to_owned(), Arc::downgrade(&runtime));
    SessionEncoderRegistration(session.to_owned())
}
pub(crate) fn for_session(session: &str) -> Option<Arc<EncoderRuntime>> {
    SESSIONS.get()?.lock().get(session)?.upgrade()
}
impl Drop for SessionEncoderRegistration {
    fn drop(&mut self) {
        if let Some(sessions) = SESSIONS.get() {
            sessions.lock().remove(&self.0);
        }
    }
}

struct Activity {
    until: Option<Instant>,
    frame: u64,
}
pub struct EncoderRuntime {
    activity: Mutex<Activity>,
    encoder: EncoderState,
    selected_preference: Mutex<Option<EncoderPreference>>,
}
impl EncoderRuntime {
    pub fn new(codec: VideoCodec, policy: EncoderPreference) -> Self {
        #[allow(unused_mut)]
        let mut modes = Vec::new();
        #[cfg(feature = "linux-software-h264")]
        if codec == VideoCodec::H264 && policy != EncoderPreference::Gpu {
            modes.push(EncoderMode::Cpu);
        }
        #[cfg(all(feature = "linux-vaapi", target_os = "linux"))]
        if matches!(codec, VideoCodec::H264 | VideoCodec::H265)
            && policy != EncoderPreference::Cpu
            && lumina_encode::vaapi::probe()
        {
            modes.push(EncoderMode::Gpu);
        }
        #[cfg(all(feature = "macos-hw", target_os = "macos"))]
        if matches!(codec, VideoCodec::H264 | VideoCodec::H265) && policy != EncoderPreference::Cpu
        {
            modes.push(EncoderMode::Gpu);
        }
        let _ = (codec, policy);
        Self::with_modes(modes)
    }
    fn with_modes(modes: Vec<EncoderMode>) -> Self {
        Self {
            activity: Mutex::new(Activity {
                until: None,
                frame: 0,
            }),
            encoder: EncoderState::new(modes),
            selected_preference: Mutex::default(),
        }
    }
    pub fn activity(&self, action: &str) -> Result<(), String> {
        let mut state = self.activity.lock();
        match action {
            "start" => {
                state.until = Some(Instant::now() + Duration::from_secs(30));
                state.frame = 0;
            }
            "stop" => state.until = None,
            _ => return Err("invalid performance activity".into()),
        }
        Ok(())
    }
    pub fn activity_active(&self) -> bool {
        self.activity
            .lock()
            .until
            .is_some_and(|until| Instant::now() < until)
    }
    /// Owned, temporary stream pixels, never compositor input or host pixels.
    /// The bounded moving strip gives both encoders the same workload on an
    /// otherwise static desktop. Capture, encoding and transmission stay real.
    pub fn paint_activity(&self, frame: &mut lumina_capture::CapturedFrame) {
        let tick = {
            let mut state = self.activity.lock();
            if !state.until.is_some_and(|until| Instant::now() < until) {
                return;
            }
            state.frame = state.frame.wrapping_add(1);
            state.frame
        };
        use lumina_capture::PixelFormat;
        if !matches!(frame.format, PixelFormat::Rgba | PixelFormat::Bgra) {
            return;
        }
        let width = frame.width.min(128) as usize;
        let height = frame.height.min(32) as usize;
        let stride = frame.stride as usize;
        let Some(row_bytes) = (frame.width as usize).checked_mul(4) else {
            return;
        };
        if stride < row_bytes
            || stride
                .checked_mul(frame.height as usize)
                .is_none_or(|length| frame.data.len() < length)
        {
            return;
        }
        let first_row = frame.height as usize - height;
        for y in first_row..frame.height as usize {
            for x in 0..width {
                let active = (x / 16 + tick as usize) % 8 < 2;
                let [r, g, b] = if active { [164, 205, 98] } else { [34, 37, 50] };
                let pixel = if frame.format == PixelFormat::Bgra {
                    [b, g, r, 255]
                } else {
                    [r, g, b, 255]
                };
                let offset = y * stride + x * 4;
                frame.data[offset..offset + 4].copy_from_slice(&pixel);
            }
        }
    }
    pub fn snapshot(&self) -> StreamPerformanceSnapshot {
        self.encoder.snapshot()
    }
    pub fn request(&self, mode: &str) -> Result<(), String> {
        self.encoder.request(mode)
    }
    pub fn pending(&self) -> Option<(u64, EncoderPreference)> {
        self.encoder.pending().map(|(id, mode)| {
            (
                id,
                match mode {
                    EncoderMode::Cpu => EncoderPreference::Cpu,
                    EncoderMode::Gpu => EncoderPreference::Gpu,
                },
            )
        })
    }
    pub fn preference_for_open(&self, startup: EncoderPreference) -> EncoderPreference {
        self.selected_preference.lock().unwrap_or(startup)
    }
    pub fn acknowledge(&self, id: u64, preference: EncoderPreference) -> bool {
        let mut selected = self.selected_preference.lock();
        if !self.encoder.acknowledge(id) {
            return false;
        }
        *selected = Some(preference);
        true
    }
    pub fn fail(&self, id: u64, reason: String) {
        self.encoder.fail(id, reason);
    }
    pub fn commit(
        &self,
        encoder: &VideoEncoderBackend,
        width: u32,
        height: u32,
        fps: u32,
        bitrate: u32,
        force_generation: bool,
    ) {
        let mode = if encoder.hardware_accelerated() {
            EncoderMode::Gpu
        } else {
            EncoderMode::Cpu
        };
        self.encoder.commit(
            mode,
            EncoderConfig {
                width,
                height,
                fps,
                bitrate_kbps: bitrate,
            },
            force_generation,
        );
    }
    #[cfg(test)]
    fn commit_mode(
        &self,
        mode: &str,
        width: u32,
        height: u32,
        fps: u32,
        bitrate: u32,
        force_generation: bool,
    ) {
        assert!(self.encoder.commit(
            EncoderMode::parse(mode).unwrap(),
            EncoderConfig {
                width,
                height,
                fps,
                bitrate_kbps: bitrate
            },
            force_generation
        ));
    }
    pub fn record(&self, frames: u64, bytes: u64, encode_us: u64) {
        self.encoder.record(frames, bytes, encode_us);
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    fn activity_frame(format: lumina_capture::PixelFormat) -> lumina_capture::CapturedFrame {
        lumina_capture::CapturedFrame::from_cpu_pixels(
            160,
            48,
            160 * 4 + 16,
            0,
            vec![7; (160 * 4 + 16) * 48],
            format,
        )
    }
    #[test]
    fn viewer_performance_counters_and_requests_have_owned_lifetimes() {
        let first = Arc::new(EncoderRuntime::with_modes(vec![EncoderMode::Cpu]));
        let second = Arc::new(EncoderRuntime::with_modes(vec![EncoderMode::Cpu]));
        let first_registration = register_session("encoder-isolation-first", first.clone());
        let second_registration = register_session("encoder-isolation-second", second.clone());
        for_session("encoder-isolation-second")
            .unwrap()
            .request("cpu")
            .unwrap();
        assert!(second.pending().is_some());
        assert!(first.pending().is_none());
        drop(first_registration);
        assert!(for_session("encoder-isolation-first").is_none());
        assert!(for_session("encoder-isolation-second").is_some());
        drop(second_registration);
        assert!(for_session("encoder-isolation-second").is_none());
    }

    #[test]
    fn activity_is_bounded_stoppable_and_only_changes_its_stream_strip() {
        let runtime = EncoderRuntime::with_modes(vec![EncoderMode::Cpu]);
        let mut frame = activity_frame(lumina_capture::PixelFormat::Rgba);
        let original = frame.data.clone();
        runtime.paint_activity(&mut frame);
        assert_eq!(frame.data, original);
        assert!(runtime.activity("invalid").is_err());
        runtime.activity("start").unwrap();
        runtime.paint_activity(&mut frame);
        let first = frame.data.clone();
        assert_ne!(first, original);
        let stride = frame.stride as usize;
        for y in 0..48 {
            for x in 0..stride {
                if y < 16 || x >= 128 * 4 {
                    assert_eq!(first[y * stride + x], 7);
                }
            }
        }
        runtime.paint_activity(&mut frame);
        assert_ne!(first, frame.data);
        runtime.activity("stop").unwrap();
        frame.data.clone_from(&original);
        runtime.paint_activity(&mut frame);
        assert_eq!(frame.data, original);
        runtime.activity("start").unwrap();
        runtime.activity.lock().until = Some(Instant::now() - Duration::from_secs(1));
        runtime.paint_activity(&mut frame);
        assert_eq!(frame.data, original);
    }
    #[test]
    fn activity_respects_channel_order_and_rejects_truncated_pixels() {
        let rgba = EncoderRuntime::with_modes(vec![EncoderMode::Cpu]);
        let bgra = EncoderRuntime::with_modes(vec![EncoderMode::Cpu]);
        rgba.activity("start").unwrap();
        bgra.activity("start").unwrap();
        let mut a = activity_frame(lumina_capture::PixelFormat::Rgba);
        let mut b = activity_frame(lumina_capture::PixelFormat::Bgra);
        rgba.paint_activity(&mut a);
        bgra.paint_activity(&mut b);
        let offset = 16 * a.stride as usize;
        assert_eq!(&a.data[offset..offset + 4], &[164, 205, 98, 255]);
        assert_eq!(&b.data[offset..offset + 4], &[98, 205, 164, 255]);
        a.data.truncate(100);
        let truncated = a.data.clone();
        rgba.paint_activity(&mut a);
        assert_eq!(a.data, truncated);
    }
    #[test]
    fn rejected_and_superseded_requests_do_not_commit() {
        let runtime = EncoderRuntime::with_modes(vec![EncoderMode::Cpu, EncoderMode::Gpu]);
        runtime.commit_mode("cpu", 1920, 1080, 60, 12000, false);
        assert!(runtime.request("shell").is_err());
        runtime.request("gpu").unwrap();
        let old = runtime.pending().unwrap().0;
        runtime.request("cpu").unwrap();
        let new = runtime.pending().unwrap().0;
        assert!(!runtime.acknowledge(old, EncoderPreference::Gpu));
        assert_eq!(
            runtime.preference_for_open(EncoderPreference::Auto),
            EncoderPreference::Auto
        );
        assert!(runtime.acknowledge(new, EncoderPreference::Cpu));
        assert_eq!(
            runtime.preference_for_open(EncoderPreference::Auto),
            EncoderPreference::Cpu
        );
        assert_eq!(runtime.snapshot().mode, "cpu");
    }
    #[test]
    fn failure_preserves_config_and_counters_and_reports_reason() {
        let runtime = EncoderRuntime::with_modes(vec![EncoderMode::Cpu, EncoderMode::Gpu]);
        runtime.commit_mode("cpu", 1920, 1080, 60, 12000, false);
        runtime.record(2, 400, 1000);
        runtime.request("gpu").unwrap();
        let id = runtime.pending().unwrap().0;
        runtime.fail(id, "initialization failed".into());
        let report = runtime.snapshot();
        assert_eq!(
            (
                report.mode.as_str(),
                report.encoded_bytes,
                report.generation
            ),
            ("cpu", 400, 1)
        );
        assert_eq!(report.error.as_deref(), Some("initialization failed"));
    }
    #[test]
    fn generation_resets_counters_only_on_committed_change() {
        let runtime = EncoderRuntime::with_modes(vec![EncoderMode::Cpu, EncoderMode::Gpu]);
        runtime.commit_mode("cpu", 1920, 1080, 60, 12000, false);
        runtime.record(3, 500, 1200);
        runtime.commit_mode("cpu", 1920, 1080, 60, 12000, false);
        assert_eq!(runtime.snapshot().encoded_bytes, 500);
        runtime.commit_mode("gpu", 1920, 1080, 60, 12000, false);
        assert_eq!(
            (
                runtime.snapshot().generation,
                runtime.snapshot().encoded_bytes
            ),
            (2, 0)
        );
    }
}
