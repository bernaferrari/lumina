use lumina_core::error::{LuminaError, Result};
use opus::{Application, Bitrate, Channels, Decoder as OpusDecoder, Encoder as OpusEncoder};

#[derive(Debug, Clone)]
pub struct EncodedAudioFrame {
    pub data: Vec<u8>,
    pub timestamp_us: u64,
    pub sample_rate: u32,
    pub channels: u8,
}

fn opus_format(sample_rate: u32, channels: u8) -> Result<(u32, Channels)> {
    let opus_rate = match sample_rate {
        8_000 | 12_000 | 16_000 | 24_000 | 48_000 => sample_rate,
        _ => {
            return Err(LuminaError::Codec(format!(
                "unsupported opus sample rate: {sample_rate}"
            )));
        }
    };
    let opus_channels = match channels {
        1 => Channels::Mono,
        2 => Channels::Stereo,
        _ => {
            return Err(LuminaError::Codec(format!(
                "unsupported opus channel count: {channels}"
            )));
        }
    };
    Ok((opus_rate, opus_channels))
}

pub struct AudioEncoder {
    encoder: OpusEncoder,
    pending: Vec<i16>,
    pending_timestamp_us: Option<u64>,
    sample_rate: u32,
    channels: u8,
}

impl AudioEncoder {
    pub fn new(sample_rate: u32, channels: u8) -> Result<Self> {
        let (opus_rate, opus_channels) = opus_format(sample_rate, channels)?;
        let mut encoder = OpusEncoder::new(opus_rate, opus_channels, Application::LowDelay)
            .map_err(|error| LuminaError::Codec(format!("opus encoder init failed: {error}")))?;
        encoder
            .set_bitrate(Bitrate::Bits(64_000))
            .map_err(|error| LuminaError::Codec(format!("opus bitrate failed: {error}")))?;

        Ok(Self {
            encoder,
            pending: Vec::new(),
            pending_timestamp_us: None,
            sample_rate: opus_rate,
            channels,
        })
    }

    pub fn encode(&mut self, pcm: &[i16], timestamp_us: u64) -> Result<EncodedAudioFrame> {
        if pcm.is_empty() {
            return Ok(EncodedAudioFrame {
                data: Vec::new(),
                timestamp_us,
                sample_rate: self.sample_rate,
                channels: self.channels,
            });
        }

        let mut output = vec![0u8; 4_000];
        let encoded_len = self
            .encoder
            .encode(pcm, &mut output)
            .map_err(|error| LuminaError::Codec(format!("opus encode failed: {error}")))?;
        output.truncate(encoded_len);

        Ok(EncodedAudioFrame {
            data: output,
            timestamp_us,
            sample_rate: self.sample_rate,
            channels: self.channels,
        })
    }

    pub fn encode_chunked(
        &mut self,
        pcm: &[i16],
        timestamp_us: u64,
    ) -> Result<Vec<EncodedAudioFrame>> {
        if pcm.is_empty() {
            return Ok(Vec::new());
        }

        let samples_per_channel = self.sample_rate as usize / 50;
        let channels = usize::from(self.channels);
        let frame_samples = samples_per_channel * channels;
        let start = self.pending_timestamp_us.take().unwrap_or(timestamp_us);
        self.pending.extend_from_slice(pcm);
        let complete = self.pending.len() / frame_samples * frame_samples;
        let pcm: Vec<i16> = self.pending.drain(..complete).collect();
        let mut frames = Vec::new();
        let mut offset = 0usize;
        let mut frame_index = 0u64;

        while offset < pcm.len() {
            let end = (offset + frame_samples).min(pcm.len());
            let chunk = &pcm[offset..end];
            if chunk.len() >= channels {
                let frame_ts = start.saturating_add(frame_index * 20_000);
                frames.push(self.encode(chunk, frame_ts)?);
                frame_index += 1;
            }
            offset = end;
        }
        self.pending_timestamp_us = if self.pending.is_empty() {
            None
        } else {
            Some(start.saturating_add(frame_index * 20_000))
        };

        Ok(frames)
    }
}

pub struct AudioDecoder {
    decoder: OpusDecoder,
    sample_rate: u32,
    channels: u8,
}

impl AudioDecoder {
    pub fn new(sample_rate: u32, channels: u8) -> Result<Self> {
        let (opus_rate, opus_channels) = opus_format(sample_rate, channels)?;
        let decoder = OpusDecoder::new(opus_rate, opus_channels)
            .map_err(|error| LuminaError::Codec(format!("opus decoder init failed: {error}")))?;
        Ok(Self {
            decoder,
            sample_rate: opus_rate,
            channels,
        })
    }

    pub fn decode(&mut self, encoded: &[u8]) -> Result<Vec<i16>> {
        if encoded.is_empty() {
            return Ok(Vec::new());
        }
        let max_samples = (self.sample_rate as usize / 1000) * 120 * usize::from(self.channels);
        let mut pcm = vec![0i16; max_samples];
        let decoded = self
            .decoder
            .decode(encoded, &mut pcm, false)
            .map_err(|error| LuminaError::Codec(format!("opus decode failed: {error}")))?;
        // libopus reports samples per channel; the buffer is interleaved.
        pcm.truncate(decoded * usize::from(self.channels));
        Ok(pcm)
    }

    pub fn sample_rate(&self) -> u32 {
        self.sample_rate
    }

    pub fn channels(&self) -> u8 {
        self.channels
    }
}

pub fn pcm_i16_to_le_bytes(pcm: &[i16]) -> Vec<u8> {
    let mut out = Vec::with_capacity(pcm.len() * 2);
    for sample in pcm {
        out.extend_from_slice(&sample.to_le_bytes());
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn chunked_audio_retains_resampled_tails() {
        let mut encoder = AudioEncoder::new(48_000, 2).unwrap();
        let pcm = vec![0; 1044 * 2];
        let mut count = 0;
        for _ in 0..81 {
            count += encoder.encode_chunked(&pcm, 0).unwrap().len();
        }
        assert_eq!(count, 81 * 1044 / 960);
        assert_eq!(encoder.pending.len(), (81 * 1044 % 960) * 2);
    }

    #[test]
    fn opus_roundtrip_preserves_full_stereo_frame() {
        let mut encoder = AudioEncoder::new(48_000, 2).unwrap();
        let mut decoder = AudioDecoder::new(48_000, 2).unwrap();
        let pcm: Vec<i16> = (0..960)
            .flat_map(|i| {
                let value =
                    ((i as f64 * 440.0 * std::f64::consts::TAU / 48_000.0).sin() * 2000.0) as i16;
                [value, -value]
            })
            .collect();
        let encoded = encoder.encode(&pcm, 123).unwrap();
        let decoded = decoder.decode(&encoded.data).unwrap();
        assert_eq!(decoded.len(), pcm.len(), "Opus returns samples per channel");
        assert!(decoded[960..].iter().any(|sample| sample.abs() > 100));
    }

    #[test]
    fn low_rate_encoder_uses_exact_twenty_millisecond_chunks() {
        let mut encoder = AudioEncoder::new(8_000, 1).unwrap();
        let frames = encoder.encode_chunked(&vec![0i16; 160], 7).unwrap();
        assert_eq!(frames.len(), 1);
        assert_eq!(frames[0].sample_rate, 8_000);
        assert_eq!(frames[0].channels, 1);
        assert_eq!(frames[0].timestamp_us, 7);
        assert!(!frames[0].data.is_empty());
    }

    #[test]
    fn unsupported_rate_and_channels_are_rejected() {
        for rate in [0, 44_100, 96_000] {
            assert!(AudioEncoder::new(rate, 2).is_err());
            assert!(AudioDecoder::new(rate, 2).is_err());
        }
        for channels in [0, 3, 255] {
            assert!(AudioEncoder::new(48_000, channels).is_err());
            assert!(AudioDecoder::new(48_000, channels).is_err());
        }
    }

    #[test]
    fn valid_stereo_rate_is_accepted_without_normalization() {
        let encoder = AudioEncoder::new(48_000, 2).unwrap();
        assert_eq!(encoder.sample_rate, 48_000);
        assert_eq!(encoder.channels, 2);
        let decoder = AudioDecoder::new(48_000, 2).unwrap();
        assert_eq!(decoder.sample_rate(), 48_000);
        assert_eq!(decoder.channels(), 2);
    }

    #[test]
    fn chunked_timestamps_retain_tail_start_and_resume_new_chunks() {
        let mut encoder = AudioEncoder::new(48_000, 2).unwrap();
        let ten_ms = vec![0i16; 480 * 2];
        assert!(encoder.encode_chunked(&ten_ms, 1_000).unwrap().is_empty());
        let frames = encoder.encode_chunked(&ten_ms, 11_000).unwrap();
        assert_eq!(frames.len(), 1);
        assert_eq!(frames[0].timestamp_us, 1_000);

        let full = vec![0i16; 960 * 2];
        let frames = encoder.encode_chunked(&full, 50_000).unwrap();
        assert_eq!(frames.len(), 1);
        assert_eq!(frames[0].timestamp_us, 50_000);
    }

    #[test]
    fn packets_spanning_a_tail_are_twenty_milliseconds_apart() {
        let mut encoder = AudioEncoder::new(48_000, 2).unwrap();
        let thirty_ms = vec![0i16; 1_440 * 2];
        let frames = encoder.encode_chunked(&thirty_ms, 10_000).unwrap();
        assert_eq!(frames.len(), 1);
        assert_eq!(frames[0].timestamp_us, 10_000);
        let ten_ms = vec![0i16; 480 * 2];
        let frames = encoder.encode_chunked(&ten_ms, 99_000).unwrap();
        assert_eq!(frames.len(), 1);
        assert_eq!(frames[0].timestamp_us, 30_000);
    }
}
