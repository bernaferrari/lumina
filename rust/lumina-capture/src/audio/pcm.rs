//! Shared PCM helpers for host audio capture pipelines.

pub const TARGET_SAMPLE_RATE: u32 = 48_000;
pub const TARGET_CHANNELS: u8 = 2;

pub fn resample_to_stereo_48k(input: &[i16], sample_rate: u32, channels: u8) -> Vec<i16> {
    if !(8_000..=192_000).contains(&sample_rate) || !(1..=32).contains(&channels) {
        return Vec::new();
    }
    let channel_count = usize::from(channels);
    if input.is_empty() || !input.len().is_multiple_of(channel_count) {
        return Vec::new();
    }
    let mut stereo = Vec::with_capacity(input.len() / channel_count * 2);
    for frame in input.chunks_exact(channel_count) {
        let left = frame[0];
        let right = frame.get(1).copied().unwrap_or(left);
        stereo.push(left);
        stereo.push(right);
    }
    if sample_rate == TARGET_SAMPLE_RATE {
        return stereo;
    }
    let input_frames = stereo.len() / 2;
    let output_frames = ((input_frames as u64) * u64::from(TARGET_SAMPLE_RATE)
        / u64::from(sample_rate))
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

    #[test]
    fn invalid_rate_channels_empty_and_partial_frames_produce_no_output() {
        assert!(resample_to_stereo_48k(&[1, 2], 0, 2).is_empty());
        assert!(resample_to_stereo_48k(&[1, 2], 7_999, 2).is_empty());
        assert!(resample_to_stereo_48k(&[1, 2], 192_001, 2).is_empty());
        assert!(resample_to_stereo_48k(&[1, 2], TARGET_SAMPLE_RATE, 0).is_empty());
        assert!(resample_to_stereo_48k(&[1, 2], TARGET_SAMPLE_RATE, 33).is_empty());
        assert!(resample_to_stereo_48k(&[], TARGET_SAMPLE_RATE, 2).is_empty());
        assert!(resample_to_stereo_48k(&[1, 2, 3], TARGET_SAMPLE_RATE, 2).is_empty());
    }

    #[test]
    fn valid_48khz_audio_is_not_resampled() {
        let input = vec![1i16, 2, 3, 4];
        assert_eq!(resample_to_stereo_48k(&input, TARGET_SAMPLE_RATE, 2), input);
    }
}
