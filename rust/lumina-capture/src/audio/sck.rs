//! macOS system audio capture via ScreenCaptureKit (feature `sck-audio`).

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use screencapturekit::cm::{AudioBuffer, AudioBufferList};
use screencapturekit::prelude::*;
use tracing::{info, warn};

use super::pcm::{resample_to_stereo_48k, TARGET_CHANNELS, TARGET_SAMPLE_RATE};

pub type PcmCallback = Box<dyn FnMut(&[i16]) + Send>;

struct CaptureState {
    callback: PcmCallback,
    enabled: Arc<AtomicBool>,
}

struct SckAudioHandler {
    state: Arc<Mutex<CaptureState>>,
}

impl SCStreamOutputTrait for SckAudioHandler {
    fn did_output_sample_buffer(&self, sample: CMSampleBuffer, of_type: SCStreamOutputType) {
        if of_type != SCStreamOutputType::Audio {
            return;
        }

        let Some(format) = sample.format_description() else {
            return;
        };
        let Ok(audio_list) = sample.audio_buffer_list() else {
            return;
        };

        let sample_rate = format
            .audio_sample_rate()
            .map(|rate| rate.round() as u32)
            .unwrap_or(TARGET_SAMPLE_RATE);
        let channels = format
            .audio_channel_count()
            .map(|count| u8::try_from(count).unwrap_or(TARGET_CHANNELS))
            .unwrap_or(TARGET_CHANNELS);
        let is_float = format.audio_is_float();
        let is_big_endian = format.audio_is_big_endian();
        let bits_per_channel = format.audio_bits_per_channel().unwrap_or(32);

        let pcm = audio_buffer_list_to_i16(
            &audio_list,
            channels,
            is_float,
            is_big_endian,
            bits_per_channel,
        );
        if pcm.is_empty() {
            return;
        }

        let mut state = match self.state.lock() {
            Ok(state) => state,
            Err(_) => return,
        };
        if !state.enabled.load(Ordering::Relaxed) {
            return;
        }

        let stereo = resample_to_stereo_48k(&pcm, sample_rate, channels);
        if !stereo.is_empty() {
            (state.callback)(&stereo);
        }
    }
}

/// Spawn ScreenCaptureKit loopback audio capture. Returns `true` when SCK audio started.
pub fn spawn_system_audio_capture(on_pcm: PcmCallback, enabled: Arc<AtomicBool>) -> bool {
    match try_spawn(on_pcm, enabled) {
        Ok(()) => true,
        Err(error) => {
            warn!("ScreenCaptureKit system audio unavailable: {error}");
            false
        }
    }
}

fn try_spawn(on_pcm: PcmCallback, enabled: Arc<AtomicBool>) -> anyhow::Result<()> {
    let content = SCShareableContent::get()
        .map_err(|error| anyhow::anyhow!("SCK shareable content: {error}"))?;
    let display = content
        .displays()
        .into_iter()
        .next()
        .ok_or_else(|| anyhow::anyhow!("no display available for SCK audio capture"))?;

    let filter = SCContentFilter::create()
        .with_display(&display)
        .with_excluding_windows(&[])
        .build()
        .map_err(|error| anyhow::anyhow!("SCK audio content filter: {error}"))?;

    let stream_config = SCStreamConfiguration::new()
        .with_width(2)
        .with_height(2)
        .with_captures_audio(true)
        .with_sample_rate(i32::try_from(TARGET_SAMPLE_RATE).unwrap_or(48_000))
        .with_channel_count(i32::from(TARGET_CHANNELS));

    let state = Arc::new(Mutex::new(CaptureState {
        callback: Box::new(on_pcm),
        enabled: enabled.clone(),
    }));
    let handler = SckAudioHandler {
        state: state.clone(),
    };

    let mut stream = SCStream::new(&filter, &stream_config)
        .map_err(|error| anyhow::anyhow!("SCK audio stream: {error}"))?;
    stream
        .add_output_handler(handler, SCStreamOutputType::Audio)
        .map_err(|error| anyhow::anyhow!("SCK audio output: {error}"))?;
    stream
        .start_capture()
        .map_err(|error| anyhow::anyhow!("SCK audio start_capture: {error}"))?;

    thread::spawn(move || {
        info!(
            "ScreenCaptureKit system audio capture started ({} Hz, {} ch)",
            TARGET_SAMPLE_RATE, TARGET_CHANNELS
        );
        loop {
            if !enabled.load(Ordering::Relaxed) {
                break;
            }
            thread::sleep(Duration::from_millis(250));
        }
        drop(stream);
        info!("ScreenCaptureKit system audio capture stopped");
    });

    Ok(())
}

fn audio_buffer_list_to_i16(
    list: &AudioBufferList,
    channels: u8,
    is_float: bool,
    is_big_endian: bool,
    bits_per_channel: u32,
) -> Vec<i16> {
    let channel_count = usize::from(channels.max(1));
    if list.num_buffers() == 0 {
        return Vec::new();
    }

    if list.num_buffers() == 1 {
        let data = list.get(0).map(AudioBuffer::data).unwrap_or(&[]);
        return bytes_to_i16_interleaved(
            data,
            channel_count,
            is_float,
            is_big_endian,
            bits_per_channel,
        );
    }

    let mut planar: Vec<Vec<i16>> = Vec::with_capacity(list.num_buffers());
    let mut max_frames = 0usize;
    for buffer in list.iter() {
        let samples = bytes_to_i16_mono(buffer.data(), is_float, is_big_endian, bits_per_channel);
        max_frames = max_frames.max(samples.len());
        planar.push(samples);
    }

    let mut interleaved = Vec::with_capacity(max_frames * channel_count);
    for frame in 0..max_frames {
        for channel in &planar {
            interleaved.push(channel.get(frame).copied().unwrap_or(0));
        }
        if planar.len() < channel_count {
            interleaved.extend(std::iter::repeat_n(0, channel_count - planar.len()));
        }
    }
    interleaved
}

fn bytes_to_i16_interleaved(
    data: &[u8],
    _channels: usize,
    is_float: bool,
    is_big_endian: bool,
    bits_per_channel: u32,
) -> Vec<i16> {
    if is_float && bits_per_channel == 32 {
        return data
            .chunks_exact(4)
            .map(|chunk| {
                let bytes: [u8; 4] = chunk.try_into().expect("4-byte chunk");
                let value = if is_big_endian {
                    f32::from_be_bytes(bytes)
                } else {
                    f32::from_le_bytes(bytes)
                };
                float_to_i16(value)
            })
            .collect();
    }

    if bits_per_channel == 16 {
        return data
            .chunks_exact(2)
            .map(|chunk| {
                let bytes: [u8; 2] = chunk.try_into().expect("2-byte chunk");
                if is_big_endian {
                    i16::from_be_bytes(bytes)
                } else {
                    i16::from_le_bytes(bytes)
                }
            })
            .collect();
    }

    if is_float && bits_per_channel == 64 {
        return data
            .chunks_exact(8)
            .map(|chunk| {
                let bytes: [u8; 8] = chunk.try_into().expect("8-byte chunk");
                let value = if is_big_endian {
                    f64::from_be_bytes(bytes)
                } else {
                    f64::from_le_bytes(bytes)
                };
                float_to_i16(value as f32)
            })
            .collect();
    }

    Vec::new()
}

fn bytes_to_i16_mono(
    data: &[u8],
    is_float: bool,
    is_big_endian: bool,
    bits_per_channel: u32,
) -> Vec<i16> {
    bytes_to_i16_interleaved(data, 1, is_float, is_big_endian, bits_per_channel)
}

fn float_to_i16(sample: f32) -> i16 {
    (sample.clamp(-1.0, 1.0) * f32::from(i16::MAX)).round() as i16
}
