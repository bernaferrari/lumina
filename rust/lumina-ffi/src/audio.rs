use lumina_encode::{pcm_i16_to_le_bytes, AudioDecoder};
use parking_lot::Mutex;

struct DecoderState {
    decoder: AudioDecoder,
    sample_rate: u32,
    channels: u8,
}

static AUDIO_DECODER: Mutex<Option<DecoderState>> = Mutex::new(None);

pub fn decode_audio_payload(
    sample_rate: u32,
    channels: u8,
    encoded: &[u8],
) -> Option<Vec<u8>> {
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