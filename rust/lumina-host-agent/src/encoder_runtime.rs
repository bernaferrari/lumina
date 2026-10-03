//! Lease-authorized encoder requests; the capture owner commits only opened
//! backends. Failed/superseded requests never discard the working encoder.
use lumina_core::{capabilities::VideoCodec, companion::StreamPerformanceSnapshot};
use lumina_encode::video::{EncoderPreference, VideoEncoderBackend};
use parking_lot::Mutex;
use std::{
    sync::{Arc, OnceLock},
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

struct State {
    report: StreamPerformanceSnapshot,
    origin: Instant,
    activity_until: Option<Instant>,
    activity_frame: u64,
    request_id: u64,
    pending: Option<(u64, EncoderPreference)>,
}
pub struct EncoderRuntime {
    state: Mutex<State>,
}
impl EncoderRuntime {
    pub fn new(codec: VideoCodec, policy: EncoderPreference) -> Self {
        #[allow(unused_mut)]
        let mut modes = Vec::new();
        #[cfg(feature = "linux-software-h264")]
        if codec == VideoCodec::H264 && policy != EncoderPreference::Gpu {
            modes.push("cpu".into());
        }
        #[cfg(all(feature = "linux-vaapi", target_os = "linux"))]
        if matches!(codec, VideoCodec::H264 | VideoCodec::H265)
            && policy != EncoderPreference::Cpu
            && lumina_encode::vaapi::probe()
        {
            modes.push("gpu".into());
        }
        #[cfg(all(feature = "macos-hw", target_os = "macos"))]
        if matches!(codec, VideoCodec::H264 | VideoCodec::H265) && policy != EncoderPreference::Cpu
        {
            modes.push("gpu".into());
        }
        let _ = (codec, policy);
        Self::with_modes(modes)
    }
    fn with_modes(modes: Vec<String>) -> Self {
        Self {
            state: Mutex::new(State {
                report: StreamPerformanceSnapshot {
                    modes,
                    mode: "initializing".into(),
                    generation: 0,
                    width: 0,
                    height: 0,
                    fps: 0,
                    bitrate_kbps: 0,
                    elapsed_us: 0,
                    encoded_frames: 0,
                    encoded_bytes: 0,
                    encode_time_us: 0,
                    error: None,
                },
                origin: Instant::now(),
                activity_until: None,
                activity_frame: 0,
                request_id: 0,
                pending: None,
            }),
        }
    }
    pub fn activity(&self, action: &str) -> Result<(), String> {
        let mut state = self.state.lock();
        match action {
            "start" => {
                state.activity_until = Some(Instant::now() + Duration::from_secs(30));
                state.activity_frame = 0;
            }
            "stop" => state.activity_until = None,
            _ => return Err("invalid performance activity".into()),
        }
        Ok(())
    }
    /// Owned, temporary stream pixels, never compositor input or host pixels.
    /// The bounded moving strip gives both encoders the same workload on an
    /// otherwise static desktop. Capture, encoding and transmission stay real.
    pub fn paint_activity(&self, frame: &mut lumina_capture::CapturedFrame) {
        let tick = {
            let mut state = self.state.lock();
            if !state
                .activity_until
                .is_some_and(|until| Instant::now() < until)
            {
                return;
            }
            state.activity_frame = state.activity_frame.wrapping_add(1);
            state.activity_frame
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
        let state = self.state.lock();
        let mut report = state.report.clone();
        report.elapsed_us = state.origin.elapsed().as_micros().min(u64::MAX as u128) as u64;
        report
    }
    pub fn request(&self, mode: &str) -> Result<(), String> {
        let mut state = self.state.lock();
        if !state.report.modes.iter().any(|value| value == mode) {
            return Err(format!("{mode} encoder is unavailable on this host"));
        }
        let preference = match mode {
            "cpu" => EncoderPreference::Cpu,
            "gpu" => EncoderPreference::Gpu,
            _ => return Err("invalid encoder mode".into()),
        };
        state.request_id = state.request_id.saturating_add(1);
        state.pending = Some((state.request_id, preference));
        state.report.error = None;
        Ok(())
    }
    pub fn pending(&self) -> Option<(u64, EncoderPreference)> {
        self.state.lock().pending
    }
    pub fn acknowledge(&self, id: u64) -> bool {
        let mut state = self.state.lock();
        if state.pending.is_some_and(|pending| pending.0 == id) {
            state.pending = None;
            true
        } else {
            false
        }
    }
    pub fn fail(&self, id: u64, reason: String) {
        let mut state = self.state.lock();
        if state.pending.is_some_and(|pending| pending.0 == id) {
            state.pending = None;
            state.report.error = Some(reason.chars().take(512).collect());
        }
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
        self.commit_mode(
            if encoder.hardware_accelerated() {
                "gpu"
            } else {
                "cpu"
            },
            width,
            height,
            fps,
            bitrate,
            force_generation,
        );
    }
    fn commit_mode(
        &self,
        mode: &str,
        width: u32,
        height: u32,
        fps: u32,
        bitrate: u32,
        force_generation: bool,
    ) {
        let mut state = self.state.lock();
        let report = &mut state.report;
        if force_generation
            || (
                report.mode.as_str(),
                report.width,
                report.height,
                report.fps,
                report.bitrate_kbps,
            ) != (mode, width, height, fps, bitrate)
        {
            report.mode = mode.into();
            report.width = width;
            report.height = height;
            report.fps = fps;
            report.bitrate_kbps = bitrate;
            report.generation = report.generation.saturating_add(1);
            report.encoded_frames = 0;
            report.encoded_bytes = 0;
            report.encode_time_us = 0;
            state.origin = Instant::now();
        }
    }
    pub fn record(&self, frames: u64, bytes: u64, encode_us: u64) {
        let mut state = self.state.lock();
        state.report.encoded_frames = state.report.encoded_frames.saturating_add(frames);
        state.report.encoded_bytes = state.report.encoded_bytes.saturating_add(bytes);
        state.report.encode_time_us = state.report.encode_time_us.saturating_add(encode_us);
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
    fn activity_is_bounded_stoppable_and_only_changes_its_stream_strip() {
        let runtime = EncoderRuntime::with_modes(vec!["cpu".into()]);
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
        runtime.state.lock().activity_until = Some(Instant::now() - Duration::from_secs(1));
        runtime.paint_activity(&mut frame);
        assert_eq!(frame.data, original);
    }
    #[test]
    fn activity_respects_channel_order_and_rejects_truncated_pixels() {
        let rgba = EncoderRuntime::with_modes(vec!["cpu".into()]);
        let bgra = EncoderRuntime::with_modes(vec!["cpu".into()]);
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
        let runtime = EncoderRuntime::with_modes(vec!["cpu".into(), "gpu".into()]);
        runtime.commit_mode("cpu", 1920, 1080, 60, 12000, false);
        assert!(runtime.request("shell").is_err());
        runtime.request("gpu").unwrap();
        let old = runtime.pending().unwrap().0;
        runtime.request("cpu").unwrap();
        let new = runtime.pending().unwrap().0;
        assert!(!runtime.acknowledge(old));
        assert!(runtime.acknowledge(new));
        assert_eq!(runtime.snapshot().mode, "cpu");
    }
    #[test]
    fn failure_preserves_config_and_counters_and_reports_reason() {
        let runtime = EncoderRuntime::with_modes(vec!["cpu".into(), "gpu".into()]);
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
        let runtime = EncoderRuntime::with_modes(vec!["cpu".into(), "gpu".into()]);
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
