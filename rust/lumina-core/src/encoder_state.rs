//! Encoder reports describe a committed backend, never an uncompleted request.
use crate::companion::StreamPerformanceSnapshot;
use std::sync::Mutex;
use std::time::Instant;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EncoderMode {
    Cpu,
    Gpu,
}
impl EncoderMode {
    pub fn parse(value: &str) -> Option<Self> {
        match value {
            "cpu" => Some(Self::Cpu),
            "gpu" => Some(Self::Gpu),
            _ => None,
        }
    }
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Cpu => "cpu",
            Self::Gpu => "gpu",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct EncoderConfig {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub bitrate_kbps: u32,
}

struct Running {
    mode: EncoderMode,
    config: EncoderConfig,
    generation: u64,
    origin: Instant,
    frames: u64,
    bytes: u64,
    encode_us: u64,
}
enum Phase {
    Initializing,
    Running(Running),
}
struct State {
    modes: Vec<EncoderMode>,
    phase: Phase,
    request_id: u64,
    pending: Option<(u64, EncoderMode)>,
    error: Option<String>,
}
pub struct EncoderState(Mutex<State>);
impl EncoderState {
    pub fn new(modes: Vec<EncoderMode>) -> Self {
        Self(Mutex::new(State {
            modes,
            phase: Phase::Initializing,
            request_id: 0,
            pending: None,
            error: None,
        }))
    }
    pub fn request(&self, mode: &str) -> Result<(), String> {
        let mode = EncoderMode::parse(mode).ok_or("invalid encoder mode")?;
        let mut state = self
            .0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if !state.modes.contains(&mode) {
            return Err(format!(
                "{} encoder is unavailable on this host",
                mode.as_str()
            ));
        }
        let id = state
            .request_id
            .checked_add(1)
            .ok_or("encoder request sequence exhausted")?;
        state.request_id = id;
        state.pending = Some((id, mode));
        state.error = None;
        Ok(())
    }
    pub fn pending(&self) -> Option<(u64, EncoderMode)> {
        self.0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .pending
    }
    pub fn acknowledge(&self, id: u64) -> bool {
        let mut state = self
            .0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if state.pending.is_some_and(|request| request.0 == id) {
            state.pending = None;
            true
        } else {
            false
        }
    }
    pub fn fail(&self, id: u64, reason: String) {
        let mut state = self
            .0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if state.pending.is_some_and(|request| request.0 == id) {
            state.pending = None;
            state.error = Some(reason.chars().take(512).collect());
        }
    }
    pub fn commit(&self, mode: EncoderMode, config: EncoderConfig, force_generation: bool) -> bool {
        if config.width == 0 || config.height == 0 || config.fps == 0 || config.bitrate_kbps == 0 {
            return false;
        }
        let mut state = self
            .0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let generation = match &state.phase {
            Phase::Running(current) => {
                if !force_generation && current.mode == mode && current.config == config {
                    return true;
                }
                let Some(next) = current.generation.checked_add(1) else {
                    return false;
                };
                next
            }
            Phase::Initializing => 1,
        };
        state.phase = Phase::Running(Running {
            mode,
            config,
            generation,
            origin: Instant::now(),
            frames: 0,
            bytes: 0,
            encode_us: 0,
        });
        true
    }
    pub fn record(&self, frames: u64, bytes: u64, encode_us: u64) {
        let mut state = self
            .0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Phase::Running(current) = &mut state.phase {
            current.frames = current.frames.saturating_add(frames);
            current.bytes = current.bytes.saturating_add(bytes);
            current.encode_us = current.encode_us.saturating_add(encode_us);
        }
    }
    pub fn snapshot(&self) -> StreamPerformanceSnapshot {
        let state = self
            .0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let mut report = StreamPerformanceSnapshot {
            modes: state
                .modes
                .iter()
                .map(|mode| mode.as_str().to_owned())
                .collect(),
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
            error: state.error.clone(),
        };
        if let Phase::Running(current) = &state.phase {
            report.mode = current.mode.as_str().into();
            report.generation = current.generation;
            report.width = current.config.width;
            report.height = current.config.height;
            report.fps = current.config.fps;
            report.bitrate_kbps = current.config.bitrate_kbps;
            report.elapsed_us = current.origin.elapsed().as_micros().min(u64::MAX as u128) as u64;
            report.encoded_frames = current.frames;
            report.encoded_bytes = current.bytes;
            report.encode_time_us = current.encode_us;
        }
        report
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn config() -> EncoderConfig {
        EncoderConfig {
            width: 1920,
            height: 1080,
            fps: 60,
            bitrate_kbps: 12000,
        }
    }
    #[test]
    fn initialization_cannot_report_running_counters_or_invalid_geometry() {
        let state = EncoderState::new(vec![EncoderMode::Cpu]);
        state.record(1, 20, 3);
        assert_eq!(
            (
                state.snapshot().mode.as_str(),
                state.snapshot().encoded_frames
            ),
            ("initializing", 0)
        );
        assert!(!state.commit(
            EncoderMode::Cpu,
            EncoderConfig {
                width: 0,
                ..config()
            },
            false
        ));
        assert_eq!(state.snapshot().generation, 0);
    }
    #[test]
    fn superseded_failures_and_acknowledgements_preserve_the_new_request_and_running_encoder() {
        let state = EncoderState::new(vec![EncoderMode::Cpu, EncoderMode::Gpu]);
        assert!(state.commit(EncoderMode::Cpu, config(), false));
        state.record(2, 400, 1000);
        state.request("gpu").unwrap();
        let old = state.pending().unwrap().0;
        state.request("cpu").unwrap();
        let new = state.pending().unwrap().0;
        state.fail(old, "stale GPU failure".into());
        assert!(!state.acknowledge(old));
        assert_eq!(state.pending(), Some((new, EncoderMode::Cpu)));
        assert_eq!(state.snapshot().encoded_bytes, 400);
        assert!(state.snapshot().error.is_none());
        state.fail(new, "failed".into());
        assert_eq!(state.snapshot().mode, "cpu");
        assert_eq!(state.snapshot().generation, 1);
        assert_eq!(state.snapshot().encoded_bytes, 400);
    }
    #[test]
    fn request_id_exhaustion_cannot_reuse_an_outstanding_token() {
        let state = EncoderState::new(vec![EncoderMode::Cpu, EncoderMode::Gpu]);
        state
            .0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .request_id = u64::MAX - 1;
        state.request("cpu").unwrap();
        let pending = state.pending();
        assert!(state.request("gpu").is_err());
        assert_eq!(state.pending(), pending);
    }
    #[test]
    fn only_committed_changes_reset_measurement() {
        let state = EncoderState::new(vec![EncoderMode::Cpu, EncoderMode::Gpu]);
        state.commit(EncoderMode::Cpu, config(), false);
        state.record(2, 400, 1000);
        state.request("gpu").unwrap();
        assert_eq!(state.snapshot().mode, "cpu");
        state.acknowledge(state.pending().unwrap().0);
        assert_eq!(state.snapshot().mode, "cpu");
        state.commit(EncoderMode::Cpu, config(), false);
        assert_eq!(state.snapshot().encoded_bytes, 400);
        state.commit(EncoderMode::Gpu, config(), true);
        assert_eq!(
            (state.snapshot().generation, state.snapshot().encoded_bytes),
            (2, 0)
        );
    }
}
