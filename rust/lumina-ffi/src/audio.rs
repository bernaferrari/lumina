#[cfg(feature = "audio-encode")]
use lumina_encode::{pcm_i16_to_le_bytes, AudioDecoder};
#[cfg(feature = "audio-encode")]
use parking_lot::Mutex;

pub(crate) const SUNSHINE_AUDIO_SAMPLE_RATE: u32 = 48_000;
pub(crate) const SUNSHINE_AUDIO_CHANNELS: u8 = 2;
#[cfg(feature = "audio-encode")]
const MAX_SUNSHINE_OPUS_PACKET_BYTES: usize = 2_048 - 12;
#[cfg(feature = "audio-encode")]
const MAX_SUNSHINE_PCM_BYTES: usize = 960 * 4 * (SUNSHINE_AUDIO_CHANNELS as usize) * 2;

#[cfg(feature = "audio-encode")]
struct DecoderState {
    decoder: AudioDecoder,
    sample_rate: u32,
    channels: u8,
}

#[cfg(feature = "audio-encode")]
static AUDIO_DECODER: Mutex<Option<DecoderState>> = Mutex::new(None);

#[cfg(feature = "audio-encode")]
pub fn decode_audio_payload(sample_rate: u32, channels: u8, encoded: &[u8]) -> Option<Vec<u8>> {
    if encoded.is_empty() {
        return None;
    }
    let mut guard = AUDIO_DECODER.lock();
    let needs_new = guard
        .as_ref()
        .map(|state| state.sample_rate != sample_rate || state.channels != channels)
        .unwrap_or(true);
    if needs_new {
        let decoder = AudioDecoder::new(sample_rate, channels).ok()?;
        *guard = Some(DecoderState {
            decoder,
            sample_rate,
            channels,
        });
    }
    let state = guard.as_mut()?;
    let pcm = state.decoder.decode(encoded).ok()?;
    if pcm.is_empty() {
        return None;
    }
    Some(pcm_i16_to_le_bytes(&pcm))
}

/// Decoder state for one Sunshine connection. Sunshine's RTP audio stream is
/// Opus at 48 kHz stereo; keeping this state on the connection prevents one
/// stream from resetting or interleaving another stream's codec history.
pub(crate) struct SunshineOpusDecoder {
    #[cfg(feature = "audio-encode")]
    decoder: AudioDecoder,
}

impl SunshineOpusDecoder {
    pub(crate) fn new() -> Option<Self> {
        #[cfg(feature = "audio-encode")]
        {
            return Some(Self {
                decoder: AudioDecoder::new(SUNSHINE_AUDIO_SAMPLE_RATE, SUNSHINE_AUDIO_CHANNELS)
                    .ok()?,
            });
        }
        #[cfg(not(feature = "audio-encode"))]
        {
            None
        }
    }

    pub(crate) fn decode(&mut self, encoded: &[u8]) -> Option<Vec<u8>> {
        #[cfg(not(feature = "audio-encode"))]
        {
            let _ = encoded;
            return None;
        }
        #[cfg(feature = "audio-encode")]
        {
            if encoded.is_empty() || encoded.len() > MAX_SUNSHINE_OPUS_PACKET_BYTES {
                return None;
            }
            let pcm = self.decoder.decode(encoded).ok()?;
            if pcm.is_empty() {
                return None;
            }
            let pcm = pcm_i16_to_le_bytes(&pcm);
            (pcm.len() <= MAX_SUNSHINE_PCM_BYTES).then_some(pcm)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::SunshineOpusDecoder;
    #[cfg(feature = "audio-encode")]
    use super::*;
    #[cfg(feature = "audio-encode")]
    use lumina_encode::AudioEncoder;

    #[cfg(feature = "audio-encode")]
    #[test]
    fn sunshine_opus_decoder_returns_bounded_s16le_pcm() {
        let mut encoder = AudioEncoder::new(SUNSHINE_AUDIO_SAMPLE_RATE, SUNSHINE_AUDIO_CHANNELS)
            .expect("test Opus encoder");
        let encoded = encoder
            .encode(&vec![0i16; 960 * usize::from(SUNSHINE_AUDIO_CHANNELS)], 0)
            .expect("test Opus frame")
            .data;
        let mut decoder = SunshineOpusDecoder::new().expect("test Opus decoder");

        let pcm = decoder.decode(&encoded).expect("decoded PCM");
        assert!(!pcm.is_empty());
        assert_eq!(pcm.len() % 4, 0);
        assert!(pcm.len() <= MAX_SUNSHINE_PCM_BYTES);
    }

    #[cfg(feature = "audio-encode")]
    #[test]
    fn sunshine_opus_decoder_rejects_empty_and_oversized_packets() {
        let mut decoder = SunshineOpusDecoder::new().expect("test Opus decoder");

        assert!(decoder.decode(&[]).is_none());
        assert!(decoder
            .decode(&vec![0u8; MAX_SUNSHINE_OPUS_PACKET_BYTES + 1])
            .is_none());
    }

    #[cfg(not(feature = "audio-encode"))]
    #[test]
    fn sunshine_opus_decoder_is_explicitly_unavailable_without_audio_feature() {
        assert!(SunshineOpusDecoder::new().is_none());
    }
}
