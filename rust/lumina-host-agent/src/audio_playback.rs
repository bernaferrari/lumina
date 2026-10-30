#[path = "audio_playback_pcm.rs"]
mod pcm;

use std::sync::mpsc::{Receiver, SyncSender, sync_channel};
use std::thread;

use cpal::SampleFormat;
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use tracing::warn;

pub fn spawn_viewer_audio_playback() -> SyncSender<(u32, u8, Vec<u8>)> {
    let (tx, rx) = sync_channel::<(u32, u8, Vec<u8>)>(8);
    thread::spawn(move || {
        if let Err(error) = run_playback(rx) {
            warn!("viewer audio playback ended: {error}");
        }
    });
    tx
}

fn run_playback(rx: Receiver<(u32, u8, Vec<u8>)>) -> anyhow::Result<()> {
    let host = cpal::default_host();
    let device = host
        .default_output_device()
        .ok_or_else(|| anyhow::anyhow!("no output device"))?;
    let config = device.default_output_config()?;
    let sample_format = config.sample_format();
    let sample_rate = config.sample_rate();
    let channels = config.channels();
    let mut converter = pcm::PcmConverter::new(sample_rate, channels)
        .ok_or_else(|| anyhow::anyhow!("unsupported output sample rate or channel count"))?;
    let (pcm_tx, pcm_rx) = sync_channel::<Vec<i16>>(4);
    let mut playback = pcm::PcmOutput::default();

    let stream = match sample_format {
        SampleFormat::F32 => device.build_output_stream(
            config.config(),
            move |output: &mut [f32], _| {
                playback.fill_f32(output, || pcm_rx.try_recv().ok());
            },
            |error| warn!("viewer audio output error: {error}"),
            None,
        )?,
        SampleFormat::I16 => device.build_output_stream(
            config.config(),
            move |output: &mut [i16], _| {
                playback.fill_i16(output, || pcm_rx.try_recv().ok());
            },
            |error| warn!("viewer audio output error: {error}"),
            None,
        )?,
        other => anyhow::bail!("unsupported playback format: {other:?}"),
    };
    stream.play()?;

    while let Ok((rate, ch, payload)) = rx.recv() {
        if let Some(pcm) = converter.convert(rate, ch, &payload) {
            if !pcm.is_empty() {
                let _ = pcm_tx.try_send(pcm);
            }
        } else {
            warn!("invalid viewer PCM audio record");
        }
    }
    Ok(())
}
