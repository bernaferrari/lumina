use std::sync::mpsc::{sync_channel, Receiver, SyncSender};
use std::thread;

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::SampleFormat;
use lumina_encode::AudioDecoder;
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
    let sample_rate = config.sample_rate().0;
    let channels = config.channels();
    let mut decoder: Option<AudioDecoder> = None;
    let mut decoder_rate = 0u32;
    let mut decoder_channels = 0u8;
    let (pcm_tx, pcm_rx) = sync_channel::<Vec<i16>>(4);

    let stream = match sample_format {
        SampleFormat::F32 => device.build_output_stream(
            &config.config(),
            move |output: &mut [f32], _| {
                let Ok(pcm) = pcm_rx.try_recv() else {
                    for sample in output.iter_mut() {
                        *sample = 0.0;
                    }
                    return;
                };
                let ch = usize::from(channels.max(1));
                for (index, slot) in output.iter_mut().enumerate() {
                    let pcm_index = index % ch.min(pcm.len());
                    let value = pcm.get(pcm_index).copied().unwrap_or(0);
                    *slot = f32::from(value) / f32::from(i16::MAX);
                }
            },
            |error| warn!("viewer audio output error: {error}"),
            None,
        )?,
        SampleFormat::I16 => device.build_output_stream(
            &config.config(),
            move |output: &mut [i16], _| {
                let Ok(pcm) = pcm_rx.try_recv() else {
                    for sample in output.iter_mut() {
                        *sample = 0;
                    }
                    return;
                };
                let ch = usize::from(channels.max(1));
                for (index, slot) in output.iter_mut().enumerate() {
                    let pcm_index = index % ch.min(pcm.len());
                    *slot = pcm.get(pcm_index).copied().unwrap_or(0);
                }
            },
            |error| warn!("viewer audio output error: {error}"),
            None,
        )?,
        other => anyhow::bail!("unsupported playback format: {other:?}"),
    };
    stream.play()?;

    while let Ok((rate, ch, payload)) = rx.recv() {
        if decoder.is_none() || decoder_rate != rate || decoder_channels != ch {
            decoder = AudioDecoder::new(rate, ch).ok();
            decoder_rate = rate;
            decoder_channels = ch;
        }
        let Some(dec) = decoder.as_mut() else {
            continue;
        };
        if let Ok(pcm) = dec.decode(&payload) {
            if !pcm.is_empty() {
                let _ = pcm_tx.try_send(pcm);
            }
        } else if payload.len() >= 2 && payload.len() % 2 == 0 {
            let mut pcm = Vec::with_capacity(payload.len() / 2);
            for chunk in payload.chunks_exact(2) {
                pcm.push(i16::from_le_bytes([chunk[0], chunk[1]]));
            }
            let _ = pcm_tx.try_send(pcm);
        }
        let _ = sample_rate;
    }
    Ok(())
}