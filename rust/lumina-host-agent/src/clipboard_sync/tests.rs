use super::*;

#[tokio::test]
async fn oversized_clipboard_content_is_skipped_and_the_next_small_update_delivers() {
    let (sender, mut received) = tokio::sync::mpsc::channel(1);
    let sink = crate::control_transport::ControlSink::MemoryBounded(sender);
    let large_text =
        HostClipboardChange::Text("a".repeat(lumina_transport::webrtc::MAX_SCTP_MESSAGE_SIZE));
    let large_image = HostClipboardChange::Image(
        ClipboardPayload::image(
            "image/png",
            &vec![0; lumina_transport::webrtc::MAX_SCTP_MESSAGE_SIZE],
        )
        .unwrap(),
    );
    for large in [large_text, large_image] {
        deliver_host_clipboard(&sink, "size-test", large)
            .await
            .unwrap();
        assert!(
            received.try_recv().is_err(),
            "an unsupported record never reaches the writer"
        );
    }
    deliver_host_clipboard(
        &sink,
        "size-test",
        HostClipboardChange::Text("small copy".into()),
    )
    .await
    .unwrap();
    assert_eq!(
        received
            .recv()
            .await
            .unwrap()
            .parse_clipboard()
            .unwrap()
            .text,
        "small copy"
    );
}

#[tokio::test]
async fn a_stalled_image_write_delivers_the_latest_pending_image_then_text() {
    let (changes, receiver) = tokio::sync::watch::channel(None);
    let (written, mut received) = tokio::sync::mpsc::unbounded_channel();
    let gate = Arc::new(tokio::sync::Semaphore::new(0));
    let blocked = gate.clone();
    let relay = tokio::spawn(relay_host_clipboard(receiver, move |change| {
        let written = written.clone();
        let gate = blocked.clone();
        async move {
            written.send(change).unwrap();
            gate.acquire().await.unwrap().forget();
            Ok(())
        }
    }));
    let image = |bytes: &[u8]| {
        HostClipboardChange::Image(ClipboardPayload::image("image/png", bytes).unwrap())
    };
    let first = image(b"first");
    changes.send_replace(Some(first.clone()));
    assert_eq!(
        tokio::time::timeout(Duration::from_secs(1), received.recv())
            .await
            .unwrap(),
        Some(first),
    );
    changes.send_replace(Some(image(b"superseded")));
    let newest = image(b"newest");
    changes.send_replace(Some(newest.clone()));
    gate.add_permits(1);
    assert_eq!(
        tokio::time::timeout(Duration::from_secs(1), received.recv())
            .await
            .unwrap(),
        Some(newest)
    );
    let text = HostClipboardChange::Text("text after screenshot".into());
    changes.send_replace(Some(text.clone()));
    gate.add_permits(1);
    assert_eq!(
        tokio::time::timeout(Duration::from_secs(1), received.recv())
            .await
            .unwrap(),
        Some(text)
    );
    gate.add_permits(1);
    drop(changes);
    relay.await.unwrap().unwrap();
    assert!(received.recv().await.is_none());
}

#[tokio::test]
async fn retired_host_clipboard_relay_cancels_a_pending_write() {
    let (messages, _receiver) = tokio::sync::mpsc::channel(1);
    let sink = crate::control_transport::ControlSink::MemoryBounded(messages.clone());
    messages
        .send(lumina_core::control::ControlMessage::clipboard(
            "block writer",
        ))
        .await
        .unwrap();
    let relay = HostClipboardRelay::new(sink, Arc::new(|| {}), "retired-clipboard".into());
    relay.publish(HostClipboardChange::Text("pending old session".into()));
    tokio::task::yield_now().await;
    let task = relay._task.0.abort_handle();
    drop(relay);
    tokio::time::timeout(Duration::from_secs(1), async {
        while !task.is_finished() {
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    assert_eq!(messages.capacity(), 0, "no stale clipboard write completed");
}

/// Deterministic RGBA fixture: distinct channels per pixel with alpha
/// sweeping the full 0..=255 range, at odd (non-power-of-two) sizes.
fn sample_image(width: usize, height: usize) -> ImageData<'static> {
    let mut bytes = Vec::with_capacity(width * height * 4);
    for y in 0..height {
        for x in 0..width {
            let index = (y * width + x) * 4;
            bytes.extend_from_slice(&[
                (x * 37 + 1) as u8,
                (y * 53 + 2) as u8,
                ((x + y) * 11 + 3) as u8,
                (index % 256) as u8,
            ]);
        }
    }
    ImageData {
        width,
        height,
        bytes: Cow::Owned(bytes),
    }
}

#[derive(Default)]
struct FakeState {
    text: Option<String>,
    image: Option<ImageData<'static>>,
    text_reads: usize,
    image_reads: usize,
}

#[derive(Clone, Default)]
struct FakeClipboard(Arc<parking_lot::Mutex<FakeState>>);

impl ClipboardBackend for FakeClipboard {
    fn text(&mut self) -> Option<String> {
        let mut state = self.0.lock();
        state.text_reads += 1;
        state.text.clone()
    }
    fn image(&mut self) -> Option<ImageData<'static>> {
        let mut state = self.0.lock();
        state.image_reads += 1;
        state.image.clone()
    }
    fn set_text(&mut self, text: &str) {
        self.0.lock().text = Some(text.to_owned());
    }
    fn set_image(&mut self, image: ImageData<'static>) {
        let mut state = self.0.lock();
        state.text = None;
        state.image = Some(image);
    }
}

#[test]
fn existing_host_text_is_primed_without_forwarding_then_real_copy_is_emitted() {
    let mut backend = FakeClipboard::default();
    backend.set_text("existing host clipboard");
    let mut watch = HostClipboardWatch::default();
    watch.prime(&mut backend);
    assert_eq!(watch.poll(&mut backend), None);
    backend.set_text("first real copy");
    assert_eq!(
        watch.poll(&mut backend),
        Some(HostClipboardChange::Text("first real copy".into()))
    );
}

#[test]
fn existing_host_image_is_primed_without_encoding_then_real_copy_is_emitted() {
    let mut backend = FakeClipboard::default();
    backend.set_image(sample_image(5, 5));
    let mut watch = HostClipboardWatch::default();
    watch.prime(&mut backend);
    assert_eq!(watch.poll(&mut backend), None);
    assert_eq!(watch.png_encodes(), 0);
    backend.set_image(sample_image(6, 5));
    assert!(matches!(
        watch.poll(&mut backend),
        Some(HostClipboardChange::Image(_))
    ));
    assert_eq!(watch.png_encodes(), 1);
}

#[test]
fn empty_host_clipboard_is_primed_without_losing_the_first_real_copy() {
    let mut backend = FakeClipboard::default();
    let mut watch = HostClipboardWatch::default();
    watch.prime(&mut backend);
    assert_eq!(watch.poll(&mut backend), None);
    backend.set_text("first real copy");
    assert_eq!(
        watch.poll(&mut backend),
        Some(HostClipboardChange::Text("first real copy".into()))
    );
}

#[test]
fn worker_primes_before_applying_a_queued_viewer_update() {
    struct OrderedClipboard {
        primed: bool,
        applied: std::sync::mpsc::SyncSender<bool>,
    }
    impl ClipboardBackend for OrderedClipboard {
        fn text(&mut self) -> Option<String> {
            self.primed = true;
            Some("existing host content".into())
        }
        fn image(&mut self) -> Option<ImageData<'static>> {
            None
        }
        fn set_image(&mut self, _: ImageData<'static>) {}
        fn set_text(&mut self, _: &str) {
            self.applied.send(self.primed).unwrap();
        }
    }
    let (applied, observed) = std::sync::mpsc::sync_channel(1);
    let worker = ClipboardWorker::spawn_with(
        OrderedClipboard {
            primed: false,
            applied,
        },
        Duration::from_secs(1),
    );
    worker.apply_from_viewer(ClipboardPayload::text_only("viewer copy"));
    assert!(observed.recv_timeout(Duration::from_secs(2)).unwrap());
}

#[test]
fn unchanged_clipboard_image_is_never_re_encoded() {
    let mut backend = FakeClipboard::default();
    backend.0.lock().image = Some(sample_image(64, 48));
    let mut watch = HostClipboardWatch::default();
    assert!(matches!(
        watch.poll(&mut backend),
        Some(HostClipboardChange::Image(_))
    ));
    for _ in 0..10 {
        assert_eq!(watch.poll(&mut backend), None);
    }
    assert_eq!(watch.png_encodes(), 1, "change is detected before encoding");
    assert_eq!(backend.0.lock().image_reads, 11);

    // A real change is encoded and forwarded once.
    backend.0.lock().image = Some(sample_image(65, 48));
    assert!(matches!(
        watch.poll(&mut backend),
        Some(HostClipboardChange::Image(_))
    ));
    assert_eq!(watch.poll(&mut backend), None);
    assert_eq!(watch.png_encodes(), 2);
}

#[test]
fn viewer_updates_are_not_echoed_back_and_text_keeps_priority() {
    let mut backend = FakeClipboard::default();
    let mut watch = HostClipboardWatch::default();
    let png = rgba_to_png(&sample_image(5, 5)).unwrap();
    watch.apply_from_viewer(
        &mut backend,
        &ClipboardPayload::image("image/png", &png).unwrap(),
    );
    assert_eq!(watch.poll(&mut backend), None, "viewer image not echoed");
    assert_eq!(watch.png_encodes(), 0);

    watch.apply_from_viewer(&mut backend, &ClipboardPayload::text_only("from viewer"));
    assert_eq!(watch.poll(&mut backend), None, "viewer text not echoed");

    backend.0.lock().text = Some("copied on host".into());
    assert_eq!(
        watch.poll(&mut backend),
        Some(HostClipboardChange::Text("copied on host".into()))
    );
    assert_eq!(watch.poll(&mut backend), None);
    // While text is present an image is not even read.
    let reads = backend.0.lock().image_reads;
    backend.0.lock().image = Some(sample_image(9, 9));
    assert_eq!(watch.poll(&mut backend), None);
    assert_eq!(backend.0.lock().image_reads, reads);
}

#[test]
fn copying_previous_content_after_switching_clipboard_format_is_a_change() {
    let mut backend = FakeClipboard::default();
    let mut watch = HostClipboardWatch::default();
    backend.set_text("first text");
    assert!(matches!(
        watch.poll(&mut backend),
        Some(HostClipboardChange::Text(_))
    ));
    let image = sample_image(5, 5);
    backend.set_image(image.clone());
    assert!(matches!(
        watch.poll(&mut backend),
        Some(HostClipboardChange::Image(_))
    ));
    backend.set_text("first text");
    assert!(
        matches!(watch.poll(&mut backend), Some(HostClipboardChange::Text(_))),
        "a previous text becomes new content after an image"
    );
    backend.set_image(image);
    assert!(
        matches!(
            watch.poll(&mut backend),
            Some(HostClipboardChange::Image(_))
        ),
        "a previous image becomes new content after text"
    );
    assert_eq!(watch.poll(&mut backend), None);
}

#[test]
fn copying_previous_text_after_an_empty_clipboard_is_a_change() {
    let mut backend = FakeClipboard::default();
    let mut watch = HostClipboardWatch::default();
    backend.set_text("copy again");
    assert!(watch.poll(&mut backend).is_some());
    backend.0.lock().text = None;
    assert_eq!(watch.poll(&mut backend), None);
    backend.set_text("copy again");
    assert!(watch.poll(&mut backend).is_some());
}

#[tokio::test]
async fn worker_thread_reports_changes_and_stops_with_its_owner() {
    let backend = FakeClipboard::default();
    let shared = backend.0.clone();
    let mut worker = ClipboardWorker::spawn_with(backend, Duration::from_millis(10));
    tokio::time::timeout(Duration::from_secs(2), async {
        while shared.lock().text_reads == 0 {
            tokio::task::yield_now().await;
        }
    })
    .await
    .expect("worker establishes its existing-clipboard baseline");
    shared.lock().text = Some("host text".into());
    let change = tokio::time::timeout(Duration::from_secs(2), worker.next_change())
        .await
        .expect("the worker polls on its own thread")
        .expect("worker alive");
    assert_eq!(change, HostClipboardChange::Text("host text".into()));

    worker.apply_from_viewer(ClipboardPayload::text_only("viewer text"));
    tokio::time::timeout(Duration::from_secs(2), async {
        while shared.lock().text.as_deref() != Some("viewer text") {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .expect("viewer updates are applied by the worker");

    drop(worker);
    tokio::time::timeout(Duration::from_secs(2), async {
        while Arc::strong_count(&shared) > 1 {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .expect("dropping the worker ends its thread");
}

#[test]
fn a_busy_clipboard_backend_retains_only_the_latest_viewer_update() {
    struct HeldClipboard {
        started: std::sync::mpsc::SyncSender<()>,
        release: std::sync::mpsc::Receiver<()>,
        writes: Arc<parking_lot::Mutex<Vec<String>>>,
    }
    impl ClipboardBackend for HeldClipboard {
        fn text(&mut self) -> Option<String> {
            None
        }
        fn image(&mut self) -> Option<ImageData<'static>> {
            None
        }
        fn set_image(&mut self, _: ImageData<'static>) {}
        fn set_text(&mut self, text: &str) {
            if text == "held write" {
                self.started.send(()).unwrap();
                self.release.recv_timeout(Duration::from_secs(5)).unwrap();
            }
            self.writes.lock().push(text.into());
        }
    }
    let (started, observed) = std::sync::mpsc::sync_channel(1);
    let (release, held) = std::sync::mpsc::sync_channel(1);
    let writes = Arc::new(parking_lot::Mutex::new(Vec::new()));
    let worker = ClipboardWorker::spawn_with(
        HeldClipboard {
            started,
            release: held,
            writes: writes.clone(),
        },
        Duration::from_millis(10),
    );
    worker.apply_from_viewer(ClipboardPayload::text_only("held write"));
    observed.recv_timeout(Duration::from_secs(5)).unwrap();
    for index in 0..1000 {
        worker.apply_from_viewer(ClipboardPayload::text_only(format!("update {index}")));
    }
    release.send(()).unwrap();
    let deadline = Instant::now() + Duration::from_secs(5);
    while writes.lock().len() < 2 && Instant::now() < deadline {
        std::thread::sleep(Duration::from_millis(2));
    }
    drop(worker);
    assert_eq!(*writes.lock(), ["held write", "update 999"]);
}

#[test]
fn rgba_to_png_round_trips_pixel_exact() {
    let image = sample_image(7, 5);
    let png = rgba_to_png(&image).expect("rgba encodes to png");

    // Real PNG bytes: magic header, then decodable back to identical RGBA.
    assert_eq!(&png[..8], &[0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A]);
    let decoded = image::load_from_memory(&png)
        .expect("png decodes")
        .to_rgba8();
    assert_eq!(decoded.width() as usize, image.width);
    assert_eq!(decoded.height() as usize, image.height);
    assert_eq!(decoded.into_raw().as_slice(), image.bytes.as_ref());
}

#[test]
fn clipboard_decode_restores_the_host_png() {
    let image = sample_image(3, 4);
    let png = rgba_to_png(&image).expect("rgba encodes to png");

    // Viewer side: the worker decodes by mime type before setting.
    let restored = decode_image_for_clipboard("image/png", &png).expect("png decodes");
    assert_eq!(restored.width, image.width);
    assert_eq!(restored.height, image.height);
    assert_eq!(restored.bytes.as_ref(), image.bytes.as_ref());
    // The decoded image hashes like the host's raw pixels: no echo.
    assert_eq!(raw_image_hash(&restored), raw_image_hash(&image));

    // Unknown mimes fall back to format sniffing, which still finds the PNG.
    let sniffed =
        decode_image_for_clipboard("application/octet-stream", &png).expect("sniffed png");
    assert_eq!(sniffed.bytes.as_ref(), image.bytes.as_ref());
}

#[test]
fn rgba_to_png_rejects_mismatched_buffers() {
    // Buffer shorter than width*height*4 cannot form an image.
    let image = ImageData {
        width: 2,
        height: 2,
        bytes: Cow::Owned(vec![0u8; 3]),
    };
    assert!(rgba_to_png(&image).is_none());
}

#[test]
fn clipboard_decode_rejects_garbage_bytes() {
    assert!(decode_image_for_clipboard("image/png", b"definitely not a png").is_none());
}

#[tokio::test]
async fn busy_clipboard_backend_preserves_independent_latest_text_and_image_updates() {
    #[derive(Debug, PartialEq)]
    enum WriteOp {
        Text(String),
        Image(usize, usize),
    }
    struct HeldMixedClipboard {
        started: std::sync::mpsc::SyncSender<()>,
        release: std::sync::mpsc::Receiver<()>,
        writes: Arc<parking_lot::Mutex<Vec<WriteOp>>>,
    }
    impl ClipboardBackend for HeldMixedClipboard {
        fn text(&mut self) -> Option<String> {
            None
        }
        fn image(&mut self) -> Option<ImageData<'static>> {
            None
        }
        fn set_text(&mut self, text: &str) {
            if text == "held write" {
                self.started.send(()).unwrap();
                self.release.recv_timeout(Duration::from_secs(5)).unwrap();
            }
            self.writes.lock().push(WriteOp::Text(text.into()));
        }
        fn set_image(&mut self, image: ImageData<'static>) {
            self.writes
                .lock()
                .push(WriteOp::Image(image.width, image.height));
        }
    }
    let (started, observed) = std::sync::mpsc::sync_channel(1);
    let (release, held) = std::sync::mpsc::sync_channel(1);
    let writes = Arc::new(parking_lot::Mutex::new(Vec::new()));
    let mut worker = ClipboardWorker::spawn_with(
        HeldMixedClipboard {
            started,
            release: held,
            writes: writes.clone(),
        },
        Duration::from_secs(10),
    );
    worker.apply_from_viewer(ClipboardPayload::text_only("held write"));
    observed.recv_timeout(Duration::from_secs(5)).unwrap();

    let img1 = rgba_to_png(&sample_image(3, 3)).unwrap();
    let img2 = rgba_to_png(&sample_image(7, 5)).unwrap();
    worker.apply_from_viewer(ClipboardPayload::image("image/png", &img1).unwrap());
    worker.apply_from_viewer(ClipboardPayload::text_only("superseded text"));
    worker.apply_from_viewer(ClipboardPayload::image("image/png", &img2).unwrap());
    worker.apply_from_viewer(ClipboardPayload::text_only("latest text"));

    release.send(()).unwrap();
    tokio::time::timeout(Duration::from_secs(5), async {
        while writes.lock().len() < 3 {
            tokio::time::sleep(Duration::from_millis(2)).await;
        }
    })
    .await
    .expect("latest image and latest text both apply");
    worker.shutdown().await;
    assert_eq!(
        *writes.lock(),
        vec![
            WriteOp::Text("held write".into()),
            WriteOp::Image(7, 5),
            WriteOp::Text("latest text".into()),
        ]
    );
}

#[tokio::test]
async fn retiring_worker_during_held_poll_skips_stale_change_and_joins_cleanly() {
    struct HeldPollClipboard {
        primed: bool,
        entered: std::sync::mpsc::SyncSender<()>,
        release: std::sync::mpsc::Receiver<()>,
        dropped: Arc<std::sync::atomic::AtomicBool>,
    }
    impl ClipboardBackend for HeldPollClipboard {
        fn text(&mut self) -> Option<String> {
            None
        }
        fn image(&mut self) -> Option<ImageData<'static>> {
            if !self.primed {
                self.primed = true;
                return None;
            }
            let _ = self.entered.send(());
            let _ = self.release.recv_timeout(Duration::from_secs(5));
            Some(sample_image(16, 16))
        }
        fn set_text(&mut self, _: &str) {}
        fn set_image(&mut self, _: ImageData<'static>) {}
    }
    impl Drop for HeldPollClipboard {
        fn drop(&mut self) {
            self.dropped
                .store(true, std::sync::atomic::Ordering::Release);
        }
    }
    let (entered, observed) = std::sync::mpsc::sync_channel(1);
    let (release, held) = std::sync::mpsc::sync_channel(1);
    let dropped = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let mut worker = ClipboardWorker::spawn_with(
        HeldPollClipboard {
            primed: false,
            entered,
            release: held,
            dropped: dropped.clone(),
        },
        Duration::from_millis(5),
    );
    observed.recv_timeout(Duration::from_secs(5)).unwrap();

    let mut shutdown = tokio::spawn(async move {
        worker.shutdown().await;
        assert!(
            worker.next_change().await.is_none(),
            "retired worker never publishes a stale host update"
        );
    });
    tokio::time::sleep(Duration::from_millis(20)).await;
    assert!(
        !shutdown.is_finished(),
        "shutdown truthfully awaits the held native thread instead of detaching it"
    );
    release.send(()).unwrap();
    tokio::time::timeout(Duration::from_secs(5), &mut shutdown)
        .await
        .expect("shutdown completes after backend unblocks")
        .unwrap();
    assert!(
        dropped.load(std::sync::atomic::Ordering::Acquire),
        "native backend dropped cleanly on worker exit"
    );
}
