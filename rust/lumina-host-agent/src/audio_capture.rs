use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::SampleFormat;
use lumina_encode::{AudioEncoder, EncodedAudioFrame};
use tokio::sync::broadcast;
use tracing::{info, warn};

pub(crate) const TARGET_SAMPLE_RATE: u32 = 48_000;
pub(crate) const TARGET_CHANNELS: u8 = 2;

pub fn spawn_audio_capture(sender: broadcast::Sender<EncodedAudioFrame>) -> Arc<AtomicBool> {
    let enabled = Arc::new(AtomicBool::new(true));

    #[cfg(target_os = "macos")]
    {
        if crate::sck_audio::spawn(sender.clone(), enabled.clone()) {
            return enabled;
        }
        info!("falling back to cpal audio capture");
    }

    let enabled_flag = enabled.clone();
    thread::spawn(move || {
        if let Err(error) = run_capture_loop(sender, enabled_flag) {
            warn!("audio capture ended: {error}");
        }
    });
    enabled
}

fn run_capture_loop(
    sender: broadcast::Sender<EncodedAudioFrame>,
    enabled: Arc<AtomicBool>,
) -> anyhow::Result<()> {
    let host = cpal::default_host();
    let device = select_capture_device(&host)
        .ok_or_else(|| anyhow::anyhow!("no audio capture device available"))?;
    let device_name = device
        .description()
        .map(|description| description.to_string())
        .unwrap_or_else(|_| "unknown".into());
    info!("audio capture using device: {device_name}");

    let supported = preferred_stream_config(&device)
        .ok_or_else(|| anyhow::anyhow!("audio config unavailable"))?;
    let sample_format = supported.sample_format();
    let sample_rate = supported.sample_rate();
    let channels = u8::try_from(supported.channels().min(2)).unwrap_or(TARGET_CHANNELS);
    let mut config = supported.config();
    config.channels = channels as u16;
    let mut encoder = AudioEncoder::new(TARGET_SAMPLE_RATE, TARGET_CHANNELS)?;
    let mut pcm_buffer: Vec<i16> = Vec::new();
    let mut started = Instant::now();
    let frame_samples = usize::from(channels.max(1)) * 960;

    let err_fn = |error| warn!("audio stream error: {error}");
    let sender_clone = sender.clone();
    let enabled_clone = enabled.clone();

    let stream = match sample_format {
        SampleFormat::F32 => device.build_input_stream(
            config,
            move |data: &[f32], _| {
                if !enabled_clone.load(Ordering::Relaxed) {
                    return;
                }
                append_samples_f32(data, channels, &mut pcm_buffer);
                flush_pcm(
                    &mut pcm_buffer,
                    frame_samples,
                    sample_rate,
                    channels,
                    &mut encoder,
                    &sender_clone,
                    &mut started,
                );
            },
            err_fn,
            None,
        )?,
        SampleFormat::I16 => device.build_input_stream(
            config,
            move |data: &[i16], _| {
                if !enabled_clone.load(Ordering::Relaxed) {
                    return;
                }
                pcm_buffer.extend_from_slice(data);
                flush_pcm(
                    &mut pcm_buffer,
                    frame_samples,
                    sample_rate,
                    channels,
                    &mut encoder,
                    &sender_clone,
                    &mut started,
                );
            },
            err_fn,
            None,
        )?,
        other => anyhow::bail!("unsupported audio sample format: {other:?}"),
    };

    stream.play()?;
    info!("host audio capture started ({sample_rate} Hz, {channels} ch)");
    loop {
        if !enabled.load(Ordering::Relaxed) {
            break;
        }
        thread::sleep(Duration::from_millis(250));
    }
    drop(stream);
    Ok(())
}

fn select_capture_device(host: &cpal::Host) -> Option<cpal::Device> {
    #[cfg(any(target_os = "windows", target_os = "linux"))]
    {
        if let Some(device) = select_loopback_device(host) {
            return Some(device);
        }
    }
    host.default_input_device()
}

#[cfg(any(target_os = "windows", target_os = "linux"))]
fn select_loopback_device(host: &cpal::Host) -> Option<cpal::Device> {
    #[cfg(target_os = "windows")]
    {
        if let Some(device) = host.default_output_device() {
            return Some(device);
        }
    }

    #[cfg(target_os = "linux")]
    {
        let devices: Vec<_> = host.devices().ok()?.collect();
        for device in &devices {
            let name = device
                .description()
                .map(|description| description.to_string())
                .unwrap_or_default()
                .to_lowercase();
            if name.contains("monitor")
                || name.contains("loopback")
                || name.contains(".monitor")
            {
                return Some(device.clone());
            }
        }
        for device in &devices {
            if device.default_output_config().is_ok() {
                return Some(device.clone());
            }
        }
        if let Some(device) = host.default_output_device() {
            return Some(device);
        }
    }

    None
}

fn preferred_stream_config(device: &cpal::Device) -> Option<cpal::SupportedStreamConfig> {
    #[cfg(any(target_os = "windows", target_os = "linux"))]
    {
        if let Ok(config) = device.default_output_config() {
            return Some(config);
        }
    }
    device.default_input_config().ok()
}

fn append_samples_f32(data: &[f32], channels: u8, out: &mut Vec<i16>) {
    let channel_count = usize::from(channels.max(1));
    for frame in data.chunks(channel_count) {
        for sample in frame {
            let scaled = (*sample * i16::MAX as f32).clamp(i16::MIN as f32, i16::MAX as f32);
            out.push(scaled as i16);
        }
    }
}

pub(crate) fn flush_pcm(
    pcm_buffer: &mut Vec<i16>,
    frame_samples: usize,
    sample_rate: u32,
    channels: u8,
    encoder: &mut AudioEncoder,
    sender: &broadcast::Sender<EncodedAudioFrame>,
    started: &mut Instant,
) {
    while pcm_buffer.len() >= frame_samples {
        let chunk: Vec<i16> = pcm_buffer.drain(..frame_samples).collect();
        let normalized = resample_to_stereo_48k(&chunk, sample_rate, channels);
        let timestamp_us = started.elapsed().as_micros().min(u64::MAX as u128) as u64;
        if let Ok(frames) = encoder.encode_chunked(&normalized, timestamp_us) {
            for frame in frames {
                let _ = sender.send(frame);
            }
        }
    }
}

pub(crate) fn resample_to_stereo_48k(input: &[i16], sample_rate: u32, channels: u8) -> Vec<i16> {
    let channel_count = usize::from(channels.max(1));
    if channel_count == 0 {
        return Vec::new();
    }
    let mut stereo = Vec::with_capacity(input.len() / channel_count * 2);
    for frame in input.chunks(channel_count) {
        let left = frame.first().copied().unwrap_or(0);
        let right = frame.get(1).copied().unwrap_or(left);
        stereo.push(left);
        stereo.push(right);
    }
    if sample_rate == TARGET_SAMPLE_RATE {
        return stereo;
    }
    let input_frames = stereo.len() / 2;
    if input_frames == 0 {
        return stereo;
    }
    let output_frames =
        ((input_frames as u64) * u64::from(TARGET_SAMPLE_RATE) / u64::from(sample_rate.max(1)))
            .max(1) as usize;
    let mut output = Vec::with_capacity(output_frames * 2);
    for out_frame in 0..output_frames {
        let src_frame = (out_frame * input_frames) / output_frames;
        let idx = src_frame * 2;
        output.push(stereo.get(idx).copied().unwrap_or(0));
        output.push(stereo.get(idx + 1).copied().unwrap_or(0));
    }
    output
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resample_to_stereo_48k_duplicates_mono() {
        let mono = vec![100i16, -100, 200];
        let stereo = resample_to_stereo_48k(&mono, TARGET_SAMPLE_RATE, 1);
        assert_eq!(stereo, vec![100, 100, -100, -100, 200, 200]);
    }
}