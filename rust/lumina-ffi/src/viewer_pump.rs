use lumina_core::protocol::VideoPacket;
use lumina_crypto::{Decryptor, decrypt_video_packet};
use parking_lot::Mutex;

#[cfg(feature = "software-decode")]
use lumina_decode::VideoDecoder;
#[cfg(feature = "software-decode")]
use std::sync::Arc;

#[cfg(feature = "software-decode")]
use lumina_transport::StreamMetricsSampler;

#[cfg(feature = "software-decode")]
use crate::engine::SessionLease;
#[cfg(feature = "software-decode")]
use crate::{FrameCallback, LuminaVideoFrame, MetricsCallback};

pub(crate) fn maybe_decrypt_packet(packet: &mut VideoPacket, decryptor: &Mutex<Decryptor>) -> bool {
    // A captured session key makes encryption mandatory. The unauthenticated
    // header flag must not downgrade this admission boundary to plaintext.
    if !packet.encrypted || packet.payload.is_empty() {
        return false;
    }
    match decrypt_video_packet(&mut decryptor.lock(), packet) {
        Ok(plaintext) => {
            packet.payload = plaintext;
            packet.encrypted = false;
            true
        }
        Err(_) => false,
    }
}

#[cfg(feature = "software-decode")]
pub(crate) struct DecodePumpState {
    /// Lease captured by this decoder pump.  It is invalidated when the FFI
    /// session is replaced or disconnected, even if the stream task has not
    /// observed EOF yet.
    session: SessionLease,
    pub sampler: StreamMetricsSampler,
    pub trace_owner: u64,
    /// Timestamp (µs) of the last frame stored for `capture_screenshot`.
    last_screenshot_store_us: u64,
    /// Consecutive hardware decodes that yielded no output before the
    /// GPU→software stall fallback engages.
    consecutive_no_output: u32,
    /// Actual backend that consumed this call's AU, including NoOutput.
    pub(crate) submitted_reference: Option<lumina_decode::DecoderReferenceIdentity>,
}

/// Screenshot cache interval (~2 Hz). Readback is off the present hot path.
#[cfg(feature = "software-decode")]
const SCREENSHOT_CACHE_MIN_INTERVAL_US: u64 = 500_000;

/// Consecutive hardware decodes with neither output nor error (~1 s at 60 fps)
/// before the pump assumes the VT session is wedged and switches to software.
#[cfg(feature = "software-decode")]
const HW_STALL_NO_OUTPUT_LIMIT: u32 = 60;

/// Proof of a valid backend picture, distinct from encoded admission and from
/// physical presentation. Only this module constructs it after layout checks.
#[cfg(feature = "software-decode")]
pub(crate) struct DecodedPicture {
    timestamp_us: u64,
    reference: Option<lumina_decode::DecoderReferenceIdentity>,
}

#[cfg(feature = "software-decode")]
impl DecodedPicture {
    pub(crate) fn reference(&self) -> Option<lumina_decode::DecoderReferenceIdentity> {
        self.reference
    }

    pub(crate) fn timestamp_us(&self) -> u64 {
        self.timestamp_us
    }
}

#[cfg(feature = "software-decode")]
impl DecodePumpState {
    pub(crate) fn for_session(session: SessionLease) -> Self {
        Self {
            session,
            sampler: StreamMetricsSampler::new(0.0),
            trace_owner: lumina_core::stage_trace::owner_id(),
            last_screenshot_store_us: 0,
            consecutive_no_output: 0,
            submitted_reference: None,
        }
    }

    fn session_is_current(&self) -> bool {
        self.session.is_active() && crate::ENGINE.lock().owns_session(&self.session)
    }
}

#[cfg(feature = "software-decode")]
pub(crate) fn process_video_packet(
    packet: &mut VideoPacket,
    decryptor: Option<&Mutex<Decryptor>>,
    decoder: &mut VideoDecoder,
    frame_callback: &Arc<dyn FrameCallback>,
    metrics_callback: Option<&Arc<dyn MetricsCallback>>,
    state: &mut DecodePumpState,
    transport_latency_ms: Option<f64>,
) -> Option<DecodedPicture> {
    state.submitted_reference = None;
    // A replacement can happen while the old stream still yields packets.
    // Stop at the first boundary before touching its decryptor or callback.
    let latency_ms = crate::ENGINE.lock().viewer_latency_ms(&state.session)?;
    // WebRTC owns its live RTT outside the QUIC session registry. Its pump
    // supplies a fresh sample from the captured connection for this packet.
    let latency_ms = transport_latency_ms.unwrap_or(latency_ms);
    if let Some(decryptor) = decryptor {
        if !maybe_decrypt_packet(packet, decryptor) {
            tracing::debug!("skipping encrypted frame: decrypt failed");
            return None;
        }
    } else if packet.encrypted {
        tracing::debug!("skipping encrypted frame: no session decryptor");
        return None;
    }

    let decode_trace = lumina_core::stage_trace::Span::start(
        lumina_core::stage_trace::Stage::Decode,
        state.trace_owner,
        packet.timestamp_us,
    );
    let decode_started = std::time::Instant::now();
    state.sampler.set_latency_ms(latency_ms);
    let transport_us = measured_transport_rtt_us(latency_ms);
    let now_us = unix_now_us();
    state
        .sampler
        .record_delivered(packet.timestamp_us, packet.payload.len());
    if let Some(surface) = crate::presentation::surface_for(&state.session) {
        let result = decoder.decode_zero_copy(
            &packet.payload,
            packet.timestamp_us,
            packet.width,
            packet.height,
            packet.keyframe,
        );
        if result.is_ok() && decoder.uses_hardware_decode() {
            state.submitted_reference = decoder.reference_identity();
        }
        match result {
            Ok(Some(decoded)) => {
                let valid_geometry = decoded
                    .width
                    .checked_mul(4)
                    .and_then(|stride| {
                        let bytes = (stride as usize).checked_mul(decoded.height as usize)?;
                        lumina_core::frame_layout::FrameLayout::rgba(
                            decoded.width,
                            decoded.height,
                            stride,
                            bytes,
                        )
                        .ok()
                    })
                    .is_some();
                if !valid_geometry || !state.session_is_current() {
                    decode_trace.finish(lumina_core::stage_trace::Outcome::Rejected, [0; 4]);
                    return None;
                }
                decode_trace.finish(
                    lumina_core::stage_trace::Outcome::Success,
                    [decoded.timestamp_us, 1, 0, 0],
                );
                state.consecutive_no_output = 0;
                let session = state.session.clone();
                let decode_us = decode_started.elapsed().as_micros() as u64;
                let present_started = std::time::Instant::now();
                let width = decoded.width;
                let height = decoded.height;
                let timestamp_us = decoded.timestamp_us;
                let pixel_buffer = decoded.take_pixel_buffer_ptr();
                state.sampler.record_decoded();
                let presented = crate::presentation::enqueue(
                    &surface,
                    pixel_buffer,
                    i64::try_from(timestamp_us).unwrap_or(i64::MAX),
                );
                if presented {
                    state.sampler.record_presented();
                    maybe_cache_gpu_screenshot(
                        width,
                        height,
                        timestamp_us,
                        pixel_buffer,
                        &session,
                        &surface,
                        state,
                    );
                    lumina_decode::release_pixel_buffer(pixel_buffer);
                    let present_us = present_started.elapsed().as_micros() as u64;
                    record_pipeline_sample(now_us, decode_us, Some(present_us), transport_us);
                    emit_gpu_frame(
                        width,
                        height,
                        timestamp_us,
                        frame_callback,
                        &session,
                        &surface,
                        state,
                    );
                    emit_metrics(metrics_callback, &session, &surface, state);
                } else {
                    lumina_decode::release_pixel_buffer(pixel_buffer);
                }
                // VT already consumed this AU — never call decode() on the same packet.
                return state.session_is_current().then_some(DecodedPicture {
                    timestamp_us,
                    reference: decoder.reference_identity(),
                });
            }
            Ok(None) if decoder.uses_hardware_decode() => {
                decode_trace.finish(lumina_core::stage_trace::Outcome::NoOutput, [0, 1, 0, 0]);
                state.consecutive_no_output = state.consecutive_no_output.saturating_add(1);
                if state.consecutive_no_output >= HW_STALL_NO_OUTPUT_LIMIT
                    && decoder.stall_fallback_supported()
                {
                    match decoder.swap_to_software_after_stall() {
                        Ok(()) => {}
                        Err(error) => tracing::debug!(
                            "no software {:?} fallback available: {error}",
                            decoder.codec()
                        ),
                    }
                    state.consecutive_no_output = 0;
                }
                // AU submitted; no output this tick.
                return None;
            }
            Err(error) if decoder.uses_hardware_decode() => {
                // The AU was never submitted (backend (re)creation failed before any
                // VT submission), so re-decoding it through the software path is safe.
                // This engages VideoDecoder's existing keyframe HW→SW swap instead of
                // silently dropping every access unit behind a black screen.
                tracing::warn!(
                    "hardware zero-copy decode failed ({error}); falling back to software"
                );
            }
            _ => {}
        }
    }

    let result = decoder.decode(
        &packet.payload,
        packet.timestamp_us,
        packet.width,
        packet.height,
        packet.keyframe,
    );
    if result.is_ok() {
        state.submitted_reference = decoder.reference_identity();
    }
    let decoded = match result {
        Ok(Some(decoded)) => {
            decode_trace.finish(
                lumina_core::stage_trace::Outcome::Success,
                [decoded.timestamp_us, 0, 0, 0],
            );
            decoded
        }
        Ok(None) => {
            decode_trace.finish(lumina_core::stage_trace::Outcome::NoOutput, [0; 4]);
            return None;
        }
        Err(_) => {
            decode_trace.finish(lumina_core::stage_trace::Outcome::Error, [0; 4]);
            return None;
        }
    };
    let decode_us = decode_started.elapsed().as_micros() as u64;

    let Some(stride) = decoded.width.checked_mul(4) else {
        tracing::warn!(
            "decoded frame stride overflow for {}x{}",
            decoded.width,
            decoded.height
        );
        return None;
    };

    if lumina_core::frame_layout::FrameLayout::rgba(
        decoded.width,
        decoded.height,
        stride,
        decoded.rgba.len(),
    )
    .is_err()
    {
        return None;
    }
    let picture = DecodedPicture {
        timestamp_us: decoded.timestamp_us,
        reference: decoder.reference_identity(),
    };
    state.sampler.record_decoded();
    let frame = LuminaVideoFrame {
        width: decoded.width,
        height: decoded.height,
        timestamp_us: decoded.timestamp_us,
        data: decoded.rgba,
        stride,
    };
    if !state.session_is_current() {
        return None;
    }
    let native_frame_delivery = crate::ENGINE
        .lock()
        .with_session(&state.session, |owner| owner.native_frame_delivery)
        .unwrap_or(false);
    let callback_frame = if native_frame_delivery {
        let metadata = LuminaVideoFrame {
            width: frame.width,
            height: frame.height,
            timestamp_us: frame.timestamp_us,
            data: Vec::new(),
            stride: frame.stride,
        };
        let data_len = frame.data.len();
        let previous = crate::ENGINE
            .lock()
            .with_session_mut(&state.session, |owner| {
                owner.last_frame.replace(Arc::new(frame))
            })?;
        if let Some(previous) = previous
            && let Ok(previous) = Arc::try_unwrap(previous)
            && previous.data.len() == data_len
        {
            decoder.recycle_rgba(previous.data);
        }
        metadata
    } else {
        if frame
            .timestamp_us
            .saturating_sub(state.last_screenshot_store_us)
            >= SCREENSHOT_CACHE_MIN_INTERVAL_US
            || state.last_screenshot_store_us == 0
        {
            crate::ENGINE
                .lock()
                .publish_frame(&state.session, frame.clone());
            state.last_screenshot_store_us = frame.timestamp_us;
        }
        frame
    };
    record_pipeline_sample(now_us, decode_us, None, transport_us);
    let publish_trace = lumina_core::stage_trace::Span::start(
        lumina_core::stage_trace::Stage::FramePublish,
        state.trace_owner,
        callback_frame.timestamp_us,
    );
    let published = emit_frame_callback_if_current(&state.session, frame_callback, callback_frame);
    publish_trace.finish(
        if published {
            lumina_core::stage_trace::Outcome::Success
        } else {
            lumina_core::stage_trace::Outcome::Rejected
        },
        [0; 4],
    );
    if !published {
        return None;
    }
    state.sampler.record_presented();

    let Some(metrics_callback) = metrics_callback else {
        return Some(picture);
    };
    let Some(snapshot) = state.sampler.maybe_snapshot(15) else {
        return Some(picture);
    };
    if !state.session_is_current() {
        return None;
    }
    metrics_callback.on_metrics(snapshot.into());
    Some(picture)
}

#[cfg(feature = "software-decode")]
// Frame metadata and the three captured ownership guards must travel together.
#[allow(clippy::too_many_arguments)]
fn emit_gpu_frame(
    width: u32,
    height: u32,
    timestamp_us: u64,
    frame_callback: &Arc<dyn FrameCallback>,
    session: &SessionLease,
    surface: &crate::presentation::PresentationLease,
    state: &mut DecodePumpState,
) {
    if !state.session_is_current() || !crate::presentation::accepts_callback(surface) {
        return;
    }
    // Empty RGBA tells Compose to skip Skia; screenshot pixels live in last_frame.
    let _ = emit_frame_callback_if_current(
        session,
        frame_callback,
        LuminaVideoFrame {
            width,
            height,
            timestamp_us,
            data: Vec::new(),
            stride: 0,
        },
    );
}

#[cfg(feature = "software-decode")]
fn emit_frame_callback_if_current(
    session: &SessionLease,
    frame_callback: &Arc<dyn FrameCallback>,
    frame: LuminaVideoFrame,
) -> bool {
    let current = session.is_active() && crate::ENGINE.lock().owns_session(session);
    emit_frame_callback_if_owned(session, frame_callback, frame, current)
}

#[cfg(feature = "software-decode")]
fn emit_frame_callback_if_owned(
    session: &SessionLease,
    frame_callback: &Arc<dyn FrameCallback>,
    frame: LuminaVideoFrame,
    current: bool,
) -> bool {
    if !session.is_active() || !current {
        return false;
    }
    frame_callback.on_frame(frame);
    true
}

#[cfg(feature = "software-decode")]
fn maybe_cache_gpu_screenshot(
    _width: u32,
    _height: u32,
    timestamp_us: u64,
    pixel_buffer: *mut std::ffi::c_void,
    session: &SessionLease,
    surface: &crate::presentation::PresentationLease,
    state: &mut DecodePumpState,
) {
    if !state.session_is_current() || !crate::presentation::accepts_frame(surface) {
        return;
    }
    if state.last_screenshot_store_us != 0
        && timestamp_us.saturating_sub(state.last_screenshot_store_us)
            < SCREENSHOT_CACHE_MIN_INTERVAL_US
    {
        return;
    }
    let Some((copy_w, copy_h, rgba)) = lumina_decode::copy_pixel_buffer_rgba(pixel_buffer) else {
        return;
    };
    let Some(stride) = copy_w.checked_mul(4) else {
        return;
    };
    let frame = LuminaVideoFrame {
        width: copy_w,
        height: copy_h,
        timestamp_us,
        data: rgba,
        stride,
    };
    if crate::ENGINE.lock().publish_frame(session, frame) {
        state.last_screenshot_store_us = timestamp_us;
    }
}

#[cfg(feature = "software-decode")]
fn emit_metrics(
    metrics_callback: Option<&Arc<dyn MetricsCallback>>,
    session: &SessionLease,
    surface: &crate::presentation::PresentationLease,
    state: &mut DecodePumpState,
) {
    let Some(metrics_callback) = metrics_callback else {
        return;
    };
    if !state.session_is_current()
        || !session.is_active()
        || !crate::presentation::accepts_callback(surface)
    {
        return;
    }
    let Some(snapshot) = state.sampler.maybe_snapshot(15) else {
        return;
    };
    metrics_callback.on_metrics(snapshot.into());
}

#[cfg(all(test, feature = "software-decode"))]
mod tests {
    use super::*;

    #[test]
    fn encrypted_viewer_rejects_video_downgrade_without_consuming_nonce() {
        let key = [0x42; 32];
        let decryptor = parking_lot::Mutex::new(Decryptor::new(&key));
        let mut encryptor = lumina_crypto::Encryptor::new(&key);
        let mut packet = VideoPacket {
            timestamp_us: 123,
            width: 16,
            height: 16,
            keyframe: true,
            encrypted: false,
            payload: vec![1, 2, 3],
        };
        assert!(
            !maybe_decrypt_packet(&mut packet, &decryptor),
            "a negotiated encrypted session accepted injected plaintext"
        );
        lumina_crypto::encrypt_video_packet(&mut encryptor, &mut packet, &[]).unwrap();
        let sealed = packet.payload.clone();
        packet.encrypted = false;
        assert!(
            !maybe_decrypt_packet(&mut packet, &decryptor),
            "stripped encrypted flag must fail closed"
        );
        packet.encrypted = true;
        assert!(maybe_decrypt_packet(&mut packet, &decryptor));
        assert_eq!(packet.payload, [1, 2, 3]);
        packet.payload = sealed;
        packet.encrypted = true;
        assert!(
            !maybe_decrypt_packet(&mut packet, &decryptor),
            "accepted AU must not replay"
        );
        packet.payload.clear();
        assert!(
            !maybe_decrypt_packet(&mut packet, &decryptor),
            "an empty AU has no authentication tag"
        );
    }
    use std::sync::{Arc, Mutex};

    #[test]
    fn viewer_pipeline_records_local_work_without_remote_clock_latency() {
        let software = viewer_pipeline_sample(0, None, Some(12_000));
        assert_eq!(software.decode_us, Some(0));
        assert_eq!(software.transport_us, Some(12_000));
        assert_eq!(software.present_us, None);
        assert_eq!(software.capture_us, None);
        assert_eq!(software.encode_us, None);
        assert_eq!(software.send_queue_us, None);
        assert_eq!(software.capture_to_present_us, None);

        let native = viewer_pipeline_sample(50, Some(0), None);
        assert_eq!(native.decode_us, Some(50));
        assert_eq!(native.transport_us, None);
        assert_eq!(native.present_us, Some(0));
        assert_eq!(native.capture_to_present_us, None);
    }

    #[test]
    fn viewer_pipeline_requires_a_finite_representable_positive_live_rtt() {
        for latency_ms in [
            0.0,
            -1.0,
            f64::NAN,
            f64::INFINITY,
            f64::NEG_INFINITY,
            f64::MAX,
            u64::MAX as f64 / 1000.0,
        ] {
            assert_eq!(measured_transport_rtt_us(latency_ms), None);
        }
        assert_eq!(measured_transport_rtt_us(12.25), Some(12_250));
    }

    struct RecordingFrameCallback(Mutex<Vec<u64>>);

    struct CloseTestSessions(Vec<SessionLease>);

    impl Drop for CloseTestSessions {
        fn drop(&mut self) {
            let mut registry = crate::ENGINE.lock();
            for session in &self.0 {
                registry.close_session(session);
            }
        }
    }

    impl FrameCallback for RecordingFrameCallback {
        fn on_frame(&self, frame: LuminaVideoFrame) {
            self.0.lock().unwrap().push(frame.timestamp_us);
        }
    }

    fn decoded_test_packet(timestamp_us: u64) -> VideoPacket {
        use lumina_capture::{CapturedFrame, PixelFormat};
        use lumina_core::capabilities::VideoCodec;
        use lumina_encode::motion::MotionMetrics;
        use lumina_encode::video::{VideoEncoder, VideoEncoderConfig};

        let frame = CapturedFrame::from_cpu_pixels(
            64,
            64,
            256,
            timestamp_us,
            vec![128; 64 * 64 * 4],
            PixelFormat::Rgba,
        );
        let mut encoder = VideoEncoder::new(VideoEncoderConfig {
            codec: VideoCodec::Av1,
            encode_width: 64,
            encode_height: 64,
            ..VideoEncoderConfig::default()
        });
        let mut packets = encoder
            .encode(&frame, true, &MotionMetrics::default())
            .unwrap();
        while packets.is_empty() && encoder.pending_output().can_flush() {
            encoder.flush_pending_into(&frame, &mut packets).unwrap();
        }
        let encoded = packets.into_iter().next().expect("real AV1 keyframe");
        assert!(encoded.is_keyframe);
        VideoPacket {
            timestamp_us,
            width: encoded.width,
            height: encoded.height,
            keyframe: true,
            encrypted: false,
            payload: encoded.data,
        }
    }

    fn decode_until_output(
        packet: &mut VideoPacket,
        decoder: &mut VideoDecoder,
        callback: &Arc<dyn FrameCallback>,
        state: &mut DecodePumpState,
    ) {
        decode_until_output_with_latency(packet, decoder, callback, state, None);
    }

    fn decode_until_output_with_latency(
        packet: &mut VideoPacket,
        decoder: &mut VideoDecoder,
        callback: &Arc<dyn FrameCallback>,
        state: &mut DecodePumpState,
        transport_latency_ms: Option<f64>,
    ) {
        let before = state.sampler.maybe_snapshot(1).unwrap().decoded_frames;
        // dav1d's workers may yield the picture on a later input. Keep supplying
        // valid independent keyframes instead of replacing the decoder with a mock.
        for _ in 0..30 {
            let _ = process_video_packet(
                packet,
                None,
                decoder,
                callback,
                None,
                state,
                transport_latency_ms,
            );
            packet.timestamp_us += 1;
            if state.sampler.maybe_snapshot(1).unwrap().decoded_frames > before {
                return;
            }
            std::thread::sleep(std::time::Duration::from_millis(2));
        }
        panic!("Real AV1 packets did not produce a decoded output");
    }

    #[test]
    fn decoded_metrics_follow_the_inactive_owner_and_stop_when_it_closes() {
        use lumina_core::capabilities::VideoCodec;
        let _serial = crate::engine::lock_engine_tests();
        let (first, second) = {
            let mut registry = crate::ENGINE.lock();
            let first = registry.create_session();
            let second = registry.create_session();
            registry.with_session_mut(&first, |owner| owner.latency_ms = 17.0);
            registry.with_session_mut(&second, |owner| owner.latency_ms = 999.0);
            assert!(registry.activate_session(&second));
            (first, second)
        };
        let _cleanup = CloseTestSessions(vec![first.clone(), second.clone()]);
        let recording = Arc::new(RecordingFrameCallback(Mutex::new(Vec::new())));
        let callback: Arc<dyn FrameCallback> = recording.clone();
        let mut state = DecodePumpState::for_session(first.clone());
        let mut decoder = VideoDecoder::try_new(VideoCodec::Av1).unwrap();
        let mut packet = decoded_test_packet(1);
        decode_until_output(&mut packet, &mut decoder, &callback, &mut state);
        let initial = state.sampler.maybe_snapshot(1).unwrap();
        assert_eq!(
            initial.decoded_frames, 1,
            "The regression must exercise a real decoded output"
        );
        assert_eq!(
            initial.latency_ms, 17.0,
            "Decode must sample its owner, not captured startup RTT"
        );
        crate::ENGINE
            .lock()
            .with_session_mut(&first, |owner| owner.latency_ms = 39.0);
        decode_until_output(&mut packet, &mut decoder, &callback, &mut state);
        assert_eq!(state.sampler.maybe_snapshot(1).unwrap().latency_ms, 39.0);
        assert_eq!(recording.0.lock().unwrap().len(), 2);
        crate::ENGINE.lock().close_session(&first);
        let _ = process_video_packet(
            &mut packet,
            None,
            &mut decoder,
            &callback,
            None,
            &mut state,
            None,
        );
        let closed = state.sampler.maybe_snapshot(1).unwrap();
        assert_eq!(
            closed.latency_ms, 39.0,
            "A retired owner must not consume the active owner's 999ms latency"
        );
        assert_eq!(closed.decoded_frames, 2);
        assert_eq!(recording.0.lock().unwrap().len(), 2);
        crate::ENGINE.lock().close_session(&second);
    }

    #[test]
    fn decoded_metrics_preserve_live_non_quic_owner_samples() {
        use lumina_core::capabilities::VideoCodec;
        let _serial = crate::engine::lock_engine_tests();
        let (first, second) = {
            let mut registry = crate::ENGINE.lock();
            let first = registry.create_session();
            let second = registry.create_session();
            registry.with_session_mut(&first, |owner| owner.latency_ms = 999.0);
            registry.with_session_mut(&second, |owner| owner.latency_ms = 1000.0);
            assert!(registry.activate_session(&second));
            (first, second)
        };
        let _cleanup = CloseTestSessions(vec![first.clone(), second]);
        let recording = Arc::new(RecordingFrameCallback(Mutex::new(Vec::new())));
        let callback: Arc<dyn FrameCallback> = recording.clone();
        let mut state = DecodePumpState::for_session(first.clone());
        let mut decoder = VideoDecoder::try_new(VideoCodec::Av1).unwrap();
        let mut packet = decoded_test_packet(1);
        decode_until_output_with_latency(
            &mut packet,
            &mut decoder,
            &callback,
            &mut state,
            Some(17.0),
        );
        assert_eq!(state.sampler.maybe_snapshot(1).unwrap().latency_ms, 17.0);
        decode_until_output_with_latency(
            &mut packet,
            &mut decoder,
            &callback,
            &mut state,
            Some(39.0),
        );
        assert_eq!(state.sampler.maybe_snapshot(1).unwrap().latency_ms, 39.0);
        assert_eq!(recording.0.lock().unwrap().len(), 2);
        crate::ENGINE.lock().close_session(&first);
        let _ = process_video_packet(
            &mut packet,
            None,
            &mut decoder,
            &callback,
            None,
            &mut state,
            Some(71.0),
        );
        let closed = state.sampler.maybe_snapshot(1).unwrap();
        assert_eq!(closed.latency_ms, 39.0);
        assert_eq!(closed.decoded_frames, 2);
        assert_eq!(recording.0.lock().unwrap().len(), 2);
    }

    #[test]
    fn decoded_metrics_read_live_quic_rtt_when_a_different_owner_is_active() {
        use lumina_core::capabilities::VideoCodec;
        use lumina_transport::quic::{QuicClient, QuicConfig, QuicServer};
        let _serial = crate::engine::lock_engine_tests();
        let runtime = tokio::runtime::Runtime::new().unwrap();
        let (server, client) = {
            let _entered = runtime.enter();
            let server = QuicServer::new(QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            })
            .unwrap();
            let client = QuicClient::new(
                QuicConfig::client_for(server.local_addr().unwrap()),
                server.identity(),
            )
            .unwrap();
            (server, client)
        };
        let (connection, _peer) = runtime.block_on(async {
            tokio::time::timeout(std::time::Duration::from_secs(5), async {
                let (client, server) = tokio::join!(
                    client.connect(server.local_addr().unwrap()),
                    server.accept()
                );
                (client.unwrap(), server.unwrap())
            })
            .await
            .expect("bounded loopback QUIC handshake")
        });
        let (first, second) = {
            let mut registry = crate::ENGINE.lock();
            let first = registry.create_session();
            let second = registry.create_session();
            registry.with_session_mut(&first, |owner| {
                owner.quic_connection = Some(connection.clone());
                owner.latency_ms = 10_000.0;
            });
            registry.with_session_mut(&second, |owner| owner.latency_ms = 20_000.0);
            assert!(registry.activate_session(&second));
            (first, second)
        };
        let _cleanup = CloseTestSessions(vec![first.clone(), second]);
        let recording = Arc::new(RecordingFrameCallback(Mutex::new(Vec::new())));
        let callback: Arc<dyn FrameCallback> = recording;
        let mut state = DecodePumpState::for_session(first);
        let mut decoder = VideoDecoder::try_new(VideoCodec::Av1).unwrap();
        let mut packet = decoded_test_packet(1);
        let before = connection.rtt_ms();
        decode_until_output(&mut packet, &mut decoder, &callback, &mut state);
        let after = connection.rtt_ms();
        let sample = state.sampler.maybe_snapshot(1).unwrap();
        assert_eq!(sample.decoded_frames, 1);
        // QUIC can update its estimate while the packet decodes; a small tolerance
        // accounts for that independent reactor without accepting either stale cache.
        assert!(sample.latency_ms > 0.0);
        assert!(sample.latency_ms >= before.min(after) - 10.0);
        assert!(
            sample.latency_ms <= before.max(after) + 10.0,
            "Decoded metrics {} must follow the owner's live QUIC RTT {}..{}, not cached startup/active owner",
            sample.latency_ms,
            before,
            after
        );
    }

    #[test]
    fn old_generation_callback_is_dropped_after_replacement() {
        let old = SessionLease::new(1);
        let current = SessionLease::new(2);
        old.invalidate();
        let recording = Arc::new(RecordingFrameCallback(Mutex::new(Vec::new())));
        let callback: Arc<dyn FrameCallback> = recording.clone();

        assert!(!emit_frame_callback_if_owned(
            &old,
            &callback,
            LuminaVideoFrame {
                width: 1,
                height: 1,
                timestamp_us: 1,
                data: vec![0; 4],
                stride: 4,
            },
            false,
        ));
        assert!(emit_frame_callback_if_owned(
            &current,
            &callback,
            LuminaVideoFrame {
                width: 1,
                height: 1,
                timestamp_us: 2,
                data: vec![0; 4],
                stride: 4,
            },
            true,
        ));
        assert_eq!(*recording.0.lock().unwrap(), vec![2]);
    }
}

#[cfg(feature = "software-decode")]
fn record_pipeline_sample(
    now_us: u64,
    decode_us: u64,
    present_us: Option<u64>,
    transport_us: Option<u64>,
) {
    lumina_core::pipeline_latency::record_sample(viewer_pipeline_sample(
        decode_us,
        present_us,
        transport_us,
    ));
    // Opt-in acceptance diagnostics report timings only, never frame pixels
    // or input. Keep the normal frame path free of repeated environment reads.
    static DIAGNOSTICS: std::sync::LazyLock<bool> = std::sync::LazyLock::new(|| {
        std::env::var("LUMINA_VIDEO_DIAGNOSTICS").is_ok_and(|value| value == "1")
    });
    static LAST_REPORT_US: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    if *DIAGNOSTICS {
        let last = LAST_REPORT_US.load(std::sync::atomic::Ordering::Relaxed);
        if now_us.saturating_sub(last) >= 2_000_000
            && LAST_REPORT_US
                .compare_exchange(
                    last,
                    now_us,
                    std::sync::atomic::Ordering::Relaxed,
                    std::sync::atomic::Ordering::Relaxed,
                )
                .is_ok()
        {
            eprintln!(
                "video_pipeline {}",
                lumina_core::pipeline_latency::snapshot_json("viewer-acceptance")
            );
        }
    }
}

#[cfg(feature = "software-decode")]
fn viewer_pipeline_sample(
    decode_us: u64,
    present_us: Option<u64>,
    transport_us: Option<u64>,
) -> lumina_core::pipeline_latency::PipelineSample {
    lumina_core::pipeline_latency::PipelineSample {
        transport_us,
        decode_us: Some(decode_us),
        present_us,
        // Remote capture timestamps cannot be compared to viewer wall time.
        ..Default::default()
    }
}

#[cfg(feature = "software-decode")]
fn measured_transport_rtt_us(latency_ms: f64) -> Option<u64> {
    let micros = latency_ms * 1000.0;
    (latency_ms.is_finite() && latency_ms > 0.0 && micros.is_finite() && micros < u64::MAX as f64)
        .then_some(micros as u64)
}

#[cfg(feature = "software-decode")]
fn unix_now_us() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_micros() as u64)
        .unwrap_or(0)
}
