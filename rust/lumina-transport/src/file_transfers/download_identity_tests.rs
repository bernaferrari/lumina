// Additive public-session cancellation/reuse controls. Existing two fixtures stay literal.
struct ReadPair {
    server: QuicServer,
    host_connection: crate::quic::QuicConnection,
    viewer_connection: crate::quic::QuicConnection,
    host: ControlStream,
    viewer: ControlStream,
}
impl ReadPair {
    async fn new() -> Self {
        let server = QuicServer::new(QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(), ..QuicConfig::default()
        }).unwrap();
        let address = server.local_addr().unwrap();
        let client = QuicClient::new(QuicConfig::client_for(address), server.identity()).unwrap();
        let (host, viewer) = tokio::join!(server.accept(), client.connect(address));
        let (host_connection, viewer_connection) = (host.unwrap(), viewer.unwrap());
        let mut viewer = viewer_connection.open_control_stream().await.unwrap();
        let (host, authenticated) = tokio::time::timeout(WIRE_BOUND, async {
            tokio::join!(async {
                let mut control = host_connection.accept_control_stream().await.unwrap();
                crate::server_handshake(&mut control, b"download-reuse-fixture").await.unwrap();
                control
            }, crate::client_handshake(&mut viewer, b"download-reuse-fixture"))
        }).await.unwrap();
        authenticated.unwrap();
        let mut host = host;
        let (host_intent, viewer_intent) = tokio::join!(
            crate::session_intent::server_with_media_policy(&mut host, false),
            crate::session_intent::client_versioned(&mut viewer, false));
        host_intent.unwrap(); viewer_intent.unwrap();
        assert!(host_connection.file_transfer_status_enabled());
        Self { server, host_connection, viewer_connection, host, viewer }
    }
    fn files(&mut self, active: Arc<AtomicBool>) -> FileTransferSession {
        FileTransferSession::new(FileTransferSender::Quic(self.host.split_sender()), true)
            .with_admission_guard(Arc::new(move || active.load(Ordering::Acquire)))
    }
    async fn authenticated(&mut self, message: ControlMessage) -> ControlMessage {
        self.viewer.send_message(&message).await.unwrap();
        tokio::time::timeout(WIRE_BOUND, self.host.recv_message()).await.unwrap().unwrap()
    }
    async fn apply(&mut self, files: &mut FileTransferSession, message: ControlMessage) {
        let authenticated = self.authenticated(message).await;
        assert!(files.handle(&authenticated, true).await.unwrap());
    }
    async fn start(&mut self) -> FileStartPayload {
        tokio::time::timeout(WIRE_BOUND, self.viewer.recv_message()).await.unwrap().unwrap()
            .parse_file_start().unwrap()
    }
    async fn chunk(&mut self) -> ControlMessage {
        tokio::time::timeout(WIRE_BOUND, self.viewer.recv_message()).await.unwrap().unwrap()
    }
    fn close(self) {
        self.host_connection.close(0, b"owned reuse fixture retired");
        self.viewer_connection.close(0, b"owned reuse fixture retired");
        drop(self.host); drop(self.viewer); drop(self.server);
    }
}
async fn actual_read_entered(gate: &ReadGate) {
    tokio::time::timeout(WIRE_BOUND, async {
        loop {
            if gate.state.lock().unwrap().entered { break; }
            tokio::task::yield_now().await;
        }
    }).await.expect("actual underlying file read prerequisite");
}
async fn actual_source_finished(worker: &tokio::task::AbortHandle) {
    tokio::time::timeout(WIRE_BOUND, async {
        while !worker.is_finished() { tokio::task::yield_now().await; }
    }).await.expect("actual physical source worker joined/finished");
}
async fn cancel_public_wait_once(pair: &mut ReadPair, files: &mut FileTransferSession, id: &str) {
    let cancel = pair.authenticated(ControlMessage::file_transfer_cancel(id.into())).await;
    let mut operation = Box::pin(files.handle(&cancel, true));
    // Poll the real public operation through map removal/stop to its actual
    // blocked join, then cancel that caller future. No timer policy is changed.
    std::future::poll_fn(|cx| {
        match std::future::Future::poll(operation.as_mut(), cx) {
            std::task::Poll::Pending => std::task::Poll::Ready(()),
            std::task::Poll::Ready(_) => panic!("held real source must keep cancellation join pending"),
        }
    }).await;
    drop(operation);
    assert!(!files.downloads.lock().contains_key(id), "public cancel actually removed old task");
}
async fn acknowledge_receiver(pair: &mut ReadPair, files: &mut FileTransferSession,
    response: &Response) {
    pair.apply(files, ControlMessage::file_transfer_response(response)).await;
}
#[tokio::test(flavor = "current_thread")]
async fn retired_held_source_cannot_retire_same_id_replacement_after_cancelled_join() {
    let source = Directory::new(); let destination = Directory::new();
    let old_path = source.0.join("old.bin");
    let new_path = source.0.join("new.bin");
    let old_bytes = vec![0x41; FILE_CHUNK_SIZE * 2 + 9];
    let new_bytes: Vec<_> = (0..FILE_CHUNK_SIZE + 13).map(|n| (n % 251) as u8).collect();
    std::fs::write(&old_path, &old_bytes).unwrap();
    std::fs::write(&new_path, &new_bytes).unwrap();
    let gate = Arc::new(ReadGate::default());
    let active = Arc::new(AtomicBool::new(true));
    let mut pair = ReadPair::new().await;
    let mut files = pair.files(active.clone());
    let audits = Arc::new(Mutex::new(Vec::new()));
    let recorded = audits.clone();
    files = files.with_completion_callback(Arc::new(move |direction, name, bytes| {
        recorded.lock().push((direction.to_owned(), name.to_owned(), bytes));
    }));
    let id = "same-owner-reused-download";
    assert!(files.spawn_download(id.into(), (Box::new(HeldRealFile {
        file: std::fs::File::open(&old_path).unwrap(), gate: gate.clone(), first: true,
    }), "old.bin".into(), old_bytes.len() as u64), None));
    let old_start = pair.start().await;
    assert_eq!(old_start.file_name, "old.bin");
    actual_read_entered(&gate).await;
    let old_worker = files.downloads.lock().get(id).unwrap().abort.clone();
    cancel_public_wait_once(&mut pair, &mut files, id).await;
    assert!(gate.held() && !gate.dropped(), "old actual source remains alive at caller cancellation");
    pair.apply(&mut files, ControlMessage::file_download_request(
        new_path.to_string_lossy().into_owned(), id)).await;
    let new_start = pair.start().await;
    assert_eq!((new_start.file_name.as_str(), new_start.total_bytes),
        ("new.bin", new_bytes.len() as u64));
    let new_worker = files.downloads.lock().get(id).unwrap().abort.clone();
    let mut receiver = FileTransferReceiver::default();
    let accepted = receiver.start(&new_start, Some(&destination.0));
    assert_eq!(accepted.state, State::Accepted);
    acknowledge_receiver(&mut pair, &mut files, &accepted).await;
    let first = pair.chunk().await.parse_file_chunk().unwrap();
    assert_eq!((first.0.as_str(), first.1, first.2, first.3.len()),
        (id, 0, false, FILE_CHUNK_SIZE));
    assert_eq!(first.3, new_bytes[..FILE_CHUNK_SIZE], "replacement has real distinct source bytes");
    let progress = receiver.chunk(id, first.1, first.2, &first.3);
    assert_eq!(progress.state, State::Progress);
    assert_eq!(std::fs::read_dir(&destination.0).unwrap().count(), 1);
    // Withhold the real receiver's Progress until the retired old Read returns.
    gate.release();
    actual_source_finished(&old_worker).await;
    let replacement_retained = files.downloads.lock().contains_key(id);
    acknowledge_receiver(&mut pair, &mut files, &progress).await;
    let final_chunk = tokio::time::timeout(WIRE_BOUND, pair.viewer.recv_message()).await;
    let mut committed = None;
    if let Ok(Ok(message)) = final_chunk {
        let (wire_id, offset, eof, bytes) = message.parse_file_chunk().unwrap();
        let terminal = receiver.chunk(&wire_id, offset, eof, &bytes);
        assert_eq!(terminal.state, State::Completed);
        acknowledge_receiver(&mut pair, &mut files, &terminal).await;
        committed = Some(std::fs::read(destination.0.join("new.bin")).unwrap());
    } else {
        let local_cancel = receiver.cancel(id);
        assert_eq!(local_cancel.state, State::Cancelled);
        assert!(std::fs::read_dir(&destination.0).unwrap().next().is_none());
    }
    active.store(false, Ordering::Release);
    files.retire_joined().await.unwrap();
    actual_source_finished(&new_worker).await;
    let records = audits.lock().clone();
    let state = gate.state.lock().unwrap();
    assert!(!state.timed_out && state.dropped);
    assert_eq!(state.actual_bytes, old_bytes[..FILE_CHUNK_SIZE]);
    drop(state); drop(receiver); drop(files); pair.close(); drop(source); drop(destination);
    eprintln!("retired_source_reuse replacement_retained={replacement_retained} replacement_completed={} audits={}",
        committed.is_some(), records.len());
    assert!(replacement_retained, "retired old source may remove only its own exact download record");
    assert_eq!(committed, Some(new_bytes));
    assert_eq!(records, vec![("download".into(), "new.bin".into(), (FILE_CHUNK_SIZE + 13) as u64)]);
}
#[tokio::test(flavor = "current_thread")]
async fn eight_real_sources_retain_slots_after_cancelled_join_until_actual_read_return() {
    let source = Directory::new(); let destination = Directory::new();
    let path = source.0.join("eight-source.bin");
    let bytes = vec![0x67; FILE_CHUNK_SIZE + 7];
    std::fs::write(&path, &bytes).unwrap();
    let active = Arc::new(AtomicBool::new(true));
    let mut pair = ReadPair::new().await;
    let mut files = pair.files(active.clone());
    let mut held = Vec::new();
    for index in 0..8 {
        let id = format!("held-source-{index}");
        let gate = Arc::new(ReadGate::default());
        assert!(files.spawn_download(id.clone(), (Box::new(HeldRealFile {
            file: std::fs::File::open(&path).unwrap(), gate: gate.clone(), first: true,
        }), "eight-source.bin".into(), bytes.len() as u64), None));
        let start = pair.start().await;
        assert_eq!(start.transfer_id, id);
        actual_read_entered(&gate).await;
        let worker = files.downloads.lock().get(&id).unwrap().abort.clone();
        held.push((id, gate, worker));
    }
    for (id, gate, _) in &held {
        cancel_public_wait_once(&mut pair, &mut files, id).await;
        assert!(gate.held() && !gate.dropped());
    }
    assert!(files.downloads.lock().is_empty(), "all eight caller waits retired map membership");
    pair.apply(&mut files, ControlMessage::file_download_request(
        path.to_string_lossy().into_owned(), "ninth-source")).await;
    let denied = response(&mut pair.viewer, "ninth-source").await;
    let physical_sources_held = held.iter().all(|(_, gate, worker)| gate.held() && !worker.is_finished());
    let retained_slots = files.source_slots.available_permits();
    for (_, gate, _) in &held { gate.release(); }
    for (_, _, worker) in &held { actual_source_finished(worker).await; }
    let freed_slots = files.source_slots.available_permits();
    // The same ordinary request becomes usable only after actual source joins.
    pair.apply(&mut files, ControlMessage::file_download_request(
        path.to_string_lossy().into_owned(), "ninth-source")).await;
    let start = pair.start().await;
    let mut receiver = FileTransferReceiver::default();
    let accepted = receiver.start(&start, Some(&destination.0));
    assert_eq!(accepted.state, State::Accepted);
    acknowledge_receiver(&mut pair, &mut files, &accepted).await;
    loop {
        let message = pair.chunk().await;
        let (id, offset, eof, bytes) = message.parse_file_chunk().unwrap();
        let response = receiver.chunk(&id, offset, eof, &bytes);
        acknowledge_receiver(&mut pair, &mut files, &response).await;
        if response.is_terminal() { assert_eq!(response.state, State::Completed); break; }
    }
    let committed = std::fs::read(destination.0.join("eight-source.bin")).unwrap();
    active.store(false, Ordering::Release);
    files.retire_joined().await.unwrap();
    for (_, gate, worker) in &held {
        actual_source_finished(worker).await;
        let state = gate.state.lock().unwrap();
        assert!(!state.timed_out && state.dropped);
        assert_eq!(state.actual_bytes, bytes[..FILE_CHUNK_SIZE]);
    }
    drop(receiver); drop(files); pair.close(); drop(source); drop(destination);
    eprintln!("physical_source_cap held={physical_sources_held} retained_slots={retained_slots} freed_slots={freed_slots} refusal={:?}", denied.error);
    assert!(physical_sources_held);
    assert_eq!(retained_slots, 0);
    assert_eq!(denied.error, Some(Failure::TooManyTransfers));
    assert_eq!(freed_slots, 8);
    assert_eq!(committed, bytes);
}
