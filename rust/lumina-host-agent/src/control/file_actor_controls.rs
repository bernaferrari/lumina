#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn pending_cancel_flips_real_prepare_admission_and_shutdown_joins_source_owner() {
    use lumina_core::control::{FolderOperation, FolderOutcome, FolderRequest};
    use lumina_transport::file_transfers::{
        FileTransferActor, FileTransferSender, FileTransferSession,
    };
    use std::os::unix::fs::PermissionsExt;
    let _serial = LIVE_TEST_LOCK.lock().await;
    let (_server, _endpoint, connection, mut peer, _host_connection, mut host_control) =
        connected_peer_with_file_status(true).await;
    assert!(
        host_control.file_transfer_status_enabled(),
        "genuine negotiated typed file status"
    );
    let home = dirs::home_dir().unwrap();
    let name = lumina_core::folder_transfer::new_folder_id().unwrap();
    let source = home.join(format!(".lumina-folder-actor-cancel-{name}"));
    std::fs::create_dir(&source).unwrap();
    std::fs::set_permissions(&source, std::fs::Permissions::from_mode(0o700)).unwrap();
    std::fs::write(source.join("owned.txt"), b"actual owned source").unwrap();
    let gate = Arc::new(HeldFolderPrepare::new());
    let release = ReleasePrepare(gate.clone());
    let check = gate.clone();
    let mut actor = FileTransferActor::new(
        FileTransferSession::new(FileTransferSender::Quic(host_control.split_sender()), true)
            .with_admission_guard(Arc::new(move || check.admitted())),
    );
    let prepare = ControlMessage::folder_request(&FolderRequest {
        version: 1,
        request_id: "original-prepare".into(),
        operation: FolderOperation::PrepareDownload {
            path: source.to_str().unwrap().into(),
        },
    })
    .unwrap();
    let cancel = ControlMessage::folder_request(&FolderRequest {
        version: 1,
        request_id: "distinct-cancel".into(),
        operation: FolderOperation::CancelPending {
            request_id: "original-prepare".into(),
        },
    })
    .unwrap();
    let setup = async {
        peer.send_message(&prepare)
            .await
            .map_err(|_| "actual authenticated prepare write")?;
        let admitted_prepare = host_control
            .recv_message()
            .await
            .map_err(|_| "actual authenticated prepare read")?;
        actor
            .try_submit(&admitted_prepare, true)
            .map_err(|_| "actual prepare admission")?;
        time::timeout(Duration::from_secs(2), async {
            while !gate.entered.load(Ordering::Acquire) {
                time::sleep(Duration::from_millis(1)).await;
            }
        })
        .await
        .map_err(|_| "actual held-root gate not reached")?;
        peer.send_message(&cancel)
            .await
            .map_err(|_| "actual authenticated cancel write")?;
        let admitted_cancel = host_control
            .recv_message()
            .await
            .map_err(|_| "actual authenticated cancel read")?;
        actor
            .try_submit(&admitted_cancel, true)
            .map_err(|_| "actual pending cancellation admission")?;
        // No response may claim joined preparation while its real boundary is held.
        Ok::<_, &'static str>(
            time::timeout(Duration::from_millis(100), peer.recv_message())
                .await
                .is_err(),
        )
    }
    .await;
    drop(release);
    let responses = async {
        let first = peer
            .recv_message()
            .await
            .map_err(|_| "prepare response read")?
            .parse_folder_response()
            .map_err(|_| "prepare response decode")?;
        let second = peer
            .recv_message()
            .await
            .map_err(|_| "cancel response read")?
            .parse_folder_response()
            .map_err(|_| "cancel response decode")?;
        Ok::<_, &'static str>((first, second))
    };
    let responses = time::timeout(Duration::from_secs(5), responses).await;
    let cleanup = time::timeout(Duration::from_secs(5), actor.shutdown()).await;
    connection.close(0u32.into(), b"owned folder actor finished");
    std::fs::remove_file(source.join("owned.txt")).unwrap();
    std::fs::remove_dir(&source).unwrap();
    let no_early_ack = setup.expect("actual actor fixture setup");
    let (first, second) = responses
        .expect("actual joined cancellation responses")
        .expect("actual authentic cancellation wire");
    assert!(
        cleanup.is_ok_and(|result| result.is_ok()),
        "shutdown must join actual owned workers"
    );
    assert!(
        no_early_ack,
        "no terminal acknowledgement before actual prepare release"
    );
    assert_eq!(first.request_id, "original-prepare");
    assert_eq!(second.request_id, "distinct-cancel");
    assert!(
        matches!(first.outcome, FolderOutcome::CancelledPending { request_id } if request_id == "original-prepare")
    );
    assert!(
        matches!(second.outcome, FolderOutcome::CancelledPending { request_id } if request_id == "original-prepare")
    );
}

#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn retired_prepare_history_is_bounded_without_blocking_65th_fresh_group() {
    use lumina_core::control::{FolderOperation, FolderOutcome, FolderRequest};
    use lumina_transport::file_transfers::{
        FileTransferActor, FileTransferSender, FileTransferSession,
    };
    use std::os::unix::fs::PermissionsExt;
    let _serial = LIVE_TEST_LOCK.lock().await;
    let (_server, _endpoint, connection, mut peer, _host_connection, mut host_control) =
        connected_peer_with_file_status(true).await;
    assert!(
        host_control.file_transfer_status_enabled(),
        "genuine typed file negotiation"
    );
    let home = dirs::home_dir().unwrap();
    let nonce = lumina_core::folder_transfer::new_folder_id().unwrap();
    let source = home.join(format!(".lumina-folder-history-{nonce}"));
    std::fs::create_dir(&source).unwrap();
    std::fs::set_permissions(&source, std::fs::Permissions::from_mode(0o700)).unwrap();
    std::fs::write(source.join("owned.txt"), b"retained actual source").unwrap();
    let mut actor = FileTransferActor::new(FileTransferSession::new(
        FileTransferSender::Quic(host_control.split_sender()),
        true,
    ));
    async fn exchange(
        actor: &mut FileTransferActor,
        host: &mut ControlStream,
        peer: &mut PeerControl,
        request: FolderRequest,
    ) -> std::result::Result<lumina_core::control::FolderResponse, &'static str> {
        let message =
            ControlMessage::folder_request(&request).map_err(|_| "actual request encode")?;
        peer.send_message(&message)
            .await
            .map_err(|_| "actual encrypted write")?;
        let received = host
            .recv_message()
            .await
            .map_err(|_| "actual encrypted read")?;
        actor
            .try_submit(&received, true)
            .map_err(|_| "actual actor admission")?;
        peer.recv_message()
            .await
            .map_err(|_| "actual response read")?
            .parse_folder_response()
            .map_err(|_| "actual response decode")
    }
    let observations = time::timeout(Duration::from_secs(15), async {
        for index in 0..65 {
            let id = format!("prepare-{index}");
            let prepared = exchange(&mut actor, &mut host_control, &mut peer, FolderRequest { version: 1,
                request_id: id.clone(), operation: FolderOperation::PrepareDownload { path: source.to_str().ok_or("source encoding")?.into() } }).await?;
            if !matches!(prepared.outcome, FolderOutcome::Prepared { .. }) { return Err("fresh prepare did not produce actual group"); }
            let cancelled = exchange(&mut actor, &mut host_control, &mut peer, FolderRequest { version: 1,
                request_id: format!("cancel-{index}"), operation: FolderOperation::CancelPending { request_id: id.clone() } }).await?;
            if !matches!(cancelled.outcome, FolderOutcome::CancelledPending { request_id } if request_id == id) { return Err("actual group cancellation failed"); }
        }
        let prepared = exchange(&mut actor, &mut host_control, &mut peer, FolderRequest { version: 1,
            request_id: "current-unique-prepare".into(), operation: FolderOperation::PrepareDownload { path: source.to_str().ok_or("source encoding")?.into() } }).await?;
        let group = match prepared.outcome { FolderOutcome::Prepared { group_id, .. } => group_id,
            _ => return Err("66th actual group missing") };
        let stale = exchange(&mut actor, &mut host_control, &mut peer, FolderRequest { version: 1,
            request_id: "stale-cancel".into(), operation: FolderOperation::CancelPending { request_id: "prepare-0".into() } }).await?;
        let page = exchange(&mut actor, &mut host_control, &mut peer, FolderRequest { version: 1,
            request_id: "current-page".into(), operation: FolderOperation::Page { group_id: group.clone(), cursor: 0 } }).await?;
        let cancelled = exchange(&mut actor, &mut host_control, &mut peer, FolderRequest { version: 1,
            request_id: "current-cancel".into(), operation: FolderOperation::CancelPending { request_id: "current-unique-prepare".into() } }).await?;
        Ok::<_, &'static str>((stale, page, cancelled, group))
    }).await;
    let retired = time::timeout(Duration::from_secs(5), actor.shutdown()).await;
    connection.close(0u32.into(), b"owned folder history fixture finished");
    std::fs::remove_file(source.join("owned.txt")).unwrap();
    std::fs::remove_dir(&source).unwrap();
    let (stale, page, cancelled, group) = observations
        .expect("bounded actual65+fixture")
        .expect("actual encrypted actor fixture must reach65+group");
    assert!(
        retired.is_ok_and(|result| result.is_ok()),
        "actual group/actor joined cleanup"
    );
    assert!(matches!(
        stale.outcome,
        FolderOutcome::Failed {
            error: lumina_core::control::FolderFailure::UnknownGroup
        }
    ));
    assert!(
        matches!(page.outcome, FolderOutcome::Manifest { group_id, entries, .. }
        if group_id == group && entries.len() == 1 && entries[0].components == ["owned.txt"])
    );
    assert!(
        matches!(cancelled.outcome, FolderOutcome::CancelledPending { request_id }
        if request_id == "current-unique-prepare")
    );
}

#[cfg(unix)]
async fn actor_folder_exchange(
    actor: &mut lumina_transport::file_transfers::FileTransferActor,
    host: &mut ControlStream,
    peer: &mut PeerControl,
    request: lumina_core::control::FolderRequest,
) -> std::result::Result<lumina_core::control::FolderResponse, &'static str> {
    let message = ControlMessage::folder_request(&request).map_err(|_| "actual request encode")?;
    peer.send_message(&message)
        .await
        .map_err(|_| "actual encrypted write")?;
    let received = host
        .recv_message()
        .await
        .map_err(|_| "actual encrypted read")?;
    actor
        .try_submit(&received, true)
        .map_err(|_| "actual actor admission")?;
    peer.recv_message()
        .await
        .map_err(|_| "actual response read")?
        .parse_folder_response()
        .map_err(|_| "actual response decode")
}

#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn failed_seal_retires_exact_lost_draft_and_keeps_recent_cancel_truthful() {
    use lumina_core::control::{
        FolderFailure, FolderHeader, FolderOperation, FolderOutcome, FolderRequest,
    };
    use lumina_core::folder_transfer::{FolderEntry, FolderEntryKind};
    use lumina_transport::file_transfers::{
        FileTransferActor, FileTransferSender, FileTransferSession,
    };
    use std::os::unix::fs::PermissionsExt;
    let _serial = LIVE_TEST_LOCK.lock().await;
    let (_server, _endpoint, connection, mut peer, _host_connection, mut host_control) =
        connected_peer_with_file_status(true).await;
    let source = dirs::home_dir().unwrap().join(format!(
        ".lumina-failed-seal-{}",
        lumina_core::folder_transfer::new_folder_id().unwrap()
    ));
    std::fs::create_dir(&source).unwrap();
    std::fs::set_permissions(&source, std::fs::Permissions::from_mode(0o700)).unwrap();
    std::fs::write(source.join("owned.txt"), b"actual preserved source").unwrap();
    let mut actor = FileTransferActor::new(FileTransferSession::new(
        FileTransferSender::Quic(host_control.split_sender()),
        true,
    ));
    let observations = time::timeout(Duration::from_secs(15), async {
        let mut truthful_cancels = 0;
        let mut real_manifest_rejections = 0;
        for index in 0..65 {
            let original = format!("failed-prepare-{index}");
            let begun = actor_folder_exchange(&mut actor, &mut host_control, &mut peer, FolderRequest {
                version: 1, request_id: original.clone(), operation: FolderOperation::BeginUpload {
                    destination: source.to_str().ok_or("source encoding")?.into(),
                    header: FolderHeader { root_name: "failed-upload".into(), total_entries: 1, total_bytes: 0 },
                },
            }).await?;
            let group_id = match begun.outcome { FolderOutcome::Prepared { group_id, .. } => group_id, _ => return Err("actual draft preparation missing") };
            let page = actor_folder_exchange(&mut actor, &mut host_control, &mut peer, FolderRequest {
                version: 1, request_id: format!("invalid-page-{index}"), operation: FolderOperation::UploadPage {
                    group_id: group_id.clone(), cursor: 0,
                    entries: vec![FolderEntry { id: 1, components: vec!["../not-allowed".into()], kind: FolderEntryKind::File, size: 0 }],
                },
            }).await?;
            if !matches!(page.outcome, FolderOutcome::Ready { .. }) { return Err("actual draft page admission missing"); }
            let sealed = actor_folder_exchange(&mut actor, &mut host_control, &mut peer, FolderRequest {
                version: 1, request_id: format!("invalid-seal-{index}"), operation: FolderOperation::SealUpload { group_id },
            }).await?;
            if matches!(sealed.outcome, FolderOutcome::Failed { error: FolderFailure::InvalidManifest }) { real_manifest_rejections += 1; }
            let cancelled = actor_folder_exchange(&mut actor, &mut host_control, &mut peer, FolderRequest {
                version: 1, request_id: format!("failed-cancel-{index}"), operation: FolderOperation::CancelPending { request_id: original.clone() },
            }).await?;
            if matches!(cancelled.outcome, FolderOutcome::CancelledPending { request_id } if request_id == original) { truthful_cancels += 1; }
        }
        let stale = actor_folder_exchange(&mut actor, &mut host_control, &mut peer, FolderRequest {
            version: 1, request_id: "failed-stale-cancel".into(), operation: FolderOperation::CancelPending { request_id: "failed-prepare-0".into() },
        }).await?;
        let prepared = actor_folder_exchange(&mut actor, &mut host_control, &mut peer, FolderRequest {
            version: 1, request_id: "after-failures".into(), operation: FolderOperation::PrepareDownload { path: source.to_str().ok_or("source encoding")?.into() },
        }).await?;
        let group = match prepared.outcome { FolderOutcome::Prepared { group_id, .. } => group_id, _ => return Err("fresh genuine group missing") };
        let page = actor_folder_exchange(&mut actor, &mut host_control, &mut peer, FolderRequest {
            version: 1, request_id: "after-failures-page".into(), operation: FolderOperation::Page { group_id: group.clone(), cursor: 0 },
        }).await?;
        let cancelled = actor_folder_exchange(&mut actor, &mut host_control, &mut peer, FolderRequest {
            version: 1, request_id: "after-failures-cancel".into(), operation: FolderOperation::CancelPending { request_id: "after-failures".into() },
        }).await?;
        Ok::<_, &'static str>((truthful_cancels, real_manifest_rejections, stale, page, cancelled, group))
    }).await;
    let joined = time::timeout(Duration::from_secs(5), actor.shutdown()).await;
    connection.close(0u32.into(), b"owned failed-seal fixture finished");
    std::fs::remove_file(source.join("owned.txt")).unwrap();
    std::fs::remove_dir(&source).unwrap();
    let (truthful_cancels, real_manifest_rejections, stale, page, cancelled, group) = observations
        .expect("bounded encrypted failed-seal observation")
        .expect("actual encrypted failed-seal fixture");
    assert!(
        joined.is_ok_and(|result| result.is_ok()),
        "actual actor/group cleanup joined"
    );
    assert_eq!(
        real_manifest_rejections, 65,
        "must exercise real consumed-draft validation failures"
    );
    assert_eq!(
        truthful_cancels, 65,
        "failed consumed drafts must retire their exact preparation binding"
    );
    assert!(matches!(
        stale.outcome,
        FolderOutcome::Failed {
            error: FolderFailure::UnknownGroup
        }
    ));
    assert!(
        matches!(page.outcome, FolderOutcome::Manifest { group_id, entries, .. } if group_id == group && entries.len() == 1 && entries[0].components == ["owned.txt"])
    );
    assert!(
        matches!(cancelled.outcome, FolderOutcome::CancelledPending { request_id } if request_id == "after-failures")
    );
}

#[cfg(unix)]
#[test]
fn queued_prepare_then_pending_cancel_preserves_joined_response_order() {
    use lumina_core::control::{FolderOperation, FolderOutcome, FolderRequest};
    use lumina_transport::file_transfers::{
        FileTransferActor, FileTransferSender, FileTransferSession,
    };
    use std::os::unix::fs::PermissionsExt;
    struct ReleaseBlocking(Vec<std::sync::mpsc::Sender<()>>);
    impl Drop for ReleaseBlocking {
        fn drop(&mut self) {
            for send in self.0.drain(..) {
                let _ = send.send(());
            }
        }
    }
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .max_blocking_threads(2)
        .enable_all()
        .build()
        .unwrap();
    runtime.block_on(async {
        let _serial = LIVE_TEST_LOCK.lock().await;
        let (_server, _endpoint, connection, mut peer, _host_connection, mut host_control) = connected_peer_with_file_status(true).await;
        let source = dirs::home_dir().unwrap().join(format!(".lumina-queued-prepare-{}", lumina_core::folder_transfer::new_folder_id().unwrap()));
        std::fs::create_dir(&source).unwrap();
        std::fs::set_permissions(&source, std::fs::Permissions::from_mode(0o700)).unwrap();
        std::fs::write(source.join("owned.txt"), b"real source before preparation").unwrap();
        let mut actor = FileTransferActor::new(FileTransferSession::new(FileTransferSender::Quic(host_control.split_sender()), true));
        let mut release_senders = Vec::new();
        let mut entered_receivers = Vec::new();
        let mut blocking_workers = Vec::new();
        // Park both owned blocking threads before queueing either encrypted
        // record. After release the actor uses one and real preparation has
        // one spare thread for its nested spawn_blocking operation.
        for _ in 0..2 {
            let (release_send, release_recv) = std::sync::mpsc::channel();
            let (entered_send, entered) = tokio::sync::oneshot::channel();
            release_senders.push(release_send);
            entered_receivers.push(entered);
            blocking_workers.push(tokio::task::spawn_blocking(move || {
                let _ = entered_send.send(());
                let _ = release_recv.recv();
            }));
        }
        let release = ReleaseBlocking(release_senders);
        let observations = async {
            for entered in entered_receivers {
                time::timeout(Duration::from_secs(2), entered)
                    .await.map_err(|_| "owned blocking boundary not reached")?
                    .map_err(|_| "owned blocking boundary closed")?;
            }
            for request in [FolderRequest { version: 1, request_id: "queued-original".into(), operation: FolderOperation::PrepareDownload { path: source.to_str().ok_or("source encoding")?.into() } },
                FolderRequest { version: 1, request_id: "queued-cancel".into(), operation: FolderOperation::CancelPending { request_id: "queued-original".into() } }] {
                peer.send_message(&ControlMessage::folder_request(&request).map_err(|_| "actual request encode")?).await.map_err(|_| "actual encrypted write")?;
                let message = host_control.recv_message().await.map_err(|_| "actual encrypted read")?;
                actor.try_submit(&message, true).map_err(|_| "actual actor admission")?;
            }
            Ok::<_, &'static str>(time::timeout(Duration::from_millis(100), peer.recv_message()).await.is_err())
        }.await;
        drop(release);
        let mut blocking_joined = true;
        for blocking in blocking_workers {
            blocking_joined &= time::timeout(Duration::from_secs(2), blocking)
                .await.is_ok_and(|result| result.is_ok());
        }
        let responses = time::timeout(Duration::from_secs(5), async {
            let first = peer.recv_message().await.map_err(|_| "actual first response")?.parse_folder_response().map_err(|_| "actual first decode")?;
            let second = peer.recv_message().await.map_err(|_| "actual second response")?.parse_folder_response().map_err(|_| "actual second decode")?;
            Ok::<_, &'static str>((first, second))
        }).await;
        let joined = time::timeout(Duration::from_secs(5), actor.shutdown()).await;
        connection.close(0u32.into(), b"owned queued cancellation fixture finished");
        std::fs::remove_file(source.join("owned.txt")).unwrap();
        std::fs::remove_dir(&source).unwrap();
        let no_early = observations.expect("actual encrypted queued observations");
        let (first, second) = responses.expect("bounded actual queued responses").expect("actual queued response decode");
        assert!(blocking_joined, "owned blocking fixture actually joined");
        assert!(joined.is_ok_and(|result| result.is_ok()), "actual actor cleanup joined");
        assert!(no_early, "no terminal response while actor processing is held");
        assert_eq!(first.request_id, "queued-original");
        assert_eq!(second.request_id, "queued-cancel");
        assert!(matches!(first.outcome, FolderOutcome::CancelledPending { request_id } if request_id == "queued-original"));
        assert!(matches!(second.outcome, FolderOutcome::CancelledPending { request_id } if request_id == "queued-original"));
    });
}
