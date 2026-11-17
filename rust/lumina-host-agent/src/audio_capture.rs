use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::thread;
use std::time::Duration;
#[cfg(not(target_os = "linux"))]
use std::time::Instant;

#[cfg(not(target_os = "linux"))]
use cpal::SampleFormat;
#[cfg(target_os = "windows")]
use cpal::traits::HostTrait;
#[cfg(not(target_os = "linux"))]
use cpal::traits::{DeviceTrait, StreamTrait};
#[cfg(not(target_os = "linux"))]
use lumina_capture::audio::pcm::{TARGET_CHANNELS, TARGET_SAMPLE_RATE, resample_to_stereo_48k};
#[cfg(not(target_os = "linux"))]
use lumina_encode::AudioEncoder;
use lumina_encode::EncodedAudioFrame;
use tokio::sync::broadcast;
#[cfg(not(target_os = "linux"))]
use tracing::info;
use tracing::warn;
#[cfg(any(target_os = "linux", all(test, unix)))]
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
mod linux_monitor;

pub fn spawn_audio_capture(
    sender: broadcast::Sender<EncodedAudioFrame>,
    _video: Arc<AtomicUsize>,
) -> Arc<AtomicBool> {
    let enabled = Arc::new(AtomicBool::new(true));

    #[cfg(target_os = "linux")]
    {
        let enabled_flag = enabled.clone();
        thread::spawn(move || {
            let mut last_error = None;
            while enabled_flag.load(Ordering::Acquire) {
                if sender.receiver_count() == 0 || _video.load(Ordering::Acquire) == 0 {
                    thread::sleep(Duration::from_millis(100));
                    continue;
                }
                match linux_monitor::run(&sender, &enabled_flag, &_video) {
                    Ok(()) => last_error = None,
                    Err(error) => {
                        if !enabled_flag.load(Ordering::Acquire) {
                            break;
                        }
                        let message = error.to_string();
                        if last_error.as_ref() != Some(&message) {
                            warn!("system speaker audio unavailable: {message}; retrying");
                            last_error = Some(message);
                        }
                        for _ in 0..10 {
                            if !enabled_flag.load(Ordering::Acquire) {
                                break;
                            }
                            thread::sleep(Duration::from_millis(100));
                        }
                    }
                }
            }
        });
    }
    #[cfg(not(target_os = "linux"))]
    {
        #[cfg(all(target_os = "macos", feature = "macos-hw"))]
        {
            let sender_clone = sender.clone();
            let enabled_flag = enabled.clone();
            let mut encoder = match AudioEncoder::new(TARGET_SAMPLE_RATE, TARGET_CHANNELS) {
                Ok(encoder) => encoder,
                Err(error) => {
                    warn!("audio encoder init failed: {error}");
                    return enabled;
                }
            };
            let mut pcm_buffer: Vec<i16> = Vec::new();
            let mut started = Instant::now();
            let frame_samples = usize::from(TARGET_CHANNELS.max(1)) * 960;
            if lumina_capture::audio::sck::spawn_system_audio_capture(
                Box::new(move |chunk| {
                    pcm_buffer.extend_from_slice(chunk);
                    flush_pcm(
                        &mut pcm_buffer,
                        frame_samples,
                        TARGET_SAMPLE_RATE,
                        TARGET_CHANNELS,
                        &mut encoder,
                        &sender_clone,
                        &mut started,
                    );
                }),
                enabled_flag.clone(),
            ) {
                return enabled;
            }
            warn!("system audio capture unavailable; microphone fallback disabled");
        }

        let enabled_flag = enabled.clone();
        thread::spawn(move || {
            if let Err(error) = run_capture_loop(sender, enabled_flag) {
                warn!("audio capture ended: {error}");
            }
        });
    }

    enabled
}

#[cfg(not(target_os = "linux"))]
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
                    &sender,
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
                    &sender,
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

#[cfg(not(target_os = "linux"))]
fn flush_pcm(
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

#[cfg(not(target_os = "linux"))]
fn select_capture_device(host: &cpal::Host) -> Option<cpal::Device> {
    #[cfg(target_os = "windows")]
    {
        return host.default_output_device();
    }
    #[cfg(not(target_os = "windows"))]
    {
        let _ = host;
        None
    }
}

#[cfg(not(target_os = "linux"))]
fn preferred_stream_config(device: &cpal::Device) -> Option<cpal::SupportedStreamConfig> {
    #[cfg(any(target_os = "windows", target_os = "linux"))]
    {
        if let Ok(config) = device.default_output_config() {
            return Some(config);
        }
    }
    device.default_input_config().ok()
}

#[cfg(not(target_os = "linux"))]
fn append_samples_f32(data: &[f32], channels: u8, out: &mut Vec<i16>) {
    let channel_count = usize::from(channels.max(1));
    for frame in data.chunks(channel_count) {
        for sample in frame {
            let scaled = (*sample * i16::MAX as f32).clamp(i16::MIN as f32, i16::MAX as f32);
            out.push(scaled as i16);
        }
    }
}

#[cfg(test)]
mod tests {
    use lumina_capture::audio::pcm::{TARGET_SAMPLE_RATE, resample_to_stereo_48k};
    #[test]
    fn resample_to_stereo_48k_duplicates_mono() {
        let mono = vec![100i16, -100, 200];
        let stereo = resample_to_stereo_48k(&mono, TARGET_SAMPLE_RATE, 1);
        assert_eq!(stereo, vec![100, 100, -100, -100, 200, 200]);
    }
}
