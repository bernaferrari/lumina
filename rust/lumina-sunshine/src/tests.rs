use super::*;

#[test]
fn endpoint_supports_dns_ipv4_ipv6_and_sunshine_port_families() {
    let default = SunshineEndpoint::parse("omarchy").unwrap();
    assert_eq!(default.host(), "omarchy");
    assert_eq!(default.base_port(), 47_989);
    assert_eq!(default.https_port(), 47_984);
    assert_eq!(default.rtsp_port(), 48_010);
    assert_eq!(default.video_port(), 47_998);
    assert_eq!(default.control_port(), 47_999);
    assert_eq!(default.audio_port(), 48_000);

    let custom = SunshineEndpoint::parse("desktop.tailnet.ts.net:48089").unwrap();
    assert_eq!(custom.base_port(), 48_089);
    assert_eq!(custom.https_port(), 48_084);
    assert_eq!(
        custom.rtsp_url(custom.rtsp_port()),
        "rtsp://desktop.tailnet.ts.net:48110"
    );

    let ipv6 = SunshineEndpoint::parse("[2001:db8::10]:48089").unwrap();
    assert_eq!(ipv6.host(), "2001:db8::10");
    assert_eq!(
        ipv6.rtsp_url(ipv6.rtsp_port()),
        "rtsp://[2001:db8::10]:48110"
    );
    assert!(SunshineEndpoint::parse("2001:db8::10").is_err());
    assert!(SunshineEndpoint::parse("desktop:1028").is_err());
    assert!(SunshineEndpoint::parse("desktop:65515").is_err());
}

#[test]
fn dns_candidates_prefer_ipv4_but_explicit_ipv6_stays_ipv6() {
    let mixed = order_host_candidates(
        "sunshine.example",
        vec![
            "[2001:db8::10]:48010".parse().unwrap(),
            "192.0.2.10:48010".parse().unwrap(),
        ],
    )
    .unwrap();
    assert_eq!(mixed[0], "192.0.2.10:48010".parse().unwrap());

    let ipv6 = order_host_candidates(
        "2001:db8::10",
        vec![
            "[2001:db8::10]:48010".parse().unwrap(),
            "192.0.2.10:48010".parse().unwrap(),
        ],
    )
    .unwrap();
    assert_eq!(ipv6[0], "[2001:db8::10]:48010".parse().unwrap());
    assert!(order_host_candidates("sunshine.example", Vec::new()).is_err());
}

#[test]
fn receive_sockets_are_unique_and_ignore_occupied_legacy_defaults() {
    // These ports are in the OS ephemeral range. Another process may already
    // provide the occupied-port condition. Keep every socket we do acquire.
    let _legacy = [50000, 50001].map(|port| match UdpSocket::bind(("0.0.0.0", port)) {
        Ok(socket) => Some(socket),
        Err(error) if error.kind() == std::io::ErrorKind::AddrInUse => None,
        Err(error) => panic!("cannot reserve legacy port {port}: {error}"),
    });
    let endpoint = SunshineEndpoint::new("127.0.0.1", DEFAULT_SUNSHINE_PORT).unwrap();
    let first = allocate_receive_sockets(&endpoint).unwrap();
    let second = allocate_receive_sockets(&endpoint).unwrap();
    let first_ports = [
        first.video.local_addr().unwrap().port(),
        first.audio.local_addr().unwrap().port(),
    ];
    let second_ports = [
        second.video.local_addr().unwrap().port(),
        second.audio.local_addr().unwrap().port(),
    ];
    assert_ne!(first_ports[0], first_ports[1]);
    assert_ne!(second_ports[0], second_ports[1]);
    assert!(
        first_ports
            .iter()
            .all(|port| ![50000, 50001].contains(port))
    );
    assert!(
        second_ports
            .iter()
            .all(|port| ![50000, 50001].contains(port))
    );
    assert!(first_ports.iter().all(|port| !second_ports.contains(port)));
}

#[test]
fn setup_ownership_disarms_without_cancelling_a_resumed_session() {
    let identity = Identity::generate("test").unwrap();
    let https = starfire_core::https::HttpsClient::new(&identity.cert_pem, &identity.key_pem, None)
        .unwrap();
    let setup = SessionSetup::new(PairedClient::new(
        https,
        "127.0.0.1",
        DEFAULT_SUNSHINE_PORT - 5,
        &identity.unique_id,
    ));
    let _client = setup.disarm();
}

#[test]
fn codec_mode_bits_are_independent() {
    assert!(codec_advertised(0x10101, Codec::Av1));
    assert!(codec_advertised(0x10101, Codec::Hevc));
    assert!(codec_advertised(0x101, Codec::H264));
    assert!(!codec_advertised(0x100, Codec::Av1));
}
#[test]
fn resume_is_limited_to_the_advertised_desktop_app() {
    assert!(can_resume_desktop(881448767, "881448767"));
    assert!(!can_resume_desktop(123, "881448767"));
    assert!(!can_resume_desktop(0, "881448767"));
}
#[test]
fn session_is_thread_safe_for_ffi_storage() {
    fn assert_send<T: Send>() {}
    assert_send::<Session>();
}
#[test]
fn rejects_unpaired_identity() {
    let id = Identity::generate("test").unwrap();
    let result = Session::start(
        "127.0.0.1",
        &id,
        SessionConfig {
            width: 1920,
            height: 1080,
            fps: 60,
            bitrate_kbps: 10_000,
            codec: Codec::Av1,
        },
    );
    assert!(result.is_err());
    assert!(
        result
            .err()
            .unwrap()
            .to_string()
            .contains("server certificate")
    );
}
#[test]
fn rejects_bad_pin() {
    let id = Identity::generate("test").unwrap();
    assert!(pair("127.0.0.1", "abc", id).is_err());
}

#[test]
fn rejects_oversized_pairing_device_names_before_network_io() {
    let id = Identity::generate("x".repeat(MAX_DEVICE_NAME_BYTES + 1)).unwrap();
    let error = pair("127.0.0.1", "1234", id).unwrap_err();
    assert!(error.to_string().contains("128-byte pairing limit"));
}

#[test]
fn utf8_text_packet_uses_sunshine_magic_and_bounded_length() {
    let packet = encode_text_input("Olá").unwrap();
    assert_eq!(&packet[0..2], &[0x06, 0x02]);
    assert_eq!(&packet[6..10], &[0x17, 0, 0, 0]);
    assert_eq!(&packet[10..], "Olá".as_bytes());
    assert!(encode_text_input(&"x".repeat(33)).is_err());
}

#[test]
fn fractional_motion_is_carried_between_packets() {
    let mut remainder = 0.0;
    assert_eq!(accumulate_delta(&mut remainder, 0.4), 0);
    assert_eq!(accumulate_delta(&mut remainder, 0.4), 1);
    assert!((remainder - (-0.2)).abs() < f32::EPSILON);
}

#[test]
fn audio_packet_parser_strips_rtp_headers_extensions_and_padding() {
    let mut packet = vec![
        0xb1, 0xe1, // RTP v2, one CSRC, extension, padding, marker + Opus
        0x12, 0x34, // sequence
        0x01, 0x02, 0x03, 0x04, // timestamp
        0x05, 0x06, 0x07, 0x08, // SSRC
        0x09, 0x0a, 0x0b, 0x0c, // CSRC
        0x10, 0x00, 0x00, 0x01, // extension profile + one 32-bit word
        0xaa, 0xbb, 0xcc, 0xdd, // extension data
        0xde, 0xad, // Opus payload
        0x00, 0x02, // two bytes of RTP padding; only the last byte is the count
    ];
    let parsed = AudioPacket::parse(&packet).unwrap();
    assert_eq!(parsed.kind, AudioPacketKind::Opus);
    assert_eq!(parsed.sequence, 0x1234);
    assert_eq!(parsed.timestamp, 0x01020304);
    assert_eq!(parsed.ssrc, 0x05060708);
    assert!(parsed.marker);
    assert_eq!(parsed.payload, vec![0xde, 0xad]);

    packet[1] = AUDIO_FEC_PAYLOAD_TYPE;
    let fec = AudioPacket::parse(&packet).unwrap();
    assert_eq!(fec.kind, AudioPacketKind::Fec);
}

#[test]
fn audio_packet_parser_rejects_unsupported_or_malformed_datagrams() {
    assert_eq!(
        AudioPacket::parse(&[0; AUDIO_RTP_HEADER_LEN]),
        Err(AudioPacketError::UnsupportedVersion)
    );

    let mut unsupported = vec![0x80, 96, 0, 1, 0, 0, 0, 1, 0, 0, 0, 1, 0xaa];
    assert_eq!(
        AudioPacket::parse(&unsupported),
        Err(AudioPacketError::UnsupportedPayloadType(96))
    );

    unsupported[1] = AUDIO_OPUS_PAYLOAD_TYPE;
    unsupported.truncate(AUDIO_RTP_HEADER_LEN);
    assert_eq!(
        AudioPacket::parse(&unsupported),
        Err(AudioPacketError::EmptyPayload)
    );

    let mut bad_padding = vec![
        0xa0,
        AUDIO_OPUS_PAYLOAD_TYPE,
        0,
        1,
        0,
        0,
        0,
        1,
        0,
        0,
        0,
        1,
        0x02,
    ];
    assert_eq!(
        AudioPacket::parse(&bad_padding),
        Err(AudioPacketError::InvalidPadding)
    );
    bad_padding.push(0x03);
    assert_eq!(
        AudioPacket::parse(&bad_padding),
        Err(AudioPacketError::InvalidPadding)
    );

    let zero_count_padding = [
        0xa0,
        AUDIO_OPUS_PAYLOAD_TYPE,
        0,
        1,
        0,
        0,
        0,
        1,
        0,
        0,
        0,
        1,
        0xaa,
        0,
    ];
    assert_eq!(
        AudioPacket::parse(&zero_count_padding),
        Err(AudioPacketError::InvalidPadding)
    );

    let all_padding = [
        0xa0,
        AUDIO_OPUS_PAYLOAD_TYPE,
        0,
        1,
        0,
        0,
        0,
        1,
        0,
        0,
        0,
        1,
        0,
        0x02,
    ];
    assert_eq!(
        AudioPacket::parse(&all_padding),
        Err(AudioPacketError::EmptyPayload)
    );

    let mut nonuniform_padding = vec![
        0xa0,
        AUDIO_OPUS_PAYLOAD_TYPE,
        0,
        1,
        0,
        0,
        0,
        1,
        0,
        0,
        0,
        1,
        0xaa,
        0xde,
        0x01,
        0x02,
    ];
    assert_eq!(
        AudioPacket::parse(&nonuniform_padding).unwrap().payload,
        vec![0xaa, 0xde]
    );
    nonuniform_padding.resize(MAX_DATAGRAM + 1, 0);
    assert_eq!(
        AudioPacket::parse(&nonuniform_padding),
        Err(AudioPacketError::DatagramTooLarge)
    );
}

#[test]
fn deterministic_malformed_audio_sweep_never_panics() {
    let mut state = 0x517c_c1b7u32;
    for length in 0..=MAX_DATAGRAM + 32 {
        let mut datagram = Vec::with_capacity(length);
        for _ in 0..length {
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            datagram.push(state as u8);
        }
        let result = std::panic::catch_unwind(|| {
            let _ = AudioPacket::parse(&datagram);
        });
        assert!(result.is_ok(), "random audio datagram panicked at {length}");
    }
}

#[test]
fn audio_queue_is_bounded_and_biases_toward_current_packets() {
    let mut queue = AudioQueue::default();
    for sequence in 0..=MAX_AUDIO_QUEUE as u16 {
        queue.record_datagram();
        queue.push(TimedAudioPacket {
            packet: AudioPacket {
                kind: AudioPacketKind::Opus,
                sequence,
                timestamp: u32::from(sequence),
                ssrc: 7,
                marker: false,
                payload: vec![0xf8],
            },
            local_timestamp_us: 0,
            media_timestamp_us: i64::from(sequence),
            presentation_timestamp_us: timing::AUDIO_STARTUP_LATENCY_US as i64,
            sync_decision: AvSyncDecision {
                action: SyncAction::AwaitOtherStream,
                skew_us: 0,
                confidence: SyncConfidence::LocalArrivalOnly,
            },
        });
    }

    assert_eq!(queue.stats.datagrams_received, (MAX_AUDIO_QUEUE + 1) as u64);
    assert_eq!(queue.stats.valid_packets, (MAX_AUDIO_QUEUE + 1) as u64);
    assert_eq!(queue.stats.opus_packets, (MAX_AUDIO_QUEUE + 1) as u64);
    assert_eq!(queue.stats.dropped_packets, 1);
    assert_eq!(
        queue
            .pop_ready(timing::AUDIO_STARTUP_LATENCY_US)
            .unwrap()
            .packet
            .sequence,
        1
    );
    assert_eq!(queue.stats.delivered_packets, 1);
}

#[test]
fn audio_queue_reorders_wraps_and_rejects_duplicates() {
    let mut queue = AudioQueue::default();
    for sequence in [u16::MAX - 1, u16::MAX, 0] {
        queue.push(TimedAudioPacket {
            packet: AudioPacket {
                kind: AudioPacketKind::Opus,
                sequence,
                timestamp: u32::from(sequence),
                ssrc: 7,
                marker: false,
                payload: vec![0xf8],
            },
            local_timestamp_us: 0,
            media_timestamp_us: 0,
            presentation_timestamp_us: timing::AUDIO_STARTUP_LATENCY_US as i64,
            sync_decision: AvSyncDecision::await_other_stream(),
        });
    }
    queue.push(TimedAudioPacket {
        packet: AudioPacket {
            kind: AudioPacketKind::Opus,
            sequence: u16::MAX,
            timestamp: 0,
            ssrc: 7,
            marker: false,
            payload: vec![0xf8],
        },
        local_timestamp_us: 0,
        media_timestamp_us: 0,
        presentation_timestamp_us: timing::AUDIO_STARTUP_LATENCY_US as i64,
        sync_decision: AvSyncDecision::await_other_stream(),
    });
    assert_eq!(queue.stats.duplicate_packets, 1);
    assert_eq!(
        queue
            .pop_ready(timing::AUDIO_STARTUP_LATENCY_US)
            .unwrap()
            .packet
            .sequence,
        u16::MAX - 1
    );
    assert_eq!(
        queue
            .pop_ready(timing::AUDIO_STARTUP_LATENCY_US)
            .unwrap()
            .packet
            .sequence,
        u16::MAX
    );
    assert_eq!(
        queue
            .pop_ready(timing::AUDIO_STARTUP_LATENCY_US)
            .unwrap()
            .packet
            .sequence,
        0
    );
}

#[test]
fn audio_queue_holds_until_the_declared_startup_latency() {
    let mut queue = AudioQueue::default();
    queue.push(TimedAudioPacket {
        packet: AudioPacket {
            kind: AudioPacketKind::Opus,
            sequence: 1,
            timestamp: 1,
            ssrc: 7,
            marker: false,
            payload: vec![0xf8],
        },
        local_timestamp_us: 0,
        media_timestamp_us: 0,
        presentation_timestamp_us: timing::AUDIO_STARTUP_LATENCY_US as i64,
        sync_decision: AvSyncDecision::await_other_stream(),
    });
    assert!(
        queue
            .pop_ready(timing::AUDIO_STARTUP_LATENCY_US - 1)
            .is_none()
    );
    assert_eq!(
        queue
            .pop_ready(timing::AUDIO_STARTUP_LATENCY_US)
            .unwrap()
            .packet
            .sequence,
        1
    );
    assert_eq!(queue.stats.startup_holds, 1);
}

#[test]
fn audio_queue_evicts_packets_older_than_the_latency_bound() {
    let mut queue = AudioQueue::default();
    for (sequence, local_timestamp_us) in [(1, 0), (2, timing::MAX_AUDIO_QUEUE_AGE_US + 1)] {
        queue.push(TimedAudioPacket {
            packet: AudioPacket {
                kind: AudioPacketKind::Opus,
                sequence,
                timestamp: u32::from(sequence),
                ssrc: 7,
                marker: false,
                payload: vec![0xf8],
            },
            local_timestamp_us,
            media_timestamp_us: 0,
            presentation_timestamp_us: timing::AUDIO_STARTUP_LATENCY_US as i64,
            sync_decision: AvSyncDecision::await_other_stream(),
        });
    }
    assert_eq!(queue.stats.expired_packets, 1);
    assert_eq!(queue.stats.queue_depth, 1);
    assert_eq!(
        queue
            .pop_ready(timing::MAX_AUDIO_QUEUE_AGE_US + 1 + timing::AUDIO_STARTUP_LATENCY_US)
            .unwrap()
            .packet
            .sequence,
        2
    );
}

#[test]
fn audio_queue_pop_expires_without_new_arrivals_exactly_once() {
    fn packet(sequence: u16) -> TimedAudioPacket {
        TimedAudioPacket {
            packet: AudioPacket {
                kind: AudioPacketKind::Opus,
                sequence,
                timestamp: u32::from(sequence),
                ssrc: 7,
                marker: false,
                payload: vec![0xf8],
            },
            local_timestamp_us: 0,
            media_timestamp_us: 0,
            presentation_timestamp_us: timing::AUDIO_STARTUP_LATENCY_US as i64,
            sync_decision: AvSyncDecision::await_other_stream(),
        }
    }

    let mut queue = AudioQueue::default();
    queue.push(packet(1));
    queue.push(packet(2));
    let boundary = timing::MAX_AUDIO_QUEUE_AGE_US;
    assert_eq!(queue.pop_ready(boundary).unwrap().packet.sequence, 1);
    assert_eq!(queue.stats.expired_packets, 0);

    let expired_now = timing::MAX_AUDIO_QUEUE_AGE_US + 1;
    assert!(queue.pop_ready(expired_now).is_none());
    assert_eq!(queue.stats.expired_packets, 1);
    assert_eq!(queue.stats.dropped_packets, 1);
    assert_eq!(queue.stats.queue_depth, 0);
    assert!(queue.pop_ready(expired_now).is_none());
    assert_eq!(queue.stats.expired_packets, 1);
    assert_eq!(queue.stats.dropped_packets, 1);
}

#[test]
fn video_queue_is_count_and_age_bounded() {
    let mut queue = VideoQueue::default();
    for frame_index in 0..timing::MAX_VIDEO_QUEUE_FRAMES as u32 {
        queue.push(EncodedFrame {
            payload: vec![frame_index as u8],
            width: 1,
            height: 1,
            keyframe: frame_index == 0,
            timestamp: frame_index as u64,
            frame_index,
            host_latency_tenths_ms: 0,
            local_timestamp_us: 0,
            frame_timestamp_us: i64::from(frame_index),
            capture_timestamp_us: i64::from(frame_index),
            sync_decision: AvSyncDecision::await_other_stream(),
            codec: Codec::H264,
        });
    }
    assert_eq!(
        queue.stats.max_queue_depth as usize,
        timing::MAX_VIDEO_QUEUE_FRAMES
    );
    queue.push(EncodedFrame {
        payload: vec![9],
        width: 1,
        height: 1,
        keyframe: false,
        timestamp: 3,
        frame_index: 3,
        host_latency_tenths_ms: 0,
        local_timestamp_us: timing::MAX_VIDEO_QUEUE_AGE_US + 1,
        frame_timestamp_us: 3,
        capture_timestamp_us: 3,
        sync_decision: AvSyncDecision::await_other_stream(),
        codec: Codec::H264,
    });
    assert!(queue.stats.expired_frames > 0);
    assert!(queue.frames.len() <= timing::MAX_VIDEO_QUEUE_FRAMES);
}

#[test]
fn video_queue_orders_wrapped_frame_indices_without_rewinding() {
    let mut queue = VideoQueue::default();
    for (frame_index, keyframe) in [(u32::MAX, true), (0, false)] {
        queue.push(EncodedFrame {
            payload: vec![0],
            width: 1,
            height: 1,
            keyframe,
            timestamp: frame_index as u64,
            frame_index,
            host_latency_tenths_ms: 0,
            local_timestamp_us: 0,
            frame_timestamp_us: 0,
            capture_timestamp_us: 0,
            sync_decision: AvSyncDecision::await_other_stream(),
            codec: Codec::H264,
        });
    }
    assert_eq!(queue.pop(0).unwrap().frame_index, u32::MAX);
    assert_eq!(queue.pop(0).unwrap().frame_index, 0);
    assert!(queue.pop(0).is_none());
}

#[test]
fn video_queue_drops_dependent_frames_after_overflow_or_expiry() {
    fn frame(frame_index: u32, keyframe: bool, local_timestamp_us: u64) -> EncodedFrame {
        EncodedFrame {
            payload: vec![frame_index as u8],
            width: 1,
            height: 1,
            keyframe,
            timestamp: frame_index as u64,
            frame_index,
            host_latency_tenths_ms: 0,
            local_timestamp_us,
            frame_timestamp_us: i64::from(frame_index),
            capture_timestamp_us: i64::from(frame_index),
            sync_decision: AvSyncDecision::await_other_stream(),
            codec: Codec::H264,
        }
    }

    let mut overflowed = VideoQueue::default();
    overflowed.push(frame(0, true, 0));
    overflowed.push(frame(1, false, 0));
    overflowed.push(frame(2, false, 0));
    overflowed.push(frame(3, false, 0));
    assert!(overflowed.awaiting_keyframe);
    assert!(overflowed.pop(0).is_none());
    assert!(overflowed.pending_keyframe_request);
    assert!(!overflowed.recovery_due(false, Duration::from_millis(249)));
    assert!(overflowed.recovery_due(false, Duration::from_millis(250)));
    overflowed.clear_keyframe_request();
    assert!(!overflowed.pending_keyframe_request);
    assert!(!overflowed.recovery_due(false, Duration::from_millis(499)));
    assert!(overflowed.recovery_due(false, Duration::from_millis(500)));

    overflowed.push(frame(4, true, 0));
    assert!(!overflowed.awaiting_keyframe);
    assert!(!overflowed.pending_keyframe_request);
    assert!(!overflowed.recovery_due(false, Duration::from_millis(500)));
    assert!(overflowed.recovery_due(true, Duration::from_millis(500)));

    let mut unsent = VideoQueue::default();
    unsent.push(frame(0, true, 0));
    unsent.push(frame(1, false, 0));
    unsent.push(frame(2, false, 0));
    unsent.push(frame(3, false, 0));
    assert!(unsent.pending_keyframe_request);
    unsent.push(frame(4, true, 0));
    assert!(!unsent.pending_keyframe_request);

    let mut replaced = VideoQueue::default();
    replaced.push(frame(0, true, 0));
    replaced.push(frame(1, false, 0));
    replaced.push(frame(2, false, 0));
    let dropped_before = replaced.stats.dropped_frames;
    replaced.push(frame(3, true, 0));
    assert_eq!(replaced.stats.dropped_frames, dropped_before + 3);
    assert_eq!(replaced.frames.len(), 1);

    let mut expired = VideoQueue::default();
    expired.push(frame(0, true, 0));
    expired.push(frame(1, false, timing::MAX_VIDEO_QUEUE_AGE_US / 2));
    expired.push(frame(2, false, timing::MAX_VIDEO_QUEUE_AGE_US + 1));
    assert!(expired.awaiting_keyframe);
    assert!(expired.pop(timing::MAX_VIDEO_QUEUE_AGE_US + 1).is_none());
}
