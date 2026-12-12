use super::*;
use crate::transport_registry::NativeTransportKind;
use crate::types::FrameCallback;
use lumina_core::capabilities::VideoCodec;
use lumina_core::control::{ControlMessage, MSG_REQUEST_KEYFRAME};
use lumina_core::protocol::VideoPacket;
use lumina_decode::VideoDecoder;
use lumina_transport::latest::{ENCODED_QUEUE_CAPACITY, EncodedQueue};
use lumina_transport::quic::{QuicClient, QuicConfig, QuicServer};
use std::sync::mpsc;
use std::time::{Duration, Instant};

struct ControlPeer {
    _runtime: Arc<tokio::runtime::Runtime>,
    recovery: Arc<crate::reference_chain::ChainRecovery>,
    transport: TransportLease,
    received: mpsc::Receiver<ControlMessage>,
    peer: tokio::task::JoinHandle<()>,
}

impl ControlPeer {
    fn new() -> Self {
        let runtime = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()
                .unwrap(),
        );
        let (connection, control, received, peer) = runtime.block_on(async {
            let server = QuicServer::new(QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            })
            .unwrap();
            let address = server.local_addr().unwrap();
            let client =
                QuicClient::new(QuicConfig::client_for(address), server.identity()).unwrap();
            let (sent, received) = mpsc::channel();
            let peer = tokio::spawn(async move {
                let connection = server.accept().await.unwrap();
                let mut control = connection.accept_control_stream().await.unwrap();
                // Fixture keys: authenticated kinds never travel in plaintext.
                control.enable_crypto(&[0x22; 32], &[0x11; 32]);
                while let Ok(message) = control.recv_message().await {
                    if sent.send(message).is_err() {
                        break;
                    }
                }
            });
            let connection = client.connect(address).await.unwrap();
            let mut control = connection.open_control_stream().await.unwrap();
            control.enable_crypto(&[0x11; 32], &[0x22; 32]);
            let (control, _) = control.into_split().unwrap();
            (connection, control, received, peer)
        });
        let transport = {
            let mut registry = ENGINE.lock();
            let session = registry.create_session();
            let transport = registry
                .install_transport(&session, NativeTransportKind::Quic)
                .unwrap();
            registry
                .with_session_mut(&session, |state| {
                    state.runtime = Some(runtime.clone());
                    state.quic_connection = Some(connection);
                    state.control_stream = Some(Arc::new(tokio::sync::Mutex::new(control)));
                    state.control_transport = Some(transport.clone());
                })
                .unwrap();
            transport
        };
        let recovery = crate::reference_chain::ChainRecovery::new(transport.clone(), 0);
        Self {
            _runtime: runtime,
            recovery,
            transport,
            received,
            peer,
        }
    }

    fn request(&self, epoch: u64) {
        self.recovery.broken(epoch);
    }

    fn observe_request(&self, deadline: Instant) {
        assert_eq!(
            self.received
                .recv_timeout(deadline.saturating_duration_since(Instant::now()))
                .expect("a new broken chain must not inherit the fulfilled request's cooldown")
                .kind,
            MSG_REQUEST_KEYFRAME,
        );
    }
}

impl Drop for ControlPeer {
    fn drop(&mut self) {
        ENGINE.lock().close_session(&self.transport.session());
        self.peer.abort();
    }
}

struct Picture(mpsc::Sender<u64>);

impl FrameCallback for Picture {
    fn on_frame(&self, frame: crate::LuminaVideoFrame) {
        assert_eq!((frame.width, frame.height, frame.stride), (64, 64, 256));
        assert_eq!(frame.data.len(), 64 * 64 * 4);
        self.0.send(frame.timestamp_us).unwrap();
    }
}

fn encoded_packets() -> Vec<VideoPacket> {
    use lumina_capture::{CapturedFrame, PixelFormat};
    use lumina_encode::vpx::VpxEncoder;
    use lumina_encode::{MotionMetrics, VideoEncoderConfig};

    let mut encoder = VpxEncoder::new(VideoEncoderConfig {
        codec: VideoCodec::Vp8,
        encode_width: 64,
        encode_height: 64,
        ..VideoEncoderConfig::default()
    })
    .unwrap();
    (1..=18)
        .map(|timestamp_us| {
            let source = CapturedFrame::from_cpu_pixels(
                64,
                64,
                256,
                timestamp_us,
                [timestamp_us as u8, 128, 128, 255].repeat(64 * 64),
                PixelFormat::Rgba,
            );
            let encoded = encoder
                .encode(
                    &source,
                    (timestamp_us - 1).is_multiple_of(6),
                    &MotionMetrics::default(),
                )
                .unwrap()
                .into_iter()
                .next()
                .expect("real VP8 access unit");
            VideoPacket {
                timestamp_us,
                width: encoded.width,
                height: encoded.height,
                keyframe: encoded.is_keyframe,
                encrypted: false,
                payload: encoded.data,
            }
        })
        .collect()
}

fn decode_picture(
    peer: &ControlPeer,
    epoch: u64,
    packet: VideoPacket,
    decoder: &mut VideoDecoder,
) -> Option<crate::viewer_pump::DecodedPicture> {
    peer.recovery
        .synchronize_decoder(decoder.reference_identity());
    peer.recovery
        .submitted_input(epoch, packet.timestamp_us, packet.keyframe);
    let picture = decode_backend_picture(peer, packet, decoder);
    if let Some(picture) = picture.as_ref() {
        peer.recovery.decoded(picture);
    }
    picture
}

fn decode_backend_picture(
    peer: &ControlPeer,
    mut packet: VideoPacket,
    decoder: &mut VideoDecoder,
) -> Option<crate::viewer_pump::DecodedPicture> {
    let mut state = crate::viewer_pump::DecodePumpState::for_session(peer.transport.session());
    let (sent, received) = mpsc::channel();
    let callback: Arc<dyn FrameCallback> = Arc::new(Picture(sent));
    let picture = crate::viewer_pump::process_video_packet(
        &mut packet,
        None,
        decoder,
        &callback,
        None,
        &mut state,
        None,
    );
    if let Some(picture) = picture.as_ref() {
        assert_eq!(received.try_recv().unwrap(), picture.timestamp_us());
    } else {
        assert!(received.try_recv().is_err());
    }
    picture
}

#[test]
fn newer_valid_keyframe_supersedes_an_older_unfulfilled_request() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    let peer = ControlPeer::new();
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    let queue: EncodedQueue<VideoPacket> = EncodedQueue::default();
    assert!(queue.push(packets[0].clone(), true));
    let _ = queue.wait_take().unwrap();
    queue.invalidate();
    peer.request(queue.epoch());
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    let submitted = peer.recovery.last_submission().unwrap();
    assert!(queue.push(packets[6].clone(), true));
    let (old, _, old_epoch) = queue.wait_take().unwrap();
    peer.recovery
        .synchronize_decoder(decoder.reference_identity());
    peer.recovery
        .submitted_input(old_epoch, old.timestamp_us, true);
    // The old candidate never yielded a picture; an unsolicited newer actual
    // keyframe arrives after another gap and proves the newer chain healthy.
    queue.invalidate();
    assert!(queue.push(packets[12].clone(), true));
    let (newer, _, newer_epoch) = queue.wait_take().unwrap();
    decode_picture(&peer, newer_epoch, newer, &mut decoder).expect("valid newer real keyframe");
    queue.invalidate();
    peer.request(queue.epoch());
    assert!(submitted.elapsed() < Duration::from_millis(350));
    peer.observe_request(submitted + Duration::from_millis(450));
}

#[test]
fn old_keyframe_cannot_fulfill_a_newer_pending_request_or_queue_a_storm() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    let peer = ControlPeer::new();
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    let queue: EncodedQueue<VideoPacket> = EncodedQueue::default();
    assert!(queue.push(packets[0].clone(), true));
    let _ = queue.wait_take().unwrap();
    queue.invalidate();
    peer.request(queue.epoch());
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    assert!(queue.push(packets[6].clone(), true));
    let (old_keyframe, _, old_epoch) = queue.wait_take().unwrap();
    queue.invalidate();
    let control = ENGINE
        .lock()
        .with_session(&peer.transport.session(), |state| {
            state.control_stream.clone().unwrap()
        })
        .unwrap();
    let held = peer._runtime.block_on(control.lock());
    // This waits for the unchanged real retry interval; it does not shorten or
    // reset the production clock to make a second recovery pass.
    std::thread::sleep(Duration::from_millis(505));
    peer.request(queue.epoch());
    decode_picture(&peer, old_epoch, old_keyframe, &mut decoder).expect("real older keyframe");
    for _ in 0..256 {
        peer.request(queue.epoch());
    }
    assert!(
        peer.received.try_recv().is_err(),
        "writer is genuinely held"
    );
    drop(held);
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    assert!(
        peer.received
            .recv_timeout(Duration::from_millis(100))
            .is_err(),
        "older keyframe fulfillment or a storm queued another request"
    );
}

#[test]
fn malformed_keyframe_and_retired_decoder_cannot_refill_admission() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    let peer = ControlPeer::new();
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    let queue: EncodedQueue<VideoPacket> = EncodedQueue::default();
    peer.request(queue.epoch());
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    let submitted = peer.recovery.last_submission().unwrap();
    let mut malformed = packets[6].clone();
    malformed.payload = vec![0];
    assert!(decode_picture(&peer, queue.epoch(), malformed, &mut decoder).is_none());
    peer.request(queue.epoch());
    assert_eq!(peer.recovery.last_submission(), Some(submitted));
    assert!(
        peer.received
            .recv_timeout(Duration::from_millis(100))
            .is_err()
    );
    // Retire this exact transport while its already-admitted decoder can still
    // produce a genuine backend picture. The new writer is not published.
    ENGINE
        .lock()
        .install_transport(&peer.transport.session(), NativeTransportKind::Quic)
        .unwrap();
    decode_picture(&peer, queue.epoch(), packets[12].clone(), &mut decoder)
        .expect("actual late picture");
    queue.invalidate();
    peer.request(queue.epoch());
    assert_eq!(peer.recovery.last_submission(), Some(submitted));
    assert!(
        peer.received
            .recv_timeout(Duration::from_millis(100))
            .is_err()
    );
}

#[test]
fn fresh_decoded_keyframe_does_not_delay_a_new_overflow() {
    let _serial = crate::engine::lock_engine_tests();
    // Encoder setup and the real peer handshake precede the measured cooldown.
    let packets = encoded_packets();
    assert!(packets[0].keyframe && packets[6].keyframe);
    assert!(packets[1..6].iter().all(|packet| !packet.keyframe));
    assert!(packets[7..12].iter().all(|packet| !packet.keyframe));
    let peer = ControlPeer::new();
    let queue: EncodedQueue<VideoPacket> = EncodedQueue::default();
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    let mut pump_state = crate::viewer_pump::DecodePumpState::for_session(peer.transport.session());
    let (pictures, received) = mpsc::channel();
    let callback: Arc<dyn FrameCallback> = Arc::new(Picture(pictures));
    for packet in &packets[..ENCODED_QUEUE_CAPACITY] {
        assert!(queue.push(packet.clone(), packet.keyframe));
    }
    assert!(!queue.push(packets[4].clone(), false));
    peer.request(queue.epoch());
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    let submitted = peer
        .recovery
        .last_submission()
        .expect("actual production recovery timestamp");

    // Holding the popped keyframe gives the recorded race a deterministic order:
    // epoch2 overflows before the real keyframe from epoch1 finishes decoding.
    assert!(queue.push(packets[6].clone(), true));
    let (mut keyframe, _, keyframe_epoch) = queue.wait_take().unwrap();
    for packet in &packets[7..11] {
        assert!(queue.push(packet.clone(), false));
    }
    assert!(!queue.push(packets[11].clone(), false));
    peer.request(queue.epoch());
    peer.recovery
        .synchronize_decoder(decoder.reference_identity());
    peer.recovery
        .submitted_input(keyframe_epoch, keyframe.timestamp_us, true);
    let picture = crate::viewer_pump::process_video_packet(
        &mut keyframe,
        None,
        &mut decoder,
        &callback,
        None,
        &mut pump_state,
        None,
    )
    .expect("real VP8 picture");
    peer.recovery.decoded(&picture);
    assert_eq!(received.try_recv().unwrap(), keyframe.timestamp_us);
    assert!(
        submitted.elapsed() < Duration::from_millis(350),
        "fixture setup/decode crossed the required sub500ms cooldown premise"
    );
    eprintln!(
        "recovery_chain_baseline {{\"decoded_pts\":{},\"old_request_age_us\":{},\"second_overflow_before_decode\":true,\"first_peer_request_observed\":true}}",
        keyframe.timestamp_us,
        submitted.elapsed().as_micros(),
    );
    peer.request(queue.epoch());
    peer.observe_request(submitted + Duration::from_millis(450));
    assert!(!queue.push(packets[11].clone(), false));
}

#[test]
fn later_keyframe_submission_does_not_erase_an_earlier_buffered_proof() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    let peer = ControlPeer::new();
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    peer.request(2);
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    let submitted = peer.recovery.last_submission().unwrap();
    peer.recovery
        .synchronize_decoder(decoder.reference_identity());
    peer.recovery
        .submitted_input(2, packets[6].timestamp_us, true);
    peer.recovery
        .synchronize_decoder(decoder.reference_identity());
    peer.recovery
        .submitted_input(3, packets[12].timestamp_us, true);
    // This isolates coordinator bookkeeping with real backend output. VP8 here
    // is synchronous; the separate dav1d fixture proves real buffered PTS.
    let picture = decode_backend_picture(&peer, packets[6].clone(), &mut decoder)
        .expect("actual earlier VP8 picture");
    peer.recovery.decoded(&picture);
    peer.request(3);
    assert!(submitted.elapsed() < Duration::from_millis(350));
    peer.observe_request(submitted + Duration::from_millis(450));
}

#[test]
fn duplicate_keyframe_submission_does_not_erase_a_buffered_proof() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    let peer = ControlPeer::new();
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    peer.request(2);
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    let submitted = peer.recovery.last_submission().unwrap();
    peer.recovery
        .synchronize_decoder(decoder.reference_identity());
    peer.recovery
        .submitted_input(2, packets[6].timestamp_us, true);
    peer.recovery
        .synchronize_decoder(decoder.reference_identity());
    peer.recovery
        .submitted_input(3, packets[12].timestamp_us, true);
    peer.recovery
        .synchronize_decoder(decoder.reference_identity());
    peer.recovery
        .submitted_input(3, packets[12].timestamp_us, true);
    let picture = decode_backend_picture(&peer, packets[6].clone(), &mut decoder)
        .expect("actual earlier VP8 picture");
    peer.recovery.decoded(&picture);
    peer.request(3);
    assert!(submitted.elapsed() < Duration::from_millis(350));
    peer.observe_request(submitted + Duration::from_millis(450));
}

#[test]
fn ongoing_native_decode_retries_an_unfulfilled_known_break_after_500ms() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    let peer = ControlPeer::new();
    let queue: EncodedQueue<VideoPacket> = EncodedQueue::default();
    peer.request(queue.epoch());
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    let submitted = peer.recovery.last_submission().unwrap();
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    let mut state = crate::viewer_pump::DecodePumpState::for_session(peer.transport.session());
    let (sent, received) = mpsc::channel();
    let callback: Arc<dyn FrameCallback> = Arc::new(Picture(sent));
    let mut malformed = packets[6].clone();
    malformed.payload = vec![0];
    assert!(queue.push(malformed, true));
    let (mut packet, _, epoch) = queue.wait_take().unwrap();
    assert!(
        decode_owned_video_packet(
            DecodePacketContext {
                epoch,
                transport_latency_ms: None,
            },
            &mut packet,
            &mut decoder,
            &callback,
            None,
            &mut state,
            &peer.recovery
        )
        .is_none()
    );
    // Admission of the malformed advertised keyframe opened the queue. A later
    // small delta reaches the actual native decode path without a new overflow.
    assert!(queue.push(packets[7].clone(), false));
    std::thread::sleep(Duration::from_millis(505));
    let (mut packet, _, epoch) = queue.wait_take().unwrap();
    let _ = decode_owned_video_packet(
        DecodePacketContext {
            epoch,
            transport_latency_ms: None,
        },
        &mut packet,
        &mut decoder,
        &callback,
        None,
        &mut state,
        &peer.recovery,
    );
    assert!(received.try_recv().is_err());
    assert!(submitted.elapsed() >= Duration::from_millis(500));
    peer.observe_request(Instant::now() + Duration::from_millis(150));
}

#[test]
fn stale_broken_epoch_cannot_reopen_an_already_validated_chain() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    let peer = ControlPeer::new();
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    peer.request(2);
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    decode_picture(&peer, 2, packets[6].clone(), &mut decoder).expect("actual healthy chain");
    // Receiver bookkeeping can finish after the decoder from the same queue
    // epoch. This old notification is not a new break.
    for _ in 0..256 {
        peer.request(2);
    }
    assert!(
        peer.received
            .recv_timeout(Duration::from_millis(100))
            .is_err()
    );
}

#[test]
fn pending_send_coalesces_only_the_latest_new_broken_chain() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    let peer = ControlPeer::new();
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    let control = ENGINE
        .lock()
        .with_session(&peer.transport.session(), |state| {
            state.control_stream.clone().unwrap()
        })
        .unwrap();
    let held = peer._runtime.block_on(control.lock());
    peer.request(2);
    decode_picture(&peer, 2, packets[6].clone(), &mut decoder).expect("actual valid picture");
    for epoch in 3..=256 {
        peer.request(epoch);
    }
    assert!(peer.received.try_recv().is_err());
    drop(held);
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    assert!(
        peer.received
            .recv_timeout(Duration::from_millis(100))
            .is_err()
    );
}

#[test]
fn decoder_replacement_retires_buffered_proof_and_old_health() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    let peer = ControlPeer::new();
    let mut old_decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    peer.request(2);
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    let submitted = peer.recovery.last_submission().unwrap();
    peer.recovery
        .synchronize_decoder(old_decoder.reference_identity());
    peer.recovery
        .submitted_input(2, packets[6].timestamp_us, true);
    let old_picture = decode_backend_picture(&peer, packets[6].clone(), &mut old_decoder)
        .expect("actual held old-backend picture");
    let mut replacement = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    peer.recovery
        .synchronize_decoder(replacement.reference_identity());
    peer.recovery.decoded(&old_picture);
    peer.request(3);
    assert_eq!(peer.recovery.last_submission(), Some(submitted));
    assert!(
        peer.received
            .recv_timeout(Duration::from_millis(100))
            .is_err()
    );
    decode_picture(&peer, 3, packets[12].clone(), &mut replacement)
        .expect("actual new-backend picture");
    peer.request(4);
    peer.observe_request(submitted + Duration::from_millis(450));
    // A subsequent real replacement must also discard prior decoder health,
    // rather than suppressing a known break at the same queue epoch forever.
    let final_decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    peer.recovery
        .synchronize_decoder(final_decoder.reference_identity());
    peer.request(3);
    // Request4 is still unfulfilled; no decoder reset bypasses its500ms bound.
    assert!(
        peer.received
            .recv_timeout(Duration::from_millis(100))
            .is_err()
    );
}

#[test]
fn reset_health_allows_same_epoch_break_but_duplicate_pts_cannot_fulfill_it() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    let peer = ControlPeer::new();
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    peer.request(2);
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    decode_picture(&peer, 2, packets[6].clone(), &mut decoder).unwrap();
    decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    peer.recovery
        .synchronize_decoder(decoder.reference_identity());
    peer.request(2);
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    let submitted = peer.recovery.last_submission().unwrap();
    decode_picture(&peer, 2, packets[6].clone(), &mut decoder).unwrap();
    peer.request(3);
    assert_eq!(peer.recovery.last_submission(), Some(submitted));
    assert!(
        peer.received
            .recv_timeout(Duration::from_millis(100))
            .is_err()
    );
    decode_picture(&peer, 2, packets[12].clone(), &mut decoder).unwrap();
    peer.observe_request(submitted + Duration::from_millis(450));
}

#[test]
fn candidate_bound_evicts_proof_conservatively_without_inventing_identity() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    let peer = ControlPeer::new();
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    peer.request(2);
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    let submitted = peer.recovery.last_submission().unwrap();
    peer.recovery
        .synchronize_decoder(decoder.reference_identity());
    // Coordinator admission seam; actual output below still comes from VP8.
    // There are64 bounded metadata candidates, never retained encoded packets.
    for pts in 1..=65 {
        peer.recovery.submitted_input(2, pts, true);
    }
    let old = decode_backend_picture(&peer, packets[0].clone(), &mut decoder).unwrap();
    peer.recovery.decoded(&old);
    peer.request(3);
    assert_eq!(peer.recovery.last_submission(), Some(submitted));
    assert!(
        peer.received
            .recv_timeout(Duration::from_millis(100))
            .is_err()
    );
    let mut current = packets[0].clone();
    current.timestamp_us = 65;
    let current = decode_backend_picture(&peer, current, &mut decoder).unwrap();
    peer.recovery.decoded(&current);
    peer.observe_request(submitted + Duration::from_millis(450));
}

// Test-only observer of the actual production queue. A clear-all baseline must
// fail within a bound; closing and joining on timeout cannot leave a waiter.
fn take_queued_prefix_packet(
    queue: &Arc<EncodedQueue<VideoPacket>>,
) -> Option<(VideoPacket, usize, u64)> {
    let watched = Arc::clone(queue);
    let (sent, received) = mpsc::channel();
    let worker = std::thread::spawn(move || sent.send(watched.wait_take()).unwrap());
    let observed = received.recv_timeout(Duration::from_millis(150));
    if observed.is_err() {
        queue.close();
    }
    worker.join().expect("actual queue observer must retire");
    observed.ok().flatten()
}

struct QueuePrefixPicture(mpsc::Sender<crate::LuminaVideoFrame>);

impl FrameCallback for QueuePrefixPicture {
    fn on_frame(&self, frame: crate::LuminaVideoFrame) {
        self.0.send(frame).unwrap();
    }
}

#[test]
fn queued_recovery_keyframe_survives_burst_and_refills_only_after_real_decode() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    assert!(packets[0].keyframe && packets[6].keyframe);
    assert!(packets[7..12].iter().all(|packet| !packet.keyframe));
    let peer = ControlPeer::new();
    let queue: Arc<EncodedQueue<VideoPacket>> = Arc::new(EncodedQueue::default());
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    let mut pump = crate::viewer_pump::DecodePumpState::for_session(peer.transport.session());
    let (pictures, received) = mpsc::channel();
    let callback: Arc<dyn FrameCallback> = Arc::new(QueuePrefixPicture(pictures));

    for packet in &packets[..ENCODED_QUEUE_CAPACITY] {
        assert!(queue.push(packet.clone(), packet.keyframe));
    }
    assert!(!queue.push(packets[4].clone(), false));
    peer.request(queue.epoch());
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    let original_submission = peer.recovery.last_submission().unwrap();
    let response_epoch = queue.epoch();

    // The genuine response AU is queued, never popped before this next burst.
    for packet in &packets[6..10] {
        assert!(queue.push(packet.clone(), packet.keyframe));
    }
    assert!(!queue.push(packets[10].clone(), false));
    let next_broken_epoch = queue.epoch();
    assert!(next_broken_epoch > response_epoch);
    peer.request(next_broken_epoch);
    for _ in 0..256 {
        assert!(!queue.push(packets[11].clone(), false));
        assert_eq!(queue.epoch(), next_broken_epoch);
    }
    assert!(
        peer.received.try_recv().is_err(),
        "encoded admission is not proof"
    );

    let (mut response, _, saved_epoch) = take_queued_prefix_packet(&queue)
        .expect("burst overflow discarded the authenticated recovery keyframe before decode");
    assert_eq!(response.timestamp_us, packets[6].timestamp_us);
    assert_eq!(
        saved_epoch, response_epoch,
        "retained AUs keep their original identity"
    );
    let picture = decode_owned_video_packet(
        DecodePacketContext {
            epoch: saved_epoch,
            transport_latency_ms: None,
        },
        &mut response,
        &mut decoder,
        &callback,
        None,
        &mut pump,
        &peer.recovery,
    )
    .expect("actual retained VP8 recovery keyframe must decode");
    assert_eq!(picture.timestamp_us(), response.timestamp_us);
    let actual = received
        .try_recv()
        .expect("actual production frame callback");
    assert_eq!((actual.width, actual.height, actual.stride), (64, 64, 256));
    assert_eq!(actual.data.len(), 64 * 64 * 4);
    assert_eq!(actual.timestamp_us, response.timestamp_us);
    peer.observe_request(original_submission + Duration::from_millis(450));
    assert!(
        original_submission.elapsed() < Duration::from_millis(500),
        "the actual new request must be observed before the unfulfilled retry interval"
    );

    for expected in &packets[7..10] {
        let (mut packet, _, epoch) = take_queued_prefix_packet(&queue)
            .expect("the admitted contiguous prefix must remain consumable");
        assert_eq!(packet.timestamp_us, expected.timestamp_us);
        assert_eq!(epoch, response_epoch);
        decode_owned_video_packet(
            DecodePacketContext {
                epoch,
                transport_latency_ms: None,
            },
            &mut packet,
            &mut decoder,
            &callback,
            None,
            &mut pump,
            &peer.recovery,
        )
        .expect("actual VP8 prefix remains reference-complete");
        assert_eq!(
            received.try_recv().unwrap().timestamp_us,
            expected.timestamp_us
        );
    }
    assert!(
        !queue.push(packets[11].clone(), false),
        "free queue slots cannot reopen admission after the dropped dependency"
    );
    queue.close();
    assert!(queue.wait_take().is_none());
}

#[test]
fn burst_retains_real_interframe_prefix_matching_complete_reference_decode() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    let mut oracle = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    let expected: Vec<_> = packets[..5]
        .iter()
        .map(|packet| {
            oracle
                .decode(
                    &packet.payload,
                    packet.timestamp_us,
                    packet.width,
                    packet.height,
                    packet.keyframe,
                )
                .unwrap()
                .expect("real independent complete VP8 reference decode")
                .rgba
        })
        .collect();
    let peer = ControlPeer::new();
    let queue: Arc<EncodedQueue<VideoPacket>> = Arc::new(EncodedQueue::default());
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    let mut pump = crate::viewer_pump::DecodePumpState::for_session(peer.transport.session());
    let (pictures, received) = mpsc::channel();
    let callback: Arc<dyn FrameCallback> = Arc::new(QueuePrefixPicture(pictures));

    assert!(queue.push(packets[0].clone(), true));
    let (mut first, _, epoch) = take_queued_prefix_packet(&queue).unwrap();
    decode_owned_video_packet(
        DecodePacketContext {
            epoch,
            transport_latency_ms: None,
        },
        &mut first,
        &mut decoder,
        &callback,
        None,
        &mut pump,
        &peer.recovery,
    )
    .expect("real baseline keyframe");
    assert_eq!(received.try_recv().unwrap().data, expected[0]);
    for packet in &packets[1..5] {
        assert!(!packet.keyframe);
        assert!(queue.push(packet.clone(), false));
    }
    assert!(!queue.push(packets[5].clone(), false));
    let broken_epoch = queue.epoch();
    peer.request(broken_epoch);
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    for index in 1..5 {
        let (mut packet, _, saved_epoch) = take_queued_prefix_packet(&queue)
            .expect("overflow erased an already admitted valid predictive prefix");
        assert_eq!(packet.timestamp_us, packets[index].timestamp_us);
        assert_eq!(saved_epoch, epoch);
        decode_owned_video_packet(
            DecodePacketContext {
                epoch: saved_epoch,
                transport_latency_ms: None,
            },
            &mut packet,
            &mut decoder,
            &callback,
            None,
            &mut pump,
            &peer.recovery,
        )
        .expect("real retained interframe must decode with complete references");
        let actual = received.try_recv().unwrap();
        assert_eq!(actual.timestamp_us, packets[index].timestamp_us);
        assert_eq!(
            actual.data, expected[index],
            "retained pixels must match full reference decode"
        );
        assert!(!queue.push(packets[5].clone(), false));
        assert_eq!(queue.epoch(), broken_epoch);
    }
    queue.close();
    assert!(queue.wait_take().is_none());
}

#[test]
fn fresh_real_keyframe_replaces_partially_drained_broken_prefix() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = encoded_packets();
    let peer = ControlPeer::new();
    let queue: Arc<EncodedQueue<VideoPacket>> = Arc::new(EncodedQueue::default());
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    let mut pump = crate::viewer_pump::DecodePumpState::for_session(peer.transport.session());
    let (pictures, received) = mpsc::channel();
    let callback: Arc<dyn FrameCallback> = Arc::new(QueuePrefixPicture(pictures));
    for packet in &packets[..4] {
        assert!(queue.push(packet.clone(), packet.keyframe));
    }
    assert!(!queue.push(packets[4].clone(), false));
    let broken_epoch = queue.epoch();
    for expected in &packets[..2] {
        let (mut packet, _, saved_epoch) = take_queued_prefix_packet(&queue)
            .expect("the old authenticated prefix must survive before replacement");
        assert_eq!(packet.timestamp_us, expected.timestamp_us);
        assert!(saved_epoch < broken_epoch);
        decode_owned_video_packet(
            DecodePacketContext {
                epoch: saved_epoch,
                transport_latency_ms: None,
            },
            &mut packet,
            &mut decoder,
            &callback,
            None,
            &mut pump,
            &peer.recovery,
        )
        .expect("real prefix decode before replacement");
        assert_eq!(
            received.try_recv().unwrap().timestamp_us,
            expected.timestamp_us
        );
    }
    // Only two slots remain; fullness must not be the replacement condition.
    assert!(queue.push(packets[6].clone(), true));
    assert!(queue.push(packets[7].clone(), false));
    for expected in &packets[6..8] {
        let (mut packet, _, epoch) = take_queued_prefix_packet(&queue).unwrap();
        assert_eq!(
            packet.timestamp_us, expected.timestamp_us,
            "fresh KF supersedes older pending AUs"
        );
        assert_eq!(epoch, broken_epoch);
        decode_owned_video_packet(
            DecodePacketContext {
                epoch,
                transport_latency_ms: None,
            },
            &mut packet,
            &mut decoder,
            &callback,
            None,
            &mut pump,
            &peer.recovery,
        )
        .expect("fresh real VP8 chain must remain decodable");
        assert_eq!(
            received.try_recv().unwrap().timestamp_us,
            expected.timestamp_us
        );
    }
    queue.close();
    assert!(queue.wait_take().is_none());
}

// The exact production source is included only in this test module so a local
// clock can consume deterministic samples without a shipping setter or ABI.
// Its own unit cases also exercise the actual global wrapper and concurrency.
#[path = "../../../lumina-capture/src/capture_clock.rs"]
mod actual_wall_capture_clock;

fn sampled_clock_vp8_keyframe(
    source_pts: u64,
    color: u8,
    encoder: &mut lumina_encode::vpx::VpxEncoder,
) -> VideoPacket {
    use lumina_capture::{CapturedFrame, PixelFormat};
    use lumina_encode::MotionMetrics;

    let source = CapturedFrame::from_cpu_pixels(
        64,
        64,
        256,
        source_pts,
        [color, 128, 128, 255].repeat(64 * 64),
        PixelFormat::Rgba,
    );
    let encoded = encoder
        .encode(&source, true, &MotionMetrics::default())
        .unwrap()
        .into_iter()
        .next()
        .expect("actual VP8 output from the controlled capture source");
    assert!(encoded.is_keyframe && !encoded.data.is_empty());
    // This is the existing host publication rule, applied before encryption.
    // Never replace metadata on a delayed decoder picture with current input.
    VideoPacket {
        timestamp_us: if encoded.timestamp_us == 0 {
            source.timestamp_us
        } else {
            encoded.timestamp_us
        },
        width: encoded.width,
        height: encoded.height,
        keyframe: encoded.is_keyframe,
        encrypted: false,
        payload: encoded.data,
    }
}

fn authenticate_sampled_clock_packet(
    mut plain: VideoPacket,
    encryptor: &mut lumina_crypto::Encryptor,
    decryptor: &parking_lot::Mutex<lumina_crypto::Decryptor>,
) -> VideoPacket {
    let original_pts = plain.timestamp_us;
    lumina_crypto::encrypt_video_packet(encryptor, &mut plain, &[]).unwrap();
    let mut replay = plain.clone();
    let mut forged = plain.clone();
    forged.timestamp_us = original_pts.checked_add(1).unwrap();
    assert!(
        !crate::viewer_pump::maybe_decrypt_packet(&mut forged, decryptor),
        "original capture PTS remains authenticated AAD"
    );
    assert!(
        crate::viewer_pump::maybe_decrypt_packet(&mut plain, decryptor),
        "fresh nonce authentication does not depend on source PTS ordering"
    );
    assert_eq!(plain.timestamp_us, original_pts);
    assert!(
        !crate::viewer_pump::maybe_decrypt_packet(&mut replay, decryptor),
        "the same authenticated wire record must remain a strict crypto replay"
    );
    plain
}

fn assert_sampled_clock_pixels(frame: &crate::LuminaVideoFrame, source_pts: u64, red: u8) -> u64 {
    assert_eq!((frame.width, frame.height, frame.stride), (64, 64, 256));
    assert_eq!(frame.timestamp_us, source_pts);
    assert_eq!(frame.data.len(), 64 * 64 * 4);
    // VP8 is lossy; these controlled solid scenes differ by150 red levels.
    // The24-level allowance covers codec/matrix quantization while their
    // accepted ranges remain disjoint. Old pixels stamped anew cannot pass.
    assert!(
        frame.data.as_chunks::<4>().0.iter().all(|pixel| {
            pixel[0].abs_diff(red) <= 24
                && pixel[1].abs_diff(128) <= 24
                && pixel[2].abs_diff(128) <= 24
                && pixel[3] == 255
        }),
        "actual decoded pixels must identify this controlled source scene"
    );
    frame
        .data
        .as_chunks::<4>()
        .0
        .iter()
        .map(|pixel| u64::from(pixel[0]))
        .sum::<u64>()
        / (64 * 64)
}

#[test]
fn sampled_wall_provider_recovery_is_live_after_backward_civil_sample() {
    use actual_wall_capture_clock::WallCaptureClock;
    use lumina_crypto::{Decryptor, Encryptor};
    use lumina_encode::{VideoEncoderConfig, vpx::VpxEncoder};

    let _serial = crate::engine::lock_engine_tests();
    let peer = ControlPeer::new();
    let queue: EncodedQueue<VideoPacket> = EncodedQueue::default();
    let mut clock = WallCaptureClock::default();
    let base = Instant::now();
    let mut encoder = VpxEncoder::new(VideoEncoderConfig {
        codec: VideoCodec::Vp8,
        encode_width: 64,
        encode_height: 64,
        ..VideoEncoderConfig::default()
    })
    .unwrap();
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    let mut pump = crate::viewer_pump::DecodePumpState::for_session(peer.transport.session());
    let (sent, received) = mpsc::channel();
    let callback: Arc<dyn FrameCallback> = Arc::new(QueuePrefixPicture(sent));
    let mut encryptor = Encryptor::new(&[96; 32]);
    let decryptor = parking_lot::Mutex::new(Decryptor::new(&[96; 32]));
    let mut original_submission = None;
    let mut first_pts = None;
    let mut red_means = Vec::new();

    // SAME fixture in baseline and corrected producer: controlled wall samples
    // enter the exact source helper before capture, encode, authentication or
    // actual decoder output. No OS clock changes or fictional Picture metadata.
    for (index, wall_sample) in [10_000_000_u64, 1_000_000_u64].into_iter().enumerate() {
        let source_pts = clock
            .stamp_sampled(base + Duration::from_micros(index as u64 * 16_666), || {
                Ok(wall_sample)
            })
            .unwrap();
        let plain =
            sampled_clock_vp8_keyframe(source_pts, if index == 0 { 55 } else { 205 }, &mut encoder);
        let packet = authenticate_sampled_clock_packet(plain, &mut encryptor, &decryptor);
        assert!(queue.push(packet, true));
        let (mut packet, _, epoch) = queue.wait_take().unwrap();
        let picture = decode_owned_video_packet(
            DecodePacketContext {
                epoch,
                transport_latency_ms: None,
            },
            &mut packet,
            &mut decoder,
            &callback,
            None,
            &mut pump,
            &peer.recovery,
        )
        .expect("actual provider output must decode before the liveness assertion");
        assert_eq!(picture.timestamp_us(), source_pts);
        assert_eq!(picture.reference(), decoder.reference_identity());
        let frame = received
            .try_recv()
            .expect("actual controlled source callback");
        red_means.push(assert_sampled_clock_pixels(
            &frame,
            source_pts,
            if index == 0 { 55 } else { 205 },
        ));
        eprintln!(
            "actual sampled wall provider index={index} wall_sample={wall_sample} source_pts={source_pts} decoded_pts={} queue_epoch={epoch}",
            picture.timestamp_us()
        );
        if index == 0 {
            first_pts = Some(source_pts);
            queue.invalidate();
            peer.request(queue.epoch());
            peer.observe_request(Instant::now() + Duration::from_millis(150));
            original_submission = peer.recovery.last_submission();
        }
    }
    assert_eq!(red_means.len(), 2);
    assert!(
        red_means[1] > red_means[0] + 100,
        "both actual decoder pictures must represent independently different source scenes"
    );
    queue.invalidate();
    peer.request(queue.epoch());
    let submitted = original_submission.expect("real original recovery request");
    // Baseline reaches this assertion with an actual authenticated/decode
    // source PTS1000000. Corrected helper reaches it with PTS10016666. The
    // assertion, samples, codec, owner, epoch and retry policy are unchanged.
    peer.observe_request(submitted + Duration::from_millis(450));
    assert!(submitted.elapsed() < Duration::from_millis(500));
    assert_eq!(first_pts, Some(10_000_000));
    queue.close();
    assert!(queue.wait_take().is_none());
}

#[test]
fn fresh_nonce_duplicate_provider_pts_cannot_fulfill_recovery_after_decoder_reset() {
    use actual_wall_capture_clock::WallCaptureClock;
    use lumina_crypto::{Decryptor, Encryptor};
    use lumina_encode::{VideoEncoderConfig, vpx::VpxEncoder};

    let _serial = crate::engine::lock_engine_tests();
    let peer = ControlPeer::new();
    let queue: EncodedQueue<VideoPacket> = EncodedQueue::default();
    let mut clock = WallCaptureClock::default();
    let base = Instant::now();
    let source_pts = clock.stamp_sampled(base, || Ok(10_000_000)).unwrap();
    let mut encoder = VpxEncoder::new(VideoEncoderConfig {
        codec: VideoCodec::Vp8,
        encode_width: 64,
        encode_height: 64,
        ..VideoEncoderConfig::default()
    })
    .unwrap();
    let original = sampled_clock_vp8_keyframe(source_pts, 55, &mut encoder);
    let mut encryptor = Encryptor::new(&[97; 32]);
    let decryptor = parking_lot::Mutex::new(Decryptor::new(&[97; 32]));
    let mut decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    let mut pump = crate::viewer_pump::DecodePumpState::for_session(peer.transport.session());
    let (sent, received) = mpsc::channel();
    let callback: Arc<dyn FrameCallback> = Arc::new(QueuePrefixPicture(sent));
    let first = authenticate_sampled_clock_packet(original.clone(), &mut encryptor, &decryptor);
    assert!(queue.push(first, true));
    let (mut packet, _, epoch) = queue.wait_take().unwrap();
    let picture = decode_owned_video_packet(
        DecodePacketContext {
            epoch,
            transport_latency_ms: None,
        },
        &mut packet,
        &mut decoder,
        &callback,
        None,
        &mut pump,
        &peer.recovery,
    )
    .expect("actual first capture picture");
    assert_eq!(picture.timestamp_us(), source_pts);
    assert_sampled_clock_pixels(&received.try_recv().unwrap(), source_pts, 55);

    // A real new decoder retires its prior reference identity. Fresh AEAD
    // nonce authenticates a duplicate actual AU, but cannot clear lifetime MAX.
    decoder = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
    peer.recovery
        .synchronize_decoder(decoder.reference_identity());
    queue.invalidate();
    peer.request(queue.epoch());
    peer.observe_request(Instant::now() + Duration::from_millis(150));
    let submitted = peer.recovery.last_submission().unwrap();
    let duplicate = authenticate_sampled_clock_packet(original, &mut encryptor, &decryptor);
    assert!(queue.push(duplicate, true));
    let (mut packet, _, epoch) = queue.wait_take().unwrap();
    let picture = decode_owned_video_packet(
        DecodePacketContext {
            epoch,
            transport_latency_ms: None,
        },
        &mut packet,
        &mut decoder,
        &callback,
        None,
        &mut pump,
        &peer.recovery,
    )
    .expect("actual duplicate source AU decodes on the real replacement backend");
    assert_eq!(picture.timestamp_us(), source_pts);
    assert_eq!(picture.reference(), decoder.reference_identity());
    assert_sampled_clock_pixels(&received.try_recv().unwrap(), source_pts, 55);
    queue.invalidate();
    peer.request(queue.epoch());
    assert_eq!(peer.recovery.last_submission(), Some(submitted));
    assert!(
        peer.received
            .recv_timeout(Duration::from_millis(100))
            .is_err()
    );
    assert!(submitted.elapsed() < Duration::from_millis(500));

    // A genuinely new provider sample remains usable after that rejection.
    let fresh_pts = clock
        .stamp_sampled(base + Duration::from_micros(16_666), || Ok(10_016_666))
        .unwrap();
    assert!(fresh_pts > source_pts);
    let fresh = sampled_clock_vp8_keyframe(fresh_pts, 205, &mut encoder);
    let fresh = authenticate_sampled_clock_packet(fresh, &mut encryptor, &decryptor);
    assert!(queue.push(fresh, true));
    let (mut packet, _, epoch) = queue.wait_take().unwrap();
    let picture = decode_owned_video_packet(
        DecodePacketContext {
            epoch,
            transport_latency_ms: None,
        },
        &mut packet,
        &mut decoder,
        &callback,
        None,
        &mut pump,
        &peer.recovery,
    )
    .expect("actual newer source picture must remain usable");
    assert_eq!(picture.timestamp_us(), fresh_pts);
    assert_sampled_clock_pixels(&received.try_recv().unwrap(), fresh_pts, 205);
    queue.invalidate();
    peer.request(queue.epoch());
    peer.observe_request(submitted + Duration::from_millis(450));
    assert!(submitted.elapsed() < Duration::from_millis(500));
    queue.close();
    assert!(queue.wait_take().is_none());
}
