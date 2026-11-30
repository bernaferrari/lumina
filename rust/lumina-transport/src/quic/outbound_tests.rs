use super::*;

#[tokio::test]
async fn interrupted_control_record_reset_prevents_envelope_reuse() {
    let server = QuicServer::new(QuicConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        ..QuicConfig::default()
    })
    .unwrap();
    // Constrain real peer credit so cancellation interrupts this record,
    // rather than merely timing an entirely buffered write.
    let mut transport = quinn::TransportConfig::default();
    transport.stream_receive_window(32u32.into());
    transport.receive_window(64u32.into());
    server.endpoint.set_server_config(Some(
        tls::server_config_with_transport(server.identity(), Arc::new(transport)).unwrap(),
    ));
    let address = server.local_addr().unwrap();
    let client = QuicClient::new(QuicConfig::client_for(address), server.identity()).unwrap();
    let (host, viewer) = tokio::join!(server.accept(), client.connect(address));
    let host = host.unwrap();
    let viewer = viewer.unwrap();
    viewer.set_send_buffer_limit(16);
    let control = viewer.open_control_stream().await.unwrap();
    let (mut writer, _) = control.into_split().unwrap();
    let mut peer = host.accept_control_stream().await.unwrap();
    // Plaintext before authentication, so only a handshake kind may be written.
    let record = ControlMessage {
        kind: lumina_core::control::MSG_HANDSHAKE,
        payload: vec![0x5a; 128],
    };
    assert!(
        time::timeout(Duration::from_millis(50), writer.send_message(&record))
            .await
            .is_err()
    );
    assert!(
        time::timeout(Duration::from_millis(10), peer.recv_message())
            .await
            .is_err()
    );
    assert!(
        !peer.recv_buf.is_empty(),
        "real interrupted record must have a received prefix"
    );
    assert!(
        peer.recv_buf.len() < record.encode().len(),
        "record must remain incomplete before reset"
    );
    writer.abort_pending_record();
    let recovery = ControlMessage {
        kind: lumina_core::control::MSG_HANDSHAKE,
        payload: Vec::new(),
    };
    assert!(
        time::timeout(Duration::from_secs(1), writer.send_message(&recovery))
            .await
            .unwrap()
            .is_err(),
        "an interrupted envelope must never accept another control record"
    );
    assert!(
        time::timeout(Duration::from_secs(1), peer.recv_message())
            .await
            .unwrap()
            .is_err(),
        "peer must observe terminal reset rather than malformed record reuse"
    );
}

#[tokio::test]
async fn shared_control_sender_prevents_exclusive_split_and_is_reused() {
    let server = QuicServer::new(QuicConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        ..QuicConfig::default()
    })
    .unwrap();
    let address = server.local_addr().unwrap();
    let client = QuicClient::new(QuicConfig::client_for(address), server.identity()).unwrap();
    let (host, viewer) = tokio::join!(server.accept(), client.connect(address));
    let _host = host.unwrap();
    let viewer = viewer.unwrap();
    let mut control = viewer.open_control_stream().await.unwrap();
    let first = control.split_sender();
    let second = control.split_sender();
    assert!(
        Arc::ptr_eq(&first.0, &second.0),
        "repeated split_sender calls must share the same outbound writer"
    );
    assert!(matches!(
        control.into_split(),
        Err(LuminaError::Transport(_))
    ));
}

#[tokio::test]
async fn reliable_video_write_to_a_viewer_that_stopped_reading_times_out() {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let server = QuicServer::new(QuicConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        ..QuicConfig::default()
    })
    .unwrap();
    // Tiny viewer receive credit: the packet below can never be buffered.
    let mut transport = tls::transport_config(false, 30_000);
    Arc::get_mut(&mut transport)
        .unwrap()
        .stream_receive_window(1024u32.into())
        .receive_window(2048u32.into());
    let address = server.local_addr().unwrap();
    let mut endpoint = quinn::Endpoint::client("127.0.0.1:0".parse().unwrap()).unwrap();
    endpoint.set_default_client_config(
        tls::client_config_from_cert_with_transport(&server.identity().cert(), transport).unwrap(),
    );
    let (host, viewer) = tokio::join!(
        server.accept(),
        endpoint.connect(address, "lumina.local").unwrap()
    );
    let host = host.unwrap();
    // The viewer keeps its connection alive but never reads video.
    let _viewer = viewer.unwrap();
    let mut video = host.open_video_stream().await.unwrap();
    video.set_write_timeout(Duration::from_millis(200));
    let started = std::time::Instant::now();
    let result = time::timeout(
        Duration::from_secs(5),
        video.send_packet(&VideoPacket {
            timestamp_us: 1,
            width: 16,
            height: 16,
            keyframe: true,
            encrypted: false,
            payload: vec![7; 256 * 1024],
        }),
    )
    .await
    .expect("a stalled video write must not hang past its write timeout");
    let error = result.expect_err("stalled write must fail");
    assert!(
        error.to_string().contains("stopped reading"),
        "unexpected error: {error}"
    );
    assert!(started.elapsed() < Duration::from_secs(2));
    assert!(
        !host.is_closed(),
        "the timeout fails the video stream, not the whole connection"
    );
}

struct ReceiptFixture {
    _server: QuicServer,
    _viewer: QuicConnection,
    video: VideoStream,
    peer_send: SendStream,
    _peer_recv: RecvStream,
}

async fn receipt_fixture() -> ReceiptFixture {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let config = QuicConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        ..QuicConfig::default()
    };
    let server = QuicServer::new(config.clone()).unwrap();
    let client = QuicClient::with_trusted_cert(config, &server.identity().cert()).unwrap();
    let (host, viewer) = tokio::join!(
        server.accept(),
        client.connect(server.local_addr().unwrap())
    );
    let host = host.unwrap();
    let viewer = viewer.unwrap();
    // This IO seam isolates receipt cancellation; the authenticated
    // negotiation path has a separate end-to-end session regression.
    host.features.video_receipts.store(true, Ordering::Release);
    let mut video = host.open_video_stream().await.unwrap();
    video.set_frame_rate(1);
    for timestamp_us in 1..=2 {
        video
            .send_packet(&VideoPacket {
                timestamp_us,
                width: 16,
                height: 16,
                keyframe: timestamp_us == 1,
                encrypted: false,
                payload: vec![1; 32],
            })
            .await
            .unwrap();
    }
    let (peer_send, peer_recv) = viewer.accept_bi_stream().await.unwrap();
    ReceiptFixture {
        _server: server,
        _viewer: viewer,
        video,
        peer_send,
        _peer_recv: peer_recv,
    }
}

#[tokio::test]
async fn reliable_video_does_not_acquire_a_lossy_keyframe_retry_timer() {
    let fixture = receipt_fixture().await;
    assert!(
        time::timeout(
            Duration::from_millis(20),
            fixture.video.keyframe_recovery_wakeup()
        )
        .await
        .is_err()
    );
    fixture.video.retry_keyframe_recovery();
    assert!(!fixture.video.take_keyframe_request());
}

#[tokio::test]
async fn cancelled_receipt_wait_preserves_partial_record() {
    let mut fixture = receipt_fixture().await;
    let receipt = crate::video_receipts::record(1);
    fixture.peer_send.write_all(&receipt[..6]).await.unwrap();
    assert!(
        time::timeout(Duration::from_millis(20), fixture.video.ready_for_packet())
            .await
            .is_err()
    );
    fixture.peer_send.write_all(&receipt[6..]).await.unwrap();
    time::timeout(Duration::from_secs(1), fixture.video.ready_for_packet())
        .await
        .unwrap()
        .unwrap();
}

#[tokio::test]
async fn unsent_receipt_fails_the_video_stream_permanently() {
    let mut fixture = receipt_fixture().await;
    fixture
        .peer_send
        .write_all(&crate::video_receipts::record(3))
        .await
        .unwrap();
    assert!(fixture.video.ready_for_packet().await.is_err());
    assert!(fixture.video.ready_for_packet().await.is_err());
}

#[tokio::test]
async fn missing_receipt_has_a_deadline_and_cannot_resume_a_partial_stream() {
    let mut fixture = receipt_fixture().await;
    let result = time::timeout(Duration::from_secs(6), fixture.video.ready_for_packet())
        .await
        .unwrap();
    assert!(result.is_err());
    assert!(fixture.video.ready_for_packet().await.is_err());
}

#[tokio::test]
async fn duplicate_receipt_flood_cannot_extend_the_wait_budget() {
    let mut fixture = receipt_fixture().await;
    fixture
        .peer_send
        .write_all(&crate::video_receipts::record(1))
        .await
        .unwrap();
    fixture
        .video
        .send_packet(&VideoPacket {
            timestamp_us: 3,
            width: 16,
            height: 16,
            keyframe: false,
            encrypted: false,
            payload: vec![1; 32],
        })
        .await
        .unwrap();
    let mut peer_send = fixture.peer_send;
    let flood = tokio::spawn(async move {
        let duplicates = crate::video_receipts::record(1).repeat(2048);
        while peer_send.write_all(&duplicates).await.is_ok() {}
    });
    let result = time::timeout(Duration::from_secs(6), fixture.video.ready_for_packet()).await;
    flood.abort();
    assert!(
        result
            .expect("duplicate receipts must not reset the deadline")
            .is_err()
    );
    assert!(fixture.video.ready_for_packet().await.is_err());
}

fn demoted_queue(capacity: usize) -> DemotedSendQueue {
    DemotedSendQueue {
        inner: std::sync::Arc::new(DemotedQueueInner {
            queue: Mutex::new(VecDeque::new()),
            capacity,
            notified: Notify::new(),
        }),
    }
}

fn chat(text: &str) -> ControlMessage {
    ControlMessage::chat(text, false)
}

#[tokio::test]
async fn demoted_queue_drops_oldest_and_never_grows() {
    let queue = demoted_queue(4);
    // Each chat message embeds its construction timestamp, so expected
    // values are the very instances that were enqueued.
    let frames: Vec<ControlMessage> = (0..20)
        .map(|index| chat(&format!("frame-{index}")))
        .collect();
    // Enqueue far past capacity with NO consumer draining: the sender
    // must never block and memory must stay bounded at the capacity.
    for frame in &frames {
        queue.try_send(frame.clone());
    }
    let drained: Vec<ControlMessage> = std::iter::from_fn(|| queue.pop()).collect();
    assert_eq!(drained.len(), 4, "queue must cap at its capacity");
    // The NEWEST frames survive; the oldest were dropped.
    assert_eq!(drained[0], frames[16]);
    assert_eq!(drained[3], frames[19]);
}

#[tokio::test]
async fn demoted_queue_wakes_the_waiting_consumer() {
    let queue = demoted_queue(4);
    let first_frame = chat("a-1");
    let second_frame = chat("a-2");
    let waiter = queue.clone();
    let task = tokio::spawn(async move {
        let first = waiter.pop_async().await;
        let second = waiter.pop_async().await;
        (first, second)
    });
    // Give the waiter a chance to park before producing (the wakeup is
    // registered before re-checking, so this is race-free either way).
    tokio::time::sleep(std::time::Duration::from_millis(10)).await;
    queue.try_send(first_frame.clone());
    queue.try_send(second_frame.clone());
    let (first, second) = task.await.expect("waiter");
    assert_eq!(first, first_frame);
    assert_eq!(second, second_frame);
}

#[tokio::test]
async fn control_messages_precede_earlier_queued_audio() {
    let (request_tx, mut request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
    let queue = demoted_queue(8);
    let audio_one = chat("audio-1");
    let audio_two = chat("audio-2");
    let control = chat("lease-ack");
    // Audio is queued FIRST...
    queue.try_send(audio_one.clone());
    queue.try_send(audio_two.clone());
    let (reply_tx, _reply_rx) = oneshot::channel();
    request_tx
        .send(OutboundRequest {
            message: control.clone(),
            reply: reply_tx,
        })
        .await
        .expect("request enqueue");
    // ...yet the writer must pick the control message first.
    match pick_outbound(&mut request_rx, &queue).await {
        OutboundPick::Control(request) => {
            assert_eq!(request.message, control);
        }
        other => panic!("control must win the pick, got {other:?}"),
    }
    // Then the audio drains in FIFO order.
    match pick_outbound(&mut request_rx, &queue).await {
        OutboundPick::Demoted(message) => assert_eq!(message, audio_one),
        other => panic!("audio-1 must drain first, got {other:?}"),
    }
    match pick_outbound(&mut request_rx, &queue).await {
        OutboundPick::Demoted(message) => assert_eq!(message, audio_two),
        other => panic!("audio-2 must drain second, got {other:?}"),
    }
}

#[tokio::test]
async fn pick_outbound_returns_demoted_when_no_control_is_queued() {
    let (request_tx, mut request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
    let queue = demoted_queue(8);
    let audio_only = chat("audio-only");
    let late_control = chat("late-control");
    queue.try_send(audio_only.clone());
    match pick_outbound(&mut request_rx, &queue).await {
        OutboundPick::Demoted(message) => assert_eq!(message, audio_only),
        other => panic!("audio must be picked when idle, got {other:?}"),
    }
    // Both lanes empty: the pick waits instead of spinning...
    let idle = tokio::time::timeout(std::time::Duration::from_millis(25), async {
        pick_outbound(&mut request_rx, &queue).await
    });
    // ...and a late control message still wins over a late audio frame.
    let late_audio = queue.clone();
    tokio::spawn(async move {
        tokio::time::sleep(std::time::Duration::from_millis(5)).await;
        late_audio.try_send(chat("late-audio"));
    });
    let (reply_tx, _reply_rx) = oneshot::channel();
    request_tx
        .send(OutboundRequest {
            message: late_control.clone(),
            reply: reply_tx,
        })
        .await
        .expect("request enqueue");
    match idle.await.expect("pick resolves") {
        OutboundPick::Control(request) => assert_eq!(request.message, late_control),
        other => panic!("late control must beat late audio, got {other:?}"),
    }
}

#[tokio::test]
async fn pick_outbound_closes_when_all_handles_drop() {
    let (request_tx, mut request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
    let queue = demoted_queue(8);
    queue.try_send(chat("leftover-audio"));
    drop(request_tx);
    // All senders gone: the writer exits (the session is ending) rather
    // than spinning on leftover demoted frames.
    assert!(matches!(
        pick_outbound(&mut request_rx, &queue).await,
        OutboundPick::Closed
    ));
}

/// A record sink whose write never completes (a viewer that stopped
/// draining the shared stream).
struct HangingSink;

impl OutboundRecordSink for HangingSink {
    async fn write_record(&mut self, _message: ControlMessage) -> Result<()> {
        std::future::pending().await
    }
}

/// A record sink that accepts every record.
struct HealthySink;

impl OutboundRecordSink for HealthySink {
    async fn write_record(&mut self, _message: ControlMessage) -> Result<()> {
        Ok(())
    }
}

/// A record sink whose stream is already dead.
struct DeadSink;

impl OutboundRecordSink for DeadSink {
    async fn write_record(&mut self, _message: ControlMessage) -> Result<()> {
        Err(LuminaError::Transport("stream closed".into()))
    }
}

#[tokio::test(start_paused = true)]
async fn stalled_control_write_fails_current_and_queued_senders() {
    let (request_tx, request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
    let (current_reply, current_result) = oneshot::channel();
    let (queued_reply, queued_result) = oneshot::channel();
    request_tx
        .send(OutboundRequest {
            message: chat("stalled"),
            reply: current_reply,
        })
        .await
        .unwrap();
    request_tx
        .send(OutboundRequest {
            message: chat("queued"),
            reply: queued_reply,
        })
        .await
        .unwrap();
    let writer = tokio::spawn(outbound_writer_loop(
        HangingSink,
        request_rx,
        demoted_queue(8),
        None,
    ));
    time::timeout(Duration::from_secs(4), writer)
        .await
        .expect("a stalled priority record must terminate its writer")
        .unwrap();
    assert!(current_result.await.unwrap().is_err());
    assert!(
        queued_result.await.is_err(),
        "no queued record may follow a partial write"
    );
    assert!(request_tx.is_closed());
}

#[tokio::test(start_paused = true)]
async fn stalled_audio_write_fails_the_writer_within_the_timeout() {
    // A viewer stops draining the shared stream: the audio record's
    // write never completes. The writer must not park on it forever —
    // within AUDIO_WRITE_TIMEOUT it fails itself, and the control
    // loop's next priority send observes the dead writer.
    let (request_tx, request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
    let queue = demoted_queue(8);
    queue.try_send(chat("audio-that-never-lands"));
    let writer = tokio::spawn(outbound_writer_loop(HangingSink, request_rx, queue, None));

    // Paused clock auto-advances through the timeout: the writer exits.
    // The outer bound only guards the test itself and sits beyond
    // AUDIO_WRITE_TIMEOUT so auto-advance reaches the writer's timer
    // first.
    tokio::time::timeout(std::time::Duration::from_secs(10), writer)
        .await
        .expect("the stalled audio write must end the writer within the bound")
        .expect("writer task joins cleanly");

    // The session's control lane now fails honestly: a queued priority
    // request cannot be served by the dead writer.
    let (reply_tx, reply_rx) = oneshot::channel();
    let enqueue = request_tx
        .send(OutboundRequest {
            message: chat("lease-ack"),
            reply: reply_tx,
        })
        .await;
    assert!(
        enqueue.is_err(),
        "the control writer must be gone after the audio stall"
    );
    drop(reply_rx);
}

#[tokio::test]
async fn healthy_lanes_keep_draining_control_first() {
    // With a sink that completes, both lanes flow: the queued control
    // record is served (reply delivered) and the audio frames drain.
    let (request_tx, request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
    let queue = demoted_queue(8);
    queue.try_send(chat("audio-1"));
    let (reply_tx, reply_rx) = oneshot::channel();
    request_tx
        .send(OutboundRequest {
            message: chat("control-1"),
            reply: reply_tx,
        })
        .await
        .expect("request enqueue");
    let writer = tokio::spawn(outbound_writer_loop(HealthySink, request_rx, queue, None));
    reply_rx
        .await
        .expect("control reply")
        .expect("control write succeeds");
    writer.abort();
}

#[tokio::test]
async fn audio_write_error_still_ends_the_writer() {
    // Pre-existing behavior under the new bound: a demoted write that
    // FAILS (dead stream) ends the audio flow and the writer; the
    // control loop observes the same dead stream on its next send.
    let (request_tx, request_rx) = mpsc::channel(CONTROL_REQUEST_CAPACITY);
    let queue = demoted_queue(8);
    queue.try_send(chat("audio-on-dead-stream"));
    let writer = tokio::spawn(outbound_writer_loop(DeadSink, request_rx, queue, None));
    tokio::time::timeout(std::time::Duration::from_secs(1), writer)
        .await
        .expect("a failed demoted write must end the writer")
        .expect("writer task joins cleanly");
    drop(request_tx);
}
