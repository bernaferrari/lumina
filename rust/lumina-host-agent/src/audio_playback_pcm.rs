//! Hardware-independent PCM conversion and continuous output consumption.

#[derive(Default)]
pub(super) struct PcmOutput {
    pending: Vec<i16>,
    offset: usize,
}

impl PcmOutput {
    fn next(&mut self, receive: &mut impl FnMut() -> Option<Vec<i16>>) -> i16 {
        if self.offset == self.pending.len() {
            self.pending = receive().unwrap_or_default();
            self.offset = 0;
        }
        match self.pending.get(self.offset) {
            Some(sample) => {
                self.offset += 1;
                *sample
            }
            None => 0,
        }
    }

    pub(super) fn fill_i16(
        &mut self,
        output: &mut [i16],
        mut receive: impl FnMut() -> Option<Vec<i16>>,
    ) {
        for slot in output {
            *slot = self.next(&mut receive);
        }
    }

    pub(super) fn fill_f32(
        &mut self,
        output: &mut [f32],
        mut receive: impl FnMut() -> Option<Vec<i16>>,
    ) {
        for slot in output {
            *slot = f32::from(self.next(&mut receive)) / 32768.0;
        }
    }
}

/// Viewer microphone records are signed PCM16LE, not Opus. Convert away from
/// the real-time callback, retaining one source frame for linear interpolation
/// and its fractional position across packet boundaries.
pub(super) struct PcmConverter {
    output_rate: u32,
    output_channels: u16,
    input_format: Option<(u32, u8)>,
    source: Vec<i16>,
    /// Source-frame position in units of `output_rate`, avoiding packet-boundary
    /// drift from repeatedly accumulating or rebasing floating-point steps.
    position: u64,
}

impl PcmConverter {
    pub(super) fn new(output_rate: u32, output_channels: u16) -> Option<Self> {
        if !(8_000..=192_000).contains(&output_rate) || !(1..=32).contains(&output_channels) {
            return None;
        }
        Some(Self {
            output_rate,
            output_channels,
            input_format: None,
            source: Vec::new(),
            position: 0,
        })
    }

    pub(super) fn convert(&mut self, rate: u32, channels: u8, bytes: &[u8]) -> Option<Vec<i16>> {
        if !(8_000..=192_000).contains(&rate) || !(1..=2).contains(&channels) {
            return None;
        }
        let stride = usize::from(channels) * 2;
        // At most 250ms per record; ordinary clients send 20–85ms. Reject
        // malformed or oversized records before allocating decoded PCM.
        if bytes.is_empty()
            || !bytes.len().is_multiple_of(stride)
            || bytes.len() / stride > rate as usize / 4
        {
            return None;
        }
        if self.input_format != Some((rate, channels)) {
            self.source.clear();
            self.position = 0;
            self.input_format = Some((rate, channels));
        }
        self.source.extend(
            bytes
                .as_chunks::<2>()
                .0
                .iter()
                .map(|sample| i16::from_le_bytes(*sample)),
        );
        let input_channels = usize::from(channels);
        let frames = self.source.len() / input_channels;
        let position_scale = u64::from(self.output_rate);
        let capacity = ((frames as u64 * u64::from(self.output_rate) / u64::from(rate)) + 1)
            * u64::from(self.output_channels);
        let mut output = Vec::with_capacity(capacity as usize);
        while self.position + position_scale < frames as u64 * position_scale {
            let first = (self.position / position_scale) as usize;
            let fraction = (self.position % position_scale) as f64 / position_scale as f64;
            for channel in 0..usize::from(self.output_channels) {
                let sample = |frame: usize| -> f64 {
                    let start = frame * input_channels;
                    if input_channels == 1 {
                        f64::from(self.source[start])
                    } else if self.output_channels == 1 {
                        (f64::from(self.source[start]) + f64::from(self.source[start + 1])) * 0.5
                    } else if channel < 2 {
                        f64::from(self.source[start + channel])
                    } else {
                        0.0
                    }
                };
                let left = sample(first);
                let right = sample(first + 1);
                output.push(
                    (left + (right - left) * fraction)
                        .round()
                        .clamp(-32768.0, 32767.0) as i16,
                );
            }
            self.position += u64::from(rate);
        }
        let consumed = (self.position / position_scale) as usize;
        let consumed = consumed.min(frames.saturating_sub(1));
        self.source.drain(..consumed * input_channels);
        self.position -= consumed as u64 * position_scale;
        Some(output)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::VecDeque;

    #[test]
    fn output_consumes_every_sample_and_preserves_remainder_between_callbacks() {
        let mut playback = PcmOutput::default();
        let mut chunks = VecDeque::from([vec![10, 20, 30, 40, 50], vec![60, 70]]);
        let mut first = [0; 3];
        playback.fill_i16(&mut first, || chunks.pop_front());
        assert_eq!(first, [10, 20, 30]);
        let mut next = [0; 5];
        playback.fill_i16(&mut next, || chunks.pop_front());
        assert_eq!(next, [40, 50, 60, 70, 0]);
    }

    #[test]
    fn float_output_consumes_full_stereo_frames_and_silences_underflow() {
        let mut playback = PcmOutput::default();
        let mut chunks = VecDeque::from([vec![-32768, 16384, 8192, -8192]]);
        let mut output = [1.0; 6];
        playback.fill_f32(&mut output, || chunks.pop_front());
        assert_eq!(output, [-1.0, 0.5, 0.25, -0.25, 0.0, 0.0]);
    }

    fn bytes(samples: &[i16]) -> Vec<u8> {
        samples
            .iter()
            .flat_map(|sample| sample.to_le_bytes())
            .collect()
    }

    #[test]
    fn forty_eight_khz_mono_maps_to_forty_four_point_one_khz_stereo_at_the_right_duration() {
        let samples: Vec<_> = (0..4801).map(|sample| sample as i16).collect();
        let mut converter = PcmConverter::new(44_100, 2).unwrap();
        let output = converter.convert(48_000, 1, &bytes(&samples)).unwrap();
        assert_eq!(
            output.len(),
            4410 * 2,
            "100ms, with one source frame retained for interpolation"
        );
        assert!(
            output
                .as_chunks::<2>()
                .0
                .iter()
                .all(|frame| frame[0] == frame[1])
        );
        assert!(output[2000] > output[1000]);
        assert!((output[output.len() - 1] - 4799).abs() <= 1);
    }

    #[test]
    fn resampling_preserves_fractional_position_across_packet_boundaries() {
        let samples: Vec<_> = (0..4801).map(|sample| sample as i16).collect();
        let mut whole = PcmConverter::new(44_100, 2).unwrap();
        let expected = whole.convert(48_000, 1, &bytes(&samples)).unwrap();
        let mut split = PcmConverter::new(44_100, 2).unwrap();
        let actual: Vec<_> = samples
            .chunks(480)
            .flat_map(|packet| split.convert(48_000, 1, &bytes(packet)).unwrap())
            .collect();
        assert_eq!(actual.len(), expected.len());
        assert!(
            actual
                .iter()
                .zip(expected)
                .all(|(actual, expected)| (i32::from(*actual) - i32::from(expected)).abs() <= 1)
        );
    }

    #[test]
    fn stereo_mixdown_uses_both_channels_and_format_changes_retire_old_samples() {
        let mut converter = PcmConverter::new(48_000, 1).unwrap();
        let first = converter
            .convert(48_000, 2, &bytes(&[1000, -500, 2000, -1000]))
            .unwrap();
        assert_eq!(first, [250]);
        let second = converter.convert(48_000, 1, &bytes(&[30, 40, 50])).unwrap();
        assert_eq!(
            second,
            [30, 40],
            "an old stereo tail is never reused under mono metadata"
        );
    }

    #[test]
    fn incoming_wire_bytes_are_pcm_without_any_opus_format_guess() {
        let mut converter = PcmConverter::new(48_000, 1).unwrap();
        let wire = [0x4f, 0x70, 0x75, 0x73, 0x00, 0x00];
        assert_eq!(
            converter.convert(48_000, 1, &wire).unwrap(),
            [
                i16::from_le_bytes([0x4f, 0x70]),
                i16::from_le_bytes([0x75, 0x73])
            ]
        );
    }

    #[test]
    fn malformed_and_oversized_records_are_rejected_before_buffering() {
        let mut converter = PcmConverter::new(48_000, 2).unwrap();
        assert!(converter.convert(0, 1, &[0; 4]).is_none());
        assert!(converter.convert(48_000, 0, &[0; 4]).is_none());
        assert!(converter.convert(48_000, 3, &[0; 6]).is_none());
        assert!(converter.convert(48_000, 2, &[0; 6]).is_none());
        assert!(converter.convert(48_000, 1, &vec![0; 24_002]).is_none());
        assert!(converter.source.is_empty());
        assert!(PcmConverter::new(0, 2).is_none());
        assert!(PcmConverter::new(48_000, 0).is_none());
    }
}
