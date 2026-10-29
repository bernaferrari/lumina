use lumina_core::error::{LuminaError, Result};
use opus::{Application, Bitrate, Channels, Decoder as OpusDecoder, Encoder as OpusEncoder};

const FRAME_SAMPLES: usize = 960; // 20 ms @ 48 kHz

#[derive(Debug, Clone)]
pub struct EncodedAudioFrame {
    pub data: Vec<u8>,
    pub timestamp_us: u64,
    pub sample_rate: u32,
    pub channels: u8,
}

pub struct AudioEncoder {
    encoder: OpusEncoder,
    pending: Vec<i16>,
    sample_rate: u32,
    channels: u8,
}

impl AudioEncoder {
    pub fn new(sample_rate: u32, channels: u8) -> Result<Self> {
        let opus_rate = match sample_rate {
            8_000 | 12_000 | 16_000 | 24_000 | 48_000 => sample_rate,
            _ => 48_000,
        };
        let opus_channels = if channels >= 2 {
            Channels::Stereo
        } else {
            Channels::Mono
        };
        let mut encoder = OpusEncoder::new(opus_rate, opus_channels, Application::LowDelay)
            .map_err(|error| LuminaError::Codec(format!("opus encoder init failed: {error}")))?;
        encoder
            .set_bitrate(Bitrate::Bits(64_000))
            .map_err(|error| LuminaError::Codec(format!("opus bitrate failed: {error}")))?;

        Ok(Self {
            encoder,
            pending: Vec::new(),
            sample_rate,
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

        let channels = usize::from(self.channels.max(1));
        let frame_samples = FRAME_SAMPLES * channels;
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
                let frame_ts = timestamp_us.saturating_add(frame_index * 20_000);
                frames.push(self.encode(chunk, frame_ts)?);
                frame_index += 1;
            }
            offset = end;
        }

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
        let opus_rate = match sample_rate {
            8_000 | 12_000 | 16_000 | 24_000 | 48_000 => sample_rate,
            _ => 48_000,
        };
        let opus_channels = if channels >= 2 {
            Channels::Stereo
        } else {
            Channels::Mono
        };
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
        let mut pcm = vec![0i16; FRAME_SAMPLES * usize::from(self.channels.max(1)) * 4];
        let decoded = self
            .decoder
            .decode(encoded, &mut pcm, false)
            .map_err(|error| LuminaError::Codec(format!("opus decode failed: {error}")))?;
        // libopus reports samples per channel; the buffer is interleaved.
        pcm.truncate(decoded * usize::from(self.channels.max(1)));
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
        for _ in 0..80 {
            count += encoder.encode_chunked(&pcm, 0).unwrap().len();
        }
        assert_eq!(count, 80 * 1044 / 960);
        assert_eq!(encoder.pending.len(), (80 * 1044 % 960) * 2);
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
}
